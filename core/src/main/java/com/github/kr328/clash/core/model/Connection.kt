package com.github.kr328.clash.core.model

import com.github.kr328.clash.core.util.SiteRules
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/** An open connection, or one that is over (tunnel/connections.go). */
@Serializable
data class Connection(
    @SerialName("id") val id: String,
    @SerialName("network") val network: String = "",
    /** The package behind it, or the sharedUserId of several; empty when not known. */
    @SerialName("app") val app: String = "",
    /** Empty when only the address is known. */
    @SerialName("host") val host: String = "",
    @SerialName("address") val address: String = "",
    @SerialName("port") val port: Int = 0,
    @SerialName("rule") val rule: String = "",
    @SerialName("payload") val payload: String = "",
    /** The node it leaves by. */
    @SerialName("exit") val exit: String = "",
    /** The group that chose the node, if one did. */
    @SerialName("via") val via: String = "",
    @SerialName("upload") val upload: Long = 0,
    @SerialName("download") val download: Long = 0,
    @SerialName("start") val start: Long = 0,
    /** When it ended; 0 while it is open. */
    @SerialName("end") val end: Long = 0,
    /** Why it did not come about, in the core's words. */
    @SerialName("error") val error: String = "",
    /** How often it was tried; 0 for a connection that came about. */
    @SerialName("count") val count: Int = 0,
) {
    val target: String
        get() = host.ifEmpty { address }

    /** What became of a connection that is over. */
    enum class Outcome { Rejected, Failed, NoAnswer, Closed }

    val outcome: Outcome
        get() = when {
            error.isNotEmpty() -> Outcome.Failed
            exit == "REJECT" || exit == "REJECT-DROP" -> Outcome.Rejected
            download == 0L -> Outcome.NoAnswer
            else -> Outcome.Closed
        }

    /** What usually lies behind [error]. */
    enum class Cause { Login, Timeout, Refused, Name, NoNetwork, CutOff, Unknown }

    val cause: Cause
        get() {
            fun has(vararg words: String) = words.any { error.contains(it, ignoreCase = true) }

            return when {
                has("tailscale needs a login") -> Cause.Login
                has("couldn't find ip", "no such host", "dns resolve failed", "resolve ip", "ip not found") -> Cause.Name
                has("network is unreachable", "no route to host", "network is down") -> Cause.NoNetwork
                has("connection refused") -> Cause.Refused
                has("timeout", "timed out", "deadline exceeded") -> Cause.Timeout
                has("connection reset", "broken pipe", "EOF") -> Cause.CutOff
                else -> Cause.Unknown
            }
        }

    /** Whose rule chose the exit. */
    enum class Source { Site, App, Subscription }

    companion object {
        fun listFromJson(json: String): List<Connection> =
            RoutingJson.decodeFromString(ListSerializer(serializer()), json)
    }
}

/** The core's names of the rules that website settings become. */
private fun Connection.isBy(site: SiteRoute): Boolean = site.enabled && payload == site.value && rule == when (site.type) {
    SiteRoute.Type.Suffix -> "DomainSuffix"
    SiteRoute.Type.Domain -> "Domain"
    SiteRoute.Type.Cidr -> "IPCIDR"
}

fun RoutingSettings.source(connection: Connection): Connection.Source = when {
    sites.any(connection::isBy) -> Connection.Source.Site
    connection.rule == "ProcessName" && apps.any { (name, route) ->
        connection.payload == name || (route.uidName.isNotEmpty() && connection.payload == route.uidName)
    } -> Connection.Source.App
    else -> Connection.Source.Subscription
}

/**
 * The website rule to edit for [connection] and whether the user already has it:
 * the one that chose the exit, or else a new one for just this host. Null when
 * the connection has neither a name nor an address a rule can hold.
 */
fun RoutingSettings.siteFor(connection: Connection): Pair<SiteRoute, Boolean>? {
    sites.firstOrNull(connection::isBy)?.let { return it to true }

    val type = if (connection.host.isEmpty()) SiteRoute.Type.Cidr else SiteRoute.Type.Suffix
    val value = SiteRules.normalize(type, connection.target) ?: return null

    sites.firstOrNull { it.type == type && it.value == value }?.let { return it to true }

    return SiteRoute(type, value, RouteTarget.Direct) to false
}
