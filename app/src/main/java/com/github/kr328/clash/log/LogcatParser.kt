package com.github.kr328.clash.log

import com.github.kr328.clash.core.model.LogMessage
import java.util.*

/** Reads what [LogcatWriter] writes. A message of several lines gives a message for each. */
class LogcatParser {
    private var time = Date(0)
    private var level = LogMessage.Level.Unknown

    fun parse(line: String): LogMessage? {
        if (line.isBlank() || line.startsWith("#")) return null

        val head = pattern.matchEntire(line)
        val named = head?.let { h -> LogMessage.Level.values().firstOrNull { it.name == h.groupValues[2] } }

        if (head == null || named == null) return LogMessage(level, line.trim(), time)

        time = Date(head.groupValues[1].toLong())
        level = named

        return LogMessage(level, head.groupValues[3], time)
    }

    companion object {
        private val pattern = Regex("(\\d{1,18}):([A-Za-z]+):(.*)")
    }
}
