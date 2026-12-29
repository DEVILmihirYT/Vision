package com.devilmihir.vision;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Cloud brain: Colab GPT-OSS 20B core + optional direct fallback.
 *
 * 1) Primary: the Discovery JSON URL published by the Vision Colab notebook.
 *    Vision reads the tunnel URL + API key, caches them briefly, re-reads the
 *    JSON when stale/failing, and uses the Colab GPT-OSS 20B model as the core
 *    brain (streaming replies start speaking within about a second).
 * 2) Fallback: any OpenAI-compatible endpoint (default Google Gemini) entered
 *    by the user, used only if Colab is unreachable.
 *
 * The brain also has internet/browser tools: web_search and browse_page call
 * the Colab /browse endpoint backed by the Obscura headless browser, with a
 * direct DuckDuckGo + HTTPS fallback if Colab is offline.
 *
 * Vision never sends commands containing passwords, OTPs, PINs or banking
 * details to any brain; those are refused or handled locally.
 */
public final class LlmBrain {
    private static final String TAG = "VisionLlm";
    private static final int MAX_ROUNDS = 4;
    private static final long DISCOVERY_FRESH_MS = 3 * 60 * 1000L;
    private static final long DISCOVERY_RETRY_GAP_MS = 4000L;
    private static final long COLAB_BACKOFF_MS = 15000L;
    private static volatile long lastDiscoveryAttemptMs = 0L;
    private static volatile long lastColabFailureMs = 0L;

    private final Context ctx;
    private final Prefs prefs;
    private final VisionHost host;
    private final SpeechOutput speech;
    private volatile OrbHost orbHost;
    private final AtomicLong cancelEpoch = new AtomicLong(0);
    private volatile HttpURLConnection activeConn;

    /** Lets the service drive the floating orb from the brain without a hard dependency. */
    public interface OrbHost {
        void onBrainThinking();

        void onBrainSpeaking();

        void onBrainDone();

        /** A pure phone action is starting: hide the orb so only the action happens. */
        void onBrainAction();
    }

    public void setOrbHost(OrbHost host) {
        orbHost = host;
    }

