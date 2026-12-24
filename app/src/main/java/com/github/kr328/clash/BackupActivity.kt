package com.github.kr328.clash

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.result.contract.ActivityResultContracts
import com.github.kr328.clash.design.BackupDesign
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.component.requestConfirm
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.service.backup.AutoBackupStatus
import com.github.kr328.clash.service.backup.BackupFile
import com.github.kr328.clash.service.backup.BackupResult
import com.github.kr328.clash.util.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.*

/** Saves subscriptions, exits, access control and settings to a file, and brings them back. */
class BackupActivity : BaseActivity<BackupDesign>() {
    override suspend fun main() {
        val design = BackupDesign(this)

        setContentDesign(design)

        design.showAuto()

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    // One may have been saved as the user left.
                    if (it == Event.ActivityStart) design.showAuto()
                }
                design.requests.onReceive {
                    try {
                        when (it) {
                            BackupDesign.Request.Export -> design.export()
                            BackupDesign.Request.Import -> design.import()
                            BackupDesign.Request.ToggleAuto -> design.toggleAuto()
                            BackupDesign.Request.ChooseFolder -> design.chooseFolder()
                            BackupDesign.Request.ChangePassword -> design.changePassword()
                            BackupDesign.Request.SaveNow -> design.saveNow()
                        }
                    } catch (e: Exception) {
                        design.showExceptionToast(e)
                    }
                }
            }
        }
    }

    private suspend fun BackupDesign.export() {
        val password = requestNewPassword() ?: return

        if (password.isEmpty() && !requestConfirm(
                getString(R.string.backup_export),
                getString(R.string.backup_no_password),
                getString(R.string.backup_no_password_yes)
            )
        ) return

        withTemporary { file ->
            withProfile { exportBackup(file.path, password, UiBackup.export(this@BackupActivity, uiStore)) }

            val date = SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(Date())
            val target = startActivityForResult(
                ActivityResultContracts.CreateDocument("application/octet-stream"),
                "clash-$date.backup"
            ) ?: return@withTemporary

            withContext(Dispatchers.IO) {
                (contentResolver.openOutputStream(target, "wt") ?: throw FileNotFoundException()).use { output ->
                    file.inputStream().use { it.copyTo(output) }
                }
            }

            showToast(R.string.backup_exported, ToastDuration.Long)
        }
    }

    private suspend fun BackupDesign.showAuto(
        status: AutoBackupStatus? = null,
    ) {
        val current = status ?: AutoBackupStatus.fromJson(withProfile { queryAutoBackup() })
        val saved = if (current.savedAt == 0L) {
            getString(R.string.auto_backup_never)
        } else {
            getString(R.string.format_auto_backup_saved, timeOf(current.savedAt))
        }

        patchAuto(
            folderName = if (current.enabled) nameOf(Uri.parse(current.folder)) else null,
            locked = current.locked,
            last = when (current.failure) {
                null -> saved
                AutoBackupStatus.Failure.NoAccess ->
                    getString(R.string.format_auto_backup_no_access, timeOf(current.failedAt)) + "\n" + saved
                AutoBackupStatus.Failure.Other ->
                    getString(R.string.format_auto_backup_error, timeOf(current.failedAt), current.message) + "\n" + saved
            }
        )
    }

    private suspend fun BackupDesign.toggleAuto() {
        val current = AutoBackupStatus.fromJson(withProfile { queryAutoBackup() })

        if (current.enabled) {
            if (!requestConfirm(
                    getString(R.string.auto_backup),
                    getString(R.string.auto_backup_stop),
                    getString(R.string.auto_backup_stop_yes)
                )
            ) return

            showAuto(AutoBackupStatus.fromJson(withProfile { setAutoBackup("", null) }))
            keepAccess(null)

            return
        }

        val folder = requestFolder() ?: return
        val password = requestAutoPasswordOrNone() ?: return

        setAuto(folder, password)
    }

    private suspend fun BackupDesign.chooseFolder() {
        setAuto(requestFolder() ?: return, null)
    }

    private suspend fun BackupDesign.changePassword() {
        val current = AutoBackupStatus.fromJson(withProfile { queryAutoBackup() })
        val password = requestAutoPasswordOrNone() ?: return

        setAuto(Uri.parse(current.folder), password)
    }

    private suspend fun requestFolder(): Uri? =
        startActivityForResult(ActivityResultContracts.OpenDocumentTree(), null)

    /** Null to give up, empty for none. */
    private suspend fun BackupDesign.requestAutoPasswordOrNone(): String? {
        val password = requestAutoPassword() ?: return null

        if (password.isEmpty() && !requestConfirm(
                getString(R.string.auto_backup),
                getString(R.string.backup_no_password),
                getString(R.string.backup_no_password_yes)
            )
        ) return null

        return password
    }

    private suspend fun BackupDesign.setAuto(folder: Uri, password: String?) {
        keepAccess(folder)

        withProfile { setAutoBackup(folder.toString(), password) }

        saveNow()
    }

    private suspend fun BackupDesign.saveNow() {
        val ui = UiBackup.export(this@BackupActivity, uiStore)
        val status = AutoBackupStatus.fromJson(withProfile { runAutoBackup(ui) })

        showAuto(status)
        showToast(
            if (status.failure == null) R.string.backup_exported else R.string.auto_backup_failed,
            ToastDuration.Long
        )
    }

    /** Has Android remember that the app may use [folder], and no other any more. */
    private fun keepAccess(folder: Uri?) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

        if (folder != null) contentResolver.takePersistableUriPermission(folder, flags)

        contentResolver.persistedUriPermissions
            .filter { it.uri != folder && it.uri.pathSegments.firstOrNull() == "tree" }
            .forEach { contentResolver.releasePersistableUriPermission(it.uri, flags) }
    }

    /** `primary:Documents/Clash` is the way Android's own storage names a folder. */
    private suspend fun nameOf(folder: Uri): String = withContext(Dispatchers.IO) {
        val id = DocumentsContract.getTreeDocumentId(folder)

        if (folder.authority == "com.android.externalstorage.documents") {
            return@withContext id.substringAfter(':').ifEmpty { id }
        }

        try {
            contentResolver.query(
                DocumentsContract.buildDocumentUriUsingTree(folder, id),
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null
            )?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (e: Exception) {
            null
        } ?: id
    }

    private fun timeOf(time: Long): String =
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(time))

    private suspend fun BackupDesign.import() {
        val source = startActivityForResult(ActivityResultContracts.OpenDocument(), arrayOf("*/*")) ?: return

        withTemporary { file ->
            withContext(Dispatchers.IO) { copy(source, file) }

            val locked = withContext(Dispatchers.IO) { BackupFile.isEncrypted(file) }
            var password = ""
            var found: BackupResult

            if (locked) password = requestPassword(wrong = false) ?: return@withTemporary

            while (true) {
                found = BackupResult.fromJson(withProfile { inspectBackup(file.path, password) })

                if (!locked || found.error != BackupResult.Error.WrongPassword) break

                password = requestPassword(wrong = true) ?: return@withTemporary
            }

            if (found.error != null) return@withTemporary showError(found)

            val confirmed = requestConfirm(
                getString(R.string.backup_import),
                getString(
                    R.string.format_backup_import,
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(found.createdAt)),
                    found.profiles.joinToString("\n") { "• $it" }.ifEmpty { "-" }
                ),
                getString(R.string.backup_import_yes)
            )

            if (!confirmed) return@withTemporary

            val result = BackupResult.fromJson(withProfile { importBackup(file.path, password) })

            if (result.error != null) return@withTemporary showError(result)

            UiBackup.import(this@BackupActivity, uiStore, result.ui)

            // The pages behind this one take over the restored look.
            ApplicationObserver.createdActivities.filter { it != this@BackupActivity }.forEach { it.recreate() }

            // Access control and the network settings count only when the VPN is set up.
            restartClashService()

            showToast(R.string.backup_imported, ToastDuration.Long)
        }
    }

    private suspend fun BackupDesign.showError(result: BackupResult) {
        showExceptionToast(
            when (result.error) {
                BackupResult.Error.WrongPassword -> getString(R.string.backup_password_wrong)
                BackupResult.Error.TooNew -> getString(R.string.backup_too_new)
                BackupResult.Error.Failed -> getString(R.string.format_backup_failed, result.message)
                else -> getString(R.string.backup_not_backup)
            }
        )
    }

    private fun copy(source: Uri, target: File) {
        (contentResolver.openInputStream(source) ?: throw FileNotFoundException()).use { input ->
            target.outputStream().use { input.copyTo(it) }
        }
    }

    /** The file may hold passwords in the open, so it never outlives its use. */
    private suspend fun withTemporary(block: suspend (File) -> Unit) {
        val file = cacheDir.resolve("backup-${UUID.randomUUID()}.tmp")

        try {
            block(file)
        } finally {
            withContext(Dispatchers.IO) { file.delete() }
        }
    }
}
