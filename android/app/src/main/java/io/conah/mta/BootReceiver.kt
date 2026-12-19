package io.conah.mta

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 开机自启唤醒（尊重 AUTO_START 与用户手动关闭标记；模块 service.sh 也会协同保活）。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED
        ) return
        if (!SystemEnv.isAutoStartEnabled(context)) return
        if (MtaForegroundService.isUserStopped(context)) return
        val i = Intent(context, MtaForegroundService::class.java)
        runCatching { context.startForegroundService(i) }
            .onFailure { ConahLog.d(context, "BOOT_COMPLETED 启动服务失败: ${it.message}") }
    }
}
