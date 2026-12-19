package io.conah.mta

import org.json.JSONObject

/** GATT STATUS 特征读取返回的 JSON（我们作为接收端/服务端对外声明自己） */
data class DeviceInfo(
    val state: Int = MtaProtocol.STATE_READY,
    val key: String = "",
    val mac: String = "",
    val support5g: Int = 1,
    val frequency: Int = -1,
    val catShare: Int = MtaProtocol.CAT_SHARE_FLAG
) {
    fun toJson(): String = JSONObject()
        .put("state", state)
        .put("key", key)
        .put("mac", mac)
        .put("5g", support5g)
        .put("frequency", frequency)
        .put("catShare", catShare)
        .toString()

    companion object {
        fun parse(json: String): DeviceInfo? = runCatching {
            val o = JSONObject(json)
            DeviceInfo(
                state = o.optInt("state", 0),
                key = o.optString("key", ""),
                mac = o.optString("mac", ""),
                support5g = o.optInt("5g", 1),
                frequency = o.optInt("frequency", -1),
                catShare = o.optInt("catShare", 0)
            )
        }.getOrNull()
    }
}

/**
 * 发送端写入 P2P 特征的 JSON（ssid / psk / mac 已在 [MtaGattServer] 中用 ECDH 会话密钥解密）。
 * 注意：ssid/psk/mac 的密文格式 = Base64( AES-CTR( sessionKey, IV=0102030405060708, UTF-8 明文 ) )
 */
data class P2pInfo(
    val id: String? = null,
    val ssid: String? = null,
    val psk: String? = null,
    val mac: String? = null,
    val port: Int = 0,
    val freq: Int = 0,
    val host: String? = null,
    val key: String? = null,
    val catShare: Int = 0
)

/**
 * WebSocket 文本帧信封：`type:seq:name[?payloadJSON]`
 * 例：`action:0:versionNegotiation?{"versions":[1],"version":1}`、
 *     `ack:0:versionNegotiation?{"version":1,"threadLimit":5}`、
 *     `action:1:sendRequest?{...}`、`ack:1:sendRequest`
 */
data class WsMessage(
    val type: String,
    val seq: Int,
    val name: String,
    val payload: JSONObject? = null
) {
    fun serialize(): String {
        val head = "$type:$seq:$name"
        return if (payload != null) "$head?$payload" else head
    }

    companion object {
        fun parse(raw: String): WsMessage? {
            val s = raw.trim()
            if (s.isEmpty()) return null

            // MTA 标准格式以 '?' 分隔 header 与 JSON payload；
            // 若无 '?'，则兼容旧假设的第三处 ':'（仅当其后是 '{' 时）。
            val q = s.indexOf('?')
            val head: String
            var body: String? = null
            if (q >= 0) {
                head = s.substring(0, q)
                body = s.substring(q + 1)
            } else {
                val p1 = s.indexOf(':')
                if (p1 <= 0) return null
                val p2 = s.indexOf(':', p1 + 1)
                if (p2 <= p1 + 1) return null
                val p3 = s.indexOf(':', p2 + 1)
                if (p3 > p2 && p3 + 1 < s.length && s[p3 + 1] == '{') {
                    head = s.substring(0, p3)
                    body = s.substring(p3 + 1)
                } else {
                    head = s
                }
            }

            val p1 = head.indexOf(':')
            if (p1 <= 0) return null
            val p2 = head.indexOf(':', p1 + 1)
            if (p2 <= p1 + 1) return null

            val type = head.substring(0, p1)
            val seq = head.substring(p1 + 1, p2).toIntOrNull() ?: return null
            val name = head.substring(p2 + 1)
            if (name.isEmpty()) return null

            val payload = body?.takeIf { it.isNotEmpty() }?.let {
                runCatching { JSONObject(it) }.getOrNull()
            }
            return WsMessage(type, seq, name, payload)
        }
    }
}
