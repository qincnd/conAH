package io.conah.mta

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.ParcelUuid
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.KeyPair
import java.util.concurrent.ConcurrentHashMap

/**
 * MTA 接收端（responder）的 BLE 部分：
 *  - 以 connectable 方式广播服务 UUID 00003331-...
 *  - 提供 GATT 服务 00009955-...：
 *      00009954 (read)  → DeviceInfo JSON（本机公钥 / p2p0 MAC / 状态）
 *      00009953 (write) → 发送端写入的 P2pInfo JSON（ssid/psk/mac 加密），本类负责 ECDH 解密
 *
 * 生命周期：MtaForegroundService 创建 → start()；服务销毁 → stop()。
 * 回调线程：GATT 回调与 Advertise 回调都在 binder 线程，listener 内需自行切线程。
 */
class MtaGattServer(
    private val context: Context,
    val mac: String?,
    val deviceName: String
) {
    interface Listener {
        fun onStateChanged(state: String) {}
        fun onP2pInfo(info: P2pInfo)
    }

    var listener: Listener? = null

    @Volatile
    var lastError: String? = null
        private set

    private val keyPair: KeyPair = BleSecurity.generateKeyPair()
    private val publicKeyB64: String = BleSecurity.publicKeyBase64(keyPair.public)

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: android.bluetooth.le.BluetoothLeAdvertiser? = null
    private val preparedBuffers = ConcurrentHashMap<String, ByteArrayOutputStream>()
    private val cachedReadDeviceInfo = ConcurrentHashMap<String, ByteArray>()

    @Volatile
    private var running = false

    private fun log(msg: String) = ConahLog.d(context, "[BLE] $msg")

    private fun fail(reason: String): Boolean {
        lastError = reason
        log("启动失败: $reason")
        return false
    }

    fun start(): Boolean {
        if (running) return true
        val mgr = context.getSystemService(BluetoothManager::class.java)
            ?: return fail("没有 BluetoothManager")
        val adapter: BluetoothAdapter = mgr.adapter ?: return fail("设备没有蓝牙适配器")
        if (!adapter.isEnabled) return fail("蓝牙未开启")

        // 使用稳定的 2 字节短 ID（主广播 0x01ff 与 Scan Response 0xFFFF 共用）
        val senderId2 = MtaProtocol.SENDER_ID_BYTES

        val server = mgr.openGattServer(context, gattCallback)
            ?: return fail("openGattServer 返回 null")
        val service = BluetoothGattService(
            MtaProtocol.GATT_SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )
        val statusChar = BluetoothGattCharacteristic(
            MtaProtocol.CHAR_STATUS_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        val p2pChar = BluetoothGattCharacteristic(
            MtaProtocol.CHAR_P2P_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        service.addCharacteristic(statusChar)
        service.addCharacteristic(p2pChar)
        if (!server.addService(service)) {
            runCatching { server.close() }
            return fail("GattServer.addService 失败")
        }
        gattServer = server

        val adv = adapter.bluetoothLeAdvertiser ?: run {
            runCatching { server.close() }
            gattServer = null
            return fail("不支持 BLE 广播 (bluetoothLeAdvertiser == null)")
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(MtaProtocol.ADV_SERVICE_UUID))
            .addServiceData(ParcelUuid(MtaProtocol.ADV_META_UUID), MtaProtocol.buildAdvMetaData(senderId2))
            .build()
        // MTA 协议把 UTF-8 设备名放在 Scan Response 的 0xFFFF Service Data（27 字节，恰好塞满 31 字节旧包）
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceData(
                ParcelUuid(MtaProtocol.SCAN_NAME_UUID),
                MtaProtocol.buildScanResponseNameData(deviceName, senderId2)
            )
            .build()

        advertiser = adv
        adv.startAdvertising(settings, advData, scanResponse, advertiseCallback)
        running = true
        log("BLE 广播已启动: name=$deviceName mac=${mac ?: "?"} uuid=${MtaProtocol.ADV_SERVICE_UUID}")
        return true
    }

    fun stop() {
        running = false
        runCatching { advertiser?.stopAdvertising(advertiseCallback) }
        advertiser = null
        runCatching { gattServer?.clearServices() }
        runCatching { gattServer?.close() }
        gattServer = null
        log("GATT / 广播已停止")
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            log("AdvertiseCallback.onStartSuccess")
            listener?.onStateChanged("广播中 · 等待附近设备")
        }

        override fun onStartFailure(errorCode: Int) {
            val why = when (errorCode) {
                AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE -> "广播数据过长"
                AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "广播实例过多"
                AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED -> "已经在广播"
                AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR -> "内部错误"
                AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "设备不支持 BLE 广播"
                else -> "未知错误($errorCode)"
            }
            lastError = why
            log("AdvertiseCallback.onStartFailure: $why")
            listener?.onStateChanged("广播失败: $why")
        }
    }

    private fun buildDeviceInfo(): ByteArray {
        val hs = RootWifiHelper.queryHotspotBand(context)
        val (support5g, prefFreq) = when {
            hs.active && hs.is5Ghz -> {
                log("检测到本机热点在 5GHz (${hs.freqMhz}MHz)，DeviceInfo 声明 5g=0 / freq=2437 引导对端使用 2.4GHz 并发")
                0 to 2437
            }
            hs.active && hs.is24Ghz -> {
                log("检测到本机热点在 2.4GHz (${hs.freqMhz}MHz)，DeviceInfo 声明 5g=1 / freq=5745 引导对端使用 5GHz 并发")
                1 to 5745
            }
            else -> 1 to -1
        }
        return DeviceInfo(
            state = MtaProtocol.STATE_READY,
            key = publicKeyB64,
            mac = mac ?: "02:00:00:00:00:00",
            support5g = support5g,
            frequency = prefFreq,
            catShare = MtaProtocol.CAT_SHARE_FLAG
        ).toJson().toByteArray(Charsets.UTF_8)
    }

    private fun handleP2pWrite(value: ByteArray) {
        val text = String(value, Charsets.UTF_8)
        log("收到 P2P 写入: ${text.take(500)}")
        val o = runCatching { JSONObject(text) }.getOrNull()
        if (o == null) {
            log("P2pInfo 不是合法 JSON")
            return
        }
        val remoteKey = o.optString("key", "")
        if (remoteKey.isEmpty()) {
            log("P2pInfo 缺少 key 字段，无法建立会话密钥")
            return
        }
        val secret = runCatching { BleSecurity.sharedSecret(keyPair.private, remoteKey) }.getOrNull()
        if (secret == null) {
            log("ECDH 共享秘密计算失败")
            return
        }
        val ssid = BleSecurity.decryptField(secret, o.optString("ssid", ""))
        val psk = BleSecurity.decryptField(secret, o.optString("psk", ""))
        val peerMac = BleSecurity.decryptField(secret, o.optString("mac", ""))
        val rawHost = o.optString("host", "").trim()
        val host = when {
            rawHost.isEmpty() -> null
            rawHost.matches(Regex("^[0-9a-fA-F.:]+$")) -> rawHost
            else -> BleSecurity.decryptField(secret, rawHost)
        }
        val port = o.optInt("port", 0)
        val freq = o.optInt("freq", 0)
        log(
            "P2pInfo 解密结果: ssid=${ssid ?: "<失败>"} " +
                    "psk=${if (!psk.isNullOrEmpty()) "<ok ${psk.length}字符>" else "<失败>"} " +
                    "mac=${peerMac ?: "<失败>"} host=${host ?: "-"} port=$port freq=$freq catShare=${o.optInt("catShare", 0)}"
        )
        val info = P2pInfo(
            id = if (o.has("id") && !o.isNull("id")) o.opt("id")?.toString() else null,
            ssid = ssid,
            psk = psk,
            mac = peerMac,
            port = port,
            freq = freq,
            host = host,
            key = remoteKey,
            catShare = o.optInt("catShare", 0)
        )
        listener?.onP2pInfo(info)
    }

    private val gattCallback = object : BluetoothGattServerCallback() {

        override fun onConnectionStateChange(device: BluetoothDevice?, status: Int, newState: Int) {
            log("GATT 连接状态: ${device?.address} status=$status newState=$newState")
            if (newState == BluetoothGatt.STATE_DISCONNECTED && device?.address != null) {
                preparedBuffers.remove(device.address)
                cachedReadDeviceInfo.remove(device.address)
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            val data = when (characteristic.uuid) {
                MtaProtocol.CHAR_STATUS_UUID -> {
                    val key = device.address ?: "default"
                    if (offset == 0 || !cachedReadDeviceInfo.containsKey(key)) {
                        val built = buildDeviceInfo()
                        cachedReadDeviceInfo[key] = built
                        built
                    } else {
                        cachedReadDeviceInfo[key] ?: buildDeviceInfo()
                    }
                }
                else -> ByteArray(0)
            }
            val slice = if (offset >= data.size) ByteArray(0) else data.copyOfRange(offset, data.size)
            val ok = gattServer?.sendResponse(
                device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice
            ) ?: false
            log("READ ${characteristic.uuid} offset=$offset len=${slice.size} -> $ok")
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            val bytes = value ?: ByteArray(0)
            if (responseNeeded) {
                gattServer?.sendResponse(
                    device, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                    if (preparedWrite) bytes else null
                )
            }
            if (characteristic.uuid == MtaProtocol.CHAR_P2P_UUID) {
                if (preparedWrite) {
                    val buf = preparedBuffers.computeIfAbsent(device.address) { ByteArrayOutputStream() }
                    synchronized(buf) {
                        if (offset == 0) buf.reset()
                        buf.write(bytes)
                    }
                    log("WRITE(prepared) ${characteristic.uuid} offset=$offset len=${bytes.size}")
                } else {
                    handleP2pWrite(bytes)
                }
            } else {
                log("WRITE ${characteristic.uuid} prepared=$preparedWrite len=${bytes.size}")
            }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            val buf = preparedBuffers.remove(device.address)
            if (execute && buf != null) {
                val full = synchronized(buf) { buf.toByteArray() }
                log("EXECUTE_WRITE len=${full.size}")
                handleP2pWrite(full)
            } else {
                log("EXECUTE_WRITE execute=$execute (空或已取消)")
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor
        ) {
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, ByteArray(0))
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            }
        }
    }
}
