package com.github.kr328.clash.design.util

import com.google.android.material.tabs.TabLayout

fun TabLayout.onSelected(selected: (Int) -> Unit) {
    addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
        override fun onTabSelected(tab: TabLayout.Tab) = selected(tab.position)
        override fun onTabUnselected(tab: TabLayout.Tab) = Unit
        override fun onTabReselected(tab: TabLayout.Tab) = Unit
    })
}
