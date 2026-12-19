package io.conah.mta

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * ConAH 局域网配对与共享剪贴板 HTTP/JSON 服务（零第三方依赖）：
 *  - 默认监听 0.0.0.0:49315，兼容个人热点 (wlan2)、Wi-Fi LAN (含 10.x/172.x/192.168.x) 与本机 loopback。
 *  - 集成 UDP 49317 自动发现（LanDiscovery）：切 Wi-Fi / 热点后自动刷新已配对设备最新 IP。
 *  - 同时支持纯文本与图片（PNG/JPEG）双向剪贴板同步，带哈希去重防乒乓。
 *  - 支持独立剪贴板开关（不关闭文件互传）。
 */
class ClipSyncServer(
    private val context: Context,
    private val port: Int = DEFAULT_PORT,
    private val deviceNameProvider: () -> String,
    private val macProvider: () -> String?,
    private val bleStateProvider: () -> String,
    private val autoAcceptProvider: () -> Boolean,
    private val clipSyncProvider: () -> Boolean,
    private val onClipSyncChanged: (Boolean) -> Unit,
    private val onReloadRequested: () -> Unit
) {
    companion object {
        const val DEFAULT_PORT = 49315
        private const val MAX_TEXT_BYTES = 256 * 1024
        private const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
        private const val MAX_HTTP_BODY_BYTES = 12 * 1024 * 1024
        private const val PAIR_TTL_MS = 5 * 60 * 1000L
        private const val MAX_IMAGE_DIM = 2560

        @Volatile
        var activeInstance: ClipSyncServer? = null
            private set

        fun pairedSnapshot(): List<PairedDevice> =
            activeInstance?.paired?.toList() ?: emptyList()

        fun discoveredSnapshot(): List<LanDiscovery.DiscoveredPeer> =
            activeInstance?.lanDiscovery?.snapshot() ?: emptyList()

        fun pairedCount(): Int =
            activeInstance?.paired?.count { it.clipSync } ?: 0

        fun listLocalIpsStatic(): List<String> {
            val out = ArrayList<String>()
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return out
                while (ifaces.hasMoreElements()) {
                    val nif = ifaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val name = nif.name.lowercase()
                    if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("dummy") || name.startsWith("tun")) continue
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val a = addrs.nextElement()
                        if (a is Inet4Address && !a.isLoopbackAddress) {
                            val ip = a.hostAddress ?: continue
                            if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                                if (!out.contains(ip)) out.add(ip)
                            }
                        }
                    }
                }
            }
            return out
        }
    }

    data class PairedDevice(
        val id: String,
        var name: String,
        val type: String, // "windows" | "android"
        var host: String,
        var port: Int,
        val token: String,
        var clipSync: Boolean = true,
        var lastSeen: Long = 0L
    ) {
        fun toJson(includeToken: Boolean = true): JSONObject = JSONObject()
            .put("id", id)
            .put("name", name)
            .put("type", type)
            .put("host", host)
            .put("port", port)
            .put("clipSync", clipSync)
            .put("lastSeen", lastSeen)
            .apply { if (includeToken) put("token", token) }

        companion object {
            fun fromJson(o: JSONObject): PairedDevice? {
                val id = o.optString("id", "").trim()
                val token = o.optString("token", "").trim()
                if (id.isEmpty() || token.isEmpty()) return null
                return PairedDevice(
                    id = id,
                    name = o.optString("name", id),
                    type = o.optString("type", "android"),
                    host = o.optString("host", ""),
                    port = o.optInt("port", DEFAULT_PORT),
                    token = token,
                    clipSync = o.optBoolean("clipSync", true),
                    lastSeen = o.optLong("lastSeen", 0L)
                )
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "conah-sync").apply { isDaemon = true }
    }
    private val paired = CopyOnWriteArrayList<PairedDevice>()
    private val pairedFile = File(context.filesDir, "paired.json")
    private val prefs = context.getSharedPreferences(MtaForegroundService.PREFS, Context.MODE_PRIVATE)
    private val rng = SecureRandom()

    private val deviceId: String by lazy {
        val existing = prefs.getString("sync_device_id", null)
        if (!existing.isNullOrBlank()) existing
        else {
            val b = ByteArray(6).also { rng.nextBytes(it) }
            val id = b.joinToString("") { "%02x".format(it) }
            prefs.edit().putString("sync_device_id", id).apply()
            id
        }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var lanDiscovery: LanDiscovery? = null

    @Volatile
    private var running = false

    @Volatile
    private var pairingCode: String = ""

    @Volatile
    private var pairingExpiresAt: Long = 0L

    @Volatile
    private var lastClipKind: String = "text"

    @Volatile
    private var lastClipText: String = ""

    @Volatile
    private var lastClipHash: String = ""

    @Volatile
    private var lastClipSource: String = ""

    @Volatile
    private var lastClipTs: Long = 0L

    @Volatile
    private var daemonPid: Int = 0

    @Volatile
    private var daemonUid: Int = -1

    @Volatile
    private var daemonSource: String = ""

    @Volatile
    private var daemonLastSeenMs: Long = 0L

    fun isDaemonAlive(): Boolean =
        daemonLastSeenMs > 0L && (System.currentTimeMillis() - daemonLastSeenMs) < 35_000L

    fun daemonSourceLabel(): String = daemonSource.ifEmpty { "unknown" }

    fun daemonUidValue(): Int = daemonUid

    fun syncPortValue(): Int = port

    fun localDeviceId(): String = deviceId

    fun isPaired(id: String): Boolean = paired.any { it.id.equals(id, ignoreCase = true) }

    fun acceptBlePair(
        peerId: String,
        peerName: String,
        peerType: String,
        peerHost: String,
        peerPort: Int,
        token: String
    ) {
        val dev = PairedDevice(
            id = peerId,
            name = peerName.ifBlank { peerId },
            type = peerType.ifBlank { "android" },
            host = peerHost,
            port = if (peerPort in 1..65535) peerPort else DEFAULT_PORT,
            token = token,
            clipSync = true,
            lastSeen = System.currentTimeMillis()
        )
        upsertPaired(dev)
        log("蓝牙配对已保存: ${dev.name} (id=${dev.id}, ip=${dev.host.ifBlank { "纯蓝牙" }})")
    }

    fun onBleTextReceived(peerId: String, token: String, sourceName: String, text: String) {
        val peer = paired.firstOrNull { it.id.equals(peerId, ignoreCase = true) && it.token == token }
        if (peer == null) {
            log("忽略未授权蓝牙剪贴板 (peerId=$peerId)")
            return
        }
        if (!clipSyncProvider() || !peer.clipSync) return
        if (text.isEmpty() || text.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES) return
        val hash = "txt:" + sha256Hex(text.toByteArray(Charsets.UTF_8))
        if (hash == lastClipHash) return
        lastClipKind = "text"
        lastClipText = text
        lastClipHash = hash
        lastClipSource = sourceName.ifBlank { peer.name }
        lastClipTs = System.currentTimeMillis()
        peer.lastSeen = lastClipTs
        writeSystemClipboardText(text)
        log("收到蓝牙剪贴板 ← ${lastClipSource} (${text.length}字): ${text.take(40).replace('\n', ' ')}")
    }

    fun currentDeviceName(): String = deviceNameProvider()

    fun currentLocalIps(): List<String> = listLocalIps()

    fun currentPairingCode(): String = ensurePairingCode(false)

    fun currentPairingExpiresAt(): Long = pairingExpiresAt

    fun refreshPairingCode(): String = ensurePairingCode(true)

    fun triggerLanScan() { lanDiscovery?.triggerProbe() }

    fun lastClipInfo(): Triple<String, String, Long> = Triple(lastClipSource, lastClipText, lastClipTs)

    fun updatePeerSync(peerId: String, enabled: Boolean) {
        val peer = paired.firstOrNull { it.id == peerId } ?: return
        peer.clipSync = enabled
        savePaired()
        ClipTileService.requestRefresh(context)
    }

    fun removePeer(peerId: String): Boolean {
        val removed = paired.removeIf { it.id == peerId }
        if (removed) {
            savePaired()
            ClipTileService.requestRefresh(context)
        }
        return removed
    }

    fun broadcastTextAsync(text: String, onDone: (Int) -> Unit) {
        pool.execute {
            lastClipKind = "text"
            lastClipText = text
            lastClipHash = "txt:" + sha256Hex(text.toByteArray(Charsets.UTF_8))
            lastClipSource = deviceNameProvider()
            lastClipTs = System.currentTimeMillis()
            writeSystemClipboardText(text)
            val sent = broadcastText(text, null)
            mainHandler.post { onDone(sent) }
        }
    }

    fun connectPeerAsync(host: String, peerPort: Int, code: String, onDone: (Boolean, String) -> Unit) {
        pool.execute {
            val reqBody = JSONObject()
                .put("deviceId", deviceId)
                .put("deviceName", deviceNameProvider())
                .put("type", "android")
                .put("port", port)
                .put("code", code)
            val res = httpPostJson("http://$host:$peerPort/api/pair/request", reqBody, null)
            if (res == null || !res.optBoolean("ok", false)) {
                val err = res?.optString("error", "connection failed") ?: "connection failed"
                mainHandler.post { onDone(false, err) }
                return@execute
            }
            val dev = PairedDevice(
                id = res.optString("deviceId", host),
                name = res.optString("deviceName", host),
                type = res.optString("type", "windows"),
                host = host,
                port = res.optInt("port", peerPort),
                token = res.optString("token", ""),
                clipSync = true,
                lastSeen = System.currentTimeMillis()
            )
            upsertPaired(dev)
            log("主动配对成功: ${dev.name} ($host:${dev.port})")
            mainHandler.post { onDone(true, dev.name) }
        }
    }

    private fun log(msg: String) = ConahLog.d(context, "[SYNC] $msg")

    fun start() {
        if (running) return
        loadPaired()
        ensurePairingCode(false)
        try {
            val srv = ServerSocket()
            srv.reuseAddress = true
            srv.bind(InetSocketAddress("0.0.0.0", port))
            serverSocket = srv
            running = true
            activeInstance = this
            pool.execute { acceptLoop(srv) }

            val disc = LanDiscovery(
                context = context,
                deviceId = deviceId,
                deviceNameProvider = deviceNameProvider,
                syncPort = port,
                onPeerDiscovered = { peer -> onLanPeerSeen(peer) }
            )
            disc.start()
            lanDiscovery = disc

            log("配对与剪贴板服务已监听 0.0.0.0:$port (deviceId=$deviceId, 已配对=${paired.size})")
        } catch (t: Throwable) {
            log("启动失败: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    fun stop() {
        running = false
        if (activeInstance === this) activeInstance = null
        runCatching { lanDiscovery?.stop() }
        lanDiscovery = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { pool.shutdownNow() }
    }

    /** 供 ShareActivity 在分享文本时直接推送到指定已配对设备的剪贴板 */
    fun sendTextToPeerAsync(peerId: String, text: String, onDone: (Boolean, String) -> Unit) {
        pool.execute {
            val peer = paired.firstOrNull { it.id == peerId }
            if (peer == null) {
                mainHandler.post { onDone(false, "未找到该已配对设备") }
                return@execute
            }
            lastClipKind = "text"
            lastClipText = text
            lastClipHash = "txt:" + sha256Hex(text.toByteArray(Charsets.UTF_8))
            lastClipSource = deviceNameProvider()
            lastClipTs = System.currentTimeMillis()
            val sent = broadcastText(text, peerId)
            val msg = if (sent > 0) "已发送到 ${peer.name} 剪贴板" else "发送失败，请确认 ${peer.name} 在线且同网段"
            mainHandler.post { onDone(sent > 0, msg) }
        }
    }

    private fun onLanPeerSeen(dp: LanDiscovery.DiscoveredPeer) {
        val existing = paired.firstOrNull { it.id == dp.id } ?: return
        var dirty = false
        if (dp.host.isNotBlank() && existing.host != dp.host) {
            log("局域网自动发现更新地址: ${existing.name} ${existing.host} → ${dp.host}:${dp.port}")
            existing.host = dp.host
            dirty = true
        }
        if (dp.port in 1024..65535 && existing.port != dp.port) {
            existing.port = dp.port
            dirty = true
        }
        existing.lastSeen = dp.lastSeen
        if (dirty) savePaired()
    }

    // ---------------- 配对码 & 存储 ----------------

    @Synchronized
    private fun ensurePairingCode(forceNew: Boolean): String {
        val now = System.currentTimeMillis()
        if (forceNew || pairingCode.isEmpty() || now >= pairingExpiresAt) {
            val n = rng.nextInt(900_000) + 100_000
            pairingCode = n.toString()
            pairingExpiresAt = now + PAIR_TTL_MS
        }
        return pairingCode
    }

    @Synchronized
    private fun loadPaired() {
        paired.clear()
        if (!pairedFile.exists()) return
        runCatching {
            val arr = JSONArray(pairedFile.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                PairedDevice.fromJson(o)?.let { paired.add(it) }
            }
        }.onFailure { log("读取 paired.json 失败: ${it.message}") }
    }

    @Synchronized
    private fun savePaired() {
        runCatching {
            val arr = JSONArray()
            paired.forEach { arr.put(it.toJson(includeToken = true)) }
            val tmp = File(context.filesDir, "paired.json.tmp")
            tmp.writeText(arr.toString(2), Charsets.UTF_8)
            tmp.renameTo(pairedFile)
        }.onFailure { log("写入 paired.json 失败: ${it.message}") }
    }

    private fun upsertPaired(d: PairedDevice) {
        val existing = paired.firstOrNull { it.id == d.id }
        if (existing != null) paired.remove(existing)
        paired.add(d)
        savePaired()
        ClipTileService.requestRefresh(context)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun randomToken(): String =
        ByteArray(16).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun listLocalIps(): List<String> {
        val out = ArrayList<String>()
        runCatching {
            val nics = NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
            for (nic in nics) {
                if (!nic.isUp || nic.isLoopback) continue
                val n = nic.name.lowercase()
                if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("dummy") || n.startsWith("tun")) {
                    continue
                }
                for (addr in nic.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { out.add(it) }
                    }
                }
            }
        }
        return out.distinct()
    }

    // ---------------- HTTP 服务循环 ----------------

    private fun acceptLoop(srv: ServerSocket) {
        while (running && !srv.isClosed) {
            val sock = try {
                srv.accept()
            } catch (_: Throwable) {
                break
            }
            pool.execute { handleSocket(sock) }
        }
    }

    private fun handleSocket(sock: Socket) {
        try {
            sock.soTimeout = 15_000
            val remoteIp = sock.inetAddress.hostAddress ?: ""
            val isLoopback = sock.inetAddress.isLoopbackAddress
            val input = BufferedInputStream(sock.inputStream, 32 * 1024)
            val reqLine = readLine(input) ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')

            var contentLen = 0
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                if (i > 0) {
                    val k = line.substring(0, i).trim().lowercase()
                    val v = line.substring(i + 1).trim()
                    headers[k] = v
                    if (k == "content-length") contentLen = v.toIntOrNull() ?: 0
                }
            }

            if (contentLen > MAX_HTTP_BODY_BYTES) {
                sendJson(sock, 413, JSONObject().put("ok", false).put("error", "payload too large"))
                return
            }
            val bodyBytes = if (contentLen > 0) readExact(input, contentLen) else ByteArray(0)
            val bodyText = String(bodyBytes, Charsets.UTF_8)

            if (path.startsWith("/internal/")) {
                if (!isLoopback) {
                    sendJson(sock, 403, JSONObject().put("ok", false).put("error", "loopback only"))
                    return
                }
                handleInternal(sock, method, path, bodyText)
                return
            }

            when {
                method == "GET" && path == "/api/info" -> {
                    sendJson(
                        sock, 200, JSONObject()
                            .put("ok", true)
                            .put("deviceId", deviceId)
                            .put("deviceName", deviceNameProvider())
                            .put("type", "android")
                            .put("port", port)
                            .put("imageSync", true)
                            .put("pairingActive", System.currentTimeMillis() < pairingExpiresAt)
                    )
                }
                method == "POST" && path == "/api/pair/request" -> handlePairRequest(sock, remoteIp, bodyText)
                method == "POST" && path == "/api/clip/push" -> handleClipPush(sock, remoteIp, headers, bodyText)
                method == "GET" && path == "/api/clip/latest" -> handleClipLatest(sock, headers)
                else -> sendJson(sock, 404, JSONObject().put("ok", false).put("error", "not found"))
            }
        } catch (t: Throwable) {
            log("请求处理异常: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            runCatching { sock.close() }
        }
    }

    private fun handlePairRequest(sock: Socket, remoteIp: String, body: String) {
        val o = runCatching { JSONObject(body) }.getOrNull()
        if (o == null) {
            sendJson(sock, 400, JSONObject().put("ok", false).put("error", "invalid json"))
            return
        }
        val code = o.optString("code", "").trim()
        val now = System.currentTimeMillis()
        if (pairingCode.isEmpty() || now >= pairingExpiresAt || code != pairingCode) {
            log("配对拒绝来自 $remoteIp: 配对码无效或已过期")
            sendJson(sock, 403, JSONObject().put("ok", false).put("error", "invalid or expired pairing code"))
            return
        }
        val peerId = o.optString("deviceId", "").trim()
        val peerName = o.optString("deviceName", "未知设备").trim().ifEmpty { "未知设备" }
        val peerType = o.optString("type", "windows").trim().ifEmpty { "windows" }
        val peerPort = o.optInt("port", DEFAULT_PORT)
        val peerHost = o.optString("host", "").trim().ifEmpty { remoteIp }
        if (peerId.isEmpty()) {
            sendJson(sock, 400, JSONObject().put("ok", false).put("error", "missing deviceId"))
            return
        }

        val token = randomToken()
        val dev = PairedDevice(
            id = peerId,
            name = peerName,
            type = peerType,
            host = peerHost,
            port = peerPort,
            token = token,
            clipSync = true,
            lastSeen = now
        )
        upsertPaired(dev)
        log("配对成功: name=$peerName id=$peerId addr=$peerHost:$peerPort type=$peerType")

        sendJson(
            sock, 200, JSONObject()
                .put("ok", true)
                .put("token", token)
                .put("deviceId", deviceId)
                .put("deviceName", deviceNameProvider())
                .put("type", "android")
                .put("port", port)
        )
    }

    private fun authPeer(headers: Map<String, String>, remoteIp: String): PairedDevice? {
        val tok = headers["x-conah-token"]?.trim() ?: return null
        if (tok.isEmpty()) return null
        val peer = paired.firstOrNull { it.token == tok } ?: return null
        if (remoteIp.isNotEmpty() && remoteIp != "127.0.0.1" && peer.host != remoteIp) {
            peer.host = remoteIp
            savePaired()
        }
        peer.lastSeen = System.currentTimeMillis()
        return peer
    }

    private fun handleClipPush(sock: Socket, remoteIp: String, headers: Map<String, String>, body: String) {
        val peer = authPeer(headers, remoteIp)
        if (peer == null) {
            sendJson(sock, 401, JSONObject().put("ok", false).put("error", "unauthorized"))
            return
        }
        if (!clipSyncProvider() || !peer.clipSync) {
            sendJson(sock, 200, JSONObject().put("ok", true).put("ignored", "sync disabled"))
            return
        }
        val o = runCatching { JSONObject(body) }.getOrNull() ?: run {
            sendJson(sock, 400, JSONObject().put("ok", false).put("error", "invalid json"))
            return
        }
        val kind = o.optString("kind", "text").lowercase()
        if (kind == "image") {
            val b64 = o.optString("imageBase64", "")
            val raw = runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
            if (raw == null || raw.isEmpty() || raw.size > MAX_IMAGE_BYTES) {
                sendJson(sock, 400, JSONObject().put("ok", false).put("error", "invalid or oversized image"))
                return
            }
            val pngBytes = normalizeToPng(raw) ?: raw
            val hash = "img:" + sha256Hex(pngBytes)
            if (hash == lastClipHash) {
                sendJson(sock, 200, JSONObject().put("ok", true).put("dedup", true))
                return
            }
            lastClipKind = "image"
            lastClipText = "[图片 · ${pngBytes.size / 1024} KB]"
            lastClipHash = hash
            lastClipSource = peer.name
            lastClipTs = System.currentTimeMillis()

            writeSystemClipboardImage(pngBytes, hash.substringAfter("img:").take(12))
            log("收到剪贴板图片 ← ${peer.name} (${pngBytes.size / 1024} KB)")
            sendJson(sock, 200, JSONObject().put("ok", true).put("hash", hash).put("kind", "image"))
            return
        }

        val text = o.optString("text", "")
        if (text.isEmpty() || text.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES) {
            sendJson(sock, 400, JSONObject().put("ok", false).put("error", "empty or too large"))
            return
        }
        val hash = "txt:" + sha256Hex(text.toByteArray(Charsets.UTF_8))
        if (hash == lastClipHash) {
            sendJson(sock, 200, JSONObject().put("ok", true).put("dedup", true))
            return
        }
        lastClipKind = "text"
        lastClipText = text
        lastClipHash = hash
        lastClipSource = peer.name
        lastClipTs = System.currentTimeMillis()

        writeSystemClipboardText(text)
        log("收到剪贴板 ← ${peer.name} (${text.length}字): ${text.take(40).replace('\n', ' ')}")
        sendJson(sock, 200, JSONObject().put("ok", true).put("hash", hash).put("kind", "text"))
    }

    private fun handleClipLatest(sock: Socket, headers: Map<String, String>) {
        if (authPeer(headers, "") == null) {
            sendJson(sock, 401, JSONObject().put("ok", false).put("error", "unauthorized"))
            return
        }
        sendJson(
            sock, 200, JSONObject()
                .put("ok", true)
                .put("kind", lastClipKind)
                .put("text", lastClipText)
                .put("hash", lastClipHash)
                .put("sourceName", lastClipSource)
                .put("ts", lastClipTs)
        )
    }

    // ---------------- 内部管理 API（KSU WebUI & ClipDaemon） ----------------

    private fun handleInternal(sock: Socket, method: String, path: String, body: String) {
        when {
            method == "GET" && path == "/internal/status" -> {
                val arr = JSONArray()
                paired.forEach { arr.put(it.toJson(includeToken = false)) }
                val pairedIds = paired.map { it.id }.toSet()
                val discArr = JSONArray()
                (lanDiscovery?.snapshot() ?: emptyList()).forEach { d ->
                    discArr.put(d.toJson().put("paired", d.id in pairedIds))
                }
                val logs = runCatching {
                    val f = File(context.filesDir, "mta.log")
                    if (f.exists()) f.readLines().takeLast(25) else emptyList()
                }.getOrDefault(emptyList())
                val logsArr = JSONArray().also { a -> logs.forEach { a.put(it) } }
                val ipsArr = JSONArray().also { a -> listLocalIps().forEach { a.put(it) } }
                sendJson(
                    sock, 200, JSONObject()
                        .put("ok", true)
                        .put("deviceId", deviceId)
                        .put("deviceName", deviceNameProvider())
                        .put("osMode", SystemEnv.osModeString(context))
                        .put("osModeConfig", prefs.getString(SystemEnv.KEY_OS_MODE, SystemEnv.MODE_AUTO) ?: SystemEnv.MODE_AUTO)
                        .put("romLabel", SystemEnv.romLabel())
                        .put("fileShareEnabled", SystemEnv.isFileShareEnabled(context))
                        .put("hasMiShare", SystemEnv.hasMiShareApp(context))
                        .put("authMode", SystemEnv.getAuthMode(context))
                        .put("moduleMode", SystemEnv.isModuleMode(context))
                        .put("rootFramework", SystemEnv.rootFrameworkLabel(context))
                        .put("hideIcon", SystemEnv.isHideIconEnabled(context))
                        .put("autoStart", SystemEnv.isAutoStartEnabled(context))
                        .put("daemonAlive", isDaemonAlive())
                        .put("daemonPid", daemonPid)
                        .put("daemonUid", daemonUid)
                        .put("daemonSource", daemonSource)
                        .put("daemonLastSeen", daemonLastSeenMs)
                        .put("shizukuInstalled", ShizukuHelper.isInstalled(context))
                        .put("shizukuAlive", ShizukuHelper.isAlive())
                        .put("shizukuGranted", ShizukuHelper.isPermissionGranted())
                        .put("hasRoot", ClipDaemonLauncher.hasRootBinary())
                        .put("adbCommand", ClipDaemonLauncher.buildAdbCopyCommand(port))
                        .put("mac", macProvider() ?: "")
                        .put("bleState", bleStateProvider())
                        .put("autoAccept", autoAcceptProvider())
                        .put("clipSync", clipSyncProvider())
                        .put("syncPort", port)
                        .put("ips", ipsArr)
                        .put("pairingCode", ensurePairingCode(false))
                        .put("pairingExpiresAt", pairingExpiresAt)
                        .put("lastClipKind", lastClipKind)
                        .put("lastClipText", lastClipText)
                        .put("lastClipSource", lastClipSource)
                        .put("lastClipTs", lastClipTs)
                        .put("paired", arr)
                        .put("discovered", discArr)
                        .put("logs", logsArr)
                )
            }
            method == "POST" && path == "/internal/discover/scan" -> {
                lanDiscovery?.triggerProbe()
                sendJson(sock, 200, JSONObject().put("ok", true))
            }
            method == "POST" && path == "/internal/clip/toggle" -> {
                val o = runCatching { JSONObject(body) }.getOrNull() ?: return sendJson(sock, 400, JSONObject().put("ok", false))
                val enabled = o.optBoolean("enabled", !clipSyncProvider())
                onClipSyncChanged(enabled)
                ClipTileService.requestRefresh(context)
                log("独立剪贴板同步开关 → ${if (enabled) "开启" else "关闭"}")
                sendJson(sock, 200, JSONObject().put("ok", true).put("clipSync", enabled))
            }
            method == "POST" && path == "/internal/pair/new" -> {
                val code = ensurePairingCode(true)
                log("生成新配对码: $code")
                sendJson(
                    sock, 200, JSONObject()
                        .put("ok", true)
                        .put("pairingCode", code)
                        .put("pairingExpiresAt", pairingExpiresAt)
                )
            }
            method == "POST" && path == "/internal/pair/connect" -> handleInternalPairConnect(sock, body)
            method == "POST" && path == "/internal/pair/update" -> {
                val o = runCatching { JSONObject(body) }.getOrNull() ?: return sendJson(sock, 400, JSONObject().put("ok", false))
                val id = o.optString("id", "")
                val peer = paired.firstOrNull { it.id == id } ?: return sendJson(sock, 404, JSONObject().put("ok", false).put("error", "not found"))
                if (o.has("name")) peer.name = o.optString("name", peer.name).trim().ifEmpty { peer.name }
                if (o.has("clipSync")) peer.clipSync = o.optBoolean("clipSync", peer.clipSync)
                savePaired()
                ClipTileService.requestRefresh(context)
                sendJson(sock, 200, JSONObject().put("ok", true).put("device", peer.toJson(false)))
            }
            method == "POST" && path == "/internal/pair/delete" -> {
                val o = runCatching { JSONObject(body) }.getOrNull() ?: return sendJson(sock, 400, JSONObject().put("ok", false))
                val id = o.optString("id", "")
                val removed = paired.removeIf { it.id == id }
                if (removed) {
                    savePaired()
                    ClipTileService.requestRefresh(context)
                }
                sendJson(sock, 200, JSONObject().put("ok", removed))
            }
            method == "POST" && path == "/internal/clip/send" -> {
                val o = runCatching { JSONObject(body) }.getOrNull() ?: return sendJson(sock, 400, JSONObject().put("ok", false))
                val text = o.optString("text", "")
                val targetId = o.optString("targetId", "").trim()
                if (text.isEmpty()) return sendJson(sock, 400, JSONObject().put("ok", false).put("error", "empty text"))
                lastClipKind = "text"
                lastClipText = text
                lastClipHash = "txt:" + sha256Hex(text.toByteArray(Charsets.UTF_8))
                lastClipSource = deviceNameProvider()
                lastClipTs = System.currentTimeMillis()
                writeSystemClipboardText(text)
                val sent = broadcastText(text, targetId.ifEmpty { null })
                sendJson(sock, 200, JSONObject().put("ok", true).put("sentCount", sent))
            }
            method == "POST" && path == "/internal/clip/local_changed" -> {
                handleInternalLocalChanged(sock, body)
            }
            method == "POST" && path == "/internal/clip/heartbeat" -> {
                val o = runCatching { JSONObject(body) }.getOrNull() ?: return sendJson(sock, 400, JSONObject().put("ok", false))
                daemonPid = o.optInt("pid", daemonPid)
                daemonUid = o.optInt("uid", daemonUid)
                daemonSource = o.optString("source", daemonSource).trim()
                daemonLastSeenMs = System.currentTimeMillis()
                sendJson(sock, 200, JSONObject().put("ok", true))
            }
            method == "POST" && path == "/internal/auth/launch" -> {
                val o = runCatching { JSONObject(body) }.getOrNull()
                val reqMode = o?.optString("mode", "")?.trim()?.lowercase()
                val ok = when (reqMode) {
                    SystemEnv.AUTH_ROOT -> ClipDaemonLauncher.launchViaRoot(context, port)
                    SystemEnv.AUTH_SHIZUKU -> ClipDaemonLauncher.launchViaShizuku(context, port)
                    else -> {
                        val res = ClipDaemonLauncher.ensureStarted(context)
                        res == "root" || res == "shizuku"
                    }
                }
                sendJson(
                    sock, 200, JSONObject()
                        .put("ok", ok)
                        .put("daemonAlive", isDaemonAlive())
                        .put("daemonSource", daemonSource)
                        .put("adbCommand", ClipDaemonLauncher.buildAdbCopyCommand(port))
                )
            }
            method == "POST" && path == "/internal/config/reload" -> {
                mainHandler.post { onReloadRequested() }
                sendJson(sock, 200, JSONObject().put("ok", true))
            }
            else -> sendJson(sock, 404, JSONObject().put("ok", false).put("error", "unknown internal path"))
        }
    }

    private fun handleInternalLocalChanged(sock: Socket, body: String) {
        val o = runCatching { JSONObject(body) }.getOrNull()
            ?: return sendJson(sock, 400, JSONObject().put("ok", false))
        val kind = o.optString("kind", "text").lowercase()

        if (kind == "image") {
            val b64 = o.optString("imageBase64", "")
            val raw = runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
            if (raw == null || raw.isEmpty() || raw.size > MAX_IMAGE_BYTES) {
                return sendJson(sock, 200, JSONObject().put("ok", true).put("ignored", "empty/large image"))
            }
            val pngBytes = normalizeToPng(raw) ?: raw
            val hash = "img:" + sha256Hex(pngBytes)
            if (hash == lastClipHash) {
                return sendJson(sock, 200, JSONObject().put("ok", true).put("dedup", true))
            }
            lastClipKind = "image"
            lastClipText = "[图片 · ${pngBytes.size / 1024} KB]"
            lastClipHash = hash
            lastClipSource = deviceNameProvider()
            lastClipTs = System.currentTimeMillis()
            if (!clipSyncProvider()) {
                return sendJson(sock, 200, JSONObject().put("ok", true).put("ignored", "sync disabled"))
            }
            val sent = broadcastImage(pngBytes, null)
            log("本机剪贴板图片变化 (${pngBytes.size / 1024} KB) → 已推送给 $sent 台设备")
            sendJson(sock, 200, JSONObject().put("ok", true).put("sentCount", sent))
            return
        }

        val text = o.optString("text", "")
        if (text.isEmpty() || text.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES) {
            return sendJson(sock, 200, JSONObject().put("ok", true).put("ignored", "empty/large"))
        }
        val hash = "txt:" + sha256Hex(text.toByteArray(Charsets.UTF_8))
        if (hash == lastClipHash) {
            return sendJson(sock, 200, JSONObject().put("ok", true).put("dedup", true))
        }
        lastClipKind = "text"
        lastClipText = text
        lastClipHash = hash
        lastClipSource = deviceNameProvider()
        lastClipTs = System.currentTimeMillis()
        if (!clipSyncProvider()) {
            return sendJson(sock, 200, JSONObject().put("ok", true).put("ignored", "sync disabled"))
        }
        val sent = broadcastText(text, null)
        log("本机剪贴板变化 (${text.length}字) → 已推送给 $sent 台设备")
        sendJson(sock, 200, JSONObject().put("ok", true).put("sentCount", sent))
    }

    private fun handleInternalPairConnect(sock: Socket, body: String) {
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return sendJson(sock, 400, JSONObject().put("ok", false))
        val host = o.optString("host", "").trim()
        val peerPort = o.optInt("port", DEFAULT_PORT)
        val code = o.optString("code", "").trim()
        if (host.isEmpty() || code.isEmpty()) {
            return sendJson(sock, 400, JSONObject().put("ok", false).put("error", "host 和配对码不能为空"))
        }
        val reqBody = JSONObject()
            .put("deviceId", deviceId)
            .put("deviceName", deviceNameProvider())
            .put("type", "android")
            .put("port", port)
            .put("code", code)
        val res = httpPostJson("http://$host:$peerPort/api/pair/request", reqBody, null)
        if (res == null || !res.optBoolean("ok", false)) {
            val err = res?.optString("error", "连接对端失败") ?: "连接对端失败"
            sendJson(sock, 502, JSONObject().put("ok", false).put("error", err))
            return
        }
        val dev = PairedDevice(
            id = res.optString("deviceId", host),
            name = res.optString("deviceName", host),
            type = res.optString("type", "windows"),
            host = host,
            port = res.optInt("port", peerPort),
            token = res.optString("token", ""),
            clipSync = true,
            lastSeen = System.currentTimeMillis()
        )
        upsertPaired(dev)
        log("主动配对成功: ${dev.name} ($host:${dev.port})")
        sendJson(sock, 200, JSONObject().put("ok", true).put("device", dev.toJson(false)))
    }

    private fun broadcastText(text: String, onlyTargetId: String?): Int {
        val targets = paired.filter {
            if (onlyTargetId != null) it.id == onlyTargetId else it.clipSync
        }
        val textBytes = text.toByteArray(Charsets.UTF_8).size
        var okCount = 0
        for (peer in targets) {
            var delivered = false
            if (peer.host.isNotBlank()) {
                val payload = JSONObject()
                    .put("kind", "text")
                    .put("text", text)
                    .put("sourceId", deviceId)
                    .put("sourceName", deviceNameProvider())
                    .put("ts", System.currentTimeMillis())
                val res = httpPostJson("http://${peer.host}:${peer.port}/api/clip/push", payload, peer.token)
                if (res != null && res.optBoolean("ok", false)) {
                    peer.lastSeen = System.currentTimeMillis()
                    delivered = true
                }
            }
            if (!delivered && textBytes <= BleProximityBridge.MAX_BLE_TEXT_BYTES) {
                if (BleProximityBridge.sendClipTextSync(peer.id, peer.token, text, deviceNameProvider())) {
                    peer.lastSeen = System.currentTimeMillis()
                    delivered = true
                }
            }
            if (delivered) okCount++
        }
        return okCount
    }

    private fun broadcastImage(pngBytes: ByteArray, onlyTargetId: String?): Int {
        val targets = paired.filter {
            if (onlyTargetId != null) it.id == onlyTargetId else it.clipSync
        }
        if (targets.isEmpty()) return 0
        val b64 = Base64.getEncoder().encodeToString(pngBytes)
        var okCount = 0
        for (peer in targets) {
            if (peer.host.isBlank()) continue
            val payload = JSONObject()
                .put("kind", "image")
                .put("mime", "image/png")
                .put("imageBase64", b64)
                .put("sourceId", deviceId)
                .put("sourceName", deviceNameProvider())
                .put("ts", System.currentTimeMillis())
            val res = httpPostJson(
                "http://${peer.host}:${peer.port}/api/clip/push",
                payload,
                peer.token,
                readTimeoutMs = 12_000
            )
            if (res != null && res.optBoolean("ok", false)) {
                peer.lastSeen = System.currentTimeMillis()
                okCount++
            }
        }
        return okCount
    }

    private fun normalizeToPng(raw: ByteArray): ByteArray? = runCatching {
        val isPng = raw.size >= 8 &&
            raw[0] == 0x89.toByte() && raw[1] == 0x50.toByte() &&
            raw[2] == 0x4E.toByte() && raw[3] == 0x47.toByte()
        if (isPng && raw.size <= 4 * 1024 * 1024) return raw

        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        var sample = 1
        while (opts.outWidth / sample > MAX_IMAGE_DIM || opts.outHeight / sample > MAX_IMAGE_DIM) {
            sample *= 2
        }
        val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size, decOpts) ?: return null
        try {
            val bo = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, bo)
            bo.toByteArray()
        } finally {
            bmp.recycle()
        }
    }.getOrNull()

    private fun httpPostJson(
        urlStr: String,
        body: JSONObject,
        token: String?,
        readTimeoutMs: Int = 4000
    ): JSONObject? = runCatching {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 3000
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (!token.isNullOrEmpty()) setRequestProperty("X-ConAH-Token", token)
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: return null
        JSONObject(text)
    }.onFailure { log("HTTP POST 失败 $urlStr: ${it.javaClass.simpleName}: ${it.message}") }.getOrNull()

    private fun writeSystemClipboardText(text: String) {
        mainHandler.post {
            runCatching {
                val cm = context.getSystemService(ClipboardManager::class.java) ?: return@runCatching
                cm.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.app_name), text))
            }.onFailure { log("写入系统剪贴板失败: ${it.message}") }
        }
    }

    private fun writeSystemClipboardImage(pngBytes: ByteArray, shortHash: String) {
        val cacheDir = ClipImageProvider.cacheDir(context)
        val fileName = "clip_$shortHash.png"
        val outFile = File(cacheDir, fileName)
        runCatching {
            outFile.writeBytes(pngBytes)
            // 仅保留最近 5 张缓存图片，防止占用空间
            cacheDir.listFiles()
                ?.filter { it.name.startsWith("clip_") && it.name.endsWith(".png") }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(5)
                ?.forEach { runCatching { it.delete() } }
        }.onFailure {
            log("缓存剪贴板图片失败: ${it.message}")
            return
        }
        val uri = ClipImageProvider.uriForFile(fileName)
        mainHandler.post {
            runCatching {
                val cm = context.getSystemService(ClipboardManager::class.java) ?: return@runCatching
                cm.setPrimaryClip(ClipData.newUri(context.contentResolver, context.getString(R.string.app_name), uri))
            }.onFailure { log("写入剪贴板图片 URI 失败: ${it.message}") }
        }
    }

    private fun sendJson(sock: Socket, code: Int, body: JSONObject) {
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            413 -> "Payload Too Large"
            502 -> "Bad Gateway"
            else -> "OK"
        }
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 $code $reason\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
        sock.outputStream.write(hdr.toByteArray(Charsets.US_ASCII))
        sock.outputStream.write(bytes)
        sock.outputStream.flush()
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

    private fun readExact(input: InputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(out, off, n - off)
            if (r < 0) break
            off += r
        }
        return if (off == n) out else out.copyOf(off)
    }
}
