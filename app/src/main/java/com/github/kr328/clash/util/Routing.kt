package com.github.kr328.clash.util

import android.Manifest.permission.INTERNET
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.ProfilesActivity
import com.github.kr328.clash.core.model.RoutingPatch
import com.github.kr328.clash.core.model.RoutingState
import com.github.kr328.clash.core.model.toJson
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.adapter.NoticeAdapter
import com.github.kr328.clash.service.model.Profile

suspend fun queryRoutingState(): RoutingState {
    return RoutingState.fromJson(withClash { queryRouting() })
}

suspend fun queryRoutingState(profile: Profile): RoutingState {
    return RoutingState.fromJson(withClash { queryRoutingOf(profile.uuid.toString()) })
}

suspend fun patchRouting(state: RoutingState, patch: RoutingPatch) {
    val json = patch.toJson()

    withClash { patchRouting(state.profile, json) }
}

/** What stands in the way of the settings, for the top of both routing pages. */
fun Context.routingNotices(state: RoutingState): List<NoticeAdapter.Notice> {
    return buildList {
        if (state.profile.isEmpty()) {
            add(NoticeAdapter.Notice(getString(R.string.route_no_profile)) {
                startActivity(ProfilesActivity::class.intent)
            })

            return@buildList
        }

        add(NoticeAdapter.Notice(getString(R.string.format_route_profile, state.profileName)))

        if (state.damaged) {
            add(NoticeAdapter.Notice(getString(R.string.route_damaged)))
        }
        if (state.error.isNotEmpty()) {
            add(NoticeAdapter.Notice(getString(R.string.format_route_error, state.error)))
        } else if (state.info.mode != "rule") {
            add(NoticeAdapter.Notice(getString(R.string.route_not_rule_mode)))
        }
    }
}

val PackageInfo.isSystemApp: Boolean
    get() = applicationInfo?.flags?.and(ApplicationInfo.FLAG_SYSTEM) != 0

/** The installed apps that can use the network, without Clash itself. */
@Suppress("DEPRECATION")
fun Context.queryNetworkPackages(): List<PackageInfo> {
    return packageManager.getInstalledPackages(PackageManager.GET_PERMISSIONS).filter {
        it.packageName != packageName && it.applicationInfo != null &&
                (it.requestedPermissions?.contains(INTERNET) == true ||
                        it.applicationInfo!!.uid < android.os.Process.FIRST_APPLICATION_UID)
    }
}
