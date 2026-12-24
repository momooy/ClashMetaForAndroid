package com.github.kr328.clash.service.store

import android.content.Context
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.model.RoutingJson
import com.github.kr328.clash.core.model.RoutingPatch
import com.github.kr328.clash.core.model.RoutingSettings
import com.github.kr328.clash.core.model.patched
import com.github.kr328.clash.service.util.routingDir
import java.io.File
import java.io.IOException
import java.util.*

/**
 * The per-app and per-site exits of each profile, in `routing/<uuid>.json`. They
 * are kept outside the profile's own directory, which every update replaces.
 *
 * Only the background process uses this, so one lock is enough.
 */
class RoutingStore(private val directory: File, private val ownPackage: String) {
    constructor(context: Context) : this(context.routingDir, context.packageName)

    data class Loaded(val settings: RoutingSettings, val damaged: Boolean)

    /** A file that cannot be read is put aside, so that the profile can be loaded again. */
    fun load(uuid: UUID): Loaded = synchronized(lock) {
        val file = fileOf(uuid)

        if (!file.exists()) return Loaded(RoutingSettings(), false)

        try {
            val settings = RoutingJson.decodeFromString(RoutingSettings.serializer(), file.readText())

            require(settings.version <= RoutingSettings.VERSION) { "Version ${settings.version}" }

            Loaded(settings, false)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            Log.w("Routing settings of $uuid are damaged", e)

            file.renameTo(File(directory, "$uuid.damaged"))

            Loaded(RoutingSettings(), true)
        }
    }

    fun patch(uuid: UUID, patch: RoutingPatch): RoutingSettings = synchronized(lock) {
        load(uuid).settings.patched(patch, ownPackage).also { save(uuid, it) }
    }

    fun copy(from: UUID, to: UUID): Unit = synchronized(lock) {
        val settings = load(from).settings

        if (settings.apps.isNotEmpty() || settings.sites.isNotEmpty()) save(to, settings)
    }

    fun delete(uuid: UUID): Unit = synchronized(lock) {
        fileOf(uuid).delete()
        File(directory, "$uuid.damaged").delete()
    }

    /** Writes the settings to [target], or nothing when there are none. */
    fun export(uuid: UUID, target: File): Unit = synchronized(lock) {
        val settings = load(uuid).settings

        if (settings.apps.isEmpty() && settings.sites.isEmpty()) return

        target.parentFile?.mkdirs()
        target.writeText(RoutingJson.encodeToString(RoutingSettings.serializer(), settings))
    }

    /** Takes over the settings in [source] as a whole; without that file there are none after this. */
    fun import(uuid: UUID, source: File): Unit = synchronized(lock) {
        delete(uuid)

        if (!source.isFile) return

        val settings = RoutingJson.decodeFromString(RoutingSettings.serializer(), source.readText())

        require(settings.version <= RoutingSettings.VERSION) { "Version ${settings.version}" }

        // Checks every setting, as if the user had just made it.
        save(uuid, RoutingSettings().patched(RoutingPatch(apps = settings.apps, putSites = settings.sites), ownPackage))
    }

    private fun save(uuid: UUID, settings: RoutingSettings) {
        directory.mkdirs()

        // The core may be reading: it gets the old file or the new one, whole.
        val temporary = File(directory, "$uuid.tmp")

        temporary.outputStream().use {
            it.write(RoutingJson.encodeToString(RoutingSettings.serializer(), settings).toByteArray())
            it.fd.sync()
        }

        if (!temporary.renameTo(fileOf(uuid))) {
            temporary.delete()

            throw IOException("Unable to save routing settings")
        }
    }

    private fun fileOf(uuid: UUID) = File(directory, "$uuid.json")

    companion object {
        private val lock = Any()
    }
}
