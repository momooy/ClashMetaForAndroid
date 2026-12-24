package com.github.kr328.clash.log

import android.content.Context
import com.github.kr328.clash.core.model.LogMessage
import com.github.kr328.clash.design.model.LogFile
import com.github.kr328.clash.util.logsDir
import java.io.BufferedReader
import java.io.FileReader

class LogcatReader(context: Context, file: LogFile) : AutoCloseable {
    private val reader = BufferedReader(FileReader(context.logsDir.resolve(file.fileName)))
    private val parser = LogcatParser()

    override fun close() {
        reader.close()
    }

    /** The newest [limit] messages. */
    fun readLast(limit: Int): List<LogMessage> {
        val messages = ArrayDeque<LogMessage>()

        forEach {
            if (messages.size >= limit) messages.removeFirst()

            messages.addLast(it)
        }

        return messages.toList()
    }

    fun forEach(block: (LogMessage) -> Unit) {
        reader.lineSequence().mapNotNull(parser::parse).forEach(block)
    }
}
