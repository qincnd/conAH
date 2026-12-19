package io.conah.mta

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * 独立控制中心磁贴：共享剪贴板（Shared Clipboard）
 *  - 单击：仅开关后台剪贴板双向同步（文本 + 图片），不影响文件互传服务。
 *  - 长按：通过 QS_TILE_PREFERENCES 打开主界面查看状态。
 */
class ClipTileService : TileService() {

    companion object {
        fun requestRefresh(context: Context) {
            runCatching {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, ClipTileService::class.java)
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
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        val enabled = MtaForegroundService.isClipSyncEnabled(this)
        val next = !enabled
        MtaForegroundService.setClipSyncEnabled(this, next)
        if (next && !MtaForegroundService.isRunning) {
            MtaForegroundService.setUserStopped(this, false)
            runCatching { startForegroundService(Intent(this, MtaForegroundService::class.java)) }
        }
        updateTileState()
    }

    private fun updateTileState() {
        val tile = qsTile ?: return
        val active = MtaForegroundService.isRunning && MtaForegroundService.isClipSyncEnabled(this)
        val count = ClipSyncServer.pairedCount()
        val sub = when {
            !active -> getString(R.string.tile_subtitle_off)
            count > 0 -> getString(R.string.clip_tile_paired, count)
            else -> getString(R.string.clip_tile_on)
        }
        tile.label = getString(R.string.clip_tile_label)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_clip)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = sub
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tile.stateDescription = if (active) {
                getString(R.string.tile_state_on, sub)
            } else {
                getString(R.string.tile_subtitle_off)
            }
        }
        tile.updateTile()
    }
}
