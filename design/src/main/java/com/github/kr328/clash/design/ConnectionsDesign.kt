package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.ConcatAdapter
import com.github.kr328.clash.design.adapter.ConnectionAdapter
import com.github.kr328.clash.design.adapter.NoticeAdapter
import com.github.kr328.clash.design.databinding.DesignConnectionsBinding
import com.github.kr328.clash.design.dialog.requestModelTextInput
import com.github.kr328.clash.design.model.ConnectionItem
import com.github.kr328.clash.design.util.*
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

class ConnectionsDesign(context: Context) : Design<ConnectionsDesign.Request>(context) {
    sealed class Request {
        data class Open(val item: ConnectionItem) : Request()
        data class ShowClosed(val closed: Boolean) : Request()
        object Search : Request()
        object Pause : Request()
        object RestartVpn : Request()
    }

    enum class Action { App, Site, Close }

    private val binding = DesignConnectionsBinding
        .inflate(context.layoutInflater, context.root, false)

    private val notices = NoticeAdapter(context)
    private val adapter = ConnectionAdapter(context) { requests.trySend(Request.Open(it)) }

    override val root: View
        get() = binding.root

    suspend fun patchItems(items: List<ConnectionItem>, title: CharSequence) {
        withContext(Dispatchers.Main) {
            binding.activityBarLayout.findViewById<TextView>(R.id.activity_bar_title_view).text = title
        }

        // New ones come in at the top, and would be out of sight above it.
        val follow = items.firstOrNull()?.connection?.id != adapter.items.firstOrNull()?.connection?.id &&
                withContext(Dispatchers.Main) { !binding.mainList.recyclerList.canScrollVertically(-1) }

        adapter.patchDataSet(adapter::items, items, false) { it.connection.id }

        if (follow) scrollToTop()
    }

    suspend fun scrollToTop() {
        withContext(Dispatchers.Main) {
            binding.mainList.recyclerList.scrollToPosition(0)
        }
    }

    suspend fun patchNotices(list: List<NoticeAdapter.Notice>) {
        withContext(Dispatchers.Main) {
            notices.notices = list
        }
    }

    suspend fun setPaused(paused: Boolean) {
        withContext(Dispatchers.Main) {
            binding.pauseView.setImageResource(if (paused) R.drawable.ic_baseline_play else R.drawable.ic_baseline_pause)
            binding.pauseView.contentDescription =
                context.getString(if (paused) R.string.connections_resume else R.string.connections_pause)
        }
    }

    suspend fun requestKeyword(current: String): String = withContext(Dispatchers.Main) {
        context.requestModelTextInput(
            initial = current,
            title = context.getString(R.string.search),
            hint = context.getString(R.string.connections_search_hint),
        ).trim()
    }

    /** Shows [details] of a connection and asks what to do; null for nothing. */
    suspend fun requestAction(
        title: String,
        details: String,
        hasApp: Boolean,
        open: Boolean,
    ): Action? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { ctx ->
            fun done(action: Action?) {
                if (!ctx.isCompleted) ctx.resume(action)
            }

            val builder = MaterialAlertDialogBuilder(context)
                .setTitle(title)
                .setMessage(details)
                .setPositiveButton(R.string.connections_set_site) { _, _ -> done(Action.Site) }
                .setOnDismissListener { done(null) }

            if (open) {
                builder.setNeutralButton(R.string.connections_close) { _, _ -> done(Action.Close) }
            }
            if (hasApp) {
                builder.setNegativeButton(R.string.connections_set_app) { _, _ -> done(Action.App) }
            }

            val dialog = builder.create()

            ctx.invokeOnCancellation { dialog.dismiss() }

            dialog.show()
        }
    }

    init {
        binding.self = this

        binding.activityBarLayout.applyFrom(context)

        binding.mainList.recyclerList.also {
            it.bindAppBarElevation(binding.activityBarLayout)
            it.applyLinearAdapter(context, ConcatAdapter(notices, adapter))
            // Rows change every second; animating that only makes them blink.
            it.itemAnimator = null
        }

        binding.tabLayoutView.onSelected { requests.trySend(Request.ShowClosed(it == 1)) }
        binding.pauseView.setOnClickListener { requests.trySend(Request.Pause) }
        binding.searchView.setOnClickListener { requests.trySend(Request.Search) }
    }
}
