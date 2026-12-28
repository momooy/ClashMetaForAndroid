package com.github.kr328.clash.service.remote

import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.*
import com.github.kr328.kaidl.BinderInterface

@BinderInterface
interface IClashManager {
    fun queryTunnelState(): TunnelState
    fun queryTrafficTotal(): Long
    fun queryProxyGroupNames(excludeNotSelectable: Boolean): List<String>
    fun queryProxyGroup(name: String, proxySort: ProxySort): ProxyGroup
    fun queryConfiguration(): UiConfiguration
    fun queryProviders(): ProviderList

    /**
     * The open connections as JSON, in parts: a phone can have more of them than
     * one call between processes may carry. Part 0 looks afresh, the others go on
     * with what it saw, and an empty part is the end.
     */
    fun queryConnections(part: Int): String

    /** The same for connections that are over, the newest first. */
    fun queryClosedConnections(part: Int): String
    fun closeConnection(id: String)

    /** Has all usage up to now in the files of [com.github.kr328.clash.service.usage.UsageStore]. */
    fun saveUsage()

    /** A [RoutingState] of the active profile, as JSON. */
    suspend fun queryRouting(): String

    /** The same for [profile], whether or not it is active. */
    suspend fun queryRoutingOf(profile: String): String

    /** Applies a [RoutingPatch], as JSON, to the settings of [profile], and loads them if it runs. */
    fun patchRouting(profile: String, patch: String)

    /** What a log must not be passed on with, as a JSON list. */
    suspend fun querySecrets(): String

    fun patchSelector(group: String, name: String): Boolean

    /** What the notification and the tile switch: [QuickNodes] as JSON. */
    fun queryQuick(): String

    /** The nodes that wait for a login: a list of [Login] as JSON. */
    fun queryLogins(): String

    /** Has them switch in [group] of the active profile from now on. */
    fun setQuickGroup(group: String)

    suspend fun healthCheck(group: String)
    suspend fun testProxy(group: String, name: String)
    suspend fun updateProvider(type: Provider.Type, name: String)

    /** A [com.github.kr328.clash.service.komari.KomariState] as JSON, after a new look if [refresh]. */
    suspend fun queryKomari(refresh: Boolean): String

    /** Applies a [com.github.kr328.clash.service.komari.KomariPatch], as JSON, and gives the state after it. */
    suspend fun patchKomari(patch: String): String

    fun queryOverride(slot: Clash.OverrideSlot): ConfigurationOverride
    fun patchOverride(slot: Clash.OverrideSlot, configuration: ConfigurationOverride)
    fun clearOverride(slot: Clash.OverrideSlot)

    fun setLogObserver(observer: ILogObserver?)
}