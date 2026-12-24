package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import androidx.recyclerview.widget.ConcatAdapter
import com.github.kr328.clash.core.model.RoutingState
import com.github.kr328.clash.core.model.SiteRoute
import com.github.kr328.clash.design.adapter.NoticeAdapter
import com.github.kr328.clash.design.adapter.SiteRouteAdapter
import com.github.kr328.clash.design.component.SiteEditResult
import com.github.kr328.clash.design.component.label
import com.github.kr328.clash.design.component.requestSiteRoute
import com.github.kr328.clash.design.databinding.DesignSiteRoutingBinding
import com.github.kr328.clash.design.util.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class SiteRoutingDesign(context: Context) : Design<SiteRoutingDesign.Request>(context) {
    sealed class Request {
        object Add : Request()
        data class Edit(val route: SiteRoute) : Request()
        data class Switch(val route: SiteRoute, val enabled: Boolean) : Request()
        object OpenProxy : Request()
        object ShowOrder : Request()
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

    suspend fun requestEdit(initial: SiteRoute?, state: RoutingState): SiteEditResult? {
        return context.requestSiteRoute(initial, state, existing = initial != null)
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
