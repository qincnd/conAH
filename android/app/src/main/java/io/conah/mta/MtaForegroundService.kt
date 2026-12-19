package io.conah.mta

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import java.net.NetworkInterface
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * ConAH MTA 前台服务：
 *  1. 启动 BLE 广播 + GATT 服务端（等待附近的小米/互传联盟设备发现我们）
 *  2. 收到 P2pInfo → 加入 Wi-Fi Direct 群组 → wss://GO:port/websocket
 *  3. 处理 versionNegotiation / sendRequest → 回复 ack → GET /download?taskId= → 解压到 Download/ConAH
 *  4. 发送 action:99:status(type=1,"ok") 结束会话
 *  5. 通过常驻通知保活；被系统杀掉后 START_STICKY 重建（模块看门狗也会兜底拉起）
 */
class MtaForegroundService : Service() {

    companion object {
        const val NOTIF_CHANNEL = "conah_mta_status"
        const val NOTIF_ID = 0xC0A1
        const val ACTION_STOP = "io.conah.mta.action.STOP"
        const val PREFS = "conah"

        const val KEY_MAC = "mac"
        const val KEY_NAME = "device_name"
        const val KEY_AUTO_ACCEPT = "auto_accept"
        const val KEY_CLIP_SYNC = "clip_sync"
        const val KEY_PROXIMITY_PAIR = "proximity_pair"
        const val KEY_SHARE_TIMEOUT_MIN = "share_timeout_min"
        const val KEY_SHOW_NOTIF = "show_notif"
        const val KEY_SYNC_PORT = "sync_port"
        const val KEY_STATUS = "status"
        const val KEY_FILE_SHARE = "file_share"
        private const val NOTIF_CHANNEL_SILENT = "mta_service_silent"

        @Volatile
        var lastState: String = "未启动"
            private set

        @Volatile
        var isRunning: Boolean = false
            private set

        private const val USER_STOPPED_FILE = "user_stopped"

        fun isUserStopped(context: Context): Boolean =
            File(context.filesDir, USER_STOPPED_FILE).exists()

        fun isClipSyncEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_CLIP_SYNC, true)

