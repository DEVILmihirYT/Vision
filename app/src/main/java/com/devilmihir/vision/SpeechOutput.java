package com.devilmihir.vision;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Natural bilingual TextToSpeech wrapper.
 *
 * Prefers the Google TTS engine and its highest-quality Hindi (hi-IN) and
 * Indian-English (en-IN) voices. Text is split by script (Devanagari vs Latin)
 * and each segment is spoken with the matching voice, so mixed Hindi + English
 * replies sound natural instead of being read by one mismatched voice.
 *
 * Also supports streaming: {@link #append(String)} queues extra text behind
 * what is already playing, letting the brain start speaking the first sentence
 * while the rest of the answer is still being generated.
 *
 * Tracks whether Vision is speaking so the microphone pipeline can ignore its
 * own voice (prevents self-triggering).
 */
public final class SpeechOutput {
    private static final int LANG_EN = 0;
    private static final int LANG_HI = 1;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger outstanding = new AtomicInteger(0);
    private TextToSpeech tts;
    private volatile boolean ready = false;
    private volatile boolean initFailed = false;
    private volatile boolean speaking = false;
    private volatile long speakStartMs = 0L;
    private volatile long speakBudgetMs = 0L;
    private volatile int generation = 0;
    private volatile String pendingText = null;
    private volatile String voiceInfo = "Preparing natural voice...";
    private volatile boolean muted = false;
    private volatile boolean interrupted = false;
    private volatile Runnable onSpeechStart;
    private volatile Runnable onSpeechDone;

    // Main-thread only.
    private Voice hiVoice;
    private Voice enVoice;
    private Locale hiLocale = new Locale("hi", "IN");
    private Locale enLocale = new Locale("en", "IN");
    private int idSeq = 0;

    private static final class Segment {
        final String text;
        final int lang;

        Segment(String text, int lang) {
            this.text = text;
            this.lang = lang;
        }
    }

    public SpeechOutput(Context context) {
        final Context app = context.getApplicationContext();
        String engine = pickEngine(app);
        TextToSpeech.OnInitListener init = status -> {
            if (status == TextToSpeech.SUCCESS) {
                main.post(() -> setupVoicesAndResume());
            } else {
                initFailed = true;
                speaking = false;
                outstanding.set(0);
                voiceInfo = "Text-to-speech not initialized";
            }
        };
        try {
            tts = engine != null ? new TextToSpeech(app, init, engine) : new TextToSpeech(app, init);
        } catch (Throwable t) {
            try {
                tts = new TextToSpeech(app, init);
            } catch (Throwable t2) {
                initFailed = true;
                voiceInfo = "Text-to-speech unavailable";
            }
        }
        if (tts != null) {
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String utteranceId) {
                    if (belongsToCurrent(utteranceId)) speaking = true;
                }

                @Override public void onDone(String utteranceId) {
                    finishOne(utteranceId);
                }

                @Override @SuppressWarnings("deprecation")
                public void onError(String utteranceId) {
                    finishOne(utteranceId);
                }

                @Override public void onStop(String utteranceId, boolean interrupted) {
                    finishOne(utteranceId);
                }
            });
        }
    }

    private static String pickEngine(Context app) {
        try {
            Intent i = new Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE);
            List<ResolveInfo> list = app.getPackageManager().queryIntentServices(i, 0);
            if (list == null) return null;
            for (ResolveInfo ri : list) {
                if (ri.serviceInfo != null && ri.serviceInfo.packageName != null
                        && ri.serviceInfo.packageName.contains("google.android.tts")) {
                    return ri.serviceInfo.packageName;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private boolean belongsToCurrent(String utteranceId) {
        return utteranceId != null && utteranceId.startsWith("v" + generation + "-");
    }

    private void finishOne(String utteranceId) {
        if (!belongsToCurrent(utteranceId)) return;
        int left = outstanding.decrementAndGet();
        if (left <= 0) {
            outstanding.set(0);
            speaking = false;
            Runnable r = onSpeechDone;
            if (r != null) {
                try { main.post(r); } catch (Throwable ignored) {}
            }
        }
    }

    private void setupVoicesAndResume() {
        try {
            enVoice = pickBestVoice("en", "IN");
            if (enVoice == null) enVoice = pickBestVoice("en", null);
            hiVoice = pickBestVoice("hi", "IN");
            if (hiVoice == null) hiVoice = pickBestVoice("hi", null);

            int enRes = tts.setLanguage(enLocale);
            if (enRes == TextToSpeech.LANG_MISSING_DATA || enRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                enLocale = new Locale("en", "US");
                tts.setLanguage(enLocale);
            }
            tts.setSpeechRate(1.08f);
            tts.setPitch(1.0f);
            String hiName = hiVoice != null ? hiVoice.getName() : "system Hindi";
            String enName = enVoice != null ? enVoice.getName() : "system English";
            voiceInfo = "Natural voice ready • Hindi: " + hiName + " • English: " + enName;
            ready = true;
            String pending = pendingText;
            pendingText = null;
            if (pending != null) doSpeak(pending);
        } catch (Throwable t) {
            initFailed = true;
            speaking = false;
            voiceInfo = "Text-to-speech setup failed";
        }
    }

    private Voice pickBestVoice(String lang, String country) {
        try {
            Set<Voice> all = tts.getVoices();
            if (all == null || all.isEmpty()) return null;
            Voice best = null;
            int bestScore = Integer.MIN_VALUE;
            for (Voice v : all) {
                if (v == null || v.getLocale() == null) continue;
                Locale loc = v.getLocale();
                if (!lang.equalsIgnoreCase(loc.getLanguage())) continue;
                if (country != null && !country.equalsIgnoreCase(loc.getCountry())) continue;
                int score = v.getQuality();
                // Google's network voices are the most natural (neural) ones.
                if (v.isNetworkConnectionRequired()) score += 60;
                if (loc.getCountry() != null && loc.getCountry().equalsIgnoreCase("IN")) score += 25;
                String name = v.getName() == null ? "" : v.getName().toLowerCase(Locale.ROOT);
                if (name.contains("neural") || name.contains("network")) score += 20;
                if (name.contains("low")) score -= 40;
                if (score > bestScore) {
                    bestScore = score;
                    best = v;
                }
            }
            return best;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Splits mixed Hindi/English text into script-homogeneous segments. */
    private static List<Segment> splitSegments(String text) {
        List<Segment> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int curLang = -1;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int lang = -1;
            if (isDevanagari(c)) lang = LANG_HI;
            else if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) lang = LANG_EN;
            if (lang != -1 && curLang != -1 && lang != curLang) {
                String s = cur.toString().trim();
                if (!s.isEmpty()) out.add(new Segment(s, curLang));
                cur.setLength(0);
                curLang = -1;
            }
            if (lang != -1 && curLang == -1) curLang = lang;
            cur.append(c);
        }
        String s = cur.toString().trim();
        if (!s.isEmpty()) out.add(new Segment(s, curLang == -1 ? LANG_EN : curLang));
        return out;
    }

    private static boolean isDevanagari(char c) {
        return (c >= '\u0900' && c <= '\u097F')
                || (c >= '\uA8E0' && c <= '\uA8FF')
                || (c >= '\u1CD0' && c <= '\u1CFF');
    }

    private void applyVoice(int lang) {
        try {
            if (lang == LANG_HI && hiVoice != null) {
                tts.setVoice(hiVoice);
            } else if (lang == LANG_EN && enVoice != null) {
                tts.setVoice(enVoice);
            } else {
                Locale loc = lang == LANG_HI ? hiLocale : enLocale;
                int r = tts.setLanguage(loc);
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(enLocale);
                }
            }
        } catch (Throwable ignored) {}
    }

    private void speakSegment(Segment seg, int mode, int gen) {
        applyVoice(seg.lang);
        String id = "v" + gen + "-" + (idSeq++);
        int r = tts.speak(seg.text, mode, null, id);
        if (r == TextToSpeech.ERROR) {
            // Retry once with a plain language setting if a specific voice was rejected.
            try {
                tts.setLanguage(seg.lang == LANG_HI ? hiLocale : enLocale);
                tts.speak(seg.text, mode, null, "v" + gen + "-" + (idSeq++));
            } catch (Throwable ignored) {}
        }
    }

    private static long budgetFor(int length) {
        return Math.max(4000L, Math.min(120000L, length * 115L + 4000L));
    }

    /** Called at the start of every fresh user turn so barge-in suppression is lifted. */
    public void beginNewTurn() {
        interrupted = false;
    }

    public void speak(final String text) {
        if (text == null || text.trim().isEmpty()) return;
        final String clean = text.trim();
        if (interrupted) return;
        if (muted && !likelyError(clean)) return;
        speakBudgetMs = budgetFor(clean.length());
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

    // ---------------------------------------------------------------------
    // Mute (silent actions) + orb callbacks
    // ---------------------------------------------------------------------

    /**
     * While muted, normal confirmations are suppressed so pure actions stay
     * silent. Likely error messages still speak, so failures are never hidden.
     */
    public void setMuted(boolean m) {
        muted = m;
    }

    public boolean isMuted() {
        return muted;
    }

    private static boolean likelyError(String text) {
        String s = text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return false;
        return s.startsWith("accessibility") || s.startsWith("i couldn")
                || s.startsWith("couldn") || s.startsWith("permission")
                || s.startsWith("not found") || s.startsWith("folder not")
                || s.startsWith("file not") || s.startsWith("failed")
                || s.startsWith("error") || s.startsWith("missing")
                || s.startsWith("couldn't");
    }

    public void setOnSpeechStart(Runnable r) {
        onSpeechStart = r;
    }

    public void setOnSpeechDone(Runnable r) {
        onSpeechDone = r;
    }

    /** Queues additional text behind current speech (streaming brain replies). */
    public void append(final String text) {
        if (text == null || text.trim().isEmpty()) return;
        if (interrupted) return;
        final String clean = text.trim();
        speakBudgetMs = Math.max(speakBudgetMs, budgetFor(clean.length()));
        main.post(() -> {
            if (initFailed) return;
            if (!ready) {
                pendingText = pendingText == null ? clean : pendingText + " " + clean;
                return;
            }
            List<Segment> segs = splitSegments(clean);
            if (segs.isEmpty()) return;
            if (!speaking || outstanding.get() <= 0) {
                doSpeak(clean);
                return;
            }
            speakStartMs = SystemClock.elapsedRealtime();
            int gen = generation;
            outstanding.addAndGet(segs.size());
            for (Segment seg : segs) speakSegment(seg, TextToSpeech.QUEUE_ADD, gen);
        });
    }

    private void doSpeak(String text) {
        if (tts == null) {
            speaking = false;
            return;
        }
        try {
            // Invalidate callbacks from any earlier utterance before stopping it.
            int newGen = generation + 1;
            generation = newGen;
            try { tts.stop(); } catch (Throwable ignored) {}
            List<Segment> segs = splitSegments(text);
            if (segs.isEmpty()) {
                outstanding.set(0);
                speaking = false;
                return;
            }
            speakStartMs = SystemClock.elapsedRealtime();
            speakBudgetMs = Math.max(speakBudgetMs, budgetFor(text.length()));
            outstanding.set(segs.size());
            speaking = true;
            for (int i = 0; i < segs.size(); i++) {
                speakSegment(segs.get(i), i == 0 ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD, newGen);
            }
            Runnable r = onSpeechStart;
            if (r != null) {
                try { r.run(); } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            outstanding.set(0);
            speaking = false;
        }
    }

    /** True while TTS is speaking, with a timeout guard so Vision can never stay muted forever. */
    public boolean isSpeaking() {
        if (!speaking) return false;
        if (SystemClock.elapsedRealtime() - speakStartMs > speakBudgetMs) {
            speaking = false;
            outstanding.set(0);
            return false;
        }
        return true;
    }

    // ---------------------------------------------------------------------
    // Barge-in support
    // ---------------------------------------------------------------------

    /**
     * Pauses the current utterance the moment verified user speech is heard.
     * The queue is kept so a plain "continue" can resume it later; the
     * interrupted reply is not auto-resumed (the user's new words win).
     */
    public void pauseForBargeIn() {
        interrupted = true;
        generation++;
        speaking = false;
        pendingText = null;
        main.post(() -> {
            if (tts != null) {
                try { tts.stop(); } catch (Throwable ignored) {}
            }
        });
    }

    /** Fully cancels the current utterance (used once the interrupting sentence is final). */
    public void cancelForBargeIn() {
        interrupted = true;
        generation++;
        outstanding.set(0);
        speaking = false;
        pendingText = null;
        main.post(() -> {
            if (tts != null) {
                try { tts.stop(); } catch (Throwable ignored) {}
            }
        });
    }

    public String getVoiceInfo() {
        return voiceInfo;
    }

    public void stop() {
        interrupted = true;
        generation++;
        outstanding.set(0);
        speaking = false;
        pendingText = null;
        main.post(() -> {
            if (tts != null) {
                try { tts.stop(); } catch (Throwable ignored) {}
            }
        });
    }

    public void shutdown() {
        interrupted = true;
        generation++;
        outstanding.set(0);
        speaking = false;
        ready = false;
        pendingText = null;
        main.post(() -> {
            if (tts != null) {
                try { tts.stop(); } catch (Throwable ignored) {}
                try { tts.shutdown(); } catch (Throwable ignored) {}
                tts = null;
            }
        });
    }
}
