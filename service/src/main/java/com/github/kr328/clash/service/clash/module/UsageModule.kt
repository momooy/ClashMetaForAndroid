package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.content.Intent
import android.os.PowerManager
import androidx.core.content.getSystemService
import com.github.kr328.clash.service.usage.UsageBook
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Books the usage while Clash runs. */
class UsageModule(service: Service) : Module<Unit>(service) {
    override suspend fun run() {
        // The phone going off ends the process without another word.
        val leaving = receiveBroadcast(false, Channel.CONFLATED) {
            addAction(Intent.ACTION_SHUTDOWN)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        var screenOn = service.getSystemService<PowerManager>()?.isInteractive ?: true

        try {
            while (true) {
                val every = if (screenOn) COLLECT_EVERY else COLLECT_AT_REST

                when (withTimeoutOrNull(every) { leaving.receive() }?.action) {
                    null -> UsageBook.shared.collect()
                    Intent.ACTION_SCREEN_ON -> screenOn = true
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOn = false

                        UsageBook.shared.flush()
                    }
                    else -> UsageBook.shared.flush()
                }
            }
        } finally {
            withContext(NonCancellable) {
                UsageBook.shared.flush()
            }
        }
    }

    companion object {
        private const val COLLECT_EVERY = 15_000L

        /** With the screen off the core keeps the sums, and little is added. */
        private const val COLLECT_AT_REST = 300_000L
    }
}
