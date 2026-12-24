package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doOnTextChanged
import androidx.recyclerview.widget.ConcatAdapter
import com.github.kr328.clash.core.model.RouteTarget
import com.github.kr328.clash.core.model.RoutingState
import com.github.kr328.clash.core.model.SiteRoute
import com.github.kr328.clash.core.util.SiteRules
import com.github.kr328.clash.design.adapter.NoticeAdapter
import com.github.kr328.clash.design.adapter.SiteRouteAdapter
import com.github.kr328.clash.design.component.label
import com.github.kr328.clash.design.component.requestRouteChoice
import com.github.kr328.clash.design.databinding.DesignSiteRoutingBinding
import com.github.kr328.clash.design.databinding.DialogSiteRouteBinding
import com.github.kr328.clash.design.model.RouteChoice
import com.github.kr328.clash.design.util.*
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

class SiteRoutingDesign(context: Context) : Design<SiteRoutingDesign.Request>(context) {
    sealed class Request {
        object Add : Request()
        data class Edit(val route: SiteRoute) : Request()
        data class Switch(val route: SiteRoute, val enabled: Boolean) : Request()
        object OpenProxy : Request()
        object ShowOrder : Request()
    }

    sealed class EditResult {
        data class Save(val route: SiteRoute) : EditResult()
        object Delete : EditResult()
    }

    private val binding = DesignSiteRoutingBinding
        .inflate(context.layoutInflater, context.root, false)

    private val notices = NoticeAdapter(context)
    private val adapter = SiteRouteAdapter(
        context,
        clicked = {
            when (it) {
                is SiteRouteAdapter.Item.Site -> requests.trySend(Request.Edit(it.route))
                is SiteRouteAdapter.Item.Group -> requests.trySend(Request.OpenProxy)
                is SiteRouteAdapter.Item.Section -> Unit
            }
        },
        switched = { route, enabled -> requests.trySend(Request.Switch(route, enabled)) }
    )

    override val root: View
        get() = binding.root

    suspend fun patchState(state: RoutingState, notices: List<NoticeAdapter.Notice>) {
        val items = buildList {
            if (state.settings.sites.isEmpty()) {
                add(SiteRouteAdapter.Item.Section(context.getString(R.string.route_sites_empty)))
            } else {
                add(SiteRouteAdapter.Item.Section(context.getString(R.string.route_sites)))

                state.settings.sites.sortedBy { it.value }.forEach {
                    add(
                        SiteRouteAdapter.Item.Site(
                            it,
                            context.getString(R.string.format_route_site, typeName(it.type), it.target.label(context, state)),
                            state.isMissing(it.target)
                        )
                    )
                }
            }

            val groups = state.info.targets.filter { it.isGroup }

            if (groups.isNotEmpty()) {
                add(SiteRouteAdapter.Item.Section(context.getString(R.string.route_groups)))

                groups.forEach {
                    add(SiteRouteAdapter.Item.Group(it.name, context.getString(R.string.format_route_group_now, it.now.ifEmpty { "?" })))
                }
            }
        }

        withContext(Dispatchers.Main) {
            this@SiteRoutingDesign.notices.notices = notices
        }

        adapter.swapDataSet(adapter::items, items, false)
    }

    private fun typeName(type: SiteRoute.Type): String {
        return context.getString(
            when (type) {
                SiteRoute.Type.Suffix -> R.string.route_site_suffix
                SiteRoute.Type.Domain -> R.string.route_site_domain
                SiteRoute.Type.Cidr -> R.string.route_site_cidr
            }
        )
    }

    /** Asks for a website rule; null when nothing is to change. */
    suspend fun requestEdit(initial: SiteRoute?, state: RoutingState): EditResult? {
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { ctx ->
                val binding = DialogSiteRouteBinding.inflate(context.layoutInflater, context.root, false)
                var target: RouteTarget? = initial?.target

                val builder = MaterialAlertDialogBuilder(context)
                    .setTitle(if (initial == null) R.string.route_add_site else R.string.route_edit_site)
                    .setView(binding.root)
                    .setPositiveButton(R.string.ok, null)
                    .setNegativeButton(R.string.cancel) { _, _ -> }
                    .setOnDismissListener { if (!ctx.isCompleted) ctx.resume(null) }

                if (initial != null) {
                    builder.setNeutralButton(R.string.delete) { _, _ ->
                        if (!ctx.isCompleted) ctx.resume(EditResult.Delete)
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
                            target?.let(RouteChoice::To),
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
                                ctx.resume(EditResult.Save(SiteRoute(type(), value, to, initial?.enabled ?: true)))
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

    init {
        binding.self = this

        binding.activityBarLayout.applyFrom(context)

        binding.mainList.recyclerList.also {
            it.bindAppBarElevation(binding.activityBarLayout)
            it.applyLinearAdapter(context, ConcatAdapter(notices, adapter))
        }

        binding.addView.setOnClickListener { requests.trySend(Request.Add) }
        binding.helpView.setOnClickListener { requests.trySend(Request.ShowOrder) }
    }
}
