package io.conah.mta

import android.content.ContentValues
import android.content.Context
import android.net.Network
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.util.zip.ZipInputStream
import javax.net.ssl.SSLSocket

/**
 * 接收端下载：
 *   连接 wss 同一个 TLS 端口，GET /download?taskId=X，HTTP 响应体是 ZIP 流（Content-Length 或 chunked）。
 *   逐 entry 解压 → 通过 MediaStore 写入公共目录 Download/ConAH/。
 */
object HttpDownloader {

    private fun log(ctx: Context, msg: String) = ConahLog.d(ctx, "[DL] $msg")

    /** @return 保存的文件数 */
    fun downloadAndExtract(
        context: Context,
        host: String,
        port: Int,
        taskId: String,
        network: Network? = null
    ): Int {
        val sock: SSLSocket = TlsSupport.newSslSocket(
            host, port, MtaProtocol.CONNECT_TIMEOUT_MS, network = network
        )
        try {
            sock.soTimeout = 60_000
            val path = MtaProtocol.DOWNLOAD_PATH + "?taskId=" + URLEncoder.encode(taskId, "UTF-8")
            val req = "GET $path HTTP/1.1\r\n" +
                    "Host: $host:$port\r\n" +
                    "Connection: close\r\n" +
                    "Accept: */*\r\n" +
                    "\r\n"
            sock.outputStream.write(req.toByteArray(Charsets.US_ASCII))
            sock.outputStream.flush()

            val input = BufferedInputStream(sock.inputStream, 64 * 1024)
            val status = readLine(input) ?: throw IOException("HTTP 无响应")
            log(context, "响应: $status")
            if (!status.contains(" 200")) throw IOException("HTTP 状态异常: $status")

            var chunked = false
            var contentLength = -1L
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                if (i <= 0) continue
                val name = line.substring(0, i).trim().lowercase()
                val value = line.substring(i + 1).trim()
                if (name == "transfer-encoding" && value.contains("chunked", ignoreCase = true)) chunked = true
                if (name == "content-length") contentLength = value.toLongOrNull() ?: -1L
            }
            val body: InputStream = when {
                chunked -> ChunkedInputStream(input)
                contentLength >= 0 -> LimitedInputStream(input, contentLength)
                else -> input
            }

            var count = 0
            ZipInputStream(body).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val name = sanitizeName(entry.name)
                    if (name.isEmpty()) continue
                    saveToDownloads(context, name, zis)
                    count++
                    log(context, "已保存: Download/ConAH/$name")
                }
            }
            return count
        } finally {
            runCatching { sock.close() }
        }
    }

    private fun sanitizeName(raw: String): String {
        var name = raw.replace('\\', '/')
        val i = name.lastIndexOf('/')
        if (i >= 0) name = name.substring(i + 1)
        name = name.replace("\u0000", "").trim()
        while (name.startsWith(".")) name = name.removePrefix(".")
        if (name.isEmpty()) return "file_${System.currentTimeMillis()}"
        if (name.length > 120) {
            val dot = name.lastIndexOf('.')
            name = if (dot > 0 && dot > name.length - 12) name.substring(0, 80) + name.substring(dot)
            else name.substring(0, 120)
        }
        return name
    }

    private fun saveToDownloads(context: Context, name: String, src: InputStream) {
        val resolver = context.contentResolver
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ConAH")
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore.insert 返回 null")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("MediaStore.openOutputStream 返回 null")
            out.use { o ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val r = src.read(buf)
                    if (r < 0) break
                    o.write(buf, 0, r)
                }
                o.flush()
            }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    private class LimitedInputStream(
        private val src: InputStream,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = src.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining <= 0) return -1
            val n = src.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }
    }

    private class ChunkedInputStream(private val src: InputStream) : InputStream() {
        private var remaining = 0L
        private var needCrlf = false
        private var finished = false

        private fun ensureChunk(): Boolean {
            if (finished) return false
            if (remaining > 0) return true
            if (needCrlf) {
                readLine(src)
                needCrlf = false
            }
            val line = readLine(src) ?: run {
                finished = true
                return false
            }
            val size = line.substringBefore(';').trim().toLongOrNull(16)
                ?: throw IOException("chunk 头非法: $line")
            if (size == 0L) {
                while (true) {
                    val l = readLine(src) ?: break
                    if (l.isEmpty()) break
                }
                finished = true
                return false
            }
            remaining = size
            return true
        }

        override fun read(): Int {
            if (!ensureChunk()) return -1
            val b = src.read()
            if (b < 0) {
                finished = true
                return -1
            }
            remaining--
            if (remaining == 0L) needCrlf = true
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!ensureChunk()) return -1
            val n = src.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n < 0) {
                finished = true
                return -1
            }
            remaining -= n
            if (remaining == 0L) needCrlf = true
            return n
        }
    }
}

private fun readLine(input: InputStream): String? {
    val bo = ByteArrayOutputStream()
    while (true) {
        val b = input.read()
        if (b < 0) return if (bo.size() == 0) null else bo.toString("ISO-8859-1")
        if (b == '\n'.code) return bo.toString("ISO-8859-1").removeSuffix("\r")
        bo.write(b)
    }
}
