package com.github.kr328.clash.service

import com.github.kr328.clash.service.komari.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class KomariTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val gb = 1024L * 1024 * 1024

    /** A Komari as version 1.7.0 answers, private, with one key. */
    private class Fake(var version: String = "1.7.0", var scopes: Set<String> = setOf("nodes:read")) : AutoCloseable {
        val asked = mutableListOf<String>()
        var redirect: String? = null
        var nodes = """[
            {"uuid":"b","name":"Second","weight":2,"traffic_limit":0,"traffic_limit_type":"","ipv4":"192.0.2.2"},
            {"uuid":"a","name":"First","weight":1,"traffic_limit":1099511627776,"traffic_limit_type":"sum","token":"secret"},
            {"uuid":"c","name":"Third","weight":3,"traffic_limit":1073741824,"traffic_limit_type":"up"}]"""
        var status = """{
            "a":{"net_total_up":429496729600,"net_total_down":536870912000,"online":true,"time":"2026-12-28T10:11:12.123456789+08:00",
                 "traffic_cycle_mode":"monthly","traffic_cycle_start":"2026-12-01T00:00:00Z","traffic_cycle_end":"2027-01-01T00:00:00Z"},
            "b":{"net_total_up":5,"net_total_down":7,"online":false,"time":"0001-01-01T00:00:00Z","traffic_cycle_mode":"agent"}}"""

        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    try {
                        server.accept().use(::serve)
                    } catch (e: IOException) {
                        // Closed, or the other side went.
                    }
                }
            }
        }

        private fun serve(socket: Socket) {
            val input = socket.getInputStream()
            val head = StringBuilder()

            while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { if (it < 0) return }.toChar())

            val lines = head.lines()
            val (method, path) = lines[0].split(" ")
            val headers = lines.drop(1).filter { ':' in it }
                .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
            val body = ByteArray(headers["content-length"]?.toInt() ?: 0)

            java.io.DataInputStream(input).readFully(body)
            asked += "$method $path"

            val (code, answer) = when {
                redirect != null -> 302 to ""
                headers["authorization"] != "Bearer right" ->
                    401 to """{"status":"error","message":"Private site is enabled, please login first."}"""
                path == "/api/nodes" -> 200 to """{"status":"success","data":$nodes}"""
                path == "/api/rpc2" -> 200 to Json.parseToJsonElement(body.decodeToString()).jsonArray
                    .map { rpc(it.jsonObject) }.joinToString(",", "[", "]")
                else -> 404 to ""
            }

            socket.getOutputStream().write(
                ("HTTP/1.1 $code Some\r\nConnection: close\r\nContent-Length: ${answer.toByteArray().size}\r\n" +
                        redirect?.let { "Location: $it\r\n" }.orEmpty() + "\r\n" + answer).toByteArray()
            )
        }

        val url = "http://127.0.0.1:${server.localPort}"

        private fun rpc(call: JsonObject): String {
            fun ok(result: String) = """{"jsonrpc":"2.0","id":${call["id"]},"result":$result}"""
            fun no(code: Int) = """{"jsonrpc":"2.0","id":${call["id"]},"error":{"code":$code,"message":"no"}}"""

            return when (call["method"]!!.jsonPrimitive.content) {
                "common:getMe" -> ok("""{"logged_in":true,"username":"phone"}""")
                "common:getVersion" -> ok("""{"version":"$version","hash":"x"}""")
                "common:getNodesLatestStatus" -> ok(status)
                "admin:getLastRunVersion" -> if ("system:read" in scopes) ok("{}") else no(-32041)
                "admin:terminalList" -> if ("terminal:access" in scopes) ok("{}") else no(-32041)
                else -> no(-32601)
            }
        }

        override fun close() = server.close()
    }

    private fun failure(url: String, key: String): KomariFailure = try {
        KomariClient(url, key).look()
        throw AssertionError("It worked")
    } catch (e: KomariException) {
        e.failure
    }

    @Test
    fun readsServers() = Fake().use { komari ->
        val report = KomariClient(komari.url, "right").look()

        assertEquals(listOf("First", "Second", "Third"), report.servers.map { it.name })
        assertEquals(KomariRights.ReadOnly, report.rights)

        val (first, second, third) = report.servers

        assertEquals(KomariLimit(1024 * gb), first.limit)
        assertEquals(900 * gb, first.used)
        assertEquals(878L, first.permille)
        assertEquals(31L * 24 * 3600 * 1000, first.cycleEnd - first.cycleStart)
        assertEquals(123, first.reportedAt % 1000)
        assertTrue(first.online && first.reported)

        // Up and down together, also where Komari would take the larger of the two.
        assertNull(second.limit)
        assertEquals(12L, second.used)
        assertEquals(0L, second.reportedAt)
        assertEquals(0L, second.cycleStart)

        assertFalse(third.reported)
        assertNull(third.permille)

        // Nothing was asked that is not needed for this.
        assertEquals(setOf("GET /api/nodes", "POST /api/rpc2"), komari.asked.toSet())
    }

    @Test
    fun countsBothWays() = Fake().use { komari ->
        komari.status = """{"a":{"net_total_up":322122547200,"net_total_down":536870912000,"online":true}}"""

        // However it is set to count there.
        listOf("sum", "max", "min", "up", "down", "").forEach { type ->
            komari.nodes = """[{"uuid":"a","name":"First","traffic_limit":1073741824000,"traffic_limit_type":"$type"}]"""

            val server = KomariClient(komari.url, "right").look().servers.single()

            assertEquals(type, 800 * gb, server.used)
            assertEquals(type, 800L, server.permille)
        }

        // What an earlier version of the app wrote down still reads.
        assertEquals(KomariLimit(5), KomariJson.decodeFromString(KomariLimit.serializer(), """{"bytes":5,"type":"Max"}"""))
    }

    @Test
    fun seesWhatAKeyMayDo() = Fake().use { komari ->
        fun rights() = KomariClient(komari.url, "right").look().rights

        komari.scopes = setOf("nodes:read", "terminal:access")
        assertEquals(KomariRights.More, rights())
        komari.scopes = setOf("nodes:read", "system:read")
        assertEquals(KomariRights.More, rights())

        komari.version = "1.6.2"
        assertEquals(KomariRights.Everything, rights())
        komari.scopes = emptySet()
        komari.version = "Snapshot-2612241653"
        assertEquals(KomariRights.ReadOnly, rights())
    }

    @Test
    fun saysWhatIsWrong() = Fake().use { komari ->
        assertEquals(KomariFailure.KeyRefused, failure(komari.url, "wrong"))
        assertEquals(KomariFailure.KeyRefused, failure(komari.url, ""))
        assertEquals(KomariFailure.NotKomari, failure(komari.url + "/elsewhere", "right"))
        assertEquals(KomariFailure.Unreachable, failure("http://127.0.0.1:1", "right"))

        komari.nodes = "<html>"
        assertEquals(KomariFailure.NotKomari, failure(komari.url, "right"))

        // The key goes to the address that was typed and to no other.
        Fake().use { other ->
            komari.redirect = other.url + "/api/rpc2"
            assertEquals(KomariFailure.Moved, failure(komari.url, "right"))
            assertTrue(other.asked.isEmpty())
        }
    }

    @Test
    fun takesAddresses() {
        mapOf(
            "komari.example.com" to "https://komari.example.com",
            " https://Komari.Example.com/ " to "https://komari.example.com",
            "https://komari.example.com/admin/api-keys" to "https://komari.example.com",
            "https://example.com/status/instance/123?x=1#y" to "https://example.com/status",
            "http://192.0.2.1:25774/" to "http://192.0.2.1:25774",
            "http://[2001:db8::1]:25774" to "http://[2001:db8::1]:25774",
            "https://example.com/administrator" to "https://example.com/administrator",
        ).forEach { (typed, url) -> assertEquals(typed, url, KomariAddress.of(typed)) }

        listOf("", "ftp://example.com", "https://", "https://me:secret@example.com", "a b", "https://example.com:99999")
            .forEach { assertNull(it, KomariAddress.of(it)) }

        assertEquals("2001:db8::1", KomariAddress.host("http://[2001:db8::1]:25774"))
    }

    @Test
    fun knowsVersions() {
        listOf("1.6.2", "v1.6.2", "0.9", "1.6.2-beta").forEach { assertTrue(it, KomariParser.before(it, 1, 7)) }
        listOf("1.7.0", "1.10.1", "2.0", "Snapshot-2612241653", "").forEach { assertFalse(it, KomariParser.before(it, 1, 7)) }
    }

    private fun server(used: Long, cycle: Long = 1, limit: Long = 1000) =
        KomariServer("a", "First", reported = true, up = used, komariLimit = KomariLimit(limit), cycleStart = cycle)

    @Test
    fun warnsOnceForEachLevel() {
        var said: KomariSaid? = null

        fun look(server: KomariServer, threshold: Int = 80): Boolean =
            KomariAlerts.next(server, threshold, said).also { said = it.first }.second

        assertFalse(look(server(799)))
        assertTrue(look(server(800)))
        assertFalse(look(server(900)))
        assertTrue(look(server(950)))
        assertFalse(look(server(999)))
        assertTrue(look(server(1000)))
        assertFalse(look(server(5000)))

        // Nothing is known of it for a while: what was said stands.
        assertFalse(look(server(5000).copy(reported = false)))
        assertFalse(look(server(5000)))

        // The next month.
        assertFalse(look(server(3, cycle = 2)))
        assertTrue(look(server(960, cycle = 2)))
        assertFalse(look(server(960, cycle = 2)))

        // The same for an agent that begins again without telling.
        assertFalse(look(server(3, cycle = 2)))
        assertTrue(look(server(850, cycle = 2)))

        // Another threshold, and another limit.
        assertTrue(look(server(850, cycle = 2), threshold = 85))
        assertFalse(look(server(850, cycle = 2, limit = 0)))
        assertFalse(look(server(930, cycle = 2), threshold = 100))
        assertTrue(look(server(1000, cycle = 2), threshold = 100))
    }

    @Test
    fun keepsSettings() = runBlocking {
        val file = folder.root.resolve("komari.json")
        val shown = mutableListOf<String>()
        val asked = mutableListOf<Pair<String, String>>()
        var clock = 1_000_000L
        var used = 850L
        var broken = false
        val komari = Komari(
            KomariStore(file),
            { url, key ->
                asked += url to key
                if (broken) throw KomariException(KomariFailure.Unreachable, "Failed to connect")
                KomariReport(listOf(server(used)), "1.7.0", KomariRights.ReadOnly)
            },
            { shown += "+${it.name} ${it.permille}" },
            { shown += "-$it" },
            { clock },
        )

        // Nothing set up: nothing is asked, nothing is written.
        assertEquals(KomariState(), komari.refresh())
        assertTrue(asked.isEmpty() && !file.exists())

        var state = komari.patch(KomariPatch(url = "https://komari.example.com/", key = " the-key\n"))

        assertEquals(listOf("https://komari.example.com" to "the-key"), asked)
        assertTrue(state.hasKey)
        assertFalse(state.toJson().contains("the-key"))
        assertEquals(listOf("+First 850"), shown)
        assertEquals(listOf("the-key", "komari.example.com"), komari.secrets())

        // Not again within the time given, nor for a change of the settings alone.
        clock += 10
        komari.refresh(1000)
        komari.patch(KomariPatch(threshold = 90))
        assertEquals(1, asked.size)

        // An own limit comes before Komari's, over the next look too.
        shown.clear()
        state = komari.patch(KomariPatch(limitOf = "a", limit = KomariLimit(900)))
        assertEquals(944L, state.servers.single().permille)
        assertEquals(listOf("+First 944"), shown)
        assertEquals(944L, komari.refresh().servers.single().permille)
        assertEquals(850L, komari.patch(KomariPatch(limitOf = "a")).servers.single().permille)

        // Out of reach: the last figures stay, with what went wrong.
        broken = true
        state = komari.refresh()
        assertEquals(KomariFailure.Unreachable, state.failure)
        assertEquals(1, state.servers.size)
        assertEquals(clock, state.checkedAt)
        broken = false
        assertNull(komari.refresh().failure)

        // A key is for the one address only.
        asked.clear()
        state = komari.patch(KomariPatch(url = "https://other.example.com"))
        assertEquals(listOf("https://other.example.com" to ""), asked)
        assertFalse(state.hasKey)
        assertEquals(90, state.threshold)

        assertEquals(KomariState(), komari.patch(KomariPatch(url = "")))
        assertFalse(file.exists())
        assertEquals("-a", shown.last())

        file.writeText("{\"key\":")
        assertEquals(KomariState(), komari.state())
    }
}

class QuickSwitchTest {
    private fun offered(vararg nodes: String) =
        QuickSwitch.offered(com.github.kr328.clash.core.model.QuickNodes("PROXY", "A", nodes.toList(), listOf("PROXY")))

    @Test
    fun offersTheOthers() {
        assertEquals(emptyList<String>() to false, offered())
        assertEquals(emptyList<String>() to false, offered("A"))
        assertEquals(listOf("B", "C", "D") to false, offered("B", "A", "C", "D"))
        assertEquals(listOf("B", "C") to true, offered("B", "A", "C", "D", "E"))
    }
}
