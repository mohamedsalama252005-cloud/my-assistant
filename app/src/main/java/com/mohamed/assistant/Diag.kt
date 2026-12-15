package com.mohamed.assistant

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A small on-device log the app can show on screen and copy, so failures are visible without a laptop. */
object Diag {

    private val lines = ArrayDeque<String>()
    private var file: File? = null

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        val f = File(context.filesDir, "diag.log")
        file = f
        try {
            if (f.exists()) {
                f.readLines().takeLast(120).forEach { lines.addLast(it) }
            }
        } catch (_: Throwable) {}
    }

    @Synchronized
    fun add(message: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "$ts $message"
        lines.addLast(line)
        while (lines.size > 200) lines.removeFirst()
        try {
            val f = file
            if (f != null) {
                f.appendText(line + "\n")
                if (f.length() > 60000L) {
                    f.writeText(lines.toList().takeLast(100).joinToString("\n") + "\n")
                }
            }
        } catch (_: Throwable) {}
    }

    @Synchronized
    fun text(n: Int = 30): String {
        val all = lines.toList()
        return all.takeLast(n).joinToString("\n")
    }

    @Synchronized
    fun clear() {
        lines.clear()
        try { file?.delete() } catch (_: Throwable) {}
    }

    fun throwable(t: Throwable): String {
        val sb = StringBuilder()
        sb.append(t.javaClass.simpleName).append(": ").append(t.message ?: "")
        var cause: Throwable? = t.cause
        var depth = 0
        while (cause != null && depth < 2) {
            sb.append(" <- ").append(cause.javaClass.simpleName).append(": ").append(cause.message ?: "")
            cause = cause.cause
            depth++
        }
        sb.append("\n")
        t.stackTrace.take(6).forEach { sb.append("  at ").append(it.toString()).append("\n") }
        return sb.toString().trim()
    }
}
