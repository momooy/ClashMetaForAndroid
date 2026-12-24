package com.github.kr328.clash

import android.graphics.drawable.Drawable
import android.text.format.DateFormat
import com.github.kr328.clash.common.compat.getDrawableCompat
import com.github.kr328.clash.common.compat.preferredLocale
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.core.model.Usage
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.UsageDesign
import com.github.kr328.clash.design.model.UsageHeader
import com.github.kr328.clash.design.model.UsageItem
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.design.util.toBytesString
import com.github.kr328.clash.service.usage.UsagePeriod
import com.github.kr328.clash.service.usage.UsageStore
import com.github.kr328.clash.util.AppRouteEditor
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.TimeUnit

/** What went through each node and for each app, by day and by month. */
class UsageActivity : BaseActivity<UsageDesign>() {
    private val apps by lazy { AppRouteEditor(this) }
    private val store by lazy { UsageStore(this) }
    private val nodeIcon by lazy { getDrawableCompat(R.drawable.ic_baseline_dns) }

    private var months = false
    /** The day shown, or any day of the month shown. */
    private var day = UsageStore.dayOf(System.currentTimeMillis())
    private var shown = UsagePeriod(emptyMap())

    override suspend fun main() {
        val design = UsageDesign(this)

        setContentDesign(design)

        apps.loadApps()

        design.refresh()

        val ticker = ticker(TimeUnit.SECONDS.toMillis(5))

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart, Event.ClashStart, Event.ClashStop -> design.refresh()
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    try {
                        design.handle(it)
                    } catch (e: Exception) {
                        design.showExceptionToast(e)
                    }
                }
                if (activityStarted && clashRunning) {
                    ticker.onReceive { design.refresh() }
                }
            }
        }
    }

    private suspend fun UsageDesign.handle(request: UsageDesign.Request) {
        when (request) {
            is UsageDesign.Request.ShowMonths -> {
                if (months == request.months) return

                months = request.months

                refresh()
            }
            is UsageDesign.Request.Step -> {
                day = UsagePeriod.step(day, months, request.by)

                refresh()
            }
            is UsageDesign.Request.Open -> when (request.row.kind) {
                UsageItem.Kind.Day -> {
                    months = false
                    day = request.row.key

                    refresh()
                    showMonths(false)
                }
                UsageItem.Kind.Node -> showDetails(
                    request.row.name,
                    detailsOf(shown.usage.filter { it.node == request.row.key }) { nameOfApp(it.app) }
                )
                UsageItem.Kind.App -> showDetails(
                    request.row.name,
                    detailsOf(shown.usage.filter { it.app == request.row.key }) { nameOfNode(it.node) }
                )
            }
        }
    }

    private fun detailsOf(usage: List<Usage>, name: (Usage) -> String): String {
        val lines = usage.sortedByDescending { it.total }

        return lines.take(MAX_DETAILS).joinToString("\n") {
            getString(R.string.format_usage_detail, name(it), it.total.toBytesString())
        } + if (lines.size > MAX_DETAILS) "\n…" else ""
    }

    private suspend fun UsageDesign.refresh() {
        withClash { saveUsage() }

        val today = UsageStore.dayOf(System.currentTimeMillis())
        val (first, period) = withContext(Dispatchers.IO) {
            val days = store.days()

            (days.firstOrNull() ?: today) to
                    UsagePeriod(days.filter { UsagePeriod.contains(day, months, it) }.associateWith(store::read))
        }

        shown = period

        val items = withContext(Dispatchers.Default) { itemsOf(period) }

        patch(
            UsageHeader(
                period = periodName(today),
                total = period.total.toBytesString(),
                split = getString(
                    R.string.format_usage_split,
                    period.proxied.toBytesString(),
                    (period.total - period.proxied).toBytesString()
                ),
                note = buildString {
                    append(getString(R.string.usage_note))
                    if (UsagePeriod.contains(day, months, first)) {
                        append("\n")
                        append(getString(R.string.format_usage_since, format(first, "MMMd")))
                    }
                },
                hasEarlier = UsagePeriod.key(first, months) < UsagePeriod.key(day, months),
                hasLater = UsagePeriod.key(day, months) < UsagePeriod.key(today, months),
            ),
            items
        )
    }

    private fun itemsOf(period: UsagePeriod): List<UsageItem> = buildList {
        fun section(title: Int, kind: UsageItem.Kind, sums: List<Usage>, row: (Usage) -> Pair<String, Drawable?>) {
            if (sums.isEmpty()) return

            add(UsageItem.Section(getString(title)))

            val largest = sums.maxOf { it.total }.coerceAtLeast(1)

            sums.forEach {
                val (name, icon) = row(it)

                add(
                    UsageItem.Row(
                        kind = kind,
                        key = if (kind == UsageItem.Kind.App) it.app else it.node,
                        icon = icon,
                        name = name,
                        total = it.total.toBytesString(),
                        split = getString(
                            R.string.format_usage_traffic, it.upload.toBytesString(), it.download.toBytesString()
                        ),
                        share = (it.total * 1000 / largest).toInt(),
                    )
                )
            }
        }

        section(R.string.usage_nodes, UsageItem.Kind.Node, period.byNode()) { nameOfNode(it.node) to nodeIcon }
        section(R.string.usage_apps, UsageItem.Kind.App, period.byApp()) {
            nameOfApp(it.app) to apps.appsOf(it.app).firstOrNull()?.info?.icon
        }
        if (months) {
            // The day stands in for the node here.
            section(R.string.usage_days, UsageItem.Kind.Day, period.byDay()) { format(it.node, "MMMd") to null }
        }
    }

    private fun nameOfNode(node: String): String = when (node) {
        "DIRECT" -> getString(R.string.route_direct)
        UsageStore.OTHER, "" -> getString(R.string.usage_other)
        else -> node
    }

    private fun nameOfApp(app: String): String {
        val found = apps.appsOf(app)

        return when {
            app == Usage.CORE -> getString(R.string.usage_core)
            app.isEmpty() -> getString(R.string.connections_unknown_app)
            found.isEmpty() -> app
            found.size <= 2 -> found.joinToString { it.info.label }
            else -> getString(R.string.format_usage_shared, found.first().info.label, found.size)
        }
    }

    private fun periodName(today: String): String {
        val name = format(day, if (months) "yMMMM" else "yMMMd")

        return when {
            UsagePeriod.key(day, months) != UsagePeriod.key(today, months) -> name
            months -> getString(R.string.format_usage_this_month, name)
            else -> getString(R.string.format_usage_today, name)
        }
    }

    private fun format(day: String, skeleton: String): String {
        val locale = resources.configuration.preferredLocale

        return SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, skeleton), locale)
            .format(UsagePeriod.calendarOf(day).time)
    }

    companion object {
        private const val MAX_DETAILS = 40
    }
}
