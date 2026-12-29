package com.devilmihir.vision;

import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

/**
 * The floating Vision orb: a live version of the app logo's plasma ring.
 *
 * - FULL mode: big orb over a blurred + darkened background while the user
 *   just talks to Vision (questions/answers).
 * - CORNER mode: a small orb in the top-right corner while the user is inside
 *   another app or game, so they can keep playing and still talk to Vision.
 * - Waves: while Vision listens, the ring waves with the user's live mic
 *   level like a music visualizer; while it speaks/ thinks it animates itself.
 * - Pure actions never show the orb: it is only used for conversational
 *   turns, wake follow-ups, answers and reminders.
 */
public final class OrbOverlay {
    public static final int MODE_FULL = 0;
    public static final int MODE_CORNER = 1;

    public static final int STATE_LISTENING = 0;
    public static final int STATE_THINKING = 1;
    public static final int STATE_SPEAKING = 2;

    private static final long AUTO_HIDE_MS = 45_000L;
    private static final long MODE_POLL_MS = 650L;
    private static final float FULL_DP = 228f;
    private static final float CORNER_DP = 64f;

    private static volatile OrbOverlay instance;

    private final Context ctx;
    private final HandlerShim main = new HandlerShim();
    private final Runnable modePoll = this::pollMode;
    private WindowManager wm;
    private OrbView orb;
    private DimView dim;
    private boolean orbAdded;
    private boolean dimAdded;
    private int mode = MODE_FULL;
    private final Runnable hideNow = this::hideImmediate;

