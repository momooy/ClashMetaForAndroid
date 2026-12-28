package com.github.kr328.clash.log

/**
 * Takes out of a log what would let someone else use the user's servers: their
 * addresses, passwords, UUIDs and subscription links. Sites that were opened
 * stay, since routing cannot be checked without them.
 *
 * [secrets] are the values themselves, from the profiles on the phone; the
 * patterns catch what is not in a profile, such as a server's looked up address.
 */
class LogRedactor(secrets: List<String>) {
    private val values: Regex? = secrets
        .filter { it.length >= MIN_LENGTH }
        .sortedByDescending { it.length }
        .distinct()
        .takeIf { it.isNotEmpty() }
        ?.joinToString("|") { Regex.escape(it) }
        ?.toRegex(RegexOption.IGNORE_CASE)

    fun redact(line: String): String {
        var result = line

        if (values != null) result = values.replace(result, MASK)

        result = uuid.replace(result, MASK)
        // The path and the query of a link may be all it takes to read a subscription.
        result = link.replace(result) { "${it.groupValues[1]}${it.groupValues[2]}/$MASK" }
        // The same where the address up to the path was hidden, and no longer looks like a link.
        result = path.replace(result) { "${it.groupValues[1]}/$MASK" }
        // What a hidden name was looked up as.
        result = resolved.replace(result) { "${it.groupValues[1]}$MASK" }
        // An address being connected to is a node's, or that of a site the line names anyway.
        result = dialed.replace(result) { "${it.groupValues[1]}$MASK:${it.groupValues[3]}" }
        result = tailnet.replace(result, MASK)
        result = named.replace(result) { "${it.groupValues[1]}$MASK" }

        return result
    }

    companion object {
        const val MASK = "***"

        private const val MIN_LENGTH = 4
        private const val ADDRESS = "(\\d{1,3}(?:\\.\\d{1,3}){3}|\\[[0-9A-Fa-f:.]+(?:%\\w+)?])"

        private val uuid = Regex("[0-9A-Fa-f]{8}(-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}")
        private val link = Regex("([A-Za-z][A-Za-z0-9+.-]*://)(?:[^\\s/@\"']*@)?([^\\s/?#\"',\\]]+)[/?#][^\\s\"',\\]]+")
        private val path = Regex("(\\*\\*\\*(?::\\d{1,5})?)/[^\\s\"',\\])]+")
        private val dialed = Regex("((?:dial|connect|listen) (?:tcp|udp)[46]? |->)$ADDRESS:(\\d{1,5})")
        private val resolved = Regex("(\\*\\*\\*\\S* --> )(?:\\d{1,3}(?:\\.\\d{1,3}){3}|[0-9A-Fa-f:]*:[0-9A-Fa-f:]+)")
        // What tailscale writes: whose account it is, and keys.
        private val tailnet = Regex("tskey-[\\w-]+|(?<=login: )[^\\s@]+@[\\w.-]+")
        private val named = Regex(
            "((?:password|passwd|psk|uuid|token|secret|private-key|public-key|short-id|auth-key)[\"']?\\s*[:=]\\s*[\"']?)[^\\s\"',}]+",
            RegexOption.IGNORE_CASE
        )
    }
}