    /** Aborts the in-flight completion immediately (used when the user barges in). */
    public void cancelCurrent() {
        cancelEpoch.incrementAndGet();
        HttpURLConnection c = activeConn;
        activeConn = null;
        if (c != null) {
            try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private boolean isCancelled(long epoch) {
        return cancelEpoch.get() != epoch;
    }

    private static final class CancelledException extends RuntimeException {}

    private void orbThinking() {
        if (orbHost != null) {
            try { orbHost.onBrainThinking(); } catch (Throwable ignored) {}
        }
    }

    private void orbAction() {
        if (orbHost != null) {
            try { orbHost.onBrainAction(); } catch (Throwable ignored) {}
        }
    }

    public LlmBrain(Context ctx, Prefs prefs, VisionHost host, SpeechOutput speech) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = prefs;
        this.host = host;
        this.speech = speech;
        this.orbHost = null;
    }

    public boolean isConfigured() {
        return prefs.hasUsableLlm();
    }

    private interface PartialSayCallback {
        void onPartialSay(String say);
    }

    private void orbSpeaking() {
        if (orbHost != null) {
            try { orbHost.onBrainSpeaking(); } catch (Throwable ignored) {}
        }
    }

    private void orbDone() {
        if (orbHost != null) {
            try { orbHost.onBrainDone(); } catch (Throwable ignored) {}
        }
    }

    private static final class Endpoint {
        final String url;
        final String key;
        final String model;
        final boolean colab;

        Endpoint(String url, String key, String model, boolean colab) {
            this.url = url;
            this.key = key;
            this.model = model;
            this.colab = colab;
        }
    }

    private static final class Discovered {
        final String url;
        final String key;
        final String model;
        final String status;

        Discovered(String url, String key, String model, String status) {
            this.url = url == null ? "" : url;
            this.key = key == null ? "" : key;
            this.model = model == null ? "" : model;
            this.status = status == null ? "" : status;
        }
    }

    private static final class Outcome {
        final String content;
        final int errorCode;
        final boolean colabConfigured;
        final boolean directConfigured;

        Outcome(String content, int errorCode, boolean colabConfigured, boolean directConfigured) {
            this.content = content;
            this.errorCode = errorCode;
            this.colabConfigured = colabConfigured;
            this.directConfigured = directConfigured;
        }
    }

    private static final String SYSTEM_PROMPT =
            "You are Vision, a fast Android voice assistant and answer engine with a warm, natural female voice. "
            + "User speaks Hinglish or English; speech-to-text is lowercase and imperfect. Reply with ONLY one JSON object, no markdown: "
            + "{\"say\":\"short natural spoken reply\",\"actions\":[{\"type\":\"...\"}]}.\n"
            + "You can answer any question using your knowledge and the internet. For current events, news, "
            + "facts you are unsure about, or when asked to search/check online, use web_search first; "
            + "you will be called again with results. Use browse_page to open a URL with the Obscura browser "
            + "and read its content (you will get the text in the next call).\n"
            + "Actions:\n"
            + "{\"type\":\"open_app\",\"app\":\"youtube\"} {\"type\":\"tap_text\",\"text\":\"Search\"} "
            + "{\"type\":\"type_text\",\"text\":\"...\"} {\"type\":\"scroll\",\"direction\":\"down\"} "
            + "{\"type\":\"back\"} {\"type\":\"home\"} {\"type\":\"recents\"} {\"type\":\"notifications\"} "
            + "{\"type\":\"quick_settings\"}\n"
            + "{\"type\":\"launch_url\",\"url\":\"https://...\"} {\"type\":\"search\",\"query\":\"...\"} "
            + "{\"type\":\"navigate\",\"place\":\"...\"} {\"type\":\"take_photo\",\"front\":false}\n"
            + "{\"type\":\"web_search\",\"query\":\"...\"} {\"type\":\"browse_page\",\"url\":\"https://...\"}\n"
            + "{\"type\":\"see_screen\"} {\"type\":\"watch_screen\",\"seconds\":5} {\"type\":\"analyze_video\",\"path\":\"latest\"}\n"
            + "{\"type\":\"schedule\",\"seconds\":10,\"command\":\"take a photo\"} "
            + "{\"type\":\"remind\",\"seconds\":60,\"text\":\"drink water\"}\n"
            + "{\"type\":\"wait\",\"ms\":800} {\"type\":\"read_screen\"} {\"type\":\"sleep\"} {\"type\":\"stop\"}\n"
            + "Rules: Prefer acting directly. Put read_screen last if you need to see updated text; use see_screen to "
            + "actually look at images/icons/games/UI on screen, watch_screen to observe live screen motion (video-eye), "
            + "or analyze_video to inspect a saved/latest video file (video-eye v0.1.6). "
            + "For delayed/long tasks use schedule (up to 24h). Pure phone actions must be silent: when the "
            + "user only asks you to do something on the phone (open, tap, type, scroll, photo, schedule, etc.) "
            + "set \"say\":\"\" and put only the action(s). Only fill \"say\" when the user asked a question, "
            + "wants an explanation, or is talking with you. Keep say under 22 words unless the user asked "
            + "for an explanation; answer questions directly and helpfully. Reply in the user's language: for "
            + "Hindi/Hinglish write Hindi words in Devanagari script (for natural Hindi speech) and keep English "
            + "names/tech words in Latin. Never handle passwords, OTPs, PINs, banking, payments or card details; "
            + "refuse those with empty actions.";

    /** Blocking; call from the command worker thread. Speaks the final reply. */
    public void handle(String command) {
        handle(command, true);
    }

    /**
     * Blocking; call from the command worker thread.
     *
     * @param conversational true for questions / small talk (orb + spoken answer),
     *                       false for pure phone actions (silent until the model
     *                       turns out to be answering instead of acting).
     */
    public void handle(String command, boolean conversational) {
        handleInternal(command, conversational, null, "");
    }

    /** Sends a single live screenshot + Accessibility text to the vision brain. */
    public void handleScreenQuestion(String command, byte[] screenJpeg, String screenText) {
        List<VideoEyeEngine.FrameItem> imgs = null;
        if (screenJpeg != null && screenJpeg.length > 0) {
            imgs = new ArrayList<>(1);
            imgs.add(new VideoEyeEngine.FrameItem(screenJpeg, 0.0));
        }
        String extra = "Live screenshot attached"
                + (screenText != null && !screenText.isEmpty() ? " alongside visible screen text." : ".");
        handleInternal(command, true, imgs, extra);
    }

    /** Sends a video-eye v0.1.6 timestamped frame pack to the vision brain. */
    public void handleVisual(String command, VideoEyeEngine.PackResult pack) {
        if (pack == null || !pack.ok()) {
            speech.speak(pack != null && pack.error != null && !pack.error.isEmpty()
                    ? pack.error : "I couldn't capture frames for that.");
            return;
        }
        handleInternal(command, true, pack.frames, pack.aiContext);
    }

    private void handleInternal(String command, boolean conversational,
                                List<VideoEyeEngine.FrameItem> initialImages, String extraContext) {
        final long epoch = cancelEpoch.get();
        boolean speak = conversational;
        if (speak) orbThinking(); else orbAction();
        if (!prefs.isLlmEnabled()) {
            speech.speak("Cloud brain is off. Enable it in Vision settings.");
            return;
        }
        boolean colabCfg = !prefs.getDiscoveryUrl().isEmpty();
        boolean directCfg = !prefs.getLlmKey().isEmpty();
        if (!colabCfg && !directCfg) {
            speech.speak("Cloud brain is not configured. Add a brain key or Colab discovery URL in Vision settings.");
            return;
        }

        if (!isNetworkAvailable(ctx)) {
            if (speak) speech.speak("Internet is offline right now.");
            return;
        }
        List<VideoEyeEngine.FrameItem> pendingImages = initialImages;
        boolean everHadImages = (pendingImages != null && !pendingImages.isEmpty());
        List<Endpoint> chain = buildChain(everHadImages);
        if (chain.isEmpty()) {
            if (colabCfg && !directCfg) {
                speech.speak("Colab brain is not connected yet, and no fallback key is set. "
                        + "Restart the Colab notebook, or add a free Gemini key in Vision settings.");
                return;
            }
            Endpoint direct = directEndpoint();
            if (direct == null) {
                speech.speak("No brain endpoint is available. Check Vision settings.");
                return;
            }
            chain.add(direct);
        }

        String screen = readScreenText();
        String resultsSummary = (extraContext == null ? "" : extraContext);
        String lastSay = "";
        boolean lastSaySpoken = false;
        boolean anythingSpoken = false;
        boolean succeeded = false;

        for (int round = 0; round < MAX_ROUNDS; round++) {
            String userMsg;
            if (round == 0) {
                userMsg = "User command: \"" + command + "\""
                        + (resultsSummary.isEmpty() ? "" : "\n\nVisual context:\n" + resultsSummary)
                        + "\n\nCurrent screen text:\n"
                        + (screen.isEmpty() ? "(empty or unavailable)" : screen);
            } else {
                userMsg = "User command: \"" + command + "\"\n\nActions / tool results so far:\n"
                        + resultsSummary + "\n\nUpdated screen text:\n"
                        + (screen.isEmpty() ? "(empty or unavailable)" : screen)
                        + "\n\nGive the next JSON (say + remaining actions; actions empty if done).";
            }

            if (isCancelled(epoch)) return;
            List<VideoEyeEngine.FrameItem> imgsThisRound = pendingImages;
            pendingImages = null;
            boolean roundHasImages = imgsThisRound != null && !imgsThisRound.isEmpty();
            if (roundHasImages) {
                everHadImages = true;
                chain = buildChain(true);
            }
            SpeechStreamer streamer = new SpeechStreamer(speech, speak);
            Outcome outcome = completeWithFailover(chain, userMsg, imgsThisRound, streamer::onPartialSay, epoch);
            if (isCancelled(epoch)) return;
            if (outcome.content == null) {
                if (!streamer.hasSpoken()) {
                    if (roundHasImages && outcome.colabConfigured && !outcome.directConfigured) {
                        speech.speak("Images aur video dekhne ke liye Settings section 6 me ek free Gemini API key daal do. Colab model sirf text samajhta hai.");
                    } else if (outcome.errorCode == 401 || outcome.errorCode == 403) {
                        speech.speak("The brain key was rejected. Check the API key or Colab discovery in Vision settings.");
                    } else if (outcome.errorCode == 429) {
                        speech.speak("The free brain limit was reached. Try again in a little while.");
                    } else if (outcome.colabConfigured && !outcome.directConfigured) {
                        speech.speak("The Colab brain is offline and no fallback key is set. "
                                + "Restart the notebook, or add a free Gemini key in Vision settings.");
                    } else {
                        speech.speak("I couldn't reach the brain. Check internet or Vision settings.");
                    }
                }
                return;
            }
            String content = outcome.content;

            JSONObject parsed = extractJson(content);
            if (parsed == null) {
                if (!speak) {
                    speak = true;
                    orbThinking();
                }
                streamer.setEnabled(true);
                String fallback = content == null ? "" : content.replaceAll("[`*#]", " ").trim();
                if (fallback.length() > 420) fallback = fallback.substring(0, 420);
                streamer.finish(fallback);
                if (!streamer.hasSpoken() && !fallback.isEmpty()) speech.speak(fallback);
                return;
            }

            if (isCancelled(epoch)) return;
            String say = parsed.optString("say", "").trim();
            JSONArray actions = parsed.optJSONArray("actions");
            boolean hasActions = actions != null && actions.length() > 0;

            if (speak) {
                streamer.finish(say);
                boolean roundSpoken = streamer.hasSpoken();
                if (roundSpoken) anythingSpoken = true;
                if (!say.isEmpty()) {
                    lastSay = say;
                    lastSaySpoken = roundSpoken;
                }
            } else if (!hasActions) {
                // No action came back, only a reply: treat it as conversation.
                speak = true;
                orbThinking();
                streamer.setEnabled(true);
                streamer.finish(say);
                boolean roundSpoken = streamer.hasSpoken();
                if (roundSpoken) anythingSpoken = true;
                if (!say.isEmpty()) {
                    lastSay = say;
                    lastSaySpoken = roundSpoken;
                }
            }
            // Pure action (speak == false and actions present): any "say" is
            // suppressed so the action happens silently with no orb.

            boolean needsScreen = false;
            boolean needsContext = false;
            boolean stopNow = false;
            StringBuilder results = new StringBuilder();

            if (actions != null) {
                int limit = Math.min(actions.length(), 8);
                for (int i = 0; i < limit && !stopNow; i++) {
                    if (isCancelled(epoch)) return;
                    JSONObject a = actions.optJSONObject(i);
                    if (a == null) continue;
                    String type = a.optString("type", "").toLowerCase(Locale.ROOT);
                    String result;
                    switch (type) {
                        case "open_app": {
                            String app = a.optString("app", "");
                            result = PhoneActions.launchApp(ctx, app).message;
                            sleepQuiet(350);
                            break;
                        }
                        case "tap_text": {
                            VisionAccessibilityService acc = VisionAccessibilityService.getInstance();
                            if (acc == null) {
                                result = "Accessibility is off, cannot tap.";
                            } else {
                                boolean ok = acc.clickText(a.optString("text", ""));
                                result = ok ? "Tapped " + a.optString("text", "") + "." : "Text not found on screen.";
                                sleepQuiet(220);
                            }
                            break;
                        }
                        case "type_text": {
                            VisionAccessibilityService acc = VisionAccessibilityService.getInstance();
                            if (acc == null) {
                                result = "Accessibility is off, cannot type.";
                            } else {
                                boolean ok = acc.setTextOnFocused(a.optString("text", ""));
                                result = ok ? "Typed text." : "No text field found.";
                                sleepQuiet(150);
                            }
                            break;
                        }
                        case "scroll": {
                            VisionAccessibilityService acc = VisionAccessibilityService.getInstance();
                            if (acc == null) {
                                result = "Accessibility is off, cannot scroll.";
                            } else {
                                String dir = a.optString("direction", "down");
                                boolean ok = acc.scroll(dir);
                                result = ok ? "Scrolled " + dir + "." : "Could not scroll.";
                                sleepQuiet(250);
                            }
                            break;
                        }
                        case "back": result = global(accessibilityBack()); break;
                        case "home": result = global(accessibilityHome()); break;
                        case "recents": result = global(AccessibilityService.GLOBAL_ACTION_RECENTS); break;
                        case "notifications": result = global(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS); break;
                        case "quick_settings": result = global(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS); break;
                        case "launch_url": {
                            result = PhoneActions.openUrl(ctx, a.optString("url", "")).message;
                            sleepQuiet(300);
                            break;
                        }
                        case "search": {
                            result = PhoneActions.webSearch(ctx, a.optString("query", "")).message;
                            sleepQuiet(300);
                            break;
                        }
                        case "navigate": {
                            result = PhoneActions.navigateTo(ctx, a.optString("place", "")).message;
                            sleepQuiet(300);
                            break;
                        }
                        case "take_photo": {
                            boolean front = a.optBoolean("front", false);
                            result = PhoneActions.takePhoto(ctx, front).message;
                            needsScreen = true;
                            break;
                        }
                        case "web_search": {
                            String q = a.optString("query", a.optString("q", ""));
                            result = "WEB SEARCH RESULTS for \"" + q + "\":\n" + WebTools.search(prefs, q);
                            needsContext = true;
                            break;
                        }
                        case "browse_page": {
                            String u = a.optString("url", "");
                            result = "PAGE CONTENT from " + u + ":\n" + WebTools.fetchPage(prefs, u);
                            needsContext = true;
                            break;
                        }
                        case "schedule": {
                            long seconds = a.optLong("seconds", a.optLong("delay_seconds", 0));
                            String c = a.optString("command", "");
                            long due = host.scheduleTask(c, seconds * 1000L);
                            result = due > 0 ? ("Scheduled after " + seconds + " seconds: " + c)
                                    : "Could not schedule (session off or delay beyond 24h).";
                            break;
                        }
                        case "remind": {
                            long seconds = a.optLong("seconds", a.optLong("delay_seconds", 0));
                            String t = a.optString("text", "");
                            long due = host.scheduleTask("__remind__:" + t, seconds * 1000L);
                            result = due > 0 ? ("Reminder set for " + seconds + " seconds from now.")
                                    : "Could not schedule the reminder (session off or delay beyond 24h).";
                            break;
                        }
                        case "wait": {
                            long ms = Math.max(0, Math.min(3000, a.optLong("ms", 500)));
                            sleepQuiet(ms);
                            result = "Waited.";
                            break;
                        }
                        case "read_screen": {
                            needsScreen = true;
                            result = "Reading screen.";
                            break;
                        }
                        case "see_screen": {
                            VisionAccessibilityService acc = VisionAccessibilityService.getInstance();
                            if (acc == null) {
                                result = "Accessibility is off, cannot take screenshot.";
                            } else if (acc.hasSensitiveScreen()) {
                                result = "Blocked on a password or banking screen for privacy.";
                            } else {
                                orbAction();
                                sleepQuiet(180);
                                byte[] jpg = acc.captureScreenJpeg(720, 70);
                                if (jpg != null && jpg.length > 0) {
                                    List<VideoEyeEngine.FrameItem> shot = new ArrayList<>(1);
                                    shot.add(new VideoEyeEngine.FrameItem(jpg, 0.0));
                                    pendingImages = shot;
                                    needsScreen = true;
                                    needsContext = true;
                                    result = "Live screenshot attached.";
                                } else {
                                    result = "Screenshot unavailable (Android 11+ required). Falling back to screen text.";
                                    needsScreen = true;
                                }
                            }
                            break;
                        }
                        case "watch_screen": {
                            VisionAccessibilityService acc = VisionAccessibilityService.getInstance();
                            double secs = a.optDouble("seconds", 4.0);
                            orbAction();
                            sleepQuiet(180);
                            VideoEyeEngine.PackResult pack = VideoEyeEngine.watchScreen(ctx, acc, secs, 0.6, 8);
                            if (pack.ok()) {
                                pendingImages = pack.frames;
                                needsScreen = true;
                                needsContext = true;
                                result = pack.aiContext;
                            } else {
                                result = pack.error;
                            }
                            break;
                        }
                        case "analyze_video": {
                            String vpath = a.optString("path", "latest");
                            double iv = a.optDouble("interval", VideoEyeEngine.DEFAULT_INTERVAL_SEC);
                            VideoEyeEngine.PackResult pack = VideoEyeEngine.analyzeVideoFile(ctx, vpath, iv, 10);
                            if (pack.ok()) {
                                pendingImages = pack.frames;
                                needsContext = true;
                                result = pack.aiContext;
                            } else {
                                result = pack.error;
                            }
                            break;
                        }
                        case "sleep": {
                            host.requestSleep();
                            result = "Going to sleep.";
                            stopNow = true;
                            break;
                        }
                        case "stop": {
                            host.requestStop();
                            result = "Stopping Vision.";
                            stopNow = true;
                            break;
                        }
                        default:
                            result = "Unknown action " + type + ".";
                    }
                    if (result != null && !result.isEmpty()) {
                        if (results.length() > 0) results.append('\n');
                        results.append(result);
                    }
                    if (needsScreen && !needsContext) break;
                    if (needsContext) break;
                }
            }

            if (isCancelled(epoch)) return;
            resultsSummary = results.toString();
            succeeded = true;
            if (stopNow) break;
            if ((needsScreen || needsContext) && round < MAX_ROUNDS - 1) {
                if (!speak) {
                    // A tool result is coming back for a spoken answer.
                    speak = true;
                    orbThinking();
                }
                if (needsScreen) {
                    sleepQuiet(400);
                    screen = readScreenText();
                }
                continue;
            }
            break;
        }

        if (isCancelled(epoch)) return;
        if (!succeeded) return;
        if (lastSay.isEmpty()) {
            // Pure actions stay completely silent. If the orb was opened for a
            // conversational request that produced no answer, hide it.
            if (speak && !anythingSpoken) orbAction();
            return;
        }
        if (!lastSaySpoken) speech.speak(lastSay);
    }

    /** Streams the "say" field into TTS as it arrives, without repeating at the end. */
    private static final class SpeechStreamer {
        private final SpeechOutput speech;
        private String spokenPrefix = "";
        private boolean any = false;
        private boolean enabled;

        SpeechStreamer(SpeechOutput speech, boolean enabled) {
            this.speech = speech;
            this.enabled = enabled;
        }

        void setEnabled(boolean value) {
            enabled = value;
        }

        void onPartialSay(String partial) {
            if (!enabled) return;
            if (partial == null || partial.isEmpty()) return;
            if (!spokenPrefix.isEmpty() && !partial.startsWith(spokenPrefix)) {
                // Partial decode mismatch; wait for the final JSON say instead.
                return;
            }
            if (partial.length() <= spokenPrefix.length()) return;
            int cut = findCut(partial, spokenPrefix.length());
            if (cut > spokenPrefix.length()) {
                String piece = partial.substring(spokenPrefix.length(), cut).trim();
                if (!piece.isEmpty()) {
                    speech.append(piece);
                    any = true;
                }
                spokenPrefix = partial.substring(0, cut);
            }
        }

        private static int findCut(String s, int from) {
            for (int i = from; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '.' || c == '!' || c == '?' || c == '\u0964' || c == '\n') {
                    int end = i + 1;
                    while (end < s.length() && (s.charAt(end) == ' ' || s.charAt(end) == '"')) end++;
                    return end;
                }
            }
            if (from == 0) {
                // Start speaking the first few words quickly, then wait for a sentence end.
                String window = s.length() > 28 ? s.substring(0, 28) : s;
                int sp = window.lastIndexOf(' ');
                if (sp >= 8) return sp + 1;
            }
            return from;
        }

        void finish(String finalSay) {
            if (!enabled) return;
            String f = finalSay == null ? "" : finalSay.trim();
            if (spokenPrefix.trim().isEmpty()) {
                if (!f.isEmpty()) {
                    speech.speak(f);
                    any = true;
                }
                return;
            }
            String spokenTrim = spokenPrefix.trim();
            if (!f.isEmpty() && f.startsWith(spokenTrim)) {
                String rem = f.substring(spokenTrim.length()).trim();
                if (!rem.isEmpty()) {
                    speech.append(rem);
                    any = true;
                }
            }
            // If the final say differs from what was already spoken, don't repeat it.
        }

        boolean hasSpoken() {
            return any;
        }
    }

