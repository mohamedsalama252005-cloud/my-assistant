package com.mohamed.assistant

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.runBlocking
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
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
        private const val CHANNEL_ID = "assistant"
        private const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.mohamed.assistant.STOP"
        const val ACTION_PTT = "com.mohamed.assistant.PTT"

        @Volatile var isRunning = false
            private set
        @Volatile var state: State = State.STOPPED
            private set
        @Volatile var lastError: String = ""
            private set
        @Volatile var lastHeard: String = ""
            private set
        @Volatile var lastReply: String = ""
            private set
        @Volatile var pttRequested: Boolean = false

        // --- live diagnostics shown on the home screen
        @Volatile var lastScore: Float = 0f
            private set
        @Volatile var peakScore: Float = 0f
            private set
        @Volatile var lastRms: Float = 0f
            private set
        @Volatile var peakRms: Float = 0f
            private set
        @Volatile var chunks: Long = 0
            private set
        @Volatile var lastChunkMs: Long = 0
            private set
        @Volatile var lastRead: Int = 0
            private set
        @Volatile var recRate: Int = 0
            private set
        @Volatile var recBufBytes: Int = 0
            private set
        @Volatile var recSource: String = "-"
            private set
        @Volatile var recChannels: Int = 0
            private set
        @Volatile var startedAt: Long = 0
            private set
        @Volatile var modelLoadMs: Long = 0
            private set

        fun start(context: Context) {
            val i = Intent(context, AssistantService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i)
            else context.startService(i)
        }

        /** Push to talk: talk now, no wake word involved. */
        fun requestTalk(context: Context) {
            pttRequested = true
            if (!isRunning) start(context)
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

    // audio sources to try, raw first: processed sources can distort wake word audio.
    // We only move on when a source cannot be opened, never because it went quiet.
    private val allSources = listOf(
        MediaRecorder.AudioSource.UNPROCESSED to "UNPROCESSED",
        MediaRecorder.AudioSource.MIC to "MIC",
        MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION"
    )
    private var sourceIndex = 0
    private var sourceName = "UNPROCESSED"
    private var lastPermLog = 0L

    override fun onCreate() {
        super.onCreate()
        Diag.init(this)
        Diag.add("onCreate " + BuildConfig.VERSION_NAME + "/" + BuildConfig.VERSION_CODE + " sdk=" + Build.VERSION.SDK_INT + " mic=" + hasMic())
        prefs = Prefs(this)
        memory = MemoryStore(this)
        sourceIndex = prefs.audioSource.coerceIn(0, allSources.size - 1)

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { th, e ->
            Diag.add("CRASH " + Diag.throwable(e))
            previous?.uncaughtException(th, e)
        }

        createChannel()
        startedAt = SystemClock.elapsedRealtime()
        chunks = 0
        peakScore = 0f
        lastScore = 0f
        peakRms = 0f
        lastRms = 0f
        lastChunkMs = 0
        lastRead = 0
        modelLoadMs = 0

        if (!hasMic()) {
            Diag.add("no RECORD_AUDIO permission, refusing to start the mic service")
            lastError = "إذن المايك مش متفعّل"
            state = State.ERROR
            isRunning = false
            stopSelf()
            return
        }

        try {
            startForeground(NOTIF_ID, buildNotification(State.STARTING))
            Diag.add("startForeground ok")
        } catch (t: Throwable) {
            Diag.add("STARTFOREGROUND FAILED " + Diag.throwable(t))
            lastError = "الخدمة مش قادرة تبدأ: " + (t.message ?: "")
            state = State.ERROR
            isRunning = false
            stopSelf()
            return
        }

        isRunning = true
        state = State.STARTING
        initTts()
        try { tone = ToneGenerator(AudioManager.STREAM_MUSIC, 70) } catch (_: Throwable) {}
        RestartReceiver.scheduleWatchdog(this)
        Diag.add("wake model=" + prefs.wakeModel + " threshold=" + prefs.threshold)
        worker = Thread({ runLoop() }, "assistant-loop").also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_PTT) {
            pttRequested = true
            Diag.add("PTT intent")
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Diag.add("onTaskRemoved")
        if (prefs.enabled) RestartReceiver.scheduleWatchdog(this)
    }

    override fun onDestroy() {
        Diag.add("service onDestroy")
        running = false
        isRunning = false
        state = State.STOPPED
        try { worker?.join(1500) } catch (_: Throwable) {}
        try { tone?.release() } catch (_: Throwable) {}
        try { tts.stop(); tts.shutdown() } catch (_: Throwable) {}
        super.onDestroy()
    }

    // ---------------------------------------------------------------- audio loop

    private fun hasMic(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun runLoop() {
        Diag.add("loop start, mic permission=" + hasMic())
        val detector: WakeWordDetector
        try {
            val t0 = SystemClock.elapsedRealtime()
            detector = WakeWordDetector(this, prefs.wakeModel)
            modelLoadMs = SystemClock.elapsedRealtime() - t0
            Diag.add("wake models loaded in " + modelLoadMs + "ms")
        } catch (t: Throwable) {
            Diag.add("MODEL LOAD FAILED " + Diag.throwable(t))
            fail("مش قادر أحمّل موديل الكلمة")
            return
        }

        val minBuf = AudioRecord.getMinBufferSize(
            WakeWordDetector.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufBytes = maxOf(minBuf, WakeWordDetector.SAMPLE_RATE * 2)
        Diag.add("getMinBufferSize=" + minBuf + " using=" + bufBytes)

        while (running) {
            if (!hasMic()) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastPermLog > 5000) {
                    lastPermLog = now
                    Diag.add("RECORD_AUDIO not granted, cannot open the mic")
                }
                fail("إذن المايك مش متفعّل")
                sleep(2000)
                continue
            }
            if (sourceIndex >= allSources.size) {
                fail("مش قادر أفتح المايك")
                sleep(3000)
                sourceIndex = 0
                continue
            }
            val pair = allSources[sourceIndex]
            sourceName = pair.second
            var record: AudioRecord? = null
            try {
                record = AudioRecord(
                    pair.first,
                    WakeWordDetector.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes
                )
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    Diag.add("AudioRecord not initialized source=" + sourceName + " state=" + record.state)
                    try { record.release() } catch (_: Throwable) {}
                    record = null
                    sourceIndex++
                    continue
                }
                recRate = record.sampleRate
                recBufBytes = bufBytes
                recSource = sourceName
                recChannels = record.channelCount
                Diag.add(
                    "AudioRecord ok source=" + sourceName + " rate=" + record.sampleRate +
                        " ch=" + record.channelCount + " fmt=" + record.audioFormat +
                        " frames=" + record.bufferSizeInFrames + " bufferBytes=" + bufBytes
                )
                record.startRecording()
                Diag.add("startRecording state=" + record.recordingState)
                setState(State.WAKE)
                listen(record, detector)
            } catch (t: Throwable) {
                Diag.add("AUDIO LOOP ERROR " + Diag.throwable(t))
                sourceIndex++
                sleep(1000)
            } finally {
                try { record?.stop() } catch (_: Throwable) {}
                try { record?.release() } catch (_: Throwable) {}
            }
        }
        detector.close()
        Diag.add("loop end")
    }

    private fun listen(record: AudioRecord, detector: WakeWordDetector) {
        val rate = if (recRate > 0) recRate else WakeWordDetector.SAMPLE_RATE
        val readSize = if (rate == WakeWordDetector.SAMPLE_RATE) WakeWordDetector.CHUNK
        else (WakeWordDetector.CHUNK.toLong() * rate / WakeWordDetector.SAMPLE_RATE).toInt()
        Diag.add("read size=" + readSize + " samples at " + rate + "Hz")
        val raw = ShortArray(readSize)
        val framer = Framer()
        var lastTrigger = 0L
        var quiet = 0
        var restart = false

        while (running) {
            if (pttRequested) {
                pttRequested = false
                Diag.add("PTT pressed, recording now")
                handleUtterance(record)
                if (running) setState(State.WAKE)
                continue
            }
            val n = record.read(raw, 0, raw.size)
            lastRead = n
            if (n <= 0) {
                if (n < 0) {
                    Diag.add("AudioRecord read returned " + n)
                    throw RuntimeException("AudioRecord read failed: " + n)
                }
                continue
            }
            val slice = if (n == raw.size) raw else raw.copyOf(n)
            val at16k = if (rate == WakeWordDetector.SAMPLE_RATE) slice else resample(slice, rate)
            framer.push(at16k) { chunk ->
                chunks++
                val level = level01(chunk)
                lastRms = level
                if (level > peakRms) peakRms = level
                val t0 = SystemClock.elapsedRealtime()
                val score = detector.process(chunk)
                lastChunkMs = SystemClock.elapsedRealtime() - t0
                lastScore = score
                if (score > peakScore) peakScore = score
                if (level < 0.0002f) quiet++ else quiet = 0
                if (quiet > 1500) {
                    Diag.add("60s of digital silence on " + sourceName + ", trying the next source")
                    quiet = 0
                    sourceIndex++
                    restart = true
                    return@push
                }
                val now = SystemClock.elapsedRealtime()
                if (score >= prefs.threshold && now - lastTrigger > 1500) {
                    lastTrigger = now
                    Diag.add("WAKE HIT score=" + fmt(score) + " source=" + sourceName)
                    prefs.audioSource = sourceIndex
                    handleUtterance(record)
                    if (running) setState(State.WAKE)
                }
            }
            if (restart) return
        }
    }

    /** Accumulates arbitrary sample counts into exact 80 ms chunks for the detector. */
    private class Framer {
        private var buf = ShortArray(WakeWordDetector.CHUNK)
        private var fill = 0

        fun push(samples: ShortArray, out: (ShortArray) -> Unit) {
            var i = 0
            while (i < samples.size) {
                val take = minOf(WakeWordDetector.CHUNK - fill, samples.size - i)
                System.arraycopy(samples, i, buf, fill, take)
                fill += take
                i += take
                if (fill == WakeWordDetector.CHUNK) {
                    out(buf.copyOf())
                    fill = 0
                }
            }
        }
    }

    private fun resample(input: ShortArray, fromRate: Int): ShortArray {
        val outLen = (input.size.toLong() * WakeWordDetector.SAMPLE_RATE / fromRate).toInt()
        if (outLen <= 0) return ShortArray(0)
        val out = ShortArray(outLen)
        for (i in 0 until outLen) {
            val pos = i.toDouble() * fromRate / WakeWordDetector.SAMPLE_RATE
            val i0 = pos.toInt().coerceIn(0, input.size - 1)
            val i1 = (i0 + 1).coerceAtMost(input.size - 1)
            val frac = pos - i0
            out[i] = (input[i0] * (1 - frac) + input[i1] * frac).roundToInt().toShort()
        }
        return out
    }

    private fun handleUtterance(record: AudioRecord) {
        setState(State.RECORDING)
        try { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 120) } catch (_: Throwable) {}

        var pcm = ShortArray(WakeWordDetector.CHUNK * 64)
        var pcmLen = 0
        val buf = ShortArray(WakeWordDetector.CHUNK)
        var speechSamples = 0
        var silenceSamples = 0
        var totalSamples = 0
        var maxLevel = 0f
        var minLevel = 1f
        val maxSamples = 8 * WakeWordDetector.SAMPLE_RATE
        val speechStop = (1.1f * WakeWordDetector.SAMPLE_RATE).toInt()
        val speechNeeded = (0.2f * WakeWordDetector.SAMPLE_RATE).toInt()

        while (running && totalSamples < maxSamples) {
            val n = record.read(buf, 0, buf.size)
            if (n <= 0) continue
            totalSamples += n
            if (pcmLen + n > pcm.size) {
                var newSize = pcm.size * 2
                while (newSize < pcmLen + n) newSize *= 2
                pcm = pcm.copyOf(newSize)
            }
            System.arraycopy(buf, 0, pcm, pcmLen, n)
            pcmLen += n
            val level = level01(if (n == buf.size) buf else buf.copyOf(n))
            if (level > maxLevel) maxLevel = level
            if (level < minLevel) minLevel = level
            if (level > 0.008f) {
                speechSamples += n
                silenceSamples = 0
            } else {
                silenceSamples += n
            }
            if (speechSamples >= speechNeeded && silenceSamples >= speechStop) break
        }
        Diag.add(
            "recorded speech=" + speechSamples + " silence=" + silenceSamples + " total=" + totalSamples +
                " maxLevel=" + fmt(maxLevel) + " minLevel=" + fmt(minLevel) + " source=" + sourceName
        )

        if (pcmLen < 4800) {
            Diag.add("nothing captured, dropping")
            return
        }

        val apiKey = prefs.apiKey
        if (apiKey.isBlank()) {
            lastError = "محتاج مفتاح Gemini في الإعدادات"
            Diag.add("no api key")
            say("محتاج مفتاح جوجل في الإعدادات الأول.")
            return
        }

        setState(State.THINKING)
        val wav = WavUtil.toWav(pcm.copyOf(pcmLen), WakeWordDetector.SAMPLE_RATE)
        Diag.add("sending " + wav.size + " bytes to Gemini")
        val answer = try {
            askGemini(apiKey, wav)
        } catch (t: Throwable) {
            Diag.add("GEMINI ERROR " + Diag.throwable(t))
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
        Diag.add("reply " + answer.reply.length + " chars: " + answer.reply.take(60))
        setState(State.SPEAKING)
        say(answer.reply)
    }

    private fun askGemini(apiKey: String, wav: ByteArray): GeminiClient.Reply {
        val order = LinkedHashSet<String>()
        prefs.model.takeIf { it.isNotBlank() }?.let { order.add(it) }
        prefs.resolvedModel.takeIf { it.isNotBlank() }?.let { order.add(it) }
        try {
            order.addAll(runBlocking { GeminiClient.rankedModels(apiKey) }.take(4))
        } catch (t: Throwable) {
            Diag.add("could not list models: " + (t.message ?: ""))
        }
        if (order.isEmpty()) throw IllegalStateException("مفيش موديل متاح")

        var last: Throwable? = null
        for (model in order) {
            Diag.add("gemini try model=" + model + " keyLen=" + apiKey.length)
            var attempt = 0
            while (attempt < 2) {
                attempt++
                try {
                    val reply = runBlocking {
                        GeminiClient.ask(apiKey, model, SystemPrompt.text(), memory.recent(12), wav)
                    }
                    prefs.resolvedModel = model
                    Diag.add("gemini ok on " + model)
                    return reply
                } catch (e: Throwable) {
                    last = e
                    val msg = e.message ?: ""
                    Diag.add("gemini model=" + model + " attempt=" + attempt + " failed: " + msg.take(220))
                    val retryable = msg.contains("HTTP 5")
                    val tryNextModel = msg.contains("HTTP 404") || msg.contains("HTTP 400") ||
                        msg.contains("HTTP 5")
                    if (retryable && attempt < 2) {
                        sleep(800)
                        continue
                    }
                    if (tryNextModel) break
                    throw e
                }
            }
        }
        throw last ?: IllegalStateException("مفيش موديل رد")
    }

    private fun friendly(t: Throwable): String {
        val m = t.message ?: ""
        return when {
            m.contains("HTTP 429") -> "الحد اليومي خلص، جرب بعد شوية. (429)"
            m.contains("HTTP 400") || m.contains("HTTP 401") || m.contains("HTTP 403") ->
                "المفتاح مرفوض، اعمله من جديد في الإعدادات. (" + m.take(60) + ")"
            m.contains("HTTP 404") -> "الموديل مش موجود. (" + m.take(60) + ")"
            m.contains("HTTP 5") -> "جوجل مش متاح دلوقتي. (" + m.take(60) + ")"
            m.contains("Unable to resolve host") || m.contains("timeout") || m.contains("Failed to connect") ||
                m.contains("UnknownHost") -> "النت مش شغال."
            else -> if (m.isBlank()) "حصلت مشكلة، جرب تاني." else m.take(140)
        }
    }

    // ---------------------------------------------------------------- speech out

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            Diag.add("tts init status=" + status)
            if (status == TextToSpeech.SUCCESS) {
                try {
                    var r = tts.setLanguage(Locale("ar", "EG"))
                    Diag.add("tts ar-EG -> " + r)
                    if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                        r = tts.setLanguage(Locale("ar"))
                        Diag.add("tts ar -> " + r)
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
                            Diag.add("tts onError " + utteranceId)
                            utteranceLatch?.countDown()
                        }
                        override fun onError(utteranceId: String?, errorCode: Int) {
                            Diag.add("tts onError " + utteranceId + " code=" + errorCode)
                            utteranceLatch?.countDown()
                        }
                    })
                } catch (t: Throwable) {
                    Diag.add("TTS SETUP ERROR " + Diag.throwable(t))
                }
            } else {
                lastError = "الصوت مش شغال على الموبايل"
            }
        }
    }

    private fun say(text: String) {
        if (text.isBlank()) return
        if (!ttsReady) {
            Diag.add("tts not ready, would say: " + text.take(80))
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

    private fun level01(buf: ShortArray): Float {
        var sum = 0.0
        for (v in buf) sum += v.toDouble() * v.toDouble()
        return (sqrt(sum / buf.size) / 32768.0).toFloat()
    }

    private fun fmt(v: Float): String = String.format(Locale.US, "%.3f", v)

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }
}
