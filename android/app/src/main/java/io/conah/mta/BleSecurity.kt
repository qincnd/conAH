package io.conah.mta

import android.util.Base64
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * MTA BLE 通道安全：
 *  - 双方各生成 P-256 (secp256r1) 密钥对，公钥以 X.509 SPKI DER 的 Base64 明文放进 DeviceInfo.key / P2pInfo.key
 *  - ECDH 得到 32 字节共享秘密 → 作为 AES 密钥
 *  - AES/CTR/NoPadding，固定 IV = 01 02 03 04 05 06 07 08
 *  - 加密结果 Base64 后作为 P2pInfo 的 ssid / psk / mac 字段
 *
 * 说明：公开资料确认了算法（ECDH P-256 + AES-CTR + 固定 IV），但"共享秘密如何变成 AES 密钥"
 * （直接用 32 字节原始值 / 是否做 SHA-256 等）没有逐字文档。接收端使用 [decryptField]
 * 会依次尝试多种 KDF 候选，并挑选解出来是可见 ASCII 的那个；发送端（未来的发送功能）
 * 默认使用 raw32。
 */
object BleSecurity {
    // Android Conscrypt 的 AES/CTR/NoPadding 要求 16 字节 IV：
    //  - 候选 1：ASCII "0102030405060708"（16 字节，常见于 Java/Kotlin 实现）
    //  - 候选 2：8 字节 nonce 01..08 + 8 字节 0 计数器（16 字节）
    private val IV_ASCII_16 = "0102030405060708".toByteArray(Charsets.US_ASCII)
    private val IV_HEX8_PAD16 = byteArrayOf(
        0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
    )
    private val IV_CANDIDATES = listOf(IV_ASCII_16, IV_HEX8_PAD16)

    fun generateKeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        return gen.generateKeyPair()
    }

    /** 与 Android/Java 的 publicKey.encoded 一致：X.509 SubjectPublicKeyInfo DER → Base64 */
    fun publicKeyBase64(pub: PublicKey): String =
        Base64.encodeToString(pub.encoded, Base64.NO_WRAP)

    fun parsePublicKey(b64: String): PublicKey {
        val der = Base64.decode(b64.trim(), Base64.DEFAULT)
        return KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
    }

    /** ECDH 共享秘密（P-256 为 32 字节） */
    fun sharedSecret(priv: PrivateKey, remotePubB64: String): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(priv)
        ka.doPhase(parsePublicKey(remotePubB64), true)
        return ka.generateSecret()
    }

    private fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    private fun keyCandidates(secret: ByteArray): List<Pair<String, ByteArray>> {
        val h = sha256(secret)
        return listOf(
            "raw32" to secret,
            "sha256_32" to h,
            "raw16" to secret.copyOf(16),
            "sha256_16" to h.copyOf(16)
        )
    }

    private fun looksLikePlaintext(s: String): Boolean =
        s.isNotEmpty() && s.length <= 128 && s.all { it.code in 0x20..0x7e }

    /**
     * 解密单个字段：输入 Base64 密文，返回明文；全部 KDF 候选都失败返回 null。
     * 用于 ssid（形如 DIRECT-xxxxxxxx）、psk、mac（xx:xx:xx:xx:xx:xx），它们都是可见 ASCII。
     */
    fun decryptField(secret: ByteArray, fieldB64: String): String? {
        if (fieldB64.isBlank()) return null
        val ct = runCatching { Base64.decode(fieldB64.trim(), Base64.DEFAULT) }.getOrNull() ?: return null
        for ((_, key) in keyCandidates(secret)) {
            for (iv in IV_CANDIDATES) {
                val pt = runCatching {
                    val c = Cipher.getInstance("AES/CTR/NoPadding")
                    c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
                    c.doFinal(ct)
                }.getOrNull() ?: continue
                val s = String(pt, Charsets.UTF_8)
                if (looksLikePlaintext(s)) return s
            }
        }
        return null
    }

    /** 与 [decryptField] 的 raw32 + ASCII16 IV 方案对应（供未来发送方向 / 单元测试自测用） */
    fun encryptField(secret: ByteArray, plain: String): String {
        val c = Cipher.getInstance("AES/CTR/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(secret, "AES"), IvParameterSpec(IV_ASCII_16))
        return Base64.encodeToString(c.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }
}
