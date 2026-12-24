package com.github.kr328.clash

import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.core.model.RoutingPatch
import com.github.kr328.clash.core.model.RoutingState
import com.github.kr328.clash.core.model.SiteRoute
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.SiteRoutingDesign
import com.github.kr328.clash.design.component.SiteEditResult
import com.github.kr328.clash.design.component.showRouteOrder
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.util.patchRouting
import com.github.kr328.clash.util.queryRoutingState
import com.github.kr328.clash.util.routingNotices
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select

class SiteRoutingActivity : BaseActivity<SiteRoutingDesign>() {
    private var state = RoutingState()

    override suspend fun main() {
        val design = SiteRoutingDesign(this)

        setContentDesign(design)

        design.reload()

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart, Event.ProfileLoaded, Event.ProfileChanged,
                        Event.ClashStart, Event.ClashStop, Event.ServiceRecreated -> design.reload()
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    try {
                        design.handle(it)
                    } catch (e: Exception) {
                        design.showExceptionToast(e)
                        design.reload()
                    }
                }
            }
        }
    }

    private suspend fun SiteRoutingDesign.reload() {
        state = queryRoutingState()

        patchState(state, routingNotices(state))
    }

    private suspend fun SiteRoutingDesign.handle(request: SiteRoutingDesign.Request) {
        when (request) {
            SiteRoutingDesign.Request.Add -> edit(null)
            is SiteRoutingDesign.Request.Edit -> edit(request.route)
            is SiteRoutingDesign.Request.Switch -> {
                patchRouting(state, RoutingPatch(putSites = listOf(request.route.copy(enabled = request.enabled))))

                reload()
            }
            SiteRoutingDesign.Request.OpenProxy -> {
                if (clashRunning) {
                    startActivity(ProxyActivity::class.intent)
                } else {
                    showToast(R.string.route_start_to_select, ToastDuration.Long)
                }
            }
            SiteRoutingDesign.Request.ShowOrder -> showRouteOrder(state)
        }
    }

    private suspend fun SiteRoutingDesign.edit(initial: SiteRoute?) {
        if (state.profile.isEmpty()) {
            return showToast(R.string.route_no_profile, ToastDuration.Long)
        }

        val removed = listOfNotNull(initial)

        when (val result = requestEdit(initial, state)) {
            is SiteEditResult.Save ->
                patchRouting(state, RoutingPatch(removeSites = removed, putSites = listOf(result.route)))
            SiteEditResult.Delete ->
                patchRouting(state, RoutingPatch(removeSites = removed))
            null -> return
        }

        reload()
    }
}
