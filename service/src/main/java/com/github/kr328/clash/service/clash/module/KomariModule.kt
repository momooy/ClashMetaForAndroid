package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.content.Intent
import android.os.PowerManager
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.service.komari.Komari
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Looks at the servers' traffic while Clash runs: every half an hour while the
 * screen is on, and when it comes on after longer than that. Never with the
 * screen off, when nobody would see the notification and the phone sleeps.
 */
class KomariModule(service: Service) : Module<Unit>(service) {
    override suspend fun run() {
        val loaded = receiveBroadcast(capacity = Channel.CONFLATED) {
            addAction(Intents.ACTION_PROFILE_LOADED)
        }
        val screenToggle = receiveBroadcast(false, Channel.CONFLATED) {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }

        // The question goes by the user's rules, which are there only then.
        loaded.receive()

        var screenOn = service.getSystemService<PowerManager>()?.isInteractive ?: true

        while (true) {
            if (screenOn) {
                try {
                    Komari.shared.refresh(EVERY)
                } catch (e: IOException) {
                    // No room for its file, say. The VPN goes on without.
                    Log.w("Komari: ${e.javaClass.simpleName}")
                }
            }

            val toggled = if (screenOn) {
                withTimeoutOrNull(LOOK) { screenToggle.receive() }
            } else {
                screenToggle.receive()
            }

            screenOn = when (toggled?.action) {
                Intent.ACTION_SCREEN_ON -> true
                Intent.ACTION_SCREEN_OFF -> false
                else -> screenOn
            }
        }
    }

    companion object {
        private val EVERY = TimeUnit.MINUTES.toMillis(30)

        /** Shorter than [EVERY]: a look that failed is tried again, as the age is that of the last good one. */
        private val LOOK = TimeUnit.MINUTES.toMillis(10)
    }
}
