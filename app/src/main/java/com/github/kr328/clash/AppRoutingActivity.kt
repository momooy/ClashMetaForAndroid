package com.github.kr328.clash

import com.github.kr328.clash.core.model.RouteTarget
import com.github.kr328.clash.core.model.RoutingState
import com.github.kr328.clash.design.AppRoutingDesign
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.adapter.NoticeAdapter
import com.github.kr328.clash.design.component.*
import com.github.kr328.clash.design.model.AppRouteItem
import com.github.kr328.clash.design.model.RouteStatus
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.service.model.AccessControl
import com.github.kr328.clash.util.*
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

class AppRoutingActivity : BaseActivity<AppRoutingDesign>() {
    /** Which apps the list shows. */
    private sealed class Filter {
        object All : Filter()
        object Changed : Filter()
        object Unset : Filter()
        object Bypassed : Filter()
        object Broken : Filter()
        data class To(val target: RouteTarget) : Filter()
    }

    private lateinit var editor: AppRouteEditor
    private var state = RoutingState()
    private var filter: Filter = Filter.All

    override suspend fun main() {
        editor = AppRouteEditor(this)
        editor.init()

        defer { editor.restartVpnIfNeeded() }

        val design = AppRoutingDesign(this, uiStore.accessControlSystemApp)

        setContentDesign(design)

        editor.loadApps()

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

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (design?.stopSelecting() == true) return

        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private suspend fun AppRoutingDesign.handle(request: AppRoutingDesign.Request) {
        when (request) {
            is AppRoutingDesign.Request.Choose -> {
                val message = editor.choose(request.packages, state) ?: return

                val before = shownPackages

                stopSelecting()
                reload()

                when {
                    message.isNotEmpty() -> showToast(message, ToastDuration.Long)
                    // Its row is gone now, which should not look like a mistake.
                    filter != Filter.All && request.packages.any { it in before && it !in shownPackages } ->
                        showToast(R.string.route_filter_left, ToastDuration.Long)
                }
            }
            is AppRoutingDesign.Request.ShowSystemApps -> {
                uiStore.accessControlSystemApp = request.show

                show()
            }
            AppRoutingDesign.Request.ChooseFilter -> chooseFilter()
            AppRoutingDesign.Request.ShowOrder -> showRouteOrder(state)
            AppRoutingDesign.Request.Copy -> copyToOther()
            AppRoutingDesign.Request.RestartVpn -> editor.restartVpnIfNeeded()
        }
    }

    /** Copies the active profile's settings into another one, which is not loaded now. */
    private suspend fun AppRoutingDesign.copyToOther() {
        if (state.profile.isEmpty()) {
            return showToast(R.string.route_no_profile, ToastDuration.Long)
        }
        if (state.settings.apps.isEmpty() && state.settings.sites.isEmpty()) {
            return showToast(R.string.route_copy_nothing, ToastDuration.Long)
        }

        val others = withProfile { queryAll() }.filter { it.imported && it.uuid.toString() != state.profile }

        if (others.isEmpty()) {
            return showToast(R.string.route_copy_no_other, ToastDuration.Long)
        }

        val other = requestProfileChoice(getString(R.string.route_copy_choose), others) ?: return
        val to = queryRoutingState(other)

        // Without its nodes there is no telling which exits would be refused there.
        if (to.error.isNotEmpty()) {
            return showToast(getString(R.string.format_route_copy_error, other.name, to.error), ToastDuration.Long)
        }

        val patch = requestRouteCopy(other.name, state.settings, to) ?: return

        patchRouting(to, patch)

        showToast(getString(R.string.format_route_copied, other.name), ToastDuration.Long)
    }

    private suspend fun AppRoutingDesign.chooseFilter() {
        val targets = state.settings.apps.values.map { it.target }.distinct().filterNot(state::isMissing)
        val options = listOf(
            Filter.All to getString(R.string.route_filter_all),
            Filter.Changed to getString(R.string.route_filter_changed),
            Filter.Unset to getString(R.string.route_filter_unset),
            Filter.Bypassed to getString(R.string.route_bypass),
            Filter.Broken to getString(R.string.route_filter_broken),
        ) + targets.map {
            Filter.To(it) to when (it.type) {
                RouteTarget.Type.Proxy -> it.name
                else -> it.label(this@AppRoutingActivity, state)
            }
        }
        val index = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Int?> { ctx ->
                MaterialAlertDialogBuilder(this@AppRoutingActivity)
                    .setTitle(R.string.route_filter)
                    .setItems(options.map { it.second }.toTypedArray()) { _, i -> if (!ctx.isCompleted) ctx.resume(i) }
                    .setOnDismissListener { if (!ctx.isCompleted) ctx.resume(null) }
                    .show()
            }
        } ?: return

        filter = options[index].first

        show(options[index].second)
    }

    private suspend fun AppRoutingDesign.reload() {
        state = queryRoutingState()

        show()
    }

    private var filterName: String = ""
    private var shownPackages: Set<String> = emptySet()

    private suspend fun AppRoutingDesign.show(name: String = filterName) {
        filterName = name

        val access = editor.accessControl()
        val all = withContext(Dispatchers.Default) {
            editor.installed.map { itemOf(it, access) }.sortedWith(
                compareBy<AppRouteItem> { it.status == RouteStatus.Follow }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.app.label }
            )
        }
        val system = editor.installed.filter { it.system }.map { it.info.packageName }.toSet()
        val listed = { item: AppRouteItem -> uiStore.accessControlSystemApp || item.packageName !in system }
        val shown = all.filter {
            when (val f = filter) {
                // A system app with a setting is always there to be seen.
                Filter.All -> listed(it) || it.target != null
                Filter.Unset -> listed(it) && it.status == RouteStatus.Follow
                Filter.Changed -> it.status != RouteStatus.Follow
                Filter.Bypassed -> it.bypassed
                Filter.Broken -> it.status == RouteStatus.Broken
                is Filter.To -> it.target == f.target && !it.bypassed
            }
        }

        shownPackages = shown.map { it.packageName }.toSet()

        patchItems(
            all,
            shown,
            if (filter == Filter.All) getString(R.string.app_routing) else getString(R.string.format_route_filtered, filterName)
        )
        patchNotices(routingNotices(state) + accessNotices(access))
    }

    private fun AppRoutingDesign.accessNotices(access: AccessControl): List<NoticeAdapter.Notice> {
        if (!editor.needsRestart(access)) return emptyList()

        return listOf(NoticeAdapter.Notice(getString(R.string.route_vpn_restart)) {
            requests.trySend(AppRoutingDesign.Request.RestartVpn)
        })
    }

    private fun itemOf(app: AppRouteEditor.InstalledApp, access: AccessControl): AppRouteItem {
        val name = app.info.packageName
        val target = state.settings.apps[name]?.target
        val bypassed = access.isBypassed(name)

        val (status, text) = when {
            bypassed && target != null ->
                RouteStatus.Bypassed to getString(R.string.format_route_bypassed_set, target.label(this, state))
            bypassed -> RouteStatus.Bypassed to getString(R.string.route_bypass)
            target == null -> RouteStatus.Follow to getString(R.string.route_follow)
            state.isMissing(target) -> RouteStatus.Broken to target.label(this, state)
            else -> RouteStatus.Set to target.label(this, state)
        }

        return AppRouteItem(app.info, target, bypassed, status, text)
    }

    /** Leaving for another app is leaving the page too, and Android may end it there without a word. */
    override fun onStop() {
        super.onStop()

        if (::editor.isInitialized) editor.leave()
    }
}
