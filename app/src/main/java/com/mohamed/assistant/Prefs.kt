package com.mohamed.assistant

import android.content.Context

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("assistant", Context.MODE_PRIVATE)

    var apiKey: String
        get() = sp.getString("api_key", "") ?: ""
        set(v) { sp.edit().putString("api_key", v.trim()).apply() }

    /** Asset file name of the wake word model. */
    var wakeModel: String
        get() = sp.getString("wake_model", "hey_jarvis_v0.1.onnx") ?: "hey_jarvis_v0.1.onnx"
        set(v) { sp.edit().putString("wake_model", v).apply() }

    /** Optional manual model override, empty means "pick one automatically". */
    var model: String
        get() = sp.getString("model", "") ?: ""
        set(v) { sp.edit().putString("model", v.trim()).apply() }

    /** Last model name that worked, so we do not re-list models every time. */
    var resolvedModel: String
        get() = sp.getString("resolved_model", "") ?: ""
        set(v) { sp.edit().putString("resolved_model", v).apply() }

    var threshold: Float
        get() = sp.getFloat("threshold", 0.5f)
        set(v) { sp.edit().putFloat("threshold", v).apply() }

    /** Index of the audio source that last produced a wake hit. */
    var audioSource: Int
        get() = sp.getInt("audio_source", 0)
        set(v) { sp.edit().putInt("audio_source", v).apply() }

    /** True when the user wants the assistant listening (survives reboots). */
    var enabled: Boolean
        get() = sp.getBoolean("enabled", false)
        set(v) { sp.edit().putBoolean("enabled", v).apply() }
}
