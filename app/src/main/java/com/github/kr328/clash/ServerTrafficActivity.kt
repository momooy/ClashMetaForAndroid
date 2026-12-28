package com.github.kr328.clash

import android.text.format.DateFormat
import androidx.core.app.NotificationManagerCompat
import com.github.kr328.clash.common.compat.preferredLocale
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.ServerTrafficDesign
import com.github.kr328.clash.design.component.requestConfirm
import com.github.kr328.clash.design.model.UsageItem
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.design.util.toBytesString
import com.github.kr328.clash.service.komari.*
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.*

/** How much of its month each of the user's servers has used, by the Komari that watches them. */
class ServerTrafficActivity : BaseActivity<ServerTrafficDesign>() {
    private var state = KomariState()

    override suspend fun main() {
        val design = ServerTrafficDesign(this)

        setContentDesign(design)

        design.show(KomariState.fromJson(withClash { queryKomari(false) }))

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    if (it == Event.ActivityStart && state.url.isNotEmpty()) design.refresh()
                }
                design.requests.onReceive {
                    try {
                        design.handle(it)
                    } catch (e: Exception) {
                        design.showExceptionToast(e)
                    }
                }
            }
        }
    }

    private suspend fun ServerTrafficDesign.handle(request: ServerTrafficDesign.Request) {
        when (request) {
            ServerTrafficDesign.Request.Refresh -> refresh()
            ServerTrafficDesign.Request.ChangeAddress -> {
                val url = requestAddress(state.url) { KomariAddress.of(it) != null }?.let(KomariAddress::of) ?: return

                if (url == state.url) return refresh()
                if (url.startsWith("http://") && !confirmClearText()) return

                // Both at once: asked without the key, a private site would only refuse.
                val key = requestKey() ?: return

                patch(KomariPatch(url = url, key = key))
            }
            ServerTrafficDesign.Request.ChangeKey -> {
                val key = requestKey() ?: return

                patch(KomariPatch(key = key))
            }
            ServerTrafficDesign.Request.ChangeThreshold -> {
                val threshold = requestThreshold(state.threshold) ?: return

                patch(KomariPatch(threshold = threshold))
            }
            ServerTrafficDesign.Request.Forget -> {
                if (requestConfirm(
                        getString(R.string.komari_forget),
                        getString(R.string.komari_forget_summary),
                        getString(R.string.komari_forget_yes)
                    )
                ) patch(KomariPatch(url = ""))
            }
            is ServerTrafficDesign.Request.Open -> changeLimit(
                state.servers.firstOrNull { it.id == request.id } ?: return
            )
        }
    }

    private suspend fun ServerTrafficDesign.confirmClearText() = requestConfirm(
        getString(R.string.komari_address),
        getString(R.string.komari_clear_text),
        getString(R.string.komari_clear_text_yes)
    )

    private suspend fun ServerTrafficDesign.changeLimit(server: KomariServer) {
        val now = server.ownLimit?.bytes?.let { BigDecimal(it.toDouble() / GB).setScale(2, RoundingMode.HALF_UP) }
            ?.stripTrailingZeros()?.toPlainString().orEmpty()
        val limit = requestLimit(server.name, now) ?: return

        if (limit.isBlank()) return patch(KomariPatch(limitOf = server.id))

        val types = LimitType.entries
        val type = requestChoice(
            getString(R.string.server_traffic_type),
            types.map(::nameOf),
            types.indexOf(server.limit?.type ?: LimitType.Sum)
        ) ?: return

        patch(KomariPatch(limitOf = server.id, limit = KomariLimit((limit.trim().toDouble() * GB).toLong(), types[type])))
    }

    private suspend fun ServerTrafficDesign.refresh() {
        showLooking()
        show(KomariState.fromJson(withClash { queryKomari(true) }))
    }

    private suspend fun ServerTrafficDesign.patch(change: KomariPatch) {
        showLooking()
        show(KomariState.fromJson(withClash { patchKomari(change.toJson()) }))
    }

    private suspend fun ServerTrafficDesign.show(next: KomariState) {
        state = next

        patch(
            ServerTrafficDesign.Page(
                servers = next.servers.map(::rowOf),
                status = statusOf(next),
                warning = warningOf(next),
                address = next.url.ifEmpty { null },
                key = getString(if (next.hasKey) R.string.komari_key_set else R.string.komari_key_none),
                threshold = getString(R.string.format_server_traffic_threshold, next.threshold) +
                        if (NotificationManagerCompat.from(this@ServerTrafficActivity).areNotificationsEnabled()) ""
                        else "\n" + getString(R.string.server_traffic_no_notifications),
            )
        )
    }

    private fun rowOf(server: KomariServer): UsageItem.Row {
        val limit = server.limit
        val permille = server.permille

        return UsageItem.Row(
            kind = UsageItem.Kind.Node,
            key = server.id,
            icon = null,
            name = server.name,
            total = when {
                !server.reported -> "?"
                permille != null -> "${permille / 10}%"
                else -> server.used.toBytesString()
            },
            split = buildList {
                if (!server.reported) {
                    add(getString(R.string.server_traffic_not_reported))
                } else {
                    if (limit == null) add(getString(R.string.server_traffic_no_limit)) else add(
                        getString(
                            R.string.format_server_traffic_used,
                            server.used.toBytesString(), limit.bytes.toBytesString(), nameOf(limit.type)
                        )
                    )
                    add(
                        getString(R.string.format_usage_traffic, server.up.toBytesString(), server.down.toBytesString()) +
                                if (server.online) "" else " · " + getString(R.string.server_traffic_offline)
                    )
                    add(
                        if (server.cycleStart > 0 && server.cycleEnd > 0) getString(
                            R.string.format_server_traffic_cycle, date(server.cycleStart), date(server.cycleEnd)
                        ) else getString(R.string.server_traffic_no_cycle)
                    )
                }
            }.joinToString("\n"),
            share = permille?.coerceIn(0, 1000)?.toInt() ?: 0,
        )
    }

    private fun statusOf(state: KomariState): String {
        val seen = if (state.checkedAt == 0L) getString(R.string.komari_never)
        else getString(R.string.format_komari_checked, date(state.checkedAt, "MMMdHHmm"))
        val failed = when (state.failure) {
            null -> return if (state.servers.isEmpty()) getString(R.string.komari_no_servers) + "\n" + seen else seen
            KomariFailure.Unreachable -> getString(R.string.format_komari_unreachable, state.message)
            KomariFailure.NotKomari -> getString(R.string.komari_not_komari)
            KomariFailure.Moved -> getString(R.string.komari_moved)
            KomariFailure.KeyRefused ->
                getString(if (state.hasKey) R.string.komari_key_refused else R.string.komari_key_needed)
            KomariFailure.Other -> getString(R.string.format_komari_failed, state.message)
        }

        return failed + "\n" + seen
    }

    private fun warningOf(state: KomariState): String? = buildList {
        when (state.rights) {
            KomariRights.Everything -> add(getString(R.string.komari_rights_everything))
            KomariRights.More -> add(getString(R.string.komari_rights_more))
            else -> Unit
        }
        if (state.clearText && state.hasKey) add(getString(R.string.komari_clear_text_now))
    }.joinToString("\n").ifEmpty { null }

    private fun nameOf(type: LimitType): String = getString(
        when (type) {
            LimitType.Sum -> R.string.server_traffic_sum
            LimitType.Max -> R.string.server_traffic_max
            LimitType.Min -> R.string.server_traffic_min
            LimitType.Up -> R.string.server_traffic_up
            LimitType.Down -> R.string.server_traffic_down
        }
    )

    private fun date(time: Long, skeleton: String = "MMMd"): String {
        val locale = resources.configuration.preferredLocale

        return SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, skeleton), locale).format(Date(time))
    }

    companion object {
        /** As Komari's own pages count it. */
        private const val GB = 1024.0 * 1024 * 1024
    }
}
