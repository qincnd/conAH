package io.conah.mta

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutManager
import android.net.Uri
import android.os.Build

/**
 * 系统环境识别与组件按需裁剪：
 *  - 自动识别 HyperOS / MIUI 设备（读取 ro.mi.os.version.* / ro.miui.ui.version.*）。
 *  - 也支持模块通过 conah.conf 的 OS_MODE=hyperos|aosp 显式覆写（默认 auto）。
 *  - 在 HyperOS / MIUI 上：
 *      · 隐藏并停用本模块的文件互传入口（ShareActivity、ConahTileService）
 *      · 停用 BLE GATT 服务端、后台 BLE 扫描、Direct Share 文件快捷方式与 Dual-AP
 *      · 仅保留「配对设备（Windows / AOSP）」+「共享剪贴板（文本 + 图片）」+「TextShareActivity（纯文本分享到剪贴板）」
 *      · 需要共享文件时直接调用系统原生「小米互传」(com.miui.mishare.connectivity)
 */
object SystemEnv {

    const val MODE_AUTO = "auto"
    const val MODE_HYPEROS = "hyperos"
    const val MODE_AOSP = "aosp"
    const val KEY_OS_MODE = "os_mode"

    const val AUTH_AUTO = "auto"
    const val AUTH_ROOT = "root"
    const val AUTH_SHIZUKU = "shizuku"
    const val AUTH_ADB = "adb"
    const val KEY_AUTH_MODE = "auth_mode"

    const val KEY_HIDE_ICON = "hide_icon"
    const val KEY_AUTO_START = "auto_start"
    const val KEY_MODULE_MODE = "module_mode"
    const val KEY_ROOT_FRAMEWORK = "root_framework"

    const val MISHARE_PKG = "com.miui.mishare.connectivity"
    const val MISHARE_SETTINGS_ACTION = "com.miui.mishare.action.MiShareSettings"

    private val MISHARE_SETTINGS_COMPONENTS = listOf(
        ComponentName(MISHARE_PKG, "com.miui.mishare.activity.MiShareSettingsActivity"),
        ComponentName(MISHARE_PKG, "com.miui.mishare.activity.MiShareSupportDevicesRouterActivity"),
        ComponentName(MISHARE_PKG, "com.miui.mishare.connectivity.MiShareSettingsActivity"),
        ComponentName(MISHARE_PKG, "com.miui.mishare.activity.MiShareHomeActivity"),
        ComponentName(MISHARE_PKG, "com.miui.mishare.ui.MiShareSettingsActivity")
    )

    private fun readProp(key: String): String = runCatching {
        val sp = Class.forName("android.os.SystemProperties")
        val m = sp.getMethod("get", String::class.java, String::class.java)
        (m.invoke(null, key, "") as? String)?.trim().orEmpty()
    }.getOrDefault("")

    /** 是否为 HyperOS 系统 */
    fun isHyperOsRom(): Boolean {
        return readProp("ro.mi.os.version.name").isNotEmpty() ||
            readProp("ro.mi.os.version.code").isNotEmpty()
    }

    /** 是否为 MIUI 系统（含早期 HyperOS 兼容属性） */
    fun isMiuiRom(): Boolean {
        return readProp("ro.miui.ui.version.name").isNotEmpty() ||
            readProp("ro.miui.ui.version.code").isNotEmpty()
    }

    /** 是否存在小米原生互传应用 */
    fun hasMiShareApp(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(MISHARE_PKG, 0)
        true
    }.getOrDefault(false)

    /** 人类可读的系统版本标签（如 "HyperOS OS2.0" / "MIUI V140" / "AOSP"） */
    fun romLabel(): String {
        val osName = readProp("ro.mi.os.version.name")
        if (osName.isNotEmpty()) return "HyperOS $osName"
        val miuiName = readProp("ro.miui.ui.version.name")
        if (miuiName.isNotEmpty()) return "MIUI $miuiName"
        return "AOSP"
    }

    /** 判断当前是否应运行在 HyperOS 精简模式（关闭本模块文件互传，仅保留配对与共享剪贴板） */
    fun isHyperOsMode(context: Context): Boolean {
        val prefs = context.getSharedPreferences(MtaForegroundService.PREFS, Context.MODE_PRIVATE)
        val override = prefs.getString(KEY_OS_MODE, MODE_AUTO)?.trim()?.lowercase() ?: MODE_AUTO
        return when (override) {
            MODE_HYPEROS -> true
            MODE_AOSP -> false
            else -> isHyperOsRom() || isMiuiRom()
        }
    }

    fun osModeString(context: Context): String =
        if (isHyperOsMode(context)) MODE_HYPEROS else MODE_AOSP

    fun isFileShareEnabled(context: Context): Boolean = !isHyperOsMode(context)

    fun setOsModeOverride(context: Context, mode: String?) {
        val norm = when (mode?.trim()?.lowercase()) {
            MODE_HYPEROS -> MODE_HYPEROS
            MODE_AOSP -> MODE_AOSP
            else -> MODE_AUTO
        }
        context.getSharedPreferences(MtaForegroundService.PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_OS_MODE, norm).apply()
    }

    fun getAuthMode(context: Context): String {
        val raw = context.getSharedPreferences(MtaForegroundService.PREFS, Context.MODE_PRIVATE)
            .getString(KEY_AUTH_MODE, AUTH_AUTO)?.trim()?.lowercase() ?: AUTH_AUTO
        return when (raw) {
            AUTH_ROOT, AUTH_SHIZUKU, AUTH_ADB -> raw
            else -> AUTH_AUTO
        }
    }

