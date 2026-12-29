package com.devilmihir.vision;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Native Android port of DEVILmihirYT/video-eye v0.1.6.
 *
 * Cuts frames at a fixed interval (default 0.1s for short clips / adaptive for
 * longer videos or live screen capture), drops near-duplicate static frames by
 * comparing each frame against the LAST KEPT frame (so slow movement is still
 * captured), builds timestamped ai_context.txt + clip_manifest.json, and hands
 * compact JPEG frames to the multimodal vision brain.
 */
public final class VideoEyeEngine {
    public static final String VERSION = "0.1.6";
    public static final double DEFAULT_INTERVAL_SEC = 0.1;

    // Exact near-duplicate thresholds from video-eye v0.1.6 (frames.py).
    public static final double DEDUPE_MEAN_MIN = 0.15;      // 0-255 scale
    public static final double DEDUPE_FRAC_MIN = 0.0005;    // fraction of pixels
    public static final int DEDUPE_PIXEL_THRESHOLD = 18;
    private static final int THUMB_W = 160;
    private static final int THUMB_H = 90;

    private static final int DEFAULT_MAX_KEPT = 8;
    private static final int DEFAULT_JPEG_WIDTH = 640;
    private static final int DEFAULT_JPEG_QUALITY = 68;

    public static final class FrameItem {
        public final byte[] jpeg;
        public final double timestampSec;

        public FrameItem(byte[] jpeg, double timestampSec) {
            this.jpeg = jpeg;
            this.timestampSec = timestampSec;
        }
    }

    public static final class PackResult {
        public final List<FrameItem> frames;
        public final int extractedCount;
        public final int droppedDupes;
        public final double durationSec;
        public final double intervalSec;
        public final String sourceLabel;
        public final String aiContext;
        public final String error;

        public PackResult(List<FrameItem> frames, int extractedCount, int droppedDupes,
                          double durationSec, double intervalSec, String sourceLabel,
                          String aiContext, String error) {
            this.frames = frames;
            this.extractedCount = extractedCount;
            this.droppedDupes = droppedDupes;
            this.durationSec = durationSec;
            this.intervalSec = intervalSec;
            this.sourceLabel = sourceLabel;
            this.aiContext = aiContext;
            this.error = error;
        }

        public boolean ok() {
            return (error == null || error.isEmpty()) && frames != null && !frames.isEmpty();
        }
    }

    private VideoEyeEngine() {}

    public static String fmtTs(double sec) {
        double s = Math.max(0.0, sec);
        int mins = (int) (s / 60.0);
        double rem = s - mins * 60.0;
        return String.format(Locale.US, "%02d:%05.2f", mins, rem);
    }

