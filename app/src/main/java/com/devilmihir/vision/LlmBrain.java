package com.devilmihir.vision;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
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

/**
 * Optional cloud brain. Speaks to any OpenAI-compatible chat-completions endpoint.
 *
 * Two ways to connect (both optional, both stored only on this phone):
 *  1) A discovery JSON URL published by the Vision Colab notebook. Vision reads
 *     the tunnel URL + API key from it, caches them briefly and automatically
 *     re-reads the JSON when the notebook restarts or the request fails.
 *  2) A direct endpoint + key (default: Google Gemini OpenAI-compatible API)
 *     which also acts as the fallback when the Colab brain is offline.
 *
 * Vision never sends commands containing passwords, OTPs, PINs or banking
 * details to any brain; those are refused or handled locally by CommandProcessor.
 */
public final class LlmBrain {
    private static final String TAG = "VisionLlm";
    private static final int MAX_ROUNDS = 2;
    private static final long DISCOVERY_FRESH_MS = 3 * 60 * 1000L;
    private static final long DISCOVERY_RETRY_GAP_MS = 8000L;
    private static final long COLAB_BACKOFF_MS = 45000L;
    private static volatile long lastDiscoveryAttemptMs = 0L;
    private static volatile long lastColabFailureMs = 0L;

    private final Context ctx;
    private final Prefs prefs;
    private final VisionHost host;
    private final SpeechOutput speech;

