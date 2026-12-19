package io.conah.mta

import android.app.Person
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 亮屏低功耗硬件过滤 BLE 扫描器 + Android 原生 Direct Share（Sharing Shortcuts）同步器。
 *
 * - 仅在互传服务开启且屏幕亮起时运行硬件过滤扫描（只匹配 MTA Service UUID 0x3331，低功耗模式）。
 * - 息屏立即暂停扫描；设备超过 30 秒未再收到广播自动过期移除。
 * - 自动把附近发现的设备同步到系统 ShortcutManager，使其直接显示在 Android 15 系统分享页的
 *   Direct Share（「推荐分享对象」）行中，用户点击即可跳过选设备列表直接发送。
 */
class NearbyScanner(private val context: Context) {

    data class NearbyDevice(
        val device: BluetoothDevice,
        val address: String,
        val name: String,
        val rssi: Int,
        val lastSeenMs: Long
    ) {
        val shortcutId: String get() = shortcutIdFor(address)
    }

    companion object {
        const val DIRECT_SHARE_CATEGORY = "io.conah.mta.category.DIRECT_SHARE"
        const val SHORTCUT_PREFIX = "conah_dev_"
        private const val DEVICE_TTL_MS = 30_000L
        private const val SWEEP_INTERVAL_MS = 5_000L
        private const val MAX_DIRECT_SHARE = 4

        private val lock = Any()
        private val devices = LinkedHashMap<String, NearbyDevice>()
        private val listeners = CopyOnWriteArrayList<() -> Unit>()
        private var publishedShortcuts: Map<String, String> = emptyMap()

        private val AVATAR_PALETTE = intArrayOf(
            0xFF1A73E8.toInt(), // Google Blue
            0xFF00897B.toInt(), // Teal
            0xFF5E35B1.toInt(), // Deep Purple
            0xFF0288D1.toInt(), // Light Blue
            0xFF3949AB.toInt(), // Indigo
            0xFF00838F.toInt(), // Cyan
            0xFF2E7D32.toInt()  // Green
        )

        fun shortcutIdFor(address: String): String =
            SHORTCUT_PREFIX + address.replace(":", "").lowercase()

        fun addListener(listener: () -> Unit) {
            listeners.addIfAbsent(listener)
        }

        fun removeListener(listener: () -> Unit) {
            listeners.remove(listener)
        }

        fun snapshot(): List<NearbyDevice> {
            val now = SystemClock.elapsedRealtime()
            synchronized(lock) {
                return devices.values
                    .filter { now - it.lastSeenMs <= DEVICE_TTL_MS }
                    .sortedByDescending { it.rssi }
            }
        }

        fun count(): Int = snapshot().size

        fun getByShortcutId(shortcutId: String?): NearbyDevice? {
            if (shortcutId.isNullOrBlank()) return null
            val now = SystemClock.elapsedRealtime()
            synchronized(lock) {
                return devices.values.firstOrNull {
                    it.shortcutId == shortcutId && now - it.lastSeenMs <= DEVICE_TTL_MS
                }
            }
        }

        fun extractDeviceName(result: ScanResult): String {
            val sr = result.scanRecord
            val mtaNameBytes = sr?.getServiceData(ParcelUuid(MtaProtocol.SCAN_NAME_UUID))
            val fallbackName = sr?.deviceName ?: runCatching { result.device?.name }.getOrNull()
            return MtaProtocol.parseScanResponseName(mtaNameBytes, fallbackName)
        }

        /**
         * 记录一次 BLE 扫描结果（供后台扫描器和 ShareActivity 高速扫描共用）。
         * @return true 表示列表结构或设备名发生了变化
         */
        fun recordScanResult(context: Context, result: ScanResult): Boolean {
            val dev = result.device ?: return false
            val addr = dev.address ?: return false
            val rawName = extractDeviceName(result)
            val now = SystemClock.elapsedRealtime()

            var changed = false
            synchronized(lock) {
                val prev = devices[addr]
                val betterName = if (rawName == "MTA 设备" && prev != null && prev.name != "MTA 设备") {
                    prev.name
                } else {
                    rawName
                }
                if (prev == null || prev.name != betterName) {
                    changed = true
                }
                if (betterName != "MTA 设备") {
                    val it = devices.entries.iterator()
                    while (it.hasNext()) {
                        val e = it.next()
                        if (e.key != addr && e.value.name.equals(betterName, ignoreCase = true)) {
                            it.remove()
                            changed = true
                        }
                    }
                }
                devices[addr] = NearbyDevice(
                    device = dev,
                    address = addr,
                    name = betterName,
                    rssi = result.rssi,
                    lastSeenMs = now
                )
            }
            if (changed) {
                syncDirectShareShortcuts(context)
                notifyListeners()
            }
            return changed
        }

        fun sweepExpired(context: Context): Boolean {
            val now = SystemClock.elapsedRealtime()
            var removedAny = false
            synchronized(lock) {
                val it = devices.entries.iterator()
                while (it.hasNext()) {
                    if (now - it.next().value.lastSeenMs > DEVICE_TTL_MS) {
                        it.remove()
                        removedAny = true
                    }
                }
            }
            if (removedAny) {
                syncDirectShareShortcuts(context)
                notifyListeners()
            }
            return removedAny
        }

        fun clearAll(context: Context) {
            synchronized(lock) {
                devices.clear()
            }
            clearShortcuts(context)
            notifyListeners()
        }

        fun syncDirectShareShortcuts(context: Context) {
            val sm = context.getSystemService(ShortcutManager::class.java) ?: return
            val top = snapshot().take(MAX_DIRECT_SHARE)
            val desired = LinkedHashMap<String, String>()
            for (d in top) {
                desired[d.shortcutId] = d.name
            }

            synchronized(lock) {
                if (desired == publishedShortcuts) return
            }

            val prevKeys = synchronized(lock) { publishedShortcuts.keys.toSet() }
            val toRemove = (prevKeys - desired.keys).toList()
            if (toRemove.isNotEmpty()) {
                runCatching { sm.removeDynamicShortcuts(toRemove) }
                runCatching { sm.removeLongLivedShortcuts(toRemove) }
            }

            val prevMap = synchronized(lock) { publishedShortcuts }
            var rank = 0
            for (d in top) {
                val sid = d.shortcutId
                val prevName = prevMap[sid]
                if (prevName != d.name) {
                    val person = Person.Builder()
                        .setName(d.name)
                        .setKey(sid)
                        .build()
                    val shortcut = ShortcutInfo.Builder(context, sid)
                        .setShortLabel(d.name.take(24))
                        .setLongLabel(d.name.take(24))
                        .setIcon(buildDeviceAvatar(d.name))
                        .setLongLived(true)
                        .setCategories(setOf(DIRECT_SHARE_CATEGORY))
                        .setPerson(person)
                        .setRank(rank)
                        .setIntent(
                            Intent(Intent.ACTION_MAIN)
                                .setClass(context, MainActivity::class.java)
                        )
                        .build()
                    runCatching { sm.pushDynamicShortcut(shortcut) }
                        .onFailure { ConahLog.d(context, "pushDynamicShortcut 失败: ${it.message}") }
                }
                rank++
            }

            synchronized(lock) {
                publishedShortcuts = desired
            }
            ConahLog.d(
                context,
                "Direct Share 同步: ${if (top.isEmpty()) "无附近设备" else top.joinToString(", ") { it.name }}"
            )
        }

        private fun clearShortcuts(context: Context) {
            val sm = context.getSystemService(ShortcutManager::class.java) ?: return
            val existingIds = runCatching {
                sm.dynamicShortcuts.map { it.id }.filter { it.startsWith(SHORTCUT_PREFIX) }
            }.getOrDefault(emptyList())
            val prevIds = synchronized(lock) {
                val s = publishedShortcuts.keys.toList()
                publishedShortcuts = emptyMap()
                s
            }
            val all = (existingIds + prevIds).distinct()
            if (all.isNotEmpty()) {
                runCatching { sm.removeDynamicShortcuts(all) }
                runCatching { sm.removeLongLivedShortcuts(all) }
            }
        }

        fun colorForName(name: String): Int {
            val idx = (name.hashCode() and 0x7FFFFFFF) % AVATAR_PALETTE.size
            return AVATAR_PALETTE[idx]
        }

        fun initialForName(name: String): String {
            val trimmed = name.trim()
            if (trimmed.isEmpty()) return "M"
            val first = trimmed.first()
            return first.uppercaseChar().toString()
        }

        private fun buildDeviceAvatar(name: String): Icon {
            val size = 108
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawColor(colorForName(name))

            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 44f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            val label = initialForName(name)
            val fm = paint.fontMetrics
            val baseline = size / 2f - (fm.ascent + fm.descent) / 2f
            canvas.drawText(label, size / 2f, baseline, paint)
            return Icon.createWithAdaptiveBitmap(bmp)
        }

        private fun notifyListeners() {
            for (l in listeners) {
                runCatching { l() }
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var scanner: BluetoothLeScanner? = null

    @Volatile
    private var active = false

    @Volatile
    private var scanning = false

    private val sweepTask = object : Runnable {
        override fun run() {
            if (!active) return
            sweepExpired(context)
            handler.postDelayed(this, SWEEP_INTERVAL_MS)
        }
    }

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!active) return
            recordScanResult(context, result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            if (!active) return
            for (r in results) recordScanResult(context, r)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            ConahLog.d(context, "后台 BLE 扫描失败: code=$errorCode")
        }
    }

    fun start() {
        active = true
        handler.removeCallbacks(sweepTask)
        handler.postDelayed(sweepTask, SWEEP_INTERVAL_MS)
        val pm = context.getSystemService(PowerManager::class.java)
        val interactive = pm?.isInteractive ?: true
        if (interactive) {
            startBleScanInternal()
        } else {
            ConahLog.d(context, "后台扫描待命（当前息屏）")
        }
    }

    fun stopAndClear() {
        active = false
        handler.removeCallbacks(sweepTask)
        stopBleScanInternal()
        clearAll(context)
    }

    fun onScreenStateChanged(screenOn: Boolean) {
        if (!active) return
        if (screenOn) {
            startBleScanInternal()
        } else {
            stopBleScanInternal()
        }
    }

    fun onBluetoothStateChanged(enabled: Boolean) {
        if (!active) return
        if (enabled) {
            val pm = context.getSystemService(PowerManager::class.java)
            if (pm?.isInteractive != false) {
                startBleScanInternal()
            }
        } else {
            stopBleScanInternal()
            clearAll(context)
        }
    }

    private fun startBleScanInternal() {
        if (scanning) return
        val btMgr = context.getSystemService(BluetoothManager::class.java)
        val adapter = btMgr?.adapter
        if (adapter == null || !adapter.isEnabled) return
        val sc = adapter.bluetoothLeScanner ?: return
        scanner = sc
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(MtaProtocol.ADV_SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .build()
        runCatching {
            sc.startScan(listOf(filter), settings, callback)
            scanning = true
            ConahLog.d(context, "后台低功耗硬件过滤扫描已启动 (UUID 0x3331)")
        }.onFailure {
            scanning = false
            ConahLog.d(context, "启动后台 BLE 扫描异常: ${it.message}")
        }
    }

    private fun stopBleScanInternal() {
        if (!scanning) return
        scanning = false
        runCatching { scanner?.stopScan(callback) }
        ConahLog.d(context, "后台 BLE 扫描已暂停")
    }
}
