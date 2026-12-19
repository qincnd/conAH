package io.conah.mta

import android.content.Context

/**
 * 剪贴板后台守护（ClipDaemon）统一授权启动器：
 *  - 支持三种授权后端：Root (su / KSU / Magisk)、Shizuku、ADB（shell 命令一键复制）
 *  - 按用户配置的 AUTH_MODE（auto | root | shizuku | adb）自动择优启动
 */
object ClipDaemonLauncher {

    fun buildDaemonShellCmd(context: Context, port: Int, source: String): String {
        val apkPath = context.applicationInfo.sourceDir
        return "setsid /system/bin/sh -c 'CLASSPATH=\"$apkPath\" exec /system/bin/app_process / io.conah.mta.ClipDaemon $port --source=$source' </dev/null >/dev/null 2>&1 &"
    }

    fun buildAdbCopyCommand(port: Int = ClipSyncServer.DEFAULT_PORT): String {
        return "adb shell \"setsid /system/bin/sh -c 'CLASSPATH=\\$(pm path io.conah.mta | head -n1 | cut -d: -f2) exec /system/bin/app_process / io.conah.mta.ClipDaemon $port --source=adb' </dev/null >/dev/null 2>&1 &\""
    }

    /** 检查本机是否存在可执行 su */
    fun hasRootBinary(): Boolean {
        val paths = arrayOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/data/adb/ksu/bin/su")
        return paths.any { java.io.File(it).exists() }
    }

    fun launchViaRoot(context: Context, port: Int = currentPort(context)): Boolean {
        val cmd = buildDaemonShellCmd(context, port, "root")
        return runCatching {
            val proc = ProcessBuilder("su", "-c", cmd).start()
            val ok = proc.waitFor() == 0
            ConahLog.d(context, "[AUTH] Root 启动 ClipDaemon: ok=$ok port=$port")
            ok
        }.onFailure {
            ConahLog.d(context, "[AUTH] Root 启动 ClipDaemon 失败: ${it.message}")
        }.getOrDefault(false)
    }

    fun launchViaShizuku(context: Context, port: Int = currentPort(context)): Boolean {
        if (!ShizukuHelper.isAlive() || !ShizukuHelper.isPermissionGranted()) {
            return false
        }
        val cmd = buildDaemonShellCmd(context, port, "shizuku")
        val ok = ShizukuHelper.execDetached(cmd)
        ConahLog.d(context, "[AUTH] Shizuku 启动 ClipDaemon: ok=$ok port=$port")
        return ok
    }

    /** 根据当前 AUTH_MODE 自动尝试拉起后台剪贴板监听守护 */
    fun ensureStarted(context: Context): String {
        val srv = ClipSyncServer.activeInstance
        if (srv != null && srv.isDaemonAlive()) {
            return srv.daemonSourceLabel()
        }
        val mode = SystemEnv.getAuthMode(context)
        val port = currentPort(context)
        when (mode) {
            SystemEnv.AUTH_ROOT -> {
                if (launchViaRoot(context, port)) return "root"
            }
            SystemEnv.AUTH_SHIZUKU -> {
                if (launchViaShizuku(context, port)) return "shizuku"
            }
            SystemEnv.AUTH_ADB -> {
                // ADB 模式由用户通过电脑执行 ADB 命令启动，不强行弹 su
                return "adb_manual"
            }
            else -> {
                // auto：优先 Shizuku（若已授权）→ Root（若存在 su）→ 等待 ADB/模块拉起
                if (ShizukuHelper.isAlive() && ShizukuHelper.isPermissionGranted()) {
                    if (launchViaShizuku(context, port)) return "shizuku"
                }
                if (hasRootBinary()) {
                    if (launchViaRoot(context, port)) return "root"
                }
            }
        }
        return "pending"
    }

    private fun currentPort(context: Context): Int =
        context.getSharedPreferences(MtaForegroundService.PREFS, Context.MODE_PRIVATE)
            .getInt(MtaForegroundService.KEY_SYNC_PORT, ClipSyncServer.DEFAULT_PORT)
            .takeIf { it in 1024..65535 } ?: ClipSyncServer.DEFAULT_PORT
}
