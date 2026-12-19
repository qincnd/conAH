package io.conah.mta

import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView

/**
 * 系统分享面板入口（ACTION_SEND / ACTION_SEND_MULTIPLE & Direct Share）：
 *  - 若由系统分享页的 Direct Share 行直接点选具体设备进入（携带 EXTRA_SHORTCUT_ID），
 *    立即自动连接该设备开始发送，无需再次点选。
 *  - 若由「ConAH 互传」图标进入，以贴合 AOSP 原生风格的底部半屏卡片展示，
 *    立即加载后台已发现设备并叠加高速 BLE 扫描，点击设备卡片即刻发送。
 */
class ShareActivity : Activity() {

    private data class FoundDevice(
        val device: BluetoothDevice,
        val address: String,
        val name: String,
        val rssi: Int
    )

    private lateinit var subtitleView: TextView
    private lateinit var statusView: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var deviceContainer: LinearLayout
    private lateinit var btnRescan: TextView
    private lateinit var btnClose: TextView

    private val foundMap = LinkedHashMap<String, FoundDevice>()
    private var sharedUris: List<Uri> = emptyList()
    private var sharedText: String? = null
    private var pendingShortcutId: String? = null

    private var scanner: BluetoothLeScanner? = null
    private var activeSender: MtaSender? = null
    private var scanning = false
    private var lastRefreshMs = 0L
    private var lastAttemptMs = 0L

