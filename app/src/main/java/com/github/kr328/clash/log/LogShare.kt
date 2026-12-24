package com.github.kr328.clash.log

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.github.kr328.clash.common.util.fileName
import com.github.kr328.clash.common.util.setFileName
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.model.LogFile
import com.github.kr328.clash.util.logsDir
import com.github.kr328.clash.util.shareDir
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.TimeUnit

/** Hands the copies in [shareDir] to the app the user picked, and to no other. */
class ShareProvider : FileProvider()

/**
 * Passing a log on, and what becomes of it.
 *
 * Android tells which app was picked in the share sheet, and nothing after
 * that: whether it was really sent is known to that app alone. So the log goes
 * when an app is picked (and stays when the sheet is closed), while the copy
 * the app reads from is left for an hour, as it may read it late.
 */
object LogShare {
    private val KEEP = TimeUnit.HOURS.toMillis(1)

    /** Writes a copy without the user's secrets in it. */
    fun prepare(context: Context, file: LogFile, secrets: List<String>): Uri {
        val redactor = LogRedactor(secrets)
        val name = "clash-log-%s.txt".format(SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(file.date))
        val copy = context.shareDir.apply { mkdirs() }.resolve(name)

        LogcatReader(context, file).use { reader ->
            LogcatFilter(copy.bufferedWriter(), context).use { output ->
                output.writeHeader(file.date)
                output.appendLine("# " + context.getString(R.string.log_share_header))

                reader.forEach { output.writeMessage(it.copy(message = redactor.redact(it.message))) }
            }
        }

        return FileProvider.getUriForFile(context, context.packageName + ".share", copy)
    }

    fun intent(context: Context, file: LogFile, uri: Uri): Intent {
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

        // The permission to read goes with the clip, also through the share sheet.
        send.clipData = ClipData.newRawUri(null, uri)

        if (Build.VERSION.SDK_INT < 22) return Intent.createChooser(send, context.getString(R.string.log_share))

        // Mutable, as the system writes the picked app into it.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val picked = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, LogSharedReceiver::class.java).setFileName(file.fileName),
            flags
        )

        return Intent.createChooser(send, context.getString(R.string.log_share), picked.intentSender)
    }

    /** Deletes the log, so that [restore] can still bring it back for a while. */
    fun delete(context: Context, file: LogFile) {
        val deleted = deletedOf(context, file)

        if (context.logsDir.resolve(file.fileName).renameTo(deleted)) {
            deleted.setLastModified(System.currentTimeMillis())
        }
    }

    fun isDeleted(context: Context, file: LogFile): Boolean {
        return !context.logsDir.resolve(file.fileName).exists() && deletedOf(context, file).exists()
    }

    fun restore(context: Context, file: LogFile): Boolean {
        return deletedOf(context, file).renameTo(context.logsDir.resolve(file.fileName))
    }

    /** Removes copies and deleted logs for good once nobody can need them any more. */
    fun clean(context: Context) {
        val copies = context.shareDir.listFiles().orEmpty().toList()
        val deleted = context.logsDir.listFiles { f: File -> f.name.endsWith(DELETED) }.orEmpty().toList()
        val before = System.currentTimeMillis() - KEEP

        (copies + deleted).filter { it.lastModified() < before }.forEach { it.delete() }
    }

    private fun deletedOf(context: Context, file: LogFile) = context.logsDir.resolve(file.fileName + DELETED)

    private const val DELETED = ".deleted"
}

/** Called by the system when an app was picked in the share sheet. */
class LogSharedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val file = intent.fileName?.let(LogFile::parseFromFileName) ?: return

        LogShare.delete(context, file)
    }
}
