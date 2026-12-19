package io.conah.mta

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 处理蓝牙靠近配对通知上的「同意 / 拒绝」快捷操作 */
class PairActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_ACCEPT = "io.conah.mta.ACTION_BLE_PAIR_ACCEPT"
        const val ACTION_DECLINE = "io.conah.mta.ACTION_BLE_PAIR_DECLINE"
        const val EXTRA_PEER_ID = "peer_id"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val peerId = intent?.getStringExtra(EXTRA_PEER_ID)?.trim().orEmpty()
        if (peerId.isEmpty()) return
        when (intent?.action) {
            ACTION_ACCEPT -> BleProximityBridge.acceptIncomingPair(context, peerId)
            ACTION_DECLINE -> BleProximityBridge.declineIncomingPair(context, peerId)
        }
    }
}
