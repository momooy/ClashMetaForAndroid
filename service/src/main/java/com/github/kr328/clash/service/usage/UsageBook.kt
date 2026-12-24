package com.github.kr328.clash.service.usage

import com.github.kr328.clash.common.Global
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.Usage

/**
 * Takes the usage out of the core, which hands it over once, and sees that it
 * gets into the store. What could not be written stays here for the next time.
 */
class UsageBook(
    private val store: UsageStore,
    private val take: () -> List<Usage>,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val pending = sortedMapOf<String, List<Usage>>()
    private var savedAt = 0L

    /** Books what went through since the last call on today; writes it every [SAVE_EVERY] only. */
    @Synchronized
    fun collect() {
        val more = take()
        val time = now()

        if (more.isNotEmpty()) {
            val today = UsageStore.dayOf(time)

            pending[today] = UsageStore.sum(pending[today].orEmpty() + more)
        }

        // Either way round: the clock can be set back.
        if (time - savedAt !in 0 until SAVE_EVERY) save()
    }

    @Synchronized
    fun flush() {
        savedAt = 0

        collect()
    }

    private fun save() {
        savedAt = now()

        try {
            while (pending.isNotEmpty()) {
                val day = pending.firstKey()

                store.add(day, pending.getValue(day))
                pending.remove(day)
            }
        } catch (e: Exception) {
            Log.w("Save usage: $e", e)
        }
    }

    companion object {
        /** The most that is lost when Android kills the app, in milliseconds. */
        const val SAVE_EVERY = 60_000L

        /** The one of the background process. */
        val shared by lazy { UsageBook(UsageStore(Global.application), Clash::takeUsage) }
    }
}
