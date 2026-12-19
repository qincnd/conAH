package io.conah.mta

import android.app.Activity
import android.app.StatusBarManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.net.URLEncoder

/**
 * ConAH Material You 3 (Monet 动态取色) 主界面：
 *  - 零第三方依赖，自适应系统壁纸 Monet 配色与深/浅色模式，完整中/英双语本地化。
 *  - 4 标签 M3 底部导航栏：首页 / 配对与剪贴板 / 运行日志 / 设置。
 */
class MainActivity : Activity() {

    private lateinit var theme: M3Theme
    private val uiHandler = Handler(Looper.getMainLooper())

    private var currentTab = 0
    private val tabContainers = ArrayList<View>()
    private val navPills = ArrayList<FrameLayout>()
    private val navIcons = ArrayList<ImageView>()
    private val navLabels = ArrayList<TextView>()

    // Top bar
    private lateinit var topTitle: TextView
    private lateinit var topModeChip: TextView

    // Tab 0: Home
    private lateinit var heroStatusTitle: TextView
    private lateinit var heroStatusSub: TextView
    private lateinit var heroSwitch: Switch
    private lateinit var heroAuthPill: TextView
    private lateinit var authBannerCard: LinearLayout
    private lateinit var deviceInfoBox: LinearLayout

    // Tab 1: Pair & Clipboard
    private lateinit var clipMasterSwitch: Switch
    private lateinit var blePendingCard: LinearLayout
    private lateinit var blePendingBox: LinearLayout
    private lateinit var bleNearbyBox: LinearLayout
    private lateinit var pairCodeView: TextView
    private lateinit var pairExpireView: TextView
    private lateinit var pairedListBox: LinearLayout
    private lateinit var lanListBox: LinearLayout
    private lateinit var inputHost: EditText
    private lateinit var inputPort: EditText
    private lateinit var inputCode: EditText
    private lateinit var inputClipText: EditText
    private lateinit var lastClipView: TextView

    // Tab 2: Logs
    private lateinit var logTextView: TextView

    // Tab 3: Settings
    private val authSegButtons = LinkedHashMap<String, TextView>()
    private val timeoutSegButtons = LinkedHashMap<Int, TextView>()
    private lateinit var authModuleBanner: TextView
    private lateinit var authManualBox: LinearLayout
    private lateinit var stDaemonView: TextView
    private lateinit var stShizukuView: TextView
    private lateinit var stRootView: TextView
    private lateinit var adbCmdView: TextView
    private lateinit var swAutoStart: Switch
    private lateinit var swShowNotif: Switch
    private lateinit var swClipSyncSettings: Switch
    private lateinit var swProxPair: Switch
    private lateinit var swHideIcon: Switch
    private var swAutoAccept: Switch? = null

    private var updatingSwitches = false

    private val liveListener: () -> Unit = {
        runOnUiThread { refreshAll() }
    }

    private val ticker = object : Runnable {
        override fun run() {
            updateCountdown()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        super.onCreate(savedInstanceState)

        SystemEnv.applyComponentVisibility(this)
        theme = M3Theme(this)

        // 首次打开独立 App 时自动拉起前台服务（若用户未主动关闭）
        if (!MtaForegroundService.isRunning && !MtaForegroundService.isUserStopped(this)) {
            runCatching { startForegroundService(Intent(this, MtaForegroundService::class.java)) }
        }

        configureSystemBars()
        setContentView(buildRootLayout())
        selectTab(0)
        refreshAll()
    }

    override fun onResume() {
        super.onResume()
        NearbyScanner.addListener(liveListener)
        ShizukuHelper.addListener(liveListener)
        BleProximityBridge.addListener(liveListener)
        uiHandler.removeCallbacks(ticker)
        uiHandler.post(ticker)
        refreshAll()
    }

    override fun onPause() {
        NearbyScanner.removeListener(liveListener)
        ShizukuHelper.removeListener(liveListener)
        BleProximityBridge.removeListener(liveListener)
        uiHandler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun configureSystemBars() {
        window.statusBarColor = theme.surface
        window.navigationBarColor = theme.surfaceContainerLow
        window.decorView.setBackgroundColor(theme.surface)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.setSystemBarsAppearance(
                if (theme.isDark) 0 else (
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    ),
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            )
        }
    }

    private fun buildRootLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(theme.surface)
        }