    public static OrbOverlay get(Context context) {
        if (instance == null) {
            synchronized (OrbOverlay.class) {
                if (instance == null) {
                    instance = new OrbOverlay(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    public static boolean canDraw(Context ctx) {
        try {
            return Settings.canDrawOverlays(ctx);
        } catch (Throwable t) {
            return false;
        }
    }

    public static Intent settingsIntent(Context ctx) {
        return new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + ctx.getPackageName()));
    }

    /**
     * Picks the orb mode: FULL when Vision's own UI or the home screen is in
     * the foreground, CORNER when the user is inside another app/game.
     */
    public static int autoMode(Context ctx) {
        try {
            String pkg = VisionAccessibilityService.getForegroundPackageStatic(ctx);
            if (pkg == null || pkg.isEmpty()) return MODE_FULL;
            if (pkg.equals(ctx.getPackageName())) return MODE_FULL;
            String home = homePackage(ctx);
            if (home != null && home.equals(pkg)) return MODE_FULL;
            return MODE_CORNER;
        } catch (Throwable t) {
            return MODE_FULL;
        }
    }

    private static String homePackage(Context ctx) {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            android.content.pm.ResolveInfo ri =
                    ctx.getPackageManager().resolveActivity(home, 0);
            if (ri != null && ri.activityInfo != null) return ri.activityInfo.packageName;
        } catch (Throwable ignored) {}
        return null;
    }

    private OrbOverlay(Context context) {
        ctx = context;
    }

    /** Shows (or updates) the orb in the given mode and state. No-op without overlay permission. */
    public void show(final int newMode, final int newState) {
        main.post(() -> {
            try {
                if (!canDraw(ctx)) return;
                if (wm == null) wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
                if (wm == null) return;
                if (dim == null) {
                    dim = new DimView(ctx);
                    dim.setSoftScrim(Build.VERSION.SDK_INT >= 31);
                }
                if (orb == null) orb = new OrbView(ctx);

                mode = newMode;
                applyModeViews();
                orb.setMode(mode);
                orb.setState(newState);
                WindowManager.LayoutParams lp = orbParams();
                if (!orbAdded) {
                    wm.addView(orb, lp);
                    orbAdded = true;
                } else {
                    try { wm.updateViewLayout(orb, lp); } catch (Throwable ignored) {}
                }
                main.removeCallbacks(hideNow);
                main.postDelayed(hideNow, AUTO_HIDE_MS);
                main.removeCallbacks(modePoll);
                main.postDelayed(modePoll, MODE_POLL_MS);
            } catch (Throwable ignored) {
                // Overlay denied or WindowManager refused; Vision keeps working without the orb.
            }
        });
    }

    /** Changes the animation state if the orb is currently visible. */
    public void setState(final int newState) {
        main.post(() -> {
            try {
                if (orb != null && orbAdded) orb.setState(newState);
            } catch (Throwable ignored) {}
        });
    }

    /** Live mic level (0..1) for the listening wave animation. */
    public void updateLevel(final float level) {
        try {
            if (orb != null) orb.updateLevel(level);
        } catch (Throwable ignored) {}
    }

    /** Hides the orb soon (ms). Speech finishing can still cancel via show(). */
    public void hide(long delayMs) {
        main.removeCallbacks(hideNow);
        main.removeCallbacks(modePoll);
        if (delayMs <= 0L) {
            main.post(hideNow);
        } else {
            main.postDelayed(hideNow, delayMs);
        }
    }

    private void hideImmediate() {
        try {
            main.removeCallbacks(modePoll);
            main.removeCallbacks(hideNow);
            if (wm == null) return;
            if (orbAdded) {
                try { wm.removeView(orb); } catch (Throwable ignored) {}
                orbAdded = false;
            }
            if (dimAdded) {
                try { wm.removeView(dim); } catch (Throwable ignored) {}
                dimAdded = false;
            }
        } catch (Throwable ignored) {}
    }

    /** Adds/removes the background blur+scrim layer according to the current mode. */
    private void applyModeViews() {
        if (wm == null || dim == null) return;
        if (mode == MODE_FULL) {
            if (!dimAdded) {
                try {
                    wm.addView(dim, dimParams());
                    dimAdded = true;
                } catch (Throwable t) {
                    // Some devices reject FLAG_BLUR_BEHIND; retry with a plain scrim.
                    try {
                        wm.addView(dim, dimParamsNoBlur());
                        dimAdded = true;
                    } catch (Throwable ignored) {}
                }
                // A window added later sits above earlier ones, so if the orb was
                // already visible (CORNER -> FULL switch) re-add it above the dim.
                if (dimAdded && orbAdded && orb != null) {
                    try {
                        wm.removeView(orb);
                        wm.addView(orb, orbParams());
                    } catch (Throwable ignored) {}
                }
            }
        } else if (dimAdded) {
            try { wm.removeView(dim); } catch (Throwable ignored) {}
            dimAdded = false;
        }
    }

    /** While visible, follows the foreground app so FULL <-> CORNER switches live. */
    private void pollMode() {
        try {
            if (!orbAdded) return;
            int want = autoMode(ctx);
            if (want != mode) {
                mode = want;
                applyModeViews();
                if (orb != null) orb.setMode(mode);
                if (wm != null && orb != null && orbAdded) {
                    try { wm.updateViewLayout(orb, orbParams()); } catch (Throwable ignored) {}
                }
            }
            main.removeCallbacks(modePoll);
            main.postDelayed(modePoll, MODE_POLL_MS);
        } catch (Throwable ignored) {
            try {
                main.removeCallbacks(modePoll);
                main.postDelayed(modePoll, MODE_POLL_MS);
            } catch (Throwable ignored2) {}
        }
    }

    private WindowManager.LayoutParams dimParams() {
        WindowManager.LayoutParams lp = dimParamsNoBlur();
        if (Build.VERSION.SDK_INT >= 31) {
            // Real background blur behind the overlay (Android 12+). The dim
            // view adds only a light violet-ink scrim on top of the blur.
            lp.flags |= WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
            try {
                int radius = Math.round(24f * ctx.getResources().getDisplayMetrics().density);
                lp.setBlurBehindRadius(radius);
            } catch (Throwable ignored) {}
        }
        return lp;
    }

    private WindowManager.LayoutParams dimParamsNoBlur() {
        int flags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        return new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT);
    }

    private WindowManager.LayoutParams orbParams() {
        int sizePx = orb == null ? Math.round(FULL_DP * ctx.getResources().getDisplayMetrics().density)
                : orb.desiredSizePx();
        android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        int screenW = dm.widthPixels;
        int screenH = dm.heightPixels;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        if (mode == MODE_FULL) {
            lp.y = Math.round(screenH * 0.20f);
        } else {
            int margin = Math.round(12f * dm.density);
            lp.x = screenW / 2 - sizePx / 2 - margin;
            lp.y = Math.round(42f * dm.density) + margin;
        }
        return lp;
    }

    // ---------------------------------------------------------------------
    // Views
    // ---------------------------------------------------------------------

    /** Blurred/darkened scrim behind the full-size orb for a focused conversation. */
    private static final class DimView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean soft = false;

        DimView(Context c) {
            super(c);
            setLayerType(LAYER_TYPE_HARDWARE, null);
        }

        void setSoftScrim(boolean value) {
            soft = value;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            p.setShader(null);
            int[] colors = soft
                    ? new int[]{0x33000A1E, 0x6606031A, 0xA6050617}
                    : new int[]{0x59000A1E, 0x8C06031A, 0xC2050617};
            RadialGradient g = new RadialGradient(w / 2f, h * 0.27f,
                    Math.max(w, h) * 0.95f, colors, new float[]{0f, 0.45f, 1f},
                    Shader.TileMode.CLAMP);
            p.setShader(g);
            canvas.drawRect(0, 0, w, h, p);
        }
    }

