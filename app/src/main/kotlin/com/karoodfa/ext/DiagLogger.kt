package com.karoodfa.ext

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DiagLogger {
    private const val TAG_PREFIX = "KarooDFA."
    private const val MAX_LOG_BYTES = 524_288L // 512 KB + 512 KB .old

    private val lock = Any()
    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    @Volatile private var logDir: File? = null
    @Volatile private var crashHookInstalled = false
    @Volatile var lastWarnOrError: String = "None"
        private set

    fun init(context: Context) {
        val appCtx = context.applicationContext
        if (logDir == null) {
            synchronized(lock) {
                if (logDir == null) {
                    logDir = appCtx.getExternalFilesDir(null) ?: appCtx.filesDir
                }
            }
        }
        installCrashHook()
    }

    private fun installCrashHook() {
        if (crashHookInstalled) return
        synchronized(lock) {
            if (crashHookInstalled) return
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching {
                    val sw = StringWriter()
                    throwable.printStackTrace(PrintWriter(sw))
                    val flat = sw.toString().replace("\r", "").replace("\n", " | ").take(900)
                    log("E", "CRASH", "Uncaught on thread=${thread.name}: $flat")
                }
                prev?.uncaughtException(thread, throwable)
            }
            crashHookInstalled = true
        }
    }

    private fun currentFile(): File? {
        val dir = logDir ?: return null
        if (!dir.exists()) runCatching { dir.mkdirs() }
        return File(dir, "ble_log.txt")
    }

    fun log(level: String, component: String, msg: String) {
        val tag = "$TAG_PREFIX$component"
        when (level) {
            "E" -> Log.e(tag, msg)
            "W" -> Log.w(tag, msg)
            else -> Log.i(tag, msg)
        }
        synchronized(lock) {
            val ts = timeFmt.format(Date())
            if (level == "W" || level == "E") {
                lastWarnOrError = "${ts.substring(11, 19)} [$level/$component] ${msg.take(64)}"
            }
            runCatching {
                val f = currentFile() ?: return
                if (f.exists() && f.length() > MAX_LOG_BYTES) {
                    val old = File(f.parentFile, "ble_log.old.txt")
                    if (old.exists()) old.delete()
                    f.renameTo(old)
                }
                f.appendText("$ts [$level] [$component] $msg\n")
            }
        }
    }

    fun i(component: String, msg: String) = log("I", component, msg)
    fun w(component: String, msg: String) = log("W", component, msg)
    fun e(component: String, msg: String) = log("E", component, msg)

    fun clearWarnIfContains(vararg needles: String) {
        synchronized(lock) {
            if (needles.any { lastWarnOrError.contains(it, ignoreCase = true) }) {
                lastWarnOrError = "None"
            }
        }
    }

    fun logSizeKb(): Double {
        synchronized(lock) {
            val f = currentFile() ?: return 0.0
            val old = File(f.parentFile, "ble_log.old.txt")
            val bytes = (if (f.exists()) f.length() else 0L) + (if (old.exists()) old.length() else 0L)
            return bytes / 1024.0
        }
    }

    fun clear(reason: String = "manual") {
        synchronized(lock) {
            runCatching {
                val f = currentFile() ?: return
                val old = File(f.parentFile, "ble_log.old.txt")
                if (old.exists()) old.delete()
                if (f.exists()) f.delete()
                lastWarnOrError = "None"
                val ts = timeFmt.format(Date())
                f.appendText("$ts [I] [SYS] === LOG CLEARED ($reason) v=${BuildConfig.VERSION_NAME} sdk=${Build.VERSION.SDK_INT} ===\n")
            }
        }
    }
}