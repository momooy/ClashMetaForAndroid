package com.github.kr328.clash.service.store

import android.content.Context
import com.github.kr328.clash.common.store.Store
import com.github.kr328.clash.common.store.asStoreProvider
import com.github.kr328.clash.service.PreferenceProvider
import com.github.kr328.clash.service.model.AccessControl
import com.github.kr328.clash.service.model.AccessControlMode
import java.util.*

class ServiceStore(context: Context) {
    private val store = Store(
        PreferenceProvider
            .createSharedPreferencesFromContext(context)
            .asStoreProvider()
    )

    var activeProfile: UUID? by store.typedString(
        key = "active_profile",
        from = { if (it.isBlank()) null else UUID.fromString(it) },
        to = { it?.toString() ?: "" }
    )

    var bypassPrivateNetwork: Boolean by store.boolean(
        key = "bypass_private_network",
        defaultValue = true
    )

    var accessControlMode: AccessControlMode by store.enum(
        key = "access_control_mode",
        defaultValue = AccessControlMode.AcceptAll,
        values = AccessControlMode.values()
    )

    var accessControlPackages by store.stringSet(
        key = "access_control_packages",
        defaultValue = emptySet()
    )

    var accessControl: AccessControl
        get() = AccessControl(accessControlMode, accessControlPackages)
        set(value) {
            accessControlPackages = value.packages
            accessControlMode = value.mode
        }

    var dnsHijacking by store.boolean(
        key = "dns_hijacking",
        defaultValue = true
    )

    var systemProxy by store.boolean(
        key = "system_proxy",
        defaultValue = true
    )

    var allowBypass by store.boolean(
        key = "allow_bypass",
        defaultValue = true
    )

    var allowIpv6 by store.boolean(
        key = "allow_ipv6",
        defaultValue = false
    )

    var tunStackMode by store.string(
        key = "tun_stack_mode",
        defaultValue = "mips"
    )

    var dynamicNotification by store.boolean(
        key = "dynamic_notification",
        defaultValue = true
    )

    /** Does less by the clock while the screen is off. */
    var restWhenScreenOff by store.boolean(
        key = "rest_when_screen_off",
        defaultValue = true
    )

    /** The group that is switched from the notification and the tile, as `uuid/group`; the others go by the rules. */
    private var quickGroups by store.stringSet(
        key = "quick_groups",
        defaultValue = emptySet()
    )

    fun quickGroup(profile: UUID): String {
        return quickGroups.firstOrNull { it.startsWith("$profile/") }?.removePrefix("$profile/").orEmpty()
    }

    fun setQuickGroup(profile: UUID, group: String) {
        quickGroups = quickGroups.filterNot { it.startsWith("$profile/") }.toSet() + "$profile/$group"
    }
}