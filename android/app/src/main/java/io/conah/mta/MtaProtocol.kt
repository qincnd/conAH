package io.conah.mta

import org.json.JSONObject
import java.util.UUID

/**
 * 互传联盟（MTA / MiShare）协议常量与兼容解析辅助。
 *
 * 已确认（来自公开逆向文章与 CatShare 资料）：
 *  - BLE 广播服务 UUID : 00003331-0000-1000-8000-008123456789
 *  - GATT 服务 UUID    : 00009955-0000-1000-8000-00805f9b34fb
 *  - STATUS 特征 (read): 00009954-0000-1000-8000-00805f9b34fb  → JSON DeviceInfo
 *  - P2P    特征(write): 00009953-0000-1000-8000-00805f9b34fb  → JSON P2pInfo
 *  - WebSocket 路径     : /websocket（wss，自签名证书）
 *  - 下载              : GET /download?taskId=X → ZIP 流
 *  - WS 文本帧格式      : type:seq:name[:payloadJSON]，type ∈ {action, ack}
 *  - 消息名             : versionNegotiation / sendRequest / status
 *
 * 未完全确认（对照 CatShare 源码核实；这里的多个候选键 + 日志可兼容不同实现）：
 *  - sendRequest payload 的准确 JSON 键名
 *  - versionNegotiation / ack 是否携带 payload
 *  - status 消息 payload 的准确键名
 */
object MtaProtocol {

    // ---- BLE ----
    val ADV_SERVICE_UUID: UUID = UUID.fromString("00003331-0000-1000-8000-008123456789")
    // 与 CatShare 一致：主广播用 0x01ff 通用 MTA 品牌段，扫描响应用 0xFFFF 携带设备名
    val ADV_META_UUID: UUID = UUID.fromString("000001ff-0000-1000-8000-00805f9b34fb")
    val SCAN_NAME_UUID: UUID = UUID.fromString("0000ffff-0000-1000-8000-00805f9b34fb")
    val GATT_SERVICE_UUID: UUID = UUID.fromString("00009955-0000-1000-8000-00805f9b34fb")
    val CHAR_STATUS_UUID: UUID = UUID.fromString("00009954-0000-1000-8000-00805f9b34fb")
    val CHAR_P2P_UUID: UUID = UUID.fromString("00009953-0000-1000-8000-00805f9b34fb")

    /** 进程内稳定的 2 字节随机短 ID（主广播 0x01ff、扫描响应 0xFFFF、P2pInfo.id、sendRequest.senderId 共用） */
    val SENDER_ID_BYTES: ByteArray = ByteArray(2).also {
        java.security.SecureRandom().nextBytes(it)
    }

    val SENDER_ID_HEX: String
        get() = String.format(
            "%02x%02x",
            SENDER_ID_BYTES[0].toInt() and 0xFF,
            SENDER_ID_BYTES[1].toInt() and 0xFF
        )

    /**
     * 构造 MTA Scan Response 中的 0xFFFF Service Data（27 字节，实测与 HyperOS 对齐）：
     *   [0..7]   8 字节保留（全 0）
     *   [8..9]   2 字节设备/会话短 ID（与主广播 0x1b1e 前 2 字节一致）
     *   [10..25] 16 字节 UTF-8 设备名（不足补 0；超出按 UTF-8 字符边界截断）
     *   [26]     1 字节结束标志（0x01）
     */
    fun buildScanResponseNameData(deviceName: String, senderId2: ByteArray): ByteArray {
        val out = ByteArray(27)
        if (senderId2.size >= 2) {
            out[8] = senderId2[0]
            out[9] = senderId2[1]
        }
        val nameBytes = truncateUtf8(deviceName.trim(), 16)
        System.arraycopy(nameBytes, 0, out, 10, nameBytes.size)
        out[26] = 0x01
        return out
    }

    /**
     * 构造主广播中的 0x1b1e Service Data（6 字节）：
     *   [0..1] 与 0xFFFF 中相同的 2 字节短 ID，[2..5] 保留全 0。
     */
    fun buildAdvMetaData(senderId2: ByteArray): ByteArray {
        val out = ByteArray(6)
        if (senderId2.size >= 2) {
            out[0] = senderId2[0]
            out[1] = senderId2[1]
        }
        return out
    }

