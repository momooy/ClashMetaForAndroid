package com.github.kr328.clash.service.util

import android.content.Context
import java.io.File

val Context.importedDir: File
    get() = filesDir.resolve("imported")

val Context.pendingDir: File
    get() = filesDir.resolve("pending")

val Context.processingDir: File
    get() = filesDir.resolve("processing")

/** The core finds this beside the directory of the profiles (routing.PathOf). */
val Context.routingDir: File
    get() = filesDir.resolve("routing")

/** What went through each node, a file for each day (UsageStore). */
val Context.usageDir: File
    get() = filesDir.resolve("usage")

val File.directoryLastModified: Long?
    get() {
        return walk().map { it.lastModified() }.maxOrNull()
    }