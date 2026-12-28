package com.github.kr328.clash.remote

import android.content.Context
import android.net.Uri
import com.github.kr328.clash.common.constants.Authorities
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.model.QuickNodes
import com.github.kr328.clash.service.StatusProvider
import kotlinx.serialization.json.Json

class StatusClient(private val context: Context) {
    private val uri: Uri
        get() {
            return Uri.Builder()
                .scheme("content")
                .authority(Authorities.STATUS_PROVIDER)
                .build()
        }

    fun currentProfile(): String? {
        return try {
            val result = context.contentResolver.call(
                uri,
                StatusProvider.METHOD_CURRENT_PROFILE,
                null,
                null
            )

            result?.getString("name")
        } catch (e: Exception) {
            Log.w("Query current profile: $e", e)

            null
        }
    }

    /** What the tile switches, or null when Clash does not run. */
    fun quick(): QuickNodes? {
        return try {
            context.contentResolver.call(uri, StatusProvider.METHOD_QUICK, null, null)
                ?.getString("quick")
                ?.let { Json.decodeFromString(QuickNodes.serializer(), it) }
        } catch (e: Exception) {
            Log.w("Query quick nodes: $e", e)

            null
        }
    }
}