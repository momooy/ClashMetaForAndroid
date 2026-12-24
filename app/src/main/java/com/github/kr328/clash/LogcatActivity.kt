package com.github.kr328.clash

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.net.Uri
import android.os.IBinder
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import com.github.kr328.clash.common.compat.startForegroundServiceCompat
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.common.util.fileName
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.common.util.setFileName
import com.github.kr328.clash.core.model.decodeStrings
import com.github.kr328.clash.design.LogcatDesign
import com.github.kr328.clash.design.component.requestConfirm
import com.github.kr328.clash.design.dialog.withModelProgressBar
import com.github.kr328.clash.design.model.LogFile
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.log.LogShare
import com.github.kr328.clash.log.LogcatFilter
import com.github.kr328.clash.log.LogcatReader
import com.github.kr328.clash.util.logsDir
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.OutputStreamWriter
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import com.github.kr328.clash.design.R

class LogcatActivity : BaseActivity<LogcatDesign>() {
    private var conn: ServiceConnection? = null

    override suspend fun main() {
        val fileName = intent?.fileName

        if (fileName != null) {
            val file = LogFile.parseFromFileName(fileName) ?: return showInvalid()

            return mainLocalFile(file)
        }

        return mainStreaming()
    }

    private suspend fun mainLocalFile(file: LogFile) {
        val messages = try {
            withContext(Dispatchers.IO) {
                LogcatReader(this@LogcatActivity, file).use { it.readLast(MAX_SHOWN) }
            }
        } catch (e: Exception) {
            Log.e("Fail to read log file ${file.fileName}: ${e.message}")
            return showInvalid()
        }

        val design = LogcatDesign(this, false)

        setContentDesign(design)

        design.patchMessages(messages)

        // Straight from a capture: sharing is what it was made for.
        if (intent.getBooleanExtra(EXTRA_SHARE, false)) {
            intent.removeExtra(EXTRA_SHARE)

            design.requests.trySend(LogcatDesign.Request.Share)
        }

        var deleted = false

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    if (it == Event.ActivityStart && !deleted) {
                        deleted = withContext(Dispatchers.IO) { LogShare.isDeleted(this@LogcatActivity, file) }

                        if (deleted) design.showDeleted()
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        LogcatDesign.Request.Delete -> {
                            withContext(Dispatchers.IO) {
                                logsDir.resolve(file.fileName).delete()
                            }

                            finish()
                        }
                        LogcatDesign.Request.Export -> design.export(file)
                        LogcatDesign.Request.Share -> design.share(file)
                        LogcatDesign.Request.Restore -> {
                            deleted = !withContext(Dispatchers.IO) { LogShare.restore(this@LogcatActivity, file) }

                            design.showToast(
                                if (deleted) R.string.invalid_log_file else R.string.log_restored,
                                ToastDuration.Short
                            )
                        }
                        LogcatDesign.Request.Close -> Unit
                    }
                }
            }
        }
    }

    private suspend fun LogcatDesign.share(file: LogFile) {
        val agreed = requestConfirm(getString(R.string.log_share), getString(R.string.log_share_text), getString(R.string.log_share))

        if (!agreed) return

        try {
            withContext(Dispatchers.IO) {
                // Shared a moment ago and shared again: it is needed once more.
                if (LogShare.isDeleted(this@LogcatActivity, file)) LogShare.restore(this@LogcatActivity, file)
            }

            // Without the list of what to hide nothing is passed on.
            val secrets = decodeStrings(withClash { querySecrets() })
            val uri = withContext(Dispatchers.IO) { LogShare.prepare(this@LogcatActivity, file, secrets) }

            startActivity(LogShare.intent(this@LogcatActivity, file, uri))
        } catch (e: Exception) {
            showExceptionToast(e)
        }
    }

    private suspend fun LogcatDesign.export(file: LogFile) {
        val output = startActivityForResult(
            ActivityResultContracts.CreateDocument("text/plain"),
            file.fileName
        ) ?: return

        try {
            writeLogTo(file, output)

            showToast(R.string.file_exported, ToastDuration.Long)
        } catch (e: Exception) {
            showExceptionToast(e)
        }
    }

    private suspend fun mainStreaming() {
        val design = LogcatDesign(this, true)

        setContentDesign(design)

        startForegroundServiceCompat(LogcatService::class.intent)

        val logcat = bindLogcatService()
        val ticker = ticker(500)

        var initial = true

        while (isActive) {
            select<Unit> {
                events.onReceive {

                }
                design.requests.onReceive {
                    when (it) {
                        LogcatDesign.Request.Close -> {
                            val file = logcat.finish()

                            stopService(LogcatService::class.intent)
                            startActivity(LogsActivity::class.intent)

                            if (file != null) {
                                startActivity(
                                    LogcatActivity::class.intent
                                        .setFileName(file.fileName)
                                        .putExtra(EXTRA_SHARE, true)
                                )
                            }

                            finish()
                        }
                        else -> Unit
                    }
                }
                if (activityStarted) {
                    ticker.onReceive {
                        val snapshot = logcat.snapshot(initial) ?: return@onReceive

                        design.patchMessages(snapshot.messages)

                        initial = false
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        conn?.apply(this::unbindService)

        super.onDestroy()
    }

    private suspend fun bindLogcatService(): LogcatService {
        return suspendCoroutine { ctx ->
            bindService(LogcatService::class.intent, object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    val srv = service!!.queryLocalInterface("") as LogcatService

                    ctx.resume(srv)

                    conn = this
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    conn = null
                }
            }, Context.BIND_AUTO_CREATE)
        }
    }

    private suspend fun writeLogTo(file: LogFile, uri: Uri) {
        withModelProgressBar {
            configure { isIndeterminate = true }

            withContext(Dispatchers.IO) {
                val output = contentResolver.openOutputStream(uri) ?: throw FileNotFoundException("$uri")

                LogcatFilter(OutputStreamWriter(output), this@LogcatActivity).use { filter ->
                    filter.writeHeader(file.date)

                    LogcatReader(this@LogcatActivity, file).use { it.forEach(filter::writeMessage) }
                }
            }
        }
    }

    private fun showInvalid() {
        Toast.makeText(this, R.string.invalid_log_file, Toast.LENGTH_LONG).show()

        finish()
    }

    companion object {
        private const val EXTRA_SHARE = "share"

        /** Of a longer log the page shows the end; sharing and exporting take all of it. */
        private const val MAX_SHOWN = 5000
    }
}
