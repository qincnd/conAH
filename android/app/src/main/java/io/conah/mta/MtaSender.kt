package io.conah.mta

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.net.Uri
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * MTA 发送端（AOSP → HyperOS / CatShare / 其他互传联盟设备），与 CatShare P2pSenderService 协议对齐：
 *  1. 启动临时自签名 TLS 服务端（同端口提供 /websocket 与 /download?taskId=...）
 *  2. 清理残留群组后创建 Wi-Fi Direct 群组（本机作为 GO，DIRECT-xxxxxxxx + 8 位 PSK，enablePersistentMode=false）；
 *     若个人热点占住 p2p0，自动通过模块 root 助手尝试复用活跃 SoftAP
 *  3. 读取建群后的实时 P2P MAC（优先 group.owner.deviceAddress / /sys/class/net/p2p0/address）
 *  4. 连接目标设备 GATT → 读 00009954 (DeviceInfo) → ECDH + AES-256-CTR (IV="0102030405060708") 加密
 *     标准 MTA v1 P2pInfo {id, ssid, psk, mac, port, key} → 写 00009953
 *  5. 接收端连入 WSS：
 *       >> action:0:versionNegotiation?{"version":1,"versions":[1]}
 *       << ack:0:versionNegotiation...
 *       >> action:1:sendRequest?{taskId,id,senderId,senderName,fileName,mimeType,fileCount,totalSize}
 *       << GET /download?taskId=...  (ZIP 内按 "0/filename" 格式打包，带精确 Content-Length)
 *       << action:99:status?{"type":1|3,"reason":...}
 *       >> ack:99:status
 *  6. 清理 P2P 群组与 TLS 服务。
 */
