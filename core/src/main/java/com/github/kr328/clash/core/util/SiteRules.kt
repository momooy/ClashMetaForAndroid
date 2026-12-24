package com.github.kr328.clash.core.util

import com.github.kr328.clash.core.model.SiteRoute
import java.net.IDN
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Turns what people type or paste into what a rule can hold, and refuses the
 * rest. The core checks once more (routing.CheckSite).
 */
object SiteRules {
    private val packageName = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*")
    private val label = Regex("[a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?")
    private val ipv4 = Regex("(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}")
    private val ipv6 = Regex("[0-9A-Fa-f:]*:[0-9A-Fa-f:]*")
    private val scheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")

    fun isPackage(name: String): Boolean {
        return name.length <= 255 && packageName.matches(name)
    }

    /** The value in its normal form, or null when it cannot be a rule of [type]. */
    fun normalize(type: SiteRoute.Type, input: String): String? {
        return when (type) {
            SiteRoute.Type.Cidr -> normalizeCidr(input.trim())
            else -> normalizeDomain(input.trim())
        }
    }

    /** Says whether [input] is an address, which a domain rule cannot hold. */
    fun isAddress(input: String): Boolean {
        return normalizeCidr(input.trim().replace(scheme, "").trimEnd('/')) != null
    }

    private fun normalizeDomain(input: String): String? {
        val host = input
            .replace(scheme, "")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('@')
            .replace(Regex(":\\d{1,5}$"), "")
            .removePrefix("*.")
            .removePrefix("+.")
            .trim('.')

        val ascii = try {
            IDN.toASCII(host).lowercase()
        } catch (e: Exception) {
            return null
        }

        if (ascii.isEmpty() || ascii.length > 253 || ipv4.matches(ascii)) return null
        if (!ascii.split('.').all(label::matches)) return null

        return ascii
    }

    private fun normalizeCidr(input: String): String? {
        val address = input.substringBefore('/')
        val v6 = when {
            ipv4.matches(address) -> false
            isIPv6(address) -> true
            else -> return null
        }
        val max = if (v6) 128 else 32
        val bits = if ('/' in input) {
            input.substringAfter('/').takeIf { it.length in 1..3 && it.all { c -> c in '0'..'9' } }
                ?.toInt()?.takeIf { it <= max } ?: return null
        } else {
            max
        }

        return "${address.lowercase()}/$bits"
    }

    private fun isIPv6(address: String): Boolean {
        // With a colon in it and nothing but hex, this never asks a DNS server.
        if (!ipv6.matches(address)) return false

        return try {
            InetAddress.getByName(address) is Inet6Address
        } catch (e: Exception) {
            false
        }
    }
}
