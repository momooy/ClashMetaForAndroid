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

    @Test
    fun saysHowItEnded() {
        fun ended(exit: String = "VMISS", error: String = "", download: Long = 0) =
            Connection("1", exit = exit, error = error, download = download, end = 1)

        assertEquals(Connection.Outcome.Closed, ended(download = 1).outcome)
        assertEquals(Connection.Outcome.NoAnswer, ended().outcome)
        assertEquals(Connection.Outcome.Rejected, ended(exit = "REJECT").outcome)

        mapOf(
            "192.0.2.1:443 connect error: dial tcp 192.0.2.1:443: i/o timeout" to Connection.Cause.Timeout,
            "context deadline exceeded" to Connection.Cause.Timeout,
            "127.0.0.1:1 connect error: dial tcp 127.0.0.1:1: connect: connection refused" to Connection.Cause.Refused,
            "dns resolve failed: couldn't find ip: www.example.com" to Connection.Cause.Name,
            "dns resolve failed: context deadline exceeded" to Connection.Cause.Name,
            "dial tcp 192.0.2.1:443: connect: network is unreachable" to Connection.Cause.NoNetwork,
            "read tcp 10.0.0.2:3->192.0.2.1:443: read: connection reset by peer" to Connection.Cause.CutOff,
            "tailscale needs a login: context deadline exceeded" to Connection.Cause.Login,
            "something new" to Connection.Cause.Unknown,
        ).forEach { (error, cause) ->
            assertEquals(error, Connection.Outcome.Failed, ended(error = error).outcome)
            assertEquals(error, cause, ended(error = error).cause)
        }
    }
}
