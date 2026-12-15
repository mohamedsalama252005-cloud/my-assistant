package com.mohamed.assistant

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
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
    private lateinit var version: TextView
    private lateinit var diagInfo: TextView
    private lateinit var diagLog: TextView
    private lateinit var toggle: Button
    private lateinit var updateBtn: Button
    private lateinit var updateInfo: TextView
    private var pendingInstall: java.io.File? = null

    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 700)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        Diag.init(this)
        prefs = Prefs(this)
        memory = MemoryStore(this)

        status = findViewById(R.id.status)
        transcript = findViewById(R.id.transcript)
        wakeInfo = findViewById(R.id.wakeInfo)
        version = findViewById(R.id.version)
        version.text = "نسخة " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")"
        diagInfo = findViewById(R.id.diagInfo)
        diagLog = findViewById(R.id.diagLog)
        toggle = findViewById(R.id.btnToggle)
        updateBtn = findViewById(R.id.btnUpdate)
        updateInfo = findViewById(R.id.updateInfo)
        updateBtn.setOnClickListener { checkForUpdate() }

        findViewById<Button>(R.id.btnTalk).setOnClickListener { talkNow() }
        toggle.setOnClickListener {
            if (AssistantService.isRunning) stopAssistant() else startAssistant()
        }
        findViewById<Button>(R.id.btnSettings).setOnClickListener { showSettings() }
        findViewById<Button>(R.id.btnBattery).setOnClickListener { showBatteryHelp() }
        findViewById<Button>(R.id.btnClear).setOnClickListener { confirmClear() }
        findViewById<Button>(R.id.btnCopy).setOnClickListener { copyDiag() }
        findViewById<Button>(R.id.btnTts).setOnClickListener { showVoiceHelp() }
        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            Diag.clear()
            refresh()
        }

        Diag.add("app opened")
        requestPermissions()
        if (prefs.apiKey.isBlank()) showKeyDialog()
    }

    override fun onResume() {
        super.onResume()
        val pending = pendingInstall
        if (pending != null && pending.exists() && packageManager.canRequestPackageInstalls()) {
            pendingInstall = null
            installApk(pending)
        }
        refresh()
        ui.postDelayed(tick, 700)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
    }

    private fun hasMic(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun f3(v: Float): String = String.format(Locale.US, "%.3f", v)

    private fun wakeWordLabel(): String =
        if (prefs.wakeModel.contains("alexa")) "أليكسا" else "هي جارفس"

    private fun refresh() {
        val running = AssistantService.isRunning
        status.text = if (running) AssistantService.state.ar else "واقف"
        toggle.text = if (running) "وقّف" else "شغّل"
        wakeInfo.text = "الكلمة: " + wakeWordLabel() +
            "  •  الموديل: " + prefs.wakeModel +
            "  •  الحد: " + f3(prefs.threshold)

        val sb = StringBuilder()
        sb.append("الخدمة: ").append(if (running) "شغالة" else "واقفة")
        sb.append("   الإذن: ").append(if (hasMic()) "متاح" else "مش متاح")
        sb.append("\nمايك: ").append(AssistantService.recSource)
            .append("  ").append(AssistantService.recRate).append(" هرتز")
            .append("  قنوات ").append(AssistantService.recChannels)
            .append("  بافر ").append(AssistantService.recBufBytes)
        sb.append("\nمستوى الصوت: ").append(f3(AssistantService.lastRms))
            .append("   أعلى: ").append(f3(AssistantService.peakRms))
        sb.append("\nنتيجة الكلمة: ").append(f3(AssistantService.lastScore))
            .append("   أعلى: ").append(f3(AssistantService.peakScore))
            .append("   الحد: ").append(f3(prefs.threshold))
        sb.append("\nقطع: ").append(AssistantService.chunks)
            .append("   حساب: ").append(AssistantService.lastChunkMs).append(" مللي")
            .append("   قراءة: ").append(AssistantService.lastRead)
        if (running) {
            sb.append("\nشغال من: ")
                .append((SystemClock.elapsedRealtime() - AssistantService.startedAt) / 1000)
                .append(" ثانية")
        }
        sb.append("\nتحميل الموديل: ").append(AssistantService.modelLoadMs).append(" مللي")
        val err = AssistantService.lastError
        if (err.isNotBlank()) sb.append("\nآخر خطأ: ").append(err)
        val reply = AssistantService.lastReply
        if (reply.isNotBlank()) sb.append("\nآخر رد: ").append(reply.take(120))
        diagInfo.text = sb.toString()
        diagLog.text = Diag.text(24)

        val turns = memory.recent(12)
        transcript.text = if (turns.isEmpty()) {
            "لسه مفيش حاجة."
        } else {
            turns.joinToString("\n\n") { t ->
                (if (t.role == "user") "محمد: " else "المساعد: ") + t.text
            }
        }
    }

    private fun copyDiag() {
        val text = diagInfo.text.toString() + "\n\n--- log ---\n" + Diag.text(40)
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("assistant-diag", text))
            Toast.makeText(this, "اتنسخ، ابعته", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "مش قادر أنسخ", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestPermissions() {
        val needed = ArrayList<String>()
        if (!hasMic()) needed.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        if (needed.isNotEmpty()) {
            Diag.add("requesting permissions $needed")
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 7)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        Diag.add("permission result mic=${hasMic()} results=${grantResults.joinToString(",")}")
        if (requestCode == 7 && prefs.enabled && hasMic()) startServiceOnly()
        refresh()
    }

    private fun checkForUpdate() {
        updateBtn.isEnabled = false
        updateInfo.text = "بدور على تحديث..."
        Thread {
            try {
                val info = Updater.fetchLatest()
                if (!Updater.isNewer(info.version, BuildConfig.VERSION_NAME)) {
                    ui.post {
                        updateInfo.text = "أنت على آخر نسخة (" + BuildConfig.VERSION_NAME + ")"
                        updateBtn.isEnabled = true
                    }
                    return@Thread
                }
                Diag.add("update found " + info.tag)
                ui.post { updateInfo.text = "فيه نسخة جديدة " + info.tag + "، بنزّل..." }
                val dir = java.io.File(filesDir, "updates")
                dir.mkdirs()
                val apk = java.io.File(dir, "assistant.apk")
                if (apk.exists()) apk.delete()
                Updater.download(info, apk) { pct, done ->
                    ui.post {
                        updateInfo.text = if (pct >= 0) "بنزّل " + pct + "%"
                        else "بنزّل " + (done / 1024) + " كيلو"
                    }
                }
                Diag.add("update downloaded " + apk.length() + " bytes")
                ui.post {
                    updateInfo.text = "خلص التنزيل. أكد التثبيت من شاشة النظام."
                    updateBtn.isEnabled = true
                    installApk(apk)
                }
            } catch (t: Throwable) {
                Diag.add("UPDATE ERROR " + Diag.throwable(t))
                ui.post {
                    updateInfo.text = "التحديث فشل: " + (t.message ?: "مش عارف السبب")
                    updateBtn.isEnabled = true
                }
            }
        }.start()
    }

    private fun installApk(file: java.io.File) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingInstall = file
            AlertDialog.Builder(this)
                .setTitle("اسمح بالتثبيت مرة واحدة")
                .setMessage(
                    "عشان التطبيق يحدّث نفسه، لازم تسمح له يثبّت تطبيقات مرة واحدة. " +
                        "هتفتح شاشة الإعدادات، شغّل الخيار وارجع للتطبيق، والتثبيت هيكمل لوحده."
                )
                .setPositiveButton("افتح الإعدادات") { _, _ ->
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (t: Throwable) {
                        Diag.add("cannot open unknown sources settings " + Diag.throwable(t))
                    }
                }
                .setNegativeButton("بعدين", null)
                .show()
            return
        }
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "$packageName.fileprovider", file
            )
            val i = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(i)
            Diag.add("installer launched")
        } catch (t: Throwable) {
            Diag.add("INSTALL LAUNCH FAILED " + Diag.throwable(t))
            updateInfo.text = "مش قادر أفتح التثبيت: " + (t.message ?: "")
        }
    }

    private fun talkNow() {
        if (prefs.apiKey.isBlank()) {
            showKeyDialog()
            return
        }
        prefs.enabled = true
        if (!hasMic()) {
            requestPermissions()
            return
        }
        AssistantService.requestTalk(this)
        Diag.add("talk button pressed")
        ui.postDelayed({ refresh() }, 500)
    }

    private fun startAssistant() {
        if (prefs.apiKey.isBlank()) {
            showKeyDialog()
            return
        }
        prefs.enabled = true
        if (!hasMic()) {
            requestPermissions()
            return
        }
        requestPermissions()
        startServiceOnly()
    }

    private fun startServiceOnly() {
        try {
            AssistantService.start(this)
            RestartReceiver.scheduleWatchdog(this)
            Diag.add("startService requested")
        } catch (t: Throwable) {
            Diag.add("START FAILED " + Diag.throwable(t))
            Toast.makeText(this, "مش قادر أشغله: ${t.message}", Toast.LENGTH_LONG).show()
        }
        ui.postDelayed({ refresh() }, 600)
    }

    private fun stopAssistant() {
        prefs.enabled = false
        RestartReceiver.cancelWatchdog(this)
        AssistantService.stop(this)
        Diag.add("stopService requested")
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
                Diag.add("api key saved, length=${prefs.apiKey.length}")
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

        val thresholdLabel = TextView(this).apply {
            text = "الحساسية (الحد): " + f3(prefs.threshold)
            setPadding(0, 24, 0, 0)
        }
        box.addView(thresholdLabel)
        val seek = SeekBar(this).apply {
            max = 70
            progress = ((prefs.threshold - 0.2f) * 100).toInt().coerceIn(0, 70)
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                thresholdLabel.text = "الحساسية (الحد): " + f3(0.2f + progress / 100f)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        box.addView(seek)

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
                prefs.wakeModel =
                    if (group.checkedRadioButtonId == 2) "alexa_v0.1.onnx" else "hey_jarvis_v0.1.onnx"
                prefs.model = modelInput.text.toString()
                prefs.threshold = 0.2f + seek.progress / 100f
                Diag.add("settings saved: wake=${prefs.wakeModel} threshold=${prefs.threshold} model=${prefs.model}")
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

    private fun showVoiceHelp() {
        AlertDialog.Builder(this)
            .setTitle("صوت الرد")
            .setMessage(
                "التطبيق بيرد بصوت الموبايل، وموبايلك مفيهوش صوت عربي متسطّب. الخطوات:\n\n" +
                    "١. دوس إعدادات الصوت تحت.\n" +
                    "٢. اختار محرك الصوت: Google Speech Services أو Samsung TTS.\n" +
                    "٣. دوس تثبيت بيانات الصوت (Install voice data) واختار العربية.\n" +
                    "٤. ارجع للتطبيق. لو Google مش موجود، نزّل Speech Recognition & Synthesis من Play.\n\n" +
                    "لحد ما ده يتظبط، أي رد من المساعد بيظهر مكتوب في التطبيق تحت."
            )
            .setPositiveButton("إعدادات الصوت") { _, _ -> openTtsSettings() }
            .setNegativeButton("تمام", null)
            .show()
    }

    private fun openTtsSettings() {
        val tries = listOf(
            Intent("com.android.settings.TTS_SETTINGS"),
            Intent("android.settings.VOICE_INPUT_SETTINGS"),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (i in tries) {
            try {
                startActivity(i)
                return
            } catch (_: Throwable) {}
        }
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