    // ---------------------------------------------------------------------
    // Endpoint discovery / failover
    // ---------------------------------------------------------------------

    /** True for on-device llama-server URLs (127.0.0.1 / localhost). */
    public static boolean isLocalUrl(String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase(Locale.ROOT);
        return u.startsWith("http://127.0.0.1") || u.startsWith("http://localhost")
                || u.startsWith("https://127.0.0.1") || u.startsWith("https://localhost");
    }

    private Endpoint directEndpoint() {
        String url = prefs.getLlmUrl();
        String key = prefs.getLlmKey();
        if (isLocalUrl(url)) {
            return new Endpoint(url, key == null || key.trim().isEmpty() ? "local" : key.trim(),
                    prefs.getLlmModel(), false);
        }
        if (key == null || key.trim().isEmpty()) return null;
        return new Endpoint(url, key.trim(), prefs.getLlmModel(), false);
    }

    private Endpoint colabEndpointFromPrefs() {
        String url = prefs.getDiscoveredUrl();
        String key = prefs.getDiscoveredKey();
        String status = prefs.getDiscoveredStatus();
        if (!"ready".equalsIgnoreCase(status)) return null;
        if (url.isEmpty() || key.isEmpty() || !url.startsWith("https://")) return null;
        String model = prefs.getDiscoveredModel();
        if (model.isEmpty()) model = "gpt-oss:20b";
        return new Endpoint(url, key, model, true);
    }

