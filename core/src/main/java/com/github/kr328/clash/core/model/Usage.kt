package com.github.kr328.clash.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** What [app] sent and received through [node], in bytes (tunnel/recorder.go). */
@Serializable
data class Usage(
    @SerialName("node") val node: String,
    /** The package, the sharedUserId of several, [CORE] or empty when not known. */
    @SerialName("app") val app: String,
    @SerialName("upload") val upload: Long,
    @SerialName("download") val download: Long,
) {
    val total: Long
        get() = upload + download

    companion object {
        /** Connections of the core itself, such as updates of subscriptions. */
        const val CORE = "#core"
    }
}
