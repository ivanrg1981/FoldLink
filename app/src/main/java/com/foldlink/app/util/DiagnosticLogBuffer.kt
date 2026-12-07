package com.foldlink.app.util

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Process-wide in-memory diagnostic ring buffer capturing scrcpy-server output,
 * input injection telemetry, MediaCodec recoveries, ADB reconnects, and Companion bridge
 * events so the user can inspect or copy logs straight from FoldLink Settings.
 */
object DiagnosticLogBuffer {
    private const val MAX_LINES = 300
    private val lock = Any()
    private val lines = ArrayDeque<String>(MAX_LINES + 1)
    private val _entries = MutableStateFlow<List<String>>(emptyList())
    val entries: StateFlow<List<String>> = _entries.asStateFlow()

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun i(tag: String, msg: String) {
        append("I", tag, msg)
        try {
            Log.i(tag, msg)
        } catch (_: Throwable) {
        }
    }

    fun w(tag: String, msg: String) {
        append("W", tag, msg)
        try {
            Log.w(tag, msg)
        } catch (_: Throwable) {
        }
    }

    fun e(tag: String, msg: String) {
        append("E", tag, msg)
        try {
            Log.e(tag, msg)
        } catch (_: Throwable) {
        }
    }

    private fun append(level: String, tag: String, msg: String) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val formatted = "$ts [$level/$tag] $msg"
        synchronized(lock) {
            if (lines.size >= MAX_LINES) {
                lines.removeFirst()
            }
            lines.addLast(formatted)
            _entries.value = lines.toList()
        }
    }

    fun clear() {
        synchronized(lock) {
            lines.clear()
            _entries.value = emptyList()
        }
    }

    fun formatReport(): String {
        return synchronized(lock) {
            if (lines.isEmpty()) "(Sin registros todavía)"
            else lines.joinToString("\n")
        }
    }
}