        // Top App Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(theme.dp(20), theme.dp(14), theme.dp(16), theme.dp(10))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
        }
        topTitle = TextView(this).apply {
            text = getString(if (SystemEnv.isHyperOsMode(this@MainActivity)) R.string.clip_tile_label else R.string.app_name)
            textSize = 23f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(theme.onSurface)
        }
        topModeChip = theme.chip(
            if (SystemEnv.isHyperOsMode(this)) getString(R.string.home_mode_hyperos)
            else getString(R.string.home_mode_aosp)
        ).apply {
            maxLines = 1
        }
        titleCol.addView(topTitle)
        titleCol.addView(
            topModeChip,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = theme.dp(4)
            }
        )
        val btnRefreshTop = theme.pillButton(getString(R.string.main_btn_refresh), filled = false, tonal = true, small = true) {
            refreshAll()
        }
        topBar.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(btnRefreshTop)

        // Edge-to-edge insets
        topBar.setOnApplyWindowInsetsListener { v, insets ->
            val topInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.statusBars()).top
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetTop
            }
            v.setPadding(theme.dp(20), topInset + theme.dp(12), theme.dp(16), theme.dp(10))
            insets
        }

        // Content Frame (4 tabs)
        val contentFrame = FrameLayout(this)
        tabContainers.clear()
        tabContainers.add(wrapScroll(buildHomeTab()))
        tabContainers.add(wrapScroll(buildPairClipTab()))
        tabContainers.add(wrapScroll(buildLogsTab()))
        tabContainers.add(wrapScroll(buildSettingsTab()))
        tabContainers.forEach {
            contentFrame.addView(
                it,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
        }

        // M3 Bottom Navigation Bar
        val navBar = buildBottomNavBar()

        root.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(contentFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(navBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return root
    }

    private fun wrapScroll(child: View): ScrollView = ScrollView(this).apply {
        isVerticalScrollBarEnabled = false
        clipToPadding = false
        setPadding(theme.dp(16), theme.dp(4), theme.dp(16), theme.dp(20))
        addView(child, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun buildBottomNavBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(theme.surfaceContainerLow)
            setPadding(theme.dp(6), theme.dp(10), theme.dp(6), theme.dp(10))
        }
        bar.setOnApplyWindowInsetsListener { v, insets ->
            val bottomInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.navigationBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            v.setPadding(theme.dp(6), theme.dp(10), theme.dp(6), bottomInset + theme.dp(10))
            insets
        }

        val items = listOf(
            Triple(R.drawable.ic_nav_home, R.string.nav_home, 0),
            Triple(R.drawable.ic_tile_clip, R.string.nav_pair_clip, 1),
            Triple(R.drawable.ic_nav_logs, R.string.nav_logs, 2),
            Triple(R.drawable.ic_nav_settings, R.string.nav_settings, 3)
        )
        navPills.clear()
        navIcons.clear()
        navLabels.clear()

        for ((iconRes, labelRes, idx) in items) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setOnClickListener { selectTab(idx) }
            }
            val pill = FrameLayout(this).apply {
                foregroundGravity = Gravity.CENTER
            }
            val iv = ImageView(this).apply {
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }
            pill.addView(iv, FrameLayout.LayoutParams(theme.dp(22), theme.dp(22), Gravity.CENTER))
            val tv = TextView(this).apply {
                text = getString(labelRes)
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
            }
            item.addView(pill, LinearLayout.LayoutParams(theme.dp(62), theme.dp(32)))
            item.addView(
                tv,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = theme.dp(4)
                }
            )
            bar.addView(item, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            navPills.add(pill)
            navIcons.add(iv)
            navLabels.add(tv)
        }
        return bar
    }

    private fun selectTab(index: Int) {
        currentTab = index
        tabContainers.forEachIndexed { i, v -> v.visibility = if (i == index) View.VISIBLE else View.GONE }
        navPills.forEachIndexed { i, pill ->
            val active = i == index
            pill.background = if (active) theme.roundedBg(theme.secondaryContainer, 999) else null
            navIcons[i].imageTintList = ColorStateList.valueOf(
                if (active) theme.onSecondaryContainer else theme.onSurfaceVariant
            )
            navLabels[i].setTextColor(if (active) theme.onSurface else theme.onSurfaceVariant)
            navLabels[i].setTypeface(Typeface.SANS_SERIF, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
        refreshAll()
    }

    // ==================== Tab 0: 首页 ====================

    private fun buildHomeTab(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Hero Service Toggle Card (Monet Primary Container)
        val hero = theme.card(theme.primaryContainer, padH = 20, padV = 18)
        val heroTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val heroLeft = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        heroStatusTitle = TextView(this).apply {
            textSize = 19f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(theme.onPrimaryContainer)
        }
        heroStatusSub = TextView(this).apply {
            textSize = 13f
            setTextColor(M3Theme.withAlpha(theme.onPrimaryContainer, 210))
        }
        heroLeft.addView(heroStatusTitle)
        heroLeft.addView(
            heroStatusSub,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = theme.dp(4)
            }
        )
        heroSwitch = Switch(this).apply {
            setOnCheckedChangeListener { _, isChecked ->
                if (updatingSwitches) return@setOnCheckedChangeListener
                if (isChecked) {
                    MtaForegroundService.setUserStopped(this@MainActivity, false)
                    runCatching { startForegroundService(Intent(this@MainActivity, MtaForegroundService::class.java)) }
                } else {
                    startService(
                        Intent(this@MainActivity, MtaForegroundService::class.java)
                            .setAction(MtaForegroundService.ACTION_STOP)
                    )
                }
                uiHandler.postDelayed({ refreshAll() }, 450)
            }
        }
        heroTop.addView(heroLeft, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        heroTop.addView(heroSwitch)
        hero.addView(heroTop)

        heroAuthPill = theme.chip("", bg = theme.surfaceContainer, fg = theme.onSurface)
        hero.addView(
            heroAuthPill,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = theme.dp(12)
            }
        )
        col.addView(hero, cardLp(0))

        // Quick Auth Banner (visible when daemon is inactive)
        authBannerCard = theme.card(theme.tertiaryContainer, padH = 18, padV = 16)
        authBannerCard.addView(sectionTitle(getString(R.string.home_auth_card_title), theme.onTertiaryContainer))
        authBannerCard.addView(TextView(this).apply {
            text = getString(R.string.home_auth_inactive_desc)
            textSize = 12.5f
            setTextColor(M3Theme.withAlpha(theme.onTertiaryContainer, 220))
        })
        val authRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnQuickShizuku = theme.pillButton(getString(R.string.settings_auth_shizuku), filled = true, small = true) {
            triggerShizukuAuth()
        }
        val btnQuickRoot = theme.pillButton(getString(R.string.settings_auth_root), filled = false, tonal = true, small = true) {
            triggerRootLaunch()
        }
        val btnQuickAdb = theme.pillButton(getString(R.string.settings_auth_adb), filled = false, outlined = true, small = true) {
            copyAdbCommand()
        }
        authRow.addView(btnQuickShizuku, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = theme.dp(8) })
        authRow.addView(btnQuickRoot, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = theme.dp(8) })
        authRow.addView(btnQuickAdb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        authBannerCard.addView(
            authRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = theme.dp(12)
            }
        )
        col.addView(authBannerCard, cardLp(14))

        // Device Information Card
        val infoCard = theme.card()
        infoCard.addView(sectionTitle(getString(R.string.home_device_info_title)))
        deviceInfoBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        infoCard.addView(deviceInfoBox)
        if (SystemEnv.isHyperOsMode(this)) {
            val btnMiShare = theme.pillButton(getString(R.string.main_btn_open_mishare), filled = false, tonal = true) {
                SystemEnv.openMiShare(this)
            }
            infoCard.addView(
                btnMiShare,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = theme.dp(12)
                }
            )
        }
        col.addView(infoCard, cardLp(14))

        return col
    }

    // ==================== Tab 1: 配对与剪贴板 ====================

    private fun buildPairClipTab(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Master Clipboard Toggle
        val clipCard = theme.card()
        val swRow = makeSwitchRow(
            getString(R.string.clip_toggle_title),
            getString(R.string.clip_toggle_desc)
        ) { enabled ->
            MtaForegroundService.setClipSyncEnabled(this, enabled)
            refreshAll()
        }
        clipMasterSwitch = swRow.second
        clipCard.addView(swRow.first)
        col.addView(clipCard, cardLp(0))

        // Incoming BLE Proximity Pairing Requests Card (visible when pending)
        blePendingCard = theme.card(theme.tertiaryContainer).apply { visibility = View.GONE }
        blePendingCard.addView(TextView(this).apply {
            text = getString(R.string.ble_pending_title)
            textSize = 15f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(theme.onTertiaryContainer)
            setPadding(0, 0, 0, theme.dp(8))
        })
        blePendingBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        blePendingCard.addView(blePendingBox)
        col.addView(blePendingCard, cardLp(14))

        // Paired Devices Card
        val pairedCard = theme.card()
        pairedCard.addView(sectionTitle(getString(R.string.pair_paired_title)))
        pairedListBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pairedCard.addView(pairedListBox)
        col.addView(pairedCard, cardLp(14))

        // Nearby BLE Devices (Offline Proximity Pairing)
        val bleCard = theme.card()
        bleCard.addView(sectionTitle(getString(R.string.ble_nearby_title)))
        bleNearbyBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bleCard.addView(bleNearbyBox)
        col.addView(bleCard, cardLp(14))

        // 6-Digit Pairing Code Card
        val codeCard = theme.card().apply { gravity = Gravity.CENTER_HORIZONTAL }
        codeCard.addView(TextView(this).apply {
            text = getString(R.string.pair_code_title)
            textSize = 13f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(theme.primary)
            gravity = Gravity.CENTER
        })
        pairCodeView = TextView(this).apply {
            text = "------"
            textSize = 36f
            letterSpacing = 0.22f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(theme.primary)
            gravity = Gravity.CENTER
        }
        pairExpireView = TextView(this).apply {
            textSize = 12f
            setTextColor(theme.onSurfaceVariant)
            gravity = Gravity.CENTER
        }
        val codeBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val btnNewCode = theme.pillButton(getString(R.string.pair_code_refresh), filled = true, small = true) {
            ClipSyncServer.activeInstance?.refreshPairingCode()
            refreshAll()
        }
        val btnCopyUri = theme.pillButton(getString(R.string.pair_code_copy), filled = false, tonal = true, small = true) {
            val srv = ClipSyncServer.activeInstance
            if (srv == null) {
                toast(R.string.toast_service_not_running)
                return@pillButton
            }
            val ip = srv.currentLocalIps().firstOrNull() ?: "127.0.0.1"
            val nameEnc = URLEncoder.encode(srv.currentDeviceName(), "UTF-8")
            val uri = "conah://pair?host=$ip&port=${srv.syncPortValue()}&code=${srv.currentPairingCode()}&name=$nameEnc"
            copyToClipboard("ConAH Pair", uri)
            toast(R.string.toast_copied)
        }
        codeBtnRow.addView(btnNewCode, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = theme.dp(10) })
        codeBtnRow.addView(btnCopyUri)
        codeCard.addView(pairCodeView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = theme.dp(6) })
        codeCard.addView(pairExpireView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = theme.dp(12) })
        codeCard.addView(codeBtnRow)
        col.addView(codeCard, cardLp(14))

        // LAN Discovery Card
        val lanCard = theme.card()
        val lanHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        lanHead.addView(sectionTitle(getString(R.string.pair_lan_title)), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        lanHead.addView(theme.pillButton(getString(R.string.pair_lan_scan), filled = false, tonal = true, small = true) {
            ClipSyncServer.activeInstance?.triggerLanScan()
            toast(R.string.toast_lan_scanning)
            uiHandler.postDelayed({ refreshAll() }, 1200)
        })
        lanCard.addView(lanHead)
        lanListBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lanCard.addView(lanListBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = theme.dp(8) })
        col.addView(lanCard, cardLp(14))

        // Manual Connect Card
        val manualCard = theme.card()
        manualCard.addView(sectionTitle(getString(R.string.pair_manual_title)))
        inputHost = makeInput(getString(R.string.pair_hint_ip))
        val rowPortCode = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        inputPort = makeInput(getString(R.string.pair_hint_port), InputType.TYPE_CLASS_NUMBER).apply { setText("49316") }
        inputCode = makeInput(getString(R.string.pair_hint_code), InputType.TYPE_CLASS_NUMBER)
        rowPortCode.addView(inputPort, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = theme.dp(8) })
        rowPortCode.addView(inputCode, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val btnConnect = theme.pillButton(getString(R.string.pair_btn_connect), filled = true) {
            val host = inputHost.text.toString().trim()
            val port = inputPort.text.toString().trim().toIntOrNull() ?: 49316
            val code = inputCode.text.toString().trim()
            if (host.isEmpty() || code.isEmpty()) {
                toast(R.string.toast_pair_need_fields)
                return@pillButton
            }
            val srv = ClipSyncServer.activeInstance
            if (srv == null) {
                toast(R.string.toast_service_not_running)
                return@pillButton
            }
            srv.connectPeerAsync(host, port, code) { ok, info ->
                if (ok) {
                    inputCode.setText("")
                    Toast.makeText(this, getString(R.string.toast_pair_ok, info), Toast.LENGTH_SHORT).show()
                    refreshAll()
                } else {
                    Toast.makeText(this, getString(R.string.toast_pair_fail, info), Toast.LENGTH_LONG).show()
                }
            }
        }
        manualCard.addView(inputHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = theme.dp(8) })
        manualCard.addView(rowPortCode, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = theme.dp(12) })
        manualCard.addView(btnConnect)
        col.addView(manualCard, cardLp(14))

        // Quick Send Text Card
        val sendCard = theme.card()
        sendCard.addView(sectionTitle(getString(R.string.clip_quick_send_title)))
        inputClipText = makeInput(getString(R.string.clip_quick_send_hint), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply {
            minLines = 2
            gravity = Gravity.TOP or Gravity.START
        }
        val btnPushAll = theme.pillButton(getString(R.string.clip_quick_send_btn), filled = true) {
            val txt = inputClipText.text.toString().trim()
            if (txt.isEmpty()) {
                toast(R.string.toast_clip_empty)
                return@pillButton
            }
            val srv = ClipSyncServer.activeInstance
            if (srv == null) {
                toast(R.string.toast_service_not_running)
                return@pillButton
            }
            srv.broadcastTextAsync(txt) { cnt ->
                Toast.makeText(this, getString(R.string.toast_clip_sent, cnt), Toast.LENGTH_SHORT).show()
                refreshAll()
            }
        }
        lastClipView = TextView(this).apply {
            textSize = 12f
            setTextColor(theme.onSurfaceVariant)
        }
        sendCard.addView(inputClipText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = theme.dp(10) })
        sendCard.addView(btnPushAll)
        sendCard.addView(lastClipView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = theme.dp(10) })
        col.addView(sendCard, cardLp(14))

        return col
    }

    // ==================== Tab 2: 运行日志 ====================

    private fun buildLogsTab(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val card = theme.card()
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(sectionTitle(getString(R.string.logs_title)), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val btnCopy = theme.pillButton(getString(R.string.logs_copy), filled = false, tonal = true, small = true) {
            copyToClipboard("ConAH Logs", logTextView.text.toString())
            toast(R.string.toast_copied)
        }
        val btnClear = theme.pillButton(getString(R.string.logs_clear), filled = false, danger = true, small = true) {
            runCatching { File(filesDir, "mta.log").writeText("") }
            toast(R.string.toast_logs_cleared)
            refreshAll()
        }
        head.addView(btnCopy, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = theme.dp(8) })
        head.addView(btnClear)
        card.addView(head)

        logTextView = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(theme.onSurfaceVariant)
            setTextIsSelectable(true)
            background = theme.roundedBg(theme.surfaceContainerLow, 16)
            setPadding(theme.dp(12), theme.dp(12), theme.dp(12), theme.dp(12))
        }
        card.addView(
            logTextView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = theme.dp(12)
            }
        )
        col.addView(card, cardLp(0))
        return col
    }

    // ==================== Tab 3: 设置 ====================

    private fun buildSettingsTab(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val isHyper = SystemEnv.isHyperOsMode(this)

        // Authorization Mode Card
        val authCard = theme.card()
        authCard.addView(sectionTitle(getString(R.string.settings_auth_title)))

        authModuleBanner = TextView(this).apply {
            textSize = 13f
            setTextColor(theme.onTertiaryContainer)
            background = theme.roundedBg(theme.tertiaryContainer, 14)
            setPadding(theme.dp(14), theme.dp(12), theme.dp(14), theme.dp(12))
            visibility = View.GONE
        }
        authCard.addView(
            authModuleBanner,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = theme.dp(10)
            }
        )

        stDaemonView = addKvRow(authCard, getString(R.string.home_auth_card_title), "-")

        authManualBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val segBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = theme.roundedBg(theme.surfaceContainerLow, 999, theme.outlineVariant, 1)
            setPadding(theme.dp(3), theme.dp(3), theme.dp(3), theme.dp(3))
        }
        val modes = listOf(
            SystemEnv.AUTH_AUTO to R.string.settings_auth_auto,
            SystemEnv.AUTH_ROOT to R.string.settings_auth_root,
            SystemEnv.AUTH_SHIZUKU to R.string.settings_auth_shizuku,
            SystemEnv.AUTH_ADB to R.string.settings_auth_adb
        )
        authSegButtons.clear()
        for ((key, resId) in modes) {
            val tv = TextView(this).apply {
                text = getString(resId)
                textSize = 12.5f
                setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(theme.dp(6), theme.dp(9), theme.dp(6), theme.dp(9))
                isClickable = true
                setOnClickListener {
                    getSharedPreferences(MtaForegroundService.PREFS, MODE_PRIVATE)
                        .edit().putString(SystemEnv.KEY_AUTH_MODE, key).apply()
                    refreshAll()
                }
            }
            segBox.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            authSegButtons[key] = tv
        }
        authManualBox.addView(segBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = theme.dp(10); bottomMargin = theme.dp(10) })

        stShizukuView = addKvRow(authManualBox, "Shizuku", "-")
        stRootView = addKvRow(authManualBox, "Root", "-")

        val btnShizuku = theme.pillButton(getString(R.string.settings_btn_shizuku), filled = true) { triggerShizukuAuth() }
        val btnRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnRoot = theme.pillButton(getString(R.string.settings_btn_root), filled = false, tonal = true, small = true) { triggerRootLaunch() }
        val btnAdb = theme.pillButton(getString(R.string.settings_btn_copy_adb), filled = false, outlined = true, small = true) { copyAdbCommand() }
        btnRow2.addView(btnRoot, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = theme.dp(8) })
        btnRow2.addView(btnAdb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        adbCmdView = TextView(this).apply {
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(theme.onSurfaceVariant)
            setTextIsSelectable(true)
            background = theme.roundedBg(theme.surfaceContainerLow, 12)
            setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8))
        }
        authManualBox.addView(btnShizuku, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = theme.dp(12) })
        authManualBox.addView(btnRow2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = theme.dp(8) })
        authManualBox.addView(adbCmdView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = theme.dp(10) })
        authCard.addView(authManualBox)
        col.addView(authCard, cardLp(0))

        // Quick Settings & System Card
        val tileCard = theme.card()
        tileCard.addView(sectionTitle(getString(R.string.settings_tiles_title)))
        val btnClipTile = theme.pillButton(getString(R.string.main_btn_add_clip_tile), filled = false, tonal = true) {
            requestAddTile(ClipTileService::class.java, getString(R.string.clip_tile_label), R.drawable.ic_tile_clip)
        }
        tileCard.addView(btnClipTile, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = theme.dp(4) })
        if (!isHyper) {
            val btnShareTile = theme.pillButton(getString(R.string.main_btn_add_tile), filled = false, outlined = true) {
                requestAddTile(ConahTileService::class.java, getString(R.string.app_name), R.drawable.ic_tile_conah)
            }
            tileCard.addView(btnShareTile, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = theme.dp(8) })
        } else {
            val btnMiShare = theme.pillButton(getString(R.string.main_btn_open_mishare), filled = false, outlined = true) {
                SystemEnv.openMiShare(this)
            }
            tileCard.addView(btnMiShare, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = theme.dp(8) })
        }
        col.addView(tileCard, cardLp(14))

        // Behavior Toggles Card
        val behCard = theme.card()
        behCard.addView(sectionTitle(getString(R.string.settings_behavior_title)))
        val rAutoStart = makeSwitchRow(
            getString(R.string.settings_autostart_title),
            getString(R.string.settings_autostart_desc)
        ) { enabled ->
            getSharedPreferences(MtaForegroundService.PREFS, MODE_PRIVATE)
                .edit().putBoolean(SystemEnv.KEY_AUTO_START, enabled).apply()
        }
        swAutoStart = rAutoStart.second
        behCard.addView(rAutoStart.first)
        behCard.addView(theme.divider())

        val rProxPair = makeSwitchRow(
            getString(R.string.settings_prox_pair_title),
            getString(R.string.settings_prox_pair_desc)
        ) { enabled ->
            MtaForegroundService.setProximityPairEnabled(this, enabled)
        }
        swProxPair = rProxPair.second
        behCard.addView(rProxPair.first)
        behCard.addView(theme.divider())

        val rClipSet = makeSwitchRow(
            getString(R.string.clip_toggle_title),
            getString(R.string.clip_toggle_desc)
        ) { enabled ->
            MtaForegroundService.setClipSyncEnabled(this, enabled)
            refreshAll()
        }
        swClipSyncSettings = rClipSet.second
        behCard.addView(rClipSet.first)
        behCard.addView(theme.divider())

        val rShowNotif = makeSwitchRow(
            getString(R.string.settings_show_notif_title),
            getString(R.string.settings_show_notif_desc)
        ) { enabled ->
            MtaForegroundService.setShowNotifEnabled(this, enabled)
            if (MtaForegroundService.isRunning) {
                runCatching { startForegroundService(Intent(this, MtaForegroundService::class.java)) }
            }
        }
        swShowNotif = rShowNotif.second
        behCard.addView(rShowNotif.first)
        behCard.addView(theme.divider())

        val rHideIcon = makeSwitchRow(
            getString(R.string.settings_hide_icon_title),
            getString(R.string.settings_hide_icon_desc)
        ) { enabled ->
            getSharedPreferences(MtaForegroundService.PREFS, MODE_PRIVATE)
                .edit().putBoolean(SystemEnv.KEY_HIDE_ICON, enabled).apply()
            SystemEnv.applyComponentVisibility(this)
        }
        swHideIcon = rHideIcon.second
        behCard.addView(rHideIcon.first)

        if (!isHyper) {
            behCard.addView(theme.divider())
            val rAutoAcc = makeSwitchRow(
                getString(R.string.settings_auto_accept_title),
                getString(R.string.settings_auto_accept_desc)
            ) { enabled ->
                getSharedPreferences(MtaForegroundService.PREFS, MODE_PRIVATE)
                    .edit().putBoolean(MtaForegroundService.KEY_AUTO_ACCEPT, enabled).apply()
            }
            swAutoAccept = rAutoAcc.second
            behCard.addView(rAutoAcc.first)
            behCard.addView(theme.divider())

            // Share auto-off timeout selector (5m / 10m / 30m / Never)
            behCard.addView(TextView(this).apply {
                text = getString(R.string.settings_share_timeout_title)
                textSize = 14f
                setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                setTextColor(theme.onSurface)
                setPadding(0, theme.dp(10), 0, theme.dp(2))
            })
            behCard.addView(TextView(this).apply {
                text = getString(R.string.settings_share_timeout_desc)
                textSize = 12f
                setTextColor(theme.onSurfaceVariant)
                setPadding(0, 0, 0, theme.dp(8))
            })
            val toSeg = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                background = theme.roundedBg(theme.surfaceContainerLow, 999, theme.outlineVariant)
                setPadding(theme.dp(3), theme.dp(3), theme.dp(3), theme.dp(3))
            }
            timeoutSegButtons.clear()
            listOf(
                5 to R.string.timeout_5m,
                10 to R.string.timeout_10m,
                30 to R.string.timeout_30m,
                0 to R.string.timeout_never
            ).forEach { (mins, labelRes) ->
                val b = TextView(this).apply {
                    text = getString(labelRes)
                    textSize = 12.5f
                    setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setPadding(theme.dp(4), theme.dp(8), theme.dp(4), theme.dp(8))
                    setOnClickListener {
                        MtaForegroundService.setShareTimeoutMin(this@MainActivity, mins)
                        if (MtaForegroundService.isRunning) {
                            runCatching { startForegroundService(Intent(this@MainActivity, MtaForegroundService::class.java)) }
                        }
                        refreshAll()
                    }
                }
                timeoutSegButtons[mins] = b
                toSeg.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            behCard.addView(toSeg)
        }
        col.addView(behCard, cardLp(14))

        // About & Open Source Card
        val aboutCard = theme.card()
        aboutCard.addView(sectionTitle(getString(R.string.settings_about_title)))
        aboutCard.addView(TextView(this).apply {
            text = "ConAH · https://github.com/qincnd/conAH"
            textSize = 13.5f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(theme.primary)
            setPadding(0, 0, 0, theme.dp(4))
        })
        aboutCard.addView(TextView(this).apply {
            text = getString(R.string.settings_about_meta)
            textSize = 12.5f
            setTextColor(theme.onSurfaceVariant)
            setPadding(0, 0, 0, theme.dp(10))
        })
        aboutCard.addView(
            theme.pillButton(getString(R.string.settings_about_repo), filled = false, tonal = true) {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/qincnd/conAH")))
                }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        col.addView(aboutCard, cardLp(14))

        return col
    }

    // ==================== 数据刷新 ====================

    private fun refreshAll() {
        val prefs = getSharedPreferences(MtaForegroundService.PREFS, MODE_PRIVATE)
        val isHyper = SystemEnv.isHyperOsMode(this)
        val running = MtaForegroundService.isRunning
        val srv = ClipSyncServer.activeInstance
        val daemonAlive = srv != null && srv.isDaemonAlive()
        val paired = ClipSyncServer.pairedSnapshot()
        val lanPeers = ClipSyncServer.discoveredSnapshot()

        updatingSwitches = true
        try {
            // Top bar
            topTitle.text = getString(if (isHyper) R.string.clip_tile_label else R.string.app_name)
            topModeChip.text = "${SystemEnv.romLabel()} · ${
                getString(if (isHyper) R.string.home_mode_hyperos else R.string.home_mode_aosp)
            }"

            // Tab 0: Home
            heroSwitch.isChecked = running
            heroStatusTitle.text = getString(if (running) R.string.home_service_on else R.string.home_service_off)
            if (running) {
                heroStatusSub.visibility = View.VISIBLE
                heroStatusSub.text = MtaForegroundService.lastState
            } else {
                heroStatusSub.visibility = View.GONE
            }

            val isModule = SystemEnv.isModuleMode(this)
            val rfLabel = SystemEnv.rootFrameworkLabel(this)
            if (isModule) {
                heroAuthPill.text = getString(R.string.auth_module_running_fmt, rfLabel)
                heroAuthPill.background = theme.roundedBg(theme.tertiaryContainer, 999)
                heroAuthPill.setTextColor(theme.onTertiaryContainer)
                authBannerCard.visibility = View.GONE
            } else if (daemonAlive && srv != null) {
                heroAuthPill.text = getString(R.string.home_auth_active, srv.daemonSourceLabel().uppercase(), srv.daemonUidValue())
                heroAuthPill.background = theme.roundedBg(theme.tertiaryContainer, 999)
                heroAuthPill.setTextColor(theme.onTertiaryContainer)
                authBannerCard.visibility = View.GONE
            } else {
                heroAuthPill.text = getString(R.string.home_auth_inactive)
                heroAuthPill.background = theme.roundedBg(theme.errorContainer, 999)
                heroAuthPill.setTextColor(theme.onErrorContainer)
                authBannerCard.visibility = View.VISIBLE
            }

            deviceInfoBox.removeAllViews()
            val devName = srv?.currentDeviceName()
                ?: prefs.getString(MtaForegroundService.KEY_NAME, null)?.takeIf { it.isNotBlank() }
                ?: runCatching { Settings.Global.getString(contentResolver, "device_name") }.getOrNull()
                ?: Build.MODEL
            val ips = srv?.currentLocalIps().takeUnless { it.isNullOrEmpty() } ?: ClipSyncServer.listLocalIpsStatic()
            addKvRow(deviceInfoBox, getString(R.string.home_label_device_name), devName)
            addKvRow(deviceInfoBox, getString(R.string.home_label_rom), SystemEnv.romLabel())
            addKvRow(
                deviceInfoBox,
                getString(R.string.home_label_ip),
                if (ips.isEmpty()) getString(R.string.home_ip_none) else ips.joinToString(", ")
            )
            addKvRow(deviceInfoBox, getString(R.string.home_label_port), (srv?.syncPortValue() ?: ClipSyncServer.DEFAULT_PORT).toString())
            addKvRow(deviceInfoBox, getString(R.string.home_label_paired), paired.size.toString())
            if (isHyper) {
                addKvRow(deviceInfoBox, getString(R.string.home_label_fileshare), getString(R.string.home_fileshare_mishare))
            } else {
                addKvRow(deviceInfoBox, getString(R.string.home_label_mac), prefs.getString(MtaForegroundService.KEY_MAC, "-") ?: "-")
                val nearby = NearbyScanner.snapshot()
                addKvRow(
                    deviceInfoBox,
                    getString(R.string.home_label_nearby),
                    if (nearby.isEmpty()) getString(R.string.home_nearby_none) else nearby.joinToString(", ") { it.name }
                )
            }

            // Tab 1: Pair & Clipboard
            clipMasterSwitch.isChecked = MtaForegroundService.isClipSyncEnabled(this)
            renderBlePending(BleProximityBridge.pendingRequests())
            pairCodeView.text = srv?.currentPairingCode() ?: "------"
            updateCountdown()
            renderPairedList(paired)
            renderBleNearby(BleProximityBridge.nearbySnapshot(), paired)
            renderLanList(lanPeers)
            val clipInfo = srv?.lastClipInfo()
            lastClipView.text = if (clipInfo != null && clipInfo.third > 0L) {
                val preview = clipInfo.second.replace('\n', ' ').take(30)
                getString(R.string.clip_last_fmt, clipInfo.first.ifEmpty { "-" }, preview)
            } else {
                getString(R.string.clip_last_none)
            }

            // Tab 2: Logs
            val logFile = File(filesDir, "mta.log")
            val logContent = runCatching {
                if (logFile.exists()) logFile.readLines().takeLast(60).joinToString("\n") else ""
            }.getOrDefault("")
            logTextView.text = if (logContent.isBlank()) getString(R.string.logs_empty) else logContent

            // Tab 3: Settings
            if (isModule) {
                authModuleBanner.visibility = View.VISIBLE
                authModuleBanner.text = getString(R.string.auth_module_managed_desc, rfLabel)
                authManualBox.visibility = View.GONE
            } else {
                authModuleBanner.visibility = View.GONE
                authManualBox.visibility = View.VISIBLE
                val curAuth = SystemEnv.getAuthMode(this)
                for ((k, btn) in authSegButtons) {
                    val active = k == curAuth
                    btn.background = if (active) theme.roundedBg(theme.secondaryContainer, 999) else null
                    btn.setTextColor(if (active) theme.onSecondaryContainer else theme.onSurfaceVariant)
                }
            }
            stDaemonView.text = if (isModule) {
                getString(R.string.auth_module_running_fmt, rfLabel)
            } else if (daemonAlive && srv != null) {
                getString(R.string.home_auth_active, srv.daemonSourceLabel().uppercase(), srv.daemonUidValue())
            } else {
                getString(R.string.home_auth_inactive)
            }
            stShizukuView.text = when {
                !ShizukuHelper.isInstalled(this) -> getString(R.string.settings_shizuku_not_installed)
                !ShizukuHelper.isAlive() -> getString(R.string.settings_shizuku_not_running)
                ShizukuHelper.isPermissionGranted() -> getString(R.string.settings_shizuku_granted, ShizukuHelper.getServerUid())
                else -> getString(R.string.settings_shizuku_need_perm)
            }
            stRootView.text = getString(
                if (ClipDaemonLauncher.hasRootBinary()) R.string.settings_root_avail else R.string.settings_root_none
            )
            adbCmdView.text = ClipDaemonLauncher.buildAdbCopyCommand(srv?.syncPortValue() ?: ClipSyncServer.DEFAULT_PORT)
            swAutoStart.isChecked = SystemEnv.isAutoStartEnabled(this)
            swShowNotif.isChecked = MtaForegroundService.isShowNotifEnabled(this)
            swClipSyncSettings.isChecked = MtaForegroundService.isClipSyncEnabled(this)
            swProxPair.isChecked = MtaForegroundService.isProximityPairEnabled(this)
            swHideIcon.isChecked = SystemEnv.isHideIconEnabled(this)
            swAutoAccept?.isChecked = prefs.getBoolean(MtaForegroundService.KEY_AUTO_ACCEPT, true)
            val curTimeout = MtaForegroundService.getShareTimeoutMin(this)
            for ((mins, btn) in timeoutSegButtons) {
                val active = mins == curTimeout
                btn.background = if (active) theme.roundedBg(theme.secondaryContainer, 999) else null
                btn.setTextColor(if (active) theme.onSecondaryContainer else theme.onSurfaceVariant)
            }
        } finally {
            updatingSwitches = false
        }
    }

    private fun updateCountdown() {
        val exp = ClipSyncServer.activeInstance?.currentPairingExpiresAt() ?: 0L
        val remSec = ((exp - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
        pairExpireView.text = if (remSec > 0L) {
            val mm = String.format("%02d", remSec / 60)
            val ss = String.format("%02d", remSec % 60)
            getString(R.string.pair_code_expires, "$mm:$ss")
        } else {
            getString(R.string.pair_code_expired)
        }
    }

    private fun renderBlePending(list: List<BleProximityBridge.PendingPairRequest>) {
        blePendingBox.removeAllViews()
        if (list.isEmpty()) {
            blePendingCard.visibility = View.GONE
            return
        }
        blePendingCard.visibility = View.VISIBLE
        for ((idx, req) in list.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = theme.roundedBg(theme.surfaceContainerLow, 16)
                setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(10))
            }
            row.addView(TextView(this).apply {
                text = getString(R.string.ble_pair_notif_text, req.deviceName)
                textSize = 14f
                setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                setTextColor(theme.onSurface)
            })
            val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val bAccept = theme.pillButton(getString(R.string.ble_pair_accept), filled = true, small = true) {
                BleProximityBridge.acceptIncomingPair(this, req.deviceId)
                refreshAll()
            }
            val bDecline = theme.pillButton(getString(R.string.ble_pair_decline), filled = false, tonal = true, small = true) {
                BleProximityBridge.declineIncomingPair(this, req.deviceId)
                refreshAll()
            }
            btns.addView(bAccept, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = theme.dp(8) })
            btns.addView(bDecline)
            row.addView(btns, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = theme.dp(8) })
            blePendingBox.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx > 0) topMargin = theme.dp(8)
            })
        }
    }

    private fun renderBleNearby(
        list: List<BleProximityBridge.NearbyBlePeer>,
        paired: List<ClipSyncServer.PairedDevice>
    ) {
        bleNearbyBox.removeAllViews()
        if (list.isEmpty()) {
            bleNearbyBox.addView(emptyHint(getString(R.string.ble_nearby_empty)))
            return
        }
        val pairedIds = paired.map { it.id.lowercase() }.toSet()
        for ((idx, peer) in list.withIndex()) {
            val isPaired = pairedIds.contains(peer.deviceId.lowercase())
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = theme.roundedBg(theme.surfaceContainerLow, 16)
                setPadding(theme.dp(14), theme.dp(10), theme.dp(14), theme.dp(10))
            }
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(TextView(this).apply {
                text = "ConAH (${peer.deviceId.take(8)})"
                textSize = 14f
                setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                setTextColor(theme.onSurface)
            })
            info.addView(TextView(this).apply {
                text = "BLE · ${peer.rssi} dBm"
                textSize = 12f
                setTextColor(theme.onSurfaceVariant)
            })
            row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (isPaired) {
                row.addView(theme.chip(getString(R.string.ble_status_paired), theme.tertiaryContainer, theme.onTertiaryContainer))
            } else {
                row.addView(theme.pillButton(getString(R.string.ble_btn_pair), filled = true, small = true) {
                    if (BleProximityBridge.manualPair(peer.deviceId)) {
                        Toast.makeText(this, getString(R.string.ble_pair_sent_fmt, peer.deviceId.take(8)), Toast.LENGTH_SHORT).show()
                    }
                })
            }
            bleNearbyBox.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx > 0) topMargin = theme.dp(8)
            })
        }
    }

    private fun renderPairedList(list: List<ClipSyncServer.PairedDevice>) {
        pairedListBox.removeAllViews()
        if (list.isEmpty()) {
            pairedListBox.addView(emptyHint(getString(R.string.pair_paired_empty)))
            return
        }
        for ((idx, peer) in list.withIndex()) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = theme.roundedBg(theme.surfaceContainerLow, 18)
                setPadding(theme.dp(14), theme.dp(12), theme.dp(14), theme.dp(12))
            }
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val avatar = TextView(this).apply {
                text = NearbyScanner.initialForName(peer.name)
                textSize = 15f
                setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(NearbyScanner.colorForName(peer.name))
                }
            }
            val meta = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            meta.addView(TextView(this).apply {
                text = peer.name
                textSize = 14.5f
                setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                setTextColor(theme.onSurface)
            })
            meta.addView(TextView(this).apply {
                text = "${peer.host}:${peer.port} · ${peer.type}"
                textSize = 12f
                setTextColor(theme.onSurfaceVariant)
            })
            val sw = Switch(this).apply {
                isChecked = peer.clipSync
                setOnCheckedChangeListener { _, checked ->
                    ClipSyncServer.activeInstance?.updatePeerSync(peer.id, checked)
                }
            }
            head.addView(avatar, LinearLayout.LayoutParams(theme.dp(38), theme.dp(38)).apply { rightMargin = theme.dp(12) })
            head.addView(meta, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            head.addView(sw)
            item.addView(head)

            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val btnSend = theme.pillButton(getString(R.string.pair_btn_send_clip), filled = false, tonal = true, small = true) {
                val txt = inputClipText.text.toString().trim()
                    .ifEmpty { ClipSyncServer.activeInstance?.lastClipInfo()?.second.orEmpty() }
                if (txt.isEmpty()) {
                    toast(R.string.toast_clip_empty)
                    return@pillButton
                }
                ClipSyncServer.activeInstance?.sendTextToPeerAsync(peer.id, txt) { _, msg ->
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    refreshAll()
                }
            }
            val btnDel = theme.pillButton(getString(R.string.pair_btn_delete), filled = false, danger = true, small = true) {
                ClipSyncServer.activeInstance?.removePeer(peer.id)
                refreshAll()
            }
            actions.addView(btnSend, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = theme.dp(8) })
            actions.addView(btnDel)
            item.addView(actions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = theme.dp(10) })

            pairedListBox.addView(
                item,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = theme.dp(8)
                }
            )
        }
    }

    private fun renderLanList(list: List<LanDiscovery.DiscoveredPeer>) {
        lanListBox.removeAllViews()
        if (list.isEmpty()) {
            lanListBox.addView(emptyHint(getString(R.string.pair_lan_empty)))
            return
        }
        for ((idx, peer) in list.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = theme.roundedBg(theme.surfaceContainerLow, 16)
                setPadding(theme.dp(14), theme.dp(10), theme.dp(12), theme.dp(10))
            }
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(TextView(this).apply {
                text = peer.name
                textSize = 14f
                setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                setTextColor(theme.onSurface)
            })
            info.addView(TextView(this).apply {
                text = "${peer.host}:${peer.port} · ${peer.type}"
                textSize = 12f
                setTextColor(theme.onSurfaceVariant)
            })
            val btnUse = theme.pillButton(getString(R.string.pair_lan_fill), filled = false, tonal = true, small = true) {
                inputHost.setText(peer.host)
                inputPort.setText(peer.port.toString())
                inputCode.requestFocus()
                Toast.makeText(this, getString(R.string.toast_filled_peer, peer.name, peer.host, peer.port), Toast.LENGTH_SHORT).show()
            }
            row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(btnUse)
            lanListBox.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = theme.dp(8)
                }
            )
        }
    }

    // ==================== 授权动作 ====================

    private fun triggerShizukuAuth() {
        when {
            !ShizukuHelper.isInstalled(this) -> toast(R.string.toast_shizuku_missing)
            !ShizukuHelper.isAlive() -> toast(R.string.toast_shizuku_stopped)
            ShizukuHelper.isPermissionGranted() -> {
                val ok = ClipDaemonLauncher.launchViaShizuku(this)
                toast(if (ok) R.string.toast_shizuku_started else R.string.toast_shizuku_failed)
                uiHandler.postDelayed({ refreshAll() }, 1200)
            }
            else -> {
                val ok = ShizukuHelper.requestPermission()
                toast(if (ok) R.string.toast_shizuku_prompt else R.string.toast_shizuku_failed)
            }
        }
    }

    private fun triggerRootLaunch() {
        Thread {
            val ok = ClipDaemonLauncher.launchViaRoot(this)
            runOnUiThread {
                toast(if (ok) R.string.toast_root_started else R.string.toast_root_failed)
                uiHandler.postDelayed({ refreshAll() }, 1200)
            }
        }.start()
    }

    private fun copyAdbCommand() {
        val port = ClipSyncServer.activeInstance?.syncPortValue() ?: ClipSyncServer.DEFAULT_PORT
        copyToClipboard("ConAH ADB", ClipDaemonLauncher.buildAdbCopyCommand(port))
        toast(R.string.toast_adb_copied)
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun requestAddTile(cls: Class<*>, label: String, iconRes: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
            return
        }
        val sbm = getSystemService(StatusBarManager::class.java) ?: return
        sbm.requestAddTileService(
            ComponentName(this, cls),
            label,
            Icon.createWithResource(this, iconRes),
            mainExecutor
        ) { result ->
            val resId = when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> R.string.main_tile_added
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> R.string.main_tile_exists
                else -> R.string.main_tile_cancelled
            }
            toast(resId)
        }
    }

    // ==================== UI 小部件构建器 ====================

    private fun cardLp(topDp: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = theme.dp(topDp) }

    private fun sectionTitle(title: String, color: Int = theme.onSurface): TextView = TextView(this).apply {
        text = title
        textSize = 15.5f
        setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        setTextColor(color)
        setPadding(0, 0, 0, theme.dp(8))
    }

    private fun emptyHint(msg: String): TextView = TextView(this).apply {
        text = msg
        textSize = 13f
        setTextColor(theme.onSurfaceVariant)
        gravity = Gravity.CENTER
        background = theme.roundedBg(theme.surfaceContainerLow, 16)
        setPadding(theme.dp(14), theme.dp(18), theme.dp(14), theme.dp(18))
    }

    private fun addKvRow(parent: LinearLayout, label: String, value: String): TextView {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, theme.dp(6), 0, theme.dp(6))
        }
        val k = TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(theme.onSurfaceVariant)
        }
        val v = TextView(this).apply {
            text = value
            textSize = 13f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(theme.onSurface)
            gravity = Gravity.END
        }
        row.addView(k, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = theme.dp(12) })
        row.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        parent.addView(row)
        return v
    }

    private fun makeSwitchRow(title: String, desc: String, onToggle: (Boolean) -> Unit): Pair<LinearLayout, Switch> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, theme.dp(4), 0, theme.dp(4))
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(this).apply {
            text = title
            textSize = 14.5f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(theme.onSurface)
        })
        col.addView(TextView(this).apply {
            text = desc
            textSize = 12f
            setTextColor(theme.onSurfaceVariant)
        })
        val sw = Switch(this).apply {
            setOnCheckedChangeListener { _, checked ->
                if (!updatingSwitches) onToggle(checked)
            }
        }
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = theme.dp(12) })
        row.addView(sw)
        return row to sw
    }

    private fun makeInput(hintText: String, inputTypeFlags: Int = InputType.TYPE_CLASS_TEXT): EditText = EditText(this).apply {
        hint = hintText
        inputType = inputTypeFlags
        textSize = 14f
        setTextColor(theme.onSurface)
        setHintTextColor(theme.outline)
        background = theme.roundedBg(theme.surfaceContainerLow, 14, theme.outlineVariant, 1)
        setPadding(theme.dp(14), theme.dp(11), theme.dp(14), theme.dp(11))
    }

    private fun toast(resId: Int) = Toast.makeText(this, getString(resId), Toast.LENGTH_SHORT).show()
}
