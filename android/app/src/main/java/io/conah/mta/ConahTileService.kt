package io.conah.mta

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Android 控制中心（Quick Settings）快捷磁贴：
 *  - 单击：开启 / 关闭 ConAH 互传服务（同步控制 BLE 广播、后台硬件过滤扫描、Direct Share 与剪贴板同步）
 *  - 长按：由系统通过 QS_TILE_PREFERENCES 自动打开 MainActivity
 *  - 副标题实时显示当前状态或附近已发现的互传设备数量
 */
class ConahTileService : TileService() {

    companion object {
        fun requestRefresh(context: Context) {
            runCatching {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, ConahTileService::class.java)
                )
            }
        }
    }

    override fun onTileAdded() {
        super.onTileAdded()
        updateTileState()
    }

    override fun onStartListening() {
        super.onStartListening()
        if (!SystemEnv.isFileShareEnabled(this)) {
            SystemEnv.applyComponentVisibility(this)
            applyTileVisual(active = false, subtitle = getString(R.string.tile_subtitle_off))
            return
        }
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        if (!SystemEnv.isFileShareEnabled(this)) {
            SystemEnv.openMiShare(this)
            return
        }
        val running = MtaForegroundService.isRunning
        if (running) {
            MtaForegroundService.setUserStopped(this, true)
            runCatching {
                startService(
                    Intent(this, MtaForegroundService::class.java)
                        .setAction(MtaForegroundService.ACTION_STOP)
                )
            }
            applyTileVisual(active = false, subtitle = getString(R.string.tile_subtitle_off))
        } else {
            MtaForegroundService.setUserStopped(this, false)
            runCatching {
                startForegroundService(Intent(this, MtaForegroundService::class.java))
            }.onFailure {
                ConahLog.d(this, "QS Tile 启动服务失败: ${it.message}")
            }
            applyTileVisual(active = true, subtitle = getString(R.string.tile_subtitle_starting))
        }
    }

    private fun updateTileState() {
        val running = MtaForegroundService.isRunning
        if (!running) {
            applyTileVisual(active = false, subtitle = getString(R.string.tile_subtitle_off))
            return
        }
        val nearby = NearbyScanner.count()
        val stateText = MtaForegroundService.lastState
        val sub = when {
            stateText.startsWith("正在") -> stateText.take(18)
            nearby > 0 -> getString(R.string.tile_subtitle_nearby, nearby)
            else -> currentDeviceName()
        }
        applyTileVisual(active = true, subtitle = sub)
    }

    private fun applyTileVisual(active: Boolean, subtitle: String) {
        val tile = qsTile ?: return
        tile.label = getString(R.string.app_name)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_conah)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = subtitle
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tile.stateDescription = if (active) {
                getString(R.string.tile_state_on, subtitle)
            } else {
                getString(R.string.tile_subtitle_off)
            }
        }
        tile.updateTile()
    }

    private fun currentDeviceName(): String {
        val prefs = getSharedPreferences(MtaForegroundService.PREFS, Context.MODE_PRIVATE)
        val saved = prefs.getString(MtaForegroundService.KEY_NAME, null)?.trim()
        if (!saved.isNullOrEmpty() && saved != "ConAH-AOSP") return saved
        val sys = runCatching {
            Settings.Global.getString(contentResolver, "device_name")
        }.getOrNull()?.trim()
        return if (!sys.isNullOrEmpty()) sys else Build.MODEL
    }
}
