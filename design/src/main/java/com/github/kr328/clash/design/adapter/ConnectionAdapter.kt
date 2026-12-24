package com.github.kr328.clash.design.adapter

import android.content.Context
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.design.databinding.AdapterConnectionBinding
import com.github.kr328.clash.design.model.ConnectionItem
import com.github.kr328.clash.design.util.layoutInflater

class ConnectionAdapter(
    private val context: Context,
    private val clicked: (ConnectionItem) -> Unit,
) : RecyclerView.Adapter<ConnectionAdapter.Holder>() {
    class Holder(val binding: AdapterConnectionBinding) : RecyclerView.ViewHolder(binding.root)

    var items: List<ConnectionItem> = emptyList()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        return Holder(AdapterConnectionBinding.inflate(context.layoutInflater, parent, false))
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val current = items[position]

        holder.binding.apply {
            item = current
            root.setOnClickListener { clicked(current) }
            executePendingBindings()
        }
    }

    override fun getItemCount(): Int = items.size
}
