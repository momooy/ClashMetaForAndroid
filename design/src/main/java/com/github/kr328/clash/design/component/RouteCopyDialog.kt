package com.github.kr328.clash.design.component

import android.content.Context
import android.view.View
import android.widget.Button
import androidx.appcompat.app.AlertDialog
import com.github.kr328.clash.core.model.RouteTarget
import com.github.kr328.clash.core.model.RoutingCopy
import com.github.kr328.clash.core.model.RoutingPatch
import com.github.kr328.clash.core.model.RoutingSettings
import com.github.kr328.clash.core.model.RoutingState
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.databinding.DialogRouteCopyBinding
import com.github.kr328.clash.design.model.RouteChoice
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Shows what copying [from] into the profile [name] does there, and asks for an
 * exit in place of each one it lacks. Null when nothing is to be copied.
 */
suspend fun Context.requestRouteCopy(name: String, from: RoutingSettings, to: RoutingState): RoutingPatch? {
    val context = this

    return withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { ctx ->
            val binding = DialogRouteCopyBinding.inflate(context.layoutInflater, context.root, false)
            val copy = RoutingCopy(from, to)
            // A name with null follows the subscription there; one not in it is still to be chosen.
            val replacements = mutableMapOf<String, RouteTarget?>()

            val dialog = MaterialAlertDialogBuilder(context)
                .setTitle(context.getString(R.string.format_route_copy_title, name))
                .setView(binding.root)
                .setPositiveButton(R.string.route_copy_yes) { _, _ ->
                    if (!ctx.isCompleted) ctx.resume(copy.patch(binding.sitesView.isChecked, replacements))
                }
                .setNegativeButton(R.string.cancel) { _, _ -> }
                .setOnDismissListener { if (!ctx.isCompleted) ctx.resume(null) }
                .create()

            fun update() {
                val withSites = binding.sitesView.isChecked
                val missing = copy.missing(withSites)
                val patch = copy.patch(withSites, replacements)

                binding.summaryView.text = listOfNotNull(
                    context.getString(R.string.format_route_copy_apps, from.apps.size).takeIf { from.apps.isNotEmpty() },
                    context.getString(
                        R.string.format_route_copy_app_changes, to.settings.apps.size, copy.changedApps(patch)
                    ).takeIf { to.settings.apps.isNotEmpty() },
                    context.getString(
                        R.string.format_route_copy_site_changes, to.settings.sites.size, copy.changedSites(patch)
                    ).takeIf { withSites && to.settings.sites.isNotEmpty() },
                    context.getString(R.string.route_copy_damaged).takeIf { to.damaged },
                ).joinToString("\n")

                binding.missingView.visibility = if (missing.isEmpty()) View.GONE else View.VISIBLE
                binding.missingList.removeAllViews()

                missing.forEach { exit ->
                    val button = context.layoutInflater
                        .inflate(R.layout.item_route_replace, binding.missingList, false) as Button
                    val uses = listOfNotNull(
                        context.getString(R.string.format_route_copy_uses_apps, exit.apps).takeIf { exit.apps > 0 },
                        context.getString(R.string.format_route_copy_uses_sites, exit.sites).takeIf { exit.sites > 0 },
                    ).joinToString()
                    val chosen = when {
                        exit.name !in replacements -> context.getString(R.string.route_choose_exit)
                        else -> replacements[exit.name]?.label(context, to) ?: context.getString(R.string.route_follow)
                    }

                    button.text = context.getString(R.string.format_route_copy_replace, exit.name, uses, chosen)
                    button.setOnClickListener {
                        launch {
                            val current = when {
                                exit.name !in replacements -> null
                                else -> replacements[exit.name]?.let { RouteChoice.To(it) } ?: RouteChoice.Follow
                            }

                            when (val choice = context.requestRouteChoice(exit.name, to, current)) {
                                is RouteChoice.To -> replacements[exit.name] = choice.target
                                RouteChoice.Follow -> replacements[exit.name] = null
                                else -> return@launch
                            }

                            update()
                        }
                    }

                    binding.missingList.addView(button)
                }

                dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled =
                    missing.all { it.name in replacements } && (withSites || from.apps.isNotEmpty())
            }

            // A website rule wins over an app's, so without them apps would not go where they go now.
            binding.sitesView.isChecked = from.sites.isNotEmpty()
            binding.sitesView.visibility = if (from.sites.isEmpty()) View.GONE else View.VISIBLE
            binding.sitesView.text = context.getString(R.string.format_route_copy_sites, from.sites.size)
            binding.sitesView.setOnCheckedChangeListener { _, _ -> update() }

            dialog.setOnShowListener { update() }

            ctx.invokeOnCancellation { dialog.dismiss() }

            dialog.show()
        }
    }
}
