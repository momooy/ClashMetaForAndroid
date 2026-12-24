package com.github.kr328.clash.service

import com.github.kr328.clash.core.model.*
import com.github.kr328.clash.service.store.RoutingStore
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.*
import kotlin.concurrent.thread

class RoutingStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val a = UUID.randomUUID()
    private val b = UUID.randomUUID()
    private val directory by lazy { File(folder.root, "routing") }

    // A new one each time, as after the app was started again.
    private val store get() = RoutingStore(directory, "com.example.clash")

    private fun app(name: String, target: RouteTarget?) =
        RoutingPatch(apps = mapOf(name to target?.let { AppRoute(it) }))

    @Test
    fun keepsEachProfileApart() {
        store.patch(a, app("com.a", RouteTarget.proxy("VMISS")))
        store.patch(b, app("com.b", RouteTarget.Direct))

        assertEquals(setOf("com.a"), store.load(a).settings.apps.keys)
        assertEquals(setOf("com.b"), store.load(b).settings.apps.keys)

        store.delete(a)

        assertTrue(store.load(a).settings.apps.isEmpty())
        assertEquals(setOf("com.b"), store.load(b).settings.apps.keys)

        store.copy(b, a)

        assertEquals(store.load(b), store.load(a))
    }

    @Test
    fun takesASettingAway() {
        store.patch(a, app("com.a", RouteTarget.Direct))
        store.patch(a, app("com.a", null))

        assertEquals(RoutingSettings(), store.load(a).settings)
    }

    @Test
    fun badPatchChangesNothing() {
        store.patch(a, app("com.a", RouteTarget.Direct))
        val before = File(directory, "$a.json").readText()

        assertThrows(IllegalArgumentException::class.java) { store.patch(a, app("com,b", RouteTarget.Direct)) }

        assertEquals(before, File(directory, "$a.json").readText())
    }

    @Test
    fun damagedFileIsPutAside() {
        directory.mkdirs()
        listOf("", "{", """{"version":99}""").forEach {
            File(directory, "$a.json").writeText(it)

            assertTrue(it, store.load(a).damaged)
            assertFalse(File(directory, "$a.json").exists())
            assertFalse(store.load(a).damaged)
        }
    }

    @Test
    fun changesAtOnceAreAllKept() {
        (0 until 8).map { t ->
            thread { repeat(20) { store.patch(a, app("com.t$t.n$it", RouteTarget.Direct)) } }
        }.forEach { it.join() }

        assertEquals(160, store.load(a).settings.apps.size)
        assertEquals(listOf("$a.json"), directory.list()!!.toList())
    }
}
