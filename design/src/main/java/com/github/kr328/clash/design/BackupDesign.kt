package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doOnTextChanged
import com.github.kr328.clash.design.databinding.DesignSettingsCommonBinding
import com.github.kr328.clash.design.databinding.DialogBackupPasswordBinding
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
    enum class Request { Export, Import }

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
        }.root)
    }
}
