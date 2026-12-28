package com.github.kr328.clash.util

import android.app.Activity
import android.content.res.Configuration
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.model.DarkMode
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.R as AppR

/** Has the activity show only a dialog, over what was there, in the app's colours. To be called first in onCreate. */
fun Activity.applyOverOtherApps() {
    val night = when (UiStore(this).darkMode) {
        DarkMode.Auto -> resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
        DarkMode.ForceLight -> false
        DarkMode.ForceDark -> true
    }

    theme.applyStyle(if (night) R.style.AppThemeDark else R.style.AppThemeLight, true)
    theme.applyStyle(AppR.style.OverOtherApps, true)
}
