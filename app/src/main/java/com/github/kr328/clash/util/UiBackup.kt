package com.github.kr328.clash.util

import android.content.Context
import android.content.pm.PackageManager
import com.github.kr328.clash.RestartReceiver
import com.github.kr328.clash.common.util.componentName
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.design.model.AppInfoSort
import com.github.kr328.clash.design.model.DarkMode
import com.github.kr328.clash.design.store.UiStore
import org.json.JSONException
import org.json.JSONObject

/**
 * The app's own settings in a backup. Hiding the icon is left out: on another
 * phone nobody would expect the app to vanish.
 */
object UiBackup {
    fun export(context: Context, store: UiStore): String = JSONObject()
        .put("enableVpn", store.enableVpn)
        .put("darkMode", store.darkMode.name)
        .put("hideFromRecents", store.hideFromRecents)
        .put("proxyExcludeNotSelectable", store.proxyExcludeNotSelectable)
        .put("proxyLine", store.proxyLine)
        .put("proxySort", store.proxySort.name)
        .put("accessControlSort", store.accessControlSort.name)
        .put("accessControlReverse", store.accessControlReverse)
        .put("accessControlSystemApp", store.accessControlSystemApp)
        .put("autoRestart", context.autoRestart)
        .toString()

    fun import(context: Context, store: UiStore, json: String) {
        val values = try {
            JSONObject(json)
        } catch (e: JSONException) {
            return
        }

        store.enableVpn = values.optBoolean("enableVpn", store.enableVpn)
        store.darkMode = values.enum("darkMode", store.darkMode)
        store.hideFromRecents = values.optBoolean("hideFromRecents", store.hideFromRecents)
        store.proxyExcludeNotSelectable = values.optBoolean("proxyExcludeNotSelectable", store.proxyExcludeNotSelectable)
        store.proxyLine = values.optInt("proxyLine", store.proxyLine).coerceIn(1, 3)
        store.proxySort = values.enum("proxySort", store.proxySort)
        store.accessControlSort = values.enum("accessControlSort", store.accessControlSort)
        store.accessControlReverse = values.optBoolean("accessControlReverse", store.accessControlReverse)
        store.accessControlSystemApp = values.optBoolean("accessControlSystemApp", store.accessControlSystemApp)

        context.autoRestart = values.optBoolean("autoRestart", context.autoRestart)
    }

    /** Kept by Android, as whether the receiver of the boot message is enabled (AppSettingsActivity). */
    private var Context.autoRestart: Boolean
        get() = packageManager.getComponentEnabledSetting(RestartReceiver::class.componentName) ==
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        set(value) = packageManager.setComponentEnabledSetting(
            RestartReceiver::class.componentName,
            if (value) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP,
        )

    private inline fun <reified T : Enum<T>> JSONObject.enum(key: String, current: T): T {
        val name = optString(key)

        return enumValues<T>().firstOrNull { it.name == name } ?: current
    }
}
