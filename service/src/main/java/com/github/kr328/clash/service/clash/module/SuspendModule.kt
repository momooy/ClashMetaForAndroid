package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.content.Intent
import android.os.PowerManager
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext

/**
 * Tells the core when the screen goes off and on. Off, it does less by the clock
 * so that the phone can sleep; nothing is cut off. On, it sees at once whether
 * its tunnels still stand.
 */
class SuspendModule(service: Service) : Module<Unit>(service) {
    private val store = ServiceStore(service)

    override suspend fun run() {
        val screenToggle = receiveBroadcast(false, Channel.CONFLATED) {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }

        val interactive = service.getSystemService<PowerManager>()?.isInteractive ?: true

        if (!interactive && store.restWhenScreenOff) Clash.suspendCore(true)

        try {
            while (true) {
                when (screenToggle.receive().action) {
                    Intent.ACTION_SCREEN_ON -> {
                        Clash.suspendCore(false)

                        Log.d("Clash resumed")
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        // Read each time: the user may change it while Clash runs.
                        if (store.restWhenScreenOff) {
                            Clash.suspendCore(true)

                            Log.d("Clash suspended")
                        }
                    }
                    else -> {
                        // unreachable

                        Clash.healthCheckAll()
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                Clash.suspendCore(false)
            }
        }
    }
}