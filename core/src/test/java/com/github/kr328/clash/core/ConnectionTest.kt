package com.github.kr328.clash.core

import com.github.kr328.clash.core.model.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionTest {
    private val video = SiteRoute(SiteRoute.Type.Suffix, "video.example", RouteTarget.proxy("B"))
    private val settings = RoutingSettings(
        apps = mapOf(
            "com.example.app" to AppRoute(RouteTarget.Direct),
            "com.example.one" to AppRoute(RouteTarget.Direct, "com.example.shared"),
        ),
        sites = listOf(video),
    )

    private fun connection(rule: String, payload: String, host: String = "", address: String = "") =
        Connection("1", rule = rule, payload = payload, host = host, address = address)

    @Test
    fun saysWhoseRuleItWas() {
        assertEquals(Connection.Source.Site, settings.source(connection("DomainSuffix", "video.example")))
        assertEquals(Connection.Source.App, settings.source(connection("ProcessName", "com.example.app")))
        assertEquals(Connection.Source.App, settings.source(connection("ProcessName", "com.example.shared")))
        assertEquals(Connection.Source.Subscription, settings.source(connection("ProcessName", "com.example.other")))
        assertEquals(Connection.Source.Subscription, settings.source(connection("Match", "")))
        // The same words of another kind of rule, or of a rule switched off.
        assertEquals(Connection.Source.Subscription, settings.source(connection("DomainKeyword", "video.example")))
        assertEquals(
            Connection.Source.Subscription,
            settings.copy(sites = listOf(video.copy(enabled = false))).source(connection("DomainSuffix", "video.example"))
        )
    }

    @Test
    fun editsTheRuleThatChose() {
        assertEquals(
            video to true,
            settings.siteFor(connection("DomainSuffix", "video.example", host = "cdn.video.example"))
        )
        // A rule for that very host is edited, not doubled, even while it is off.
        val off = video.copy(enabled = false)
        assertEquals(off to true, settings.copy(sites = listOf(off)).siteFor(connection("Match", "", host = "video.example")))
    }

    @Test
    fun offersARuleForTheHostOrAddress() {
        fun offered(host: String, address: String) = settings.siteFor(connection("Match", "", host, address))
            ?.let { (site, existing) -> Triple(site.type, site.value, existing) }

        assertEquals(Triple(SiteRoute.Type.Suffix, "www.example.com", false), offered("www.example.com", "192.0.2.1"))
        assertEquals(Triple(SiteRoute.Type.Cidr, "192.0.2.1/32", false), offered("", "192.0.2.1"))
        assertEquals(Triple(SiteRoute.Type.Cidr, "2001:db8::1/128", false), offered("", "2001:db8::1"))
        assertNull(offered("", ""))
    }
}
