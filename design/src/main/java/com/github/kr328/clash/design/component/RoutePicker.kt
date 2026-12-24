package com.github.kr328.clash.design.component

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import com.github.kr328.clash.core.model.RouteTarget
import com.github.kr328.clash.core.model.RoutingState
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.model.RouteChoice
import com.github.kr328.clash.design.util.elapsedIntervalString
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.toString
import com.github.kr328.clash.service.model.Profile
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** The name of an exit on a row; a group shows what it has selected too. */
fun RouteTarget.label(context: Context, state: RoutingState): String {
    return when (type) {
        RouteTarget.Type.Direct -> context.getString(R.string.route_direct)
        RouteTarget.Type.Reject -> context.getString(R.string.route_reject)
        RouteTarget.Type.Proxy -> {
            val info = state.find(name)

            when {
                state.isMissing(this) -> context.getString(R.string.format_route_missing, name)
                info != null && info.isGroup && info.now.isNotEmpty() ->
                    context.getString(R.string.format_route_group, name, info.now)
                else -> name
            }
        }
    }
}

private class Option<T>(val choice: T, val title: String, val summary: String)

/** Asks for one of [options], marking [current]. */
private suspend fun <T : Any> Context.requestOption(title: CharSequence, options: List<Option<T>>, current: T?): T? =
    withContext(Dispatchers.Main) {
        val adapter = object : ArrayAdapter<Option<T>>(this@requestOption, R.layout.item_route_option, options) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = convertView ?: context.layoutInflater.inflate(R.layout.item_route_option, parent, false)
                val option = options[position]

                view.findViewById<TextView>(R.id.route_title).text = option.title
                view.findViewById<TextView>(R.id.route_summary).text = option.summary
                view.findViewById<View>(R.id.route_check).visibility =
                    if (option.choice == current) View.VISIBLE else View.INVISIBLE

                return view
            }
        }

        suspendCancellableCoroutine { ctx ->
            val dialog = MaterialAlertDialogBuilder(this@requestOption)
                .setTitle(title)
                .setAdapter(adapter) { _, index -> if (!ctx.isCompleted) ctx.resume(options[index].choice) }
                .setNegativeButton(R.string.cancel) { _, _ -> }
                .setOnDismissListener { if (!ctx.isCompleted) ctx.resume(null) }
                .create()

            ctx.invokeOnCancellation { dialog.dismiss() }

            dialog.show()
        }
    }

/** Asks for one of [profiles]. Two can have the same name, so it says when each was updated too. */
suspend fun Context.requestProfileChoice(title: CharSequence, profiles: List<Profile>): Profile? {
    val now = System.currentTimeMillis()

    return requestOption(
        title,
        profiles.map {
            val age = (now - it.updatedAt).elapsedIntervalString(this)

            Option(it, it.name, getString(R.string.format_route_site, it.type.toString(this), age))
        },
        null,
    )
}

/**
 * Asks where an app or a site is to go, listing what the active profile really
 * has. [bypassSummary] is given for apps only: a site cannot leave the VPN.
 */
suspend fun Context.requestRouteChoice(
    title: CharSequence,
    state: RoutingState,
    current: RouteChoice?,
    bypassSummary: CharSequence? = null,
    directSummary: CharSequence = getString(R.string.route_direct_summary),
    allowFollow: Boolean = true,
): RouteChoice? {
    val options = buildList<Option<RouteChoice>> {
        if (allowFollow) {
            add(Option(RouteChoice.Follow, getString(R.string.route_follow), getString(R.string.route_follow_summary)))
        }
        add(Option(RouteChoice.To(RouteTarget.Direct), getString(R.string.route_direct), directSummary.toString()))
        if (bypassSummary != null) {
            add(Option(RouteChoice.Bypass, getString(R.string.route_bypass), bypassSummary.toString()))
        }
        add(Option(RouteChoice.To(RouteTarget.Reject), getString(R.string.route_reject), getString(R.string.route_reject_summary)))

        state.info.targets.forEach {
            val summary = when {
                it.isGroup && it.now.isNotEmpty() -> getString(R.string.format_route_group_now, it.now)
                it.isGroup -> getString(R.string.route_group)
                it.udp -> it.type
                else -> getString(R.string.format_route_no_udp, it.type)
            }

            add(Option(RouteChoice.To(RouteTarget.proxy(it.name)), it.name, summary))
        }
    }

    return requestOption(title, options, current)
}

/** Says in which order rules are looked at, with the subscription's rules that stay in front. */
suspend fun Context.showRouteOrder(state: RoutingState) {
    withContext(Dispatchers.Main) {
        val protected = state.info.protectedRules
        val rules = if (protected.isEmpty()) {
            getString(R.string.route_order_none)
        } else {
            protected.joinToString("\n")
        }

        MaterialAlertDialogBuilder(this@showRouteOrder)
            .setTitle(R.string.route_order)
            .setMessage(getString(R.string.route_order_text) + "\n\n" + getString(R.string.route_order_protected) + "\n" + rules)
            .setPositiveButton(R.string.ok) { _, _ -> }
            .show()
    }
}

/** A yes or no question. */
suspend fun Context.requestConfirm(title: CharSequence, message: CharSequence, yes: CharSequence): Boolean =
    withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { ctx ->
            val dialog = MaterialAlertDialogBuilder(this@requestConfirm)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(yes) { _, _ -> if (!ctx.isCompleted) ctx.resume(true) }
                .setNegativeButton(R.string.cancel) { _, _ -> }
                .setOnDismissListener { if (!ctx.isCompleted) ctx.resume(false) }
                .create()

            ctx.invokeOnCancellation { dialog.dismiss() }

            dialog.show()
        }
    }
