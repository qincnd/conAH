package io.conah.mta

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 零第三方依赖的 Shizuku 客户端（严格对齐 RikkaApps/Shizuku-API v13 AIDL 事务号）：
 *  - getVersion()        = 2  -> transact(3)
 *  - getUid()            = 3  -> transact(4)
 *  - newProcess(...)     = 7  -> transact(8)
 *  - requestPermission() = 14 -> transact(15)
 *  - checkSelfPermission = 15 -> transact(16)
 *  - attachApplication() = 17 -> transact(18)
 */
object ShizukuHelper {

    const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    private const val DESCRIPTOR = "moe.shizuku.server.IShizukuService"
    private const val APP_DESCRIPTOR = "moe.shizuku.server.IShizukuApplication"
    private const val API_VERSION = 13

    private const val TX_GET_VERSION = IBinder.FIRST_CALL_TRANSACTION + 2
    private const val TX_GET_UID = IBinder.FIRST_CALL_TRANSACTION + 3
    private const val TX_NEW_PROCESS = IBinder.FIRST_CALL_TRANSACTION + 7
    private const val TX_REQUEST_PERMISSION = IBinder.FIRST_CALL_TRANSACTION + 14
    private const val TX_CHECK_SELF_PERMISSION = IBinder.FIRST_CALL_TRANSACTION + 15
    private const val TX_ATTACH_APPLICATION = IBinder.FIRST_CALL_TRANSACTION + 17

    private const val KEY_ATTACH_PKG = "shizuku:attach-package-name"
    private const val KEY_ATTACH_API_VER = "shizuku:attach-api-version"
    private const val KEY_REPLY_ALLOWED = "shizuku:request-permission-reply-allowed"
    private const val KEY_BIND_APP_GRANTED = "shizuku:attach-reply-permission-granted"
    private const val KEY_BIND_APP_UID = "shizuku:attach-reply-uid"

    @Volatile
    private var binder: IBinder? = null

    @Volatile
    private var attached = false

    @Volatile
    private var permissionGranted = false

    @Volatile
    private var serverUid = -1

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private var appContext: Context? = null

    private val applicationStub = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            return when (code) {
                INTERFACE_TRANSACTION -> {
                    reply?.writeString(APP_DESCRIPTOR)
                    true
                }
                IBinder.FIRST_CALL_TRANSACTION + 1 -> { // bindApplication = 1
                    data.enforceInterface(APP_DESCRIPTOR)
                    if (data.readInt() != 0) {
                        val b = Bundle.CREATOR.createFromParcel(data)
                        permissionGranted = b.getBoolean(KEY_BIND_APP_GRANTED, permissionGranted)
                        serverUid = b.getInt(KEY_BIND_APP_UID, serverUid)
                    }
                    notifyListeners()
                    true
                }
                IBinder.FIRST_CALL_TRANSACTION + 2 -> { // dispatchRequestPermissionResult = 2
                    data.enforceInterface(APP_DESCRIPTOR)
                    data.readInt() // requestCode
                    if (data.readInt() != 0) {
                        val b = Bundle.CREATOR.createFromParcel(data)
                        permissionGranted = b.getBoolean(KEY_REPLY_ALLOWED, false)
                        appContext?.let { ctx ->
                            ConahLog.d(ctx, "[AUTH] Shizuku 授权结果: granted=$permissionGranted")
                            if (permissionGranted && SystemEnv.getAuthMode(ctx) in setOf(SystemEnv.AUTH_AUTO, SystemEnv.AUTH_SHIZUKU)) {
                                ClipDaemonLauncher.launchViaShizuku(ctx)
                            }
                        }
                    }
                    notifyListeners()
                    true
                }
                else -> super.onTransact(code, data, reply, flags)
            }
        }
    }

    fun addListener(l: () -> Unit) { listeners.addIfAbsent(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    private fun notifyListeners() { listeners.forEach { runCatching { it() } } }

    fun rawBinder(): IBinder? = binder

    fun isInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
        true
    }.getOrDefault(false)

    fun isAlive(): Boolean {
        val b = binder ?: return false
        return runCatching { b.pingBinder() }.getOrDefault(false)
    }

    fun getServerUid(): Int {
        if (serverUid >= 0) return serverUid
        val b = binder ?: return -1
        return runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                b.transact(TX_GET_UID, data, reply, 0)
                reply.readException()
                reply.readInt().also { serverUid = it }
            } finally {
                reply.recycle()
                data.recycle()
            }
        }.getOrDefault(-1)
    }

    fun isPermissionGranted(): Boolean {
        if (!isAlive()) return false
        val b = binder ?: return false
        return runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                b.transact(TX_CHECK_SELF_PERMISSION, data, reply, 0)
                reply.readException()
                (reply.readInt() != 0).also { permissionGranted = it }
            } finally {
                reply.recycle()
                data.recycle()
            }
        }.getOrDefault(permissionGranted)
    }

    fun onBinderReceived(context: Context, newBinder: IBinder) {
        appContext = context.applicationContext
        if (binder === newBinder && isAlive()) return
        binder = newBinder
        attached = false
        permissionGranted = false
        serverUid = -1

        runCatching {
            newBinder.linkToDeath({
                binder = null
                attached = false
                permissionGranted = false
                serverUid = -1
                notifyListeners()
            }, 0)
        }
        attachApplication(context, newBinder)
        ConahLog.d(context, "[AUTH] 已收到 Shizuku Binder (uid=${getServerUid()}, granted=${isPermissionGranted()})")
        notifyListeners()
    }

    private fun attachApplication(context: Context, b: IBinder) {
        if (attached) return
        val args = Bundle().apply {
            putInt(KEY_ATTACH_API_VER, API_VERSION)
            putString(KEY_ATTACH_PKG, context.packageName)
        }
        val ok = runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeStrongBinder(applicationStub)
                data.writeInt(1)
                args.writeToParcel(data, 0)
                b.transact(TX_ATTACH_APPLICATION, data, reply, 0)
                reply.readException()
                true
            } finally {
                reply.recycle()
                data.recycle()
            }
        }.getOrDefault(false)
        attached = ok
    }

    fun requestPermission(requestCode: Int = 1001): Boolean {
        val b = binder ?: return false
        if (!b.pingBinder()) return false
        return runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeInt(requestCode)
                b.transact(TX_REQUEST_PERMISSION, data, reply, 0)
                reply.readException()
                true
            } finally {
                reply.recycle()
                data.recycle()
            }
        }.getOrDefault(false)
    }

    /** 通过 Shizuku newProcess 启动高权限命令（不等待后台守护退出） */
    fun execDetached(cmd: String): Boolean {
        val b = binder ?: return false
        if (!b.pingBinder()) return false
        return runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeStringArray(arrayOf("/system/bin/sh", "-c", cmd))
                data.writeStringArray(null)
                data.writeString(null)
                b.transact(TX_NEW_PROCESS, data, reply, 0)
                reply.readException()
                true
            } finally {
                reply.recycle()
                data.recycle()
            }
        }.getOrDefault(false)
    }
}
