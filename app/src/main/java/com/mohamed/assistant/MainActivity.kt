package com.mohamed.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var memory: MemoryStore
    private lateinit var status: TextView
    private lateinit var transcript: TextView
    private lateinit var wakeInfo: TextView
    private lateinit var toggle: Button

    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        memory = MemoryStore(this)

        status = findViewById(R.id.status)
        transcript = findViewById(R.id.transcript)
        wakeInfo = findViewById(R.id.wakeInfo)
        toggle = findViewById(R.id.btnToggle)

        toggle.setOnClickListener {
            if (AssistantService.isRunning) stopAssistant() else startAssistant()
        }
        findViewById<Button>(R.id.btnSettings).setOnClickListener { showSettings() }
        findViewById<Button>(R.id.btnBattery).setOnClickListener { showBatteryHelp() }
        findViewById<Button>(R.id.btnClear).setOnClickListener { confirmClear() }

        requestPermissions()
        if (prefs.apiKey.isBlank()) showKeyDialog()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        ui.postDelayed(tick, 1000)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
    }

    private fun refresh() {
        val running = AssistantService.isRunning
        status.text = if (running) AssistantService.state.ar else "واقف"
        toggle.text = if (running) "وقّف" else "شغّل"
        wakeInfo.text = buildString {
            append("كلمة التشغيل: ")
            append(if (prefs.wakeModel.contains("alexa")) "أليكسا" else "هي جارفس")
            if (prefs.apiKey.isBlank()) append("  •  مفيش مفتاح Gemini")
            if (running) {
                append("  •  آخر نتيجة: ")
                append(String.format(Locale.US, "%.2f", AssistantService.lastScore))
                append("  (أعلى: ")
                append(String.format(Locale.US, "%.2f", AssistantService.peakScore))
                append(")")
            }
            val err = AssistantService.lastError
            if (err.isNotBlank()) append("  •  ").append(err)
        }
        val turns = memory.recent(12)
        transcript.text = if (turns.isEmpty()) {
            "لسه مفيش حاجة. شغّل وقول كلمة التشغيل."
        } else {
            turns.joinToString("\n\n") { t ->
                (if (t.role == "user") "محمد: " else "المساعد: ") + t.text
            }
        }
    }

    private fun requestPermissions() {
        val needed = ArrayList<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) needed.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 7)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7 && prefs.enabled) startAssistant()
        refresh()
    }

    private fun startAssistant() {
        if (prefs.apiKey.isBlank()) {
            showKeyDialog()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions()
            return
        }
        prefs.enabled = true
        try {
            AssistantService.start(this)
            RestartReceiver.scheduleWatchdog(this)
        } catch (t: Throwable) {
            Toast.makeText(this, "مش قادر أشغله: ${t.message}", Toast.LENGTH_LONG).show()
        }
        ui.postDelayed({ refresh() }, 600)
    }

    private fun stopAssistant() {
        prefs.enabled = false
        RestartReceiver.cancelWatchdog(this)
        AssistantService.stop(this)
        ui.postDelayed({ refresh() }, 400)
    }

    private fun showKeyDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        box.addView(TextView(this).apply {
            text = "حط مفتاح Gemini المجاني هنا. هيفضل على الموبايل بس، ومش بيتبعت لحد."
        })
        val input = EditText(this).apply {
            hint = "AIza..."
            setText(prefs.apiKey)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(input)

        AlertDialog.Builder(this)
            .setTitle("مفتاح Gemini")
            .setView(box)
            .setPositiveButton("احفظ") { _, _ ->
                prefs.apiKey = input.text.toString()
                prefs.resolvedModel = ""
                refresh()
                if (prefs.apiKey.isNotBlank()) startAssistant()
            }
            .setNegativeButton("بعدين", null)
            .show()
    }

    private fun showSettings() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        box.addView(TextView(this).apply { text = "مفتاح Gemini" })
        val input = EditText(this).apply {
            setText(prefs.apiKey)
            hint = "AIza..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(input)

        box.addView(TextView(this).apply {
            text = "كلمة التشغيل"
            setPadding(0, 24, 0, 0)
        })
        val group = RadioGroup(this)
        val jarvis = RadioButton(this).apply {
            text = "هي جارفس"
            id = 1
        }
        val alexa = RadioButton(this).apply {
            text = "أليكسا"
            id = 2
        }
        group.addView(jarvis)
        group.addView(alexa)
        if (prefs.wakeModel.contains("alexa")) group.check(2) else group.check(1)
        box.addView(group)

        box.addView(TextView(this).apply {
            text = "الموديل (سيبه فاضي وهو بيختار لوحده)"
            setPadding(0, 24, 0, 0)
        })
        val modelInput = EditText(this).apply {
            setText(prefs.model)
            hint = "gemini-flash-latest"
        }
        box.addView(modelInput)

        AlertDialog.Builder(this)
            .setTitle("الإعدادات")
            .setView(box)
            .setPositiveButton("احفظ") { _, _ ->
                val changedKey = input.text.toString().trim() != prefs.apiKey
                prefs.apiKey = input.text.toString()
                if (changedKey) prefs.resolvedModel = ""
                prefs.wakeModel = if (group.checkedRadioButtonId == 2) "alexa_v0.1.onnx" else "hey_jarvis_v0.1.onnx"
                prefs.model = modelInput.text.toString()
                if (AssistantService.isRunning) {
                    AssistantService.stop(this)
                    ui.postDelayed({ AssistantService.start(this) }, 800)
                }
                refresh()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showBatteryHelp() {
        AlertDialog.Builder(this)
            .setTitle("خلي المساعد شغال في الخلفية")
            .setMessage(
                "سامسونج بيقفل التطبيقات اللي في الخلفية، ولو حصل ده المساعد بيبطل يسمع.\n\n" +
                    "١. دوس الزرار اللي تحت واختار \"غير مقيد\" (Unrestricted) لتطبيق المساعد.\n\n" +
                    "٢. كمان من إعدادات الموبايل: العناية بالجهاز ← البطارية ← حدود استخدام الخلفية ← " +
                    "اتأكد إن المساعد مش في \"التطبيقات النايمة\" ولا \"التطبيقات في وضع السكون العميق\".\n\n" +
                    "الخطوتين دول مرة واحدة بس، وبعدها بيرجع لوحده لو الموبايل قفله أو عمل ريستارت."
            )
            .setPositiveButton("افتح إعدادات البطارية") { _, _ -> openBatterySettings() }
            .setNegativeButton("تمام", null)
            .show()
    }

    private fun openBatterySettings() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
                return
            }
        } catch (_: Throwable) {}
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Throwable) {}
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("امسح الكلام المحفوظ")
            .setMessage("المساعد هينسى كل اللي حكيته له. تحب تكمل؟")
            .setPositiveButton("امسح") { _, _ ->
                memory.clear()
                refresh()
                Toast.makeText(this, "اتمسح", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("لا", null)
            .show()
    }
}
