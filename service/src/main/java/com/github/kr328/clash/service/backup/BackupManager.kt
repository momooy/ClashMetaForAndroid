package com.github.kr328.clash.service.backup

import android.content.Context
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.service.ProfileProcessor
import com.github.kr328.clash.service.ProfileReceiver
import com.github.kr328.clash.service.data.ImportedDao
import com.github.kr328.clash.service.data.PendingDao
import com.github.kr328.clash.service.data.Selection
import com.github.kr328.clash.service.data.SelectionDao
import com.github.kr328.clash.service.store.RoutingStore
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.importedDir
import com.github.kr328.clash.service.util.pendingDir
import com.github.kr328.clash.service.util.sendOverrideChanged
import java.io.File
import java.util.*

/**
 * Backs up what the user has set up and brings it back. Profiles that only the
 * phone has stay when a backup is restored; one that both have is replaced.
 *
 * Nothing of a backup's contents goes to the log: it holds subscriptions,
 * servers and passwords.
 */
class BackupManager(private val context: Context) {
    private val store = ServiceStore(context)

    suspend fun export(target: File, password: String, ui: String) = withWorkspace { root ->
        ProfileProcessor.exclusively {
            val profiles = ImportedDao().queryAllUUIDs().mapNotNull { uuid ->
                val imported = ImportedDao().queryByUUID(uuid) ?: return@mapNotNull null
                val files = context.importedDir.resolve(uuid.toString())

                if (!files.resolve(CONFIG).isFile) return@mapNotNull null

                files.copyRecursively(root.resolve(PROFILES).resolve(uuid.toString()))
                RoutingStore(context).export(uuid, root.resolve(ROUTING).resolve("$uuid.json"))

                BackupProfile.of(imported, SelectionDao().querySelections(uuid).associate { it.proxy to it.selected })
            }

            val data = BackupData(
                createdAt = System.currentTimeMillis(),
                profiles = profiles,
                activeProfile = store.activeProfile?.toString().orEmpty(),
                settings = BackupSettings.of(store),
                override = Clash.queryOverride(Clash.OverrideSlot.Persist),
                ui = ui,
            )

            root.resolve(DATA).writeText(BackupJson.encodeToString(BackupData.serializer(), data))
        }

        target.outputStream().buffered().use { BackupFile.pack(root, it, password) }
    }

    /** Says what is in a backup and changes nothing. */
    suspend fun inspect(source: File, password: String): BackupResult = read(source, password) { _, _ -> }

    suspend fun import(source: File, password: String): BackupResult = read(source, password, ::restore)

    private suspend fun read(
        source: File,
        password: String,
        block: suspend (File, BackupData) -> Unit
    ): BackupResult = withWorkspace { root ->
        try {
            BackupFile.unpack(source, root, password)

            val file = root.resolve(DATA)

            if (!file.isFile) throw BackupFile.NotBackupException()

            val data = try {
                BackupJson.decodeFromString(BackupData.serializer(), file.readText())
            } catch (e: IllegalArgumentException) {
                throw BackupFile.NotBackupException(e)
            }

            if (data.version > BackupData.VERSION) {
                return@withWorkspace BackupResult(BackupResult.Error.TooNew)
            }
            data.profiles.forEach {
                val uuid = try {
                    UUID.fromString(it.uuid).toString()
                } catch (e: IllegalArgumentException) {
                    throw BackupFile.NotBackupException(e)
                }

                if (uuid != it.uuid || !root.resolve(PROFILES).resolve(uuid).resolve(CONFIG).isFile) {
                    throw BackupFile.NotBackupException()
                }
            }

            block(root, data)

            BackupResult(createdAt = data.createdAt, profiles = data.profiles.map { it.name }, ui = data.ui)
        } catch (e: BackupFile.WrongPasswordException) {
            BackupResult(BackupResult.Error.WrongPassword)
        } catch (e: BackupFile.NotBackupException) {
            BackupResult(BackupResult.Error.NotBackup)
        } catch (e: Exception) {
            Log.w("Backup: ${e.javaClass.simpleName}")

            BackupResult(BackupResult.Error.Failed, e.message.orEmpty())
        }
    }

    private suspend fun restore(root: File, data: BackupData) {
        val profiles = data.profiles.map { it to it.toImported() }

        ProfileProcessor.exclusively {
            profiles.forEach { (backup, imported) ->
                val name = backup.uuid
                val target = context.importedDir.resolve(name)

                target.deleteRecursively()
                root.resolve(PROFILES).resolve(name).copyRecursively(target, overwrite = true)

                if (ImportedDao().exists(imported.uuid)) {
                    ImportedDao().update(imported)
                } else {
                    ImportedDao().insert(imported)
                }

                // An edit not saved yet would hide what was restored.
                PendingDao().remove(imported.uuid)
                context.pendingDir.resolve(name).deleteRecursively()

                val before = SelectionDao().querySelections(imported.uuid).map { it.proxy }

                SelectionDao().removeSelections(imported.uuid, before)
                backup.selections.forEach { (proxy, selected) ->
                    SelectionDao().setSelected(Selection(imported.uuid, proxy, selected))
                }

                RoutingStore(context).import(imported.uuid, root.resolve(ROUTING).resolve("$name.json"))
            }

            data.settings.applyTo(store)

            Clash.patchOverride(Clash.OverrideSlot.Persist, data.override)
        }

        profiles.forEach { (_, imported) -> ProfileReceiver.scheduleNext(context, imported) }

        context.sendOverrideChanged()

        // Loads the profile again too, when it was the active one already.
        profiles.firstOrNull { (backup, _) -> backup.uuid == data.activeProfile }?.also { (_, imported) ->
            ProfileProcessor.active(context, imported.uuid)
        }
    }

    private suspend fun <T> withWorkspace(block: suspend (File) -> T): T {
        val root = context.cacheDir.resolve("backup-${UUID.randomUUID()}")

        try {
            root.mkdirs()

            return block(root)
        } finally {
            root.deleteRecursively()
        }
    }

    companion object {
        private const val DATA = "backup.json"
        private const val PROFILES = "profiles"
        private const val ROUTING = "routing"
        private const val CONFIG = "config.yaml"
    }
}
