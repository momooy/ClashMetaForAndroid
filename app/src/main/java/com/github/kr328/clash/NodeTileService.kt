package com.github.kr328.clash

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import com.github.kr328.clash.common.compat.pendingIntentFlags
import com.github.kr328.clash.common.compat.registerReceiverCompat
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.constants.Permissions
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.design.R
import com.github.kr328.clash.remote.StatusClient

/** The tile that shows the node in use, and opens [NodeSwitchActivity] over whatever is on the screen. */
@RequiresApi(Build.VERSION_CODES.N)
class NodeTileService : TileService() {
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = updateTile()
    }

    override fun onStartListening() {
        super.onStartListening()

        registerReceiverCompat(
            receiver,
            IntentFilter().apply {
                addAction(Intents.ACTION_CLASH_STOPPED)
                addAction(Intents.ACTION_PROFILE_LOADED)
                addAction(Intents.ACTION_NODE_SELECTED)
                addAction(Intents.ACTION_SERVICE_RECREATED)
            },
            Permissions.RECEIVE_SELF_BROADCASTS,
            null
        )

        updateTile()
    }

    override fun onStopListening() {
        super.onStopListening()

        unregisterReceiver(receiver)
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        val picker = NodeSwitchActivity::class.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, picker, pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT))
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(picker)
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val now = StatusClient(this).quick()?.now.orEmpty()
        val label = getText(R.string.switch_node)

        tile.state = if (now.isEmpty()) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        tile.label = now.ifEmpty { label }
        tile.icon = Icon.createWithResource(this, R.drawable.ic_baseline_swap_vert)

        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = if (now.isEmpty()) null else label
        }

        tile.updateTile()
    }
}
