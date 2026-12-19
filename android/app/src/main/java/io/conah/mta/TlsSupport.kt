package io.conah.mta

import android.net.Network
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * MTA 局域网自签名 TLS 工具（零第三方依赖）：
 *  - 客户端：trust-all X509TrustManager，支持绑定指定 Network；
 *  - 服务端：纯 Kotlin 生成临时 EC P-256 自签名 X.509 v3 DER 证书，供发送端 SSLServerSocket 使用。
 */
object TlsSupport {

    private val trustAll = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    @Suppress("CustomX509TrustManager", "TrustAllX509TrustManager")
    fun newSslSocket(
        host: String,
        port: Int,
        connectTimeoutMs: Int,
        readTimeoutMs: Int = 0,
        network: Network? = null
    ): SSLSocket {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        val sock = ctx.socketFactory.createSocket() as SSLSocket
        if (network != null) {
            network.bindSocket(sock)
        }
        sock.connect(InetSocketAddress(host, port), connectTimeoutMs)
        sock.soTimeout = readTimeoutMs
        sock.startHandshake()
        return sock
    }

    /** 创建监听随机端口（port=0）的临时自签名 TLS 服务端 Socket */
    fun newSelfSignedServerSocket(port: Int = 0): SSLServerSocket {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()

        val certDer = buildSelfSignedX509Der(kp.public.encoded, kp.private)
        val cf = CertificateFactory.getInstance("X.509")
        val cert = cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate

        val pass = "conah".toCharArray()
        val ks = KeyStore.getInstance(KeyStore.getDefaultType())
        ks.load(null, null)
        ks.setKeyEntry("mta", kp.private, pass, arrayOf(cert))

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, pass)

        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, arrayOf<TrustManager>(trustAll), SecureRandom())
        return (ctx.serverSocketFactory.createServerSocket(port) as SSLServerSocket).apply {
            reuseAddress = true
        }
    }

    // ---- 最小 ASN.1 DER 编码器，仅用于签发临时 X.509 v3 自签名证书 ----

    private fun buildSelfSignedX509Der(spkiDer: ByteArray, priv: java.security.PrivateKey): ByteArray {
        val now = System.currentTimeMillis()
        val notBefore = derUtcTime(Date(now - 24L * 3600_000L))
        val notAfter = derUtcTime(Date(now + 30L * 24L * 3600_000L))
        val serial = ByteArray(8).also { SecureRandom().nextBytes(it); it[0] = (it[0].toInt() and 0x7F).toByte() }
        if (serial[0].toInt() == 0) serial[0] = 1

        // ecdsa-with-SHA256 = 1.2.840.10045.4.3.2
        val sigAlg = derSeq(derOid(byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)))
        // CN=ConAH-MTA (OID 2.5.4.3)
        val dn = derSeq(derSet(derSeq(derOid(byteArrayOf(0x55, 0x04, 0x03)), derUtf8("ConAH-MTA"))))

        val tbs = derSeq(
            derTag(0xA0, derInt(byteArrayOf(2))), // version v3
            derInt(serial),
            sigAlg,
            dn,
            derSeq(notBefore, notAfter),
            dn,
            spkiDer
        )

        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(priv)
        signer.update(tbs)
        val sigBytes = signer.sign()

        return derSeq(
            tbs,
            sigAlg,
            derBitString(sigBytes)
        )
    }

    private fun derUtcTime(d: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTag(0x17, fmt.format(d).toByteArray(Charsets.US_ASCII))
    }

    private fun derLen(len: Int): ByteArray {
        if (len < 0x80) return byteArrayOf(len.toByte())
        val tmp = ByteArrayOutputStream()
        var v = len
        while (v > 0) {
            tmp.write(v and 0xFF)
            v = v ushr 8
        }
        val b = tmp.toByteArray().reversedArray()
        return byteArrayOf((0x80 or b.size).toByte()) + b
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray =
        byteArrayOf(tag.toByte()) + derLen(content.size) + content

    private fun derSeq(vararg items: ByteArray): ByteArray {
        val bo = ByteArrayOutputStream()
        items.forEach { bo.write(it) }
        return derTag(0x30, bo.toByteArray())
    }

    private fun derSet(vararg items: ByteArray): ByteArray {
        val bo = ByteArrayOutputStream()
        items.forEach { bo.write(it) }
        return derTag(0x31, bo.toByteArray())
    }

    private fun derInt(bytes: ByteArray): ByteArray {
        val b = if (bytes.isEmpty()) byteArrayOf(0)
        else if ((bytes[0].toInt() and 0x80) != 0) byteArrayOf(0) + bytes
        else bytes
        return derTag(0x02, b)
    }

    private fun derOid(encoded: ByteArray): ByteArray = derTag(0x06, encoded)
    private fun derUtf8(s: String): ByteArray = derTag(0x0C, s.toByteArray(Charsets.UTF_8))
    private fun derBitString(bytes: ByteArray): ByteArray = derTag(0x03, byteArrayOf(0) + bytes)
}