    private List<Endpoint> buildChain(boolean preferVisionDirect) {
        Endpoint colab = null;
        if (!prefs.getDiscoveryUrl().isEmpty()) {
            long age = System.currentTimeMillis() - prefs.getDiscoveredAt();
            boolean cachedReady = colabEndpointFromPrefs() != null;
            boolean fresh = cachedReady && age >= 0 && age < DISCOVERY_FRESH_MS;
            if (!fresh) {
                long sinceAttempt = System.currentTimeMillis() - lastDiscoveryAttemptMs;
                if (sinceAttempt < 0 || sinceAttempt >= DISCOVERY_RETRY_GAP_MS) {
                    refreshDiscovery(false);
                    age = System.currentTimeMillis() - prefs.getDiscoveredAt();
                }
            }
            Endpoint c = colabEndpointFromPrefs();
            if (c != null && age >= 0 && age < 15 * 60 * 1000L) colab = c;
        }
        Endpoint direct = directEndpoint();
        List<Endpoint> chain = new ArrayList<>();
        boolean colabCoolingDown = System.currentTimeMillis() - lastColabFailureMs < COLAB_BACKOFF_MS;
        // Direct endpoint (Gemini / Groq vision) handles images natively, whereas
        // Colab gpt-oss:20b is text-only — prefer direct when frames are attached.
        if (preferVisionDirect && direct != null) {
            chain.add(direct);
            if (colab != null) chain.add(colab);
        } else if (colab != null && direct != null && colabCoolingDown) {
            chain.add(direct);
            chain.add(colab);
        } else {
            if (colab != null) chain.add(colab);
            if (direct != null) chain.add(direct);
        }
        return chain;
    }

