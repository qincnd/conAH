package io.conah.mta

import android.content.ClipData
import android.net.Uri
import android.system.Os
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * 后台剪贴板监听守护（无需 Zygisk / LSPosed / 悬浮窗）：
 * 由模块 root 脚本通过：
 *   CLASSPATH=<apk> /system/bin/app_process / io.conah.mta.ClipDaemon [port]
 * 启动，入口处主动降权为 UID 2000 (com.android.shell)，复用系统自带的
 * `READ_CLIPBOARD_IN_BACKGROUND` 权限同时监听【纯文本】与【图片】剪贴板变化，
 * 并推送给本机 http://127.0.0.1:<port>/internal/clip/local_changed。
 */
object ClipDaemon {

    private const val MAX_IMAGE_BYTES = 8 * 1024 * 1024

    private sealed class ClipSnapshot {
        data class Text(val text: String, val hash: String) : ClipSnapshot()
        data class Image(val uriStr: String, val mime: String, val bytes: ByteArray, val hash: String) : ClipSnapshot()
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.firstOrNull { !it.startsWith("--") }?.toIntOrNull() ?: ClipSyncServer.DEFAULT_PORT
        val source = args.firstOrNull { it.startsWith("--source=") }?.substringAfter("--source=")?.trim()?.ifEmpty { "root" } ?: "root"
        runCatching {
            if (Os.getuid() == 0) {
                Os.setgid(2000)
                Os.setuid(2000)
            }
        }

        val svc = resolveClipboardService() ?: run {
            System.err.println("ConAH ClipDaemon: cannot obtain IClipboard")
            return
        }
        val uid = Os.getuid()
        val pid = Os.getpid()
        println("ConAH ClipDaemon started (uid=$uid, pid=$pid, source=$source, port=$port)")
        sendHeartbeat(port, pid, uid, source)

        var lastHash = ""
        var lastUriStr = ""
        var lastHbMs = System.currentTimeMillis()
        // 启动时先记录当前剪贴板哈希，避免刚启动就误发旧内容
        readClipboard(svc, lastUriStr)?.let {
            lastHash = when (it) {
                is ClipSnapshot.Text -> it.hash
                is ClipSnapshot.Image -> {
                    lastUriStr = it.uriStr
                    it.hash
                }
            }
        }

        while (true) {
            try {
                Thread.sleep(600)
                val now = System.currentTimeMillis()
                if (now - lastHbMs >= 12_000L) {
                    lastHbMs = now
                    sendHeartbeat(port, pid, uid, source)
                }
                val snap = readClipboard(svc, lastUriStr) ?: continue
                when (snap) {
                    is ClipSnapshot.Text -> {
                        lastUriStr = ""
                        if (snap.hash == lastHash) continue
                        lastHash = snap.hash
                        notifyLocalText(port, snap.text)
                    }
                    is ClipSnapshot.Image -> {
                        lastUriStr = snap.uriStr
                        if (snap.hash == lastHash) continue
                        lastHash = snap.hash
                        notifyLocalImage(port, snap.mime, snap.bytes)
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (_: Throwable) {
                // 保持常驻
            }
        }
    }

    private fun resolveClipboardService(): Any? = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "clipboard") ?: return null
        val stub = Class.forName("android.content.IClipboard\$Stub")
        stub.getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder)
    }.getOrNull()

    private fun fetchPrimaryClip(svc: Any): ClipData? = runCatching {
        val pkg = "com.android.shell"
        val userId = 0
        svc.javaClass.methods
            .filter { it.name == "getPrimaryClip" }
            .sortedByDescending { it.parameterCount }
            .firstNotNullOfOrNull { m ->
                runCatching {
                    val args = Array<Any?>(m.parameterCount) { null }
                    val types = m.parameterTypes
                    for (i in types.indices) {
                        args[i] = when {
                            i == 0 && types[i] == String::class.java -> pkg
                            types[i] == String::class.java -> null
                            types[i] == Int::class.javaPrimitiveType -> if (i == types.size - 1) 0 else userId
                            else -> null
                        }
                    }
                    m.invoke(svc, *args) as? ClipData
                }.getOrNull()
            }
    }.getOrNull()

