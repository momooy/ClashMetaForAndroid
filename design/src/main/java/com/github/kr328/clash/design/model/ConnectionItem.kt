package com.github.kr328.clash.design.model

import android.graphics.drawable.Drawable
import com.github.kr328.clash.core.model.Connection

/** A row of the connections page. */
data class ConnectionItem(
    val connection: Connection,
    /** Null when the app is not known. */
    val icon: Drawable?,
    val title: String,
    val app: String,
    val exit: String,
    val rule: String,
    val traffic: String,
    /** It did not work, or nothing came back. */
    val trouble: Boolean = false,
)
