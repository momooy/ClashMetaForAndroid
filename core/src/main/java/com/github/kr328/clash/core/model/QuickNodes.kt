package com.github.kr328.clash.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What the notification and the tile switch (tunnel/quick.go). [group] is empty when there is nothing to choose in. */
@Serializable
data class QuickNodes(
    @SerialName("group") val group: String = "",
    @SerialName("now") val now: String = "",
    @SerialName("nodes") val nodes: List<String> = emptyList(),
    @SerialName("groups") val groups: List<String> = emptyList(),
) {
    fun toJson(): String = Json.encodeToString(serializer(), this)

    companion object {
        fun fromJson(json: String): QuickNodes = Json.decodeFromString(serializer(), json)
    }
}
