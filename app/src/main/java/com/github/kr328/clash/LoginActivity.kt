package com.github.kr328.clash

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PersistableBundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.model.Login
import com.github.kr328.clash.design.R
import com.github.kr328.clash.util.applyOverOtherApps
import com.github.kr328.clash.util.withClash
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.*

/** The link at which the user lets a tailscale node into their network, from the notification and the main page. */
class LoginActivity : AppCompatActivity(), CoroutineScope by MainScope() {
    override fun onCreate(savedInstanceState: Bundle?) {
        applyOverOtherApps()

        super.onCreate(savedInstanceState)

        launch {
            try {
                // The one that is good now, not the one of when the notification came.
                val login = Login.listFromJson(withClash { queryLogins() }).firstOrNull()

                if (login != null) return@launch show(login)

                toast(R.string.login_none)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Login: $e", e)
            }

            finish()
        }
    }

    // Whoever comes back later gets the link of then.
    override fun onStop() {
        super.onStop()

        if (!isChangingConfigurations) finish()
    }

    override fun onDestroy() {
        cancel()

        super.onDestroy()
    }

    private fun show(login: Login) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.tailscale_needs_login)
            .setMessage(getString(R.string.format_login_text, login.name, login.url))
            .setPositiveButton(R.string.login_open) { _, _ -> open(login.url) }
            .setNeutralButton(R.string.login_copy) { _, _ -> copy(login.url) }
            .setNegativeButton(R.string.cancel) { _, _ -> }
            .setOnDismissListener { finish() }
            .show()
    }

    private fun open(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            toast(R.string.login_no_browser)
        }
    }

    private fun copy(url: String) {
        val clip = ClipData.newPlainText("tailscale", url)

        // Android 13 shows what was copied, but not this.
        clip.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }

        getSystemService<ClipboardManager>()?.setPrimaryClip(clip)

        toast(R.string.login_copied)
    }

    private fun toast(text: Int) = Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()
}
