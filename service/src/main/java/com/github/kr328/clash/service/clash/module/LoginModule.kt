package com.github.kr328.clash.service.clash.module

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.github.kr328.clash.common.compat.getColorCompat
import com.github.kr328.clash.common.compat.pendingIntentFlags
import com.github.kr328.clash.common.constants.Components
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.Login
import com.github.kr328.clash.service.R
import com.github.kr328.clash.service.util.sendLoginsChanged

/** Says that a node waits for a login, as long as one does. */
class LoginModule(service: Service) : Module<Unit>(service) {
    private val manager = NotificationManagerCompat.from(service)

    override suspend fun run() {
        try {
            Clash.logins.collect {
                if (it.isEmpty()) manager.cancel(R.id.nf_login) else show(it.first())

                service.sendLoginsChanged()
            }
        } finally {
            manager.cancel(R.id.nf_login)
        }
    }

    // Without the permission nothing is shown, and the main page still tells.
    @SuppressLint("MissingPermission")
    private fun show(login: Login) {
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(service.getText(R.string.node_login))
                .build()
        )

        val text = service.getString(R.string.format_node_login_text, login.name)

        manager.notify(
            R.id.nf_login,
            NotificationCompat.Builder(service, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_logo_service)
                .setColor(service.getColorCompat(R.color.color_clash))
                .setContentTitle(service.getText(R.string.tailscale_needs_login))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOnlyAlertOnce(true)
                // Android would fold it away with the one that always stands there.
                .setGroup(CHANNEL_ID)
                .setContentIntent(open(Intent().setComponent(Components.LOGIN_ACTIVITY)))
                .addAction(
                    0,
                    service.getText(R.string.open_login_page),
                    open(Intent(Intent.ACTION_VIEW, Uri.parse(login.url)))
                )
                .build()
        )
    }

    private fun open(intent: Intent) = PendingIntent.getActivity(
        service,
        R.id.nf_login,
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
    )

    companion object {
        private const val CHANNEL_ID = "node_login_channel"
    }
}
