package com.github.kr328.clash.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** What the notification and the tile switch (tunnel/quick.go). [group] is empty when there is nothing to choose in. */
@Serializable
data class QuickNodes(
    @SerialName("group") val group: String = "",
    @SerialName("now") val now: String = "",
    @SerialName("nodes") val nodes: List<String> = emptyList(),
    @SerialName("groups") val groups: List<String> = emptyList(),
)
