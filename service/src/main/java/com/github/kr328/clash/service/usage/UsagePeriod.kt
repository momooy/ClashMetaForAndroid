package com.github.kr328.clash.service.usage

import com.github.kr328.clash.core.model.Usage
import java.util.*

/** The usage of a day or a month, looked at from each side. */
class UsagePeriod(private val days: Map<String, List<Usage>>) {
    /** Each node with each app once. */
    val usage: List<Usage> = UsageStore.sum(days.values.flatten())

    val total: Long = usage.sumOf { it.total }

    /** What went through a node; the rest went out directly. */
    val proxied: Long = usage.filter { it.node != DIRECT }.sumOf { it.total }

    fun byNode(): List<Usage> = largestFirst(usage.map { it.copy(app = "") })

    fun byApp(): List<Usage> = largestFirst(usage.map { it.copy(node = "") })

    /** The newest first, with the day in place of the node. */
    fun byDay(): List<Usage> = days.toSortedMap(reverseOrder()).map { (day, usage) ->
        Usage(day, "", usage.sumOf { it.upload }, usage.sumOf { it.download })
    }

    private fun largestFirst(usage: List<Usage>) = UsageStore.sum(usage).sortedByDescending { it.total }

    companion object {
        private const val DIRECT = "DIRECT"

        /** Two days are in one period when this is the same; later ones are greater. */
        fun key(day: String, months: Boolean): String = if (months) day.take("yyyy-MM".length) else day

        fun contains(shown: String, months: Boolean, day: String): Boolean = key(shown, months) == key(day, months)

        /** The day, or the first of the month, that is [by] before or after. */
        fun step(day: String, months: Boolean, by: Int): String = UsageStore.dayOf(calendarOf(day).apply {
            if (months) {
                // From the 31st there is no way to a shorter month.
                set(Calendar.DAY_OF_MONTH, 1)
                add(Calendar.MONTH, by)
            } else {
                add(Calendar.DAY_OF_MONTH, by)
            }
        })

        /** Noon, which every day has. */
        fun calendarOf(day: String): Calendar {
            val (year, month, date) = day.split('-').map(String::toInt)

            return Calendar.getInstance().apply {
                clear()
                set(year, month - 1, date, 12, 0)
            }
        }
    }
}
