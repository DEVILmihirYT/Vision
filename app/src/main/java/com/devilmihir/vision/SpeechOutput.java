package com.devilmihir.vision;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.util.Locale;

/**
 * Small TextToSpeech wrapper. Tracks whether Vision is speaking so the
 * microphone pipeline can ignore its own voice (prevents self-triggering).
 */
public final class SpeechOutput {
    private final Handler main = new Handler(Looper.getMainLooper());
    private TextToSpeech tts;
    private volatile boolean ready = false;
    private volatile boolean initFailed = false;
    private volatile boolean speaking = false;
    private volatile long speakStartMs = 0L;
    private volatile long speakBudgetMs = 0L;
    private volatile String pendingText = null;
    private int utteranceCounter = 0;

    public SpeechOutput(Context context) {
        final Context app = context.getApplicationContext();
        tts = new TextToSpeech(app, status -> {
            if (status == TextToSpeech.SUCCESS) {
                int r = tts.setLanguage(new Locale("en", "IN"));
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(Locale.US);
                }
                tts.setSpeechRate(1.12f);
                tts.setPitch(1.0f);
                ready = true;
                String pending = pendingText;
                pendingText = null;
                if (pending != null) doSpeak(pending);
            } else {
                initFailed = true;
                speaking = false;
            }
        });
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String utteranceId) { speaking = true; }

            @Override public void onDone(String utteranceId) { speaking = false; }

            @Override @SuppressWarnings("deprecation")
            public void onError(String utteranceId) { speaking = false; }

            @Override public void onStop(String utteranceId, boolean interrupted) { speaking = false; }
        });
    }

    public void speak(final String text) {
        if (text == null || text.trim().isEmpty()) return;
        final String clean = text.trim();
        // Rough budget in case an engine never fires onDone (long screen reads need time).
        speakBudgetMs = Math.max(3000L, Math.min(90000L, clean.length() * 110L + 3000L));
        speakStartMs = SystemClock.elapsedRealtime();
        speaking = true;
        main.post(() -> {
            if (initFailed) {
                speaking = false;
                return;
            }
            if (ready) {
                doSpeak(clean);
            } else {
                pendingText = clean;
            }
        });
    }

    private void doSpeak(String text) {
        try {
            utteranceCounter++;
            speakStartMs = SystemClock.elapsedRealtime();
            speaking = true;
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "vision-" + utteranceCounter);
        } catch (Throwable t) {
            speaking = false;
        }
    }

    /** True while TTS is speaking, with a timeout guard so Vision can never stay muted forever. */
    public boolean isSpeaking() {
        if (!speaking) return false;
        if (SystemClock.elapsedRealtime() - speakStartMs > speakBudgetMs) {
            speaking = false;
            return false;
        }
        return true;
    }

    public void stop() {
        speaking = false;
        pendingText = null;
        if (tts != null) {
            try { tts.stop(); } catch (Throwable ignored) {}
        }
    }

    public void shutdown() {
        speaking = false;
        ready = false;
        pendingText = null;
        if (tts != null) {
            try { tts.stop(); } catch (Throwable ignored) {}
            try { tts.shutdown(); } catch (Throwable ignored) {}
            tts = null;
        }
    }
}
