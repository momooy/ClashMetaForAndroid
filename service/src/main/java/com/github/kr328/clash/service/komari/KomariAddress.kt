package com.github.kr328.clash.service.komari

import java.net.URI

object KomariAddress {
    /** Pages of Komari that a user may have copied the address from. */
    private val pages = listOf("/admin", "/instance", "/login", "/dashboard", "/api")

    /** The address to ask at, or null when [typed] is none. https unless http is written out. */
    fun of(typed: String): String? {
        val text = typed.trim()
        val full = if (text.contains("://")) text else "https://$text"
        val uri = try {
            URI(full)
        } catch (e: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase()

        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrEmpty() || uri.rawUserInfo != null) return null
        if (uri.port != -1 && uri.port !in 1..65535) return null

        var path = uri.rawPath.orEmpty()

        pages.forEach { page ->
            val at = path.indexOf(page)

            if (at >= 0 && (path.length == at + page.length || path[at + page.length] == '/')) path = path.take(at)
        }

        val port = if (uri.port == -1) "" else ":${uri.port}"

        return "$scheme://${uri.host.lowercase()}$port${path.trimEnd('/')}"
    }

    fun host(url: String): String = try {
        URI(url).host.orEmpty().trim('[', ']')
    } catch (e: Exception) {
        ""
    }
}