    /** True when the device has a working internet connection. */
    public static boolean isNetworkAvailable(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable ignored) {
            return true;
        }
    }

    /**
     * Silent background discovery + health check called periodically by
     * VisionService. Reconnects automatically whenever Colab is live again,
     * with zero prompts or user action.
     */
    public static void backgroundHealthCheck(Context ctx, Prefs prefs) {
        if (!prefs.isLlmEnabled() || prefs.getDiscoveryUrl().isEmpty()) return;
        if (!isNetworkAvailable(ctx)) {
            prefs.setColabState("no internet");
            return;
        }
        try {
            lastDiscoveryAttemptMs = System.currentTimeMillis();
            Discovered d = fetchDiscovered(prefs.getDiscoveryUrl());
            if (d == null) {
                prefs.setColabState("offline");
                return;
            }
            if (!"ready".equalsIgnoreCase(d.status)) {
                prefs.saveDiscovered("", "", "", d.status);
                prefs.setColabState(d.status);
                return;
            }
            prefs.saveDiscovered(d.url, d.key, d.model, "ready");
            if (pingColabHealth(d.url)) {
                lastColabFailureMs = 0L;
                prefs.setColabState("ready");
            } else {
                prefs.setColabState("offline");
            }
        } catch (Throwable ignored) {
            prefs.setColabState("offline");
        }
    }

    private static boolean pingColabHealth(String chatUrl) {
        HttpURLConnection conn = null;
        try {
            String healthUrl = chatUrl.replaceAll("/chat/completions/?$", "/health");
            if (healthUrl.equals(chatUrl)) {
                healthUrl = chatUrl.replaceAll("/+$", "") + "/health";
            }
            conn = (HttpURLConnection) new URL(healthUrl).openConnection();
            conn.setConnectTimeout(2200);
            conn.setReadTimeout(2500);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "Vision/1.3.1");
            int code = conn.getResponseCode();
            return code >= 200 && code < 300;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Re-reads the discovery JSON. force=true bypasses the short throttle. */
    private void refreshDiscovery(boolean force) {
        String discUrl = prefs.getDiscoveryUrl();
        if (discUrl.isEmpty()) return;
        lastDiscoveryAttemptMs = System.currentTimeMillis();
        prefs.setColabState("reconnecting");
        Discovered d = fetchDiscovered(discUrl);
        if (d == null) {
            prefs.setColabState("offline");
            return;
        }
        if ("ready".equalsIgnoreCase(d.status)) {
            prefs.saveDiscovered(d.url, d.key, d.model, "ready");
            prefs.setColabState("ready");
        } else {
            prefs.saveDiscovered("", "", "", d.status);
            prefs.setColabState(d.status);
        }
    }

    private Outcome completeWithFailover(List<Endpoint> chain, String userMsg,
                                         List<VideoEyeEngine.FrameItem> images,
                                         PartialSayCallback cb, long epoch) {
        int lastCode = 0;
        int i = 0;
        while (i < chain.size()) {
            if (isCancelled(epoch)) {
                return new Outcome(null, -1, !prefs.getDiscoveryUrl().isEmpty(),
                        !prefs.getLlmKey().isEmpty());
            }
            Endpoint ep = chain.get(i);
            try {
                String content = requestCompletion(ep, userMsg, images, cb, epoch);
                if (isCancelled(epoch)) {
                    return new Outcome(null, -1, !prefs.getDiscoveryUrl().isEmpty(),
                            !prefs.getLlmKey().isEmpty());
                }
                if (ep.colab) {
                    lastColabFailureMs = 0L;
                    prefs.setColabState("ready");
                }
                return new Outcome(content, 0, !prefs.getDiscoveryUrl().isEmpty(),
                        !prefs.getLlmKey().isEmpty());
            } catch (CancelledException ce) {
                return new Outcome(null, -1, !prefs.getDiscoveryUrl().isEmpty(),
                        !prefs.getLlmKey().isEmpty());
            } catch (HttpStatusException hse) {
                lastCode = hse.code;
                Log.w(TAG, (ep.colab ? "colab" : "direct") + " endpoint HTTP " + hse.code);
            } catch (Throwable t) {
                if (isCancelled(epoch)) {
                    return new Outcome(null, -1, !prefs.getDiscoveryUrl().isEmpty(),
                            !prefs.getLlmKey().isEmpty());
                }
                lastCode = 0;
                Log.w(TAG, (ep.colab ? "colab" : "direct") + " endpoint error: "
                        + t.getClass().getSimpleName());
            }
            if (isCancelled(epoch)) {
                return new Outcome(null, -1, !prefs.getDiscoveryUrl().isEmpty(),
                        !prefs.getLlmKey().isEmpty());
            }
            if (ep.colab) {
                lastColabFailureMs = System.currentTimeMillis();
                prefs.setColabState("reconnecting");
                refreshDiscovery(true);
                Endpoint fresh = colabEndpointFromPrefs();
                if (fresh != null && (!fresh.url.equals(ep.url)
                        || !fresh.key.equals(ep.key) || !fresh.model.equals(ep.model))) {
                    try {
                        String content = requestCompletion(fresh, userMsg, images, cb, epoch);
                        lastColabFailureMs = 0L;
                        prefs.setColabState("ready");
                        chain.set(i, fresh);
                        return new Outcome(content, 0, true, !prefs.getLlmKey().isEmpty());
                    } catch (CancelledException ce) {
                        return new Outcome(null, -1, true, !prefs.getLlmKey().isEmpty());
                    } catch (HttpStatusException hse) {
                        lastCode = hse.code;
                        Log.w(TAG, "colab retry HTTP " + hse.code);
                    } catch (Throwable t) {
                        if (isCancelled(epoch)) {
                            return new Outcome(null, -1, true, !prefs.getLlmKey().isEmpty());
                        }
                        lastCode = 0;
                        Log.w(TAG, "colab retry error: " + t.getClass().getSimpleName());
                    }
                    lastColabFailureMs = System.currentTimeMillis();
                    prefs.setColabState("offline");
                } else {
                    prefs.setColabState("offline");
                }
                chain.remove(i);
                continue;
            }
            i++;
        }
        return new Outcome(null, lastCode, !prefs.getDiscoveryUrl().isEmpty(),
                !prefs.getLlmKey().isEmpty());
    }

    private static Discovered fetchDiscovered(String discUrl) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(discUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(4000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "Vision/1.2");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                InputStream es = conn.getErrorStream();
                if (es != null) { try { es.close(); } catch (Throwable ignored) {} }
                return null;
            }
            String body = readStream(conn.getInputStream());
            if (body.length() > 32768) body = body.substring(0, 32768);
            JSONObject root = new JSONObject(body);
            String status = root.optString("status", "").trim();
            if (!"ready".equalsIgnoreCase(status)) {
                return new Discovered("", "", "", status.isEmpty() ? "not-ready" : status.toLowerCase(Locale.ROOT));
            }
            String chatUrl = root.optString("url", "").trim();
            String base = root.optString("base_url", "").trim();
            if (chatUrl.isEmpty() && !base.isEmpty()) {
                chatUrl = base.replaceAll("/+$", "") + "/chat/completions";
            }
            String key = root.optString("api_key", "").trim();
            if (key.isEmpty()) key = root.optString("key", "").trim();
            String model = root.optString("model", "").trim();
            if (model.isEmpty()) model = "gpt-oss:20b";
            if (chatUrl.isEmpty() || key.isEmpty() || !chatUrl.startsWith("https://")) {
                return new Discovered("", "", "", "invalid");
            }
            return new Discovered(chatUrl, key, model, "ready");
        } catch (Throwable t) {
            Log.w(TAG, "discovery fetch failed: " + t.getClass().getSimpleName());
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Blocking helper for the settings UI: refresh discovery now and describe the result. */
    public static String refreshDiscoveryForUi(Prefs prefs) {
        String discUrl = prefs.getDiscoveryUrl();
        if (discUrl.isEmpty()) return "No Colab discovery URL is saved.";
        lastDiscoveryAttemptMs = System.currentTimeMillis();
        Discovered d = fetchDiscovered(discUrl);
        if (d == null) {
            prefs.setColabState("offline");
            return "Could not reach the discovery URL. Check internet, or restart the Colab notebook.";
        }
        if (!"ready".equalsIgnoreCase(d.status)) {
            prefs.saveDiscovered("", "", "", d.status);
            prefs.setColabState(d.status);
            return "Colab runtime status: " + d.status + " (not ready yet). Restart the notebook with Run all.";
        }
        prefs.saveDiscovered(d.url, d.key, d.model, "ready");
        boolean alive = pingColabHealth(d.url);
        prefs.setColabState(alive ? "ready" : "offline");
        if (alive) {
            lastColabFailureMs = 0L;
            return "Colab core READY • model " + d.model + " • auto-reconnect active.";
        }
        return "Discovery found " + d.model + ", but the tunnel isn't responding right now (fallback will be used automatically).";
    }

    private String global(int action) {
        VisionAccessibilityService acc = VisionAccessibilityService.getInstance();
        if (acc == null) return "Accessibility is off.";
        boolean ok = acc.globalAction(action);
        sleepQuiet(250);
        return ok ? "Done." : "Action failed.";
    }

    private static int accessibilityBack() { return AccessibilityService.GLOBAL_ACTION_BACK; }
    private static int accessibilityHome() { return AccessibilityService.GLOBAL_ACTION_HOME; }

    private String readScreenText() {
        try {
            VisionAccessibilityService acc = VisionAccessibilityService.getInstance();
            if (acc == null) return "";
            String s = acc.getScreenText();
            if (s == null) return "";
            if (s.length() > 2500) s = s.substring(0, 2500);
            return s;
        } catch (Throwable t) {
            return "";
        }
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static final class HttpStatusException extends Exception {
        final int code;

        HttpStatusException(int code) {
            super("HTTP " + code);
            this.code = code;
        }
    }

    private String requestCompletion(Endpoint ep, String userMsg,
                                     List<VideoEyeEngine.FrameItem> images,
                                     PartialSayCallback cb, long epoch) throws Exception {
        if (isCancelled(epoch)) throw new CancelledException();
        URL url = new URL(ep.url);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        activeConn = conn;
        // Short timeouts keep Vision snappy: a dead Colab tunnel fails over quickly.
        boolean hasImgs = images != null && !images.isEmpty();
        conn.setConnectTimeout(ep.colab ? 2200 : 6000);
        conn.setReadTimeout(hasImgs ? 28000 : (ep.colab ? 15000 : 22000));
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Authorization", "Bearer " + ep.key);
        conn.setRequestProperty("Accept", "text/event-stream, application/json");
        conn.setRequestProperty("User-Agent", "Vision/1.3.2");
        conn.setRequestProperty("Connection", "keep-alive");
        conn.setDoOutput(true);

        JSONArray messages = new JSONArray();
        JSONObject sys = new JSONObject();
        sys.put("role", "system");
        sys.put("content", SYSTEM_PROMPT);
        messages.put(sys);
        JSONObject user = new JSONObject();
        user.put("role", "user");
        if (hasImgs) {
            JSONArray parts = new JSONArray();
            JSONObject txtPart = new JSONObject();
            txtPart.put("type", "text");
            txtPart.put("text", userMsg);
            parts.put(txtPart);
            for (VideoEyeEngine.FrameItem f : images) {
                if (f == null || f.jpeg == null || f.jpeg.length == 0) continue;
                JSONObject tsPart = new JSONObject();
                tsPart.put("type", "text");
                tsPart.put("text", "[Frame @ " + VideoEyeEngine.fmtTs(f.timestampSec) + "]");
                parts.put(tsPart);
                JSONObject imgPart = new JSONObject();
                imgPart.put("type", "image_url");
                JSONObject urlObj = new JSONObject();
                urlObj.put("url", "data:image/jpeg;base64," + Base64.encodeToString(f.jpeg, Base64.NO_WRAP));
                imgPart.put("image_url", urlObj);
                parts.put(imgPart);
            }
            user.put("content", parts);
        } else {
            user.put("content", userMsg);
        }
        messages.put(user);

        JSONObject body = new JSONObject();
        body.put("model", ep.model);
        body.put("messages", messages);
        body.put("temperature", 0.15);
        body.put("max_tokens", hasImgs ? 460 : 360);
        body.put("stream", true);
        boolean localDirect = isLocalUrl(ep.url);
        if (localDirect) {
            // Qwen3 local llama-server: disable thinking trace so replies are fast & clean JSON.
            try {
                JSONObject kwargs = new JSONObject();
                kwargs.put("enable_thinking", false);
                body.put("chat_template_kwargs", kwargs);
            } catch (Throwable ignored) {}
        } else if (ep.colab || ep.model.toLowerCase(Locale.ROOT).contains("gpt-oss")) {
            // Low reasoning effort keeps GPT-OSS replies fast for voice commands.
            try { body.put("reasoning_effort", "low"); } catch (Throwable ignored) {}
        }

        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        try {
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload);
            }
        } catch (Exception t) {
            if (activeConn == conn) activeConn = null;
            conn.disconnect();
            if (isCancelled(epoch)) throw new CancelledException();
            throw t;
        }

        int code = conn.getResponseCode();
        if (isCancelled(epoch)) {
            conn.disconnect();
            throw new CancelledException();
        }
        if (code < 200 || code >= 300) {
            String response = "";
            try { response = readStream(conn.getErrorStream()); } catch (Throwable ignored) {}
            conn.disconnect();
            String shortResp = response == null ? "" : response.substring(0, Math.min(160, response.length()));
            Log.w(TAG, "HTTP " + code + ": " + shortResp.replaceAll("\\s+", " "));
            throw new HttpStatusException(code);
        }

        String ctype = conn.getContentType();
        boolean isSse = ctype != null && ctype.toLowerCase(Locale.ROOT).contains("text/event-stream");
        String content;
        if (isSse) {
            content = readSse(conn.getInputStream(), cb, epoch);
            conn.disconnect();
        } else {
            // Endpoint ignored stream=true and returned a normal JSON body.
            String response = readStream(conn.getInputStream());
            conn.disconnect();
            if (isCancelled(epoch)) throw new CancelledException();
            content = extractMessageContent(response);
            if (content != null && !content.isEmpty()) {
                String partial = extractPartialSay(content);
                if (partial != null && cb != null) cb.onPartialSay(partial);
            }
        }
        if (activeConn == conn) activeConn = null;
        if (isCancelled(epoch)) throw new CancelledException();
        if (content == null) content = "";
        if (content.trim().isEmpty()) throw new Exception("Empty answer");
        return content;
    }

    private static String extractMessageContent(String response) throws Exception {
        JSONObject root = new JSONObject(response);
        JSONArray choices = root.optJSONArray("choices");
        if (choices == null || choices.length() == 0) throw new Exception("No choices");
        JSONObject first = choices.optJSONObject(0);
        if (first == null) throw new Exception("No first choice");
        JSONObject message = first.optJSONObject("message");
        if (message == null) throw new Exception("No message");
        String content = message.optString("content", "");
        if (content == null) content = "";
        if (content.trim().isEmpty()) {
            String alt = message.optString("reasoning_content", "");
            if (alt != null && !alt.trim().isEmpty()) content = alt;
        }
        return content;
    }

    /** Reads OpenAI-style SSE chunks (stream=true) and reports partial "say" text as it grows. */
    private String readSse(InputStream in, PartialSayCallback cb, long epoch) throws Exception {
        if (in == null) return "";
        StringBuilder content = new StringBuilder();
        String lastPartial = null;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (isCancelled(epoch)) throw new CancelledException();
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.isEmpty()) continue;
                if ("[DONE]".equals(data)) break;
                try {
                    JSONObject chunk = new JSONObject(data);
                    JSONArray choices = chunk.optJSONArray("choices");
                    if (choices == null || choices.length() == 0) continue;
                    JSONObject ch = choices.optJSONObject(0);
                    if (ch == null) continue;
                    JSONObject delta = ch.optJSONObject("delta");
                    String piece = null;
                    if (delta != null) {
                        piece = delta.optString("content", "");
                        if (piece.isEmpty()) {
                            JSONObject msg = delta.optJSONObject("message");
                            if (msg != null) piece = msg.optString("content", "");
                        }
                    }
                    if (piece == null || piece.isEmpty()) {
                        JSONObject msg = ch.optJSONObject("message");
                        if (msg != null) piece = msg.optString("content", "");
                    }
                    if (piece != null && !piece.isEmpty()) {
                        content.append(piece);
                        if (content.length() > 200000) break;
                        if (cb != null) {
                            if (isCancelled(epoch)) throw new CancelledException();
                            String partial = extractPartialSay(content.toString());
                            if (partial != null && !partial.isEmpty() && !partial.equals(lastPartial)) {
                                lastPartial = partial;
                                cb.onPartialSay(partial);
                            }
                        }
                    }
                } catch (Throwable ignored) {
                    // Skip keepalive / malformed chunks.
                }
            }
        }
        return content.toString();
    }

    /** Extracts and unescapes the "say" string value from possibly incomplete JSON. */
    private static String extractPartialSay(String content) {
        if (content == null) return null;
        int k = content.indexOf("\"say\"");
        if (k < 0) return null;
        int colon = content.indexOf(':', k + 5);
        if (colon < 0) return null;
        int q = colon + 1;
        while (q < content.length() && Character.isWhitespace(content.charAt(q))) q++;
        if (q >= content.length() || content.charAt(q) != '"') return null;
        q++;
        StringBuilder sb = new StringBuilder();
        for (int i = q; i < content.length(); i++) {
            char c = content.charAt(i);
            if (c == '"') break;
            if (c == '\\') {
                if (i + 1 >= content.length()) break;
                char e = content.charAt(++i);
                switch (e) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'u': {
                        if (i + 4 >= content.length()) return sb.toString();
                        String hex = content.substring(i + 1, i + 5);
                        try {
                            sb.append((char) Integer.parseInt(hex, 16));
                            i += 4;
                        } catch (Throwable t) {
                            return sb.toString();
                        }
                        break;
                    }
                    default: sb.append(e); break;
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String readStream(InputStream in) throws Exception {
        if (in == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            char[] buf = new char[4096];
            int n;
            while ((n = br.read(buf)) > 0) {
                sb.append(buf, 0, n);
                if (sb.length() > 200000) break;
            }
        }
        return sb.toString();
    }

    /** Extracts the first JSON object from an LLM reply, tolerating code fences. */
    private static JSONObject extractJson(String content) {
        if (content == null) return null;
        String s = content.trim();
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        String candidate = s.substring(start, end + 1);
        try {
            return new JSONObject(candidate);
        } catch (Throwable t) {
            try {
                return new JSONObject(candidate.substring(0, candidate.lastIndexOf('}') + 1));
            } catch (Throwable ignored) {
                return null;
            }
        }
    }
}
