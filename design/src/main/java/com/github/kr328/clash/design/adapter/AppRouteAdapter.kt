package com.github.kr328.clash.design.adapter

import android.content.Context
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.design.databinding.AdapterAppRouteBinding
import com.github.kr328.clash.design.model.AppRouteItem
import com.github.kr328.clash.design.model.RouteStatus
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.resolveThemedColor

class AppRouteAdapter(
    private val context: Context,
    private val selected: Set<String>,
    private val clicked: (AppRouteItem) -> Unit,
    private val longClicked: (AppRouteItem) -> Unit,
) : RecyclerView.Adapter<AppRouteAdapter.Holder>() {
    class Holder(val binding: AdapterAppRouteBinding) : RecyclerView.ViewHolder(binding.root)

    private val colorSet = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
    private val colorBroken = context.resolveThemedColor(com.google.android.material.R.attr.colorError)
    private val colorPlain = context.resolveThemedColor(com.google.android.material.R.attr.colorOnSurface)

    var items: List<AppRouteItem> = emptyList()
    var selecting: Boolean = false

    fun rebindAll() {
        notifyItemRangeChanged(0, itemCount)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        return Holder(AdapterAppRouteBinding.inflate(context.layoutInflater, parent, false))
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val current = items[position]

        holder.binding.apply {
            item = current
            selecting = this@AppRouteAdapter.selecting
            selected = current.packageName in this@AppRouteAdapter.selected
            statusColor = when (current.status) {
                RouteStatus.Set -> colorSet
                RouteStatus.Broken -> colorBroken
                RouteStatus.Follow, RouteStatus.Bypassed -> colorPlain
            }
            root.setOnClickListener { clicked(current) }
            root.setOnLongClickListener {
                longClicked(current)

                true
            }
            executePendingBindings()
        }
    }

    override fun getItemCount(): Int = items.size
}
