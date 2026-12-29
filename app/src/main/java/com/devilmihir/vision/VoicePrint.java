package com.devilmihir.vision;

import android.util.Base64;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/**
 * Lightweight on-device speaker voiceprint.
 *
 * Each voiced 25 ms frame (16 kHz) is converted to 12 MFCCs. Over the utterance
 * we keep the mean/std of the static MFCCs and of their first-order deltas
 * (48 numbers), weighted per block and L2-normalised. Similarity is the cosine
 * between two embeddings.
 *
 * This is intentionally lightweight (no neural speaker model); it is a useful
 * speaker gate, not bank-grade biometrics.
 */
public final class VoicePrint {
    public static final int SAMPLE_RATE = AudioUtil.SAMPLE_RATE;

    private static final int FRAME_LEN = 400;   // 25 ms
    private static final int HOP = 160;         // 10 ms
    private static final int FFT_SIZE = 512;
    private static final int NUM_MEL = 26;
    private static final int NUM_CEPS = 12;     // C1..C12
    private static final int DIM = NUM_CEPS * 4;
    private static final int MIN_VOICED_FRAMES = 12;

    private static final float[] HAMMING = new float[FRAME_LEN];
    private static final float[][] MEL = new float[NUM_MEL][FFT_SIZE / 2 + 1];
    private static final float[][] DCT = new float[NUM_CEPS][NUM_MEL];

    static {
        for (int i = 0; i < FRAME_LEN; i++) {
            HAMMING[i] = (float) (0.54 - 0.46 * Math.cos(2.0 * Math.PI * i / (FRAME_LEN - 1)));
        }

        double fMin = 300.0, fMax = 7600.0;
        double melMin = hzToMel(fMin), melMax = hzToMel(fMax);
        double[] hz = new double[NUM_MEL + 2];
        for (int m = 0; m < NUM_MEL + 2; m++) {
            hz[m] = melToHz(melMin + (melMax - melMin) * m / (NUM_MEL + 1));
        }
        for (int m = 1; m <= NUM_MEL; m++) {
            double left = hz[m - 1], center = hz[m], right = hz[m + 1];
            for (int k = 0; k <= FFT_SIZE / 2; k++) {
                double f = (double) k * SAMPLE_RATE / FFT_SIZE;
                float w = 0f;
                if (f > left && f <= center) {
                    w = (float) ((f - left) / (center - left));
                } else if (f > center && f < right) {
                    w = (float) ((right - f) / (right - center));
                }
                MEL[m - 1][k] = w;
            }
        }

        for (int k = 0; k < NUM_CEPS; k++) {
            for (int m = 0; m < NUM_MEL; m++) {
                DCT[k][m] = (float) Math.cos(Math.PI * (k + 1) * (m + 0.5) / NUM_MEL);
            }
        }
    }

    private VoicePrint() {}

    private static double hzToMel(double hz) {
        return 2595.0 * Math.log10(1.0 + hz / 700.0);
    }