    /** 从扫描到的 0xFFFF Service Data 解析 UTF-8 设备名（去掉尾部 \0 及控制字符如 0x09）。 */
    fun parseScanResponseName(data: ByteArray?, fallback: String? = null): String {
        if (data != null && data.size >= 12) {
            val end = minOf(data.size, 26)
            var last = end
            while (last > 10 && (data[last - 1].toInt() and 0xFF) < 0x20) {
                last--
            }
            if (last > 10) {
                val decoded = runCatching {
                    String(data, 10, last - 10, Charsets.UTF_8).trim()
                }.getOrNull()
                if (!decoded.isNullOrEmpty()) return decoded
            }
        }
        return fallback?.takeIf { it.isNotBlank() } ?: "MTA 设备"
    }

    private fun truncateUtf8(s: String, maxBytes: Int): ByteArray {
        val raw = s.toByteArray(Charsets.UTF_8)
        if (raw.size <= maxBytes) return raw
        var len = maxBytes
        // 避免截断多字节 UTF-8 字符中间（跳过 continuation byte 10xxxxxx）
        while (len > 0 && (raw[len].toInt() and 0xC0) == 0x80) len--
        return raw.copyOf(len)
    }

    // ---- HTTP / WebSocket ----
    const val WS_PATH = "/websocket"
    const val DOWNLOAD_PATH = "/download"

    // ---- DeviceInfo ----
    /** DeviceInfo.state：0 表示设备就绪、可接收 */
    const val STATE_READY = 0

    /**
     * DeviceInfo.catShare：
     * 0 表示"非 CatShare 专有能力"的 MTA 实现，避免 CatShare 对端启用仅限双方 CatShare 的扩展行为
     * （例如把文本直接写进剪贴板）。Xiaomi 发送端会忽略该字段。
     */
    const val CAT_SHARE_FLAG = 0

    // ---- 超时 ----
    const val CONNECT_TIMEOUT_MS = 15_000
    const val P2P_TIMEOUT_MS = 45_000L

    // ---- sendRequest payload 键名候选 ----
    val TASK_ID_KEYS = listOf("taskId", "task_id", "taskID", "id")
    val TASK_ID_NESTED_KEYS = listOf("taskInfo", "task", "info")
    val TEXT_KEYS = listOf("catShareText", "text", "textContent")
    val FILE_NAME_KEYS = listOf("fileNames", "filenames", "names", "fileNameList")
    val SINGLE_FILE_NAME_KEYS = listOf("fileName", "filename", "name")

    /**
     * 从 sendRequest payload 中尽力提取 taskId：
     * 先试常见键，再试嵌套对象，最后遍历所有含 "task"+"id" 的键。
     */
    fun pickTaskId(payload: JSONObject?, fallback: String?): String? {
        if (payload != null) {
            for (k in TASK_ID_KEYS) {
                if (payload.has(k) && !payload.isNull(k)) {
                    val v = payload.opt(k)?.toString()
                    if (!v.isNullOrBlank() && v != "null") return v
                }
            }
            for (nk in TASK_ID_NESTED_KEYS) {
                val nested = payload.optJSONObject(nk) ?: continue
                for (k in TASK_ID_KEYS) {
                    if (nested.has(k) && !nested.isNull(k)) {
                        val v = nested.opt(k)?.toString()
                        if (!v.isNullOrBlank() && v != "null") return v
                    }
                }
            }
            val it = payload.keys()
            while (it.hasNext()) {
                val k = it.next()
                val lk = k.lowercase()
                if (lk.contains("task") && lk.contains("id")) {
                    val v = payload.opt(k)?.toString()
                    if (!v.isNullOrBlank() && v != "null") return v
                }
            }
        }
        return fallback
    }

    fun pickText(payload: JSONObject?): String? {
        payload ?: return null
        for (k in TEXT_KEYS) {
            if (payload.has(k) && !payload.isNull(k)) {
                val s = payload.optString(k, "")
                if (s.isNotEmpty()) return s
            }
        }
        return null
    }

    fun pickFileNames(payload: JSONObject?): List<String> {
        payload ?: return emptyList()
        for (k in FILE_NAME_KEYS) {
            val arr = payload.optJSONArray(k) ?: continue
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "")
                if (s.isNotEmpty()) out.add(s)
            }
            if (out.isNotEmpty()) return out
        }
        for (k in SINGLE_FILE_NAME_KEYS) {
            if (payload.has(k) && !payload.isNull(k)) {
                val s = payload.optString(k, "")
                if (s.isNotEmpty()) return listOf(s)
            }
        }
        return emptyList()
    }
}
