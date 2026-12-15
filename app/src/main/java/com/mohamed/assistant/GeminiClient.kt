package com.mohamed.assistant

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Talks to Google's Gemini API on the free tier, with the key typed in by the user on the phone. */
object GeminiClient {

    private const val BASE = "https://generativelanguage.googleapis.com/v1beta"

    data class Reply(val heard: String, val reply: String)

    class ApiException(message: String) : Exception(message)
    class ModelGoneException(message: String) : Exception(message)

    suspend fun ask(
        apiKey: String,
        model: String,
        systemPrompt: String,
        history: List<MemoryStore.Turn>,
        wav: ByteArray
    ): Reply = withContext(Dispatchers.IO) {
        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            val contents = JSONArray()
            for (t in history) {
                contents.put(JSONObject().apply {
                    put("role", if (t.role == "model") "model" else "user")
                    put("parts", JSONArray().put(JSONObject().put("text", t.text)))
                })
            }
            contents.put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().apply {
                    put(JSONObject().put("inlineData", JSONObject().apply {
                        put("mimeType", "audio/wav")
                        put("data", Base64.encodeToString(wav, Base64.NO_WRAP))
                    }))
                    put(JSONObject().put("text", "ده كلامي دلوقتي، اسمعه ورد عليّ."))
                })
            })
            put("contents", contents)
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.85)
                put("maxOutputTokens", 1024)
                put("responseMimeType", "application/json")
            })
        }.toString()

        val res = post("$BASE/models/$model:generateContent", apiKey, body)
        if (res.first == 404) throw ModelGoneException("HTTP 404 model not found: " + model)
        if (res.first != 200) throw ApiException("HTTP " + res.first + ": " + res.second.take(400))
        parseReply(res.second)
    }

    /** Ask Google which models this key can use, best first. */
    suspend fun rankedModels(apiKey: String): List<String> = withContext(Dispatchers.IO) {
        val res = get("$BASE/models?pageSize=200", apiKey)
        if (res.first != 200) throw ApiException("HTTP " + res.first + " (list models): " + res.second.take(400))
        val models = JSONObject(res.second).optJSONArray("models") ?: throw ApiException("مفيش موديلات متاحة للمفتاح ده")
        val candidates = ArrayList<String>()
        for (i in 0 until models.length()) {
            val m = models.optJSONObject(i) ?: continue
            val name = m.optString("name", "").removePrefix("models/")
            if (name.isEmpty()) continue
            val methods = m.optJSONArray("supportedGenerationMethods") ?: continue
            var ok = false
            for (j in 0 until methods.length()) {
                if (methods.optString(j) == "generateContent") ok = true
            }
            if (!ok) continue
            val l = name.lowercase()
            if (!l.contains("gemini")) continue
            val bad = listOf("embedding", "aqa", "image", "tts", "live", "robotics", "learnlm", "vision", "audio", "thinking")
            if (bad.any { l.contains(it) }) continue
            candidates.add(name)
        }
        if (candidates.isEmpty()) throw ApiException("مفيش موديل شغال بالمفتاح ده")
        candidates.sortedBy { rank(it) }
    }

    suspend fun pickModel(apiKey: String): String = rankedModels(apiKey).first()

    private fun rank(name: String): Int {
        val l = name.lowercase()
        var s = l.length
        if (l.contains("flash")) s -= 100
        if (l.contains("latest")) s -= 50
        if (l.contains("lite")) s += 40
        if (l.contains("pro")) s += 60
        if (l.contains("preview")) s += 30
        if (l.contains("exp")) s += 30
        return s
    }

    private fun parseReply(raw: String): Reply {
        val json = JSONObject(raw)
        val cands = json.optJSONArray("candidates") ?: throw ApiException(noAnswer(json))
        if (cands.length() == 0) throw ApiException(noAnswer(json))
        val cand = cands.optJSONObject(0) ?: throw ApiException(noAnswer(json))
        val parts = cand.optJSONObject("content")?.optJSONArray("parts") ?: throw ApiException(noAnswer(json))
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            sb.append(parts.optJSONObject(i)?.optString("text", "") ?: "")
        }
        val text = sb.toString().trim()
        if (text.isEmpty()) throw ApiException(noAnswer(json))
        return splitAnswer(text)
    }

    private fun noAnswer(json: JSONObject): String {
        val reason = json.optJSONArray("candidates")?.optJSONObject(0)?.optString("finishReason", "") ?: ""
        return when (reason) {
            "SAFETY" -> "مش قادر أرد على ده"
            "MAX_TOKENS" -> "الرد طال أوي"
            "" -> "مفيش رد من الموديل"
            else -> "مفيش رد ($reason)"
        }
    }

    private fun splitAnswer(text: String): Reply {
        var t = text.trim()
        if (t.startsWith("```")) {
            t = t.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        }
        return try {
            val o = JSONObject(t)
            val heard = o.optString("heard", "").trim()
            val reply = o.optString("reply", "").trim()
            if (reply.isEmpty()) Reply("", t) else Reply(heard, reply)
        } catch (_: Throwable) {
            Reply("", t)
        }
    }

    @Suppress("unused")
    private fun describe(code: Int, body: String): String {
        var msg = ""
        try {
            msg = JSONObject(body).optJSONObject("error")?.optString("message", "") ?: ""
        } catch (_: Throwable) {}
        val head = when (code) {
            400, 401, 403 -> "المفتاح مش مقبول"
            429 -> "الحد اليومي للمفتاح خلص، جرب بعد شوية"
            404 -> "الموديل مش موجود"
            500, 502, 503, 504 -> "سيرفر جوجل مش متاح دلوقتي"
            else -> "حصل خطأ ($code)"
        }
        return if (msg.isEmpty()) head else "$head: ${msg.take(160)}"
    }

    private fun post(url: String, apiKey: String, body: String): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.requestMethod = "POST"
            c.connectTimeout = 15000
            c.readTimeout = 120000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.setRequestProperty("x-goog-api-key", apiKey)
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            readResponse(c)
        } finally {
            try { c.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun get(url: String, apiKey: String): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.requestMethod = "GET"
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.setRequestProperty("x-goog-api-key", apiKey)
            readResponse(c)
        } finally {
            try { c.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun readResponse(c: HttpURLConnection): Pair<Int, String> {
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        return code to text
    }
}
