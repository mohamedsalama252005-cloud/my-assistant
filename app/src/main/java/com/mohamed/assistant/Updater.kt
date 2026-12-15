package com.mohamed.assistant

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

/** Finds and downloads a newer APK from the app's own GitHub releases. */
object Updater {

    private const val LIST = "https://api.github.com/repos/mohamedsalama252005-cloud/my-assistant/releases?per_page=10"
    private const val ASSET = "assistant.apk"

    data class Info(val tag: String, val version: String, val url: String, val size: Long, val notes: String)

    fun fetchLatest(): Info {
        // /releases/latest lags behind a freshly published release, so read the list and pick
        // the highest version number ourselves.
        val c = URL(LIST).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "GET"
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("User-Agent", "my-assistant-updater")
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (code != 200) {
                throw IllegalStateException("GitHub رد " + code + (if (body.isBlank()) "" else ": " + body.take(120)))
            }
            val arr = JSONArray(body)
            var best: JSONObject? = null
            var bestVersion = ""
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                if (r.optBoolean("draft") || r.optBoolean("prerelease")) continue
                val v = r.optString("tag_name", "").trim().removePrefix("v")
                if (v.isBlank()) continue
                if (best == null || isNewer(v, bestVersion)) {
                    best = r
                    bestVersion = v
                }
            }
            val release = best ?: throw IllegalStateException("مفيش نسخ على GitHub")
            val tag = release.optString("tag_name", bestVersion)
            val assets = release.optJSONArray("assets")
            var url = ""
            var size = 0L
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    if (a.optString("name") == ASSET) {
                        url = a.optString("browser_download_url", "")
                        size = a.optLong("size", 0L)
                    }
                }
            }
            if (url.isBlank()) throw IllegalStateException("الملف مش موجود في النسخة " + tag)
            return Info(tag, bestVersion, url, size, release.optString("body", ""))
        } finally {
            try { c.disconnect() } catch (_: Throwable) {}
        }
    }

    fun isNewer(remote: String, current: String): Boolean {
        val a = numbers(remote)
        val b = numbers(current)
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun numbers(v: String): List<Int> =
        v.trim().removePrefix("v").split(".").mapNotNull { it.toIntOrNull() }

    fun download(info: Info, dest: File, onProgress: (Int, Long) -> Unit) {
        val c = URL(info.url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "GET"
            c.connectTimeout = 15000
            c.readTimeout = 60000
            c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", "my-assistant-updater")
            val code = c.responseCode
            if (code !in 200..299) throw IllegalStateException("التنزيل فشل (GitHub رد $code)")
            val total = if (info.size > 0) info.size else c.contentLengthLong
            c.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastPct = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = ((done * 100) / total).toInt()
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct, done)
                            }
                        } else {
                            onProgress(-1, done)
                        }
                    }
                }
            }
            if (dest.length() < 1000) throw IllegalStateException("الملف اللي نزل صغير أوي")
        } finally {
            try { c.disconnect() } catch (_: Throwable) {}
        }
    }
}
