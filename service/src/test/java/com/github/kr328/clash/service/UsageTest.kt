package com.github.kr328.clash.service

import com.github.kr328.clash.core.model.Usage
import com.github.kr328.clash.service.usage.UsageBook
import com.github.kr328.clash.service.usage.UsagePeriod
import com.github.kr328.clash.service.usage.UsageStore
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.*

class UsageTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val directory by lazy { File(folder.root, "usage") }

    // A new one each time, as after the app was started again.
    private val store get() = UsageStore(directory)

    private val zone = TimeZone.getDefault()

    @Before
    fun setUp() = TimeZone.setDefault(TimeZone.getTimeZone("Asia/Taipei"))

    @After
    fun tearDown() = TimeZone.setDefault(zone)

    private fun time(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0) =
        GregorianCalendar(year, month - 1, day, hour, minute, second).timeInMillis

    @Test
    fun addsUpAcrossRestarts() {
        store.add("2026-12-24", listOf(Usage("VMISS", "com.a", 1, 10), Usage("VMISS", "com.b", 2, 20)))
        store.add("2026-12-24", listOf(Usage("VMISS", "com.a", 3, 30), Usage("DIRECT", "com.a", 4, 40)))

        assertEquals(
            setOf(Usage("VMISS", "com.a", 4, 40), Usage("VMISS", "com.b", 2, 20), Usage("DIRECT", "com.a", 4, 40)),
            store.read("2026-12-24").toSet()
        )
        assertEquals(emptyList<Usage>(), store.read("2026-12-25"))
        assertEquals(listOf("2026-12-24.json"), directory.list()!!.toList())
    }

    @Test
    fun midnightAndTheEndOfAMonthSplitIt() {
        var now = time(2026, 12, 31, 23, 59, 40)
        val waiting = ArrayDeque<List<Usage>>()
        val book = UsageBook(store, { waiting.poll().orEmpty() }, { now })

        fun after(seconds: Int, bytes: Long) {
            now += seconds * 1000
            waiting.add(listOf(Usage("VMISS", "com.a", 0, bytes)))
            book.collect()
        }

        after(0, 1)
        after(15, 2)
        after(15, 4) // 2027
        after(15, 8)
        book.flush()

        assertEquals(listOf("2026-12-31", "2027-01-01"), store.days())
        assertEquals(3, store.read("2026-12-31").single().download)
        assertEquals(12, store.read("2027-01-01").single().download)
    }

    @Test
    fun writesOnceAMinuteAndAtTheEnd() {
        var now = time(2026, 12, 24, 12, 0)
        val book = UsageBook(store, { listOf(Usage("VMISS", "com.a", 1, 0)) }, { now })

        fun saved() = store.read("2026-12-24").sumOf { it.upload }

        book.collect()
        assertEquals(1, saved())
        repeat(3) {
            now += 15_000
            book.collect()
        }
        assertEquals(1, saved())
        now += 15_000
        book.collect()
        assertEquals(5, saved())
        book.collect()
        book.flush()
        assertEquals(7, saved())

        // The clock set back does not stop it.
        now -= 3_600_000
        book.collect()
        assertEquals(8, saved())
    }

    @Test
    fun keepsWhatCouldNotBeWritten() {
        val now = time(2026, 12, 24, 12, 0)
        val book = UsageBook(store, { listOf(Usage("VMISS", "com.a", 1, 0)) }, { now })

        directory.writeText("in the way")
        book.flush()
        book.flush()
        assertTrue(directory.delete())
        book.flush()

        assertEquals(3, store.read("2026-12-24").single().upload)
    }

    @Test
    fun damagedDayIsPutAside() {
        directory.mkdirs()
        listOf("", "{", """{"version":99}""").forEach {
            File(directory, "2026-12-24.json").writeText(it)

            assertEquals(emptyList<Usage>(), store.read("2026-12-24"))

            store.add("2026-12-24", listOf(Usage("VMISS", "com.a", 1, 2)))

            assertEquals(1, store.read("2026-12-24").single().upload)
        }
        assertEquals(setOf("2026-12-24.json", "damaged"), directory.list()!!.toSet())
    }

    @Test
    fun hasALimit() {
        val day = UsagePeriod.calendarOf("2025-01-01")

        repeat(UsageStore.KEEP_DAYS + 30) {
            store.add(UsageStore.dayOf(day), listOf(Usage("VMISS", "com.a", 1, 1)))
            day.add(Calendar.DAY_OF_MONTH, 1)
        }
        assertEquals(UsageStore.KEEP_DAYS, store.days().size)
        assertEquals("2025-01-31", store.days().first())

        val many = (0 until UsageStore.MAX_ENTRIES + 500).map { Usage("VMISS", "com.n$it", 1, 0) }

        store.add("2030-01-01", many)
        store.add("2030-01-01", many)

        val kept = store.read("2030-01-01")

        assertEquals(UsageStore.MAX_ENTRIES + 1, kept.size)
        assertEquals(many.size * 2L, kept.sumOf { it.upload })
    }

    @Test
    fun looksAtAMonthFromEachSide() {
        val month = UsagePeriod(
            mapOf(
                "2026-12-01" to listOf(Usage("VMISS", "com.a", 1, 10), Usage("DIRECT", "com.a", 0, 5)),
                "2026-12-02" to listOf(Usage("VMISS", "com.b", 2, 100), Usage("VMISS", "com.a", 1, 0)),
            )
        )

        assertEquals(119, month.total)
        assertEquals(114, month.proxied)
        assertEquals(listOf("VMISS" to 114L, "DIRECT" to 5L), month.byNode().map { it.node to it.total })
        assertEquals(listOf("com.b" to 102L, "com.a" to 17L), month.byApp().map { it.app to it.total })
        assertEquals(listOf("2026-12-02" to 103L, "2026-12-01" to 16L), month.byDay().map { it.node to it.total })
    }

    @Test
    fun stepsOverTheEdges() {
        assertEquals("2027-01-01", UsagePeriod.step("2026-12-31", false, 1))
        assertEquals("2028-02-29", UsagePeriod.step("2028-03-01", false, -1))
        assertEquals("2027-02-01", UsagePeriod.step("2027-01-31", true, 1))
        assertEquals("2026-12-01", UsagePeriod.step("2027-01-15", true, -1))
        assertTrue(UsagePeriod.contains("2026-12-31", true, "2026-12-01"))
        assertFalse(UsagePeriod.contains("2026-12-31", false, "2026-12-01"))
    }
}
