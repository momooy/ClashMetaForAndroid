package com.github.kr328.clash.design

import android.content.Context
import android.text.InputType
import android.view.View
import com.github.kr328.clash.design.databinding.AdapterUsageBinding
import com.github.kr328.clash.design.databinding.DesignSettingsCommonBinding
import com.github.kr328.clash.design.databinding.DialogTextFieldBinding
import com.github.kr328.clash.design.dialog.requestModelTextInput
import com.github.kr328.clash.design.model.UsageItem
import com.github.kr328.clash.design.preference.*
import com.github.kr328.clash.design.util.*
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** The traffic of the user's servers, as their own Komari counts it. */
class ServerTrafficDesign(context: Context) : Design<ServerTrafficDesign.Request>(context) {
    sealed class Request {
        object Refresh : Request()
        object ChangeAddress : Request()
        object ChangeKey : Request()
        object ChangeThreshold : Request()
        object Forget : Request()
        data class Open(val id: String) : Request()
    }

    /** What stands on the page; null leaves a line out. */
    data class Page(
        val servers: List<UsageItem.Row>,
        /** When it was last looked at, or what went wrong then. */
        val status: String,
        val warning: String?,
        val address: String?,
        val key: String,
        val threshold: String,
    )

    private lateinit var servers: PreferenceScreen
    private lateinit var warning: TipsPreference
    private lateinit var refresh: ClickablePreference
    private lateinit var address: ClickablePreference
    private lateinit var key: ClickablePreference
    private lateinit var threshold: ClickablePreference
    private lateinit var forget: ClickablePreference

    private val binding = DesignSettingsCommonBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    suspend fun patch(page: Page) = withContext(Dispatchers.Main) {
        servers.root.removeAllViews()
        page.servers.forEach { row ->
            val view = AdapterUsageBinding.inflate(context.layoutInflater, servers.root, false)

            view.item = row
            view.root.setOnClickListener { requests.trySend(Request.Open(row.key)) }
            view.executePendingBindings()
            servers.root.addView(view.root)
        }

        warning.text = page.warning
        refresh.summary = page.status
        address.summary = page.address ?: context.getString(R.string.komari_address_none)
        key.summary = page.key
        threshold.summary = page.threshold

        warning.view.visibility = if (page.warning == null) View.GONE else View.VISIBLE
        listOf(refresh, key, threshold, forget).forEach {
            it.view.visibility = if (page.address == null) View.GONE else View.VISIBLE
        }
    }

    suspend fun showLooking() = withContext(Dispatchers.Main) {
        refresh.summary = context.getString(R.string.komari_looking)
    }

    /** Null to give up. */
    suspend fun requestAddress(now: String, valid: Validator): String? = requestText(
        context.getString(R.string.komari_address),
        context.getString(R.string.komari_address_text),
        now, InputType.TYPE_TEXT_VARIATION_URI, valid,
    )

    /** The key is never shown again, so the field begins empty. */
    suspend fun requestKey(): String? = requestText(
        context.getString(R.string.komari_key),
        context.getString(R.string.komari_key_text),
        "", InputType.TYPE_TEXT_VARIATION_PASSWORD, ValidatorAcceptAll,
    )

    suspend fun requestThreshold(now: Int): Int? = requestText(
        context.getString(R.string.server_traffic_threshold),
        context.getString(R.string.server_traffic_threshold_text),
        now.toString(), null,
    ) { it.trim().toIntOrNull() in 1..100 }?.trim()?.toInt()

    /** In GB, empty for Komari's own. */
    suspend fun requestLimit(name: String, now: String): String? = requestText(
        context.getString(R.string.format_server_traffic_limit, name),
        context.getString(R.string.server_traffic_limit_text),
        now, null,
    ) { text -> text.isBlank() || text.trim().toDoubleOrNull()?.let { it > 0 && it < 1e9 } == true }

    suspend fun requestChoice(title: String, names: List<String>, now: Int): Int? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { ctx ->
            val dialog = MaterialAlertDialogBuilder(context)
                .setTitle(title)
                .setSingleChoiceItems(names.toTypedArray(), now) { dialog, index ->
                    if (!ctx.isCompleted) ctx.resume(index)
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel) { _, _ -> }
                .setOnDismissListener { if (!ctx.isCompleted) ctx.resume(null) }
                .create()

            ctx.invokeOnCancellation { dialog.dismiss() }
            dialog.show()
        }
    }

    /** [variation] of the text, or null for a number. */
    private suspend fun requestText(
        title: String,
        text: String,
        now: String,
        variation: Int?,
        valid: Validator,
    ): String? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { ctx ->
            val field = DialogTextFieldBinding.inflate(context.layoutInflater, context.root, false)

            field.textField.inputType = if (variation == null) {
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            } else {
                InputType.TYPE_CLASS_TEXT or variation
            }
            if (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD) {
                field.textLayout.endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            }
            field.textField.setText(now)

            val dialog = MaterialAlertDialogBuilder(context)
                .setTitle(title)
                .setMessage(text)
                .setView(field.root)
                .setPositiveButton(R.string.ok, null)
                .setNegativeButton(R.string.cancel) { _, _ -> }
                .setOnDismissListener { if (!ctx.isCompleted) ctx.resume(null) }
                .create()

            // A tap beside it would lose what was typed.
            dialog.setCanceledOnTouchOutside(false)
            dialog.setOnShowListener {
                dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val typed = field.textField.text?.toString().orEmpty()

                    if (valid(typed)) {
                        if (!ctx.isCompleted) ctx.resume(typed)
                        dialog.dismiss()
                    } else {
                        field.textLayout.error = context.getString(R.string.not_like_that)
                    }
                }
                field.textField.requestTextInput()
            }
            ctx.invokeOnCancellation { dialog.dismiss() }
            dialog.show()
        }
    }

    init {
        binding.surface = surface

        binding.activityBarLayout.applyFrom(context)

        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        binding.content.addView(preferenceScreen(context) {
            warning = tips(R.string.server_traffic_summary) { view.visibility = View.GONE }

            servers = preferenceScreen(context) {}
            root.addView(servers.root)

            refresh = clickable(title = R.string.komari_refresh, icon = R.drawable.ic_baseline_sync) {
                clicked { requests.trySend(Request.Refresh) }
            }

            threshold = clickable(title = R.string.server_traffic_threshold, icon = R.drawable.ic_baseline_bar_chart) {
                clicked { requests.trySend(Request.ChangeThreshold) }
            }

            category(R.string.komari)

            address = clickable(title = R.string.komari_address, icon = R.drawable.ic_baseline_dns) {
                clicked { requests.trySend(Request.ChangeAddress) }
            }

            key = clickable(title = R.string.komari_key, icon = R.drawable.ic_baseline_key) {
                clicked { requests.trySend(Request.ChangeKey) }
            }

            forget = clickable(
                title = R.string.komari_forget,
                icon = R.drawable.ic_outline_delete,
                summary = R.string.komari_forget_summary
            ) {
                clicked { requests.trySend(Request.Forget) }
            }

            tips(R.string.komari_text)

            listOf(refresh, key, threshold, forget).forEach { it.view.visibility = View.GONE }
        }.root)
    }
}
