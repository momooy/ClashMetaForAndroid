package com.github.kr328.clash.service

import android.content.Context
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.QuickNodes
import com.github.kr328.clash.service.data.Selection
import com.github.kr328.clash.service.data.SelectionDao
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.sendNodeSelected

/**
 * The switch from one node to another that the notification, the tile and the
 * proxy page have in common. It is remembered as the choice in that group; the
 * exits set for single apps and sites come before the group and stay.
 */
object QuickSwitch {
    /** How many nodes the notification offers by name. Android shows three buttons. */
    private const val BUTTONS = 3

    fun query(context: Context): QuickNodes {
        if (!StatusProvider.serviceRunning) return QuickNodes()

        val store = ServiceStore(context)

        return Clash.queryQuick(store.activeProfile?.let(store::quickGroup).orEmpty())
    }

    fun select(context: Context, group: String, node: String): Boolean {
        if (!Clash.patchSelector(group, node)) return false

        ServiceStore(context).activeProfile?.let { SelectionDao().setSelected(Selection(it, group, node)) }

        context.sendNodeSelected()

        return true
    }

    /** The nodes to offer beside the one in use, and whether that leaves any out. */
    fun offered(quick: QuickNodes): Pair<List<String>, Boolean> {
        val others = quick.nodes - quick.now

        return if (others.size <= BUTTONS) others to false else others.take(BUTTONS - 1) to true
    }
}
