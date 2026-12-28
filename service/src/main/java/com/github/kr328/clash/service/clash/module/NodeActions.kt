package com.github.kr328.clash.service.clash.module

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.github.kr328.clash.common.compat.pendingIntentFlags
import com.github.kr328.clash.common.constants.Components
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.util.componentName
import com.github.kr328.clash.service.NodeSwitchReceiver
import com.github.kr328.clash.service.QuickSwitch
import com.github.kr328.clash.service.R
import com.github.kr328.clash.service.StatusProvider

/** Puts the node in use in the title of the notification, and the others on its buttons. */
fun NotificationCompat.Builder.showNodes(service: Service): NotificationCompat.Builder {
    val quick = QuickSwitch.query(service)
    val profile = StatusProvider.currentProfile ?: "Not selected"

    setContentTitle(
        if (quick.now.isEmpty()) profile else service.getString(R.string.format_profile_node, profile, quick.now)
    )
    clearActions()

    val (nodes, more) = QuickSwitch.offered(quick)

    nodes.forEach { addAction(0, it, switchTo(service, quick.group, it)) }

    if (more) {
        addAction(
            0,
            service.getText(R.string.more_nodes),
            PendingIntent.getActivity(
                service,
                R.id.nf_clash_status,
                Intent().setComponent(Components.NODE_SWITCH_ACTIVITY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
            )
        )
    }

    return this
}

private fun switchTo(service: Service, group: String, node: String): PendingIntent = PendingIntent.getBroadcast(
    service,
    0,
    Intent(Intents.ACTION_SWITCH_NODE)
        .setComponent(NodeSwitchReceiver::class.componentName)
        // Extras do not tell one pending intent from another, the address does.
        .setData(Uri.fromParts("node", "$group\n$node", null))
        .putExtra(Intents.EXTRA_GROUP, group)
        .putExtra(Intents.EXTRA_NODE, node),
    pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
)
