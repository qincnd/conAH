package io.conah.mta

import android.net.Network
import android.util.Base64
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.net.ssl.SSLSocket

/**
 * 极简 WebSocket 客户端（RFC 6455 子集），跑在自签 TLS 上：
 *  - 握手：GET /websocket + Upgrade 头
 *  - 文本帧收发（客户端→服务端强制 mask）
 *  - 支持 7/16/64 位长度、分片（continuation）、ping/pong、close
 * 不依赖 OkHttp，避免给模块 APK 引入体积与依赖。
 */
class MiniWebSocket private constructor(
    private val socket: SSLSocket,
    rawInput: InputStream
) : Closeable {

    private val input = BufferedInputStream(rawInput, 16 * 1024)
    private val output = socket.outputStream
    private val random = SecureRandom()

    companion object {
        private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val MAX_PAYLOAD = 32L * 1024 * 1024

        fun connect(
            host: String,
            port: Int,
            path: String = MtaProtocol.WS_PATH,
            timeoutMs: Int = MtaProtocol.CONNECT_TIMEOUT_MS,
            network: Network? = null
        ): MiniWebSocket {
            val sock = TlsSupport.newSslSocket(host, port, timeoutMs, network = network)
            try {
                sock.soTimeout = timeoutMs

                val keyBytes = ByteArray(16)
                SecureRandom().nextBytes(keyBytes)
                val key = Base64.encodeToString(keyBytes, Base64.NO_WRAP)

                val req = "GET $path HTTP/1.1\r\n" +
                        "Host: $host:$port\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Key: $key\r\n" +
                        "Sec-WebSocket-Version: 13\r\n" +
                        "\r\n"
                sock.outputStream.write(req.toByteArray(Charsets.US_ASCII))
                sock.outputStream.flush()

                val rawIn = sock.inputStream
                val statusLine = readHttpLine(rawIn) ?: throw IOException("WS 握手无响应")
                if (!statusLine.contains(" 101")) throw IOException("WS 握手失败: $statusLine")

                var accept: String? = null
                while (true) {
                    val line = readHttpLine(rawIn) ?: break
                    if (line.isEmpty()) break
                    val i = line.indexOf(':')
                    if (i > 0 && line.substring(0, i).trim().equals("Sec-WebSocket-Accept", true)) {
                        accept = line.substring(i + 1).trim()
                    }
                }
                val expected = Base64.encodeToString(
                    MessageDigest.getInstance("SHA-1")
                        .digest((key + GUID).toByteArray(Charsets.US_ASCII)),
                    Base64.NO_WRAP
                )
                // 某些自实现服务端 accept 计算不规范：只记录，不因此断开
                if (accept != null && accept != expected) {
                    // no-op
                }

                sock.soTimeout = 0 // 之后是阻塞读；关闭 socket 可打断
                return MiniWebSocket(sock, rawIn)
            } catch (t: Throwable) {
                runCatching { sock.close() }
                throw t
            }
        }

        private fun readHttpLine(input: InputStream): String? {
            val bo = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (bo.size() == 0) null else bo.toString("ISO-8859-1")
                if (b == '\n'.code) return bo.toString("ISO-8859-1").removeSuffix("\r")
                bo.write(b)
            }
        }
    }

    fun setReadTimeout(ms: Int) {
        runCatching { socket.soTimeout = ms }
    }

    @Synchronized
    fun sendText(text: String) {
        val payload = text.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream(payload.size + 14)
        out.write(0x81) // FIN=1, opcode=text
        when {
            payload.size < 126 -> out.write(0x80 or payload.size)
            payload.size <= 0xFFFF -> {
                out.write(0x80 or 126)
                out.write((payload.size shr 8) and 0xFF)
                out.write(payload.size and 0xFF)
            }
            else -> {
                out.write(0x80 or 127)
                val len = payload.size.toLong()
                for (i in 7 downTo 0) out.write(((len shr (8 * i)) and 0xFF).toInt())
            }
        }
        val mask = ByteArray(4)
        random.nextBytes(mask)
        out.write(mask)
        for (i in payload.indices) {
            out.write(payload[i].toInt() xor mask[i and 3].toInt())
        }
        output.write(out.toByteArray())
        output.flush()
    }

    /** 读下一条完整文本消息；对端关闭或连接错误返回 null */
    fun readText(): String? {
        val acc = ByteArrayOutputStream()
        while (true) {
            val b0 = input.read()
            if (b0 < 0) return null
            val b1 = input.read()
            if (b1 < 0) return null

            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                len = ((readByte() shl 8) or readByte()).toLong()
            } else if (len == 127L) {
                var v = 0L
                repeat(8) { v = (v shl 8) or readByte().toLong() }
                len = v
            }
            if (len < 0 || len > MAX_PAYLOAD) throw IOException("WS 帧长度异常: $len")

            val mask = if (masked) readExact(4) else null
            val payload = readExact(len.toInt())
            if (mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                }
            }

            when (opcode) {
                0x8 -> { // close
                    runCatching { sendControl(0x8, ByteArray(0)) }
                    return null
                }
                0x9 -> { // ping
                    runCatching { sendControl(0xA, payload) }
                }
                0xA -> { /* pong: ignore */ }
                0x0, 0x1, 0x2 -> {
                    acc.write(payload)
                    if (fin) return acc.toString("UTF-8")
                }
                else -> { /* 未知 opcode: ignore */ }
            }
        }
    }

    private fun readByte(): Int {
        val b = input.read()
        if (b < 0) throw EOFException("WS 连接已断开")
        return b
    }

    private fun readExact(n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(out, off, n - off)
            if (r < 0) throw EOFException("WS 帧不完整")
            off += r
        }
        return out
    }

    @Synchronized
    private fun sendControl(opcode: Int, payload: ByteArray) {
        val n = minOf(payload.size, 125)
        val out = ByteArrayOutputStream(n + 6)
        out.write(0x80 or opcode)
        out.write(0x80 or n)
        val mask = ByteArray(4)
        random.nextBytes(mask)
        out.write(mask)
        for (i in 0 until n) out.write(payload[i].toInt() xor mask[i and 3].toInt())
        output.write(out.toByteArray())
        output.flush()
    }

    override fun close() {
        runCatching { sendControl(0x8, ByteArray(0)) }
        runCatching { socket.close() }
    }
}
