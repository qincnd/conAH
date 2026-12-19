package io.conah.mta

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 零第三方依赖的 ConAH 蓝牙 BLE 近距离发现、离线配对与纯蓝牙短文本剪贴板同步通道。
 *
 * 独立于 MTA (00003331/00009955)，在 AOSP 与 HyperOS 精简模式下均可运行：
 *  - BLE 广播 16-bit Service UUID 0xC0A1 + 6 字节 deviceId 前缀（无需同一局域网）
 *  - 物理距离近（默认 RSSI >= -60 dBm）自动识别附近未配对 ConAH 设备，按 deviceId 字典序避免双向竞态，
 *    主动发起 GATT 配对请求，接收方弹出高优先级通知（单点「同意 / 拒绝」即可完成双端配对）
 *  - 已配对设备不在同一局域网时，短文本剪贴板（<= 1500 字节 UTF-8）自动降级通过 BLE GATT 投递
 */
@SuppressLint("MissingPermission")
object BleProximityBridge {

    val SERVICE_UUID: UUID = UUID.fromString("0000C0A1-0000-1000-8000-00805F9B34FB")
    val CHAR_PAIR_UUID: UUID = UUID.fromString("0000C0A2-0000-1000-8000-00805F9B34FB")
    val CHAR_CLIP_UUID: UUID = UUID.fromString("0000C0A3-0000-1000-8000-00805F9B34FB")

    const val MAX_BLE_TEXT_BYTES = 1500
    const val PROXIMITY_RSSI_THRESHOLD = -60
    private const val AUTO_PAIR_COOLDOWN_MS = 45_000L
    private const val PEER_TTL_MS = 30_000L
    private const val CHUNK_MAGIC: Byte = 0xC0.toByte()
    private const val CHANNEL_PAIR_REQ = "conah_ble_pair_req"

    data class NearbyBlePeer(
        val deviceId: String,
        val device: BluetoothDevice,
        val rssi: Int,
        val lastSeen: Long
    )