class MtaSender(
    private val context: Context,
    private val uris: List<Uri>,
    private val targetDevice: BluetoothDevice,
    private val senderName: String,
    private val onProgress: (String) -> Unit
) {
    private data class ShareItem(val uri: Uri, val name: String, val size: Long, val mimeType: String)

    private data class GroupInfo(
        val ssid: String,
        val psk: String,
        val freq: Int,
        val ownerMac: String?,
        val usingSoftAp: Boolean = false,
        val usingDualAp: Boolean = false
    )

    companion object {
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val ALPHABET = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    }

    private val cancelled = AtomicBoolean(false)
    private val transferDone = CountDownLatch(1)
    private val transferOk = AtomicBoolean(false)
    private val failReasonRef = AtomicReference<String?>(null)
    private val pool = Executors.newCachedThreadPool()

    private var serverSocket: SSLServerSocket? = null
    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var activeGatt: BluetoothGatt? = null
    private var createdP2pGroup = false
    private var createdDualAp = false
    private var tempZipFile: File? = null

    private fun log(msg: String) = ConahLog.d(context, "[SEND] $msg")

    private fun report(msg: String) {
        log(msg)
        onProgress(msg)
    }

    fun cancel() {
        cancelled.set(true)
        transferDone.countDown()
        cleanup()
    }

    fun run(): Boolean {
        val items = resolveItems(uris)
        if (items.isEmpty()) {
            report("没有可发送的文件")
            return false
        }
        val taskId = (SecureRandom().nextInt(900_000_000) + 100_000_000).toString()
        val totalSize = items.sumOf { it.size.coerceAtLeast(0L) }
        report("准备发送 ${items.size} 个文件 (${formatBytes(totalSize)})…")

        try {
            // 1. 启动临时自签名 TLS 服务端（随机端口）
            val srv = TlsSupport.newSelfSignedServerSocket(0)
            serverSocket = srv
            val port = srv.localPort
            log("TLS 服务端监听 :$port")

            pool.execute { acceptLoop(srv, items, taskId, totalSize) }

            // 2. 自动探测本机热点状态：
            //    - 若个人热点已开启：探测其 2.4GHz / 5GHz 频段，优先在另一频段拉起独立临时传输 AP (双 AP 并发，不断热点)；
            //      若第二 AP 启动失败，回退复用当前活跃个人热点。
            //    - 若未开热点：正常创建 Wi-Fi Direct (p2p0) 群组。
            report("正在准备直连网络…")
            val hs = RootWifiHelper.queryHotspotBand(context)
            val group = if (hs.active) {
                log("检测到本机活跃个人热点: iface=${hs.iface} freq=${hs.freqMhz}MHz band=${hs.band}G")
                startOppositeBandDualAp(hs) ?: queryActiveSoftApFallback()
            } else {
                createP2pGroup() ?: startOppositeBandDualAp(hs) ?: queryActiveSoftApFallback()
            }
            if (group == null) {
                report("创建直连热点失败（个人热点正占用 p2p0，且未能启动异频通道，请确认模块助手运行中）")
                return false
            }
            when {
                group.usingDualAp -> {
                    createdDualAp = true
                    val bandLabel = if (group.freq >= 5000) "5GHz" else "2.4GHz"
                    log("异频独立传输通道已建立: ssid=${group.ssid} freq=${group.freq}MHz bssid=${group.ownerMac}")
                    report("已开启 $bandLabel 独立通道 (${group.freq}MHz)，个人热点不受影响")
                }
                group.usingSoftAp -> {
                    log("复用活跃个人热点: ssid=${group.ssid} freq=${group.freq} passLen=${group.psk.length}")
                    report("正在复用当前热点与对方直连…")
                }
                else -> {
                    createdP2pGroup = true
                    log("P2P 群组已创建: ssid=${group.ssid} freq=${group.freq} ownerMac=${group.ownerMac} passLen=${group.psk.length}")
                }
            }

            // 3. 建群后再读取实时 P2P MAC（防止 Android P2P 随机 MAC 轮换导致发给对端旧 MAC）
            val myMac = resolveLiveP2pMac(group.ownerMac)
            log("发送端对外声明 P2P MAC: $myMac (senderId=${MtaProtocol.SENDER_ID_HEX})")

            // 4. BLE GATT 握手：读 00009954 → ECDH 加密 → 写标准 MTA v1 P2pInfo 到 00009953
            report("正在通过蓝牙与对方握手…")
            val gattOk = performGattHandshake(
                ssid = group.ssid,
                psk = group.psk,
                port = port,
                myMac = myMac
            )
            if (!gattOk) {
                report("蓝牙握手失败")
                return false
            }

            // 5. 等待接收端连入 WSS、完成 /download 并回传 status
            report("等待对方接受并接收文件…")
            val finished = transferDone.await(60, TimeUnit.SECONDS)
            if (cancelled.get()) {
                report("已取消发送")
                return false
            }
            if (!finished) {
                report("等待对方接收超时")
                return false
            }
            return if (transferOk.get()) {
                report("发送完成（${items.size} 个文件）")
                true
            } else {
                report(failReasonRef.get() ?: "发送失败或被对方拒绝")
                false
            }
        } catch (t: Throwable) {
            report("发送异常: ${t.javaClass.simpleName}: ${t.message}")
            return false
        } finally {
            cleanup()
        }
    }

    // ---------------- P2P 建群 / SoftAP 复用 ----------------

    private fun createP2pGroup(): GroupInfo? {
        val mgr = context.getSystemService(WifiP2pManager::class.java) ?: return null
        val ch = mgr.initialize(context, Looper.getMainLooper(), null) ?: return null
        p2pManager = mgr
        p2pChannel = ch

        // 与 CatShare 一致：建群前先清理任何残留群组
        val existing = requestGroupInfoSync(mgr, ch)
        if (existing != null) {
            log("发现残留 P2P 群组 (${existing.networkName})，先移除")
            removeGroupSync(mgr, ch)
            Thread.sleep(300)
        }

        val randSsid = "DIRECT-" + randomString(8)
        val randPsk = randomString(8)
        val config = runCatching {
            WifiP2pConfig.Builder()
                .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
                .setNetworkName(randSsid)
                .setPassphrase(randPsk)
                .enablePersistentMode(false)
                .build()
        }.getOrNull()

        var created = if (config != null) createGroupSync(mgr, ch, config) else false
        if (!created) {
            log("自定义 SSID/PSK createGroup 失败，回退默认 createGroup")
            created = createGroupSync(mgr, ch, null)
        }
        if (!created) return null

        val deadline = SystemClock.elapsedRealtime() + 10_000L
        while (SystemClock.elapsedRealtime() < deadline && !cancelled.get()) {
            val g = requestGroupInfoSync(mgr, ch)
            if (g != null && !g.networkName.isNullOrBlank() && !g.passphrase.isNullOrBlank()) {
                return GroupInfo(
                    ssid = g.networkName,
                    psk = g.passphrase,
                    freq = g.frequency.takeIf { it > 0 } ?: 5180,
                    ownerMac = g.owner?.deviceAddress,
                    usingSoftAp = false
                )
            }
            Thread.sleep(250)
        }
        return null
    }

    private fun createGroupSync(mgr: WifiP2pManager, ch: WifiP2pManager.Channel, cfg: WifiP2pConfig?): Boolean {
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                ok.set(true)
                latch.countDown()
            }

            override fun onFailure(reason: Int) {
                log("createGroup 失败 reason=$reason")
                latch.countDown()
            }
        }
        runCatching {
            if (cfg != null) mgr.createGroup(ch, cfg, listener)
            else mgr.createGroup(ch, listener)
        }.onFailure {
            log("createGroup 异常: ${it.message}")
            latch.countDown()
        }
        latch.await(10, TimeUnit.SECONDS)
        return ok.get()
    }

    private fun removeGroupSync(mgr: WifiP2pManager, ch: WifiP2pManager.Channel) {
        val latch = CountDownLatch(1)
        runCatching {
            mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = latch.countDown()
                override fun onFailure(reason: Int) = latch.countDown()
            })
        }.onFailure { latch.countDown() }
        latch.await(3, TimeUnit.SECONDS)
    }

    private fun requestGroupInfoSync(mgr: WifiP2pManager, ch: WifiP2pManager.Channel): WifiP2pGroup? {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<WifiP2pGroup?>(null)
        runCatching {
            mgr.requestGroupInfo(ch) { g ->
                ref.set(g)
                latch.countDown()
            }
        }.onFailure { latch.countDown() }
        latch.await(3, TimeUnit.SECONDS)
        return ref.get()
    }

    /** 探测个人热点所在频段并在另一频段启动独立临时传输 AP（DIRECT-xxxxxxxx），全程不断个人热点 */
    private fun startOppositeBandDualAp(hs: RootWifiHelper.HotspotBandInfo): GroupInfo? {
        val targetBand = if (hs.is5Ghz) 2 else 5
        val hsLabel = when {
            hs.is5Ghz -> "5GHz (${hs.freqMhz}MHz)"
            hs.is24Ghz -> "2.4GHz (${hs.freqMhz}MHz)"
            else -> "未知频段"
        }
        val targetLabel = if (targetBand == 5) "5GHz" else "2.4GHz"
        report("个人热点在 $hsLabel，正在启用 $targetLabel 独立传输通道…")

        val randSsid = "DIRECT-" + randomString(8)
        val randPsk = randomString(8)
        val dual = RootWifiHelper.startDualAp(context, randSsid, randPsk, targetBand) ?: return null
        log("双 AP 并发启动成功: iface=${dual.iface} ip=${dual.ip} freq=${dual.freqMhz} bssid=${dual.bssid}")
        return GroupInfo(
            ssid = dual.ssid,
            psk = dual.psk,
            freq = dual.freqMhz,
            ownerMac = dual.bssid.takeIf { it.isNotBlank() },
            usingDualAp = true
        )
    }

    /** 双 AP 启动失败时兜底：通过模块 root 助手读取当前活跃个人热点 SSID/PSK */
    private fun queryActiveSoftApFallback(): GroupInfo? {
        val info = RootWifiHelper.queryActiveSoftAp(context) ?: return null
        return GroupInfo(
            ssid = info.ssid,
            psk = info.psk,
            freq = info.freqMhz,
            ownerMac = info.bssid.takeIf { it.isNotBlank() },
            usingSoftAp = true
        )
    }

    // ---------------- BLE GATT Client ----------------

    private fun performGattHandshake(
        ssid: String,
        psk: String,
        port: Int,
        myMac: String
    ): Boolean {
        val done = CountDownLatch(1)
        val success = AtomicBoolean(false)
        val kp = BleSecurity.generateKeyPair()
        val myPubB64 = BleSecurity.publicKeyBase64(kp.public)
        val p2pCharRef = AtomicReference<BluetoothGattCharacteristic?>(null)

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                log("GATT client state: status=$status newState=$newState")
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    val requested = runCatching { gatt.requestMtu(512) }.getOrDefault(false)
                    if (!requested) {
                        log("requestMtu 返回 false，直接 discoverServices")
                        gatt.discoverServices()
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    done.countDown()
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                log("GATT MTU=$mtu status=$status")
                gatt.discoverServices()
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("discoverServices 失败 status=$status")
                    done.countDown()
                    return
                }
                val svc = gatt.getService(MtaProtocol.GATT_SERVICE_UUID)
                val statusChar = svc?.getCharacteristic(MtaProtocol.CHAR_STATUS_UUID)
                val p2pChar = svc?.getCharacteristic(MtaProtocol.CHAR_P2P_UUID)
                if (statusChar == null || p2pChar == null) {
                    log("对端缺少 MTA GATT 服务或特征")
                    done.countDown()
                    return
                }
                p2pCharRef.set(p2pChar)
                @Suppress("DEPRECATION")
                gatt.readCharacteristic(statusChar)
            }

            @Deprecated("Deprecated in Java")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    @Suppress("DEPRECATION")
                    handleDeviceInfoRead(gatt, characteristic.value, status)
                }
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                handleDeviceInfoRead(gatt, value, status)
            }

            private fun handleDeviceInfoRead(gatt: BluetoothGatt, value: ByteArray?, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS || value == null) {
                    log("读取 00009954 失败 status=$status")
                    done.countDown()
                    return
                }
                val raw = String(value, Charsets.UTF_8)
                log("读取对端 DeviceInfo: $raw")
                val rawObj = runCatching { JSONObject(raw) }.getOrNull()
                val info = DeviceInfo.parse(raw)
                if (info == null) {
                    log("DeviceInfo 解析失败")
                    done.countDown()
                    return
                }
                if (info.state != 0) {
                    val reason = rawObj?.optInt("reason", -1) ?: -1
                    val rFreq = rawObj?.optInt("frequency", -1) ?: -1
                    val hint = "对端暂未就绪 (state=${info.state}, reason=$reason, freq=$rFreq；请确认对端已关闭个人热点并开启 Wi-Fi/小米互传)"
                    failReasonRef.set(hint)
                    report(hint)
                }
                val secret = if (info.key.isNotBlank()) {
                    runCatching { BleSecurity.sharedSecret(kp.private, info.key) }.getOrNull()
                } else null

                // 与 CatShare P2pSenderService 完全一致的标准 MTA v1 P2pInfo（不掺入小米私有 G/M/P 字段）
                val payload = JSONObject()
                    .put("id", MtaProtocol.SENDER_ID_HEX)
                    .put("ssid", if (secret != null) BleSecurity.encryptField(secret, ssid) else ssid)
                    .put("psk", if (secret != null) BleSecurity.encryptField(secret, psk) else psk)
                    .put("mac", if (secret != null) BleSecurity.encryptField(secret, myMac) else myMac)
                    .put("port", port)
                if (secret != null) {
                    payload.put("key", myPubB64)
                }

                val bytes = payload.toString().toByteArray(Charsets.UTF_8)
                val p2pChar = p2pCharRef.get() ?: run { done.countDown(); return }
                log("写入 00009953 (${bytes.size}B, encrypted=${secret != null})")
                val writeStarted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(
                        p2pChar, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    ) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    p2pChar.value = bytes
                    @Suppress("DEPRECATION")
                    p2pChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    gatt.writeCharacteristic(p2pChar)
                }
                if (!writeStarted) {
                    log("发起 writeCharacteristic 失败")
                    done.countDown()
                }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                log("写入 00009953 完成 status=$status")
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    success.set(true)
                }
                done.countDown()
            }
        }

        @Suppress("DEPRECATION")
        activeGatt = targetDevice.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        if (activeGatt == null) return false
        done.await(15, TimeUnit.SECONDS)
        runCatching { activeGatt?.disconnect() }
        runCatching { activeGatt?.close() }
        activeGatt = null
        return success.get()
    }

    // ---------------- TLS / WSS / HTTPS ZIP 服务端 ----------------

    private fun acceptLoop(srv: SSLServerSocket, items: List<ShareItem>, taskId: String, totalSize: Long) {
        while (!srv.isClosed && !cancelled.get()) {
            val sock = try {
                srv.accept() as SSLSocket
            } catch (_: Throwable) {
                break
            }
            pool.execute { handleClient(sock, items, taskId, totalSize) }
        }
    }

    private fun handleClient(sock: SSLSocket, items: List<ShareItem>, taskId: String, totalSize: Long) {
        try {
            sock.soTimeout = 30_000
            val input = BufferedInputStream(sock.inputStream, 16 * 1024)
            val output = sock.outputStream

            val reqLine = readHttpLine(input) ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val target = parts[1]
            val headers = HashMap<String, String>()
            while (true) {
                val line = readHttpLine(input) ?: break
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
            }

            val path = target.substringBefore('?')
            val query = if ('?' in target) target.substringAfter('?') else ""
            log("HTTP 请求 (${sock.inetAddress.hostAddress}): $reqLine")

            when (path) {
                MtaProtocol.WS_PATH -> handleWebSocket(sock, input, output, headers, items, taskId, totalSize)
                MtaProtocol.DOWNLOAD_PATH -> handleDownload(output, items, query)
                else -> {
                    output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    output.flush()
                }
            }
        } catch (t: Throwable) {
            log("服务端连接处理异常: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            runCatching { sock.close() }
        }
    }

    private fun handleWebSocket(
        sock: SSLSocket,
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>,
        items: List<ShareItem>,
        taskId: String,
        totalSize: Long
    ) {
        val key = headers["sec-websocket-key"] ?: return
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).toByteArray(Charsets.US_ASCII))
        )
        val resp = "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\n\r\n"
        output.write(resp.toByteArray(Charsets.US_ASCII))
        output.flush()
        log("WSS 握手成功")

        // 1) versionNegotiation
        val verMsg = WsMessage(
            "action", 0, "versionNegotiation",
            JSONObject().put("version", 1).put("versions", JSONArray().put(1))
        ).serialize()
        wsSendText(output, verMsg)
        log("WS >> $verMsg")

        // 计算合并 MIME（与 CatShare 一致）
        var mimeType: String? = null
        for (it in items) {
            mimeType = when {
                mimeType == null -> it.mimeType
                mimeType == it.mimeType -> mimeType
                else -> "*/*"
            }
        }
        val reqPayload = JSONObject()
            .put("taskId", taskId)
            .put("id", taskId)
            .put("senderId", MtaProtocol.SENDER_ID_HEX)
            .put("senderName", senderName)
            .put("fileName", items.first().name)
            .put("mimeType", mimeType ?: "*/*")
            .put("fileCount", items.size)
            .put("totalSize", totalSize)
        val reqMsg = WsMessage("action", 1, "sendRequest", reqPayload).serialize()

        var sentRequest = false
        sock.soTimeout = 60_000
        while (!cancelled.get()) {
            val frame = try {
                wsReadText(input, output)
            } catch (_: SocketTimeoutException) {
                break
            } ?: break
            log("WS << $frame")
            val parsed = WsMessage.parse(frame) ?: continue

            when (parsed.type) {
                "ack" -> {
                    if (parsed.name.equals("versionNegotiation", ignoreCase = true) && !sentRequest) {
                        sentRequest = true
                        wsSendText(output, reqMsg)
                        log("WS >> $reqMsg")
                        report("已发送请求，等待对方点击接收…")
                    } else if (parsed.name.equals("sendRequest", ignoreCase = true)) {
                        report("对方已接受，正在传输…")
                    }
                }
                "action" -> {
                    val okAck = WsMessage("ack", parsed.seq, parsed.name, null).serialize()
                    runCatching { wsSendText(output, okAck) }
                    log("WS >> $okAck")

                    if (parsed.name.equals("status", ignoreCase = true)) {
                        val type = parsed.payload?.optInt("type", 0) ?: 0
                        val reason = parsed.payload?.optString("reason", "") ?: ""
                        val statusStr = parsed.payload?.optString("status", "") ?: ""
                        when {
                            type == 1 || reason == "ok" || statusStr == "ok" -> {
                                transferOk.set(true)
                                Thread.sleep(500)
                                transferDone.countDown()
                                return
                            }
                            type == 3 -> {
                                failReasonRef.set("对方拒绝了接收 ($reason)")
                                transferOk.set(false)
                                transferDone.countDown()
                                return
                            }
                            else -> {
                                failReasonRef.set("对方中止传输 (type=$type, reason=$reason)")
                                transferOk.set(false)
                                transferDone.countDown()
                                return
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleDownload(output: OutputStream, items: List<ShareItem>, query: String) {
        val qs = query.split('&').mapNotNull {
            val i = it.indexOf('=')
            if (i <= 0) null else URLDecoder.decode(it.substring(0, i), "UTF-8") to URLDecoder.decode(it.substring(i + 1), "UTF-8")
        }.toMap()
        log("开始下发 ZIP (taskId=${qs["taskId"] ?: qs["id"]}), 文件数=${items.size}")
        report("正在向对方传输文件…")

        // 优先打包至临时 ZIP 以返回精确 Content-Length（兼容 HyperOS HTTP 客户端），条目路径按 CatShare 用 "$idx/$name"
        val estSize = items.sumOf { it.size.coerceAtLeast(0L) }
        if (estSize <= 256L * 1024L * 1024L) {
            val zipFile = File.createTempFile("conah_send_", ".zip", context.cacheDir)
            tempZipFile = zipFile
            try {
                ZipOutputStream(zipFile.outputStream().buffered(64 * 1024)).use { zos ->
                    val buf = ByteArray(64 * 1024)
                    for ((idx, item) in items.withIndex()) {
                        zos.putNextEntry(ZipEntry("$idx/${item.name}"))
                        context.contentResolver.openInputStream(item.uri)?.use { src ->
                            while (!cancelled.get()) {
                                val r = src.read(buf)
                                if (r < 0) break
                                zos.write(buf, 0, r)
                            }
                        }
                        zos.closeEntry()
                    }
                    zos.finish()
                }
                val zipLen = zipFile.length()
                val hdr = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/zip\r\n" +
                        "Content-Length: $zipLen\r\n" +
                        "Connection: close\r\n\r\n"
                output.write(hdr.toByteArray(Charsets.US_ASCII))
                zipFile.inputStream().buffered(64 * 1024).use { fis ->
                    val buf = ByteArray(64 * 1024)
                    while (!cancelled.get()) {
                        val r = fis.read(buf)
                        if (r < 0) break
                        output.write(buf, 0, r)
                    }
                }
                output.flush()
                log("ZIP 下载完毕 (Content-Length=$zipLen)")
                return
            } finally {
                runCatching { zipFile.delete() }
                tempZipFile = null
            }
        }

        val hdr = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/zip\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Connection: close\r\n\r\n"
        output.write(hdr.toByteArray(Charsets.US_ASCII))

        val chunked = ChunkedOutputStream(output)
        ZipOutputStream(chunked).use { zos ->
            val buf = ByteArray(64 * 1024)
            for ((idx, item) in items.withIndex()) {
                zos.putNextEntry(ZipEntry("$idx/${item.name}"))
                context.contentResolver.openInputStream(item.uri)?.use { src ->
                    while (!cancelled.get()) {
                        val r = src.read(buf)
                        if (r < 0) break
                        zos.write(buf, 0, r)
                    }
                }
                zos.closeEntry()
            }
            zos.finish()
        }
        chunked.finish()
        output.flush()
        log("ZIP 流下发完毕")
    }

    // ---------------- 工具函数 ----------------

    private fun resolveItems(uris: List<Uri>): List<ShareItem> {
        val out = ArrayList<ShareItem>(uris.size)
        val used = HashSet<String>()
        for ((idx, uri) in uris.withIndex()) {
            var name = "file_${idx + 1}"
            var size = 0L
            runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val si = c.getColumnIndex(OpenableColumns.SIZE)
                        if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                        if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                    }
                }
            }
            var unique = name.replace('/', '_').replace('\\', '_').ifBlank { "file_${idx + 1}" }
            if (!used.add(unique)) {
                unique = "${idx + 1}_$unique"
                used.add(unique)
            }
            val ext = unique.substringAfterLast('.', "").lowercase()
            val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: "application/octet-stream"
            out.add(ShareItem(uri, unique, size, mime))
        }
        return out
    }

    /** 优先读取建群后的实时 P2P/GO MAC，避免使用过期缓存 MAC */
    private fun resolveLiveP2pMac(groupOwnerMac: String?): String {
        val bad = setOf("", "00:00:00:00:00:00", "02:00:00:00:00:00", "null")
        val candidates = ArrayList<String?>()
        candidates.add(groupOwnerMac)
        runCatching {
            val netDir = File("/sys/class/net")
            netDir.listFiles()?.filter { it.name.startsWith("p2p-p2p0-") }?.forEach {
                val f = File(it, "address")
                if (f.canRead()) candidates.add(f.readText().trim())
            }
        }
        runCatching {
            val f = File("/sys/class/net/p2p0/address")
            if (f.canRead()) candidates.add(f.readText().trim())
        }
        runCatching {
            val nics = NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
            val p2p = nics.firstOrNull { it.name.startsWith("p2p-p2p0-") }
                ?: nics.firstOrNull { it.name == "p2p0" }
            val hw = p2p?.hardwareAddress
            if (hw != null && hw.isNotEmpty()) {
                candidates.add(hw.joinToString(":") { String.format("%02x", it) })
            }
        }
        runCatching {
            val f = File(context.filesDir, "p2p0_mac")
            if (f.exists()) candidates.add(f.readText().trim())
        }
        val prefs = context.getSharedPreferences(MtaForegroundService.PREFS, Context.MODE_PRIVATE)
        candidates.add(prefs.getString(MtaForegroundService.KEY_MAC, null))

        return candidates.firstOrNull {
            val v = it?.trim()?.lowercase() ?: return@firstOrNull false
            v !in bad
        }?.trim()?.lowercase() ?: "02:00:00:00:00:00"
    }

    private fun cleanup() {
        runCatching { activeGatt?.disconnect() }
        runCatching { activeGatt?.close() }
        activeGatt = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { tempZipFile?.delete() }
        tempZipFile = null
        val mgr = p2pManager
        val ch = p2pChannel
        val shouldRemove = createdP2pGroup
        createdP2pGroup = false
        p2pManager = null
        p2pChannel = null
        if (shouldRemove && mgr != null && ch != null) {
            runCatching {
                mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { log("P2P 群组已清理") }
                    override fun onFailure(reason: Int) { log("removeGroup 失败 reason=$reason") }
                })
            }
        }
        if (createdDualAp) {
            createdDualAp = false
            runCatching { RootWifiHelper.stopDualAp(context) }
        }
        runCatching { pool.shutdownNow() }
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

    private fun wsSendText(output: OutputStream, text: String) {
        val payload = text.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream(payload.size + 10)
        out.write(0x81)
        when {
            payload.size < 126 -> out.write(payload.size)
            payload.size <= 0xFFFF -> {
                out.write(126)
                out.write((payload.size shr 8) and 0xFF)
                out.write(payload.size and 0xFF)
            }
            else -> {
                out.write(127)
                val len = payload.size.toLong()
                for (i in 7 downTo 0) out.write(((len shr (8 * i)) and 0xFF).toInt())
            }
        }
        out.write(payload)
        synchronized(output) {
            output.write(out.toByteArray())
            output.flush()
        }
    }

    private fun wsReadText(input: InputStream, output: OutputStream): String? {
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
            if (len == 126L) len = ((readByte(input) shl 8) or readByte(input)).toLong()
            else if (len == 127L) {
                var v = 0L
                repeat(8) { v = (v shl 8) or readByte(input).toLong() }
                len = v
            }
            val mask = if (masked) readExact(input, 4) else null
            val data = readExact(input, len.toInt())
            if (mask != null) {
                for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
            }
            when (opcode) {
                0x8 -> {
                    runCatching { synchronized(output) { output.write(byteArrayOf(0x88.toByte(), 0)); output.flush() } }
                    return null
                }
                0x9 -> {
                    runCatching { synchronized(output) { output.write(byteArrayOf(0x8A.toByte(), data.size.toByte()) + data); output.flush() } }
                }
                0xA -> {}
                0x0, 0x1, 0x2 -> {
                    acc.write(data)
                    if (fin) return String(acc.toByteArray(), Charsets.UTF_8)
                }
            }
        }
    }

    private fun readByte(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw java.io.EOFException()
        return b
    }

    private fun readExact(input: InputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(out, off, n - off)
            if (r < 0) throw java.io.EOFException()
            off += r
        }
        return out
    }

    private fun randomString(len: Int): String {
        val rnd = SecureRandom()
        return buildString(len) { repeat(len) { append(ALPHABET[rnd.nextInt(ALPHABET.length)]) } }
    }

    private fun formatBytes(b: Long): String = when {
        b >= 1024 * 1024 -> String.format("%.1f MB", b / 1048576.0)
        b >= 1024 -> String.format("%.1f KB", b / 1024.0)
        else -> "$b B"
    }

    private class ChunkedOutputStream(private val raw: OutputStream) : OutputStream() {
        private var finished = false
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            val hdr = "${Integer.toHexString(len)}\r\n".toByteArray(Charsets.US_ASCII)
            raw.write(hdr)
            raw.write(b, off, len)
            raw.write("\r\n".toByteArray(Charsets.US_ASCII))
        }
        fun finish() {
            if (finished) return
            finished = true
            raw.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
            raw.flush()
        }
        override fun close() {
            finish()
        }
    }
}
