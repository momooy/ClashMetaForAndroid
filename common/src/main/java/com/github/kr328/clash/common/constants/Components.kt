package com.github.kr328.clash.common.constants

import android.content.ComponentName
import com.github.kr328.clash.common.util.packageName

object Components {
    private const val componentsPackageName = "com.github.kr328.clash"

    val MAIN_ACTIVITY = ComponentName(packageName, "$componentsPackageName.MainActivity")
    val PROPERTIES_ACTIVITY = ComponentName(packageName, "$componentsPackageName.PropertiesActivity")
    val NODE_SWITCH_ACTIVITY = ComponentName(packageName, "$componentsPackageName.NodeSwitchActivity")
    val LOGIN_ACTIVITY = ComponentName(packageName, "$componentsPackageName.LoginActivity")
    val SERVER_TRAFFIC_ACTIVITY = ComponentName(packageName, "$componentsPackageName.ServerTrafficActivity")
}