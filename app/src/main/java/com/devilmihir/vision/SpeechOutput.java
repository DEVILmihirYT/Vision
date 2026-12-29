package com.devilmihir.vision;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.media.AudioAttributes;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Natural bilingual female TextToSpeech wrapper.
 *
 * Prefers Google Speech Recognition & Synthesis (com.google.android.tts) and
 * its highest-quality female Hindi (hi-IN) and Indian-English (en-IN) voices.
 * Text is cleaned for natural delivery and split by script (Devanagari vs Latin)
 * so mixed Hindi + English replies sound realistic instead of robotic.
 *
 * Supports user voice overrides and live streaming via {@link #append(String)}.
 */
public final class SpeechOutput {
    private static final int LANG_EN = 0;
    private static final int LANG_HI = 1;

    private static final Pattern URL_PATTERN = Pattern.compile("https?://\\S+|www\\.\\S+", Pattern.CASE_INSENSITIVE);
    private static final Pattern MALE_WORD = Pattern.compile("(?i)(?:^|[^a-z])(?:male|man|boy|masculine)(?:$|[^a-z])");
    private static final Pattern FEMALE_WORD = Pattern.compile("(?i)(?:^|[^a-z])(?:female|woman|girl|feminine)(?:$|[^a-z])");

    // Verified Google TTS voice-code gender hints (used only when explicit
    // #female/#male tags or features aren't present on the Voice object).
    private static final String[] HI_FEMALE_CODES = {"hi-in-x-hia", "hi-in-x-hic", "hi-in-x-cfn"};
    private static final String[] HI_MALE_CODES = {"hi-in-x-hid", "hi-in-x-hie"};
    private static final String[] EN_IN_FEMALE_CODES = {"en-in-x-ena", "en-in-x-enc", "en-in-x-ahp", "en-in-x-cxx"};
    private static final String[] EN_IN_MALE_CODES = {"en-in-x-end", "en-in-x-ene"};

    private final Prefs prefs;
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
    private volatile String voiceInfo = "Preparing natural female voices...";
    private volatile String hiVoiceLabel = "auto";
    private volatile String enVoiceLabel = "auto";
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

    /** Display entry for the settings voice picker. */
    public static final class VoiceOption {
        public final String name;
        public final String label;
        final int score;

        VoiceOption(String name, String label, int score) {
            this.name = name;
            this.label = label;
            this.score = score;
        }
    }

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
        this.prefs = new Prefs(app);
        String engine = pickEngine(app);
        TextToSpeech.OnInitListener init = status -> {
            if (status == TextToSpeech.SUCCESS) {
                main.post(this::setupVoicesAndResume);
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
            applyAudioAttributes();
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

    private void applyAudioAttributes() {
        try {
            if (tts == null) return;
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            tts.setAudioAttributes(attrs);
        } catch (Throwable ignored) {}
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
            applyAudioAttributes();
            resolveVoices();
            int enRes = tts.setLanguage(enLocale);
            if (enRes == TextToSpeech.LANG_MISSING_DATA || enRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                enLocale = new Locale("en", "US");
                tts.setLanguage(enLocale);
            }
            tts.setSpeechRate(prefs.getSpeechRate());
            // Keep pitch untouched (1.0) so neural female voices stay warm and human.
            tts.setPitch(1.00f);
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

    private void resolveVoices() {
        String hiPref = prefs.getHiVoiceName();
        String enPref = prefs.getEnVoiceName();
        hiVoice = findVoiceByName(hiPref);
        enVoice = findVoiceByName(enPref);
        if (hiVoice == null) hiVoice = pickBestFemaleVoice("hi", "IN");
        if (hiVoice == null) hiVoice = pickBestFemaleVoice("hi", null);
        if (enVoice == null) enVoice = pickBestFemaleVoice("en", "IN");
        if (enVoice == null) enVoice = pickBestFemaleVoice("en", null);

        hiVoiceLabel = hiVoice != null ? describeVoice(hiVoice) : "system Hindi";
        enVoiceLabel = enVoice != null ? describeVoice(enVoice) : "system English";
        voiceInfo = "Hindi: " + hiVoiceLabel + " • English: " + enVoiceLabel;
    }

    public void reloadVoicesFromPrefs() {
        main.post(() -> {
            if (!ready || tts == null) return;
            try {
                resolveVoices();
                tts.setSpeechRate(prefs.getSpeechRate());
                tts.setPitch(1.00f);
            } catch (Throwable ignored) {}
        });
    }

    public boolean isReady() {
        return ready;
    }

    public String getHiVoiceLabel() {
        return hiVoiceLabel;
    }

    public String getEnVoiceLabel() {
        return enVoiceLabel;
    }

    public void speakSampleBilingual() {
        beginNewTurn();
        setMuted(false);
        speak("नमस्ते! मैं आपकी असिस्टेंट हूँ। Hello, your natural Hindi and English female voice is ready.");
    }

    public List<VoiceOption> listVoicesForLang(String lang) {
        List<VoiceOption> out = new ArrayList<>();
        if (!ready || tts == null) return out;
        try {
            Set<Voice> all = tts.getVoices();
            if (all == null || all.isEmpty()) return out;
            for (Voice v : all) {
                if (v == null || v.getLocale() == null) continue;
                Locale loc = v.getLocale();
                if (!lang.equalsIgnoreCase(loc.getLanguage())) continue;
                int s = scoreFemaleVoice(v, lang, "IN".equalsIgnoreCase(loc.getCountry()) ? "IN" : null);
                out.add(new VoiceOption(v.getName(), describeVoice(v), s));
            }
            Collections.sort(out, Comparator.comparingInt((VoiceOption o) -> o.score).reversed());
        } catch (Throwable ignored) {}
        return out;
    }

    private Voice findVoiceByName(String name) {
        if (name == null || name.isEmpty() || tts == null) return null;
        try {
            Set<Voice> all = tts.getVoices();
            if (all == null) return null;
            for (Voice v : all) {
                if (v != null && name.equals(v.getName())) return v;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static int detectGenderHint(Voice v) {
        // Returns +1 for female, -1 for male, 0 for unknown.
        String name = v.getName() == null ? "" : v.getName().toLowerCase(Locale.ROOT);
        StringBuilder feat = new StringBuilder();
        try {
            Set<String> features = v.getFeatures();
            if (features != null) {
                for (String f : features) {
                    if (f != null) feat.append(' ').append(f.toLowerCase(Locale.ROOT));
                }
            }
        } catch (Throwable ignored) {}
        String combined = name + " " + feat;
        // Explicit female/male markers always win.
        if (FEMALE_WORD.matcher(combined).find()) return 1;
        if (MALE_WORD.matcher(combined).find()) return -1;

        for (String code : HI_FEMALE_CODES) {
            if (name.startsWith(code)) return 1;
        }
        for (String code : HI_MALE_CODES) {
            if (name.startsWith(code)) return -1;
        }
        for (String code : EN_IN_FEMALE_CODES) {
            if (name.startsWith(code)) return 1;
        }
        for (String code : EN_IN_MALE_CODES) {
            if (name.startsWith(code)) return -1;
        }
        return 0;
    }

    private static int scoreFemaleVoice(Voice v, String lang, String country) {
        Locale loc = v.getLocale();
        int score = v.getQuality();
        int gender = detectGenderHint(v);
        if (gender > 0) score += 240;
        else if (gender < 0) score -= 240;

        String name = v.getName() == null ? "" : v.getName().toLowerCase(Locale.ROOT);
        // Network/neural voices sound far more natural and human than compact offline ones.
        if (v.isNetworkConnectionRequired()) score += 65;
        if (name.contains("neural") || name.contains("wavenet") || name.contains("studio")) score += 35;
        if (name.contains("network")) score += 20;
        if (loc != null && "IN".equalsIgnoreCase(loc.getCountry())) score += 30;
        if (country != null && loc != null && country.equalsIgnoreCase(loc.getCountry())) score += 15;
        if (name.contains("low")) score -= 45;
        if (name.contains("local") && v.getQuality() <= Voice.QUALITY_NORMAL) score -= 20;
        return score;
    }

    private static String describeVoice(Voice v) {
        String name = v.getName() == null ? "unknown" : v.getName();
        int gender = detectGenderHint(v);
        String g = gender > 0 ? "Female" : (gender < 0 ? "Male" : "Voice");
        String mode = v.isNetworkConnectionRequired() ? "HD online" : "Offline";
        String qual;
        int q = v.getQuality();
        if (q >= Voice.QUALITY_VERY_HIGH) qual = "Very High";
        else if (q >= Voice.QUALITY_HIGH) qual = "High";
        else if (q >= Voice.QUALITY_NORMAL) qual = "Normal";
        else qual = "Low";
        String loc = v.getLocale() != null ? v.getLocale().toLanguageTag() : "";
        return g + " • " + loc + " • " + mode + " (" + qual + ") — " + name;
    }

    private Voice pickBestFemaleVoice(String lang, String country) {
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
                int score = scoreFemaleVoice(v, lang, country);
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

    /** Cleans URLs, markdown and stray symbols so TTS sounds natural instead of robotic. */
    private static String cleanForSpeech(String raw) {
        if (raw == null) return "";
        String s = URL_PATTERN.matcher(raw).replaceAll(" ");
        s = s.replaceAll("[`*_#~]", " ");
        s = s.replace(" & ", " and ");
        s = s.replace("•", ", ");
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            // Keep Devanagari, Latin, digits, whitespace, and natural sentence punctuation.
            boolean keep = Character.isLetterOrDigit(cp)
                    || Character.isWhitespace(cp)
                    || (cp >= 0x0900 && cp <= 0x097F)
                    || (cp >= 0xA8E0 && cp <= 0xA8FF)
                    || (cp >= 0x1CD0 && cp <= 0x1CFF)
                    || cp == '.' || cp == ',' || cp == '!' || cp == '?'
                    || cp == ':' || cp == ';' || cp == '\'' || cp == '"'
                    || cp == '-' || cp == '(' || cp == ')' || cp == '%';
            if (keep) out.appendCodePoint(cp);
            else out.append(' ');
        }
        return out.toString()
                .replaceAll("\\s+", " ")
                .replaceAll("\\s+([,.!?\u0964:;])", "$1")
                .trim();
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
            try {
                tts.setLanguage(seg.lang == LANG_HI ? hiLocale : enLocale);
                tts.speak(seg.text, mode, null, "v" + gen + "-" + (idSeq++));
            } catch (Throwable ignored) {}
        }
    }

    private static long budgetFor(int length) {
        return Math.max(4000L, Math.min(120000L, length * 120L + 4000L));
    }

    /** Called at the start of every fresh user turn so barge-in suppression is lifted. */
    public void beginNewTurn() {
        interrupted = false;
    }

    public void speak(final String text) {
        if (text == null || text.trim().isEmpty()) return;
        final String clean = cleanForSpeech(text);
        if (clean.isEmpty()) return;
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
        final String clean = cleanForSpeech(text);
        if (clean.isEmpty()) return;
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
