package com.github.kr328.clash.service.komari

import com.github.kr328.clash.common.log.Log
import kotlinx.serialization.Serializable
import java.io.File

/** What is set up, what the last look brought and what was said of it. */
@Serializable
data class KomariData(
    val state: KomariState = KomariState(),
    val key: String = "",
    /** By the id of the server, in place of Komari's. */
    val limits: Map<String, KomariLimit> = emptyMap(),
    val said: Map<String, KomariSaid> = emptyMap(),
)

/**
 * One file, with the key in it as the passwords of the nodes are in the profiles:
 * only the app can read it, and it is in no backup, of the app's or of Android's.
 */
class KomariStore(private val file: File) {
    fun load(): KomariData {
        if (!file.exists()) return KomariData()

        return try {
            KomariJson.decodeFromString(KomariData.serializer(), file.readText())
        } catch (e: Exception) {
            // Not the exception: its text has a piece of the file in it.
            Log.w("The settings for Komari cannot be read: ${e.javaClass.simpleName}")

            KomariData()
        }
    }

    fun save(data: KomariData) {
        if (data.state.url.isEmpty()) {
            file.delete()

            return
        }

        val temporary = File(file.path + ".tmp")

        temporary.writeText(KomariJson.encodeToString(KomariData.serializer(), data))

        if (!temporary.renameTo(file)) {
            file.delete()
            temporary.renameTo(file)
        }
    }
}
