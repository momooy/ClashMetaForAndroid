package com.github.kr328.clash.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** A tailscale node that can only be used after a login at [url] (tailnet/tailnet.go). */
@Serializable
data class Login(
    @SerialName("name") val name: String,
    @SerialName("url") val url: String,
) {
    companion object {
        fun listFromJson(json: String): List<Login> =
            Json.decodeFromString(ListSerializer(serializer()), json)

        fun listToJson(logins: List<Login>): String =
            Json.encodeToString(ListSerializer(serializer()), logins)
    }
}
