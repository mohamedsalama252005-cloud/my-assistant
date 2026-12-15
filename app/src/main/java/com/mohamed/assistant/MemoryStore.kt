package com.mohamed.assistant

import android.content.Context
import org.json.JSONObject
import java.io.File

/** What he told the assistant, kept on the phone so it survives closing the app. */
class MemoryStore(context: Context) {

    data class Turn(val role: String, val text: String)

    private val file = File(context.filesDir, "memory.jsonl")

    @Synchronized
    fun append(role: String, text: String) {
        if (text.isBlank()) return
        try {
            val line = JSONObject()
                .put("t", System.currentTimeMillis())
                .put("r", role)
                .put("x", text)
                .toString()
            file.appendText(line + "\n")
            trimIfBig()
        } catch (t: Throwable) {
            // memory is best effort, never break a conversation over it
        }
    }

    @Synchronized
    fun recent(n: Int): List<Turn> {
        val all = read()
        return if (all.size <= n) all else all.subList(all.size - n, all.size).toList()
    }

    @Synchronized
    fun clear() {
        try { if (file.exists()) file.delete() } catch (_: Throwable) {}
    }

    private fun read(): List<Turn> {
        if (!file.exists()) return emptyList()
        val out = ArrayList<Turn>()
        try {
            file.forEachLine { line ->
                if (line.isNotBlank()) {
                    try {
                        val o = JSONObject(line)
                        out.add(Turn(o.optString("r", "user"), o.optString("x", "")))
                    } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}
        return out
    }

    private fun trimIfBig() {
        if (file.length() < 300_000L) return
        val keep = read().takeLast(200)
        val sb = StringBuilder()
        for (t in keep) {
            sb.append(JSONObject().put("r", t.role).put("x", t.text).toString()).append("\n")
        }
        file.writeText(sb.toString())
    }
}
