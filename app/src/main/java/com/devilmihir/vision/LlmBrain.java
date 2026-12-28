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

/**
 * Optional cloud brain. Uses any OpenAI-compatible chat-completions endpoint
 * with a free API key typed by the user in Vision settings. The key lives only
 * in this app's private SharedPreferences on the phone.
 */
public final class LlmBrain {
    private static final String TAG = "VisionLlm";
    private static final int MAX_ROUNDS = 2;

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
            + "20 words in simple English. No text outside the JSON object.";

    /** Blocking; call from the command worker thread. Speaks the final reply. */
    public void handle(String command) {
        String key = prefs.getLlmKey();
        String url = prefs.getLlmUrl();
        String model = prefs.getLlmModel();
        if (key == null || key.trim().isEmpty()) {
            speech.speak("Cloud brain is not configured. Add a free API key in Vision settings.");
            return;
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

            String content;
            try {
                content = requestCompletion(url, key, model, userMsg);
            } catch (HttpStatusException hse) {
                if (hse.code == 401 || hse.code == 403) {
                    speech.speak("The brain key was rejected. Check the API key in Vision settings.");
                } else if (hse.code == 429) {
                    speech.speak("The free brain limit was reached. Try again in a little while.");
                } else {
                    speech.speak("The brain request failed. Check internet and Vision settings.");
                }
                return;
            } catch (Throwable t) {
                Log.w(TAG, "Brain request error: " + t.getClass().getSimpleName());
                speech.speak("I couldn't reach the brain. Check internet and Vision settings.");
                return;
            }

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
                    String type = a.optString("type", "").toLowerCase();
                    String result;
                    switch (type) {
                        case "open_app": {
                            String app = a.optString("app", "");
                            result = PhoneActions.launchApp(ctx, app).message;
                            sleepQuiet(600);
                            break;
                        }
                        case "tap_text": {
                            VisionAccessibilityService acc = VisionAccessibilityService.getInstance();
                            if (acc == null) {
                                result = "Accessibility is off, cannot tap.";
                            } else {
                                boolean ok = acc.clickText(a.optString("text", ""));
                                result = ok ? "Tapped " + a.optString("text", "") + "." : "Text not found on screen.";
                                sleepQuiet(350);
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
                                sleepQuiet(250);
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
                                sleepQuiet(400);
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
                            sleepQuiet(500);
                            break;
                        }
                        case "search": {
                            result = PhoneActions.webSearch(ctx, a.optString("query", "")).message;
                            sleepQuiet(500);
                            break;
                        }
                        case "navigate": {
                            result = PhoneActions.navigateTo(ctx, a.optString("place", "")).message;
                            sleepQuiet(500);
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
                sleepQuiet(550);
                screen = readScreenText();
                continue;
            }
            break;
        }

        if (!succeeded) return;
        if (lastSay.isEmpty()) lastSay = "Done.";
        speech.speak(lastSay);
    }

    private String global(int action) {
        VisionAccessibilityService acc = VisionAccessibilityService.getInstance();
        if (acc == null) return "Accessibility is off.";
        boolean ok = acc.globalAction(action);
        sleepQuiet(400);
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

    private String requestCompletion(String urlStr, String key, String model, String userMsg)
            throws Exception {
        URL url = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(40000);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Authorization", "Bearer " + key);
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
        body.put("model", model);
        body.put("messages", messages);
        body.put("temperature", 0.2);
        body.put("max_tokens", 700);

        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(payload);
        }

        int code = conn.getResponseCode();
        InputStream stream = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        String response = readStream(stream);
        conn.disconnect();

        if (code < 200 || code >= 300) {
            Log.w(TAG, "HTTP " + code + ": " + (response == null ? "" : response.substring(0, Math.min(200, response.length()))));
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
            // Sometimes models double-encode; try trimming trailing junk.
            try {
                return new JSONObject(candidate.substring(0, candidate.lastIndexOf('}') + 1));
            } catch (Throwable ignored) {
                return null;
            }
        }
    }
}
