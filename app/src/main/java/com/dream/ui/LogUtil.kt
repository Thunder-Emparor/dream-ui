package com.dream.ui

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Append-only file logger writing `[yyyy/MM/dd HH:mm:ss] LEVEL - msg` to
 * `Android/data/<pkg>/files/logs.txt`.
 */
object LogUtil {
    private const val TAG = "DreamUI"
    private val fmt = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.getDefault())

    @Synchronized
    fun log(context: Context, level: String, message: String) {
        val line = "[${fmt.format(Date())}] $level - $message"
        try {
            logFile(context).apply {
                parentFile?.mkdirs()
                appendText(line + "\n")
            }
        } catch (e: Exception) {
            Log.e(TAG, "failed to write log entry", e)
        }
        when (level) {
            "Failed" -> Log.e(TAG, message)
            else -> Log.d(TAG, message)
        }
    }

    fun info(context: Context, message: String) = log(context, "Info", message)
    fun aborted(context: Context, message: String) = log(context, "Aborted", message)
    fun failed(context: Context, message: String) = log(context, "Failed", message)

    fun logFile(context: Context): File {
        val dir = context.getExternalFilesDir(null) ?: context.cacheDir
        return File(dir, "logs.txt")
    }

    fun readTail(context: Context, maxLines: Int = 200): String {
        val f = logFile(context)
        if (!f.exists()) return "(No log entries yet)"
        return try {
            val lines = f.readLines()
            lines.takeLast(maxLines).joinToString("\n").ifBlank { "(Log is empty)" }
        } catch (e: Exception) {
            "(Failed to read logs: ${e.message})"
        }
    }

    @Synchronized
    fun clear(context: Context) {
        try {
            val f = logFile(context)
            if (f.exists()) f.writeText("")
        } catch (_: Exception) {
        }
    }
}
