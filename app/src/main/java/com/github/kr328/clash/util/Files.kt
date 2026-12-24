package com.github.kr328.clash.util

import android.content.Context
import java.io.File

val Context.logsDir: File
    get() = cacheDir.resolve("logs")

/** Copies handed to other apps, reachable through ShareProvider and nothing else. */
val Context.shareDir: File
    get() = cacheDir.resolve("share")

val Context.clashDir: File
    get() = filesDir.resolve("clash")