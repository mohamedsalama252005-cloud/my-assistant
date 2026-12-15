package com.mohamed.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.runBlocking
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

class AssistantService : Service() {

    enum class State(val ar: String) {
        STARTING("بجهز..."),
        WAKE("شغال، قول الكلمة"),
        RECORDING("بسمعك..."),
        THINKING("بفكر..."),
        SPEAKING("برد عليك..."),
        ERROR("فيه مشكلة"),
        STOPPED("واقف")
    }

    companion object {
        private const val TAG = "Assistant"
        private const val CHANNEL_ID = "assistant"
        private const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.mohamed.assistant.STOP"

        @Volatile
        var isRunning = false
            private set

        @Volatile
        var state: State = State.STOPPED
            private set

        @Volatile
        var lastError: String = ""
            private set

        @Volatile
        var lastHeard: String = ""
            private set

        @Volatile
        var lastReply: String = ""
            private set

        /** Live wake word score, so the app can show how close it is to firing. */
        @Volatile
        var lastScore: Float = 0f
            private set

        @Volatile
        var peakScore: Float = 0f
            private set

        fun start(context: Context) {
            val i = Intent(context, AssistantService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i)
            else context.startService(i)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AssistantService::class.java))
        }
    }

    private lateinit var prefs: Prefs
    private lateinit var memory: MemoryStore
    private lateinit var tts: TextToSpeech
    private var ttsReady = false
    private var utteranceLatch: CountDownLatch? = null
    private var tone: ToneGenerator? = null
    private var running = true
    private var worker: Thread? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        memory = MemoryStore(this)
        createChannel()
        isRunning = true
        peakScore = 0f
        lastScore = 0f
        state = State.STARTING
        startForeground(NOTIF_ID, buildNotification(State.STARTING))
        initTts()
        try { tone = ToneGenerator(AudioManager.STREAM_MUSIC, 70) } catch (_: Throwable) {}
        RestartReceiver.scheduleWatchdog(this)
        worker = Thread({ runLoop() }, "assistant-loop").also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (prefs.enabled) RestartReceiver.scheduleWatchdog(this)
    }

    override fun onDestroy() {
        running = false
        isRunning = false
        state = State.STOPPED
        try { worker?.join(1500) } catch (_: Throwable) {}
        try { tone?.release() } catch (_: Throwable) {}
        try { tts.stop(); tts.shutdown() } catch (_: Throwable) {}
        super.onDestroy()
    }

    // ---------------------------------------------------------------- audio loop

    private fun runLoop() {
        val detector: WakeWordDetector
        try {
            detector = WakeWordDetector(this, prefs.wakeModel)
        } catch (t: Throwable) {
            Log.e(TAG, "wake model failed to load", t)
            fail("مش قادر أحمّل موديل الكلمة")
            return
        }

        val minBuf = AudioRecord.getMinBufferSize(
            WakeWordDetector.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufBytes = maxOf(minBuf, WakeWordDetector.CHUNK * 2 * 8)

        while (running) {
            var record: AudioRecord? = null
            try {
                record = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    WakeWordDetector.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes
                )
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    fail("مش قادر أفتح المايك")
                    sleep(3000)
                    continue
                }
                record.startRecording()
                setState(State.WAKE)
                listen(record, detector)
            } catch (t: Throwable) {
                Log.e(TAG, "audio loop error", t)
                sleep(1500)
            } finally {
                try { record?.stop() } catch (_: Throwable) {}
                try { record?.release() } catch (_: Throwable) {}
            }
        }
        detector.close()
    }

    private fun listen(record: AudioRecord, detector: WakeWordDetector) {
        val chunk = ShortArray(WakeWordDetector.CHUNK)
        var lastTrigger = 0L
        while (running) {
            val n = record.read(chunk, 0, chunk.size)
            if (n != chunk.size) {
                if (n < 0) throw RuntimeException("AudioRecord read failed: $n")
                continue
            }
            val score = detector.process(chunk)
            lastScore = score
            if (score > peakScore) peakScore = score
            val now = SystemClock.elapsedRealtime()
            if (score >= prefs.threshold && now - lastTrigger > 1500) {
                lastTrigger = now
                Log.i(TAG, "wake word hit, score=$score")
                handleUtterance(record)
                if (running) setState(State.WAKE)
            }
        }
    }

    private fun handleUtterance(record: AudioRecord) {
        setState(State.RECORDING)
        try { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 120) } catch (_: Throwable) {}

        var pcm = ShortArray(WakeWordDetector.CHUNK * 64)
        var pcmLen = 0
        val chunk = ShortArray(WakeWordDetector.CHUNK)
        var speech = 0
        var silence = 0
        var total = 0
        val maxChunks = 190 // ~15 seconds

        while (running && total < maxChunks) {
            val n = record.read(chunk, 0, chunk.size)
            if (n != chunk.size) continue
            total++
            if (pcmLen + chunk.size > pcm.size) pcm = pcm.copyOf(pcm.size * 2)
            System.arraycopy(chunk, 0, pcm, pcmLen, chunk.size)
            pcmLen += chunk.size
            if (rms(chunk) > 500.0) {
                speech++
                silence = 0
            } else {
                silence++
            }
            if (speech >= 3 && silence >= 14) break
            if (speech == 0 && total >= 26) break
        }

        if (speech < 3 || pcmLen < 6400) {
            Log.i(TAG, "nothing said after wake word")
            return
        }

        val apiKey = prefs.apiKey
        if (apiKey.isBlank()) {
            lastError = "محتاج مفتاح Gemini في الإعدادات"
            say("محتاج مفتاح جوجل في الإعدادات الأول.")
            return
        }

        setState(State.THINKING)
        val wav = WavUtil.toWav(pcm.copyOf(pcmLen), WakeWordDetector.SAMPLE_RATE)
        val answer = try {
            askGemini(apiKey, wav)
        } catch (t: Throwable) {
            Log.e(TAG, "gemini failed", t)
            val msg = friendly(t)
            lastError = msg
            setState(State.ERROR)
            say(msg)
            return
        }

        if (answer.heard.isNotBlank()) {
            lastHeard = answer.heard
            memory.append("user", answer.heard)
        }
        lastReply = answer.reply
        memory.append("model", answer.reply)
        lastError = ""
        setState(State.SPEAKING)
        say(answer.reply)
    }

    private fun askGemini(apiKey: String, wav: ByteArray): GeminiClient.Reply {
        var model = prefs.model.ifBlank { prefs.resolvedModel }
        if (model.isBlank()) {
            model = runBlocking { GeminiClient.pickModel(apiKey) }
            prefs.resolvedModel = model
        }
        return try {
            runBlocking {
                GeminiClient.ask(apiKey, model, SystemPrompt.text(), memory.recent(12), wav)
            }
        } catch (e: GeminiClient.ModelGoneException) {
            val fresh = runBlocking { GeminiClient.pickModel(apiKey) }
            prefs.resolvedModel = fresh
            runBlocking {
                GeminiClient.ask(apiKey, fresh, SystemPrompt.text(), memory.recent(12), wav)
            }
        }
    }

    private fun friendly(t: Throwable): String {
        val m = t.message ?: ""
        return when {
            m.contains("حد يومي") || m.contains("429") -> "الحد اليومي خلص، جرب بعد شوية."
            m.contains("المفتاح") -> "المفتاح فيه مشكلة، راجعه في الإعدادات."
            m.contains("سيرفر") -> "جوجل مش متاح دلوقتي."
            m.contains("Unable to resolve host") || m.contains("timeout") || m.contains("Failed to connect") ->
                "النت مش شغال."
            else -> if (m.isBlank()) "حصلت مشكلة، جرب تاني." else m.take(120)
        }
    }

    // ---------------------------------------------------------------- speech out

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                try {
                    var r = tts.setLanguage(Locale("ar", "EG"))
                    if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                        r = tts.setLanguage(Locale("ar"))
                    }
                    ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
                    if (!ttsReady) lastError = "مفيش صوت عربي على الموبايل"
                    tts.setSpeechRate(0.98f)
                    tts.setPitch(1.0f)
                    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            utteranceLatch?.countDown()
                        }
                        @Deprecated("deprecated in API 21")
                        override fun onError(utteranceId: String?) {
                            utteranceLatch?.countDown()
                        }
                        override fun onError(utteranceId: String?, errorCode: Int) {
                            utteranceLatch?.countDown()
                        }
                    })
                } catch (t: Throwable) {
                    Log.e(TAG, "tts setup failed", t)
                }
            } else {
                lastError = "الصوت مش شغال على الموبايل"
            }
        }
    }

    private fun say(text: String) {
        if (text.isBlank()) return
        if (!ttsReady) {
            Log.w(TAG, "tts not ready, would say: $text")
            return
        }
        val latch = CountDownLatch(1)
        utteranceLatch = latch
        val id = "u" + SystemClock.elapsedRealtime()
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        try { latch.await(90, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        utteranceLatch = null
    }

    // ---------------------------------------------------------------- plumbing

    private fun setState(s: State) {
        state = s
        updateNotification(s)
    }

    private fun fail(message: String) {
        lastError = message
        setState(State.ERROR)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(CHANNEL_ID, "المساعد", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(s: State): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("المساعد")
            .setContentText(s.ar)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .build()
    }

    private fun updateNotification(s: State) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(s))
        } catch (_: Throwable) {}
    }

    private fun rms(buf: ShortArray): Double {
        var sum = 0.0
        for (v in buf) sum += v.toDouble() * v.toDouble()
        return sqrt(sum / buf.size)
    }

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }
}
