package com.github.kr328.clash.design.adapter

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.databinding.AdapterUsageBinding
import com.github.kr328.clash.design.databinding.AdapterUsageHeaderBinding
import com.github.kr328.clash.design.model.UsageHeader
import com.github.kr328.clash.design.model.UsageItem
import com.github.kr328.clash.design.util.layoutInflater

class UsageAdapter(
    private val context: Context,
    private val clicked: (UsageItem.Row) -> Unit,
) : RecyclerView.Adapter<UsageAdapter.Holder>() {
    class Holder(root: View, val row: AdapterUsageBinding?) : RecyclerView.ViewHolder(root)

    var items: List<UsageItem> = emptyList()

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        is UsageItem.Section -> 0
        is UsageItem.Row -> 1
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder = if (viewType == 0) {
        Holder(context.layoutInflater.inflate(R.layout.adapter_usage_section, parent, false), null)
    } else {
        AdapterUsageBinding.inflate(context.layoutInflater, parent, false).let { Holder(it.root, it) }
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        when (val current = items[position]) {
            is UsageItem.Section -> (holder.itemView as TextView).text = current.title
            is UsageItem.Row -> holder.row!!.apply {
                item = current
                root.setOnClickListener { clicked(current) }
                executePendingBindings()
            }
        }
    }

    override fun getItemCount(): Int = items.size
}

class UsageHeaderAdapter(
    private val context: Context,
    private val stepped: (Int) -> Unit,
) : RecyclerView.Adapter<UsageHeaderAdapter.Holder>() {
    class Holder(val binding: AdapterUsageHeaderBinding) : RecyclerView.ViewHolder(binding.root)

    var header: UsageHeader? = null
        set(value) {
            if (field == value) return

            val before = field

            field = value

            if (before == null) notifyItemInserted(0) else notifyItemChanged(0)
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        return Holder(AdapterUsageHeaderBinding.inflate(context.layoutInflater, parent, false))
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val current = header ?: return

        holder.binding.apply {
            header = current
            earlierView.show(current.hasEarlier) { stepped(-1) }
            laterView.show(current.hasLater) { stepped(1) }
            executePendingBindings()
        }
    }

    private fun View.show(on: Boolean, clicked: () -> Unit) {
        visibility = if (on) View.VISIBLE else View.INVISIBLE
        setOnClickListener { clicked() }
    }

    override fun getItemCount(): Int = if (header == null) 0 else 1
}
