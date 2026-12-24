package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.content.Intent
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
        }

        try {
            while (true) {
                if (withTimeoutOrNull(COLLECT_EVERY) { leaving.receive() } == null) {
                    UsageBook.shared.collect()
                } else {
                    UsageBook.shared.flush()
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
    }
}
