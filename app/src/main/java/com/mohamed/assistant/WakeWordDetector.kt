package com.mohamed.assistant

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import java.nio.FloatBuffer

/**
 * Offline wake word detection: a Kotlin port of the openWakeWord streaming pipeline
 * (mel spectrogram -> speech embedding -> wake word model), running fully on the phone.
 * No account, key or network is needed for detection.
 */
class WakeWordDetector(context: Context, wakeModelAsset: String) {

    private val env = OrtEnvironment.getEnvironment()
    private val opts = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(1)
        setInterOpNumThreads(1)
    }

    private val melSession: OrtSession
    private val embSession: OrtSession
    private val wwSession: OrtSession
    private val melInput: String
    private val embInput: String
    private val wwInput: String

    private val raw = ArrayDeque<Float>(RAW_MAX + CHUNK)
    private val melBuf = ArrayList<FloatArray>(MEL_MAX)
    private val featBuf = ArrayList<FloatArray>(FEAT_MAX + 8)

    private var accum = 0
    private var scored = 0

    init {
        melSession = env.createSession(readAsset(context, "melspectrogram.onnx"), opts)
        embSession = env.createSession(readAsset(context, "embedding_model.onnx"), opts)
        wwSession = env.createSession(readAsset(context, wakeModelAsset), opts)
        melInput = melSession.inputNames.iterator().next()
        embInput = embSession.inputNames.iterator().next()
        wwInput = wwSession.inputNames.iterator().next()
        repeat(76) { melBuf.add(FloatArray(MEL_BINS) { 1.0f }) }
        repeat(N_FEATURES) { featBuf.add(FloatArray(EMB_DIM)) }
    }

    /** Feed exactly one 80 ms chunk of 16 kHz PCM. Returns the wake word score (0..1). */
    fun process(chunk: ShortArray): Float {
        for (v in chunk) raw.addLast(v.toFloat())
        while (raw.size > RAW_MAX) raw.removeFirst()

        accum += chunk.size
        var score = 0f
        if (accum < CHUNK || accum % CHUNK != 0) return 0f

        val segLen = minOf(accum + 480, raw.size)
        val seg = FloatArray(segLen)
        var i = 0
        var written = 0
        val first = raw.size - segLen
        for (v in raw) {
            if (i >= first) seg[written++] = v
            i++
        }

        val frames = runMel(seg)
        melBuf.addAll(frames)
        while (melBuf.size > MEL_MAX) melBuf.removeAt(0)

        for (k in (accum / CHUNK - 1) downTo 0) {
            val ndx = -8 * k
            val start = melBuf.size - 76 + ndx
            val end = melBuf.size + ndx
            if (start >= 0 && end <= melBuf.size && end - start == 76) {
                featBuf.add(runEmbedding(start))
            }
        }
        while (featBuf.size > FEAT_MAX) featBuf.removeAt(0)

        accum = 0
        score = runWakeWord()
        if (scored < 5) score = 0f
        scored++
        return score
    }

    fun close() {
        try { melSession.close() } catch (_: Throwable) {}
        try { embSession.close() } catch (_: Throwable) {}
        try { wwSession.close() } catch (_: Throwable) {}
    }

    private fun runMel(seg: FloatArray): List<FloatArray> {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(seg), longArrayOf(1, seg.size.toLong())).use { input ->
            melSession.run(mapOf(melInput to input)).use { res ->
                val out = res[0] as OnnxTensor
                val info = out.info as TensorInfo
                val dims = info.shape
                var total = 1
                for (d in dims) total *= d.toInt()
                // The mel model returns [frames, 1, 1, 32]; derive frames from the total size so
                // the shape's dynamic dimensions never matter.
                val frames = total / MEL_BINS
                val flat = FloatArray(total)
                out.floatBuffer.get(flat)
                val list = ArrayList<FloatArray>(frames)
                var p = 0
                for (f in 0 until frames) {
                    val frame = FloatArray(MEL_BINS)
                    for (b in 0 until MEL_BINS) {
                        frame[b] = flat[p] / 10.0f + 2.0f
                        p++
                    }
                    list.add(frame)
                }
                return list
            }
        }
    }

    private fun runEmbedding(start: Int): FloatArray {
        val data = FloatArray(76 * MEL_BINS)
        var p = 0
        for (f in 0 until 76) {
            val frame = melBuf[start + f]
            for (b in 0 until MEL_BINS) {
                data[p++] = frame[b]
            }
        }
        OnnxTensor.createTensor(
            env, FloatBuffer.wrap(data),
            longArrayOf(1, 76, MEL_BINS.toLong(), 1)
        ).use { input ->
            embSession.run(mapOf(embInput to input)).use { res ->
                val out = res[0] as OnnxTensor
                val info = out.info as TensorInfo
                var total = 1
                for (d in info.shape) total *= d.toInt()
                val flat = FloatArray(total)
                out.floatBuffer.get(flat)
                val emb = FloatArray(EMB_DIM)
                System.arraycopy(flat, 0, emb, 0, minOf(EMB_DIM, total))
                return emb
            }
        }
    }

    private fun runWakeWord(): Float {
        if (featBuf.size < N_FEATURES) return 0f
        val data = FloatArray(N_FEATURES * EMB_DIM)
        var p = 0
        val start = featBuf.size - N_FEATURES
        for (i in 0 until N_FEATURES) {
            val v = featBuf[start + i]
            for (j in 0 until EMB_DIM) data[p++] = v[j]
        }
        OnnxTensor.createTensor(
            env, FloatBuffer.wrap(data),
            longArrayOf(1, N_FEATURES.toLong(), EMB_DIM.toLong())
        ).use { input ->
            wwSession.run(mapOf(wwInput to input)).use { res ->
                val out = res[0] as OnnxTensor
                val flat = FloatArray(1)
                out.floatBuffer.get(flat)
                return flat[0]
            }
        }
    }

    private fun readAsset(context: Context, name: String): ByteArray =
        context.assets.open(name).use { it.readBytes() }

    companion object {
        const val SAMPLE_RATE = 16000
        const val CHUNK = 1280
        private const val MEL_BINS = 32
        private const val EMB_DIM = 96
        private const val N_FEATURES = 16
        private const val MEL_MAX = 970
        private const val FEAT_MAX = 120
        private const val RAW_MAX = 160000
    }
}
