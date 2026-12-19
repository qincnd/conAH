package io.conah.mta

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 同时写 logcat (`adb logcat -s ConAH-MTA`) 和 App 私有目录 mta.log（可在 App 内查看） */
object ConahLog {
    private const val TAG = "ConAH-MTA"
    private const val MAX_BYTES = 256L * 1024L

    @Synchronized
    fun d(ctx: Context, msg: String) {
        Log.i(TAG, msg)
        runCatching {
            val f = File(ctx.filesDir, "mta.log")
            if (f.exists() && f.length() > MAX_BYTES) {
                val old = File(ctx.filesDir, "mta.old.log")
                old.delete()
                f.renameTo(old)
            }
            val ts = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            f.appendText("$ts $msg\n")
        }
    }
}
