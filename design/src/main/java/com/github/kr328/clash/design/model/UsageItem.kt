package com.github.kr328.clash.design.model

import android.graphics.drawable.Drawable

/** The top of the usage page. */
data class UsageHeader(
    val period: String,
    val total: String,
    /** How much of it went through nodes, and how much did not. */
    val split: String,
    val note: String,
    val hasEarlier: Boolean,
    val hasLater: Boolean,
)

sealed class UsageItem {
    data class Section(val title: String) : UsageItem()

    data class Row(
        /** What it stands for: a node, an app or a day. */
        val kind: Kind,
        val key: String,
        val icon: Drawable?,
        val name: String,
        val total: String,
        val split: String,
        /** Of the largest in its section, in thousandths. */
        val share: Int,
    ) : UsageItem()

    enum class Kind { Node, App, Day }
}
