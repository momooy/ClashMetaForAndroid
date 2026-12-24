package com.github.kr328.clash.design.model

import com.github.kr328.clash.core.model.RouteTarget

data class AppRouteItem(
    val app: AppInfo,
    /** The exit set for the app; null when it follows the subscription. */
    val target: RouteTarget?,
    /** The app is outside the VPN: no rule reaches it. */
    val bypassed: Boolean,
    /** Why the exit works in a way the row would not show otherwise. */
    val status: RouteStatus,
    val statusText: String,
) {
    val packageName: String
        get() = app.packageName
}

enum class RouteStatus { Follow, Set, Bypassed, Broken }

/** What can be chosen for an app or a site. */
sealed class RouteChoice {
    object Follow : RouteChoice()
    object Bypass : RouteChoice()
    data class To(val target: RouteTarget) : RouteChoice()
}
