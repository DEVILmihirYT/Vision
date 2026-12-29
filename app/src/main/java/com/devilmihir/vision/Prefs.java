package com.devilmihir.vision;

import android.content.Context;
import android.content.SharedPreferences;

/** Local-only preferences for Vision. Nothing here ever leaves the phone. */
public final class Prefs {
    private static final String FILE = "vision_prefs";

    public static final String DEFAULT_LLM_URL =
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";
    public static final String DEFAULT_LLM_MODEL = "gemini-3.5-flash-lite";

    private final SharedPreferences sp;

    public Prefs(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    // ---- Enrollment / voiceprint ----
    public String getName() { return sp.getString("name", ""); }

    public String getVoiceprint() { return sp.getString("voiceprint", ""); }

    public float getThreshold() {
        if (!sp.getBoolean("thresholdV3", false)) {
            // One-time migration: enrolling on "Hello" and waking on "Vision"
            // creates cross-word MFCC drift (often ~0.52-0.60). Cap at 0.55 so
            // the enrolled user wakes reliably without re-enrolling.
            float old = sp.getFloat("threshold", 0.67f);
            float v = old > 0.01f ? Math.min(old, 0.55f) : 0.55f;
            v = Math.max(0.40f, v);
            sp.edit()
                    .putFloat("threshold", v)
                    .putBoolean("thresholdV2", true)
                    .putBoolean("thresholdV3", true)
                    .apply();
            return v;
        }
        return sp.getFloat("threshold", 0.55f);
    }

    public void setThreshold(float threshold) {
        float clamped = Math.max(0.35f, Math.min(0.80f, threshold));
        sp.edit()
                .putFloat("threshold", clamped)
                .putBoolean("thresholdV2", true)
                .putBoolean("thresholdV3", true)
                .apply();
    }

    public boolean isEnrolled() { return !getVoiceprint().isEmpty(); }

    public void saveVoiceprint(String name, String encodedVector, float threshold) {
        sp.edit()
                .putString("name", name)
                .putString("voiceprint", encodedVector)
                .putFloat("threshold", threshold)
                .putBoolean("thresholdV2", true)
                .putBoolean("thresholdV3", true)
                .putLong("enrolledAt", System.currentTimeMillis())
                .apply();
    }

    // ---- Optional cloud brain (OpenAI-compatible) ----
    public boolean isLlmEnabled() { return sp.getBoolean("llmEnabled", false); }

    public String getLlmKey() { return sp.getString("llmKey", ""); }

    public String getLlmUrl() {
        String u = sp.getString("llmUrl", DEFAULT_LLM_URL);
        return u == null || u.trim().isEmpty() ? DEFAULT_LLM_URL : u.trim();
    }

    public String getLlmModel() {
        String m = sp.getString("llmModel", DEFAULT_LLM_MODEL);
        return m == null || m.trim().isEmpty() ? DEFAULT_LLM_MODEL : m.trim();
    }

    public void saveLlm(boolean enabled, String key, String url, String model) {
        sp.edit()
                .putBoolean("llmEnabled", enabled)
                .putString("llmKey", key == null ? "" : key.trim())
                .putString("llmUrl", url == null ? "" : url.trim())
                .putString("llmModel", model == null ? "" : model.trim())
                .apply();
    }

    public boolean hasUsableLlm() {
        return isLlmEnabled() && (!getLlmKey().isEmpty() || !getDiscoveryUrl().isEmpty());
    }

    // ---- Colab discovery (auto-updating endpoint JSON) ----
    public String getDiscoveryUrl() {
        String u = sp.getString("llmDiscoveryUrl", "");
        return u == null ? "" : u.trim();
    }

    public void setDiscoveryUrl(String url) {
        sp.edit().putString("llmDiscoveryUrl", url == null ? "" : url.trim()).apply();
    }

    public String getDiscoveredUrl() {
        String u = sp.getString("discUrl", "");
        return u == null ? "" : u.trim();
    }

    public String getDiscoveredKey() {
        String k = sp.getString("discKey", "");
        return k == null ? "" : k.trim();
    }

    public String getDiscoveredModel() {
        String m = sp.getString("discModel", "");
        return m == null ? "" : m.trim();
    }

    public String getDiscoveredStatus() {
        String s = sp.getString("discStatus", "");
        return s == null ? "" : s.trim();
    }

    public long getDiscoveredAt() { return sp.getLong("discAt", 0L); }

    public void saveDiscovered(String url, String key, String model, String status) {
        sp.edit()
                .putString("discUrl", url == null ? "" : url.trim())
                .putString("discKey", key == null ? "" : key.trim())
                .putString("discModel", model == null ? "" : model.trim())
                .putString("discStatus", status == null ? "" : status.trim())
                .putLong("discAt", System.currentTimeMillis())
                .apply();
    }

    public void clearDiscovered() {
        sp.edit()
                .remove("discUrl")
                .remove("discKey")
                .remove("discModel")
                .remove("discStatus")
                .remove("discAt")
                .apply();
    }

    // ---- Runtime status (written by VisionService, read by MainActivity) ----
    public boolean isRunning() { return sp.getBoolean("running", false); }

    public void setRunning(boolean value) { sp.edit().putBoolean("running", value).apply(); }

    public boolean isSleeping() { return sp.getBoolean("sleeping", true); }

    public void setSleeping(boolean value) { sp.edit().putBoolean("sleeping", value).apply(); }

    public long getSessionStart() { return sp.getLong("sessionStart", 0L); }

    public void setSessionStart(long ms) { sp.edit().putLong("sessionStart", ms).apply(); }

    public float getLastScore() { return sp.getFloat("lastScore", -1f); }

    public void setLastScore(float score) { sp.edit().putFloat("lastScore", score).apply(); }

    public long getLastHeard() { return sp.getLong("lastHeard", 0L); }

    public void setLastHeard(long ms) { sp.edit().putLong("lastHeard", ms).apply(); }

    public String getLastError() { return sp.getString("lastError", ""); }

    public void setLastError(String message) {
        sp.edit().putString("lastError", message == null ? "" : message).apply();
    }

    public boolean isModelReady() { return sp.getBoolean("modelReady", false); }

    public void setModelReady(boolean value) { sp.edit().putBoolean("modelReady", value).apply(); }

    // ---- Setup / auto-start / icon visibility ----
    public boolean isSetupDone() { return sp.getBoolean("setupDone", false); }

    public void setSetupDone(boolean value) { sp.edit().putBoolean("setupDone", value).apply(); }

    public boolean isUserStopped() { return sp.getBoolean("userStopped", false); }

    public void setUserStopped(boolean value) { sp.edit().putBoolean("userStopped", value).apply(); }

    public boolean isIconHidden() { return sp.getBoolean("iconHidden", false); }

    public void setIconHidden(boolean value) { sp.edit().putBoolean("iconHidden", value).apply(); }

    // ---- Voice preferences (female natural HI/EN voices) ----
    public String getHiVoiceName() {
        String v = sp.getString("hiVoiceName", "");
        return v == null ? "" : v.trim();
    }

    public void setHiVoiceName(String name) {
        sp.edit().putString("hiVoiceName", name == null ? "" : name.trim()).apply();
    }

    public String getEnVoiceName() {
        String v = sp.getString("enVoiceName", "");
        return v == null ? "" : v.trim();
    }

    public void setEnVoiceName(String name) {
        sp.edit().putString("enVoiceName", name == null ? "" : name.trim()).apply();
    }

    public float getSpeechRate() {
        float r = sp.getFloat("speechRate", 1.00f);
        if (r < 0.85f) return 0.85f;
        if (r > 1.25f) return 1.25f;
        return r;
    }

    public void setSpeechRate(float rate) {
        float clamped = Math.max(0.85f, Math.min(1.25f, rate));
        sp.edit().putFloat("speechRate", clamped).apply();
    }

    // ---- Colab live state (updated silently in background) ----
    public String getColabState() {
        String s = sp.getString("colabState", "");
        return s == null ? "" : s.trim();
    }

    public void setColabState(String state) {
        sp.edit().putString("colabState", state == null ? "" : state.trim()).apply();
    }
}
