package com.github.kr328.clash.service.komari

import kotlinx.serialization.Serializable

/** What has been said of a server already: [level] percent, in the count that began at [cycle]. */
@Serializable
data class KomariSaid(val cycle: Long, val level: Int)

object KomariAlerts {
    /** Each is said once in a cycle: the user's own first, then when it gets close, then when it is used up. */
    private fun levels(threshold: Int): List<Int> = listOf(threshold, 95, 100).filter { it >= threshold }.distinct().sorted()

    /** The level [server] has reached, 0 for none, and null when nothing can be said of it. */
    fun levelOf(server: KomariServer, threshold: Int): Int? {
        val permille = server.permille ?: return null

        return levels(threshold).lastOrNull { permille >= it * 10L } ?: 0
    }

    /**
     * What to remember after [server] was looked at, and whether to say so. A new
     * cycle begins anew, and so does a count that has fallen below a level: servers
     * that count by themselves do not tell when they began again.
     */
    fun next(server: KomariServer, threshold: Int, before: KomariSaid?): Pair<KomariSaid?, Boolean> {
        val level = levelOf(server, threshold) ?: return before to false
        val said = before?.takeIf { it.cycle == server.cycleStart }?.level ?: 0

        return KomariSaid(server.cycleStart, level) to (level > minOf(said, level))
    }
}
