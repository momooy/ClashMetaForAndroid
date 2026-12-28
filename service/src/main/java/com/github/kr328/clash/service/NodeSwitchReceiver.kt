package com.github.kr328.clash.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.github.kr328.clash.common.Global
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.log.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** A node tapped in the notification. */
class NodeSwitchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val group = intent.getStringExtra(Intents.EXTRA_GROUP) ?: return
        val node = intent.getStringExtra(Intents.EXTRA_NODE) ?: return

        if (intent.action != Intents.ACTION_SWITCH_NODE || !StatusProvider.serviceRunning) return

        val pending = goAsync()

        Global.launch(Dispatchers.IO) {
            try {
                if (!QuickSwitch.select(context, group, node)) Log.w("No $node in $group to switch to")
            } catch (e: Exception) {
                Log.w("Switch to $node: $e", e)
            } finally {
                pending.finish()
            }
        }
    }
}
