package com.github.kr328.clash.service

import android.content.Context
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.*
import com.github.kr328.clash.service.data.ImportedDao
import com.github.kr328.clash.service.data.SelectionDao
import com.github.kr328.clash.service.komari.Komari
import com.github.kr328.clash.service.komari.KomariPatch
import com.github.kr328.clash.service.remote.IClashManager
import com.github.kr328.clash.service.remote.ILogObserver
import com.github.kr328.clash.service.store.RoutingStore
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.usage.UsageBook
import com.github.kr328.clash.service.util.importedDir
import com.github.kr328.clash.service.util.sendNodeSelected
import com.github.kr328.clash.service.util.sendOverrideChanged
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.util.*

class ClashManager(private val context: Context) : IClashManager,
    CoroutineScope by CoroutineScope(Dispatchers.IO) {
    private val store = ServiceStore(context)
    private var logReceiver: ReceiveChannel<LogMessage>? = null

    override fun queryTunnelState(): TunnelState {
        return Clash.queryTunnelState()
    }

    override fun queryTrafficTotal(): Long {
        return Clash.queryTrafficTotal()
    }

    override fun queryProxyGroupNames(excludeNotSelectable: Boolean): List<String> {
        return Clash.queryGroupNames(excludeNotSelectable)
    }

    override fun queryProxyGroup(name: String, proxySort: ProxySort): ProxyGroup {
        return Clash.queryGroup(name, proxySort)
    }

    override fun queryConfiguration(): UiConfiguration {
        return Clash.queryConfiguration()
    }

    override fun queryProviders(): ProviderList {
        return ProviderList(Clash.queryProviders())
    }

    override fun queryOverride(slot: Clash.OverrideSlot): ConfigurationOverride {
        return Clash.queryOverride(slot)
    }

    private val connections = Parts { Clash.queryConnections() }
    private val closedConnections = Parts { Clash.queryClosedConnections() }

    override fun queryConnections(part: Int): String = connections.get(part)

    override fun queryClosedConnections(part: Int): String = closedConnections.get(part)

    override fun saveUsage() {
        UsageBook.shared.flush()
    }

    override fun closeConnection(id: String) {
        Clash.closeConnection(id)
    }

    override suspend fun queryRouting(): String {
        return RoutingJson.encodeToString(RoutingState.serializer(), queryRoutingState(store.activeProfile))
    }

    override suspend fun queryRoutingOf(profile: String): String {
        return RoutingJson.encodeToString(RoutingState.serializer(), queryRoutingState(UUID.fromString(profile)))
    }

    private suspend fun queryRoutingState(uuid: UUID?): RoutingState {
        val profile = uuid?.let { ImportedDao().queryByUUID(it) } ?: return RoutingState()
        val active = profile.uuid == store.activeProfile
        val loaded = RoutingStore(context).load(profile.uuid)
        val state = RoutingState(
            profile = profile.uuid.toString(),
            profileName = profile.name,
            settings = loaded.settings,
            damaged = loaded.damaged,
        )

        val key = profile.ageSecretKey?.takeIf { it.isNotBlank() }

        key?.let(Clash::setAgeSecretKey)

        val info = try {
            Clash.queryRouting(context.importedDir.resolve(profile.uuid.toString()))
        } catch (e: Exception) {
            return state.copy(error = e.message ?: "Unknown")
        } finally {
            // The core has one key for all it reads: back to the active profile's.
            if (key != null && !active) {
                Clash.setAgeSecretKey(
                    store.activeProfile?.let { ImportedDao().queryByUUID(it) }?.ageSecretKey?.takeIf { it.isNotBlank() }
                )
            }
        }

        // By name alone it could be another profile that runs.
        val running = active && StatusProvider.serviceRunning && StatusProvider.currentProfile == profile.name
        val selections = SelectionDao().querySelections(profile.uuid).associate { it.proxy to it.selected }
        val names = info.targets.map { it.name }.toSet()

        return state.copy(
            info = info.copy(
                mode = if (running) Clash.queryTunnelState().mode.name.lowercase() else info.mode,
                targets = info.targets.map {
                    if (!it.isGroup) return@map it

                    val now = if (running) Clash.queryGroup(it.name, ProxySort.Default).now else null

                    it.copy(now = now?.ifEmpty { null } ?: selections[it.name]?.takeIf(names::contains) ?: it.now)
                }
            )
        )
    }

    override fun patchRouting(profile: String, patch: String) {
        RoutingStore(context).patch(
            UUID.fromString(profile),
            RoutingJson.decodeFromString(RoutingPatch.serializer(), patch)
        )

        // Has the running profile loaded again, with everything it had selected.
        // Another one's settings are read when it is chosen.
        if (UUID.fromString(profile) == store.activeProfile) context.sendOverrideChanged()
    }

    override suspend fun querySecrets(): String {
        val secrets = ImportedDao().queryAllUUIDs().flatMap { uuid ->
            val imported = ImportedDao().queryByUUID(uuid) ?: return@flatMap emptyList()

            Clash.querySecrets(context.importedDir.resolve(uuid.toString())) +
                    listOf(imported.source, imported.ageSecretKey.orEmpty())
        } + Komari.shared.secrets()

        return RoutingJson.encodeToString(
            ListSerializer(String.serializer()),
            secrets.filter { it.length >= 4 }.distinct().sortedByDescending { it.length }
        )
    }

    override fun patchSelector(group: String, name: String): Boolean {
        return QuickSwitch.select(context, group, name).also {
            if (!it) SelectionDao().removeSelected(store.activeProfile ?: return@also, group)
        }
    }

    override fun queryQuick(): String {
        return QuickSwitch.query(context).toJson()
    }

    override fun queryLogins(): String {
        return Login.listToJson(Clash.logins.value)
    }

    override fun setQuickGroup(group: String) {
        store.setQuickGroup(store.activeProfile ?: return, group)

        context.sendNodeSelected()
    }

    override suspend fun queryKomari(refresh: Boolean): String {
        return (if (refresh) Komari.shared.refresh() else Komari.shared.state()).toJson()
    }

    override suspend fun patchKomari(patch: String): String {
        return Komari.shared.patch(KomariPatch.fromJson(patch)).toJson()
    }

    override fun patchOverride(slot: Clash.OverrideSlot, configuration: ConfigurationOverride) {
        Clash.patchOverride(slot, configuration)

        context.sendOverrideChanged()
    }

    override fun clearOverride(slot: Clash.OverrideSlot) {
        Clash.clearOverride(slot)
    }

    override suspend fun healthCheck(group: String) {
        return Clash.healthCheck(group).await()
    }

    override suspend fun testProxy(group: String, name: String) {
        return Clash.testProxy(group, name).await()
    }

    override suspend fun updateProvider(type: Provider.Type, name: String) {
        return Clash.updateProvider(type, name).await()
    }

    override fun setLogObserver(observer: ILogObserver?) {
        synchronized(this) {
            logReceiver?.apply {
                cancel()

                Clash.forceGc()
            }

            if (observer != null) {
                logReceiver = Clash.subscribeLogcat().also { c ->
                    launch {
                        try {
                            while (isActive) {
                                observer.newItem(c.receive())
                            }
                        } catch (e: CancellationException) {
                            // intended behavior
                            // ignore
                        } catch (e: Exception) {
                            Log.w("UI crashed", e)
                        } finally {
                            withContext(NonCancellable) {
                                c.cancel()

                                Clash.forceGc()
                            }
                        }
                    }
                }
            }
        }
    }

    /** Hands a long text over in pieces that fit into one call each. */
    private class Parts(private val look: () -> String) {
        private var text = ""

        @Synchronized
        fun get(part: Int): String {
            if (part == 0) text = look()

            return text.drop(part * CONNECTIONS_PART).take(CONNECTIONS_PART).also {
                if (it.isEmpty()) text = ""
            }
        }
    }

    companion object {
        /** Characters, of two bytes each on the way, well under Android's limit of 1 MB for all calls at once. */
        private const val CONNECTIONS_PART = 100_000
    }
}
