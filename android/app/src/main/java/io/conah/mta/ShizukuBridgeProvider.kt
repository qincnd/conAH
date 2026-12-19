package io.conah.mta

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import moe.shizuku.api.BinderContainer

/**
 * 零第三方依赖的 Shizuku Binder 接收端（authorities = io.conah.mta.shizuku）。
 * Shizuku 服务端启动本应用进程后会通过 call("sendBinder", ...) 投递高权限 IBinder。
 */
class ShizukuBridgeProvider : ContentProvider() {

    companion object {
        private const val METHOD_SEND_BINDER = "sendBinder"
        private const val METHOD_GET_BINDER = "getBinder"
        private const val EXTRA_BINDER = "moe.shizuku.privileged.api.intent.extra.BINDER"
    }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val reply = Bundle()
        when (method) {
            METHOD_SEND_BINDER -> {
                if (extras == null) return null
                extras.classLoader = BinderContainer::class.java.classLoader
                @Suppress("DEPRECATION")
                val container = extras.getParcelable<BinderContainer>(EXTRA_BINDER)
                if (container?.binder != null) {
                    ShizukuHelper.onBinderReceived(ctx, container.binder)
                }
            }
            METHOD_GET_BINDER -> {
                val b = ShizukuHelper.rawBinder() ?: return null
                if (!b.pingBinder()) return null
                reply.putParcelable(EXTRA_BINDER, BinderContainer(b))
            }
        }
        return reply
    }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, sa: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, s: String?, sa: Array<out String>?): Int = 0
}
