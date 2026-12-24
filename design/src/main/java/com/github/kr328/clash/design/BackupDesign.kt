package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doOnTextChanged
import com.github.kr328.clash.design.databinding.DesignSettingsCommonBinding
import com.github.kr328.clash.design.databinding.DialogBackupPasswordBinding
import com.github.kr328.clash.design.preference.ClickablePreference
import com.github.kr328.clash.design.preference.category
import com.github.kr328.clash.design.preference.clickable
import com.github.kr328.clash.design.preference.preferenceScreen
import com.github.kr328.clash.design.preference.tips
import com.github.kr328.clash.design.util.*
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

class BackupDesign(context: Context) : Design<BackupDesign.Request>(context) {
    enum class Request { Export, Import, ToggleAuto, ChooseFolder, ChangePassword, SaveNow }

    private lateinit var auto: ClickablePreference
    private lateinit var folder: ClickablePreference
    private lateinit var password: ClickablePreference
    private lateinit var saveNow: ClickablePreference

    private val binding = DesignSettingsCommonBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    /** A new password, asked for twice; empty for a backup anyone can read, null to give up. */
    suspend fun requestNewPassword(): String? = requestPassword(
        context.getString(R.string.backup_export),
        context.getString(R.string.backup_password_text),
        repeat = true,
    )

    /** The same for automatic backups. */
    suspend fun requestAutoPassword(): String? = requestPassword(
        context.getString(R.string.auto_backup),
        context.getString(R.string.auto_backup_password_text),
        repeat = true,
    )

    /** [folderName] is null while automatic backups are off. */
    suspend fun patchAuto(folderName: String?, locked: Boolean, last: String) {
        withContext(Dispatchers.Main) {
            auto.summary = context.getString(
                if (folderName == null) R.string.auto_backup_off else R.string.auto_backup_on
            )
            folder.summary = folderName
            password.summary = context.getString(
                if (locked) R.string.auto_backup_locked else R.string.auto_backup_not_locked
            )
            saveNow.summary = last

            listOf(folder, password, saveNow).forEach {
                it.view.visibility = if (folderName == null) View.GONE else View.VISIBLE
            }
        }
    }

    suspend fun requestPassword(wrong: Boolean): String? = requestPassword(
        context.getString(R.string.backup_import),
        context.getString(if (wrong) R.string.backup_password_wrong else R.string.backup_password_needed),
        repeat = false,
    )

    private suspend fun requestPassword(title: String, text: String, repeat: Boolean): String? =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { ctx ->
                val binding = DialogBackupPasswordBinding.inflate(context.layoutInflater, context.root, false)

                binding.textView.text = text
                binding.repeatLayout.visibility = if (repeat) View.VISIBLE else View.GONE

                fun password() = binding.passwordField.text?.toString().orEmpty()
                fun same() = !repeat || password() == binding.repeatField.text?.toString().orEmpty()

                val dialog = MaterialAlertDialogBuilder(context)
                    .setTitle(title)
                    .setView(binding.root)
                    .setPositiveButton(R.string.ok) { _, _ -> if (!ctx.isCompleted) ctx.resume(password()) }
                    .setNegativeButton(R.string.cancel) { _, _ -> }
                    .setOnDismissListener { if (!ctx.isCompleted) ctx.resume(null) }
                    .create()

                fun update() {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled =
                        same() && (repeat || password().isNotEmpty())
                    binding.repeatLayout.error =
                        if (same() || binding.repeatField.text.isNullOrEmpty()) null
                        else context.getString(R.string.backup_password_differs)
                }

                binding.passwordField.doOnTextChanged { _, _, _, _ -> update() }
                binding.repeatField.doOnTextChanged { _, _, _, _ -> update() }

                // A tap beside it would lose what was typed.
                dialog.setCanceledOnTouchOutside(false)
                dialog.setOnShowListener { update() }
                ctx.invokeOnCancellation { dialog.dismiss() }
                dialog.show()
            }
        }

    init {
        binding.surface = surface

        binding.activityBarLayout.applyFrom(context)

        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        binding.content.addView(preferenceScreen(context) {
            tips(R.string.backup_text)

            clickable(
                title = R.string.backup_export,
                icon = R.drawable.ic_baseline_save,
                summary = R.string.backup_export_summary,
            ) {
                clicked { requests.trySend(Request.Export) }
            }

            clickable(
                title = R.string.backup_import,
                icon = R.drawable.ic_baseline_restore,
                summary = R.string.backup_import_summary,
            ) {
                clicked { requests.trySend(Request.Import) }
            }

            category(R.string.auto_backup)

            auto = clickable(title = R.string.auto_backup, icon = R.drawable.ic_baseline_sync) {
                clicked { requests.trySend(Request.ToggleAuto) }
            }

            folder = clickable(title = R.string.auto_backup_folder, icon = R.drawable.ic_outline_folder) {
                clicked { requests.trySend(Request.ChooseFolder) }
            }

            password = clickable(title = R.string.backup_password, icon = R.drawable.ic_baseline_key) {
                clicked { requests.trySend(Request.ChangePassword) }
            }

            saveNow = clickable(title = R.string.auto_backup_now, icon = R.drawable.ic_baseline_save) {
                clicked { requests.trySend(Request.SaveNow) }
            }

            listOf(folder, password, saveNow).forEach { it.view.visibility = View.GONE }
        }.root)
    }
}