    data class PendingPairRequest(
        val deviceId: String,
        val deviceName: String,
        val type: String,
        val port: Int,
        val ips: List<String>,
        val token: String,
        val fromDevice: BluetoothDevice,
        val receivedAt: Long = System.currentTimeMillis()
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "conah-ble-prox").apply { isDaemon = true }
    }
    private val rng = SecureRandom()
    private val msgIdSeq = AtomicInteger(1)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var running = false

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null

    private val nearbyPeers = ConcurrentHashMap<String, NearbyBlePeer>()
    private val incomingPending = ConcurrentHashMap<String, PendingPairRequest>()
    private val outgoingTokens = ConcurrentHashMap<String, String>() // peerId -> token
    private val lastAutoAttempt = ConcurrentHashMap<String, Long>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    // GATT 分片重组缓存: key = "$addr:$msgId"
    private class Reassembly(val total: Int, val createdAt: Long = System.currentTimeMillis()) {
        val parts = arrayOfNulls<ByteArray>(total)
        fun isComplete(): Boolean = parts.all { it != null }
        fun join(): ByteArray {
            val out = ByteArrayOutputStream()
            for (p in parts) if (p != null) out.write(p)
            return out.toByteArray()
        }
    }

    private val reassemblyMap = ConcurrentHashMap<String, Reassembly>()

    fun addListener(l: () -> Unit) { listeners.addIfAbsent(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    private fun notifyListeners() {
        mainHandler.post { listeners.forEach { runCatching { it() } } }
    }

    fun isRunning(): Boolean = running

    fun nearbySnapshot(): List<NearbyBlePeer> {
        val now = System.currentTimeMillis()
        nearbyPeers.entries.removeIf { now - it.value.lastSeen > PEER_TTL_MS }
        return nearbyPeers.values.sortedByDescending { it.rssi }
    }

    fun pendingRequests(): List<PendingPairRequest> {
        val now = System.currentTimeMillis()
        incomingPending.entries.removeIf { now - it.value.receivedAt > 120_000L }
        return incomingPending.values.sortedByDescending { it.receivedAt }
    }

    private fun log(msg: String) {
        val ctx = appContext ?: return
        ConahLog.d(ctx, "[BLE-PROX] $msg")
    }

    fun start(context: Context) {
        appContext = context.applicationContext
        if (running) return
        val bm = context.getSystemService(BluetoothManager::class.java) ?: return
        val adapter = bm.adapter ?: return
        if (!adapter.isEnabled) {
            log("蓝牙未开启，跳过近距离配对通道")
            return
        }
        val srv = ClipSyncServer.activeInstance ?: return
        val localId = srv.localDeviceId()
        val idBytes = hexToBytes6(localId)

        try {
            // 1. 启动独立 GATT Server (0000C0A1)
            val gs = bm.openGattServer(context.applicationContext, gattServerCallback)
            if (gs == null) {
                log("openGattServer 返回 null")
                return
            }
            val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val charPair = BluetoothGattCharacteristic(
                CHAR_PAIR_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            val charClip = BluetoothGattCharacteristic(
                CHAR_CLIP_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            service.addCharacteristic(charPair)
            service.addCharacteristic(charClip)
            gs.addService(service)
            gattServer = gs

            // 2. 启动 BLE 广播 (16-bit 0xC0A1 + 6字节 deviceId)
            val adv = adapter.bluetoothLeAdvertiser
            if (adv != null) {
                val settings = AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                    .setConnectable(true)
                    .setTimeout(0)
                    .build()
                val data = AdvertiseData.Builder()
                    .setIncludeDeviceName(false)
                    .setIncludeTxPowerLevel(false)
                    .addServiceUuid(ParcelUuid(SERVICE_UUID))
                    .addServiceData(ParcelUuid(SERVICE_UUID), idBytes)
                    .build()
                adv.startAdvertising(settings, data, advertiseCallback)
                advertiser = adv
            }

            // 3. 启动 BLE 硬件过滤扫描
            val sc = adapter.bluetoothLeScanner
            if (sc != null) {
                val filter = ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(SERVICE_UUID))
                    .build()
                val scanSettings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
                    .build()
                sc.startScan(listOf(filter), scanSettings, scanCallback)
                scanner = sc
            }

            running = true
            log("蓝牙近距离配对与离线剪贴板通道已启动 (id=$localId)")
        } catch (t: Throwable) {
            log("启动失败: ${t.javaClass.simpleName}: ${t.message}")
            stop()
        }
    }

    fun stop() {
        running = false
        runCatching { scanner?.stopScan(scanCallback) }
        scanner = null
        runCatching { advertiser?.stopAdvertising(advertiseCallback) }
        advertiser = null
        runCatching { gattServer?.close() }
        gattServer = null
        nearbyPeers.clear()
        reassemblyMap.clear()
        notifyListeners()
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            log("BLE 配对广播已启动 (0xC0A1)")
        }

        override fun onStartFailure(errorCode: Int) {
            log("BLE 配对广播启动失败 errorCode=$errorCode")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val r = result ?: return
            val dev = r.device ?: return
            val record = r.scanRecord ?: return
            val sd = record.getServiceData(ParcelUuid(SERVICE_UUID)) ?: return
            if (sd.size < 6) return
            val peerId = bytesToHex(sd.copyOf(6))
            val srv = ClipSyncServer.activeInstance ?: return
            val localId = srv.localDeviceId()
            if (peerId.equals(localId, ignoreCase = true)) return

            val now = System.currentTimeMillis()
            val prev = nearbyPeers[peerId]
            nearbyPeers[peerId] = NearbyBlePeer(peerId, dev, r.rssi, now)
            if (prev == null || kotlin.math.abs(prev.rssi - r.rssi) >= 6) {
                notifyListeners()
            }

            // 已配对设备：仅刷新 BLE 设备缓存（供无局域网时蓝牙剪贴板同步使用）
            if (srv.isPaired(peerId)) return

            // 物理距离近（RSSI >= -60 dBm）且开启了靠近自动配对
            val ctx = appContext ?: return
            if (!MtaForegroundService.isProximityPairEnabled(ctx)) return
            if (r.rssi < PROXIMITY_RSSI_THRESHOLD) return

            // 字典序决定唯一发起方，防止两台设备同时互相弹配对请求
            if (localId >= peerId) return

            val lastTry = lastAutoAttempt[peerId] ?: 0L
            if (now - lastTry < AUTO_PAIR_COOLDOWN_MS) return
            if (incomingPending.containsKey(peerId)) return

            lastAutoAttempt[peerId] = now
            log("检测到近距离未配对设备 id=$peerId rssi=${r.rssi}dBm，自动发起蓝牙配对请求")
            initiatePairAsync(peerId, dev)
        }
    }

    /** 手动点击附近蓝牙设备发起配对（忽略 RSSI 与字典序限制） */
    fun manualPair(peerId: String): Boolean {
        val peer = nearbyPeers[peerId] ?: return false
        lastAutoAttempt[peerId] = System.currentTimeMillis()
        initiatePairAsync(peerId, peer.device)
        return true
    }

    private fun initiatePairAsync(peerId: String, device: BluetoothDevice) {
        val srv = ClipSyncServer.activeInstance ?: return
        val token = randomHex(16)
        outgoingTokens[peerId] = token
        val payload = JSONObject()
            .put("op", "pair_req")
            .put("deviceId", srv.localDeviceId())
            .put("deviceName", srv.currentDeviceName())
            .put("type", "android")
            .put("port", srv.syncPortValue())
            .put("ips", JSONArray(srv.currentLocalIps()))
            .put("token", token)
            .toString()
            .toByteArray(Charsets.UTF_8)

        worker.execute {
            val ok = writeGattPayloadSync(device, CHAR_PAIR_UUID, payload)
            log("发送蓝牙配对请求 → $peerId (${device.address}): ok=$ok")
        }
    }

    /** 用户在通知或弹窗点击「同意」后调用：保存对端并回传 pair_ack */
    fun acceptIncomingPair(context: Context, peerId: String): Boolean {
        val req = incomingPending.remove(peerId) ?: return false
        cancelPairNotification(context, peerId)
        val srv = ClipSyncServer.activeInstance ?: return false
        srv.acceptBlePair(
            peerId = req.deviceId,
            peerName = req.deviceName,
            peerType = req.type,
            peerHost = req.ips.firstOrNull().orEmpty(),
            peerPort = req.port,
            token = req.token
        )
        notifyListeners()

        // 回传 pair_ack 给发起方
        val targetDevice = nearbyPeers[peerId]?.device ?: req.fromDevice
        val ack = JSONObject()
            .put("op", "pair_ack")
            .put("ok", true)
            .put("deviceId", srv.localDeviceId())
            .put("deviceName", srv.currentDeviceName())
            .put("type", "android")
            .put("port", srv.syncPortValue())
            .put("ips", JSONArray(srv.currentLocalIps()))
            .put("token", req.token)
            .toString()
            .toByteArray(Charsets.UTF_8)

        worker.execute {
            val ok = writeGattPayloadSync(targetDevice, CHAR_PAIR_UUID, ack)
            log("回传蓝牙配对确认 pair_ack → ${req.deviceName} (${targetDevice.address}): ok=$ok")
        }
        mainHandler.post {
            Toast.makeText(
                context.applicationContext,
                context.getString(R.string.ble_pair_done_fmt, req.deviceName),
                Toast.LENGTH_SHORT
            ).show()
        }
        return true
    }

    fun declineIncomingPair(context: Context, peerId: String) {
        val req = incomingPending.remove(peerId)
        cancelPairNotification(context, peerId)
        if (req != null) {
            log("已拒绝来自 ${req.deviceName} (${req.deviceId}) 的蓝牙配对请求")
        }
        notifyListeners()
    }

    /** 纯蓝牙短文本剪贴板同步（供 ClipSyncServer 在无局域网或 HTTP 不可达时自动降级调用） */
    fun sendClipTextSync(peerId: String, token: String, text: String, sourceName: String): Boolean {
        val peer = nearbyPeers[peerId] ?: return false
        val srv = ClipSyncServer.activeInstance ?: return false
        val rawText = text.toByteArray(Charsets.UTF_8)
        if (rawText.size > MAX_BLE_TEXT_BYTES) return false
        val payload = JSONObject()
            .put("deviceId", srv.localDeviceId())
            .put("token", token)
            .put("sourceName", sourceName)
            .put("text", text)
            .toString()
            .toByteArray(Charsets.UTF_8)
        val ok = writeGattPayloadSync(peer.device, CHAR_CLIP_UUID, payload)
        if (ok) {
            log("纯蓝牙剪贴板推送成功 → $peerId (${text.length}字)")
        }
        return ok
    }

    // ==================== GATT 服务端回调（接收配对请求/确认与蓝牙剪贴板） ====================

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (responseNeeded) {
                runCatching {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            }
            val data = value ?: return
            val assembled = feedChunk(device.address, data) ?: return
            when (characteristic.uuid) {
                CHAR_PAIR_UUID -> handlePairMessage(device, assembled)
                CHAR_CLIP_UUID -> handleClipMessage(assembled)
            }
        }
    }

    private fun feedChunk(addr: String, frame: ByteArray): ByteArray? {
        if (frame.size < 5 || frame[0] != CHUNK_MAGIC) return null
        val msgId = frame[1].toInt() and 0xFF
        val idx = frame[2].toInt() and 0xFF
        val total = frame[3].toInt() and 0xFF
        if (total <= 0 || total > 64 || idx >= total) return null
        val slice = frame.copyOfRange(4, frame.size)
        if (total == 1) return slice

        val now = System.currentTimeMillis()
        reassemblyMap.entries.removeIf { now - it.value.createdAt > 10_000L }
        val key = "$addr:$msgId"
        val buf = reassemblyMap.computeIfAbsent(key) { Reassembly(total, now) }
        if (idx < buf.parts.size) {
            buf.parts[idx] = slice
        }
        if (buf.isComplete()) {
            reassemblyMap.remove(key)
            return buf.join()
        }
        return null
    }

    private fun handlePairMessage(fromDevice: BluetoothDevice, bytes: ByteArray) {
        val ctx = appContext ?: return
        val srv = ClipSyncServer.activeInstance ?: return
        val o = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return
        val op = o.optString("op", "")
        val peerId = o.optString("deviceId", "").trim()
        val peerName = o.optString("deviceName", peerId).trim()
        val peerType = o.optString("type", "android")
        val peerPort = o.optInt("port", ClipSyncServer.DEFAULT_PORT)
        val token = o.optString("token", "").trim()
        val ipsArr = o.optJSONArray("ips")
        val ips = ArrayList<String>()
        if (ipsArr != null) {
            for (i in 0 until ipsArr.length()) {
                val ip = ipsArr.optString(i, "").trim()
                if (ip.isNotEmpty()) ips.add(ip)
            }
        }
        if (peerId.isEmpty() || token.isEmpty()) return

        when (op) {
            "pair_req" -> {
                if (srv.isPaired(peerId)) {
                    log("收到已配对设备 $peerName 的重复蓝牙配对请求，忽略")
                    return
                }
                val req = PendingPairRequest(peerId, peerName, peerType, peerPort, ips, token, fromDevice)
                incomingPending[peerId] = req
                log("收到近距离蓝牙配对请求 ← $peerName ($peerId)，弹出确认通知")
                showPairRequestNotification(ctx, req)
                notifyListeners()
            }
            "pair_ack" -> {
                val expected = outgoingTokens[peerId]
                if (expected == null || expected != token) {
                    log("收到无效 pair_ack (peerId=$peerId)，token 不匹配")
                    return
                }
                outgoingTokens.remove(peerId)
                srv.acceptBlePair(
                    peerId = peerId,
                    peerName = peerName,
                    peerType = peerType,
                    peerHost = ips.firstOrNull().orEmpty(),
                    peerPort = peerPort,
                    token = token
                )
                log("蓝牙配对已完成 ↔ $peerName ($peerId)")
                notifyListeners()
                mainHandler.post {
                    Toast.makeText(
                        ctx,
                        ctx.getString(R.string.ble_pair_done_fmt, peerName),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun handleClipMessage(bytes: ByteArray) {
        val srv = ClipSyncServer.activeInstance ?: return
        val o = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return
        val peerId = o.optString("deviceId", "").trim()
        val token = o.optString("token", "").trim()
        val sourceName = o.optString("sourceName", peerId).trim()
        val text = o.optString("text", "")
        if (peerId.isEmpty() || token.isEmpty() || text.isEmpty()) return
        srv.onBleTextReceived(peerId, token, sourceName, text)
    }

    // ==================== GATT 客户端分片写入 ====================

    private fun writeGattPayloadSync(device: BluetoothDevice, charUuid: UUID, payload: ByteArray): Boolean {
        val ctx = appContext ?: return false
        val doneLatch = CountDownLatch(1)
        var success = false
        var activeGatt: BluetoothGatt? = null

        val cb = object : BluetoothGattCallback() {
            private var mtu = 23
            private var targetChar: BluetoothGattCharacteristic? = null
            private var chunks: List<ByteArray> = emptyList()
            private var nextIdx = 0

            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    doneLatch.countDown()
                    return
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (!gatt.requestMtu(512)) {
                        gatt.discoverServices()
                    }
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, newMtu: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS && newMtu > 23) {
                    mtu = newMtu
                }
                gatt.discoverServices()
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    doneLatch.countDown()
                    return
                }
                val ch = gatt.getService(SERVICE_UUID)?.getCharacteristic(charUuid)
                if (ch == null) {
                    doneLatch.countDown()
                    return
                }
                targetChar = ch
                chunks = buildChunks(payload, (mtu - 3 - 4).coerceIn(16, 480))
                nextIdx = 0
                sendNextChunk(gatt)
            }

            private fun sendNextChunk(gatt: BluetoothGatt) {
                val ch = targetChar ?: return doneLatch.countDown()
                if (nextIdx >= chunks.size) {
                    success = true
                    doneLatch.countDown()
                    return
                }
                val frame = chunks[nextIdx++]
                val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(ch, frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                        android.bluetooth.BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    ch.value = frame
                    @Suppress("DEPRECATION")
                    gatt.writeCharacteristic(ch)
                }
                if (!started) {
                    doneLatch.countDown()
                }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    doneLatch.countDown()
                    return
                }
                sendNextChunk(gatt)
            }
        }

        try {
            activeGatt = device.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
            doneLatch.await(8, TimeUnit.SECONDS)
        } catch (_: Throwable) {
        } finally {
            runCatching { activeGatt?.disconnect() }
            runCatching { activeGatt?.close() }
        }
        return success
    }

    private fun buildChunks(payload: ByteArray, maxSlice: Int): List<ByteArray> {
        val msgId = (msgIdSeq.getAndIncrement() and 0xFF).toByte()
        val total = ((payload.size + maxSlice - 1) / maxSlice).coerceAtLeast(1)
        val out = ArrayList<ByteArray>(total)
        var off = 0
        for (i in 0 until total) {
            val end = (off + maxSlice).coerceAtMost(payload.size)
            val frame = ByteArray(4 + (end - off))
            frame[0] = CHUNK_MAGIC
            frame[1] = msgId
            frame[2] = i.toByte()
            frame[3] = total.toByte()
            System.arraycopy(payload, off, frame, 4, end - off)
            out.add(frame)
            off = end
        }
        return out
    }

    // ==================== 配对确认高优先级通知 ====================

    private fun showPairRequestNotification(ctx: Context, req: PendingPairRequest) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(
            CHANNEL_PAIR_REQ,
            ctx.getString(R.string.ble_pair_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        )
        nm.createNotificationChannel(ch)

        val notifId = notifIdFor(req.deviceId)
        val acceptIntent = Intent(ctx, PairActionReceiver::class.java).apply {
            action = PairActionReceiver.ACTION_ACCEPT
            putExtra(PairActionReceiver.EXTRA_PEER_ID, req.deviceId)
        }
        val declineIntent = Intent(ctx, PairActionReceiver::class.java).apply {
            action = PairActionReceiver.ACTION_DECLINE
            putExtra(PairActionReceiver.EXTRA_PEER_ID, req.deviceId)
        }
        val acceptPi = PendingIntent.getBroadcast(
            ctx, notifId * 2, acceptIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val declinePi = PendingIntent.getBroadcast(
            ctx, notifId * 2 + 1, declineIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openPi = PendingIntent.getActivity(
            ctx, notifId,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = Notification.Builder(ctx, CHANNEL_PAIR_REQ)
            .setSmallIcon(R.drawable.ic_tile_clip)
            .setContentTitle(ctx.getString(R.string.ble_pair_notif_title))
            .setContentText(ctx.getString(R.string.ble_pair_notif_text, req.deviceName))
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, ctx.getString(R.string.ble_pair_accept), acceptPi).build())
            .addAction(Notification.Action.Builder(null, ctx.getString(R.string.ble_pair_decline), declinePi).build())
            .build()
        nm.notify(notifId, notif)
    }

    private fun cancelPairNotification(ctx: Context, peerId: String) {
        runCatching {
            ctx.getSystemService(NotificationManager::class.java)?.cancel(notifIdFor(peerId))
        }
    }

    private fun notifIdFor(peerId: String): Int = 49000 + (peerId.hashCode() and 0x0FFF)

    private fun hexToBytes6(hex: String): ByteArray {
        val clean = hex.lowercase().filter { it in '0'..'9' || it in 'a'..'f' }.padEnd(12, '0')
        val out = ByteArray(6)
        for (i in 0 until 6) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun bytesToHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    private fun randomHex(nBytes: Int): String {
        val b = ByteArray(nBytes)
        rng.nextBytes(b)
        return bytesToHex(b)
    }
}
