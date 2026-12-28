package com.github.kr328.clash.service.komari

import com.github.kr328.clash.common.Global
import com.github.kr328.clash.common.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Knows how much of its month each server has used, from the user's own Komari.
 * Only the background process has one of these.
 */
class Komari(
    private val store: KomariStore,
    private val look: (url: String, key: String) -> KomariReport,
    private val say: (KomariServer) -> Unit,
    private val unsay: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Mutex()

    private suspend fun <T> locked(block: suspend () -> T): T = withContext(Dispatchers.IO) { lock.withLock { block() } }

    suspend fun state(): KomariState = locked { store.load().state }

    /** What must not be in a log that is passed on. */
    suspend fun secrets(): List<String> = lock.withLock {
        store.load().let { listOf(it.key, KomariAddress.host(it.state.url)) }
    }

    /** Looks when the last look is older than [age], and says what there is to say. */
    suspend fun refresh(age: Long = 0): KomariState = locked {
        val data = store.load()

        if (data.state.url.isEmpty()) return@locked data.state
        // A clock set back must not stop it.
        if (age > 0 && now() - data.state.checkedAt in 0 until age) return@locked data.state

        looked(data).also(store::save).state
    }

    suspend fun patch(patch: KomariPatch): KomariState = locked {
        val before = store.load()

        if (patch.url?.isEmpty() == true) {
            before.said.keys.forEach(unsay)
            store.save(KomariData())

            return@locked KomariState()
        }

        var data = before

        patch.url?.let { typed ->
            val url = requireNotNull(KomariAddress.of(typed)) { "Not an address" }

            // Another place gets none of what was meant for the first, the key above all.
            if (url != data.state.url) {
                data.said.keys.forEach(unsay)
                data = KomariData(KomariState(url, threshold = data.state.threshold))
            }
        }
        patch.key?.trim()?.let { data = data.copy(key = it, state = data.state.copy(hasKey = it.isNotEmpty())) }
        patch.threshold?.let { data = data.copy(state = data.state.copy(threshold = it.coerceIn(1, 100))) }
        patch.limitOf?.let { id ->
            data = data.copy(limits = if (patch.limit == null) data.limits - id else data.limits + (id to patch.limit))
        }

        val asked = data.state.url != before.state.url || data.key != before.key

        data = if (asked) looked(data) else said(data.withLimits(data.state.servers))
        store.save(data)
        data.state
    }

    private fun looked(data: KomariData): KomariData = try {
        val report = look(data.state.url, data.key)

        said(
            data.copy(
                state = data.state.copy(
                    version = report.version,
                    rights = report.rights,
                    checkedAt = now(),
                    failure = null,
                    message = "",
                )
            ).withLimits(report.servers)
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val failure = (e as? KomariException)?.failure ?: KomariFailure.Other

        // Without the text, which may name the address.
        Log.w("Komari: $failure")

        data.copy(state = data.state.copy(failure = failure, message = e.message.orEmpty()))
    }

    private fun KomariData.withLimits(servers: List<KomariServer>) =
        copy(state = state.copy(servers = servers.map { it.copy(ownLimit = limits[it.id]) }))

    private fun said(data: KomariData): KomariData {
        val said = data.said.toMutableMap()

        data.state.servers.forEach { server ->
            val (next, due) = KomariAlerts.next(server, data.state.threshold, said[server.id])

            if (next != null) said[server.id] = next
            if (due) say(server) else if (next?.level == 0) unsay(server.id)
        }

        // One that Komari no longer has.
        (said.keys - data.state.servers.map { it.id }.toSet()).forEach {
            said.remove(it)
            unsay(it)
        }

        return data.copy(said = said)
    }

    companion object {
        val shared by lazy {
            val context = Global.application
            val notices = KomariNotices(context)

            Komari(
                KomariStore(context.noBackupFilesDir.resolve("komari.json")),
                { url, key -> KomariClient(url, key).look() },
                notices::show,
                notices::cancel,
            )
        }
    }
}
