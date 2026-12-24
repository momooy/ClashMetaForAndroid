package com.github.kr328.clash

import com.github.kr328.clash.common.Global
import com.github.kr328.clash.core.model.AppRoute
import com.github.kr328.clash.core.model.RouteTarget
import com.github.kr328.clash.core.model.RoutingPatch
import com.github.kr328.clash.core.model.RoutingState
import com.github.kr328.clash.design.AppRoutingDesign
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.adapter.NoticeAdapter
import com.github.kr328.clash.design.component.*
import com.github.kr328.clash.design.model.AppInfo
import com.github.kr328.clash.design.model.AppRouteItem
import com.github.kr328.clash.design.model.RouteChoice
import com.github.kr328.clash.design.model.RouteStatus
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.design.util.toAppInfo
import com.github.kr328.clash.service.model.AccessControl
import com.github.kr328.clash.service.model.AccessControlMode
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.util.*
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class AppRoutingActivity : BaseActivity<AppRoutingDesign>() {
    private class InstalledApp(val info: AppInfo, val system: Boolean, val sharedUid: String)

    /** Which apps the list shows. */
    private sealed class Filter {
        object All : Filter()
        object Changed : Filter()
        object Bypassed : Filter()
        object Broken : Filter()
        data class To(val target: RouteTarget) : Filter()
    }

    private lateinit var service: ServiceStore
    private var state = RoutingState()
    private var installed: List<InstalledApp> = emptyList()
    private var filter: Filter = Filter.All

    /** What the running VPN was started with. */
    private lateinit var applied: AccessControl

    override suspend fun main() {
        service = ServiceStore(this)
        applied = withContext(Dispatchers.IO) { service.accessControl }

        defer { restartVpnIfNeeded() }

        val design = AppRoutingDesign(this, uiStore.accessControlSystemApp)

        setContentDesign(design)

        installed = withContext(Dispatchers.IO) { loadApps() }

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
            is AppRoutingDesign.Request.Choose -> choose(request.packages)
            is AppRoutingDesign.Request.ShowSystemApps -> {
                uiStore.accessControlSystemApp = request.show

                show()
            }
            AppRoutingDesign.Request.ChooseFilter -> chooseFilter()
            AppRoutingDesign.Request.ShowOrder -> showRouteOrder(state)
            AppRoutingDesign.Request.RestartVpn -> restartVpnIfNeeded()
        }
    }

    private suspend fun AppRoutingDesign.choose(chosen: Set<String>) {
        if (state.profile.isEmpty()) {
            return showToast(R.string.route_no_profile, ToastDuration.Long)
        }

        // Android tells the core only the uid behind a connection, so apps that
        // share one can only be sent to the same place.
        val apps = chosen + installed.filter { it.sharedUid.isNotEmpty() }
            .groupBy { it.sharedUid }.values
            .filter { group -> group.any { it.info.packageName in chosen } }
            .flatMap { group -> group.map { it.info.packageName } }
        val access = withContext(Dispatchers.IO) { service.accessControl }

        val title = if (chosen.size == 1) labelOf(chosen.single()) else getString(R.string.format_route_selected, chosen.size)
        val current = apps.map { currentOf(it, access) }.distinct().singleOrNull()
        val choice = requestRouteChoice(
            title,
            state,
            current,
            bypassSummary = getString(
                when (access.mode) {
                    AccessControlMode.AcceptAll -> R.string.route_bypass_summary_all
                    AccessControlMode.DenySelected -> R.string.route_bypass_summary_deny
                    AccessControlMode.AcceptSelected -> R.string.route_bypass_summary_accept
                }
            ),
        ) ?: return

        val nextAccess = if (choice is RouteChoice.Bypass) {
            if (access.bypassChangesMode && !confirmMode(access, apps)) return

            access.bypass(apps)
        } else {
            access.capture(apps)
        }

        if (nextAccess != access) {
            withContext(Dispatchers.IO) { service.accessControl = nextAccess }
        }

        val route = (choice as? RouteChoice.To)?.target
        val shared = installed.associate { it.info.packageName to it.sharedUid }

        patchRouting(state, RoutingPatch(apps = apps.associateWith { name ->
            route?.let { AppRoute(it, shared[name].orEmpty()) }
        }))

        stopSelecting()
        reload()

        val others = apps - chosen

        if (others.isNotEmpty()) {
            showToast(
                getString(R.string.format_route_shared_uid, others.joinToString { labelOf(it) }),
                ToastDuration.Long
            )
        }
    }

    private suspend fun confirmMode(access: AccessControl, apps: Set<String>): Boolean {
        val known = installed.map { it.info.packageName }.toSet()
        val wakened = access.wakenedBy(apps).filter { it in known }
        val message = buildString {
            append(getString(R.string.route_mode_change))

            if (wakened.isNotEmpty()) {
                append("\n\n")
                append(getString(R.string.format_route_mode_wakened, wakened.size, wakened.joinToString { labelOf(it) }))
            }
        }

        return requestConfirm(getString(R.string.route_bypass), message, getString(R.string.ok))
    }

    private suspend fun AppRoutingDesign.chooseFilter() {
        val targets = state.settings.apps.values.map { it.target }.distinct().filterNot(state::isMissing)
        val options = listOf(
            Filter.All to getString(R.string.route_filter_all),
            Filter.Changed to getString(R.string.route_filter_changed),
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

    private suspend fun AppRoutingDesign.show(name: String = filterName) {
        filterName = name

        val access = withContext(Dispatchers.IO) { service.accessControl }
        val all = withContext(Dispatchers.Default) {
            installed.map { itemOf(it, access) }.sortedWith(
                compareBy<AppRouteItem> { it.status == RouteStatus.Follow }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.app.label }
            )
        }
        val system = installed.filter { it.system }.map { it.info.packageName }.toSet()
        val shown = all.filter {
            when (val f = filter) {
                // A system app with a setting is always there to be seen.
                Filter.All -> uiStore.accessControlSystemApp || it.packageName !in system || it.target != null
                Filter.Changed -> it.status != RouteStatus.Follow
                Filter.Bypassed -> it.bypassed
                Filter.Broken -> it.status == RouteStatus.Broken
                is Filter.To -> it.target == f.target && !it.bypassed
            }
        }

        patchItems(
            all,
            shown,
            if (filter == Filter.All) getString(R.string.app_routing) else getString(R.string.format_route_filtered, filterName)
        )
        patchNotices(routingNotices(state) + accessNotices(access))
    }

    private fun AppRoutingDesign.accessNotices(access: AccessControl): List<NoticeAdapter.Notice> {
        if (!clashRunning || access == applied) return emptyList()

        return listOf(NoticeAdapter.Notice(getString(R.string.route_vpn_restart)) {
            requests.trySend(AppRoutingDesign.Request.RestartVpn)
        })
    }

    private fun itemOf(app: InstalledApp, access: AccessControl): AppRouteItem {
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

    private fun currentOf(packageName: String, access: AccessControl): RouteChoice {
        if (access.isBypassed(packageName)) return RouteChoice.Bypass

        return state.settings.apps[packageName]?.let { RouteChoice.To(it.target) } ?: RouteChoice.Follow
    }

    private fun labelOf(packageName: String): String {
        return installed.firstOrNull { it.info.packageName == packageName }?.info?.label ?: packageName
    }

    @Suppress("DEPRECATION")
    private fun loadApps(): List<InstalledApp> {
        val packages = queryNetworkPackages()
        // Counted over all packages, as the core's list of names is.
        val sharing = packageManager.getInstalledPackages(0)
            .mapNotNull { it.sharedUserId?.takeIf(String::isNotBlank) }
            .groupingBy { it }.eachCount()

        return packages.map {
            val shared = it.sharedUserId.orEmpty()

            InstalledApp(it.toAppInfo(packageManager), it.isSystemApp, if ((sharing[shared] ?: 0) > 1) shared else "")
        }
    }

    /** Leaving for another app is leaving the page too, and Android may end it there without a word. */
    override fun onStop() {
        super.onStop()

        if (::applied.isInitialized) {
            Global.launch { restartVpnIfNeeded() }
        }
    }

    /** Access control counts only when the VPN is set up, unlike rules. Never stops half way. */
    private suspend fun restartVpnIfNeeded() {
        withContext(NonCancellable + Dispatchers.IO) {
            restarting.withLock {
                val current = service.accessControl

                if (clashRunning && current != applied) {
                    applicationContext.stopClashService()
                    withTimeoutOrNull(RESTART_TIMEOUT) {
                        while (clashRunning) {
                            delay(100)
                        }
                    }
                    applicationContext.startClashService()
                }

                applied = current
            }
        }
    }

    companion object {
        private const val RESTART_TIMEOUT = 10_000L

        private val restarting = Mutex()
    }
}
