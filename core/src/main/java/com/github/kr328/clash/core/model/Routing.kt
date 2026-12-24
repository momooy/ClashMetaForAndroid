package com.github.kr328.clash.core.model

import com.github.kr328.clash.core.util.SiteRules
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * The user's own exits for apps and websites, one file for each profile. The
 * core reads the same file (core/src/main/golang/native/routing), so the names
 * here are the file's format.
 */
val RoutingJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

@Serializable
data class RouteTarget(
    @SerialName("type") val type: Type,
    @SerialName("name") val name: String = "",
) {
    @Serializable
    enum class Type {
        /** A node or a group of the profile, by name. */
        @SerialName("proxy")
        Proxy,

        /** Through the core, but through no node. */
        @SerialName("direct")
        Direct,

        @SerialName("reject")
        Reject,
    }

    companion object {
        val Direct = RouteTarget(Type.Direct)
        val Reject = RouteTarget(Type.Reject)

        fun proxy(name: String) = RouteTarget(Type.Proxy, name)
    }
}

@Serializable
data class AppRoute(
    @SerialName("target") val target: RouteTarget,
    /** What the core calls the app's uid when apps share it: their sharedUserId. */
    @SerialName("uidName") val uidName: String = "",
)

@Serializable
data class SiteRoute(
    @SerialName("type") val type: Type,
    @SerialName("value") val value: String,
    @SerialName("target") val target: RouteTarget,
    @SerialName("enabled") val enabled: Boolean = true,
) {
    @Serializable
    enum class Type {
        @SerialName("suffix")
        Suffix,

        @SerialName("domain")
        Domain,

        @SerialName("cidr")
        Cidr,
    }

    val key: Pair<Type, String>
        get() = type to value
}

@Serializable
data class RoutingSettings(
    @SerialName("version") val version: Int = VERSION,
    @SerialName("apps") val apps: Map<String, AppRoute> = emptyMap(),
    @SerialName("sites") val sites: List<SiteRoute> = emptyList(),
) {
    companion object {
        const val VERSION = 1
    }
}

/** One change, applied as a whole. A null in [apps] takes that app's setting away. */
@Serializable
data class RoutingPatch(
    @SerialName("apps") val apps: Map<String, AppRoute?> = emptyMap(),
    @SerialName("removeSites") val removeSites: List<SiteRoute> = emptyList(),
    @SerialName("putSites") val putSites: List<SiteRoute> = emptyList(),
)

fun RoutingPatch.toJson(): String = RoutingJson.encodeToString(RoutingPatch.serializer(), this)

/** Applies [patch]. Throws [IllegalArgumentException] when it holds something no rule can be made of. */
fun RoutingSettings.patched(patch: RoutingPatch, ownPackage: String): RoutingSettings {
    val apps = apps.toMutableMap()

    patch.apps.forEach { (packageName, route) ->
        if (route == null) {
            apps.remove(packageName)
        } else {
            require(packageName != ownPackage) { "Clash itself has no exit" }
            require(SiteRules.isPackage(packageName)) { "Invalid package $packageName" }
            require(route.uidName.isEmpty() || SiteRules.isPackage(route.uidName)) { "Invalid uid ${route.uidName}" }
            route.target.requireValid()

            apps[packageName] = route
        }
    }

    val sites = LinkedHashMap<Pair<SiteRoute.Type, String>, SiteRoute>()

    sites.putAll(this.sites.map { it.key to it })
    patch.removeSites.forEach { sites.remove(it.key) }
    patch.putSites.forEach {
        require(SiteRules.normalize(it.type, it.value) == it.value) { "Invalid site ${it.value}" }
        it.target.requireValid()

        sites[it.key] = it
    }

    return RoutingSettings(RoutingSettings.VERSION, apps.toSortedMap(), sites.values.toList())
}

private fun RouteTarget.requireValid() {
    require(type != RouteTarget.Type.Proxy || name.isNotBlank()) { "No node is chosen" }
}

@Serializable
data class RoutingTargetInfo(
    @SerialName("name") val name: String,
    @SerialName("type") val type: String = "",
    @SerialName("isGroup") val isGroup: Boolean = false,
    /** False when UDP sent to the node is refused, as it cannot carry it. */
    @SerialName("udp") val udp: Boolean = true,
    /** What a group has selected. */
    @SerialName("now") val now: String = "",
)

@Serializable
data class RoutingInfo(
    @SerialName("mode") val mode: String = "rule",
    @SerialName("targets") val targets: List<RoutingTargetInfo> = emptyList(),
    /** The subscription's rules that go before the user's. */
    @SerialName("protected") val protectedRules: List<String> = emptyList(),
)

@Serializable
internal data class RoutingInfoResponse(
    @SerialName("info") val info: RoutingInfo? = null,
    @SerialName("error") val error: String? = null,
)

/** All that the settings pages show. */
@Serializable
data class RoutingState(
    /** The profile it is about; empty when none is active. */
    @SerialName("profile") val profile: String = "",
    @SerialName("profileName") val profileName: String = "",
    @SerialName("info") val info: RoutingInfo = RoutingInfo(),
    @SerialName("settings") val settings: RoutingSettings = RoutingSettings(),
    /** Why the profile's nodes cannot be listed. */
    @SerialName("error") val error: String = "",
    /** The settings could not be read and were put aside. */
    @SerialName("damaged") val damaged: Boolean = false,
) {
    fun find(name: String): RoutingTargetInfo? = info.targets.firstOrNull { it.name == name }

    /** The profile no longer has the node: its traffic is refused until another is chosen. */
    fun isMissing(target: RouteTarget): Boolean =
        error.isEmpty() && target.type == RouteTarget.Type.Proxy && find(target.name) == null

    companion object {
        fun fromJson(json: String): RoutingState = RoutingJson.decodeFromString(serializer(), json)
    }
}

fun decodeStrings(json: String): List<String> = RoutingJson.decodeFromString(ListSerializer(String.serializer()), json)
