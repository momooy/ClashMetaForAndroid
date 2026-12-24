package com.github.kr328.clash.design.component

import android.content.Context
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doOnTextChanged
import com.github.kr328.clash.core.model.RouteTarget
import com.github.kr328.clash.core.model.RoutingState
import com.github.kr328.clash.core.model.SiteRoute
import com.github.kr328.clash.core.util.SiteRules
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.databinding.DialogSiteRouteBinding
import com.github.kr328.clash.design.model.RouteChoice
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.requestTextInput
import com.github.kr328.clash.design.util.root
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

sealed class SiteEditResult {
    data class Save(val route: SiteRoute) : SiteEditResult()
    object Delete : SiteEditResult()
}

/**
 * Asks for a website rule; null when nothing is to change. [initial] fills the
 * dialog in, and can be deleted when it is an [existing] rule. A new rule has no
 * exit until one is chosen.
 */
suspend fun Context.requestSiteRoute(initial: SiteRoute?, state: RoutingState, existing: Boolean): SiteEditResult? {
    val context = this

    return withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { ctx ->
            val binding = DialogSiteRouteBinding.inflate(context.layoutInflater, context.root, false)
            var target: RouteTarget? = initial?.target?.takeIf { existing }

            val builder = MaterialAlertDialogBuilder(context)
                .setTitle(if (existing) R.string.route_edit_site else R.string.route_add_site)
                .setView(binding.root)
                .setPositiveButton(R.string.ok, null)
                .setNegativeButton(R.string.cancel) { _, _ -> }
                .setOnDismissListener { if (!ctx.isCompleted) ctx.resume(null) }

            if (existing) {
                builder.setNeutralButton(R.string.delete) { _, _ ->
                    if (!ctx.isCompleted) ctx.resume(SiteEditResult.Delete)
                }
            }

            val dialog = builder.create()

            fun type() = when (binding.typeGroup.checkedRadioButtonId) {
                R.id.type_domain -> SiteRoute.Type.Domain
                R.id.type_cidr -> SiteRoute.Type.Cidr
                else -> SiteRoute.Type.Suffix
            }

            fun text() = binding.textField.text?.toString().orEmpty()

            fun update() {
                val value = SiteRules.normalize(type(), text())

                binding.textLayout.error = when {
                    text().isBlank() || value != null -> null
                    type() == SiteRoute.Type.Cidr -> context.getString(R.string.route_bad_cidr)
                    SiteRules.isAddress(text()) -> context.getString(R.string.route_is_address)
                    else -> context.getString(R.string.route_bad_domain)
                }
                binding.targetView.text = target?.let {
                    context.getString(R.string.format_route_exit, it.label(context, state))
                } ?: context.getString(R.string.route_choose_exit)

                dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = value != null && target != null
            }

            binding.typeGroup.check(
                when (initial?.type) {
                    SiteRoute.Type.Domain -> R.id.type_domain
                    SiteRoute.Type.Cidr -> R.id.type_cidr
                    else -> R.id.type_suffix
                }
            )
            binding.textField.setText(initial?.value.orEmpty())
            binding.textField.doOnTextChanged { _, _, _, _ -> update() }
            binding.typeGroup.setOnCheckedChangeListener { _, _ -> update() }
            binding.targetView.setOnClickListener {
                launch {
                    val choice = context.requestRouteChoice(
                        context.getString(R.string.route_choose_exit),
                        state,
                        target?.let { RouteChoice.To(it) },
                        directSummary = context.getString(R.string.route_direct_site_summary),
                        allowFollow = false,
                    )

                    if (choice is RouteChoice.To) {
                        withContext(Dispatchers.Main) {
                            target = choice.target

                            update()
                        }
                    }
                }
            }

            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val value = SiteRules.normalize(type(), text())
                    val to = target

                    if (value != null && to != null) {
                        if (!ctx.isCompleted) {
                            ctx.resume(SiteEditResult.Save(SiteRoute(type(), value, to, initial?.enabled ?: true)))
                        }

                        dialog.dismiss()
                    }
                }

                update()

                if (initial == null) binding.textField.requestTextInput()
            }

            ctx.invokeOnCancellation { dialog.dismiss() }

            dialog.show()
        }
    }
}