    /** Scales bitmap to maxWidth preserving aspect ratio, then encodes JPEG. */
    public static byte[] encodeJpeg(Bitmap src, int maxWidth, int quality) {
        if (src == null) return null;
        Bitmap scaled = src;
        boolean recycleScaled = false;
        try {
            int w = src.getWidth();
            int h = src.getHeight();
            if (w <= 0 || h <= 0) return null;
            if (maxWidth > 0 && w > maxWidth) {
                int newH = Math.max(1, Math.round(h * (maxWidth / (float) w)));
                scaled = Bitmap.createScaledBitmap(src, maxWidth, newH, true);
                recycleScaled = (scaled != src);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null;
            return out.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (recycleScaled && scaled != null && !scaled.isRecycled()) {
                try { scaled.recycle(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Converts a frame to a fixed 160x90 grayscale array (letterboxed/padded with
     * black if aspect ratio differs), matching video-eye v0.1.6 _gray_small().
     */
    private static int[] toGray160x90(Bitmap src) {
        Bitmap canvasBmp = Bitmap.createBitmap(THUMB_W, THUMB_H, Bitmap.Config.ARGB_8888);
        try {
            int w = src.getWidth();
            int h = src.getHeight();
            float scale = Math.min(THUMB_W / (float) w, THUMB_H / (float) h);
            int dw = Math.max(1, Math.round(w * scale));
            int dh = Math.max(1, Math.round(h * scale));
            Bitmap thumb = Bitmap.createScaledBitmap(src, dw, dh, true);
            Canvas c = new Canvas(canvasBmp);
            c.drawColor(Color.BLACK);
            c.drawBitmap(thumb, (THUMB_W - dw) / 2f, (THUMB_H - dh) / 2f, null);
            if (thumb != src && !thumb.isRecycled()) thumb.recycle();

            int total = THUMB_W * THUMB_H;
            int[] px = new int[total];
            canvasBmp.getPixels(px, 0, THUMB_W, 0, 0, THUMB_W, THUMB_H);
            int[] gray = new int[total];
            for (int i = 0; i < total; i++) {
                int p = px[i];
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                gray[i] = (r * 299 + g * 587 + b * 114) / 1000;
            }
            return gray;
        } finally {
            if (!canvasBmp.isRecycled()) canvasBmp.recycle();
        }
    }

    /**
     * Returns true if curr is almost identical to lastKept (video-eye v0.1.6
     * near-duplicate removal rule).
     */
    private static boolean isNearDuplicate(int[] lastKept, int[] curr) {
        if (lastKept == null || curr == null || lastKept.length != curr.length) return false;
        long sum = 0L;
        int over = 0;
        int n = curr.length;
        for (int i = 0; i < n; i++) {
            int d = Math.abs(curr[i] - lastKept[i]);
            sum += d;
            if (d > DEDUPE_PIXEL_THRESHOLD) over++;
        }
        double mean = sum / (double) n;
        double frac = over / (double) n;
        return mean < DEDUPE_MEAN_MIN && frac < DEDUPE_FRAC_MIN;
    }

    private static List<FrameItem> trimBudget(List<FrameItem> kept, int maxKept) {
        if (kept.size() <= maxKept || maxKept <= 1) return kept;
        List<FrameItem> out = new ArrayList<>(maxKept);
        int lastIdx = kept.size() - 1;
        for (int i = 0; i < maxKept; i++) {
            int idx = (int) Math.round(i * (lastIdx / (double) (maxKept - 1)));
            if (idx < 0) idx = 0;
            if (idx > lastIdx) idx = lastIdx;
            out.add(kept.get(idx));
        }
        return out;
    }

    private static String buildContext(String sourceLabel, double durationSec, double intervalSec,
                                       int extracted, int dropped, List<FrameItem> kept) {
        StringBuilder sb = new StringBuilder();
        sb.append("video-eye v").append(VERSION).append(" frame pack\n");
        sb.append("Source: ").append(sourceLabel).append('\n');
        sb.append("Duration: ").append(String.format(Locale.US, "%.2fs", durationSec))
                .append(" • Sampling interval: ").append(String.format(Locale.US, "%.2fs", intervalSec))
                .append(" • Extracted: ").append(extracted)
                .append(" • Near-duplicates dropped: ").append(dropped)
                .append(" • Frames shown: ").append(kept.size()).append('\n');
        sb.append("Frame timestamps (chronological): ");
        for (int i = 0; i < kept.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append('#').append(i + 1).append('@').append(fmtTs(kept.get(i).timestampSec));
        }
        return sb.toString();
    }

    private static void savePackMetadata(Context ctx, String sourceLabel, double durationSec,
                                         double intervalSec, int extracted, int dropped,
                                         List<FrameItem> kept, String aiContext) {
        if (ctx == null) return;
        try {
            File dir = new File(ctx.getCacheDir(), "video_eye_pack");
            if (!dir.exists()) dir.mkdirs();
            try (FileOutputStream fos = new FileOutputStream(new File(dir, "ai_context.txt"))) {
                fos.write(aiContext.getBytes(StandardCharsets.UTF_8));
            }
            JSONObject manifest = new JSONObject();
            manifest.put("version", VERSION);
            manifest.put("source", sourceLabel);
            manifest.put("duration_sec", durationSec);
            manifest.put("interval_sec", intervalSec);
            manifest.put("extracted", extracted);
            manifest.put("dropped_duplicates", dropped);
            JSONArray arr = new JSONArray();
            for (int i = 0; i < kept.size(); i++) {
                JSONObject item = new JSONObject();
                item.put("index", i + 1);
                item.put("timestamp_sec", kept.get(i).timestampSec);
                item.put("timestamp", fmtTs(kept.get(i).timestampSec));
                arr.put(item);
            }
            manifest.put("frames", arr);
            try (FileOutputStream fos = new FileOutputStream(new File(dir, "clip_manifest.json"))) {
                fos.write(manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Watches the live Android screen for durationSec seconds using
     * AccessibilityService.takeScreenshot() (no MediaProjection popup).
     * Applies video-eye v0.1.6 near-duplicate filtering against the last kept frame.
     */
    public static PackResult watchScreen(Context ctx, VisionAccessibilityService acc,
                                         double durationSec, double intervalSec, int maxKept) {
        if (acc == null) {
            return new PackResult(null, 0, 0, 0, intervalSec, "live screen", "",
                    "Accessibility is off. Enable Vision phone control to see the screen.");
        }
        if (acc.hasSensitiveScreen()) {
            return new PackResult(null, 0, 0, 0, intervalSec, "live screen", "",
                    "Blocked on a password or banking screen for privacy.");
        }
        double dur = Math.max(0.5, Math.min(15.0, durationSec));
        // Android throttles Accessibility takeScreenshot (~0.4-1s per shot on many phones).
        double step = Math.max(0.5, Math.min(2.0, intervalSec));
        int budget = maxKept <= 0 ? DEFAULT_MAX_KEPT : Math.min(12, maxKept);

        List<FrameItem> kept = new ArrayList<>();
        int[] lastGray = null;
        int extracted = 0;
        int dropped = 0;
        long startMs = System.currentTimeMillis();
        long endMs = startMs + Math.round(dur * 1000.0);

        while (true) {
            long shotStart = System.currentTimeMillis();
            Bitmap bmp = acc.captureScreenBitmap(DEFAULT_JPEG_WIDTH);
            if (bmp != null) {
                try {
                    double ts = Math.max(0.0, (shotStart - startMs) / 1000.0);
                    extracted++;
                    int[] gray = toGray160x90(bmp);
                    if (lastGray == null || !isNearDuplicate(lastGray, gray)) {
                        byte[] jpg = encodeJpeg(bmp, DEFAULT_JPEG_WIDTH, DEFAULT_JPEG_QUALITY);
                        if (jpg != null) {
                            kept.add(new FrameItem(jpg, ts));
                            lastGray = gray;
                        }
                    } else {
                        dropped++;
                    }
                } finally {
                    if (!bmp.isRecycled()) {
                        try { bmp.recycle(); } catch (Throwable ignored) {}
                    }
                }
            }
            long now = System.currentTimeMillis();
            if (now >= endMs || kept.size() >= budget * 2) break;
            long waitMs = Math.round(step * 1000.0) - (now - shotStart);
            if (waitMs > 0) {
                try { Thread.sleep(Math.min(waitMs, endMs - now)); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        if (kept.isEmpty()) {
            return new PackResult(null, extracted, dropped, dur, step, "live screen", "",
                    "Could not capture the screen. Make sure Android 11+ and Accessibility are enabled.");
        }
        double actualDur = Math.max(0.1, (System.currentTimeMillis() - startMs) / 1000.0);
        List<FrameItem> chosen = trimBudget(kept, budget);
        String ctxText = buildContext("live screen", actualDur, step, extracted, dropped, chosen);
        savePackMetadata(ctx, "live screen", actualDur, step, extracted, dropped, chosen, ctxText);
        return new PackResult(chosen, extracted, dropped, actualDur, step, "live screen", ctxText, "");
    }

    /**
     * Analyzes a local video file using Android's MediaMetadataRetriever and
     * video-eye v0.1.6 fixed-interval sampling + near-duplicate dropping.
     */
    public static PackResult analyzeVideoFile(Context ctx, String pathOrLatest,
                                              double requestedIntervalSec, int maxKept) {
        File file = ("latest".equalsIgnoreCase(pathOrLatest) || pathOrLatest == null || pathOrLatest.trim().isEmpty())
                ? findLatestVideo(ctx)
                : new File(pathOrLatest.trim());
        if (file == null || !file.isFile()) {
            return new PackResult(null, 0, 0, 0, requestedIntervalSec, "video", "",
                    "No video file found. Say the file name or make sure All files access is granted.");
        }
        int budget = maxKept <= 0 ? 10 : Math.min(12, maxKept);
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(file.getAbsolutePath());
            String durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            long durMs = durStr == null ? 0L : Long.parseLong(durStr);
            if (durMs <= 0L) durMs = 1000L;
            double durSec = durMs / 1000.0;

            // Default 0.1s for short clips (exact video-eye v0.1.6 behavior);
            // adapt interval on longer videos so mobile extraction finishes quickly.
            double interval = requestedIntervalSec > 0 ? requestedIntervalSec : DEFAULT_INTERVAL_SEC;
            int maxExtractions = 36;
            if (durSec / interval > maxExtractions) {
                interval = Math.max(interval, durSec / maxExtractions);
            }

            List<FrameItem> kept = new ArrayList<>();
            int[] lastGray = null;
            int extracted = 0;
            int dropped = 0;
            int option = durSec <= 15.0
                    ? MediaMetadataRetriever.OPTION_CLOSEST
                    : MediaMetadataRetriever.OPTION_CLOSEST_SYNC;

            for (double t = 0.0; t < durSec && extracted < maxExtractions; t += interval) {
                long us = Math.round(t * 1_000_000.0);
                Bitmap bmp = null;
                try {
                    bmp = mmr.getFrameAtTime(us, option);
                    if (bmp == null && option != MediaMetadataRetriever.OPTION_CLOSEST_SYNC) {
                        bmp = mmr.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    }
                    if (bmp == null) continue;
                    extracted++;
                    int[] gray = toGray160x90(bmp);
                    if (lastGray == null || !isNearDuplicate(lastGray, gray)) {
                        byte[] jpg = encodeJpeg(bmp, DEFAULT_JPEG_WIDTH, DEFAULT_JPEG_QUALITY);
                        if (jpg != null) {
                            kept.add(new FrameItem(jpg, Math.round(t * 100.0) / 100.0));
                            lastGray = gray;
                        }
                    } else {
                        dropped++;
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (bmp != null && !bmp.isRecycled()) {
                        try { bmp.recycle(); } catch (Throwable ignored) {}
                    }
                }
            }

            if (kept.isEmpty()) {
                return new PackResult(null, extracted, dropped, durSec, interval, file.getName(), "",
                        "Couldn't decode frames from " + file.getName() + ".");
            }
            List<FrameItem> chosen = trimBudget(kept, budget);
            String ctxText = buildContext(file.getName(), durSec, interval, extracted, dropped, chosen);
            savePackMetadata(ctx, file.getName(), durSec, interval, extracted, dropped, chosen, ctxText);
            return new PackResult(chosen, extracted, dropped, durSec, interval, file.getName(), ctxText, "");
        } catch (Throwable t) {
            return new PackResult(null, 0, 0, 0, requestedIntervalSec, file.getName(), "",
                    "Couldn't open video " + file.getName() + ": "
                            + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
        } finally {
            try { mmr.release(); } catch (Throwable ignored) {}
        }
    }

    /** Finds the newest video file on the phone (MediaStore first, folder scan fallback). */
    public static File findLatestVideo(Context ctx) {
        if (ctx != null) {
            Cursor c = null;
            try {
                Uri uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
                String[] proj = new String[]{MediaStore.Video.Media.DATA, MediaStore.Video.Media.DATE_MODIFIED};
                c = ctx.getContentResolver().query(uri, proj, null, null,
                        MediaStore.Video.Media.DATE_MODIFIED + " DESC");
                if (c != null) {
                    while (c.moveToNext()) {
                        String p = c.getString(0);
                        if (p != null) {
                            File f = new File(p);
                            if (f.isFile() && f.length() > 0) return f;
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) { try { c.close(); } catch (Throwable ignored) {} }
            }
        }
        String[] dirs = {
                "/sdcard/DCIM/Camera",
                "/sdcard/Movies",
                "/sdcard/Download",
                "/sdcard/Pictures/Screenshots",
                "/sdcard/ScreenRecorder"
        };
        File best = null;
        long bestTime = 0L;
        for (String d : dirs) {
            File dir = new File(d);
            File[] files = dir.listFiles();
            if (files == null) continue;
            Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
            for (File f : files) {
                if (!f.isFile()) continue;
                String n = f.getName().toLowerCase(Locale.ROOT);
                if (n.endsWith(".mp4") || n.endsWith(".mov") || n.endsWith(".mkv")
                        || n.endsWith(".webm") || n.endsWith(".3gp")) {
                    if (f.lastModified() > bestTime) {
                        bestTime = f.lastModified();
                        best = f;
                    }
                    break;
                }
            }
        }
        return best;
    }
}
