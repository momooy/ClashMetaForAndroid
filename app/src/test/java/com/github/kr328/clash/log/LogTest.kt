package com.github.kr328.clash.log

import com.github.kr328.clash.core.model.LogMessage
import org.junit.Assert.*
import org.junit.Test

class LogTest {
    // Made up, like every address and password here.
    private val redactor = LogRedactor(
        listOf(
            "node.example.net", "203.0.113.45", "203.0.113.45:15300", "tunnel pass.word", "PUBKEYabc123", "https://control.example.net:8443",
            "https://sub.example.net/s/abcdef?token=1", "abc"
        )
    )

    @Test
    fun hidesServersAndPasswords() {
        mapOf(
            "[TCP] dial VMISS (match ProcessName/com.a) 172.19.0.1:4000(com.a) --> www.example.org:443 error: node.example.net:443 connect error: dial tcp 198.51.100.7:443: i/o timeout"
                    to "[TCP] dial VMISS (match ProcessName/com.a) 172.19.0.1:4000(com.a) --> www.example.org:443 error: ***:443 connect error: dial tcp ***:443: i/o timeout",
            "[TSUBASA] exit 203.0.113.45:15300 is up" to "[TSUBASA] exit *** is up",
            "read tcp 10.0.0.2:5000->198.51.100.7:443: reset" to "read tcp 10.0.0.2:5000->***:443: reset",
            "[DNS] node.example.net --> 198.51.100.7" to "[DNS] *** --> ***",
            "auth with TUNNEL PASS.WORD failed" to "auth with *** failed",
            "user 01234567-89ab-cdef-0123-456789abcdef" to "user ***",
            "Get \"https://sub.example.net/s/abcdef?token=1\": EOF" to "Get \"***\": EOF",
            "Get \"https://user:pw@other.example.com/x?token=1\": EOF" to "Get \"https://other.example.com/***\": EOF",
            "password: \"hunter2\", port: 1" to "password: \"***\", port: 1",
            "[Tailscale](home) or go to: https://login.example.com/a/0123abcd" to "[Tailscale](home) or go to: https://login.example.com/***",
            "[Tailscale](home) active login: someone@example.com" to "[Tailscale](home) active login: ***",
            "[Tailscale](home) or go to: https://control.example.net:8443/a/0123abcd" to "[Tailscale](home) or go to: ***/***",
            "bad key tskey-auth-kAbC123-xyz" to "bad key ***",
            "dial udp [2001:db8::1]:443: refused" to "dial udp ***:443: refused",
        ).forEach { (line, expected) -> assertEquals(expected, redactor.redact(line)) }
    }

    @Test
    fun keepsWhatRoutingIsCheckedWith() {
        listOf(
            "[TCP] 172.19.0.1:4000(com.a.muse) --> www.example.org:443 match ProcessName(com.a.muse) using VMISS",
            "[UDP] 172.19.0.1:4000(com.a) --> 198.51.100.7:443 match IPCIDR(198.51.100.0/24) using GOOGLE[VMISS]",
            "[ROUTING] 3 apps, 2 sites, after 4 protected rules",
            "abc stays: too short to be told from a word",
        ).forEach { assertEquals(it, redactor.redact(it)) }
    }

    @Test
    fun worksWithoutProfiles() {
        assertEquals("nothing to hide", LogRedactor(emptyList()).redact("nothing to hide"))
    }

    @Test
    fun readsLogs() {
        val parser = LogcatParser()

        assertNull(parser.parse("# Capture"))
        assertNull(parser.parse(""))

        val first = parser.parse("1700000000000:Error:a: b:c")!!
        assertEquals(LogMessage.Level.Error, first.level)
        assertEquals("a: b:c", first.message)
        assertEquals(1700000000000, first.time.time)

        // The next lines of a longer message, however they look.
        listOf("  second line", "123:abc:def", "1700000000001:Nonsense:x", "12:34").forEach {
            val next = parser.parse(it)!!

            assertEquals(it.trim(), next.message)
            assertEquals(LogMessage.Level.Error, next.level)
            assertEquals(first.time, next.time)
        }
    }
}
