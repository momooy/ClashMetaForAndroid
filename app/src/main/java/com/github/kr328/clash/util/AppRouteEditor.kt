package com.github.kr328.clash.util

import com.github.kr328.clash.BaseActivity
import com.github.kr328.clash.common.Global
import com.github.kr328.clash.core.model.AppRoute
import com.github.kr328.clash.core.model.RoutingPatch
import com.github.kr328.clash.core.model.RoutingState
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.component.requestConfirm
import com.github.kr328.clash.design.component.requestRouteChoice
import com.github.kr328.clash.design.model.AppInfo
import com.github.kr328.clash.design.model.RouteChoice
import com.github.kr328.clash.design.util.toAppInfo
import com.github.kr328.clash.remote.Remote
import com.github.kr328.clash.service.model.AccessControl
import com.github.kr328.clash.service.model.AccessControlMode
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Sets where apps go, for every page that can: the rules of an app and access
 * control are one choice to the user, so they are changed together here.
 */
class AppRouteEditor(private val activity: BaseActivity<*>) {
    /** [sharedUid] is set only when another app really shares it. */
    class InstalledApp(val info: AppInfo, val system: Boolean, val sharedUid: String)

    private val service = ServiceStore(activity)

    var installed: List<InstalledApp> = emptyList()
        private set

    /** What the running VPN was started with. */
    private lateinit var applied: AccessControl

    private val running: Boolean
        get() = Remote.broadcasts.clashRunning

    suspend fun init() {
        applied = accessControl()
    }

    suspend fun accessControl(): AccessControl = withContext(Dispatchers.IO) { service.accessControl }

    fun needsRestart(access: AccessControl): Boolean = running && access != applied

    private fun getString(id: Int, vararg args: Any): String = activity.getString(id, *args)

    /** The apps the core means by the name it gives a connection: more than one when they share a uid. */
    fun appsOf(name: String): List<InstalledApp> {
        return installed.filter { it.info.packageName == name }
            .ifEmpty { installed.filter { it.sharedUid == name && name.isNotEmpty() } }
    }

    /**
     * Asks where [chosen] are to go and sets it. Null when nothing was set,
     * otherwise what the user should know about it, mostly nothing.
     */
    suspend fun choose(chosen: Set<String>, state: RoutingState): String? {
        if (state.profile.isEmpty()) {
            return getString(R.string.route_no_profile)
        }

        // Android tells the core only the uid behind a connection, so apps that
        // share one can only be sent to the same place.
        val apps = chosen + installed.filter { it.sharedUid.isNotEmpty() }
            .groupBy { it.sharedUid }.values
            .filter { group -> group.any { it.info.packageName in chosen } }
            .flatMap { group -> group.map { it.info.packageName } }
        val access = accessControl()

        val title = if (chosen.size == 1) labelOf(chosen.single()) else getString(R.string.format_route_selected, chosen.size)
        val current = apps.map { currentOf(it, access, state) }.distinct().singleOrNull()
        val choice = activity.requestRouteChoice(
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
        ) ?: return null

        val nextAccess = if (choice is RouteChoice.Bypass) {
            if (access.bypassChangesMode && !confirmMode(access, apps)) return null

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

        val others = apps - chosen

        return if (others.isEmpty()) "" else getString(R.string.format_route_shared_uid, others.joinToString { labelOf(it) })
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

        return activity.requestConfirm(getString(R.string.route_bypass), message, getString(R.string.ok))
    }

    private fun currentOf(packageName: String, access: AccessControl, state: RoutingState): RouteChoice {
        if (access.isBypassed(packageName)) return RouteChoice.Bypass

        return state.settings.apps[packageName]?.let { RouteChoice.To(it.target) } ?: RouteChoice.Follow
    }

    fun labelOf(packageName: String): String {
        return installed.firstOrNull { it.info.packageName == packageName }?.info?.label ?: packageName
    }

    @Suppress("DEPRECATION")
    suspend fun loadApps() = withContext(Dispatchers.IO) {
        val packageManager = activity.packageManager
        val packages = activity.queryNetworkPackages()
        // Counted over all packages, as the core's list of names is.
        val sharing = packageManager.getInstalledPackages(0)
            .mapNotNull { it.sharedUserId?.takeIf(String::isNotBlank) }
            .groupingBy { it }.eachCount()

        installed = packages.map {
            val shared = it.sharedUserId.orEmpty()

            InstalledApp(it.toAppInfo(packageManager), it.isSystemApp, if ((sharing[shared] ?: 0) > 1) shared else "")
        }
    }

    /** The page is no longer in front: sees to the VPN even when Android ends the page now. */
    fun leave() {
        if (::applied.isInitialized) {
            Global.launch { restartVpnIfNeeded() }
        }
    }

    /** Access control counts only when the VPN is set up, unlike rules. */
    suspend fun restartVpnIfNeeded() {
        withContext(NonCancellable) {
            restarting.withLock {
                val current = accessControl()

                if (current != applied) activity.applicationContext.restartClashService()

                applied = current
            }
        }
    }

    companion object {
        private val restarting = Mutex()
    }
}