    fun isHideIconEnabled(context: Context): Boolean =
        context.getSharedPreferences(MtaForegroundService.PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_HIDE_ICON, false)

    fun isAutoStartEnabled(context: Context): Boolean =
        context.getSharedPreferences(MtaForegroundService.PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_START, true)

    fun isModuleMode(context: Context): Boolean =
        context.getSharedPreferences(MtaForegroundService.PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_MODULE_MODE, false)

    fun rootFrameworkLabel(context: Context): String {
        val raw = context.getSharedPreferences(MtaForegroundService.PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ROOT_FRAMEWORK, null)?.trim().orEmpty()
        return if (raw.isNotEmpty()) raw else "KernelSU / Magisk SU"
    }

    /**
     * 按当前模式同步启用/隐藏相关 Android 组件：
     *  - HyperOS 精简模式：隐藏 ShareActivity (全类型文件分享) 与 ConahTileService；启用 TextShareActivity (text/plain) 与 ClipTileService；清空 Direct Share 快捷方式。
     *  - AOSP 完整模式：启用 ShareActivity 与 ConahTileService；隐藏 TextShareActivity（避免文本分享菜单出现重复图标）。
     */
    fun applyComponentVisibility(context: Context) {
        val pm = context.packageManager
        val hyper = isHyperOsMode(context)

        val fileShareState = if (hyper) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        val textShareState = if (hyper) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }

        setComponentState(pm, ComponentName(context, ShareActivity::class.java), fileShareState)
        setComponentState(pm, ComponentName(context, ConahTileService::class.java), fileShareState)
        setComponentState(pm, ComponentName(context, TextShareActivity::class.java), textShareState)
        setComponentState(
            pm,
            ComponentName(context, ClipTileService::class.java),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        )
        // 桌面图标显示/隐藏（模块默认隐藏，可通过 KSU WebUI 随时开关；长按磁贴/WebUI 仍可打开主界面）
        val hideIcon = isHideIconEnabled(context)
        setComponentState(
            pm,
            ComponentName(context, "${context.packageName}.LauncherAlias"),
            if (hideIcon) PackageManager.COMPONENT_ENABLED_STATE_DISABLED else PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        )

        if (hyper) {
            runCatching {
                val sm = context.getSystemService(ShortcutManager::class.java) ?: return@runCatching
                val ids = sm.dynamicShortcuts.map { it.id }
                    .filter { it.startsWith(NearbyScanner.SHORTCUT_PREFIX) }
                if (ids.isNotEmpty()) {
                    sm.removeDynamicShortcuts(ids)
                    sm.removeLongLivedShortcuts(ids)
                }
            }
        }
    }

    private fun setComponentState(pm: PackageManager, cn: ComponentName, targetState: Int) {
        runCatching {
            val cur = pm.getComponentEnabledSetting(cn)
            if (cur != targetState) {
                pm.setComponentEnabledSetting(cn, targetState, PackageManager.DONT_KILL_APP)
            }
        }
    }

    /** 打开系统原生小米互传界面（仅 HyperOS / MIUI 存在时有效） */
    fun openMiShare(context: Context): Boolean {
        val pm = context.packageManager
        val byAction = runCatching {
            val i = Intent(MISHARE_SETTINGS_ACTION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (i.resolveActivity(pm) != null) {
                context.startActivity(i)
                true
            } else false
        }.getOrDefault(false)
        if (byAction) return true
        for (cn in MISHARE_SETTINGS_COMPONENTS) {
            val ok = runCatching {
                val i = Intent().setComponent(cn).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (i.resolveActivity(pm) != null) {
                    context.startActivity(i)
                    true
                } else false
            }.getOrDefault(false)
            if (ok) return true
        }
        val launch = runCatching { pm.getLaunchIntentForPackage(MISHARE_PKG) }.getOrNull()
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching { context.startActivity(launch); true }.getOrDefault(false)
        }
        // 回退：跳转到小米互传应用信息页，或系统无线连接设置
        return runCatching {
            val fallback = Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(fallback)
            true
        }.getOrDefault(false)
    }

    /** 在 HyperOS 上若误触发了文件分享，直接转发给系统小米互传 / 排除自身的系统分享面板 */
    fun forwardFilesToSystemMiShare(context: Context, incoming: Intent): Boolean {
        val action = incoming.action ?: return false
        val uris = ArrayList<Uri>()
        when (action) {
            Intent.ACTION_SEND -> {
                val u = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    incoming.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    incoming.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (u != null) uris.add(u)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    incoming.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    incoming.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (list != null) uris.addAll(list)
            }
        }
        if (uris.isEmpty()) return false

        val fwd = Intent(action).apply {
            type = incoming.type ?: "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (action == Intent.ACTION_SEND) {
                putExtra(Intent.EXTRA_STREAM, uris[0])
            } else {
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
        }
        if (hasMiShareApp(context)) {
            fwd.setPackage(MISHARE_PKG)
            if (runCatching { context.startActivity(fwd); true }.getOrDefault(false)) {
                return true
            }
            fwd.setPackage(null)
        }
        val chooser = Intent.createChooser(fwd, "小米互传").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(chooser); true }.getOrDefault(false)
    }
}
