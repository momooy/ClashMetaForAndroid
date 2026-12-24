package com.github.kr328.clash.service.usage

import android.content.Context
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.model.Usage
import com.github.kr328.clash.service.util.usageDir
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.*

/**
 * What went through each node for each app, one file a day: `usage/2026-12-24.json`.
 *
 * Only the background process writes. A file is replaced as a whole, so others
 * can read at any time.
 */
class UsageStore(private val directory: File) {
    constructor(context: Context) : this(context.usageDir)

    @Serializable
    private data class Day(val version: Int = VERSION, val usage: List<Usage> = emptyList())

    /** The days there is something of, the oldest first. */
    fun days(): List<String> = directory.list().orEmpty()
        .filter { FILE.matches(it) }
        .map { it.removeSuffix(SUFFIX) }
        .sorted()

    /** Empty for a day without usage, or one that cannot be read. */
    fun read(day: String): List<Usage> = try {
        load(day)
    } catch (e: Exception) {
        emptyList()
    }

    private fun load(day: String): List<Usage> {
        val file = fileOf(day)

        if (!file.exists()) return emptyList()

        val content = JSON.decodeFromString(Day.serializer(), file.readText())

        require(content.version <= VERSION) { "Version ${content.version}" }

        return content.usage
    }

    @Synchronized
    fun add(day: String, more: List<Usage>) {
        require(FILE.matches(day + SUFFIX)) { day }

        val before = try {
            load(day)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            Log.w("Usage of $day is damaged", e)

            fileOf(day).renameTo(File(directory, "damaged"))

            emptyList()
        }

        save(day, sum(before + more))
        prune()
    }

    private fun save(day: String, usage: List<Usage>) {
        directory.mkdirs()

        val temporary = File(directory, "tmp")

        temporary.outputStream().use {
            it.write(JSON.encodeToString(Day.serializer(), Day(usage = usage)).toByteArray())
            it.fd.sync()
        }

        if (!temporary.renameTo(fileOf(day))) {
            temporary.delete()

            throw IOException("Unable to save usage")
        }
    }

    /** Counted in files and not by date, as the phone's clock can be wrong for a while. */
    private fun prune() {
        days().dropLast(KEEP_DAYS).forEach { fileOf(it).delete() }
    }

    private fun fileOf(day: String) = File(directory, day + SUFFIX)

    companion object {
        private const val VERSION = 1
        private const val SUFFIX = ".json"
        private val FILE = Regex("""\d{4}-\d{2}-\d{2}\.json""")
        private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        /** A year and a month, so that a month can be compared with the same one a year ago. */
        const val KEEP_DAYS = 396

        /** Far more than there are apps and nodes; what comes on top is kept as one. */
        const val MAX_ENTRIES = 3000
        const val OTHER = "#other"

        fun sum(usage: List<Usage>): List<Usage> {
            val sums = LinkedHashMap<Pair<String, String>, Usage>()

            usage.forEach {
                val key = (it.node to it.app).takeIf { key -> key in sums || sums.size < MAX_ENTRIES } ?: (OTHER to "")
                val before = sums[key] ?: Usage(key.first, key.second, 0, 0)

                sums[key] = before.copy(upload = before.upload + it.upload, download = before.download + it.download)
            }

            return sums.values.toList()
        }

        /** The day of a moment where the phone is. */
        fun dayOf(time: Long): String {
            val calendar = Calendar.getInstance().apply { timeInMillis = time }

            return dayOf(calendar)
        }

        fun dayOf(calendar: Calendar): String = String.format(
            Locale.ROOT, "%04d-%02d-%02d",
            calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH) + 1, calendar.get(Calendar.DAY_OF_MONTH)
        )
    }
}
