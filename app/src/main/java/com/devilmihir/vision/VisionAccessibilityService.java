package com.devilmihir.vision;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.app.KeyguardManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Accessibility service used by Vision to read the screen, click text,
 * type into fields, scroll, open system panels and confirm system dialogs.
 */
public class VisionAccessibilityService extends AccessibilityService {
    private static volatile VisionAccessibilityService instance;

    public static VisionAccessibilityService getInstance() {
        return instance;
    }

    public static boolean isEnabled(Context ctx) {
        try {
            AccessibilityManager am = (AccessibilityManager) ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am == null) return false;
            List<AccessibilityServiceInfo> list =
                    am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
            if (list != null) {
                for (AccessibilityServiceInfo info : list) {
                    if (info.getResolveInfo() == null || info.getResolveInfo().serviceInfo == null) continue;
                    String pkg = info.getResolveInfo().serviceInfo.packageName;
                    String cls = info.getResolveInfo().serviceInfo.name;
                    if (ctx.getPackageName().equals(pkg) && cls != null && cls.endsWith("VisionAccessibilityService")) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            String enabled = android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(), android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return enabled != null && enabled.contains(ctx.getPackageName() + "/")
                    && enabled.contains("VisionAccessibilityService");
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    private volatile String fgPackage;

    /** Latest foreground app package (from accessibility events), or null. */
    public String getForegroundPackage() {
        return fgPackage;
    }

    /** Foreground package guess usable even before any accessibility event arrived. */
    public static String getForegroundPackageStatic(Context ctx) {
        try {
            VisionAccessibilityService a = getInstance();
            if (a != null && a.fgPackage != null) return a.fgPackage;
        } catch (Throwable ignored) {}
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                List<android.app.ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
                if (tasks != null && !tasks.isEmpty() && tasks.get(0).topActivity != null) {
                    return tasks.get(0).topActivity.getPackageName();
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        try {
            if (event == null) return;
            int type = event.getEventType();
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
                CharSequence pkg = event.getPackageName();
                if (pkg != null) fgPackage = pkg.toString();
            }
        } catch (Throwable ignored) {
            // Reading the tree happens on demand; this only tracks the foreground app.
        }
    }

    @Override
    public void onInterrupt() {}

    @Override
    public boolean onUnbind(Intent intent) {
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    // ---------------------------------------------------------------------
    // Tree helpers
    // ---------------------------------------------------------------------

    private List<AccessibilityNodeInfo> roots() {
        List<AccessibilityNodeInfo> list = new ArrayList<>();
        try {
            AccessibilityNodeInfo active = getRootInActiveWindow();
            if (active != null) list.add(active);
        } catch (Throwable ignored) {}
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) {
                int added = 0;
                for (AccessibilityWindowInfo w : windows) {
                    if (added >= 4) break;
                    AccessibilityNodeInfo r = w.getRoot();
                    if (r != null) {
                        list.add(r);
                        added++;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return list;
    }

    private static String nodeText(AccessibilityNodeInfo node) {
        try {
            CharSequence t = node.getText();
            if (t != null && t.length() > 0) return t.toString().trim();
            CharSequence d = node.getContentDescription();
            if (d != null && d.length() > 0) return d.toString().trim();
            CharSequence h = node.getHintText();
            if (h != null && h.length() > 0) return h.toString().trim();
        } catch (Throwable ignored) {}
        return "";
    }

    /** Visible text on screen, newline separated, capped for TTS / LLM. */
    public String getScreenText() {
        StringBuilder sb = new StringBuilder();
        Set<String> seen = new HashSet<>();
        int[] count = new int[]{0};
        for (AccessibilityNodeInfo root : roots()) {
            collectText(root, sb, seen, count, 0);
            if (sb.length() > 3500) break;
        }
        return sb.toString().trim();
    }

    // ---------------------------------------------------------------------
    // Live screen vision (Android 11+ AccessibilityService.takeScreenshot)
    // ---------------------------------------------------------------------

    private static final String[] SENSITIVE_PKG_HINTS = {
            "phonepe", "paytm", "paisa", "gpay", "googlepay", "bhim", "upi",
            "yono", "hdfc", "icici", "axis", "kotak", "netbanking", "sbi",
            "cred", "mobikwik", "freecharge", "amazonpay", "paypal", "binance",
            "coinbase", "zerodha", "groww", "angelone", "upstox", "bitwarden", "keepass"
    };

    /** True when the visible screen looks like a banking/UPI/wallet app or has a password box. */
    public boolean hasSensitiveScreen() {
        try {
            String pkg = fgPackage;
            if (pkg != null) {
                String low = pkg.toLowerCase(Locale.ROOT);
                for (String hint : SENSITIVE_PKG_HINTS) {
                    if (low.contains(hint)) return true;
                }
            }
            for (AccessibilityNodeInfo root : roots()) {
                if (containsVisiblePassword(root, 0, new int[]{0})) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private boolean containsVisiblePassword(AccessibilityNodeInfo node, int depth, int[] count) {
        if (node == null || depth > 40 || count[0] > 800) return false;
        count[0]++;
        try {
            if (node.isVisibleToUser() && node.isPassword()) return true;
            int n = node.getChildCount();
            for (int i = 0; i < n; i++) {
                AccessibilityNodeInfo c = node.getChild(i);
                if (c != null && containsVisiblePassword(c, depth + 1, count)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Captures the current screen as a software ARGB_8888 Bitmap scaled to maxWidth.
     * Uses Android 11+ AccessibilityService.takeScreenshot() — no MediaProjection
     * popup required. Call from a worker thread (blocks up to 3s).
     */
    public Bitmap captureScreenBitmap(int maxWidth) {
        if (Build.VERSION.SDK_INT < 30) return null;
        if (hasSensitiveScreen()) return null;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Bitmap> outRef = new AtomicReference<>(null);
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final Executor exec = mainHandler::post;
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, exec, new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult result) {
                    HardwareBuffer hb = null;
                    Bitmap hw = null;
                    Bitmap sw = null;
                    try {
                        hb = result.getHardwareBuffer();
                        hw = Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
                        if (hw != null) {
                            sw = hw.copy(Bitmap.Config.ARGB_8888, false);
                            if (sw != null && maxWidth > 0 && sw.getWidth() > maxWidth) {
                                int newH = Math.max(1, Math.round(sw.getHeight() * (maxWidth / (float) sw.getWidth())));
                                Bitmap scaled = Bitmap.createScaledBitmap(sw, maxWidth, newH, true);
                                if (scaled != sw && !sw.isRecycled()) sw.recycle();
                                outRef.set(scaled);
                            } else {
                                outRef.set(sw);
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (hw != null && !hw.isRecycled()) {
                            try { hw.recycle(); } catch (Throwable ignored) {}
                        }
                        if (hb != null) {
                            try { hb.close(); } catch (Throwable ignored) {}
                        }
                        latch.countDown();
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    latch.countDown();
                }
            });
            latch.await(3, TimeUnit.SECONDS);
            return outRef.get();
        } catch (Throwable t) {
            return null;
        }
    }

    /** Captures a JPEG screenshot of the current screen, or null if blocked/unavailable. */
    public byte[] captureScreenJpeg(int maxWidth, int quality) {
        Bitmap bmp = captureScreenBitmap(maxWidth);
        if (bmp == null) return null;
        try {
            return VideoEyeEngine.encodeJpeg(bmp, maxWidth, quality);
        } finally {
            if (!bmp.isRecycled()) {
                try { bmp.recycle(); } catch (Throwable ignored) {}
            }
        }
    }

    private void collectText(AccessibilityNodeInfo node, StringBuilder sb, Set<String> seen,
                             int[] count, int depth) {
        if (node == null || depth > 60 || count[0] > 2000 || sb.length() > 3500) return;
        count[0]++;
        try {
            if (node.isVisibleToUser()) {
                // Never read password / PIN / OTP fields into screen text (TTS or LLM).
                boolean secretField = false;
                try { secretField = node.isPassword(); } catch (Throwable ignored) {}
                String t = secretField ? "" : nodeText(node);
                if (!t.isEmpty() && seen.add(t)) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(t);
                }
            }
            int n = node.getChildCount();
            for (int i = 0; i < n; i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) collectText(child, sb, seen, count, depth + 1);
            }
        } catch (Throwable ignored) {}
    }

    /** Clicks the first visible node whose text matches query (exact > prefix > contains). */
    public boolean clickText(String query) {
        if (query == null) return false;
        final String q = query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return false;

        AccessibilityNodeInfo best = null;
        int bestScore = 0;
        boolean bestClickable = false;

        for (AccessibilityNodeInfo root : roots()) {
            ArrayDeque<Object[]> queue = new ArrayDeque<>();
            queue.add(new Object[]{root, 0});
            int visited = 0;
            while (!queue.isEmpty() && visited < 3000) {
                Object[] item = queue.poll();
                AccessibilityNodeInfo node = (AccessibilityNodeInfo) item[0];
                int depth = (Integer) item[1];
                if (node == null || depth > 60) continue;
                visited++;
                try {
                    if (node.isVisibleToUser()) {
                        String raw = nodeText(node).toLowerCase(Locale.ROOT);
                        if (!raw.isEmpty()) {
                            int score = 0;
                            if (raw.equals(q)) score = 100;
                            else if (raw.startsWith(q)) score = 80;
                            else if (q.length() >= 2 && raw.contains(q)) score = 60;
                            if (score > 0) {
                                // Prefer real buttons/labels over editable fields showing a hint.
                                boolean editable = false;
                                try { editable = node.isEditable(); } catch (Throwable ignored) {}
                                if (editable) score -= 25;
                                boolean clickable = node.isClickable() || hasClickableAncestor(node);
                                if (score > 0 && (score > bestScore || (score == bestScore && clickable && !bestClickable))) {
                                    best = node;
                                    bestScore = score;
                                    bestClickable = clickable;
                                }
                            }
                        }
                    }
                    int n = node.getChildCount();
                    for (int i = 0; i < n; i++) {
                        AccessibilityNodeInfo c = node.getChild(i);
                        if (c != null) queue.add(new Object[]{c, depth + 1});
                    }
                } catch (Throwable ignored) {}
            }
        }
        if (best == null) return false;
        return clickNode(best);
    }

    /** Clicks the first visible node whose text exactly matches one of the candidates. */
    public boolean clickAnyText(String... candidates) {
        if (candidates == null) return false;
        Set<String> wanted = new HashSet<>();
        for (String c : candidates) {
            if (c != null) wanted.add(c.trim().toLowerCase(Locale.ROOT));
        }
        if (wanted.isEmpty()) return false;

        for (AccessibilityNodeInfo root : roots()) {
            ArrayDeque<Object[]> queue = new ArrayDeque<>();
            queue.add(new Object[]{root, 0});
            int visited = 0;
            while (!queue.isEmpty() && visited < 3000) {
                Object[] item = queue.poll();
                AccessibilityNodeInfo node = (AccessibilityNodeInfo) item[0];
                int depth = (Integer) item[1];
                if (node == null || depth > 60) continue;
                visited++;
                try {
                    if (node.isVisibleToUser()) {
                        String raw = nodeText(node).toLowerCase(Locale.ROOT);
                        if (wanted.contains(raw)) {
                            if (clickNode(node)) return true;
                        }
                    }
                    int n = node.getChildCount();
                    for (int i = 0; i < n; i++) {
                        AccessibilityNodeInfo c = node.getChild(i);
                        if (c != null) queue.add(new Object[]{c, depth + 1});
                    }
                } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    private boolean hasClickableAncestor(AccessibilityNodeInfo node) {
        try {
            AccessibilityNodeInfo p = node.getParent();
            for (int i = 0; i < 6 && p != null; i++) {
                if (p.isClickable()) return true;
                p = p.getParent();
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public boolean clickNode(AccessibilityNodeInfo node) {
        if (node == null) return false;
        try {
            if (node.isClickable() && node.isEnabled()) {
                if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
            }
            AccessibilityNodeInfo p = node.getParent();
            for (int i = 0; i < 6 && p != null; i++) {
                if (p.isClickable() && p.isEnabled()) {
                    if (p.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
                }
                p = p.getParent();
            }
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.width() > 0 && r.height() > 0) {
                return tap(r.centerX(), r.centerY());
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** Types text into the focused editable field (or the first editable field on screen). */
    public boolean setTextOnFocused(String text) {
        if (text == null) return false;
        AccessibilityNodeInfo target = null;
        for (AccessibilityNodeInfo root : roots()) {
            try {
                AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (f != null) {
                    target = f;
                    break;
                }
            } catch (Throwable ignored) {}
        }
        if (target == null) {
            target = findEditable(true);
            if (target == null) target = findEditable(false);
        }
        if (target == null) return false;
        try {
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true;
        } catch (Throwable ignored) {}

        // Fallback: clipboard paste.
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Vision", text));
                target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                if (target.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private boolean setTextOnNode(AccessibilityNodeInfo target, String text) {
        if (target == null || text == null) return false;
        try {
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Types a one-time secret (OTP / password) into the focused field using
     * ACTION_SET_TEXT only. No clipboard, no logging, no persistence.
     */
    public boolean setSecretOnFocused(String secret) {
        if (secret == null || secret.isEmpty()) return false;
        AccessibilityNodeInfo target = null;
        for (AccessibilityNodeInfo root : roots()) {
            try {
                AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (f != null && f.isEditable()) {
                    target = f;
                    break;
                }
            } catch (Throwable ignored) {}
        }
        if (target == null) target = findEditable(true);
        if (target == null) target = findEditable(false);
        if (target == null) return false;
        return setTextOnNode(target, secret);
    }

    // ---------------------------------------------------------------------
    // Lock screen / saved PIN entry
    // ---------------------------------------------------------------------

    public boolean isKeyguardLocked() {
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public void wakeScreenForUnlock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) {
                @SuppressWarnings("deprecation")
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                                | PowerManager.ACQUIRE_CAUSES_WAKEUP
                                | PowerManager.ON_AFTER_RELEASE,
                        "Vision:unlockScreen");
                wl.setReferenceCounted(false);
                wl.acquire(6000L);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Enters the saved phone PIN on the lock screen.
     * Returns 0 = unlocked (or already unlocked), 1 = PIN entered but still locked,
     * -1 = no PIN field/keypad found.
     */
    public int enterKeyguardPin(String pin) {
        if (pin == null || pin.isEmpty()) return -1;
        if (!isKeyguardLocked()) return 0;
        wakeScreenForUnlock();
        sleepQuiet(650);
        if (!isKeyguardLocked()) return 0;

        // Strategy 1: a real editable PIN/password field is exposed on the lock screen.
        AccessibilityNodeInfo field = findEditable(true);
        if (field == null) field = findEditable(false);
        if (field != null) {
            if (!setTextOnNode(field, pin)) return -1;
            sleepQuiet(250);
            if (isKeyguardLocked()) clickAnyVisibleLabel(keyguardEnterLabels());
            sleepQuiet(700);
            if (isKeyguardLocked() && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                try {
                    field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
                } catch (Throwable ignored) {}
                sleepQuiet(800);
            }
            return isKeyguardLocked() ? 1 : 0;
        }

        // Strategy 2: tap the on-screen PIN pad digits. Re-scan after every tap.
        // The lock-screen window can take a moment to appear after waking the display.
        for (int wait = 0; wait < 8 && isKeyguardLocked(); wait++) {
            if (clickKeyguardDigit(pin.charAt(0))) break;
            if (wait == 7) return -1;
            sleepQuiet(300);
        }
        if (!isKeyguardLocked()) return 0;
        char[] digits = pin.toCharArray();
        for (int i = 0; i < digits.length; i++) {
            if (!isKeyguardLocked()) return 0;
            char c = digits[i];
            if (c < '0' || c > '9') return -1;
            if (i > 0 && !clickKeyguardDigit(c)) return -1;
            sleepQuiet(120);
        }
        sleepQuiet(250);
        if (isKeyguardLocked()) {
            clickAnyVisibleLabel(keyguardEnterLabels());
            sleepQuiet(1000);
        }
        return isKeyguardLocked() ? 1 : 0;
    }

    private static Set<String> keyguardEnterLabels() {
        Set<String> labels = new HashSet<>();
        String[] arr = new String[]{"enter", "ok", "okay", "done", "check", "unlock", "confirm",
                "go", "next", "return", "enter key", "arrow forward", "confirm pin", "unlock phone"};
        for (String s : arr) labels.add(s);
        return labels;
    }

    private boolean clickKeyguardDigit(char digit) {
        String d = String.valueOf(digit);
        String[] words = new String[]{"zero", "one", "two", "three", "four",
                "five", "six", "seven", "eight", "nine"};
        String word = words[digit - '0'];
        for (AccessibilityNodeInfo root : roots()) {
            ArrayDeque<Object[]> queue = new ArrayDeque<>();
            queue.add(new Object[]{root, 0});
            int visited = 0;
            while (!queue.isEmpty() && visited < 2500) {
                Object[] item = queue.poll();
                AccessibilityNodeInfo node = (AccessibilityNodeInfo) item[0];
                int depth = (Integer) item[1];
                if (node == null || depth > 60) continue;
                visited++;
                try {
                    if (node.isVisibleToUser()) {
                        String raw = nodeText(node).toLowerCase(Locale.ROOT);
                        String compact = raw.replaceAll("\\s+", " ").trim();
                        boolean match = compact.equals(d) || compact.equals(word)
                                || compact.equals("number " + d) || compact.equals("digit " + d)
                                || compact.equals("key " + d);
                        // AOSP keypad keys may read "1" or "1 abc" (digit + letters).
                        if (!match && compact.startsWith(d) && compact.length() <= 7) {
                            String rest = compact.substring(1).trim();
                            if (!rest.isEmpty() && rest.matches("[a-z]{1,5}")) match = true;
                        }
                        if (match && clickNode(node)) return true;
                    }
                    int n = node.getChildCount();
                    for (int i = 0; i < n; i++) {
                        AccessibilityNodeInfo c = node.getChild(i);
                        if (c != null) queue.add(new Object[]{c, depth + 1});
                    }
                } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    private boolean clickAnyVisibleLabel(Set<String> labels) {
        if (labels == null || labels.isEmpty()) return false;
        for (AccessibilityNodeInfo root : roots()) {
            ArrayDeque<Object[]> queue = new ArrayDeque<>();
            queue.add(new Object[]{root, 0});
            int visited = 0;
            while (!queue.isEmpty() && visited < 2500) {
                Object[] item = queue.poll();
                AccessibilityNodeInfo node = (AccessibilityNodeInfo) item[0];
                int depth = (Integer) item[1];
                if (node == null || depth > 60) continue;
                visited++;
                try {
                    if (node.isVisibleToUser()) {
                        String raw = nodeText(node).toLowerCase(Locale.ROOT);
                        if (labels.contains(raw)) {
                            if (clickNode(node)) return true;
                        }
                    }
                    int n = node.getChildCount();
                    for (int i = 0; i < n; i++) {
                        AccessibilityNodeInfo c = node.getChild(i);
                        if (c != null) queue.add(new Object[]{c, depth + 1});
                    }
                } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private AccessibilityNodeInfo findEditable(boolean requireFocused) {
        for (AccessibilityNodeInfo root : roots()) {
            ArrayDeque<Object[]> queue = new ArrayDeque<>();
            queue.add(new Object[]{root, 0});
            int visited = 0;
            while (!queue.isEmpty() && visited < 2500) {
                Object[] item = queue.poll();
                AccessibilityNodeInfo node = (AccessibilityNodeInfo) item[0];
                int depth = (Integer) item[1];
                if (node == null || depth > 60) continue;
                visited++;
                try {
                    if (node.isVisibleToUser() && node.isEditable()
                            && (!requireFocused || node.isFocused())) {
                        return node;
                    }
                    int n = node.getChildCount();
                    for (int i = 0; i < n; i++) {
                        AccessibilityNodeInfo c = node.getChild(i);
                        if (c != null) queue.add(new Object[]{c, depth + 1});
                    }
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    /** Finds the first Switch/ToggleButton on screen and makes sure it is in targetOn state. */
    public boolean toggleFirstSwitch(boolean targetOn) {
        boolean found = false;
        for (AccessibilityNodeInfo root : roots()) {
            ArrayDeque<Object[]> queue = new ArrayDeque<>();
            queue.add(new Object[]{root, 0});
            int visited = 0;
            while (!queue.isEmpty() && visited < 2500) {
                Object[] item = queue.poll();
                AccessibilityNodeInfo node = (AccessibilityNodeInfo) item[0];
                int depth = (Integer) item[1];
                if (node == null || depth > 60) continue;
                visited++;
                try {
                    CharSequence cls = node.getClassName();
                    String clsName = cls == null ? "" : cls.toString();
                    boolean isSwitch = clsName.endsWith("Switch") || clsName.endsWith("ToggleButton");
                    if (isSwitch && node.isVisibleToUser()) {
                        found = true;
                        if (node.isChecked() != targetOn) {
                            clickNode(node);
                        }
                        return true;
                    }
                    int n = node.getChildCount();
                    for (int i = 0; i < n; i++) {
                        AccessibilityNodeInfo c = node.getChild(i);
                        if (c != null) queue.add(new Object[]{c, depth + 1});
                    }
                } catch (Throwable ignored) {}
            }
        }
        return found;
    }

    // ---------------------------------------------------------------------
    // Gestures / global actions
    // ---------------------------------------------------------------------

    public boolean tap(float x, float y) {
        try {
            Path p = new Path();
            p.moveTo(x, y);
            GestureDescription.StrokeDescription stroke =
                    new GestureDescription.StrokeDescription(p, 0, 70);
            GestureDescription gd = new GestureDescription.Builder().addStroke(stroke).build();
            return dispatchGesture(gd, null, null);
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean swipePoints(float x1, float y1, float x2, float y2) {
        try {
            Path p = new Path();
            p.moveTo(x1, y1);
            p.lineTo(x2, y2);
            GestureDescription.StrokeDescription stroke =
                    new GestureDescription.StrokeDescription(p, 0, 320);
            GestureDescription gd = new GestureDescription.Builder().addStroke(stroke).build();
            return dispatchGesture(gd, null, null);
        } catch (Throwable t) {
            return false;
        }
    }

    /** direction: up, down, left, right */
    public boolean scroll(String direction) {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        float w = dm.widthPixels, h = dm.heightPixels;
        String d = direction == null ? "down" : direction.toLowerCase(Locale.ROOT);
        switch (d) {
            case "up":
                return swipePoints(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.74f);
            case "left":
                return swipePoints(w * 0.22f, h * 0.5f, w * 0.80f, h * 0.5f);
            case "right":
                return swipePoints(w * 0.80f, h * 0.5f, w * 0.22f, h * 0.5f);
            case "down":
            default:
                return swipePoints(w * 0.5f, h * 0.74f, w * 0.5f, h * 0.28f);
        }
    }

    public boolean globalAction(int action) {
        try {
            return performGlobalAction(action);
        } catch (Throwable t) {
            return false;
        }
    }
}