    public LlmBrain(Context ctx, Prefs prefs, VisionHost host, SpeechOutput speech) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = prefs;
        this.host = host;
        this.speech = speech;
    }

    public boolean isConfigured() {
        return prefs.hasUsableLlm();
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
        final int errorCode;       // 0 = network/unreachable, >0 = last HTTP status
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
            "You are Vision, a fast Android phone-control agent. The user speaks Hinglish or English; "
            + "commands arrive as speech-to-text, lowercase and possibly imperfect. "
            + "Reply with ONLY one JSON object and NO markdown, of the form "
            + "{\"say\":\"short spoken reply\",\"actions\":[{\"type\":\"...\"}]}.\n"
            + "Allowed actions:\n"
            + "{\"type\":\"open_app\",\"app\":\"youtube\"}\n"
            + "{\"type\":\"tap_text\",\"text\":\"Search\"}\n"
            + "{\"type\":\"type_text\",\"text\":\"hello world\"}\n"
            + "{\"type\":\"scroll\",\"direction\":\"down\"} (up, down, left, right)\n"
            + "{\"type\":\"back\"} {\"type\":\"home\"} {\"type\":\"recents\"} "
            + "{\"type\":\"notifications\"} {\"type\":\"quick_settings\"}\n"
            + "{\"type\":\"launch_url\",\"url\":\"https://...\"}\n"
            + "{\"type\":\"search\",\"query\":\"...\"}\n"
            + "{\"type\":\"navigate\",\"place\":\"...\"}\n"
            + "{\"type\":\"wait\",\"ms\":800}\n"
            + "{\"type\":\"read_screen\"}\n"
            + "{\"type\":\"sleep\"} {\"type\":\"stop\"}\n"
            + "Use at most 6 actions. If you need to see the updated screen before answering or "
            + "continuing, put {\"type\":\"read_screen\"} as the last action; you will be called "
            + "again with the new screen. Prefer acting directly. Never ask the user to do "
            + "something manually unless it is impossible for you. Never handle passwords, OTPs, "
            + "PINs, banking or payments; refuse those with empty actions. Keep \"say\" under "
            + "14 words in simple English. No text outside the JSON object.";

    /** Blocking; call from the command worker thread. Speaks the final reply. */
    public void handle(String command) {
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

        List<Endpoint> chain = buildChain();
        if (chain.isEmpty()) {
            if (colabCfg && !directCfg) {
                speech.speak("Colab brain is not connected yet, and no fallback key is set. "
                        + "Restart the Colab notebook, or add a free Gemini key in Vision settings.");
            } else {
                speech.speak("Colab brain is not connected yet. Using fallback brain.");
                Endpoint direct = directEndpoint();
                if (direct == null) {
                    speech.speak("No brain endpoint is available. Check Vision settings.");
                    return;
                }
                chain.add(direct);
            }
        }

        String screen = readScreenText();
        String resultsSummary = "";
        String lastSay = "";
        boolean succeeded = false;

        for (int round = 0; round < MAX_ROUNDS; round++) {
            String userMsg;
            if (round == 0) {
                userMsg = "User command: \"" + command + "\"\n\nCurrent screen text:\n"
                        + (screen.isEmpty() ? "(empty or unavailable)" : screen);
            } else {
                userMsg = "User command: \"" + command + "\"\n\nActions already done:\n"
                        + resultsSummary + "\n\nUpdated screen text:\n"
                        + (screen.isEmpty() ? "(empty or unavailable)" : screen)
                        + "\n\nGive the next JSON (say + remaining actions; actions empty if done).";
            }

            Outcome outcome = completeWithFailover(chain, userMsg);
            if (outcome.content == null) {
                if (outcome.errorCode == 401 || outcome.errorCode == 403) {
                    speech.speak("The brain key was rejected. Check the API key or Colab discovery in Vision settings.");
                } else if (outcome.errorCode == 429) {
                    speech.speak("The free brain limit was reached. Try again in a little while.");
                } else if (outcome.colabConfigured && !outcome.directConfigured) {
                    speech.speak("The Colab brain is offline and no fallback key is set. "
                            + "Restart the notebook, or add a free Gemini key in Vision settings.");
                } else {
                    speech.speak("I couldn't reach the brain. Check internet or Vision settings.");
                }
                return;
            }
            String content = outcome.content;

            JSONObject parsed = extractJson(content);
            if (parsed == null) {
                String fallback = content == null ? "" : content.replaceAll("[`*#]", " ").trim();
                if (fallback.length() > 300) fallback = fallback.substring(0, 300);
                if (!fallback.isEmpty()) {
                    speech.speak(fallback);
                } else {
                    speech.speak("The brain gave an empty answer.");
                }
                return;
            }

            String say = parsed.optString("say", "").trim();
            if (!say.isEmpty()) lastSay = say;

            JSONArray actions = parsed.optJSONArray("actions");
            boolean needsScreen = false;
            boolean stopNow = false;
            StringBuilder results = new StringBuilder();

            if (actions != null) {
                int limit = Math.min(actions.length(), 6);
                for (int i = 0; i < limit && !stopNow; i++) {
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
                    if (!result.isEmpty()) {
                        if (results.length() > 0) results.append(' ');
                        results.append(result);
                    }
                    if (needsScreen) break;
                }
            }

            resultsSummary = results.toString();
            succeeded = true;
            if (stopNow) break;
            if (needsScreen && round < MAX_ROUNDS - 1) {
                sleepQuiet(380);
                screen = readScreenText();
                continue;
            }
            break;
        }

        if (!succeeded) return;
        if (lastSay.isEmpty()) lastSay = "Done.";
        speech.speak(lastSay);
    }

    // ---------------------------------------------------------------------
    // Endpoint discovery / failover
    // ---------------------------------------------------------------------

    private Endpoint directEndpoint() {
        String key = prefs.getLlmKey();
        if (key == null || key.trim().isEmpty()) return null;
        return new Endpoint(prefs.getLlmUrl(), key.trim(), prefs.getLlmModel(), false);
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

    private List<Endpoint> buildChain() {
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
        if (colab != null && direct != null && colabCoolingDown) {
            // Colab just failed: try the fallback first so commands stay snappy,
            // then Colab only if the fallback also fails.
            chain.add(direct);
            chain.add(colab);
        } else {
            if (colab != null) chain.add(colab);
            if (direct != null) chain.add(direct);
        }
        return chain;
    }

    /** Re-reads the discovery JSON. force=true bypasses the short throttle. */
    private void refreshDiscovery(boolean force) {
        String discUrl = prefs.getDiscoveryUrl();
        if (discUrl.isEmpty()) return;
        lastDiscoveryAttemptMs = System.currentTimeMillis();
        Discovered d = fetchDiscovered(discUrl);
        if (d == null) return;
        if ("ready".equalsIgnoreCase(d.status)) {
            prefs.saveDiscovered(d.url, d.key, d.model, "ready");
        } else {
            prefs.saveDiscovered("", "", "", d.status);
        }
    }

    private Outcome completeWithFailover(List<Endpoint> chain, String userMsg) {
        int lastCode = 0;
        int i = 0;
        while (i < chain.size()) {
            Endpoint ep = chain.get(i);
            try {
                String content = requestCompletion(ep, userMsg);
                if (ep.colab) lastColabFailureMs = 0L;
                return new Outcome(content, 0, !prefs.getDiscoveryUrl().isEmpty(),
                        !prefs.getLlmKey().isEmpty());
            } catch (HttpStatusException hse) {
                lastCode = hse.code;
                Log.w(TAG, (ep.colab ? "colab" : "direct") + " endpoint HTTP " + hse.code);
            } catch (Throwable t) {
                lastCode = 0;
                Log.w(TAG, (ep.colab ? "colab" : "direct") + " endpoint error: "
                        + t.getClass().getSimpleName());
            }
            if (ep.colab) {
                lastColabFailureMs = System.currentTimeMillis();
                // The tunnel URL/key may have changed after a notebook restart:
                // re-read discovery once and retry only if we got a new endpoint.
                refreshDiscovery(true);
                Endpoint fresh = colabEndpointFromPrefs();
                if (fresh != null && (!fresh.url.equals(ep.url)
                        || !fresh.key.equals(ep.key) || !fresh.model.equals(ep.model))) {
                    try {
                        String content = requestCompletion(fresh, userMsg);
                        lastColabFailureMs = 0L;
                        chain.set(i, fresh);
                        return new Outcome(content, 0, true, !prefs.getLlmKey().isEmpty());
                    } catch (HttpStatusException hse) {
                        lastCode = hse.code;
                        Log.w(TAG, "colab retry HTTP " + hse.code);
                    } catch (Throwable t) {
                        lastCode = 0;
                        Log.w(TAG, "colab retry error: " + t.getClass().getSimpleName());
                    }
                    lastColabFailureMs = System.currentTimeMillis();
                }
                // Drop the dead Colab endpoint so later rounds go straight to fallback.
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
            conn.setRequestProperty("User-Agent", "Vision/1.1");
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
            return "Could not reach the discovery URL. Check internet, or restart the Colab notebook.";
        }
        if (!"ready".equalsIgnoreCase(d.status)) {
            prefs.saveDiscovered("", "", "", d.status);
            return "Colab runtime status: " + d.status + " (not ready yet). Restart the notebook with Run all.";
        }
        prefs.saveDiscovered(d.url, d.key, d.model, "ready");
        return "Colab brain READY • model " + d.model + " • endpoint refresh saved on this phone.";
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
            if (s.length() > 3000) s = s.substring(0, 3000);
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

    private String requestCompletion(Endpoint ep, String userMsg) throws Exception {
        URL url = new URL(ep.url);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        // Short timeouts keep Vision snappy: a dead Colab tunnel fails over quickly.
        conn.setConnectTimeout(ep.colab ? 3500 : 7000);
        conn.setReadTimeout(ep.colab ? 18000 : 25000);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Authorization", "Bearer " + ep.key);
        conn.setRequestProperty("Connection", "keep-alive");
        conn.setDoOutput(true);

        JSONArray messages = new JSONArray();
        JSONObject sys = new JSONObject();
        sys.put("role", "system");
        sys.put("content", SYSTEM_PROMPT);
        messages.put(sys);
        JSONObject user = new JSONObject();
        user.put("role", "user");
        user.put("content", userMsg);
        messages.put(user);

        JSONObject body = new JSONObject();
        body.put("model", ep.model);
        body.put("messages", messages);
        body.put("temperature", 0.2);
        body.put("max_tokens", 450);
        if (ep.colab || ep.model.toLowerCase(Locale.ROOT).contains("gpt-oss")) {
            // Low reasoning effort keeps GPT-OSS replies fast for voice commands.
            try { body.put("reasoning_effort", "low"); } catch (Throwable ignored) {}
        }

        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(payload);
        }

        int code = conn.getResponseCode();
        InputStream stream = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        String response = readStream(stream);
        conn.disconnect();

        if (code < 200 || code >= 300) {
            String shortResp = response == null ? "" : response.substring(0, Math.min(160, response.length()));
            Log.w(TAG, "HTTP " + code + ": " + shortResp.replaceAll("\\s+", " "));
            throw new HttpStatusException(code);
        }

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
