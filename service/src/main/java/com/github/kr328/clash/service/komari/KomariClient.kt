package com.github.kr328.clash.service.komari

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

class KomariException(val failure: KomariFailure, message: String = "") : IOException(message)

/** What one look brought. */
data class KomariReport(val servers: List<KomariServer>, val version: String, val rights: KomariRights)

/**
 * Asks a Komari for what its own page shows: the servers with their limits, and
 * what went through each. Nothing is changed there.
 */
class KomariClient(private val url: String, private val key: String) {
    fun look(): KomariReport {
        val answers = rpc("common:getMe", "common:getVersion", "common:getNodesLatestStatus")
        val me = answers[0].result()

        // Without a login it may still show some servers, but the key is then a wrong one.
        if (key.isNotEmpty() && me["logged_in"]?.jsonPrimitive?.booleanOrNull != true) {
            throw KomariException(KomariFailure.KeyRefused)
        }

        val version = answers[1].result()["version"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val servers = KomariParser.servers(request("/api/nodes", null), answers[2].result())

        return KomariReport(servers, version, if (key.isEmpty()) KomariRights.Unknown else rights(version))
    }

    /**
     * Komari does not tell what a key may do. Before 1.7.0 all of them could do
     * everything. After that, two questions that change nothing are tried, each of
     * a right that reading the servers does not need.
     */
    private fun rights(version: String): KomariRights {
        if (KomariParser.before(version, 1, 7)) return KomariRights.Everything

        val answers = try {
            rpc("admin:getLastRunVersion", "admin:terminalList")
        } catch (e: IOException) {
            return KomariRights.Unknown
        }

        return when {
            answers.any { it.error == null } -> KomariRights.More
            answers.all { it.error!!.code == Answer.DENIED } -> KomariRights.ReadOnly
            else -> KomariRights.Unknown
        }
    }

    @Serializable
    private data class RpcError(val code: Int = 0, val message: String = "")

    private class Answer(val value: JsonElement?, val error: RpcError?) {
        fun result(): JsonObject {
            if (error != null) {
                throw KomariException(
                    when (error.code) {
                        DENIED -> KomariFailure.KeyRefused
                        NO_METHOD -> KomariFailure.NotKomari
                        else -> KomariFailure.Other
                    },
                    error.message
                )
            }

            return value as? JsonObject ?: throw KomariException(KomariFailure.NotKomari)
        }

        companion object {
            const val DENIED = -32041
            const val NO_METHOD = -32601
        }
    }

    /** Asks all of [methods] at once, and has the answers in the same order. */
    private fun rpc(vararg methods: String): List<Answer> {
        val body = buildJsonArray {
            methods.forEachIndexed { id, method ->
                addJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id + 1)
                    put("method", method)
                    putJsonObject("params") {}
                }
            }
        }
        val answer = KomariParser.parse(request("/api/rpc2", body.toString()))

        // A refusal of the whole comes as one.
        if (answer is JsonObject) Answer(null, errorOf(answer) ?: RpcError()).result()

        val byId = (answer as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .associateBy { (it["id"] as? JsonPrimitive)?.intOrNull }

        return List(methods.size) {
            val one = byId[it + 1] ?: throw KomariException(KomariFailure.NotKomari)

            Answer(one["result"], errorOf(one))
        }
    }

    private fun errorOf(answer: JsonObject): RpcError? = (answer["error"] as? JsonObject)?.let {
        RpcError(
            (it["code"] as? JsonPrimitive)?.intOrNull ?: 0,
            (it["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        )
    }

    private fun request(path: String, body: String?): String {
        val connection = try {
            URL(url + path).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw KomariException(KomariFailure.Unreachable, e.message.orEmpty())
        }

        try {
            connection.connectTimeout = TIMEOUT
            connection.readTimeout = TIMEOUT
            connection.useCaches = false
            // Followed, the key could go to another server, or from https to http.
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "ClashMetaForAndroid")
            if (key.isNotEmpty()) connection.setRequestProperty("Authorization", "Bearer $key")

            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }

            return when (val code = connection.responseCode) {
                in 200..299 -> connection.inputStream.use { it.readText(MAX_ANSWER) }
                in 300..399 -> throw KomariException(KomariFailure.Moved)
                401, 403 -> throw KomariException(KomariFailure.KeyRefused)
                404, 405 -> throw KomariException(KomariFailure.NotKomari)
                else -> throw KomariException(KomariFailure.Other, "HTTP $code")
            }
        } catch (e: KomariException) {
            throw e
        } catch (e: IOException) {
            // The text of the system's names the host and the port, which is the user's own to see.
            throw KomariException(KomariFailure.Unreachable, e.message.orEmpty())
        } finally {
            connection.disconnect()
        }
    }

    private fun InputStream.readText(max: Int): String {
        val buffer = ByteArray(64 * 1024)
        val text = ByteArrayOutputStream()

        while (true) {
            val read = read(buffer)

            if (read < 0) return text.toString("UTF-8")
            if (text.size() + read > max) throw KomariException(KomariFailure.NotKomari)

            text.write(buffer, 0, read)
        }
    }

    companion object {
        private const val TIMEOUT = 15_000
        private const val MAX_ANSWER = 4 * 1024 * 1024
    }
}
