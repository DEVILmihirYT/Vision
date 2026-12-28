package com.devilmihir.vision;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

public final class AudioUtil {
    public static final int SAMPLE_RATE = 16000;

    private AudioUtil() {}

    /**
     * Creates a 16 kHz mono PCM16 AudioRecord. Tries VOICE_RECOGNITION first
     * (best for ASR) and falls back to MIC if the device refuses it.
     */
    @SuppressLint("MissingPermission")
    public static AudioRecord createRecorder() {
        int minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) minBuf = 3200;
        int bufBytes = Math.max(minBuf * 2, 6400);

        int[] sources = new int[]{
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
        };
        for (int source : sources) {
            try {
                AudioRecord rec = new AudioRecord(source, SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes);
                if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                    return rec;
                }
                rec.release();
            } catch (Throwable ignored) {
                // try next source
            }
        }
        return null;
    }

    /** Simple 2:1 decimation (16 kHz -> 8 kHz) with a tiny box filter to avoid aliasing. */
    public static short[] downsample2(short[] in, int len) {
        int outLen = len / 2;
        short[] out = new short[outLen];
        int prev = in.length > 0 ? in[0] : 0;
        for (int i = 0; i < outLen; i++) {
            int a = in[i * 2];
            int b = in[i * 2 + 1];
            // 3-tap smoothing across neighbours, then take the pair average.
            int smooth = (prev + 2 * a + b) / 4;
            out[i] = (short) smooth;
            prev = b;
        }
        return out;
    }

    /** Records a fixed number of seconds at 16 kHz mono. Call from a background thread. */
    @SuppressLint("MissingPermission")
    public static short[] recordSeconds(int seconds) {
        int total = SAMPLE_RATE * seconds;
        AudioRecord rec = createRecorder();
        if (rec == null) return null;
        short[] out = new short[total];
        int offset = 0;
        try {
            rec.startRecording();
            if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                return null;
            }
            while (offset < total) {
                int want = Math.min(1600, total - offset);
                int n = rec.read(out, offset, want);
                if (n <= 0) break;
                offset += n;
            }
        } catch (Throwable ignored) {
            return null;
        } finally {
            try { rec.stop(); } catch (Throwable ignored) {}
            try { rec.release(); } catch (Throwable ignored) {}
        }
        if (offset < total / 2) return null;
        if (offset == total) return out;
        short[] trimmed = new short[offset];
        System.arraycopy(out, 0, trimmed, 0, offset);
        return trimmed;
    }
}
