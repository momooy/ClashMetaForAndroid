package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import androidx.recyclerview.widget.ConcatAdapter
import com.github.kr328.clash.design.adapter.UsageAdapter
import com.github.kr328.clash.design.adapter.UsageHeaderAdapter
import com.github.kr328.clash.design.databinding.DesignUsageBinding
import com.github.kr328.clash.design.model.UsageHeader
import com.github.kr328.clash.design.model.UsageItem
import com.github.kr328.clash.design.util.*
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class UsageDesign(context: Context) : Design<UsageDesign.Request>(context) {
    sealed class Request {
        data class ShowMonths(val months: Boolean) : Request()
        data class Step(val by: Int) : Request()
        data class Open(val row: UsageItem.Row) : Request()
    }

    private val binding = DesignUsageBinding
        .inflate(context.layoutInflater, context.root, false)

    private val header = UsageHeaderAdapter(context) { requests.trySend(Request.Step(it)) }
    private val adapter = UsageAdapter(context) { requests.trySend(Request.Open(it)) }

    override val root: View
        get() = binding.root

    suspend fun patch(header: UsageHeader, items: List<UsageItem>) {
        withContext(Dispatchers.Main) {
            this@UsageDesign.header.header = header
        }

        adapter.patchDataSet(adapter::items, items, false) {
            when (it) {
                is UsageItem.Section -> it.title
                is UsageItem.Row -> it.kind to it.key
            }
        }
    }

    suspend fun showMonths(months: Boolean) {
        withContext(Dispatchers.Main) {
            binding.tabLayoutView.apply { selectTab(getTabAt(if (months) 1 else 0)) }
            binding.mainList.recyclerList.scrollToPosition(0)
        }
    }

    suspend fun showDetails(title: String, details: String) {
        withContext(Dispatchers.Main) {
            MaterialAlertDialogBuilder(context)
                .setTitle(title)
                .setMessage(details)
                .setPositiveButton(R.string.ok) { _, _ -> }
                .show()
        }
    }

    init {
        binding.self = this

        binding.activityBarLayout.applyFrom(context)

        binding.mainList.recyclerList.also {
            it.bindAppBarElevation(binding.activityBarLayout)
            it.applyLinearAdapter(context, ConcatAdapter(header, adapter))
            it.itemAnimator = null
        }

        binding.tabLayoutView.onSelected { requests.trySend(Request.ShowMonths(it == 1)) }
    }
}
