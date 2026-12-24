package com.github.kr328.clash.design.adapter

import android.content.Context
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.core.model.SiteRoute
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.databinding.AdapterSiteRouteBinding
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.resolveThemedColor

class SiteRouteAdapter(
    private val context: Context,
    private val clicked: (Item) -> Unit,
    private val switched: (SiteRoute, Boolean) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    sealed class Item {
        data class Section(val text: String) : Item()
        data class Site(val route: SiteRoute, val summary: String, val broken: Boolean) : Item()
        data class Group(val name: String, val summary: String) : Item()
    }

    class SectionHolder(val view: TextView) : RecyclerView.ViewHolder(view)
    class RowHolder(val binding: AdapterSiteRouteBinding) : RecyclerView.ViewHolder(binding.root)

    private val colorBroken = context.resolveThemedColor(com.google.android.material.R.attr.colorError)
    private val colorPlain = context.resolveThemedColor(com.google.android.material.R.attr.colorOnSurface)

    var items: List<Item> = emptyList()

    override fun getItemViewType(position: Int): Int {
        return if (items[position] is Item.Section) 0 else 1
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return if (viewType == 0) {
            SectionHolder(context.layoutInflater.inflate(R.layout.adapter_notice, parent, false) as TextView)
        } else {
            RowHolder(AdapterSiteRouteBinding.inflate(context.layoutInflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val current = items[position]) {
            is Item.Section -> (holder as SectionHolder).view.apply {
                text = current.text
                isClickable = false
                isFocusable = false
            }
            is Item.Site -> (holder as RowHolder).binding.apply {
                titleText = current.route.value
                summaryText = current.summary
                summaryColor = if (current.broken) colorBroken else colorPlain
                switchable = true
                root.alpha = if (current.route.enabled) 1f else 0.6f
                root.setOnClickListener { clicked(current) }
                switchView.setOnCheckedChangeListener(null)
                switchView.isChecked = current.route.enabled
                switchView.setOnCheckedChangeListener { _, checked -> switched(current.route, checked) }
                executePendingBindings()
            }
            is Item.Group -> (holder as RowHolder).binding.apply {
                titleText = current.name
                summaryText = current.summary
                summaryColor = colorPlain
                switchable = false
                root.alpha = 1f
                root.setOnClickListener { clicked(current) }
                switchView.setOnCheckedChangeListener(null)
                executePendingBindings()
            }
        }
    }

    override fun getItemCount(): Int = items.size
}
