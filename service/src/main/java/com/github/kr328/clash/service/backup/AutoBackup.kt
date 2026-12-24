package com.github.kr328.clash.service.backup

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import com.github.kr328.clash.common.Global
import com.github.kr328.clash.common.log.Log
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.*

/** What the app shows of automatic backups. */
@Serializable
data class AutoBackupStatus(
    /** Empty when they are off. */
    val folder: String = "",
    val locked: Boolean = false,
    /** The last one that went well, 0 for none. */
    val savedAt: Long = 0,
    /** Set when the last one did not go well. */
    val failure: Failure? = null,
    val failedAt: Long = 0,
    val message: String = "",
) {
    /** [NoAccess]: the folder is gone, or Android no longer lets the app in. */
    enum class Failure { NoAccess, Other }

    val enabled: Boolean
        get() = folder.isNotEmpty()

    fun toJson(): String = BackupJson.encodeToString(serializer(), this)

    companion object {
        fun fromJson(json: String): AutoBackupStatus = BackupJson.decodeFromString(serializer(), json)
    }
}

/**
 * Saves a backup to a folder of the user's when something has changed.
 *
 * Its own settings are not in the backup, nor in Android's: another phone has no
 * right to the folder. The password is not kept, only a key made of it.
 */
class AutoBackup(private val context: Context) {
    @Serializable
    private data class State(
        val status: AutoBackupStatus = AutoBackupStatus(),
        val secret: String = "",
        val salt: String = "",
        val rounds: Int = 0,
        /** What the last backup had in it. */
        val fingerprint: String = "",
        /** The files made here that are still there, the oldest first. */
        val files: List<String> = emptyList(),
    ) {
        val key: BackupFile.Key?
            get() = if (secret.isEmpty()) null else BackupFile.Key(bytes(secret), bytes(salt), rounds)

        fun with(key: BackupFile.Key?) = copy(
            status = status.copy(locked = key != null),
            secret = key?.secret?.let(::text).orEmpty(),
            salt = key?.salt?.let(::text).orEmpty(),
            rounds = key?.rounds ?: 0,
        )
    }

    suspend fun status(): AutoBackupStatus = lock.withLock { load().status }

    suspend fun set(folder: String, password: String?): AutoBackupStatus = lock.withLock {
        if (folder.isEmpty()) {
            fileOf(context).delete()

            return@withLock AutoBackupStatus()
        }

        var state = load()

        if (folder != state.status.folder) {
            // The files in the other folder are the user's from now on.
            state = State(AutoBackupStatus(folder)).with(state.key)
        }
        if (password != null) {
            state = state.with(password.takeIf { it.isNotEmpty() }?.let(BackupFile.Key::of)).copy(fingerprint = "")
        }

        save(state)

        state.status
    }

    /** Saves a backup if anything has changed since the last one, or [always]. */
    suspend fun run(ui: String, always: Boolean = false): AutoBackupStatus = lock.withLock {
        val state = load()

        if (!state.status.enabled) return@withLock state.status

        var storing = false
        val next = try {
            val manager = BackupManager(context)
            val fingerprint = manager.fingerprint(ui)

            if (!always && fingerprint == state.fingerprint) return@withLock state.status

            val temporary = context.cacheDir.resolve("backup-${UUID.randomUUID()}.tmp")
            val document = try {
                manager.export(temporary, state.key, ui)

                storing = true
                store(temporary, Uri.parse(state.status.folder))
            } finally {
                temporary.delete()
            }

            state.copy(
                status = state.status.copy(
                    savedAt = System.currentTimeMillis(), failure = null, failedAt = 0, message = ""
                ),
                fingerprint = fingerprint,
                files = prune(state.files + document.toString()),
            )
        } catch (e: Exception) {
            // Not the message: it can name the folder, but never what is in a backup.
            Log.w("Automatic backup: ${e.javaClass.simpleName}")

            state.copy(
                status = state.status.copy(
                    failure = when {
                        storing && (e is SecurityException || e is FileNotFoundException || e is IllegalArgumentException) ->
                            AutoBackupStatus.Failure.NoAccess
                        else -> AutoBackupStatus.Failure.Other
                    },
                    failedAt = System.currentTimeMillis(),
                    message = e.message.orEmpty(),
                )
            )
        }

        save(next)

        next.status
    }

    /** Copies [file] into the folder, and reads it back: a backup that is not whole is worse than none. */
    private fun store(file: File, folder: Uri): Uri {
        val resolver = context.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
        val name = "clash-auto-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())}.backup"
        val document = DocumentsContract.createDocument(resolver, parent, "application/octet-stream", name)
            ?: throw FileNotFoundException("No document")

        try {
            (resolver.openOutputStream(document, "wt") ?: throw IOException("Not writable")).use { output ->
                file.inputStream().use { it.copyTo(output) }
            }

            val same = (resolver.openInputStream(document) ?: throw IOException("Not readable")).use {
                it.readBytes().contentEquals(file.readBytes())
            }

            if (!same) throw IOException("Not written completely")
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, document) }

            throw e
        }

        return document
    }

    /** Deletes the oldest of its own files, and never one it did not make. */
    private fun prune(files: List<String>): List<String> {
        val surplus = files.dropLast(KEEP)

        return surplus.filter {
            try {
                !DocumentsContract.deleteDocument(context.contentResolver, Uri.parse(it))
            } catch (e: Exception) {
                // Mostly because the user has deleted or moved it.
                false
            }
        } + files.takeLast(KEEP)
    }

    private fun load(): State {
        val file = fileOf(context)

        if (!file.exists()) return State()

        return try {
            BackupJson.decodeFromString(State.serializer(), file.readText())
        } catch (e: IllegalArgumentException) {
            Log.w("The settings of automatic backups are damaged")

            State()
        }
    }

    private fun save(state: State) {
        val temporary = File(context.noBackupFilesDir, "$FILE.tmp")

        temporary.outputStream().use {
            it.write(BackupJson.encodeToString(State.serializer(), state).toByteArray())
            it.fd.sync()
        }

        if (!temporary.renameTo(fileOf(context))) throw IOException("Unable to save the settings of automatic backups")
    }

    companion object {
        const val KEEP = 10
        const val EXTRA_UI = "ui"

        private const val FILE = "auto-backup.json"
        private val lock = Mutex()

        private fun fileOf(context: Context) = File(context.noBackupFilesDir, FILE)

        private fun text(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
        private fun bytes(text: String) = Base64.decode(text, Base64.NO_WRAP)

        /** For the app's process, when the user leaves: has the background process see to it. */
        fun request(context: Context, ui: () -> String) {
            if (!fileOf(context).exists()) return

            context.sendBroadcast(Intent(context, AutoBackupReceiver::class.java).putExtra(EXTRA_UI, ui()))
        }
    }
}

class AutoBackupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ui = intent.getStringExtra(AutoBackup.EXTRA_UI) ?: return
        val result = goAsync()

        Global.launch {
            val job = Global.launch { AutoBackup(context.applicationContext).run(ui) }

            // Android would take a longer one for a hang, and end the VPN with the process.
            withTimeoutOrNull(8_000) { job.join() }

            result.finish()
        }
    }
}
