package io.conah.mta

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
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
 * HyperOS / MIUI 精简模式专用：纯文本分享入口（仅匹配 text/plain）。
 *
 * 在 HyperOS 上，文件/图片分享入口 (ShareActivity, 全类型) 已被完全隐藏，文件传输直接走系统小米互传；
 * 本入口仅在用户选中一段文字并分享时出现，用于把文本秒推到已配对的 Windows / AOSP 剪贴板。
 */
class TextShareActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var deviceContainer: LinearLayout
    private var sharedText: String = ""

    private var colorSheetBg = 0
    private var colorCardBg = 0
    private var colorTextPrimary = 0
    private var colorTextSecondary = 0
    private var colorHandle = 0
    private var colorAccent = 0
    private var colorBtnBg = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        resolveThemeColors()
        sharedText = intent?.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()

        buildUi()
        if (sharedText.isEmpty()) {
            progressBar.visibility = View.GONE
            statusView.text = getString(R.string.text_share_empty)
            return
        }
        if (ClipSyncServer.activeInstance == null) {
            runCatching { startForegroundService(Intent(this, MtaForegroundService::class.java)) }
        }
        renderPeers()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun resolveThemeColors() {
        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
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

    private fun buildUi() {
        val backdrop = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { finish() }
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

        val title = TextView(this).apply {
            text = getString(R.string.clip_tile_label)
            textSize = 19f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(colorTextPrimary)
        }
        val sub = TextView(this).apply {
            val preview = sharedText.replace('\n', ' ').take(32)
            text = if (preview.isNotEmpty()) getString(R.string.share_send_text, preview) else getString(R.string.text_share_empty)
            textSize = 13f
            setTextColor(colorTextSecondary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        sheet.addView(title)
        sheet.addView(
            sub,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
                bottomMargin = dp(14)
            }
        )

        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        statusView = TextView(this).apply {
            textSize = 13.5f
            setTextColor(colorTextSecondary)
            text = getString(R.string.share_clip_section)
        }
        statusRow.addView(progressBar, LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(8) })
        statusRow.addView(statusView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        sheet.addView(
            statusRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        )

        deviceContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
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

        val btnClose = TextView(this).apply {
            text = getString(R.string.share_btn_close)
            textSize = 14f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(colorTextPrimary)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(colorBtnBg)
                cornerRadius = dp(22).toFloat()
            }
            setOnClickListener { finish() }
        }
        sheet.addView(btnClose, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))

        backdrop.addView(
            sheet,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )
        setContentView(backdrop)
    }

    private fun renderPeers() {
        deviceContainer.removeAllViews()
        val peers = ClipSyncServer.pairedSnapshot()
        if (peers.isEmpty()) {
            val empty = TextView(this).apply {
                text = getString(R.string.text_share_no_paired)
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
            return
        }

        for ((idx, peer) in peers.withIndex()) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    setColor(colorCardBg)
                    cornerRadius = dp(16).toFloat()
                }
                setOnClickListener { pushToPeer(peer) }
            }
            val avatar = TextView(this).apply {
                text = NearbyScanner.initialForName(peer.name)
                textSize = 16f
                setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(NearbyScanner.colorForName(peer.name))
                }
            }
            card.addView(avatar, LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(12) })

            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(this).apply {
                text = peer.name
                textSize = 15f
                setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                setTextColor(colorTextPrimary)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            col.addView(TextView(this).apply {
                text = "${peer.host}:${peer.port}"
                textSize = 12f
                setTextColor(colorTextSecondary)
            })
            card.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            card.addView(TextView(this).apply {
                text = getString(R.string.share_btn_send)
                textSize = 12.5f
                setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                setTextColor(colorAccent)
                setPadding(dp(10), dp(6), dp(10), dp(6))
            })

            deviceContainer.addView(
                card,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = dp(8)
                }
            )
        }
    }

    private fun pushToPeer(peer: ClipSyncServer.PairedDevice) {
        val srv = ClipSyncServer.activeInstance
        if (srv == null) {
            statusView.text = getString(R.string.text_share_service_off)
            return
        }
        progressBar.visibility = View.VISIBLE
        statusView.text = "→ ${peer.name}…"
        srv.sendTextToPeerAsync(peer.id, sharedText) { ok, msg ->
            progressBar.visibility = View.GONE
            statusView.text = msg
            if (ok) {
                statusView.postDelayed({ finish() }, 800)
            }
        }
    }
}
