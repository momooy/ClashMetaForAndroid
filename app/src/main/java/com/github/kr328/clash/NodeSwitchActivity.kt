package com.github.kr328.clash

import android.content.DialogInterface
import android.content.res.Configuration
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.model.QuickNodes
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.model.DarkMode
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.util.withClash
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlin.coroutines.resume
import com.github.kr328.clash.R as AppR

/** Only a list of the nodes, from the tile and the notification, without the app behind it. */
class NodeSwitchActivity : AppCompatActivity(), CoroutineScope by MainScope() {
    override fun onCreate(savedInstanceState: Bundle?) {
        val night = when (UiStore(this).darkMode) {
            DarkMode.Auto -> resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                    Configuration.UI_MODE_NIGHT_YES
            DarkMode.ForceLight -> false
            DarkMode.ForceDark -> true
        }

        theme.applyStyle(if (night) R.style.AppThemeDark else R.style.AppThemeLight, true)
        theme.applyStyle(AppR.style.OverOtherApps, true)

        super.onCreate(savedInstanceState)

        launch {
            try {
                switch()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Switch node: $e", e)

                toast(e.message ?: e.toString())
            } finally {
                finish()
            }
        }
    }

    override fun onDestroy() {
        cancel()

        super.onDestroy()
    }

    private suspend fun switch() {
        while (true) {
            val quick = Json.decodeFromString(QuickNodes.serializer(), withClash { queryQuick() })

            if (quick.nodes.isEmpty()) return toast(getString(R.string.switch_node_none))

            val other = if (quick.groups.size > 1) getString(R.string.switch_node_group) else null

            when (val picked = pick(quick.group, quick.nodes, quick.now, other)) {
                CANCELLED -> return
                OTHER -> {
                    val group = pick(getString(R.string.switch_node_group), quick.groups, quick.group, null)

                    if (group >= 0) withClash { setQuickGroup(quick.groups[group]) }
                }
                else -> {
                    val node = quick.nodes[picked]
                    val done = node == quick.now || withClash { patchSelector(quick.group, node) }

                    return toast(getString(if (done) R.string.format_switched_to else R.string.format_not_switched_to, node))
                }
            }
        }
    }

    private suspend fun pick(title: String, names: List<String>, now: String, other: String?): Int =
        suspendCancellableCoroutine { answer ->
            fun with(result: Int) {
                if (answer.isActive) answer.resume(result)
            }

            val dialog = MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setSingleChoiceItems(names.toTypedArray(), names.indexOf(now)) { dialog: DialogInterface, index ->
                    with(index)
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel) { _, _ -> }
                .apply { if (other != null) setNeutralButton(other) { _, _ -> with(OTHER) } }
                .setOnDismissListener { with(CANCELLED) }
                .show()

            answer.invokeOnCancellation { dialog.dismiss() }
        }

    private fun toast(text: String) = Toast.makeText(applicationContext, text, Toast.LENGTH_SHORT).show()

    companion object {
        private const val CANCELLED = -1
        private const val OTHER = -2
    }
}
