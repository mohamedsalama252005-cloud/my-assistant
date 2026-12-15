import ai.onnxruntime.*;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;

public class WakeWordCheck {
    static final int CHUNK = 1280, MEL_BINS = 32, EMB_DIM = 96, N_FEATURES = 16;
    static final int MEL_MAX = 970, FEAT_MAX = 120, RAW_MAX = 160000;

    OrtEnvironment env = OrtEnvironment.getEnvironment();
    OrtSession melS, embS, wwS;
    String melIn, embIn, wwIn;
    ArrayDeque<Float> raw = new ArrayDeque<>();
    ArrayList<float[]> melBuf = new ArrayList<>();
    ArrayList<float[]> featBuf = new ArrayList<>();
    int accum = 0, scored = 0;

    WakeWordCheck(String dir, String ww) throws Exception {
        OrtSession.SessionOptions o = new OrtSession.SessionOptions();
        o.setIntraOpNumThreads(1);
        o.setInterOpNumThreads(1);
        melS = env.createSession(Files.readAllBytes(Paths.get(dir, "melspectrogram.onnx")), o);
        embS = env.createSession(Files.readAllBytes(Paths.get(dir, "embedding_model.onnx")), o);
        wwS = env.createSession(Files.readAllBytes(Paths.get(dir, ww)), o);
        melIn = melS.getInputNames().iterator().next();
        embIn = embS.getInputNames().iterator().next();
        wwIn = wwS.getInputNames().iterator().next();
        System.out.println("inputs: mel=" + melIn + " emb=" + embIn + " ww=" + wwIn);
        for (int i = 0; i < 76; i++) { float[] f = new float[MEL_BINS]; Arrays.fill(f, 1.0f); melBuf.add(f); }
        for (int i = 0; i < N_FEATURES; i++) featBuf.add(new float[EMB_DIM]);
    }

    List<float[]> runMel(float[] seg) throws Exception {
        try (OnnxTensor in = OnnxTensor.createTensor(env, FloatBuffer.wrap(seg), new long[]{1, seg.length});
             OrtSession.Result res = melS.run(Collections.singletonMap(melIn, in))) {
            OnnxTensor out = (OnnxTensor) res.get(0);
            long[] dims = ((TensorInfo) out.getInfo()).getShape();
            int total = 1; for (long d : dims) total *= (int) d;
            int frames = total / MEL_BINS;
            FloatBuffer fb = out.getFloatBuffer();
            float[] flat = new float[total];
            fb.get(flat);
            List<float[]> list = new ArrayList<>(frames);
            int p = 0;
            for (int f = 0; f < frames; f++) {
                float[] frame = new float[MEL_BINS];
                for (int b = 0; b < MEL_BINS; b++) frame[b] = flat[p++] / 10.0f + 2.0f;
                list.add(frame);
            }
            return list;
        }
    }

    float[] runEmb(int start) throws Exception {
        float[] data = new float[76 * MEL_BINS];
        int p = 0;
        for (int f = 0; f < 76; f++) {
            float[] fr = melBuf.get(start + f);
            for (int b = 0; b < MEL_BINS; b++) data[p++] = fr[b];
        }
        try (OnnxTensor in = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), new long[]{1, 76, MEL_BINS, 1});
             OrtSession.Result res = embS.run(Collections.singletonMap(embIn, in))) {
            OnnxTensor out = (OnnxTensor) res.get(0);
            long[] dims = ((TensorInfo) out.getInfo()).getShape();
            int total = 1; for (long d : dims) total *= (int) d;
            float[] flat = new float[total];
            out.getFloatBuffer().get(flat);
            float[] emb = new float[EMB_DIM];
            System.arraycopy(flat, 0, emb, 0, Math.min(EMB_DIM, total));
            return emb;
        }
    }

    float runWw() throws Exception {
        if (featBuf.size() < N_FEATURES) return 0f;
        float[] data = new float[N_FEATURES * EMB_DIM];
        int p = 0, start = featBuf.size() - N_FEATURES;
        for (int i = 0; i < N_FEATURES; i++) {
            float[] v = featBuf.get(start + i);
            for (int j = 0; j < EMB_DIM; j++) data[p++] = v[j];
        }
        try (OnnxTensor in = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), new long[]{1, N_FEATURES, EMB_DIM});
             OrtSession.Result res = wwS.run(Collections.singletonMap(wwIn, in))) {
            OnnxTensor out = (OnnxTensor) res.get(0);
            float[] flat = new float[1];
            out.getFloatBuffer().get(flat);
            return flat[0];
        }
    }

    float process(short[] chunk) throws Exception {
        for (short v : chunk) raw.addLast((float) v);
        while (raw.size() > RAW_MAX) raw.removeFirst();
        accum += chunk.length;
        if (accum < CHUNK || accum % CHUNK != 0) return 0f;

        int segLen = Math.min(accum + 480, raw.size());
        float[] seg = new float[segLen];
        int i = 0, written = 0, first = raw.size() - segLen;
        for (Float v : raw) { if (i >= first) seg[written++] = v; i++; }

        melBuf.addAll(runMel(seg));
        while (melBuf.size() > MEL_MAX) melBuf.remove(0);

        for (int k = accum / CHUNK - 1; k >= 0; k--) {
            int ndx = -8 * k;
            int start = melBuf.size() - 76 + ndx;
            int end = melBuf.size() + ndx;
            if (start >= 0 && end <= melBuf.size() && end - start == 76) featBuf.add(runEmb(start));
        }
        while (featBuf.size() > FEAT_MAX) featBuf.remove(0);
        accum = 0;
        float score = runWw();
        if (scored < 5) score = 0f;
        scored++;
        return score;
    }

    static short[] readWav(String path) throws Exception {
        byte[] all = Files.readAllBytes(Paths.get(path));
        int pos = 12;
        while (pos + 8 <= all.length) {
            String id = new String(all, pos, 4, "US-ASCII");
            int size = ByteBuffer.wrap(all, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if (id.equals("data")) {
                short[] out = new short[size / 2];
                ByteBuffer bb = ByteBuffer.wrap(all, pos + 8, size).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < out.length; i++) out[i] = bb.getShort();
                return out;
            }
            pos += 8 + size + (size % 2);
        }
        throw new IllegalStateException("no data chunk");
    }

    /**
     * Runs the same pipeline the app runs, on the same ONNX Runtime Java API.
     * Usage: java -cp onnxruntime.jar:. WakeWordCheck <models dir> <file.wav> [more.wav ...]
     * The models dir holds melspectrogram.onnx, embedding_model.onnx and the wake word models.
     */
    public static void main(String[] args) throws Exception {
        String models = args.length > 0 ? args[0] : "app/src/main/assets";
        for (int w = 1; w < args.length; w++) {
            short[] a = readWav(args[w]);
            short[] padded = new short[a.length + 6 * CHUNK];
            System.arraycopy(a, 0, padded, 3 * CHUNK, a.length);
            int rem = padded.length % CHUNK;
            if (rem != 0) padded = Arrays.copyOf(padded, padded.length + CHUNK - rem);
            for (String ww : new String[]{"hey_jarvis_v0.1.onnx", "alexa_v0.1.onnx"}) {
                WakeWordCheck m = new WakeWordCheck(models, ww);
                float max = 0f;
                for (int i = 0; i + CHUNK <= padded.length; i += CHUNK) {
                    short[] c = Arrays.copyOfRange(padded, i, i + CHUNK);
                    max = Math.max(max, m.process(c));
                }
                System.out.printf("%s %s max=%.4f%n", args[w].substring(args[w].lastIndexOf('/') + 1), ww, max);
            }
        }
    }
}