        fun setClipSyncEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_CLIP_SYNC, enabled).apply()
            ClipTileService.requestRefresh(context)
        }

        fun isProximityPairEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PROXIMITY_PAIR, true)

        fun setProximityPairEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_PROXIMITY_PAIR, enabled).apply()
        }

        fun getShareTimeoutMin(context: Context): Int =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_SHARE_TIMEOUT_MIN, 10)

        fun setShareTimeoutMin(context: Context, minutes: Int) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_SHARE_TIMEOUT_MIN, minutes.coerceAtLeast(0)).apply()
        }

        fun isShowNotifEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SHOW_NOTIF, false)

        fun setShowNotifEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_SHOW_NOTIF, enabled).apply()
        }

        fun setUserStopped(context: Context, userStopped: Boolean) {
            runCatching {
                val f = File(context.filesDir, USER_STOPPED_FILE)
                if (userStopped) {
                    f.writeText("1\n")
                } else if (f.exists()) {
                    f.delete()
                }
            }
        }
    }

    private lateinit var prefs: SharedPreferences
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val shareTimeoutRunnable = Runnable {
        if (stopped) return@Runnable
        val mins = getShareTimeoutMin(this)
        if (mins <= 0) return@Runnable
        log("互传已达 ${mins} 分钟自动关闭时长，已自动关闭文件互传通道")
        runCatching { nearbyScanner?.stopAndClear() }
        nearbyScanner = null
        runCatching { gatt?.stop() }
        gatt = null
        if (!prefs.getBoolean(KEY_CLIP_SYNC, true)) {
            setUserStopped(this, true)
            stopped = true
            isRunning = false
            stopSelf()
        } else {
            setState(getString(R.string.notif_clip_active, ClipSyncServer.pairedCount()))
        }
        ConahTileService.requestRefresh(this)
    }

    private fun scheduleShareTimeout() {
        mainHandler.removeCallbacks(shareTimeoutRunnable)
        val mins = getShareTimeoutMin(this)
        if (mins > 0 && SystemEnv.isFileShareEnabled(this)) {
            mainHandler.postDelayed(shareTimeoutRunnable, mins * 60_000L)
            log("已设置互传自动关闭定时器: ${mins} 分钟")
        }
    }

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "conah-mta-worker").apply { isDaemon = true }
    }
    private val busy = AtomicBoolean(false)

    @Volatile
    private var gatt: MtaGattServer? = null

    @Volatile
    private var syncServer: ClipSyncServer? = null

    @Volatile
    private var nearbyScanner: NearbyScanner? = null

    @Volatile
    private var stopped = false

    private val nearbyListener: () -> Unit = {
        ConahTileService.requestRefresh(this)
    }

    private val shizukuListener: () -> Unit = {
        if (!stopped && ShizukuHelper.isAlive() && ShizukuHelper.isPermissionGranted()) {
            syncNotificationVisibility()
        }
    }

    private val systemStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (stopped) return
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> if (SystemEnv.isFileShareEnabled(this@MtaForegroundService)) {
                    nearbyScanner?.onScreenStateChanged(true)
                }
                Intent.ACTION_SCREEN_OFF -> nearbyScanner?.onScreenStateChanged(false)
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (state == BluetoothAdapter.STATE_ON) {
                        BleProximityBridge.start(this@MtaForegroundService)
                        if (SystemEnv.isFileShareEnabled(this@MtaForegroundService)) {
                            ensureGatt()
                            nearbyScanner?.onBluetoothStateChanged(true)
                        }
                    } else if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                        BleProximityBridge.stop()
                        nearbyScanner?.onBluetoothStateChanged(false)
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        ShizukuHelper.addListener(shizukuListener)
        createChannel()
        NearbyScanner.addListener(nearbyListener)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(systemStateReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(systemStateReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            setUserStopped(this, true)
            stopped = true
            isRunning = false
            lastState = "已关闭"
            prefs.edit().putString(KEY_STATUS, lastState).apply()
            runCatching { nearbyScanner?.stopAndClear() }
            nearbyScanner = null
            runCatching { BleProximityBridge.stop() }
            ConahTileService.requestRefresh(this)
            stopSelf()
            return START_NOT_STICKY
        }
        setUserStopped(this, false)
        stopped = false
        isRunning = true

        // 模块通过 `am start-foreground-service --es ...` 传配置；存进 prefs 供粘性重启使用
        if (intent != null) {
            val ed = prefs.edit()
            if (intent.hasExtra(KEY_MAC)) ed.putString(KEY_MAC, intent.getStringExtra(KEY_MAC) ?: "")
            if (intent.hasExtra(KEY_NAME)) ed.putString(KEY_NAME, intent.getStringExtra(KEY_NAME) ?: "")
            if (intent.hasExtra(KEY_AUTO_ACCEPT)) {
                ed.putBoolean(KEY_AUTO_ACCEPT, intent.getBooleanExtra(KEY_AUTO_ACCEPT, true))
            }
            if (intent.hasExtra(KEY_CLIP_SYNC)) {
                ed.putBoolean(KEY_CLIP_SYNC, intent.getBooleanExtra(KEY_CLIP_SYNC, true))
            }
            if (intent.hasExtra(KEY_SYNC_PORT)) {
                ed.putInt(KEY_SYNC_PORT, intent.getIntExtra(KEY_SYNC_PORT, ClipSyncServer.DEFAULT_PORT))
            }
            if (intent.hasExtra(SystemEnv.KEY_OS_MODE)) {
                val mode = intent.getStringExtra(SystemEnv.KEY_OS_MODE)?.trim()?.lowercase()
                ed.putString(
                    SystemEnv.KEY_OS_MODE,
                    when (mode) {
                        SystemEnv.MODE_HYPEROS -> SystemEnv.MODE_HYPEROS
                        SystemEnv.MODE_AOSP -> SystemEnv.MODE_AOSP
                        else -> SystemEnv.MODE_AUTO
                    }
                )
            } else if (intent.hasExtra(KEY_FILE_SHARE)) {
                val fs = intent.getBooleanExtra(KEY_FILE_SHARE, true)
                if (!fs) ed.putString(SystemEnv.KEY_OS_MODE, SystemEnv.MODE_HYPEROS)
            }
            if (intent.hasExtra(SystemEnv.KEY_AUTH_MODE)) {
                ed.putString(SystemEnv.KEY_AUTH_MODE, intent.getStringExtra(SystemEnv.KEY_AUTH_MODE) ?: SystemEnv.AUTH_AUTO)
            }
            if (intent.hasExtra(SystemEnv.KEY_HIDE_ICON)) {
                ed.putBoolean(SystemEnv.KEY_HIDE_ICON, intent.getBooleanExtra(SystemEnv.KEY_HIDE_ICON, false))
            }
            if (intent.hasExtra(SystemEnv.KEY_AUTO_START)) {
                ed.putBoolean(SystemEnv.KEY_AUTO_START, intent.getBooleanExtra(SystemEnv.KEY_AUTO_START, true))
            }
            if (intent.hasExtra(SystemEnv.KEY_MODULE_MODE)) {
                ed.putBoolean(SystemEnv.KEY_MODULE_MODE, intent.getBooleanExtra(SystemEnv.KEY_MODULE_MODE, false))
            }
            if (intent.hasExtra(SystemEnv.KEY_ROOT_FRAMEWORK)) {
                ed.putString(SystemEnv.KEY_ROOT_FRAMEWORK, intent.getStringExtra(SystemEnv.KEY_ROOT_FRAMEWORK) ?: "")
            }
            if (intent.hasExtra(KEY_SHARE_TIMEOUT_MIN)) {
                ed.putInt(KEY_SHARE_TIMEOUT_MIN, intent.getIntExtra(KEY_SHARE_TIMEOUT_MIN, 10))
            }
            if (intent.hasExtra(KEY_SHOW_NOTIF)) {
                ed.putBoolean(KEY_SHOW_NOTIF, intent.getBooleanExtra(KEY_SHOW_NOTIF, false))
            }
            if (intent.hasExtra(KEY_PROXIMITY_PAIR)) {
                ed.putBoolean(KEY_PROXIMITY_PAIR, intent.getBooleanExtra(KEY_PROXIMITY_PAIR, true))
            }
            ed.apply()
        }

        // 按 ROM 自动/强制切换组件可见性（HyperOS 隐藏文件互传入口，模块模式可自动隐藏桌面图标）
        SystemEnv.applyComponentVisibility(this)
        val fileShareEnabled = SystemEnv.isFileShareEnabled(this)

        startForegroundCompat()
        ensureSyncServer()
        BleProximityBridge.start(this)
        if (prefs.getBoolean(KEY_CLIP_SYNC, true)) {
            worker.execute {
                runCatching { ClipDaemonLauncher.ensureStarted(this) }
            }
        }

        if (fileShareEnabled) {
            ensureGatt()
            ensureNearbyScanner()
            scheduleShareTimeout()
        } else {
            mainHandler.removeCallbacks(shareTimeoutRunnable)
            runCatching { nearbyScanner?.stopAndClear() }
            nearbyScanner = null
            runCatching { gatt?.stop() }
            gatt = null
            val clipState = if (prefs.getBoolean(KEY_CLIP_SYNC, true)) {
                getString(R.string.notif_clip_active, ClipSyncServer.pairedCount())
            } else {
                getString(R.string.notif_clip_paused)
            }
            setState(clipState)
            log("检测到 ${SystemEnv.romLabel()}，已进入精简模式：停用本模块 BLE/Wi-Fi Direct 文件互传，仅保留配对与共享剪贴板")
        }

        ConahTileService.requestRefresh(this)
        ClipTileService.requestRefresh(this)
        return START_STICKY
    }

    override fun onDestroy() {
        stopped = true
        isRunning = false
        mainHandler.removeCallbacks(shareTimeoutRunnable)
        NearbyScanner.removeListener(nearbyListener)
        ShizukuHelper.removeListener(shizukuListener)
        runCatching { unregisterReceiver(systemStateReceiver) }
        runCatching { nearbyScanner?.stopAndClear() }
        nearbyScanner = null
        runCatching { BleProximityBridge.stop() }
        runCatching { syncServer?.stop() }
        syncServer = null
        runCatching { gatt?.stop() }
        gatt = null
        worker.shutdownNow()
        ConahTileService.requestRefresh(this)
        ClipTileService.requestRefresh(this)
        super.onDestroy()
    }

    private fun ensureNearbyScanner() {
        if (nearbyScanner != null) return
        val sc = NearbyScanner(this)
        sc.start()
        nearbyScanner = sc
    }

    private fun ensureSyncServer() {
        if (syncServer != null) return
        val port = prefs.getInt(KEY_SYNC_PORT, ClipSyncServer.DEFAULT_PORT)
            .takeIf { it in 1024..65535 } ?: ClipSyncServer.DEFAULT_PORT
        val srv = ClipSyncServer(
            context = this,
            port = port,
            deviceNameProvider = {
                val cfgName = prefs.getString(KEY_NAME, null)?.trim()
                if (!cfgName.isNullOrEmpty() && cfgName != "ConAH-AOSP") cfgName else defaultName()
            },
            macProvider = {
                if (SystemEnv.isFileShareEnabled(this)) gatt?.mac ?: prefs.getString(KEY_MAC, null) else ""
            },
            bleStateProvider = {
                if (SystemEnv.isFileShareEnabled(this)) lastState else getString(R.string.hyperos_mode_state)
            },
            autoAcceptProvider = {
                if (SystemEnv.isFileShareEnabled(this)) prefs.getBoolean(KEY_AUTO_ACCEPT, true) else false
            },
            clipSyncProvider = { prefs.getBoolean(KEY_CLIP_SYNC, true) },
            onClipSyncChanged = { enabled ->
                prefs.edit().putBoolean(KEY_CLIP_SYNC, enabled).apply()
                if (!SystemEnv.isFileShareEnabled(this)) {
                    setState(
                        if (enabled) getString(R.string.notif_clip_active, ClipSyncServer.pairedCount())
                        else getString(R.string.notif_clip_paused)
                    )
                }
            },
            onReloadRequested = {
                SystemEnv.applyComponentVisibility(this)
                if (SystemEnv.isFileShareEnabled(this)) ensureGatt()
            }
        )
        srv.start()
        syncServer = srv
    }

    // ---------------- 状态 / 通知 ----------------

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val chVisible = NotificationChannel(
            NOTIF_CHANNEL, getString(R.string.notif_channel_name), NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        val chSilent = NotificationChannel(
            NOTIF_CHANNEL_SILENT, getString(R.string.notif_channel_silent_name), NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_SECRET
        }
        nm.createNotificationChannel(chVisible)
        nm.createNotificationChannel(chSilent)
    }

    private fun buildNotification(text: String): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this, 1,
            Intent(this, MtaForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val isHyper = SystemEnv.isHyperOsMode(this)
        val showVisible = isShowNotifEnabled(this)
        val channelId = if (showVisible) NOTIF_CHANNEL else NOTIF_CHANNEL_SILENT
        val builder = Notification.Builder(this, channelId)
            .setSmallIcon(if (isHyper) R.drawable.ic_tile_clip else R.drawable.ic_tile_conah)
            .setContentTitle(getString(if (isHyper) R.string.clip_tile_label else R.string.app_name))
            .setContentText(text)
            .setContentIntent(openPi)
            .setOngoing(showVisible)
            .setVisibility(if (showVisible) Notification.VISIBILITY_PUBLIC else Notification.VISIBILITY_SECRET)
            .addAction(Notification.Action.Builder(null, getString(R.string.notif_action_stop), stopPi).build())
        if (!showVisible && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_DEFERRED)
        }
        return builder.build()
    }

    private fun syncNotificationVisibility() {
        val showVisible = isShowNotifEnabled(this)
        val uid = android.os.Process.myUid()
        val key = "0|$packageName|$NOTIF_ID|null|$uid"
        val cmd = if (showVisible) {
            "cmd notification unsnooze '$key' >/dev/null 2>&1"
        } else {
            // 仅静默隐藏前台服务常驻通知 (49313)，不影响蓝牙靠近配对请求通知 (49000+)
            "sleep 0.4; cmd notification snooze --for 604800000 '$key' >/dev/null 2>&1"
        }
        worker.execute {
            runCatching {
                when {
                    ShizukuHelper.isAlive() && ShizukuHelper.isPermissionGranted() -> {
                        ShizukuHelper.execDetached(cmd)
                    }
                    ClipDaemonLauncher.hasRootBinary() -> {
                        Runtime.getRuntime().exec(arrayOf("su", "-c", cmd)).waitFor()
                    }
                }
            }
        }
    }

    private fun startForegroundCompat() {
        val n = buildNotification(localizedState(lastState))
        startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        syncNotificationVisibility()
    }

    private fun setState(text: String) {
        lastState = text
        prefs.edit().putString(KEY_STATUS, text).apply()
        if (isShowNotifEnabled(this)) {
            runCatching {
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(localizedState(text)))
            }
        }
        ConahTileService.requestRefresh(this)
    }

    private fun localizedState(s: String): String = s

    private fun log(msg: String) = ConahLog.d(this, msg)

    // ---------------- BLE ----------------

    private fun defaultName(): String {
        val fromGlobal = runCatching {
            android.provider.Settings.Global.getString(contentResolver, "device_name")
        }.getOrNull()?.trim()
        if (!fromGlobal.isNullOrEmpty()) return fromGlobal.take(16)
        return Build.MODEL.take(16)
    }

    private fun ensureGatt() {
        val cfgName = prefs.getString(KEY_NAME, null)?.trim()
        val name = if (!cfgName.isNullOrEmpty() && cfgName != "ConAH-AOSP") cfgName else defaultName()
        val mac = resolveMacAddress()
        val cur = gatt
        if (cur != null) {
            if (cur.deviceName == name && cur.mac == mac) return
            log("配置变化，重启 GATT: name=$name mac=$mac")
            cur.stop()
            gatt = null
        }
        val server = MtaGattServer(this, mac, name)
        server.listener = object : MtaGattServer.Listener {
            override fun onStateChanged(state: String) = setState(state)
            override fun onP2pInfo(info: P2pInfo) = onIncomingP2p(info)
        }
        if (server.start()) {
            gatt = server
        } else {
            val err = server.lastError ?: "未知错误"
            log("GATT 启动失败: $err")
            setState("启动失败: $err")
        }
    }

    /**
     * 解析本机 Wi-Fi Direct (p2p0) MAC，按可信度依次尝试：
     *  1) 模块通过 Intent extra 传入的 mac
     *  2) /sys/class/net/p2p0/address
     *  3) NetworkInterface("p2p0").hardwareAddress（需要 LOCAL_MAC_ADDRESS）
     *  4) 模块写入 App filesDir/p2p0_mac 的兜底文件
     *  5) WifiP2pManager.requestDeviceInfo().deviceAddress
     */
    private fun resolveMacAddress(): String? {
        val bad = setOf("", "00:00:00:00:00:00", "02:00:00:00:00:00", "null")
        fun pickValid(list: List<String?>): String? = list.firstOrNull {
            val v = it?.trim()?.lowercase() ?: return@firstOrNull false
            v !in bad
        }?.trim()?.lowercase()

        val candidates = ArrayList<String?>()
        candidates.add(prefs.getString(KEY_MAC, null))

        runCatching {
            val f = File("/sys/class/net/p2p0/address")
            if (f.canRead()) candidates.add(f.readText().trim())
        }
        runCatching {
            val nics = NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
            val p2p0 = nics.firstOrNull { it.name == "p2p0" }
            val hw = p2p0?.hardwareAddress
            if (hw != null && hw.isNotEmpty()) {
                candidates.add(hw.joinToString(":") { String.format("%02x", it) })
            }
        }
        runCatching {
            val f = File(filesDir, "p2p0_mac")
            if (f.exists()) candidates.add(f.readText().trim())
        }

        // 已有有效 MAC 时不再调用 WifiP2pManager，避免额外耗时；
        // 且仅在非主线程时同步等待主线程回调，防止在主线程上 latch.await 死锁 3 秒。
        if (pickValid(candidates) == null && Looper.myLooper() != Looper.getMainLooper()) {
            runCatching {
                val mgr = getSystemService(WifiP2pManager::class.java)
                val ch = mgr?.initialize(this, Looper.getMainLooper(), null)
                if (mgr != null && ch != null) {
                    val latch = CountDownLatch(1)
                    val ref = AtomicReference<WifiP2pDevice?>(null)
                    mgr.requestDeviceInfo(ch, WifiP2pManager.DeviceInfoListener { d ->
                        ref.set(d)
                        latch.countDown()
                    })
                    if (latch.await(3, TimeUnit.SECONDS)) {
                        ref.get()?.deviceAddress?.let { candidates.add(it) }
                    }
                }
            }
        } else if (pickValid(candidates) == null) {
            // 主线程兜底：异步查询 WifiP2pManager，拿到有效 MAC 后自动重启 GATT 更新 DeviceInfo
            runCatching {
                val mgr = getSystemService(WifiP2pManager::class.java)
                val ch = mgr?.initialize(this, Looper.getMainLooper(), null)
                if (mgr != null && ch != null) {
                    mgr.requestDeviceInfo(ch, WifiP2pManager.DeviceInfoListener { d ->
                        val addr = d?.deviceAddress?.trim()?.lowercase()
                        if (!addr.isNullOrEmpty() && addr !in bad && !stopped) {
                            prefs.edit().putString(KEY_MAC, addr).apply()
                            ensureGatt()
                        }
                    })
                }
            }
        }

        val chosen = pickValid(candidates)
        log("resolveMac 候选=${candidates.joinToString(" | ")} → 选用=${chosen ?: "无"}")
        return chosen
    }

    // ---------------- 接收会话 ----------------

    private fun onIncomingP2p(info: P2pInfo) {
        if (stopped) return
        if (!busy.compareAndSet(false, true)) {
            log("已有接收任务进行中，忽略本次 P2pInfo")
            return
        }
        worker.execute {
            try {
                runReceiveSession(info)
            } catch (t: Throwable) {
                log("接收流程异常: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                busy.set(false)
                if (!stopped) setState("广播中 · 等待附近设备")
            }
        }
    }

    private fun runReceiveSession(info: P2pInfo) {
        if (info.host.isNullOrBlank() && (info.ssid.isNullOrBlank() || info.psk.isNullOrBlank())) {
            log("P2pInfo 缺少 host 且 ssid/psk 为空（解密失败？），放弃本次接收")
            return
        }
        val port = info.port
        if (port <= 0 || port > 65535) {
            log("P2pInfo.port 非法: $port")
            return
        }

        setState("正在连接发送端网络…")
        scheduleShareTimeout()
        val p2p = P2pConnector(this)
        try {
            val conn = p2p.join(info) ?: run {
                log("连接发送端网络失败（如已开启个人热点，请尝试关闭热点后重试）")
                setState(getString(R.string.recv_fail_hotspot_hint))
                return
            }
            val host = conn.host
            log("发送端地址: $host:$port (mode=${conn.mode})")

            MiniWebSocket.connect(host, port, network = conn.network).use { ws ->
                log("WebSocket 已连接 wss://$host:$port${MtaProtocol.WS_PATH}")
                setState("已连接发送端，等待请求…")

                var done = false
                while (!done && !stopped) {
                    val text = ws.readText() ?: break
                    log("WS << ${text.take(3000)}")
                    val msg = WsMessage.parse(text) ?: continue
                    when {
                        msg.type == "action" && msg.name == "versionNegotiation" -> {
                            val replyPayload = JSONObject()
                                .put("version", 1)
                                .put("threadLimit", 5)
                            val ack = WsMessage("ack", msg.seq, "versionNegotiation", replyPayload).serialize()
                            ws.sendText(ack)
                            log("WS >> $ack")
                        }
                        msg.type == "action" && msg.name == "sendRequest" -> {
                            done = handleSendRequest(ws, msg, host, port, info, conn.network)
                        }
                        msg.type == "ack" -> log("收到 ack: ${msg.seq}:${msg.name}")
                        else -> log("未处理的消息: ${msg.type}:${msg.seq}:${msg.name}")
                    }
                }
            }
        } catch (t: Throwable) {
            log("会话失败: ${t.javaClass.simpleName}: ${t.message}（如已开启个人热点，请尝试关闭热点后重试）")
            setState(getString(R.string.recv_fail_hotspot_hint))
        } finally {
            p2p.disconnect()
        }
    }

    /** @return true 表示本次会话结束 */
    private fun handleSendRequest(
        ws: MiniWebSocket,
        msg: WsMessage,
        host: String,
        port: Int,
        info: P2pInfo,
        network: android.net.Network?
    ): Boolean {
        val payload = msg.payload
        val taskId = MtaProtocol.pickTaskId(payload, info.id)
        val names = MtaProtocol.pickFileNames(payload)
        val text = MtaProtocol.pickText(payload)
        log("sendRequest: taskId=$taskId files=[${names.joinToString(",")}] text=${text?.take(80) ?: "无"}")

        if (!prefs.getBoolean(KEY_AUTO_ACCEPT, true)) {
            log("AUTO_ACCEPT=false：不回复 ack，发送端将等待超时")
            setState("有来件请求，但 AUTO_ACCEPT=false")
            return true
        }

        val ack = WsMessage("ack", msg.seq, "sendRequest", null).serialize()
        ws.sendText(ack)
        log("WS >> $ack")

        val id = taskId?.takeIf { it.isNotBlank() } ?: "0"
        if (taskId.isNullOrBlank()) log("未能从 sendRequest 解析出 taskId，回退使用 taskId=$id")

        setState("正在接收 ${if (names.isEmpty()) "文件" else names.size.toString() + " 个文件"}…")
        val count = HttpDownloader.downloadAndExtract(this, host, port, id, network = network)
        log("下载完成: $count 个文件 → Download/ConAH")

        val statusPayload = JSONObject()
            .put("type", 1)
            .put("id", id)
            .put("taskId", id)
            .put("reason", "ok")
            .put("status", "ok")
            .put("files", count)
        val status = WsMessage("action", 99, "status", statusPayload).serialize()
        runCatching { ws.sendText(status) }
        log("WS >> $status")

        // 等待发送端读取 status 并回 ack/关闭（最多 1.5s），避免立即断网导致发送端误判失败
        ws.setReadTimeout(1500)
        runCatching {
            val tail = ws.readText()
            if (tail != null) log("WS << ${tail.take(500)}")
        }

        setState("已接收 $count 个文件 → Download/ConAH")
        return true
    }
}
