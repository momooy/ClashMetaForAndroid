package com.github.kr328.clash

import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import com.github.kr328.clash.design.BackupDesign
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.component.requestConfirm
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.showExceptionToast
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

        while (isActive) {
            select<Unit> {
                events.onReceive { }
                design.requests.onReceive {
                    try {
                        when (it) {
                            BackupDesign.Request.Export -> design.export()
                            BackupDesign.Request.Import -> design.import()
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