    private static double melToHz(double mel) {
        return 700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0);
    }

    /**
     * Builds a voiceprint embedding from 16 kHz mono PCM16 samples.
     * Returns null if there is not enough voiced speech.
     */
    public static float[] embed(short[] pcm, int length) {
        if (pcm == null) return null;
        int len = Math.min(length, pcm.length);
        if (len < FRAME_LEN * 2) return null;

        float[] x = new float[len];
        x[0] = pcm[0] / 32768f;
        for (int i = 1; i < len; i++) {
            x[i] = (pcm[i] - 0.97f * pcm[i - 1]) / 32768f;
        }

        int frames = (len - FRAME_LEN) / HOP + 1;
        if (frames <= 0) return null;

        float[] energy = new float[frames];
        float maxEnergy = 0f;
        for (int t = 0; t < frames; t++) {
            int off = t * HOP;
            float e = 0f;
            for (int i = 0; i < FRAME_LEN; i++) {
                float v = x[off + i];
                e += v * v;
            }
            energy[t] = e;
            if (e > maxEnergy) maxEnergy = e;
        }
        if (maxEnergy <= 1e-6f) return null;

        // Adaptive voicing threshold: keep frames with meaningful speech energy.
        float threshold = Math.max(4e-4f, maxEnergy * 0.025f);

        float[][] ceps = new float[frames][];
        int voiced = 0;

        float[] re = new float[FFT_SIZE];
        float[] im = new float[FFT_SIZE];
        float[] melE = new float[NUM_MEL];

        for (int t = 0; t < frames; t++) {
            if (energy[t] < threshold) continue;
            int off = t * HOP;
            for (int i = 0; i < FRAME_LEN; i++) {
                re[i] = x[off + i] * HAMMING[i];
                im[i] = 0f;
            }
            for (int i = FRAME_LEN; i < FFT_SIZE; i++) {
                re[i] = 0f;
                im[i] = 0f;
            }
            fft(re, im);

            for (int m = 0; m < NUM_MEL; m++) {
                float sum = 0f;
                float[] filt = MEL[m];
                for (int k = 0; k <= FFT_SIZE / 2; k++) {
                    float p = re[k] * re[k] + im[k] * im[k];
                    sum += filt[k] * p;
                }
                melE[m] = (float) Math.log(Math.max(1e-12, sum));
            }

            float[] c = new float[NUM_CEPS];
            for (int k = 0; k < NUM_CEPS; k++) {
                float sum = 0f;
                for (int m = 0; m < NUM_MEL; m++) {
                    sum += melE[m] * DCT[k][m];
                }
                c[k] = sum;
            }
            ceps[voiced++] = c;
        }

        if (voiced < MIN_VOICED_FRAMES) return null;

        double[] mean = new double[NUM_CEPS];
        double[] sq = new double[NUM_CEPS];
        for (int t = 0; t < voiced; t++) {
            float[] c = ceps[t];
            for (int k = 0; k < NUM_CEPS; k++) {
                double v = c[k];
                mean[k] += v;
                sq[k] += v * v;
            }
        }
        for (int k = 0; k < NUM_CEPS; k++) {
            mean[k] /= voiced;
            sq[k] = sq[k] / voiced - mean[k] * mean[k];
        }

        // First-order deltas over consecutive voiced frames.
        int dCount = 0;
        double[] dMean = new double[NUM_CEPS];
        double[] dSq = new double[NUM_CEPS];
        for (int t = 1; t < voiced - 1; t++) {
            float[] prev = ceps[t - 1];
            float[] next = ceps[t + 1];
            for (int k = 0; k < NUM_CEPS; k++) {
                double d = (next[k] - prev[k]) * 0.5;
                dMean[k] += d;
                dSq[k] += d * d;
            }
            dCount++;
        }
        if (dCount == 0) return null;
        for (int k = 0; k < NUM_CEPS; k++) {
            dMean[k] /= dCount;
            dSq[k] = dSq[k] / dCount - dMean[k] * dMean[k];
        }

        float[] out = new float[DIM];
        for (int k = 0; k < NUM_CEPS; k++) {
            out[k] = (float) mean[k];
            out[NUM_CEPS + k] = (float) Math.sqrt(Math.max(1e-4, sq[k]));
            out[2 * NUM_CEPS + k] = (float) dMean[k];
            out[3 * NUM_CEPS + k] = (float) Math.sqrt(Math.max(1e-4, dSq[k]));
        }

        // Block weighting so the always-positive std blocks do not dominate.
        multiplyBlock(out, 0, 1.0f);
        multiplyBlock(out, NUM_CEPS, 0.6f);
        multiplyBlock(out, 2 * NUM_CEPS, 0.8f);
        multiplyBlock(out, 3 * NUM_CEPS, 0.4f);

        return l2Normalize(out);
    }

    /** Embeds the most recent {@code tailSamples} from a circular ring buffer. */
    public static float[] embedFromRing(short[] ring, int capacity, int filled, int writePos, int tailSamples) {
        int n = Math.min(Math.min(tailSamples, filled), capacity);
        if (n <= 0) return null;
        short[] out = new short[n];
        int start = ((writePos - n) % capacity + capacity) % capacity;
        for (int i = 0; i < n; i++) {
            out[i] = ring[(start + i) % capacity];
        }
        return embed(out, n);
    }

    public static float similarity(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) return -1f;
        float dot = 0f;
        for (int i = 0; i < a.length; i++) dot += a[i] * b[i];
        return dot;
    }

    public static float[] centroid(List<float[]> samples) {
        if (samples == null || samples.isEmpty()) return null;
        float[] sum = new float[DIM];
        int count = 0;
        for (float[] s : samples) {
            if (s == null || s.length != DIM) continue;
            for (int i = 0; i < DIM; i++) sum[i] += s[i];
            count++;
        }
        if (count == 0) return null;
        for (int i = 0; i < DIM; i++) sum[i] /= count;
        return l2Normalize(sum);
    }

    public static String encode(float[] vector) {
        if (vector == null) return "";
        ByteBuffer bb = ByteBuffer.allocate(vector.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : vector) bb.putFloat(v);
        return Base64.encodeToString(bb.array(), Base64.NO_WRAP);
    }

    public static float[] decode(String encoded) {
        if (encoded == null || encoded.isEmpty()) return null;
        try {
            byte[] bytes = Base64.decode(encoded, Base64.NO_WRAP);
            if (bytes.length % 4 != 0) return null;
            ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            float[] out = new float[bytes.length / 4];
            for (int i = 0; i < out.length; i++) out[i] = bb.getFloat();
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void multiplyBlock(float[] v, int start, float factor) {
        for (int i = start; i < start + NUM_CEPS; i++) v[i] *= factor;
    }

    private static float[] l2Normalize(float[] v) {
        double norm = 0.0;
        for (float f : v) norm += (double) f * f;
        norm = Math.sqrt(norm);
        if (norm < 1e-9) return null;
        float inv = (float) (1.0 / norm);
        for (int i = 0; i < v.length; i++) v[i] *= inv;
        return v;
    }

    /** In-place iterative radix-2 FFT. */
    private static void fft(float[] re, float[] im) {
        int n = re.length;
        int j = 0;
        for (int i = 1; i < n; i++) {
            int bit = n >> 1;
            while ((j & bit) != 0) {
                j ^= bit;
                bit >>= 1;
            }
            j ^= bit;
            if (i < j) {
                float tr = re[i]; re[i] = re[j]; re[j] = tr;
                float ti = im[i]; im[i] = im[j]; im[j] = ti;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2.0 * Math.PI / len;
            float wRe = (float) Math.cos(ang);
            float wIm = (float) Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                float curRe = 1f, curIm = 0f;
                for (int k = 0; k < len / 2; k++) {
                    int u = i + k;
                    int v = i + k + len / 2;
                    float vr = re[v] * curRe - im[v] * curIm;
                    float vi = re[v] * curIm + im[v] * curRe;
                    re[v] = re[u] - vr;
                    im[v] = im[u] - vi;
                    re[u] += vr;
                    im[u] += vi;
                    float nextRe = curRe * wRe - curIm * wIm;
                    curIm = curRe * wIm + curIm * wRe;
                    curRe = nextRe;
                }
            }
        }
    }
}
