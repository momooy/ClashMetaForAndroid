package com.github.kr328.clash.core

import com.github.kr328.clash.core.model.*
import com.github.kr328.clash.core.util.SiteRules
import org.junit.Assert.*
import org.junit.Test

class RoutingTest {
    private val own = "com.example.clash"
    private val vmiss = RouteTarget.proxy("VMISS")

    private fun site(value: String, target: RouteTarget = vmiss, enabled: Boolean = true) =
        SiteRoute(SiteRoute.Type.Suffix, value, target, enabled)

    @Test
    fun domains() {
        val good = mapOf(
            "example.org" to "example.org",
            "  WWW.Example.ORG. " to "www.example.org",
            "https://www.example.org/a/b?c=d#e" to "www.example.org",
            "http://user:pw@example.org:8080/" to "example.org",
            "example.org:443" to "example.org",
            "*.example.org" to "example.org",
            "+.example.org" to "example.org",
            ".example.org" to "example.org",
            "例子.中国" to "xn--fsqu00a.xn--fiqs8s",
        )

        good.forEach { (input, value) ->
            assertEquals(input, value, SiteRules.normalize(SiteRoute.Type.Suffix, input))
            assertEquals(value, value, SiteRules.normalize(SiteRoute.Type.Domain, value))
        }

        listOf(
            "", " ", ".", "a..b", "exa mple.org", "example.org,DIRECT", "example.org\n- MATCH,DIRECT", "-a.org",
            "192.0.2.1", "http://192.0.2.1/", "a".repeat(64) + ".org", "a.".repeat(130) + "org", "a\"b.org", "a)b.org",
        ).forEach {
            assertNull(it, SiteRules.normalize(SiteRoute.Type.Suffix, it))
        }
    }

    @Test
    fun ranges() {
        mapOf(
            "192.0.2.0/24" to "192.0.2.0/24",
            " 192.0.2.1 " to "192.0.2.1/32",
            "2001:DB8::/32" to "2001:db8::/32",
            "2001:db8::1" to "2001:db8::1/128",
        ).forEach { (input, value) ->
            assertEquals(value, SiteRules.normalize(SiteRoute.Type.Cidr, input))
            assertEquals(value, SiteRules.normalize(SiteRoute.Type.Cidr, value))
        }

        listOf(
            "", "example.org", "192.0.2.0/33", "192.0.2.0/", "192.0.2.0/-1", "192.0.2.256", "01.2.3.4", "2001:db8::/129",
            "2001:::1", "192.0.2.0/24,DIRECT", "fe80::1%eth0/64", ":", "192.0.2.0/24/1", "::ffff:192.0.2.1",
        ).forEach {
            assertNull(it, SiteRules.normalize(SiteRoute.Type.Cidr, it))
        }

        assertTrue(SiteRules.isAddress("http://192.0.2.1/"))
        assertFalse(SiteRules.isAddress("example.org"))
    }

    @Test
    fun patches() {
        var settings = RoutingSettings()

        settings = settings.patched(
            RoutingPatch(
                apps = mapOf("com.a" to AppRoute(vmiss), "com.b" to AppRoute(RouteTarget.Direct, "com.shared")),
                putSites = listOf(site("example.org"), site("example.net")),
            ), own
        )
        // The same again changes nothing and doubles nothing.
        assertEquals(
            settings,
            settings.patched(RoutingPatch(mapOf("com.a" to AppRoute(vmiss)), putSites = listOf(site("example.org"))), own)
        )

        settings = settings.patched(
            RoutingPatch(
                apps = mapOf("com.a" to null, "com.not.set" to null),
                removeSites = listOf(site("example.org")),
                putSites = listOf(site("www.example.org", RouteTarget.Reject), site("example.net", enabled = false)),
            ), own
        )

        assertEquals(setOf("com.b"), settings.apps.keys)
        assertEquals(
            listOf(site("example.net", enabled = false), site("www.example.org", RouteTarget.Reject)),
            settings.sites
        )
    }

    @Test
    fun refusesWhatMakesNoRule() {
        listOf(
            RoutingPatch(apps = mapOf(own to AppRoute(vmiss))),
            RoutingPatch(apps = mapOf("com.a,DIRECT" to AppRoute(vmiss))),
            RoutingPatch(apps = mapOf("com.a" to AppRoute(vmiss, "x\ny"))),
            RoutingPatch(apps = mapOf("com.a" to AppRoute(RouteTarget.proxy(" ")))),
            RoutingPatch(putSites = listOf(site("example.org,DIRECT"))),
            RoutingPatch(putSites = listOf(site("Example.org"))),
        ).forEach {
            assertThrows(IllegalArgumentException::class.java) { RoutingSettings().patched(it, own) }
        }
    }

    /** The core reads this very text: see routing/file.go. */
    @Test
    fun format() {
        val settings = RoutingSettings(
            apps = mapOf("com.a" to AppRoute(vmiss)),
            sites = listOf(SiteRoute(SiteRoute.Type.Cidr, "192.0.2.0/24", RouteTarget.Direct)),
        )
        val json = RoutingJson.encodeToString(RoutingSettings.serializer(), settings)

        assertEquals(
            """{"version":1,"apps":{"com.a":{"target":{"type":"proxy","name":"VMISS"},"uidName":""}},""" +
                    """"sites":[{"type":"cidr","value":"192.0.2.0/24","target":{"type":"direct","name":""},"enabled":true}]}""",
            json
        )
        assertEquals(settings, RoutingJson.decodeFromString(RoutingSettings.serializer(), json))
    }

    @Test
    fun missingTargets() {
        val state = RoutingState(info = RoutingInfo(targets = listOf(RoutingTargetInfo("VMISS"))))

        assertFalse(state.isMissing(vmiss))
        assertFalse(state.isMissing(RouteTarget.Direct))
        assertTrue(state.isMissing(RouteTarget.proxy("VMISS 2")))
        // Unknown is not missing: the profile could not be read.
        assertFalse(state.copy(error = "x").isMissing(RouteTarget.proxy("VMISS 2")))
    }

    @Test
    fun patchSurvivesTheBinder() {
        val patch = RoutingPatch(mapOf("com.a" to null, "com.b" to AppRoute(vmiss)), putSites = listOf(site("example.org")))

        assertEquals(patch, RoutingJson.decodeFromString(RoutingPatch.serializer(), patch.toJson()))
    }
}
