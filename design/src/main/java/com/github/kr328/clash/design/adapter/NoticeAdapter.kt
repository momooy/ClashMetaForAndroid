package com.github.kr328.clash.design.adapter

import android.content.Context
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.util.layoutInflater

/** Lines above a list: what the user should know before changing something in it. */
class NoticeAdapter(private val context: Context) : RecyclerView.Adapter<NoticeAdapter.Holder>() {
    class Holder(val view: TextView) : RecyclerView.ViewHolder(view)
    class Notice(val text: CharSequence, val action: (() -> Unit)? = null)

    var notices: List<Notice> = emptyList()
        set(value) {
            // Lists that refresh by themselves would lose a tap or their place.
            if (value.map { it.text.toString() } == field.map { it.text.toString() }) return

            notifyItemRangeRemoved(0, field.size)
            field = value
            notifyItemRangeInserted(0, field.size)
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        return Holder(context.layoutInflater.inflate(R.layout.adapter_notice, parent, false) as TextView)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val current = notices[position]

        holder.view.text = current.text
        holder.view.setOnClickListener { current.action?.invoke() }
        holder.view.isClickable = current.action != null
        holder.view.isFocusable = current.action != null
    }

    override fun getItemCount(): Int = notices.size
}
