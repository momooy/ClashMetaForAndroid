package com.github.kr328.clash.service.komari

import kotlinx.serialization.json.*
import java.text.SimpleDateFormat
import java.util.*

/** Reads Komari's answers. Only the servers' names and traffic are taken over, not their addresses. */
object KomariParser {
    fun parse(text: String): JsonElement = try {
        KomariJson.parseToJsonElement(text)
    } catch (e: Exception) {
        throw KomariException(KomariFailure.NotKomari)
    }

    /** [nodes] is the answer of /api/nodes, [status] that of getNodesLatestStatus. */
    fun servers(nodes: String, status: JsonObject): List<KomariServer> {
        val list = (parse(nodes) as? JsonObject)?.get("data") as? JsonArray
            ?: throw KomariException(KomariFailure.NotKomari)

        return list.filterIsInstance<JsonObject>()
            .mapNotNull { node ->
                val id = node.text("uuid").ifEmpty { return@mapNotNull null }
                val now = status[id] as? JsonObject
                // Komari's own counting has a beginning; with the agent's there is none to be told.
                val counted = now?.text("traffic_cycle_mode").orEmpty().let { it.isNotEmpty() && it != "agent" }

                node.long("weight") to KomariServer(
                    id = id,
                    name = node.text("name").ifEmpty { id.take(8) },
                    reported = now != null,
                    online = (now?.get("online") as? JsonPrimitive)?.booleanOrNull ?: false,
                    reportedAt = timeOf(now?.text("time")),
                    up = now?.long("net_total_up") ?: 0,
                    down = now?.long("net_total_down") ?: 0,
                    komariLimit = node.long("traffic_limit").takeIf { it > 0 }
                        ?.let { KomariLimit(it, LimitType.of(node.text("traffic_limit_type"))) },
                    cycleStart = if (counted) timeOf(now?.text("traffic_cycle_start")) else 0,
                    cycleEnd = if (counted) timeOf(now?.text("traffic_cycle_end")) else 0,
                )
            }
            .sortedWith(compareBy({ it.first }, { it.second.name }))
            .map { it.second }
    }

    private fun JsonObject.text(key: String): String = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.long(key: String): Long =
        (get(key) as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }?.coerceAtLeast(0) ?: 0

    /** Go writes RFC 3339 with up to nine digits of a second; Android 5 has no parser for that. */
    fun timeOf(text: String?): Long {
        val found = Regex("""(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.(\d+))?(Z|[+-]\d\d:\d\d)""")
            .matchEntire(text.orEmpty()) ?: return 0
        val (time, fraction, zone) = found.destructured

        // The zero time of Go.
        if (time.startsWith("0001-")) return 0

        val seconds = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT)
            .apply { timeZone = TimeZone.getTimeZone(if (zone == "Z") "GMT" else "GMT$zone") }
            .parse(time)!!.time

        return seconds + fraction.padEnd(3, '0').take(3).toLong()
    }

    /** Whether [version] is a release before [major].[minor]. What is no release number is taken for a newer one. */
    fun before(version: String, major: Int, minor: Int): Boolean {
        val found = Regex("""v?(\d+)\.(\d+)(?:\.\d+)?.*""").matchEntire(version.trim()) ?: return false
        val (a, b) = found.destructured
        val (is1, is2) = (a.toIntOrNull() ?: return false) to (b.toIntOrNull() ?: return false)

        return is1 < major || is1 == major && is2 < minor
    }
}
