package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import android.widget.TextView
import androidx.appcompat.widget.PopupMenu
import androidx.core.widget.addTextChangedListener
import androidx.recyclerview.widget.ConcatAdapter
import com.github.kr328.clash.design.adapter.AppRouteAdapter
import com.github.kr328.clash.design.adapter.NoticeAdapter
import com.github.kr328.clash.design.databinding.DesignAppRoutingBinding
import com.github.kr328.clash.design.databinding.DialogSearchBinding
import com.github.kr328.clash.design.dialog.FullScreenDialog
import com.github.kr328.clash.design.model.AppRouteItem
import com.github.kr328.clash.design.util.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

class AppRoutingDesign(
    context: Context,
    private var showSystemApps: Boolean,
) : Design<AppRoutingDesign.Request>(context) {
    sealed class Request {
        /** Asks where [packages] are to go. */
        data class Choose(val packages: Set<String>) : Request()
        data class ShowSystemApps(val show: Boolean) : Request()
        object ChooseFilter : Request()
        object ShowOrder : Request()

        /** Copies the settings into another profile. */
        object Copy : Request()
        object RestartVpn : Request()
    }

    private val binding = DesignAppRoutingBinding
        .inflate(context.layoutInflater, context.root, false)

    private val selected = mutableSetOf<String>()
    private val notices = NoticeAdapter(context)
    private val adapter = newAdapter()
    private var searchAdapter: AppRouteAdapter? = null
    private var refreshSearch: (() -> Unit)? = null

    private var all: List<AppRouteItem> = emptyList()
    private var title: CharSequence = ""

    override val root: View
        get() = binding.root

    suspend fun patchItems(all: List<AppRouteItem>, shown: List<AppRouteItem>, title: CharSequence) {
        withContext(Dispatchers.Main) {
            this@AppRoutingDesign.all = all
            this@AppRoutingDesign.title = title
            refreshSearch?.invoke()
            updateBar()
        }

        adapter.patchDataSet(adapter::items, shown, false, AppRouteItem::packageName)
    }

    suspend fun patchNotices(list: List<NoticeAdapter.Notice>) {
        withContext(Dispatchers.Main) {
            notices.notices = list
        }
    }

    /** Leaves the choosing of several apps, and says whether it was on. */
    fun stopSelecting(): Boolean {
        if (!adapter.selecting) return false

        selected.clear()
        setSelecting(false)

        return true
    }

    init {
        binding.self = this

        binding.activityBarLayout.applyFrom(context)

        binding.mainList.recyclerList.also {
            it.bindAppBarElevation(binding.activityBarLayout)
            it.applyLinearAdapter(context, ConcatAdapter(notices, adapter))
        }

        binding.applyView.setOnClickListener {
            if (selected.isNotEmpty()) requests.trySend(Request.Choose(selected.toSet()))
        }
        binding.menuView.setOnClickListener { showMenu() }
        binding.searchView.setOnClickListener { launch { requestSearch() } }
    }

    private fun newAdapter() = AppRouteAdapter(context, selected, ::onClicked, ::onLongClicked)

    private fun onClicked(item: AppRouteItem) {
        if (adapter.selecting) {
            if (!selected.remove(item.packageName)) selected.add(item.packageName)

            if (selected.isEmpty()) setSelecting(false) else setSelecting(true)
        } else {
            requests.trySend(Request.Choose(setOf(item.packageName)))
        }
    }

    private fun onLongClicked(item: AppRouteItem) {
        selected.add(item.packageName)

        setSelecting(true)
    }

    private fun setSelecting(selecting: Boolean) {
        listOfNotNull(adapter, searchAdapter).forEach {
            it.selecting = selecting
            it.rebindAll()
        }

        updateBar()
    }

    private fun updateBar() {
        binding.applyView.visibility = if (adapter.selecting) View.VISIBLE else View.GONE
        binding.activityBarLayout.findViewById<TextView>(R.id.activity_bar_title_view).text =
            if (adapter.selecting) context.getString(R.string.format_route_selected, selected.size) else title
    }

    private fun showMenu() {
        PopupMenu(context, binding.menuView).apply {
            menuInflater.inflate(R.menu.menu_app_routing, menu)

            menu.findItem(R.id.route_system_apps).isChecked = showSystemApps

            setOnMenuItemClickListener {
                when (it.itemId) {
                    R.id.route_select -> setSelecting(true)
                    R.id.route_select_all -> {
                        selected.addAll(adapter.items.map(AppRouteItem::packageName))

                        setSelecting(true)
                    }
                    R.id.route_filter -> requests.trySend(Request.ChooseFilter)
                    R.id.route_system_apps -> {
                        showSystemApps = !showSystemApps

                        requests.trySend(Request.ShowSystemApps(showSystemApps))
                    }
                    R.id.route_order -> requests.trySend(Request.ShowOrder)
                    R.id.route_copy -> requests.trySend(Request.Copy)
                    else -> return@setOnMenuItemClickListener false
                }

                true
            }

            show()
        }
    }

    private suspend fun requestSearch() {
        withContext(Dispatchers.Main) {
            coroutineScope {
                val binding = DialogSearchBinding
                    .inflate(context.layoutInflater, context.root, false)
                val adapter = newAdapter().apply { selecting = this@AppRoutingDesign.adapter.selecting }
                val dialog = FullScreenDialog(context)
                val filter = Channel<Unit>(Channel.CONFLATED)

                dialog.setContentView(binding.root)

                binding.surface = dialog.surface
                binding.mainList.applyLinearAdapter(context, adapter)
                binding.keywordView.addTextChangedListener { filter.trySend(Unit) }
                binding.closeView.setOnClickListener { dialog.dismiss() }

                searchAdapter = adapter
                refreshSearch = { filter.trySend(Unit) }

                dialog.setOnDismissListener {
                    searchAdapter = null
                    refreshSearch = null

                    cancel()
                }
                dialog.setOnShowListener { binding.keywordView.requestTextInput() }
                dialog.show()

                while (isActive) {
                    filter.receive()

                    val keyword = binding.keywordView.text?.toString()?.trim() ?: ""
                    val source = all
                    val found = if (keyword.isEmpty()) {
                        emptyList()
                    } else {
                        withContext(Dispatchers.Default) {
                            source.filter {
                                it.app.label.contains(keyword, ignoreCase = true) ||
                                        it.packageName.contains(keyword, ignoreCase = true)
                            }
                        }
                    }

                    adapter.patchDataSet(adapter::items, found, false, AppRouteItem::packageName)

                    delay(200)
                }
            }
        }
    }
}
