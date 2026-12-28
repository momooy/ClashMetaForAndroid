package com.github.kr328.clash.service.komari

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.github.kr328.clash.common.compat.getColorCompat
import com.github.kr328.clash.common.compat.pendingIntentFlags
import com.github.kr328.clash.common.constants.Components
import com.github.kr328.clash.service.R
import java.util.*

/** A notification for each server that has come close to its limit. */
class KomariNotices(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    // Without the permission nothing is shown, and the page still tells.
    @SuppressLint("MissingPermission")
    fun show(server: KomariServer) {
        val limit = server.limit ?: return
        val percent = (server.permille ?: return) / 10

        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName(context.getText(R.string.server_traffic))
                .build()
        )

        val text = context.getString(
            R.string.format_server_traffic_text, bytes(server.used), bytes(limit.bytes)
        )

        manager.notify(
            server.id,
            R.id.nf_server_traffic,
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_logo_service)
                .setColor(context.getColorCompat(R.color.color_clash))
                .setContentTitle(
                    if (percent >= 100) context.getString(R.string.format_server_traffic_over, server.name)
                    else context.getString(R.string.format_server_traffic_title, server.name, percent.toInt())
                )
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(
                    PendingIntent.getActivity(
                        context,
                        R.id.nf_server_traffic,
                        Intent().setComponent(Components.SERVER_TRAFFIC_ACTIVITY)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
                    )
                )
                .build()
        )
    }

    fun cancel(id: String) = manager.cancel(id, R.id.nf_server_traffic)

    /** As Komari writes it: 1 GB is 1024 MB there. */
    private fun bytes(value: Long): String {
        var rest = value.toDouble()
        var unit = 0

        while (rest >= 1024 && unit < UNITS.lastIndex) {
            rest /= 1024
            unit++
        }

        return String.format(Locale.ROOT, if (unit < 3) "%.0f %s" else "%.1f %s", rest, UNITS[unit])
    }

    companion object {
        private const val CHANNEL_ID = "server_traffic_channel"
        private val UNITS = listOf("B", "KB", "MB", "GB", "TB", "PB")
    }
}
