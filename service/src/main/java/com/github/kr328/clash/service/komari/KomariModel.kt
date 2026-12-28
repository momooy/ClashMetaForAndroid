package com.github.kr328.clash.service.komari

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

val KomariJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/** How Komari counts up against a limit (traffic_limit_type). */
enum class LimitType(val key: String) {
    Sum("sum"), Max("max"), Min("min"), Up("up"), Down("down");

    fun used(up: Long, down: Long): Long = when (this) {
        Sum -> up + down
        Max -> maxOf(up, down)
        Min -> minOf(up, down)
        Up -> up
        Down -> down
    }

    companion object {
        /** Komari takes the larger of the two when nothing else is set. */
        fun of(key: String?): LimitType = entries.firstOrNull { it.key.equals(key?.trim(), true) } ?: Max
    }
}

@Serializable
data class KomariLimit(val bytes: Long, val type: LimitType)

/** One server as Komari has it. Times are in milliseconds, 0 when not known. */
@Serializable
data class KomariServer(
    val id: String,
    val name: String,
    /** Whether there are any figures of it at all: Komari has none of a server that has not reported. */
    val reported: Boolean = false,
    val online: Boolean = false,
    val reportedAt: Long = 0,
    val up: Long = 0,
    val down: Long = 0,
    /** Set in Komari; null when none is. */
    val komariLimit: KomariLimit? = null,
    /** Set in the app, and then used in place of Komari's. */
    val ownLimit: KomariLimit? = null,
    /** Komari 1.7.0 and later say from when to when they count; before, the server's own program did. */
    val cycleStart: Long = 0,
    val cycleEnd: Long = 0,
) {
    val limit: KomariLimit?
        get() = (ownLimit ?: komariLimit)?.takeIf { it.bytes > 0 }

    val used: Long
        get() = (limit?.type ?: komariLimit?.type ?: LimitType.Max).used(up, down)

    /** Of a thousand, null without a limit or figures. */
    val permille: Long?
        get() = limit?.takeIf { reported }?.let { (used.toDouble() * 1000 / it.bytes).toLong() }
}

/** What went wrong, so far as it tells the user what to do. */
enum class KomariFailure {
    /** Nothing answered at the address. */
    Unreachable,

    /** Something answered that is not Komari, or one from before 1.1.0. */
    NotKomari,

    /** It sends elsewhere: the key is not sent after it. */
    Moved,

    /** The key is wrong, or there is none and the site wants one. */
    KeyRefused,
    Other,
}

/** What the key may do beside reading, so far as that can be seen without doing any of it. */
enum class KomariRights {
    Unknown,

    /** None of the other rights that were looked for. */
    ReadOnly,
    More,

    /** Before 1.7.0 every key can do all that the administrator can. */
    Everything,
}

/** All that the page shows. The key itself never leaves the background process. */
@Serializable
data class KomariState(
    /** Empty when nothing is set up. */
    val url: String = "",
    val hasKey: Boolean = false,
    /** Percent of a limit from which there is a notification. */
    val threshold: Int = DEFAULT_THRESHOLD,
    val version: String = "",
    val rights: KomariRights = KomariRights.Unknown,
    val servers: List<KomariServer> = emptyList(),
    /** When the figures are from, 0 for never. */
    val checkedAt: Long = 0,
    /** Set when the last look failed; the figures are then older ones. */
    val failure: KomariFailure? = null,
    val message: String = "",
) {
    val clearText: Boolean
        get() = url.startsWith("http://")

    fun toJson(): String = KomariJson.encodeToString(serializer(), this)

    companion object {
        const val DEFAULT_THRESHOLD = 80

        fun fromJson(json: String): KomariState = KomariJson.decodeFromString(serializer(), json)
    }
}

/** A change to the settings; null leaves a thing as it is. */
@Serializable
data class KomariPatch(
    /** Empty forgets everything, the key too. */
    val url: String? = null,
    val key: String? = null,
    val threshold: Int? = null,
    val limitOf: String? = null,
    /** For [limitOf]; null goes back to Komari's. */
    val limit: KomariLimit? = null,
) {
    fun toJson(): String = KomariJson.encodeToString(serializer(), this)

    companion object {
        fun fromJson(json: String): KomariPatch = KomariJson.decodeFromString(serializer(), json)
    }
}
