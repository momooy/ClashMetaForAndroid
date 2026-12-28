package com.github.kr328.clash.service.backup

import com.github.kr328.clash.core.model.ConfigurationOverride
import com.github.kr328.clash.service.data.Imported
import com.github.kr328.clash.service.model.AccessControl
import com.github.kr328.clash.service.model.AccessControlMode
import com.github.kr328.clash.service.model.Profile
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.*

val BackupJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/**
 * `backup.json` in a backup. Beside it are `profiles/<uuid>/`, the files of each
 * profile, and `routing/<uuid>.json`, its exits for apps and websites.
 */
@Serializable
data class BackupData(
    val version: Int = VERSION,
    val createdAt: Long,
    val profiles: List<BackupProfile>,
    val activeProfile: String = "",
    val settings: BackupSettings,
    val override: ConfigurationOverride = ConfigurationOverride(),
    /** The app's own look and lists; the service only carries it. */
    val ui: String = "",
) {
    /** Without what changes by itself, and in one order. */
    fun asSetUp(): BackupData = copy(
        createdAt = 0,
        profiles = profiles.map {
            it.copy(upload = 0, download = 0, total = 0, expire = 0, selections = it.selections.toSortedMap())
        }.sortedBy { it.uuid },
        settings = settings.copy(accessControlPackages = settings.accessControlPackages.toSortedSet()),
    )

    companion object {
        const val VERSION = 1
    }
}

@Serializable
data class BackupProfile(
    val uuid: String,
    val name: String,
    val type: Profile.Type,
    val source: String,
    val interval: Long,
    val upload: Long = 0,
    val download: Long = 0,
    val total: Long = 0,
    val expire: Long = 0,
    val createdAt: Long,
    val ageSecretKey: String? = null,
    /** What the groups have selected. */
    val selections: Map<String, String> = emptyMap(),
) {
    fun toImported() = Imported(
        UUID.fromString(uuid), name, type, source, interval, upload, download, total, expire, createdAt, ageSecretKey
    )

    companion object {
        fun of(imported: Imported, selections: Map<String, String>) = imported.run {
            BackupProfile(
                uuid.toString(), name, type, source, interval, upload, download, total, expire, createdAt,
                ageSecretKey, selections
            )
        }
    }
}

@Serializable
data class BackupSettings(
    val accessControlMode: AccessControlMode,
    val accessControlPackages: Set<String>,
    val bypassPrivateNetwork: Boolean,
    val dnsHijacking: Boolean,
    val systemProxy: Boolean,
    val allowBypass: Boolean,
    val allowIpv6: Boolean,
    val tunStackMode: String,
    val dynamicNotification: Boolean,
    /** Backups from before there was this say nothing of it. */
    val restWhenScreenOff: Boolean? = null,
) {
    fun applyTo(store: ServiceStore) {
        store.accessControl = AccessControl(accessControlMode, accessControlPackages)
        store.bypassPrivateNetwork = bypassPrivateNetwork
        store.dnsHijacking = dnsHijacking
        store.systemProxy = systemProxy
        store.allowBypass = allowBypass
        store.allowIpv6 = allowIpv6
        store.tunStackMode = tunStackMode
        store.dynamicNotification = dynamicNotification
        restWhenScreenOff?.let { store.restWhenScreenOff = it }
    }

    companion object {
        fun of(store: ServiceStore) = BackupSettings(
            store.accessControlMode,
            store.accessControlPackages,
            store.bypassPrivateNetwork,
            store.dnsHijacking,
            store.systemProxy,
            store.allowBypass,
            store.allowIpv6,
            store.tunStackMode,
            store.dynamicNotification,
            store.restWhenScreenOff,
        )
    }
}

/** What reading a backup came to, for the app's process: [error] is null when it went well. */
@Serializable
data class BackupResult(
    val error: Error? = null,
    val message: String = "",
    val createdAt: Long = 0,
    val profiles: List<String> = emptyList(),
    val ui: String = "",
) {
    enum class Error { WrongPassword, NotBackup, TooNew, Failed }

    fun toJson(): String = BackupJson.encodeToString(serializer(), this)

    companion object {
        fun fromJson(json: String): BackupResult = BackupJson.decodeFromString(serializer(), json)
    }
}
