package com.github.kr328.clash.core

import com.github.kr328.clash.core.model.*
import org.junit.Assert.*
import org.junit.Test

class RoutingCopyTest {
    private val vmiss = RouteTarget.proxy("VMISS")
    private val gone = RouteTarget.proxy("Old-JP")
    private val tokyo = RouteTarget.proxy("Tokyo")

    private fun site(value: String, target: RouteTarget, enabled: Boolean = true) =
        SiteRoute(SiteRoute.Type.Suffix, value, target, enabled)

    private fun other(apps: Map<String, AppRoute> = emptyMap(), sites: List<SiteRoute> = emptyList()) = RoutingState(
        profile = "x",
        info = RoutingInfo(targets = listOf(RoutingTargetInfo("VMISS"), RoutingTargetInfo("Tokyo"))),
        settings = RoutingSettings(apps = apps, sites = sites),
    )

    private val from = RoutingSettings(
        apps = mapOf(
            "com.a" to AppRoute(vmiss),
            "com.b" to AppRoute(gone, "com.shared"),
            "com.c" to AppRoute(gone),
            "com.d" to AppRoute(RouteTarget.Direct),
        ),
        sites = listOf(site("example.org", gone), site("example.net", RouteTarget.proxy("Old-US"), enabled = false)),
    )

    private fun RoutingState.after(patch: RoutingPatch) = settings.patched(patch, "com.example.clash")

    @Test
    fun namesWhatTheOtherProfileLacks() {
        val copy = RoutingCopy(from, other())

        assertEquals(listOf(RoutingCopy.Missing("Old-JP", 2, 0)), copy.missing(false))
        assertEquals(
            listOf(RoutingCopy.Missing("Old-JP", 2, 1), RoutingCopy.Missing("Old-US", 0, 1)),
            copy.missing(true)
        )
    }

    @Test
    fun intoAnEmptyProfile() {
        val to = other()
        val patch = RoutingCopy(from, to).patch(true, mapOf("Old-JP" to tokyo, "Old-US" to RouteTarget.Reject))

        assertEquals(
            RoutingSettings(
                apps = mapOf(
                    "com.a" to AppRoute(vmiss),
                    "com.b" to AppRoute(tokyo, "com.shared"),
                    "com.c" to AppRoute(tokyo),
                    "com.d" to AppRoute(RouteTarget.Direct),
                ),
                sites = listOf(site("example.org", tokyo), site("example.net", RouteTarget.Reject, enabled = false)),
            ),
            to.after(patch)
        )
    }

    @Test
    fun withoutSites() {
        val to = other(sites = listOf(site("example.org", vmiss)))
        val copy = RoutingCopy(from, to)
        val patch = copy.patch(false, mapOf("Old-JP" to tokyo))

        assertEquals(to.settings.sites, to.after(patch).sites)
        assertEquals(0, copy.changedSites(patch))
    }

    @Test
    fun keepsTheOthersAndCountsWhatChanges() {
        val to = other(
            apps = mapOf(
                "com.a" to AppRoute(vmiss), // the same already
                "com.b" to AppRoute(vmiss, "com.shared"),
                "com.z" to AppRoute(RouteTarget.Reject), // only there
            ),
            sites = listOf(site("example.org", vmiss), site("example.com", vmiss)),
        )
        val copy = RoutingCopy(from, to)
        val patch = copy.patch(true, mapOf("Old-JP" to tokyo, "Old-US" to vmiss))
        val after = to.after(patch)

        assertEquals(1, copy.changedApps(patch))
        assertEquals(1, copy.changedSites(patch))
        assertEquals(AppRoute(RouteTarget.Reject), after.apps["com.z"])
        assertEquals(AppRoute(tokyo, "com.shared"), after.apps["com.b"])
        assertEquals(setOf("example.org", "example.com", "example.net"), after.sites.map { it.value }.toSet())
        assertEquals(tokyo, after.sites.first { it.value == "example.org" }.target)
    }

    @Test
    fun leavesToTheSubscriptionWhatIsNotReplaced() {
        val to = other(apps = mapOf("com.b" to AppRoute(vmiss)), sites = listOf(site("example.org", vmiss)))
        val copy = RoutingCopy(from, to)
        val patch = copy.patch(true, mapOf("Old-JP" to null, "Old-US" to null))
        val after = to.after(patch)

        assertEquals(setOf("com.a", "com.d"), after.apps.keys)
        assertTrue(after.sites.isEmpty())
        assertEquals(1, copy.changedApps(patch))
        assertEquals(1, copy.changedSites(patch))
    }

    @Test
    fun aNameThatExistsIsNeverReplaced() {
        val patch = RoutingCopy(from, other()).patch(false, mapOf("VMISS" to tokyo, "Old-JP" to tokyo))

        assertEquals(AppRoute(vmiss), patch.apps["com.a"])
    }
}
