package com.github.kr328.clash.service.model

/**
 * What the VPN's access control means for one app, and how taking apps out of
 * the VPN or into it is written to that same list. There is no second list: the
 * app routing page and the access control page change the same setting.
 */
data class AccessControl(val mode: AccessControlMode, val packages: Set<String>) {
    fun isBypassed(packageName: String): Boolean {
        return when (mode) {
            AccessControlMode.AcceptAll -> false
            AccessControlMode.AcceptSelected -> packageName !in packages
            AccessControlMode.DenySelected -> packageName in packages
        }
    }

    /**
     * Takes [apps] out of the VPN. With every app in the VPN there is no list to
     * put them in, so the mode changes too, and apps ticked before count again:
     * see [wakenedBy], which the user has to be asked about first.
     */
    fun bypass(apps: Set<String>): AccessControl {
        return when (mode) {
            AccessControlMode.AcceptAll -> AccessControl(AccessControlMode.DenySelected, packages + apps)
            AccessControlMode.AcceptSelected -> copy(packages = packages - apps)
            AccessControlMode.DenySelected -> copy(packages = packages + apps)
        }
    }

    /** Puts [apps] into the VPN. */
    fun capture(apps: Set<String>): AccessControl {
        return when (mode) {
            AccessControlMode.AcceptAll -> this
            AccessControlMode.AcceptSelected -> copy(packages = packages + apps)
            AccessControlMode.DenySelected -> copy(packages = packages - apps)
        }
    }

    /** Whether [bypass] needs another mode. */
    val bypassChangesMode: Boolean
        get() = mode == AccessControlMode.AcceptAll

    /** Other apps, ticked earlier, that [bypass] would take out of the VPN as well. */
    fun wakenedBy(apps: Set<String>): Set<String> {
        return if (bypassChangesMode) packages - apps else emptySet()
    }
}