    /** The animated plasma-ring orb itself. */
    private static final class OrbView extends View {
        private static final int[] RING_COLORS = {
                0xFF7C3AED, 0xFFC026D3, 0xFF22D3EE, 0xFF4F46E5, 0xFF7C3AED
        };

        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ring2Paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint discPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint wavePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thinkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        private final float density;
        private final long t0 = android.os.SystemClock.elapsedRealtime();
        private volatile int state = STATE_LISTENING;
        private volatile int mode = MODE_FULL;
        private volatile float level = 0f;
        private float smooth = 0f;
        private int sizePx;
        private Shader discShader;
        private Shader sweep;
        private boolean sweepBuilt;

        OrbView(Context c) {
            super(c);
            density = getResources().getDisplayMetrics().density;
            setLayerType(LAYER_TYPE_HARDWARE, null);
            ringPaint.setStyle(Paint.Style.STROKE);
            ring2Paint.setStyle(Paint.Style.STROKE);
            thinkPaint.setStyle(Paint.Style.STROKE);
            thinkPaint.setPathEffect(new DashPathEffect(new float[]{18f, 26f}, 0f));
            wavePaint.setStyle(Paint.Style.STROKE);
            barPaint.setStyle(Paint.Style.STROKE);
            barPaint.setStrokeCap(Paint.Cap.ROUND);
            discPaint.setStyle(Paint.Style.FILL);
            setWillNotDraw(false);
        }

        int desiredSizePx() {
            return Math.round((mode == MODE_FULL ? FULL_DP : CORNER_DP) * density);
        }

        void setMode(int m) {
            if (mode == m) return;
            mode = m;
            requestLayout();
        }

        void setState(int s) {
            state = s;
            postInvalidateOnAnimation();
        }

        void updateLevel(float l) {
            level = Math.max(0f, Math.min(1f, l));
        }