    private var isDark = false
    private var colorSheetBg = 0
    private var colorCardBg = 0
    private var colorTextPrimary = 0
    private var colorTextSecondary = 0
    private var colorHandle = 0
    private var colorAccent = 0
    private var colorBtnBg = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // HyperOS / MIUI 精简模式：若被显式拉起，直接转交系统小米互传并隐藏自身
        if (!SystemEnv.isFileShareEnabled(this)) {
            SystemEnv.applyComponentVisibility(this)
            val txt = intent?.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
            val hasStream = extractUris(intent).isNotEmpty()
            if (hasStream) {
                SystemEnv.forwardFilesToSystemMiShare(this, intent)
            } else if (!txt.isNullOrBlank()) {
                startActivity(
                    Intent(this, TextShareActivity::class.java)
                        .setAction(Intent.ACTION_SEND)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, txt)
                )
            }
            finish()
            return
        }

        resolveThemeColors()
        sharedUris = extractUris(intent)
        if (sharedUris.isEmpty() && intent?.action == Intent.ACTION_SEND) {
            sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
        }
        val shortcutId = intent?.getStringExtra(Intent.EXTRA_SHORTCUT_ID)

        buildBottomSheetUi()

        if (sharedUris.isEmpty() && sharedText.isNullOrBlank()) {
            progressBar.visibility = View.GONE
            statusView.text = getString(R.string.share_no_files)
            renderDeviceCards()
            return
        }

        // 预先注入后台扫描器已缓存的附近设备（0ms 首屏展示）
        for (d in NearbyScanner.snapshot()) {
            foundMap[d.address] = FoundDevice(d.device, d.address, d.name, d.rssi)
        }
        renderDeviceCards()

        // 若来自系统分享页 Direct Share 点击，直接向目标设备发起发送
        if (!shortcutId.isNullOrBlank()) {
            val cached = NearbyScanner.getByShortcutId(shortcutId)
                ?: foundMap.values.firstOrNull { NearbyScanner.shortcutIdFor(it.address) == shortcutId }
            if (cached != null) {
                val target = when (cached) {
                    is NearbyScanner.NearbyDevice -> FoundDevice(cached.device, cached.address, cached.name, cached.rssi)
                    is FoundDevice -> cached
                    else -> null
                }
                if (target != null) {
                    startSending(target)
                    return
                }
            }
            pendingShortcutId = shortcutId
            statusView.text = getString(R.string.share_locating)
        }

        startScan()
    }

    override fun onDestroy() {
        stopScan()
        activeSender?.cancel()
        activeSender = null
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun resolveThemeColors() {
        isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        if (isDark) {
            colorSheetBg = Color.parseColor("#1E1F24")
            colorCardBg = Color.parseColor("#2A2C33")
            colorTextPrimary = Color.parseColor("#ECEEF2")
            colorTextSecondary = Color.parseColor("#A6ABB6")
            colorHandle = Color.parseColor("#5A5E6A")
            colorAccent = Color.parseColor("#8AB4F8")
            colorBtnBg = Color.parseColor("#32353E")
        } else {
            colorSheetBg = Color.parseColor("#F7F9FC")
            colorCardBg = Color.parseColor("#FFFFFF")
            colorTextPrimary = Color.parseColor("#1B1C20")
            colorTextSecondary = Color.parseColor("#5E636E")
            colorHandle = Color.parseColor("#C4C8D0")
            colorAccent = Color.parseColor("#1A73E8")
            colorBtnBg = Color.parseColor("#E6ECF5")
        }
    }

    private fun buildBottomSheetUi() {
        val backdrop = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener {
                if (activeSender == null) finish()
            }
        }

        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            background = GradientDrawable().apply {
                setColor(colorSheetBg)
                val r = dp(28).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(dp(20), dp(12), dp(20), dp(20))
        }

        // 适配手势导航栏底部安全间距
        sheet.setOnApplyWindowInsetsListener { v, insets ->
            val navBottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.navigationBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            v.setPadding(dp(20), dp(12), dp(20), dp(20) + navBottom)
            insets
        }

        // 顶部拖拽指示条
        val handle = View(this).apply {
            background = GradientDrawable().apply {
                setColor(colorHandle)
                cornerRadius = dp(2).toFloat()
            }
        }
        sheet.addView(
            handle,
            LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        )

        // 标题与文件摘要
        val titleView = TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 19f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(colorTextPrimary)
        }
        subtitleView = TextView(this).apply {
            text = buildFileSummary(sharedUris)
            textSize = 13f
            setTextColor(colorTextSecondary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        sheet.addView(titleView)
        sheet.addView(
            subtitleView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
                bottomMargin = dp(14)
            }
        )

        // 状态行（进度菊花 + 状态文案）
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
        }
        statusView = TextView(this).apply {
            textSize = 13.5f
            setTextColor(colorTextSecondary)
            text = getString(R.string.share_scanning)
        }
        statusRow.addView(
            progressBar,
            LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(8) }
        )
        statusRow.addView(
            statusView,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        sheet.addView(
            statusRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        )

        // 设备列表滚动区
        deviceContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(
                deviceContainer,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        sheet.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            }
        )

        // 底部双胶囊按钮
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        btnRescan = makePillButton(getString(R.string.share_btn_rescan), colorBtnBg, colorTextPrimary) {
            if (activeSender == null) restartScan()
        }
        btnClose = makePillButton(getString(R.string.share_btn_close), colorBtnBg, colorTextPrimary) {
            activeSender?.cancel()
            finish()
        }
        btnRow.addView(
            btnRescan,
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(10) }
        )
        btnRow.addView(
            btnClose,
            LinearLayout.LayoutParams(0, dp(44), 1f)
        )
        sheet.addView(btnRow)

        backdrop.addView(
            sheet,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )
        setContentView(backdrop)
    }

    private fun makePillButton(label: String, bgColor: Int, textColor: Int, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 14f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(textColor)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(22).toFloat()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun buildFileSummary(uris: List<Uri>): String {
        val txt = sharedText
        if (uris.isEmpty() && !txt.isNullOrBlank()) {
            val preview = txt.trim().replace('\n', ' ').take(28)
            return getString(R.string.share_send_text, preview)
        }
        if (uris.isEmpty()) return getString(R.string.share_no_files)
        if (uris.size > 1) return getString(R.string.share_send_count, uris.size)
        val name = runCatching {
            contentResolver.query(uris[0], arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
        return if (!name.isNullOrBlank()) getString(R.string.share_send_one, name) else getString(R.string.share_send_count, 1)
    }

    private fun extractUris(intent: Intent?): List<Uri> {
        intent ?: return emptyList()
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val u = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                listOfNotNull(u)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                list ?: emptyList()
            }
            else -> emptyList()
        }
    }

    private fun startScan() {
        val btMgr = getSystemService(BluetoothManager::class.java)
        val btAdapter = btMgr?.adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            progressBar.visibility = View.GONE
            statusView.text = "请先开启蓝牙"
            return
        }
        val sc = btAdapter.bluetoothLeScanner
        if (sc == null) {
            progressBar.visibility = View.GONE
            statusView.text = "设备不支持 BLE 扫描"
            return
        }
        scanner = sc
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(MtaProtocol.ADV_SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        val ok = runCatching {
            sc.startScan(listOf(filter), settings, scanCallback)
            true
        }.getOrElse {
            progressBar.visibility = View.GONE
            statusView.text = "启动蓝牙扫描失败: ${it.message}"
            false
        }
        if (ok) {
            scanning = true
            progressBar.visibility = View.VISIBLE
            statusView.text = if (foundMap.isEmpty()) {
                getString(R.string.share_scanning)
            } else {
                getString(R.string.share_found_scanning, foundMap.size)
            }
        }
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        runCatching { scanner?.stopScan(scanCallback) }
    }

    private fun restartScan() {
        stopScan()
        foundMap.clear()
        renderDeviceCards()
        startScan()
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val addr = dev.address ?: return
            val name = NearbyScanner.extractDeviceName(result)
            NearbyScanner.recordScanResult(this@ShareActivity, result)

            runOnUiThread {
                val prev = foundMap[addr]
                val betterName = if (name == "MTA 设备" && prev != null && prev.name != "MTA 设备") prev.name else name
                val isNew = prev == null
                val nameChanged = prev != null && prev.name != betterName
                val rssiChanged = prev != null && kotlin.math.abs(prev.rssi - result.rssi) >= 5
                val item = FoundDevice(dev, addr, betterName, result.rssi)
                var deduped = false
                if (betterName != "MTA 设备") {
                    val it = foundMap.entries.iterator()
                    while (it.hasNext()) {
                        val e = it.next()
                        if (e.key != addr && e.value.name.equals(betterName, ignoreCase = true)) {
                            it.remove()
                            deduped = true
                        }
                    }
                }
                foundMap[addr] = item

                // 若正在等待 Direct Share 目标设备出现，立即自动触发发送
                val wanted = pendingShortcutId
                if (wanted != null && NearbyScanner.shortcutIdFor(addr) == wanted && activeSender == null) {
                    pendingShortcutId = null
                    renderDeviceCards()
                    startSending(item)
                    return@runOnUiThread
                }

                val now = SystemClock.elapsedRealtime()
                if (isNew || nameChanged || deduped || (rssiChanged && now - lastRefreshMs >= 1000L)) {
                    lastRefreshMs = now
                    renderDeviceCards()
                }
                if (activeSender == null && pendingShortcutId == null) {
                    statusView.text = getString(R.string.share_found_devices, foundMap.size)
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            runOnUiThread {
                progressBar.visibility = View.GONE
                statusView.text = "扫描失败 (code=$errorCode)"
            }
        }
    }

    private fun rssiLabel(rssi: Int): String = when {
        rssi >= -55 -> getString(R.string.share_rssi_near, rssi)
        rssi >= -72 -> getString(R.string.share_rssi_good, rssi)
        else -> getString(R.string.share_rssi_weak, rssi)
    }

    private fun renderDeviceCards() {
        deviceContainer.removeAllViews()
        val pairedPeers = if (!sharedText.isNullOrBlank()) ClipSyncServer.pairedSnapshot() else emptyList()
        val sorted = foundMap.values.sortedByDescending { it.rssi }

        if (pairedPeers.isNotEmpty()) {
            val sec = TextView(this).apply {
                text = getString(R.string.share_clip_section)
                textSize = 12f
                setTextColor(colorTextSecondary)
                setPadding(dp(4), 0, dp(4), dp(6))
            }
            deviceContainer.addView(sec)
            for ((idx, peer) in pairedPeers.withIndex()) {
                val card = buildDeviceCard(
                    name = peer.name,
                    subtitle = "${peer.host}:${peer.port}",
                    badge = getString(R.string.share_clip_push_badge)
                ) {
                    if (activeSender == null) sendTextToPairedPeer(peer)
                }
                deviceContainer.addView(
                    card,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        if (idx > 0) topMargin = dp(8)
                    }
                )
            }
            val bleSec = TextView(this).apply {
                text = getString(R.string.share_ble_section)
                textSize = 12f
                setTextColor(colorTextSecondary)
                setPadding(dp(4), dp(12), dp(4), dp(6))
            }
            deviceContainer.addView(bleSec)
        }

        if (sorted.isEmpty()) {
            if (pairedPeers.isEmpty()) {
                val empty = TextView(this).apply {
                    text = getString(R.string.share_empty_hint)
                    textSize = 13f
                    setTextColor(colorTextSecondary)
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(22), dp(12), dp(22))
                    background = GradientDrawable().apply {
                        setColor(colorCardBg)
                        cornerRadius = dp(16).toFloat()
                    }
                }
                deviceContainer.addView(
                    empty,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                )
            }
            return
        }

        for ((index, dev) in sorted.withIndex()) {
            val card = buildDeviceCard(
                name = dev.name,
                subtitle = rssiLabel(dev.rssi),
                badge = getString(R.string.share_btn_send)
            ) {
                if (activeSender == null) startSending(dev)
            }
            deviceContainer.addView(
                card,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (index > 0) topMargin = dp(8)
                }
            )
        }
    }

    private fun buildDeviceCard(
        name: String,
        subtitle: String,
        badge: String,
        onClick: () -> Unit
    ): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(colorCardBg)
                cornerRadius = dp(16).toFloat()
            }
            setOnClickListener { onClick() }
        }
        val avatar = TextView(this).apply {
            text = NearbyScanner.initialForName(name)
            textSize = 16f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(NearbyScanner.colorForName(name))
            }
        }
        card.addView(avatar, LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(12) })

        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val nameTv = TextView(this).apply {
            text = name
            textSize = 15f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(colorTextPrimary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val metaTv = TextView(this).apply {
            text = subtitle
            textSize = 12f
            setTextColor(colorTextSecondary)
        }
        textCol.addView(nameTv)
        textCol.addView(metaTv)
        card.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val actionBadge = TextView(this).apply {
            text = badge
            textSize = 12.5f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(colorAccent)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        card.addView(actionBadge)
        return card
    }

    private fun sendTextToPairedPeer(peer: ClipSyncServer.PairedDevice) {
        val txt = sharedText ?: return
        val srv = ClipSyncServer.activeInstance
        if (srv == null) {
            statusView.text = "后台剪贴板服务未启动"
            return
        }
        stopScan()
        progressBar.visibility = View.VISIBLE
        statusView.text = "正在发送到 ${peer.name} 剪贴板…"
        srv.sendTextToPeerAsync(peer.id, txt) { ok, msg ->
            progressBar.visibility = View.GONE
            statusView.text = msg
            if (ok) {
                statusView.postDelayed({ finish() }, 900)
            }
        }
    }

    private fun resolveSendUris(): List<Uri> {
        if (sharedUris.isNotEmpty()) return sharedUris
        val txt = sharedText ?: return emptyList()
        val cacheDir = ClipImageProvider.cacheDir(this)
        val fileName = "shared_text_${System.currentTimeMillis()}.txt"
        val f = java.io.File(cacheDir, fileName)
        return runCatching {
            f.writeText(txt, Charsets.UTF_8)
            listOf(ClipImageProvider.uriForFile(fileName))
        }.getOrDefault(emptyList())
    }

    private fun startSending(target: FoundDevice) {
        val now = SystemClock.elapsedRealtime()
        if (activeSender != null || now - lastAttemptMs < 1500L) return
        val urisToSend = resolveSendUris()
        if (urisToSend.isEmpty()) {
            statusView.text = getString(R.string.share_no_files)
            return
        }
        lastAttemptMs = now
        stopScan()

        val myName = runCatching {
            Settings.Global.getString(contentResolver, "device_name")
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL

        progressBar.visibility = View.VISIBLE
        btnRescan.alpha = 0.45f
        btnClose.text = getString(R.string.share_btn_cancel)
        statusView.text = "正在向 ${target.name} 发送…"

        val sender = MtaSender(this, urisToSend, target.device, myName) { msg ->
            runOnUiThread { statusView.text = "${target.name}：$msg" }
        }
        activeSender = sender
        Thread {
            val ok = sender.run()
            runOnUiThread {
                activeSender = null
                progressBar.visibility = View.GONE
                btnRescan.alpha = 1.0f
                btnClose.text = getString(R.string.share_btn_close)
                if (ok) {
                    statusView.text = "已发送至 ${target.name}"
                } else if (!statusView.text.contains("失败") && !statusView.text.contains("热点") && !statusView.text.contains("拒绝")) {
                    statusView.text = "${target.name}：发送未完成（可点「重新扫描」重试）"
                }
            }
        }.start()
    }
}
