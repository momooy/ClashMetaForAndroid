package com.github.kr328.clash

import android.text.format.DateUtils
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.core.model.Connection
import com.github.kr328.clash.core.model.RoutingPatch
import com.github.kr328.clash.core.model.RoutingState
import com.github.kr328.clash.core.model.siteFor
import com.github.kr328.clash.core.model.source
import com.github.kr328.clash.design.ConnectionsDesign
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.adapter.NoticeAdapter
import com.github.kr328.clash.design.component.SiteEditResult
import com.github.kr328.clash.design.component.requestSiteRoute
import com.github.kr328.clash.design.model.ConnectionItem
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.design.util.toBytesString
import com.github.kr328.clash.util.AppRouteEditor
import com.github.kr328.clash.util.patchRouting
import com.github.kr328.clash.util.queryRoutingState
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.TimeUnit

/** What is connected right now or was a while ago, by which exit, with a way to change that. */
class ConnectionsActivity : BaseActivity<ConnectionsDesign>() {
    private lateinit var editor: AppRouteEditor
    private var state = RoutingState()
    private var connections: List<Connection> = emptyList()
    private var keyword = ""
    private var paused = false
    private var closed = false

    override suspend fun main() {
        editor = AppRouteEditor(this)
        editor.init()

        defer { editor.restartVpnIfNeeded() }

        val design = ConnectionsDesign(this)

        setContentDesign(design)

        editor.loadApps()
        state = queryRoutingState()

        design.refresh()

        val ticker = ticker(TimeUnit.SECONDS.toMillis(1))

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart, Event.ProfileLoaded, Event.ProfileChanged,
                        Event.ClashStart, Event.ClashStop, Event.ServiceRecreated -> {
                            state = queryRoutingState()

                            design.refresh()
                        }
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
                if (activityStarted && clashRunning && !paused) {
                    ticker.onReceive { design.refresh() }
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()

        if (::editor.isInitialized) editor.leave()
    }

    private suspend fun ConnectionsDesign.handle(request: ConnectionsDesign.Request) {
        when (request) {
            is ConnectionsDesign.Request.Open -> open(request.item)
            is ConnectionsDesign.Request.ShowClosed -> {
                closed = request.closed
                connections = emptyList()

                refresh(always = true)
                scrollToTop()
            }
            ConnectionsDesign.Request.Search -> {
                keyword = requestKeyword(keyword)

                show()
            }
            ConnectionsDesign.Request.Pause -> {
                paused = !paused

                setPaused(paused)
                refresh()
            }
            ConnectionsDesign.Request.RestartVpn -> {
                editor.restartVpnIfNeeded()

                show()
            }
        }
    }

    private suspend fun ConnectionsDesign.open(item: ConnectionItem) {
        val connection = item.connection
        val apps = editor.appsOf(connection.app)

        when (requestAction(item.title, detailsOf(item), apps.isNotEmpty(), open = connection.end == 0L)) {
            ConnectionsDesign.Action.App -> {
                val message = editor.choose(apps.map { it.info.packageName }.toSet(), state) ?: return

                if (message.isNotEmpty()) showToast(message, ToastDuration.Long)
            }
            ConnectionsDesign.Action.Site -> setSite(connection)
            ConnectionsDesign.Action.Close -> withClash { closeConnection(connection.id) }
            null -> return
        }

        state = queryRoutingState()

        refresh()
    }

    private suspend fun ConnectionsDesign.setSite(connection: Connection) {
        if (state.profile.isEmpty()) {
            return showToast(R.string.route_no_profile, ToastDuration.Long)
        }

        val (site, existing) = state.settings.siteFor(connection) ?: return

        val patch = when (val result = requestSiteRoute(site, state, existing)) {
            is SiteEditResult.Save -> RoutingPatch(
                removeSites = if (existing) listOf(site) else emptyList(),
                putSites = listOf(result.route),
            )
            SiteEditResult.Delete -> RoutingPatch(removeSites = listOf(site))
            null -> return
        }

        patchRouting(state, patch)
    }

    /** Looks at the connections again, unless the list is to stand still. */
    private suspend fun ConnectionsDesign.refresh(always: Boolean = false) {
        if (!clashRunning && !closed) {
            connections = emptyList()
        } else if (!paused || always) {
            val closed = closed

            connections = withContext(Dispatchers.Default) { Connection.listFromJson(queryConnections(closed)) }
        }

        show()
    }

    private suspend fun queryConnections(closed: Boolean): String = withClash {
        buildString {
            var part = 0

            while (true) {
                val text = if (closed) queryClosedConnections(part++) else queryConnections(part++)

                if (text.isEmpty()) break

                append(text)
            }
        }
    }

    private suspend fun ConnectionsDesign.show() {
        val items = withContext(Dispatchers.Default) {
            connections.map(::itemOf).filter { it.matches(keyword) }
        }

        patchItems(
            items,
            if (keyword.isEmpty()) {
                getString(R.string.format_connections, items.size)
            } else {
                getString(R.string.format_connections_found, keyword, items.size)
            }
        )

        val access = editor.accessControl()

        patchNotices(buildList {
            if (editor.needsRestart(access)) {
                add(NoticeAdapter.Notice(getString(R.string.route_vpn_restart)) {
                    requests.trySend(ConnectionsDesign.Request.RestartVpn)
                })
            }
            when {
                closed && items.isNotEmpty() ->
                    add(NoticeAdapter.Notice(getString(R.string.connections_closed_text)))
                closed -> add(NoticeAdapter.Notice(getString(R.string.connections_closed_empty)))
                !clashRunning -> add(NoticeAdapter.Notice(getString(R.string.connections_not_running)))
                items.isEmpty() -> add(NoticeAdapter.Notice(getString(R.string.connections_empty)))
            }
        })
    }

    private fun ConnectionItem.matches(keyword: String): Boolean {
        return keyword.isEmpty() || listOf(title, app, exit, rule, traffic, connection.address, connection.app)
            .any { it.contains(keyword, ignoreCase = true) }
    }

    private fun itemOf(connection: Connection): ConnectionItem {
        val apps = editor.appsOf(connection.app)

        return ConnectionItem(
            connection = connection,
            icon = apps.firstOrNull()?.info?.icon,
            title = "${connection.target}:${connection.port}",
            app = when {
                apps.isNotEmpty() -> apps.joinToString { it.info.label }
                else -> connection.app.ifEmpty { getString(R.string.connections_unknown_app) }
            },
            exit = exitOf(connection),
            rule = ruleOf(connection),
            traffic = if (connection.end == 0L) trafficOf(connection) else endOf(connection),
            trouble = connection.end != 0L && when (connection.outcome) {
                Connection.Outcome.Failed -> true
                // UDP is often not answered, and nothing asked needs no answer.
                Connection.Outcome.NoAnswer -> connection.network == "tcp" && connection.upload > 0
                Connection.Outcome.Rejected, Connection.Outcome.Closed -> false
            },
        )
    }

    private fun trafficOf(connection: Connection): String = getString(
        R.string.format_connections_traffic,
        connection.network.uppercase(),
        connection.upload.toBytesString(),
        connection.download.toBytesString(),
    )

    /** When and how it ended. */
    private fun endOf(connection: Connection): String {
        val time = timeOf(connection.end)
        val end = when (connection.outcome) {
            Connection.Outcome.Closed -> getString(R.string.format_connections_ended, time, trafficOf(connection))
            Connection.Outcome.NoAnswer -> getString(R.string.format_connections_no_answer, time)
            Connection.Outcome.Rejected -> getString(R.string.format_connections_rejected, time)
            Connection.Outcome.Failed -> getString(R.string.format_connections_failed, time, causeOf(connection))
        }

        return if (connection.count > 1) getString(R.string.format_connections_times, end, connection.count) else end
    }

    private fun causeOf(connection: Connection): String = when (connection.cause) {
        Connection.Cause.Login -> getString(R.string.connections_cause_login)
        Connection.Cause.Timeout -> getString(R.string.connections_cause_timeout)
        Connection.Cause.Refused -> getString(R.string.connections_cause_refused)
        Connection.Cause.Name -> getString(R.string.connections_cause_name)
        Connection.Cause.NoNetwork -> getString(R.string.connections_cause_network)
        Connection.Cause.CutOff -> getString(R.string.connections_cause_cut_off)
        Connection.Cause.Unknown -> connection.error
    }

    private fun timeOf(time: Long): String {
        val pattern = if (DateUtils.isToday(time)) "HH:mm:ss" else "MM-dd HH:mm:ss"

        return SimpleDateFormat(pattern, Locale.ROOT).format(Date(time))
    }

    private fun exitOf(connection: Connection): String {
        val exit = nameOf(connection.exit)

        return if (connection.via.isEmpty()) exit else getString(R.string.format_connections_exit, connection.via, exit)
    }

    private fun nameOf(exit: String): String = when (exit) {
        "DIRECT" -> getString(R.string.route_direct)
        "REJECT", "REJECT-DROP" -> getString(R.string.route_reject)
        else -> exit
    }

    private fun ruleOf(connection: Connection): String {
        val rule = listOf(connection.rule, connection.payload).filter { it.isNotEmpty() }.joinToString(" ")

        return when (state.settings.source(connection)) {
            Connection.Source.Site -> getString(R.string.format_connections_by_site, connection.payload)
            Connection.Source.App -> getString(R.string.connections_by_app)
            Connection.Source.Subscription -> getString(R.string.format_connections_by_subscription, rule)
        }
    }

    private fun detailsOf(item: ConnectionItem): String = buildString {
        appendLine(getString(R.string.format_connections_app, item.app))
        if (item.connection.address.isNotEmpty() && item.connection.host.isNotEmpty()) {
            appendLine(getString(R.string.format_connections_address, item.connection.address))
        }
        appendLine(getString(R.string.format_route_exit, item.exit))
        appendLine(item.rule)
        append(item.traffic)
        if (item.connection.end != 0L) {
            if (item.connection.outcome == Connection.Outcome.NoAnswer) {
                append("\n")
                append(trafficOf(item.connection))
            }
            append("\n")
            append(getString(R.string.format_connections_started, timeOf(item.connection.start)))
            if (item.connection.error.isNotEmpty()) {
                append("\n\n")
                append(getString(R.string.format_connections_error, item.connection.error))
            }
        }
        if (state.settings.source(item.connection) == Connection.Source.Site) {
            append("\n\n")
            append(getString(R.string.connections_site_first))
        }
    }
}