    private fun readClipboard(svc: Any, prevUriStr: String): ClipSnapshot? {
        val clip = fetchPrimaryClip(svc) ?: return null
        if (clip.itemCount <= 0) return null
        val item = clip.getItemAt(0)

        // 1. 文本优先
        val text = item.text?.toString()
        if (!text.isNullOrEmpty()) {
            return ClipSnapshot.Text(text, "txt:" + sha256(text.toByteArray(Charsets.UTF_8)))
        }

        // 2. 图片 URI（截图复制 / 图库复制）
        val uri: Uri = item.uri ?: return null
        if (uri.authority == ClipImageProvider.AUTHORITY) {
            // 自己写入的同步图片，直接跳过防回声
            return null
        }
        val uriStr = uri.toString()
        if (uriStr == prevUriStr) return null

        val desc = clip.description
        var imgMime: String? = null
        if (desc != null) {
            for (i in 0 until desc.mimeTypeCount) {
                val mt = desc.getMimeType(i)
                if (mt.startsWith("image/")) {
                    imgMime = mt
                    break
                }
            }
        }
        if (imgMime == null) {
            val low = uriStr.lowercase()
            imgMime = when {
                low.endsWith(".png") -> "image/png"
                low.endsWith(".jpg") || low.endsWith(".jpeg") -> "image/jpeg"
                low.endsWith(".webp") -> "image/webp"
                else -> null
            }
        }
        if (imgMime == null) return null

        val bytes = readUriBytesViaContent(uriStr) ?: return null
        if (bytes.isEmpty() || !looksLikeImage(bytes)) return null
        return ClipSnapshot.Image(uriStr, imgMime, bytes, "img:" + sha256(bytes))
    }

    private fun readUriBytesViaContent(uriStr: String): ByteArray? = runCatching {
        val pb = ProcessBuilder("/system/bin/content", "read", "--uri", uriStr)
        val proc = pb.start()
        val bo = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        proc.inputStream.use { inp ->
            while (true) {
                val r = inp.read(buf)
                if (r < 0) break
                total += r
                if (total > MAX_IMAGE_BYTES) {
                    proc.destroyForcibly()
                    return null
                }
                bo.write(buf, 0, r)
            }
        }
        if (!proc.waitFor(5, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            return null
        }
        if (proc.exitValue() != 0) return null
        bo.toByteArray()
    }.getOrNull()

    private fun looksLikeImage(b: ByteArray): Boolean {
        if (b.size < 12) return false
        val isPng = b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()
        val isJpg = b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()
        val isWebp = b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte()
        return isPng || isJpg || isWebp
    }

    private fun notifyLocalText(port: Int, text: String) {
        postInternal(port, JSONObject().put("kind", "text").put("text", text))
    }

    private fun notifyLocalImage(port: Int, mime: String, bytes: ByteArray) {
        val b64 = Base64.getEncoder().encodeToString(bytes)
        postInternal(port, JSONObject().put("kind", "image").put("mime", mime).put("imageBase64", b64))
    }

    private fun sendHeartbeat(port: Int, pid: Int, uid: Int, source: String) {
        runCatching {
            val conn = (URL("http://127.0.0.1:$port/internal/clip/heartbeat").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 1500
                readTimeout = 2000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            val payload = JSONObject()
                .put("pid", pid)
                .put("uid", uid)
                .put("source", source)
                .toString()
                .toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(payload) }
            conn.responseCode
            conn.disconnect()
        }
    }

    private fun postInternal(port: Int, payload: JSONObject) {
        runCatching {
            val conn = (URL("http://127.0.0.1:$port/internal/clip/local_changed").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 2000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            conn.responseCode
            conn.disconnect()
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