        @Override
        protected void onMeasure(int ws, int hs) {
            sizePx = Math.round((mode == MODE_FULL ? FULL_DP : CORNER_DP) * density);
            setMeasuredDimension(sizePx, sizePx);
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            float cx = w / 2f, cy = h / 2f, r = Math.min(w, h) / 2f;
            discShader = new RadialGradient(cx, cy * 0.92f, r * 0.70f,
                    new int[]{0xFF241463, 0xFF160B38, 0xFF060312},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
            sweep = new SweepGradient(cx, cy, RING_COLORS, null);
            sweepBuilt = true;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float cx = w / 2f, cy = h / 2f, r = Math.min(w, h) / 2f;
            long t = android.os.SystemClock.elapsedRealtime() - t0;
            int st = state;
            boolean small = mode == MODE_CORNER;

            // Mic level smoothing (synthetic envelope while thinking/speaking).
            float target;
            if (st == STATE_LISTENING) {
                target = 0.06f + 0.94f * level;
            } else if (st == STATE_SPEAKING) {
                target = 0.42f + 0.30f * Math.abs((float) Math.sin(t * 0.012))
                        + 0.16f * Math.abs((float) Math.sin(t * 0.031));
            } else {
                target = 0.20f + 0.12f * (float) Math.sin(t * 0.004);
            }
            smooth += (target - smooth) * (target > smooth ? 0.45f : 0.16f);
            float lvl = Math.max(0f, Math.min(1f, smooth));

            // Inner dark orb.
            discPaint.setShader(discShader);
            canvas.drawCircle(cx, cy, r * 0.60f, discPaint);

            // Rotating plasma ring (the logo look).
            ringPaint.setShader(sweep);
            ringPaint.setStrokeWidth(r * (small ? 0.095f : 0.066f));
            canvas.save();
            canvas.rotate((t * 0.045f) % 360f, cx, cy);
            canvas.drawCircle(cx, cy, r * 0.59f, ringPaint);
            canvas.restore();

            ring2Paint.setShader(sweep);
            ring2Paint.setStrokeWidth(r * (small ? 0.036f : 0.024f));
            ring2Paint.setAlpha(120);
            canvas.save();
            canvas.rotate(-(t * 0.022f) % 360f, cx, cy);
            canvas.drawCircle(cx, cy, r * 0.70f, ring2Paint);
            canvas.restore();

            // Orbiting glints (particles like the logo).
            for (int i = 0; i < 9; i++) {
                float ang = (float) (t * 0.0006 * (0.4 + (i % 3) * 0.3) + i * 1.9);
                float orb = r * (0.30f + 0.18f * ((i * 37) % 100) / 100f);
                float px = cx + (float) (orb * Math.cos(ang));
                float py = cy + (float) (orb * Math.sin(ang));
                dotPaint.setColor(i % 2 == 0 ? 0xFF22D3EE : 0xFFE879F9);
                dotPaint.setAlpha(150 + (int) (105 * Math.abs(Math.sin(t * 0.004 + i))));
                float dotR = r * (0.022f + 0.012f * ((i * 53) % 100) / 100f);
                canvas.drawCircle(px, py, dotR, dotPaint);
            }

            if (st == STATE_THINKING) {
                // Dashed rotating arc: processing.
                thinkPaint.setShader(sweep);
                thinkPaint.setStrokeWidth(r * (small ? 0.075f : 0.040f));
                canvas.save();
                canvas.rotate((t * 0.09f) % 360f, cx, cy);
                canvas.drawArc(cx - r * 0.82f, cy - r * 0.82f, cx + r * 0.82f, cy + r * 0.82f,
                        0f, 300f, false, thinkPaint);
                canvas.restore();
            } else {
                // Expanding ripples around the orb.
                for (int k = 0; k < 3; k++) {
                    float phase = (((t + k * 620L) % 1860L) / 1860f);
                    float wr = r * (0.73f + phase * 0.23f);
                    wavePaint.setColor(phase < 0.5f ? 0xFF22D3EE : 0xFFC026D3);
                    wavePaint.setAlpha((int) ((1f - phase) * 120));
                    wavePaint.setStrokeWidth(r * (small ? 0.045f : 0.026f));
                    canvas.drawCircle(cx, cy, wr, wavePaint);
                }
                // Reactive wave bars around the ring (music-visualizer style).
                int bars = small ? 20 : 48;
                // Keep the tips inside the view bounds so bars never clip at the edge.
                float baseR = r * 0.72f;
                float maxLen = r * (0.04f + 0.20f * lvl);
                barPaint.setStrokeWidth(r * (small ? 0.055f : 0.028f));
                for (int i = 0; i < bars; i++) {
                    float ang = (float) (i * 2.0 * Math.PI / bars);
                    float ripple = 0.55f + 0.45f * (float) Math.abs(
                            Math.sin(i * 0.7 + t * (0.006 + 0.006 * lvl)));
                    float len = maxLen * ripple;
                    float x0 = cx + (float) (baseR * Math.cos(ang));
                    float y0 = cy + (float) (baseR * Math.sin(ang));
                    float x1 = cx + (float) ((baseR + len) * Math.cos(ang));
                    float y1 = cy + (float) ((baseR + len) * Math.sin(ang));
                    float f = i / (float) bars;
                    int rr = (int) (0x6D + (0x22 - 0x6D) * f);
                    int gg = (int) (0x28 + (0xD3 - 0x28) * f);
                    int bb = (int) (0xD9 + (0xEE - 0xD9) * f);
                    barPaint.setColor((0xFF000000) | (rr << 16) | (gg << 8) | bb);
                    barPaint.setAlpha(225);
                    canvas.drawLine(x0, y0, x1, y1, barPaint);
                }
            }

            if (sweepBuilt) postInvalidateOnAnimation();
        }
    }

    /** Tiny main-thread poster without importing android.os.Handler twice. */
    private static final class HandlerShim {
        private final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());

        void post(Runnable r) {
            h.post(r);
        }

        void postDelayed(Runnable r, long ms) {
            h.postDelayed(r, ms);
        }

        void removeCallbacks(Runnable r) {
            h.removeCallbacks(r);
        }
    }
}
