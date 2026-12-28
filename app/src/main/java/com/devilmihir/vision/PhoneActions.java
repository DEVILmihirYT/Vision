package com.devilmihir.vision;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.location.LocationManager;
import android.media.AudioManager;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.ContactsContract;
import android.provider.MediaStore;
import android.provider.Settings;
import android.telephony.SmsManager;
import android.util.Size;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Concrete phone actions used by the command processor and the optional LLM agent.
 * All methods are synchronous unless noted; call from a worker thread.
 */
public final class PhoneActions {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    public static final class Result {
        public final boolean ok;
        public final String message;

        private Result(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }

        public static Result ok(String message) { return new Result(true, message); }
        public static Result fail(String message) { return new Result(false, message); }
    }

    private static final class AppEntry {
        final String label;
        final String pkg;
        AppEntry(String label, String pkg) { this.label = label; this.pkg = pkg; }
    }

    public static final class Contact {
        public final String name;
        public final String number;
        Contact(String name, String number) { this.name = name; this.number = number; }
    }

    private PhoneActions() {}

    // ---------------------------------------------------------------------
    // Apps / intents
    // ---------------------------------------------------------------------

    private static final Map<String, String> APP_ALIASES = new HashMap<>();
    static {
        APP_ALIASES.put("yt", "youtube");
        APP_ALIASES.put("wa", "whatsapp");
        APP_ALIASES.put("insta", "instagram");
        APP_ALIASES.put("fb", "facebook");
        APP_ALIASES.put("playstore", "play store");
        APP_ALIASES.put("play store", "play store");
        APP_ALIASES.put("browser", "chrome");
        APP_ALIASES.put("internet", "chrome");
        APP_ALIASES.put("gallery", "photos");
        APP_ALIASES.put("sms", "messages");
        APP_ALIASES.put("messaging", "messages");
        APP_ALIASES.put("dialer", "phone");
        APP_ALIASES.put("calc", "calculator");
        APP_ALIASES.put("alarm", "clock");
        APP_ALIASES.put("file manager", "files");
        APP_ALIASES.put("my files", "files");
        APP_ALIASES.put("twitter", "x");
        APP_ALIASES.put("gpay", "google pay");
        APP_ALIASES.put("google pay", "google pay");
        APP_ALIASES.put("hotstar", "hotstar");
        APP_ALIASES.put("jiohotstar", "hotstar");
        APP_ALIASES.put("jio cinema", "jiohotstar");
    }

    private static String cleanAppQuery(String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        q = q.replaceAll("^(the|my|app|application)\\s+", "");
        q = q.replaceAll("\\s+(app|application)$", "");
        q = q.replaceAll("[?.!]", "").trim();
        String alias = APP_ALIASES.get(q);
        return alias != null ? alias : q;
    }

    private static AppEntry findApp(Context ctx, String query) {
        String q = cleanAppQuery(query);
        if (q.isEmpty()) return null;
        PackageManager pm = ctx.getPackageManager();

        // Direct package name support.
        if (q.contains(".")) {
            Intent direct = pm.getLaunchIntentForPackage(q);
            if (direct != null) {
                String label = q;
                try {
                    CharSequence cs = pm.getApplicationLabel(pm.getApplicationInfo(q, 0));
                    if (cs != null) label = cs.toString();
                } catch (Throwable ignored) {}
                return new AppEntry(label, q);
            }
        }

        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps;
        try {
            apps = pm.queryIntentActivities(main, 0);
        } catch (Throwable t) {
            apps = Collections.emptyList();
        }
        AppEntry best = null;
        int bestScore = 0;
        for (ResolveInfo ri : apps) {
            if (ri == null || ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            String label;
            try {
                CharSequence cs = ri.loadLabel(pm);
                label = cs == null ? pkg : cs.toString();
            } catch (Throwable t) {
                label = pkg;
            }
            String l = label.toLowerCase(Locale.ROOT);
            String p = pkg.toLowerCase(Locale.ROOT);
            int score = 0;
            if (l.equals(q)) score = 100;
            else if (l.startsWith(q)) score = 90;
            else if (l.contains(q)) score = 75;
            else if (p.equals(q) || p.endsWith("." + q)) score = 80;
            else if (p.contains(q) && q.length() >= 3) score = 55;
            if (score > bestScore) {
                bestScore = score;
                best = new AppEntry(label, pkg);
            }
        }
        return best;
    }

    public static Result launchApp(Context ctx, String query) {
        AppEntry app = findApp(ctx, query);
        if (app == null) {
            if (!VisionAccessibilityService.isEnabled(ctx)) {
                return Result.fail("I couldn't find an app named " + query
                        + ". Enable Accessibility for Vision and try again.");
            }
            return Result.fail("I couldn't find an app named " + query + ".");
        }
        try {
            Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(app.pkg);
            if (launch == null) return Result.fail("I couldn't launch " + app.label + ".");
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            ctx.startActivity(launch);
            return Result.ok("Opening " + app.label + ".");
        } catch (Throwable t) {
            return Result.fail("Couldn't open " + app.label + ". Enable Accessibility for Vision so it can open apps from the background.");
        }
    }

    public static Result uninstallApp(Context ctx, String query) {
        AppEntry app = findApp(ctx, query);
        if (app == null) return Result.fail("I couldn't find an app named " + query + ".");
        if (app.pkg.equals(ctx.getPackageName())) return Result.fail("I can't uninstall myself.");
        try {
            Intent intent = new Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.parse("package:" + app.pkg));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            MAIN.postDelayed(() -> {
                VisionAccessibilityService a = VisionAccessibilityService.getInstance();
                if (a != null) {
                    a.clickAnyText("uninstall", "ok", "remove", "yes");
                    MAIN.postDelayed(() -> {
                        VisionAccessibilityService b = VisionAccessibilityService.getInstance();
                        if (b != null) b.clickAnyText("ok", "uninstall", "done");
                    }, 900);
                }
            }, 1400);
            return Result.ok("Asking Android to uninstall " + app.label + ". Tap OK if the system asks.");
        } catch (Throwable t) {
            return Result.fail("Couldn't open the uninstall screen for " + app.label + ".");
        }
    }

    public static Result openUrl(Context ctx, String url) {
        String u = url == null ? "" : url.trim();
        if (u.isEmpty()) return Result.fail("Which website should I open?");
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://" + u;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(u));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return Result.ok("Opening " + u + ".");
        } catch (Throwable t) {
            return Result.fail("Couldn't open that link.");
        }
    }

    public static Result webSearch(Context ctx, String query) {
        try {
            String url = "https://www.google.com/search?q=" + Uri.encode(query);
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return Result.ok("Searching Google for " + query + ".");
        } catch (Throwable t) {
            return Result.fail("Couldn't open the browser.");
        }
    }

    public static Result navigateTo(Context ctx, String place) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(place)));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return Result.ok("Looking up " + place + " on Maps.");
        } catch (Throwable t) {
            return Result.fail("Couldn't open Maps.");
        }
    }

    private static Result openSettingsIntent(Context ctx, String action, String okMessage) {
        try {
            Intent i = new Intent(action);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return Result.ok(okMessage);
        } catch (Throwable t) {
            return Result.fail("Couldn't open that settings page.");
        }
    }

    public static Result toggleWifi(Context ctx, boolean on) {
        try {
            android.net.wifi.WifiManager wm =
                    (android.net.wifi.WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null && wm.isWifiEnabled() == on) {
                return Result.ok("Wi-Fi is already " + (on ? "on" : "off") + ".");
            }
        } catch (Throwable ignored) {}
        Result r = openSettingsIntent(ctx, Settings.ACTION_WIFI_SETTINGS, "Opening Wi-Fi settings.");
        scheduleSwitchToggle(on);
        return r;
    }

    public static Result toggleBluetooth(Context ctx, boolean on) {
        Result r = openSettingsIntent(ctx, Settings.ACTION_BLUETOOTH_SETTINGS, "Opening Bluetooth settings.");
        scheduleSwitchToggle(on);
        return r;
    }

    private static void scheduleSwitchToggle(boolean on) {
        MAIN.postDelayed(() -> {
            VisionAccessibilityService a = VisionAccessibilityService.getInstance();
            if (a != null) a.toggleFirstSwitch(on);
        }, 1500);
    }

    // ---------------------------------------------------------------------
    // Volume / brightness / torch / media
    // ---------------------------------------------------------------------

    public static Result adjustVolume(Context ctx, boolean up, int steps) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return Result.fail("Audio service is unavailable.");
            int dir = up ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
            for (int i = 0; i < Math.max(1, steps); i++) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0);
            }
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int pct = max <= 0 ? 0 : Math.round(cur * 100f / max);
            return Result.ok("Volume " + (up ? "up" : "down") + ", now " + pct + " percent.");
        } catch (Throwable t) {
            return Result.fail("Couldn't change the volume.");
        }
    }

    public static Result setVolumePercent(Context ctx, int percent) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return Result.fail("Audio service is unavailable.");
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int p = Math.max(0, Math.min(100, percent));
            int value = Math.round(max * p / 100f);
            am.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0);
            return Result.ok("Volume set to " + p + " percent.");
        } catch (Throwable t) {
            return Result.fail("Couldn't set the volume.");
        }
    }

    public static Result mute(Context ctx, boolean mute) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return Result.fail("Audio service is unavailable.");
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    mute ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE, 0);
            return Result.ok(mute ? "Muted." : "Unmuted.");
        } catch (Throwable t) {
            return Result.fail("Couldn't change mute.");
        }
    }

    public static Result adjustBrightness(Context ctx, int deltaPercent) {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.System.canWrite(ctx)) {
            return Result.fail("Brightness permission is missing. Open Vision and tap Grant modify settings.");
        }
        try {
            int cur = Settings.System.getInt(ctx.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 128);
            int max = 255;
            int curPct = Math.round(cur * 100f / max);
            int targetPct = Math.max(5, Math.min(100, curPct + deltaPercent));
            int value = Math.round(targetPct * max / 100f);
            Settings.System.putInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            Settings.System.putInt(ctx.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, value);
            return Result.ok("Brightness " + targetPct + " percent.");
        } catch (Throwable t) {
            return Result.fail("Couldn't change brightness.");
        }
    }

    public static Result setBrightnessPercent(Context ctx, int percent) {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.System.canWrite(ctx)) {
            return Result.fail("Brightness permission is missing. Open Vision and tap Grant modify settings.");
        }
        try {
            int p = Math.max(1, Math.min(100, percent));
            int value = Math.round(p * 255 / 100f);
            Settings.System.putInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            Settings.System.putInt(ctx.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, value);
            return Result.ok("Brightness " + p + " percent.");
        } catch (Throwable t) {
            return Result.fail("Couldn't set brightness.");
        }
    }

    public static Result setTorch(Context ctx, boolean on) {
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return Result.fail("Camera service is unavailable.");
            String flashId = null;
            for (String id : cm.getCameraIdList()) {
                Boolean hasFlash = cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                if (hasFlash != null && hasFlash) {
                    flashId = id;
                    break;
                }
            }
            if (flashId == null) return Result.fail("This phone has no flash.");
            cm.setTorchMode(flashId, on);
            return Result.ok(on ? "Flashlight on." : "Flashlight off.");
        } catch (SecurityException se) {
            return Result.fail("Camera permission is missing. Grant extra permissions in Vision.");
        } catch (Throwable t) {
            return Result.fail("Couldn't toggle the flashlight.");
        }
    }

    /**
     * Captures a JPEG photo from the background (front or back camera) and
     * saves it into Pictures/Vision using MediaStore. Runs synchronously; call
     * from a worker thread. Needs CAMERA permission and the session's camera
     * foreground-service type.
     */
    public static Result takePhoto(Context ctx, boolean front) {
        if (ctx.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return Result.fail("Camera permission is missing. Open Vision and tap "
                    + "Grant Contacts / SMS / Call / Camera, then try again.");
        }
        CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) return Result.fail("Camera service is unavailable.");

        String cameraId = null;
        CameraCharacteristics chars = null;
        try {
            int want = front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
            String[] ids = cm.getCameraIdList();
            for (String id : ids) {
                CameraCharacteristics c = cm.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == want) {
                    cameraId = id;
                    chars = c;
                    break;
                }
            }
            if (cameraId == null && ids.length > 0) {
                cameraId = ids[0];
                chars = cm.getCameraCharacteristics(cameraId);
            }
        } catch (Throwable t) {
            return Result.fail("Couldn't access the camera on this phone.");
        }
        if (cameraId == null || chars == null) return Result.fail("No camera was found on this phone.");

        Size size = chooseJpegSize(chars);
        if (size == null) return Result.fail("The camera has no usable photo size.");

        HandlerThread ht = new HandlerThread("VisionCamera");
        ht.start();
        Handler cameraHandler = new Handler(ht.getLooper());
        ImageReader reader = null;
        CameraDevice device = null;
        CameraCaptureSession session = null;
        try {
            reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.JPEG, 2);
            final CountDownLatch captureLatch = new CountDownLatch(1);
            final AtomicReference<byte[]> jpegRef = new AtomicReference<>();
            final AtomicReference<String> captureErr = new AtomicReference<>("");
            reader.setOnImageAvailableListener(r -> {
                Image img = null;
                try {
                    img = r.acquireLatestImage();
                    if (img != null && img.getPlanes() != null && img.getPlanes().length > 0) {
                        ByteBuffer buf = img.getPlanes()[0].getBuffer();
                        byte[] bytes = new byte[buf.remaining()];
                        buf.get(bytes);
                        jpegRef.set(bytes);
                    }
                } catch (Throwable t) {
                    captureErr.set("camera read failed");
                } finally {
                    if (img != null) {
                        try { img.close(); } catch (Throwable ignored) {}
                    }
                    captureLatch.countDown();
                }
            }, cameraHandler);

            final CountDownLatch openLatch = new CountDownLatch(1);
            final AtomicReference<CameraDevice> deviceRef = new AtomicReference<>();
            final AtomicReference<String> openErr = new AtomicReference<>("");
            try {
                cm.openCamera(cameraId, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice camera) {
                        deviceRef.set(camera);
                        openLatch.countDown();
                    }

                    @Override public void onDisconnected(CameraDevice camera) {
                        try { camera.close(); } catch (Throwable ignored) {}
                        openErr.set("camera disconnected");
                        openLatch.countDown();
                    }

                    @Override public void onError(CameraDevice camera, int error) {
                        try { camera.close(); } catch (Throwable ignored) {}
                        openErr.set("camera error " + error);
                        openLatch.countDown();
                    }
                }, cameraHandler);
            } catch (SecurityException se) {
                return Result.fail("Camera permission is missing. Open Vision and grant Camera.");
            }
            if (!openLatch.await(6, TimeUnit.SECONDS)) {
                return Result.fail("The camera took too long to open.");
            }
            device = deviceRef.get();
            if (device == null) {
                String e = openErr.get();
                return Result.fail("Couldn't open the camera" + (e.isEmpty() ? "." : ": " + e + "."));
            }

            final CountDownLatch sessionLatch = new CountDownLatch(1);
            final AtomicReference<CameraCaptureSession> sessionRef = new AtomicReference<>();
            final AtomicReference<String> sessionErr = new AtomicReference<>("");
            final Surface surface = reader.getSurface();
            device.createCaptureSession(Collections.singletonList(surface),
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            sessionRef.set(s);
                            sessionLatch.countDown();
                        }

                        @Override public void onConfigureFailed(CameraCaptureSession s) {
                            sessionErr.set("camera session failed");
                            sessionLatch.countDown();
                        }
                    }, cameraHandler);
            if (!sessionLatch.await(6, TimeUnit.SECONDS)) {
                return Result.fail("The camera took too long to configure.");
            }
            session = sessionRef.get();
            if (session == null) {
                String e = sessionErr.get();
                return Result.fail("Couldn't start the camera" + (e.isEmpty() ? "." : ": " + e + "."));
            }

            CaptureRequest.Builder req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            req.addTarget(surface);
            req.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            try {
                req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            } catch (Throwable ignored) {}
            Integer sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            req.set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation == null ? 0 : sensorOrientation);
            // Give auto-exposure a moment to settle while the camera is open in the background.
            try { Thread.sleep(550L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            session.capture(req.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r,
                                                       android.hardware.camera2.CaptureFailure failure) {
                    captureErr.set("capture failed");
                    captureLatch.countDown();
                }
            }, cameraHandler);

            if (!captureLatch.await(10, TimeUnit.SECONDS)) {
                return Result.fail("The photo capture timed out. Try again.");
            }
            byte[] jpeg = jpegRef.get();
            if (jpeg == null || jpeg.length < 1000) {
                String e = captureErr.get();
                return Result.fail("Couldn't capture a photo" + (e.isEmpty() ? "." : ": " + e + "."));
            }
            String saved = savePhotoToPictures(ctx, jpeg);
            if (saved == null) return Result.fail("Photo captured, but saving it failed.");
            return Result.ok((front ? "Selfie" : "Photo") + " captured and saved in Pictures/Vision.");
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            return Result.fail("Couldn't take a photo: " + msg);
        } finally {
            if (session != null) {
                try { session.close(); } catch (Throwable ignored) {}
            }
            if (device != null) {
                try { device.close(); } catch (Throwable ignored) {}
            }
            if (reader != null) {
                try { reader.close(); } catch (Throwable ignored) {}
            }
            try { ht.quitSafely(); } catch (Throwable ignored) {}
        }
    }

    private static Size chooseJpegSize(CameraCharacteristics chars) {
        try {
            StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) return null;
            Size[] sizes = map.getOutputSizes(ImageFormat.JPEG);
            if (sizes == null || sizes.length == 0) return null;
            Size best = null;
            long bestArea = -1L;
            Size smallest = null;
            long smallestArea = Long.MAX_VALUE;
            for (Size s : sizes) {
                if (s == null) continue;
                long area = (long) s.getWidth() * s.getHeight();
                if (area < smallestArea) {
                    smallestArea = area;
                    smallest = s;
                }
                // Good quality yet light enough to capture/save quickly in the background.
                if (area <= 2_600_000L && area > bestArea) {
                    bestArea = area;
                    best = s;
                }
            }
            return best != null ? best : smallest;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String savePhotoToPictures(Context ctx, byte[] jpeg) {
        String name = "Vision_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".jpg";
        if (Build.VERSION.SDK_INT >= 29) {
            Uri uri = null;
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                values.put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/Vision");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
                uri = ctx.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) return null;
                try (OutputStream out = ctx.getContentResolver().openOutputStream(uri)) {
                    if (out == null) return null;
                    out.write(jpeg);
                    out.flush();
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Images.Media.IS_PENDING, 0);
                ctx.getContentResolver().update(uri, done, null, null);
                return name;
            } catch (Throwable t) {
                if (uri != null) {
                    try { ctx.getContentResolver().delete(uri, null, null); } catch (Throwable ignored) {}
                }
                return null;
            }
        }
        try {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_PICTURES), "Vision");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File file = new File(dir, name);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(jpeg);
            }
            MediaScannerConnection.scanFile(ctx.getApplicationContext(),
                    new String[]{file.getAbsolutePath()}, new String[]{"image/jpeg"}, null);
            return file.getAbsolutePath();
        } catch (Throwable t) {
            return null;
        }
    }

    public static Result mediaKey(Context ctx, int keyCode) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return Result.fail("Audio service is unavailable.");
            am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
            am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, keyCode));
            return Result.ok("Media command sent.");
        } catch (Throwable t) {
            return Result.fail("Couldn't send the media key.");
        }
    }

    public static Result batteryStatus(Context ctx) {
        try {
            Intent battery = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (battery == null) return Result.fail("Battery status is unavailable.");
            int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int pct = scale > 0 ? Math.round(level * 100f / scale) : level;
            int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
            return Result.ok("Battery is " + pct + " percent" + (charging ? " and charging." : "."));
        } catch (Throwable t) {
            return Result.fail("Couldn't read the battery.");
        }
    }

    // ---------------------------------------------------------------------
    // Calls / SMS
    // ---------------------------------------------------------------------

    public static boolean isPhoneNumber(String s) {
        if (s == null) return false;
        String t = s.trim().replaceAll("[\\s()-]", "");
        return t.matches("\\+?\\d{6,15}");
    }

    public static Contact lookupContact(Context ctx, String name) {
        if (name == null || name.trim().isEmpty()) return null;
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
        Cursor c = null;
        try {
            String q = name.trim();
            c = ctx.getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{
                            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                            ContactsContract.CommonDataKinds.Phone.NUMBER
                    },
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?",
                    new String[]{"%" + q + "%"},
                    null);
            if (c == null) return null;
            Contact best = null;
            int bestScore = 0;
            int n = 0;
            while (c.moveToNext() && n < 40) {
                n++;
                String dn = c.getString(0);
                String num = c.getString(1);
                if (dn == null || num == null) continue;
                String l = dn.toLowerCase(Locale.ROOT);
                String ql = q.toLowerCase(Locale.ROOT);
                int score = l.equals(ql) ? 100 : (l.startsWith(ql) ? 80 : 60);
                if (score > bestScore) {
                    bestScore = score;
                    best = new Contact(dn, num);
                }
            }
            return best;
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) {
                try { c.close(); } catch (Throwable ignored) {}
            }
        }
    }

    public static Contact resolveRecipient(Context ctx, String nameOrNumber) {
        if (nameOrNumber == null) return null;
        String s = nameOrNumber.trim();
        if (isPhoneNumber(s)) return new Contact(s, s);
        return lookupContact(ctx, s);
    }

    public static Result placeCall(Context ctx, String number) {
        if (number == null || number.trim().isEmpty()) return Result.fail("No number to call.");
        try {
            Intent i = new Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(number.trim())));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return Result.ok("Calling " + number + ".");
        } catch (SecurityException se) {
            try {
                Intent i = new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number.trim())));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return Result.ok("Call permission is missing, so I opened the dialer with " + number + ".");
            } catch (Throwable t) {
                return Result.fail("Couldn't start the call.");
            }
        } catch (Throwable t) {
            return Result.fail("Couldn't start the call.");
        }
    }

    public static Result sendSms(Context ctx, String number, String text) {
        if (number == null || number.trim().isEmpty()) return Result.fail("No recipient for the message.");
        try {
            SmsManager sms = SmsManager.getDefault();
            ArrayList<String> parts = sms.divideMessage(text);
            if (parts.size() > 1) {
                sms.sendMultipartTextMessage(number, null, parts, null, null);
            } else {
                PendingIntent sent = PendingIntent.getBroadcast(ctx, 0,
                        new Intent("com.devilmihir.vision.SMS_SENT"),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                sms.sendTextMessage(number, null, text, sent, null);
            }
            return Result.ok("Message sent to " + number + ".");
        } catch (SecurityException se) {
            return Result.fail("SMS permission is missing. Grant extra permissions in Vision.");
        } catch (Throwable t) {
            return Result.fail("Couldn't send the message.");
        }
    }

    // ---------------------------------------------------------------------
    // Power / lock (via Accessibility)
    // ---------------------------------------------------------------------

    public static Result lockScreen() {
        VisionAccessibilityService a = VisionAccessibilityService.getInstance();
        if (a == null) return Result.fail("Accessibility is off. Enable Vision's Accessibility service first.");
        if (Build.VERSION.SDK_INT < 28) return Result.fail("Locking the screen needs Android 9 or newer.");
        boolean ok = a.globalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN);
        return ok ? Result.ok("Locking the screen.") : Result.fail("Couldn't lock the screen.");
    }

    public static Result powerMenu(boolean restart) {
        VisionAccessibilityService a = VisionAccessibilityService.getInstance();
        if (a == null) return Result.fail("Accessibility is off. Enable Vision's Accessibility service first.");
        boolean ok = a.globalAction(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG);
        if (!ok) return Result.fail("Couldn't open the power menu.");
        MAIN.postDelayed(() -> {
            VisionAccessibilityService b = VisionAccessibilityService.getInstance();
            if (b == null) return;
            if (restart) {
                b.clickAnyText("restart", "reboot");
                MAIN.postDelayed(() -> {
                    VisionAccessibilityService c = VisionAccessibilityService.getInstance();
                    if (c != null) c.clickAnyText("restart", "reboot", "ok");
                }, 900);
            } else {
                b.clickAnyText("power off", "shut down", "switch off");
                MAIN.postDelayed(() -> {
                    VisionAccessibilityService c = VisionAccessibilityService.getInstance();
                    if (c != null) c.clickAnyText("power off", "shut down", "ok");
                }, 900);
            }
        }, 1200);
        return Result.ok(restart ? "Opening the restart menu." : "Opening the power menu.");
    }

    // ---------------------------------------------------------------------
    // Saved mobile PIN unlock & one-time secret typing
    // ---------------------------------------------------------------------

    /** Enters the Keystore-encrypted phone PIN on the lock screen. PIN is never spoken or logged. */
    public static Result unlockWithSavedPin(Context ctx) {
        VisionAccessibilityService a = VisionAccessibilityService.getInstance();
        if (a == null) {
            return Result.fail("Accessibility is off. Enable Vision's Accessibility service first.");
        }
        String pin = SecretStore.getPin(ctx);
        if (pin == null || pin.isEmpty()) {
            return Result.fail("No mobile PIN is saved. Add it in Vision settings.");
        }
        int r;
        try {
            r = a.enterKeyguardPin(pin);
        } finally {
            pin = null;
        }
        if (r == 0) return Result.ok("Unlocked.");
        if (r == 1) return Result.fail("PIN entered, but the phone stayed locked. "
                + "Check the saved PIN in Vision settings, or unlock manually.");
        return Result.fail("I couldn't find the PIN keypad on the lock screen. "
                + "Try again with the screen on, or check Accessibility.");
    }

    /**
     * Types a one-time OTP/password into the focused field. The value is never
     * stored, logged, spoken, or sent to any brain; it is dropped right after typing.
     */
    public static Result typeSecretOnce(Context ctx, String label, String secret) {
        if (secret == null || secret.trim().isEmpty()) {
            return Result.fail("Say the " + (label == null ? "secret" : label)
                    + " together with the command, for example: type otp 123456.");
        }
        VisionAccessibilityService a = VisionAccessibilityService.getInstance();
        if (a == null) {
            return Result.fail("Accessibility is off. Enable Vision's Accessibility service first.");
        }
        boolean ok = a.setSecretOnFocused(secret);
        secret = null;
        if (ok) {
            return Result.ok("Typed it once. I did not save or remember it.");
        }
        return Result.fail("I couldn't find a text field. Tap the field first, then ask again. I did not save it.");
    }

    // ---------------------------------------------------------------------
    // Files
    // ---------------------------------------------------------------------

    public static boolean hasFileAccess(Context ctx) {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        return ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static final Map<String, String> DIR_CANON = new HashMap<>();
    static {
        DIR_CANON.put("download", "Download");
        DIR_CANON.put("downloads", "Download");
        DIR_CANON.put("document", "Documents");
        DIR_CANON.put("documents", "Documents");
        DIR_CANON.put("dcim", "DCIM");
        DIR_CANON.put("picture", "Pictures");
        DIR_CANON.put("pictures", "Pictures");
        DIR_CANON.put("photo", "Pictures");
        DIR_CANON.put("photos", "Pictures");
        DIR_CANON.put("music", "Music");
        DIR_CANON.put("movie", "Movies");
        DIR_CANON.put("movies", "Movies");
        DIR_CANON.put("video", "Movies");
        DIR_CANON.put("videos", "Movies");
        DIR_CANON.put("alarm", "Alarms");
        DIR_CANON.put("alarms", "Alarms");
        DIR_CANON.put("ringtone", "Ringtones");
        DIR_CANON.put("ringtones", "Ringtones");
        DIR_CANON.put("podcast", "Podcasts");
        DIR_CANON.put("podcasts", "Podcasts");
        DIR_CANON.put("notification", "Notifications");
        DIR_CANON.put("notifications", "Notifications");
        DIR_CANON.put("audiobook", "Audiobooks");
        DIR_CANON.put("audiobooks", "Audiobooks");
    }

    /**
     * Turns speech-recognised paths like "sdcard download notes dot txt" or
     * "download/my notes dot txt" into a File. Spaces inside a filename are
     * converted to underscores.
     */
    public static File resolveSpokenPath(String raw) {
        String s = raw == null ? "" : raw.trim();
        s = s.replaceAll("^[\"']|[\"']$", "");
        s = s.replaceAll("(?i)\\s+dot\\s+", ".");
        s = s.replaceAll("(?i)\\s+slash\\s+", "/");
        s = s.replaceAll("(?i)\\s+underscore\\s+", "_");
        s = s.replaceAll("(?i)^slash\\s+", "/");
        s = s.replaceAll("(?i)\\s+", " ").trim();
        // "/sdcard" if spoken as "sdcard ..." or "sdcard slash ..."
        s = s.replaceAll("(?i)^/?sdcard/?\\s*", "");
        s = s.replaceAll("^/+", "");
        // common top-level folder shorthand: "download notes.txt"
        String[] parts = s.split("\\s+", 2);
        if (parts.length == 2) {
            String canon = DIR_CANON.get(parts[0].toLowerCase(Locale.ROOT));
            if (canon != null) {
                String rest = parts[1].replaceAll("(?i)^folder\\s+", "").trim();
                rest = rest.replace(' ', '_');
                return new File("/sdcard/" + canon + "/" + rest);
            }
        }
        // A path with slashes: keep structure, turn spaces in the final component into underscores.
        if (s.contains("/")) {
            String cleaned = s.replaceAll("\\s+", "_");
            return new File("/sdcard/" + cleaned);
        }
        String name = s.replace(' ', '_');
        if (name.isEmpty()) name = "vision_note.txt";
        return new File("/sdcard/" + name);
    }

    private static boolean isProtectedPath(File f) {
        try {
            String p = f.getCanonicalPath();
            return p.equals("/") || p.equals("/system") || p.equals("/data") || p.equals("/sdcard")
                    || p.equals("/storage") || p.equals("/storage/emulated")
                    || p.equals("/storage/emulated/0") || p.equals("/proc") || p.equals("/sys")
                    || p.equals("/sdcard/Android") || p.equals("/sdcard/Android/data");
        } catch (Throwable t) {
            return true;
        }
    }

    private static boolean needsSharedStorage(File f) {
        String p = f.getAbsolutePath();
        return p.startsWith("/sdcard") || p.startsWith("/storage") || p.startsWith("/mnt");
    }

    private static String filePermissionMessage() {
        return "File permission is missing. Open Vision and tap Grant All Files Access.";
    }

    public static Result readFile(Context ctx, File f) {
        if (needsSharedStorage(f) && !hasFileAccess(ctx)) return Result.fail(filePermissionMessage());
        if (!f.exists()) return Result.fail("File not found: " + f.getAbsolutePath());
        if (f.isDirectory()) return Result.fail("That is a folder, not a file.");
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] all = new byte[Math.min(in.available() > 0 ? in.available() : 65536, 65536)];
            int n = in.read(all);
            if (n < 0) n = 0;
            String text = new String(all, 0, n, StandardCharsets.UTF_8);
            if (text.length() > 1500) {
                return Result.ok("File " + f.getName() + " says: " + text.substring(0, 1500)
                        + " ... and more.");
            }
            return Result.ok("File " + f.getName() + " says: " + (text.isEmpty() ? "(empty)" : text));
        } catch (Throwable t) {
            return Result.fail("Couldn't read " + f.getAbsolutePath() + ".");
        }
    }

    public static Result writeFile(Context ctx, File f, String content, boolean append) {
        if (needsSharedStorage(f) && !hasFileAccess(ctx)) return Result.fail(filePermissionMessage());
        try {
            File parent = f.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                return Result.fail("Couldn't create folder " + parent.getAbsolutePath() + ".");
            }
            try (FileOutputStream out = new FileOutputStream(f, append)) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
            }
            return Result.ok((append ? "Appended to " : "Saved ") + f.getName() + " at "
                    + f.getAbsolutePath() + ".");
        } catch (Throwable t) {
            return Result.fail("Couldn't write " + f.getAbsolutePath() + ".");
        }
    }

    public static Result editFile(Context ctx, File f, String oldText, String newText) {
        if (needsSharedStorage(f) && !hasFileAccess(ctx)) return Result.fail(filePermissionMessage());
        if (!f.exists() || !f.isFile()) return Result.fail("File not found: " + f.getAbsolutePath());
        try {
            byte[] data = readAllBytes(f);
            String text = new String(data, StandardCharsets.UTF_8);
            if (!text.contains(oldText)) {
                return Result.fail("I couldn't find that text in " + f.getName() + ".");
            }
            String updated = text.replace(oldText, newText);
            try (FileOutputStream out = new FileOutputStream(f, false)) {
                out.write(updated.getBytes(StandardCharsets.UTF_8));
            }
            return Result.ok("Edited " + f.getName() + ".");
        } catch (Throwable t) {
            return Result.fail("Couldn't edit " + f.getAbsolutePath() + ".");
        }
    }

    public static Result deleteFile(Context ctx, File f) {
        if (needsSharedStorage(f) && !hasFileAccess(ctx)) return Result.fail(filePermissionMessage());
        if (!f.exists()) return Result.fail("Not found: " + f.getAbsolutePath());
        if (isProtectedPath(f)) return Result.fail("I won't delete a protected folder.");
        boolean ok = deleteRecursive(f);
        return ok ? Result.ok("Deleted " + f.getAbsolutePath() + ".") : Result.fail("Couldn't delete " + f.getAbsolutePath() + ".");
    }

    public static Result listDir(Context ctx, File dir) {
        if (needsSharedStorage(dir) && !hasFileAccess(ctx)) return Result.fail(filePermissionMessage());
        if (!dir.exists()) return Result.fail("Folder not found: " + dir.getAbsolutePath());
        if (!dir.isDirectory()) return Result.fail("That is not a folder.");
        File[] files = dir.listFiles();
        if (files == null) return Result.fail("Couldn't list " + dir.getAbsolutePath() + ".");
        if (files.length == 0) return Result.ok("Folder " + dir.getName() + " is empty.");
        List<String> names = new ArrayList<>();
        for (File f : files) names.add(f.getName() + (f.isDirectory() ? "/" : ""));
        Collections.sort(names);
        int shown = Math.min(names.size(), 25);
        StringBuilder sb = new StringBuilder();
        sb.append(dir.getName()).append(" has ").append(files.length).append(" items: ");
        for (int i = 0; i < shown; i++) {
            if (i > 0) sb.append(", ");
            sb.append(names.get(i));
        }
        if (names.size() > shown) sb.append(", and more");
        return Result.ok(sb.toString());
    }

    public static Result makeDir(Context ctx, File dir) {
        if (needsSharedStorage(dir) && !hasFileAccess(ctx)) return Result.fail(filePermissionMessage());
        if (dir.exists()) return Result.ok("Folder already exists: " + dir.getAbsolutePath() + ".");
        return dir.mkdirs() ? Result.ok("Created folder " + dir.getAbsolutePath() + ".")
                : Result.fail("Couldn't create folder " + dir.getAbsolutePath() + ".");
    }

    public static Result copyFile(Context ctx, File src, File dst) {
        if ((needsSharedStorage(src) || needsSharedStorage(dst)) && !hasFileAccess(ctx)) {
            return Result.fail(filePermissionMessage());
        }
        if (!src.exists() || !src.isFile()) return Result.fail("Source file not found: " + src.getAbsolutePath());
        try {
            File parent = dst.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (FileInputStream in = new FileInputStream(src);
                 FileOutputStream out = new FileOutputStream(dst, false)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            return Result.ok("Copied to " + dst.getAbsolutePath() + ".");
        } catch (Throwable t) {
            return Result.fail("Couldn't copy the file.");
        }
    }

    public static Result moveFile(Context ctx, File src, File dst) {
        if ((needsSharedStorage(src) || needsSharedStorage(dst)) && !hasFileAccess(ctx)) {
            return Result.fail(filePermissionMessage());
        }
        if (!src.exists()) return Result.fail("Source not found: " + src.getAbsolutePath());
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        if (src.renameTo(dst)) return Result.ok("Moved to " + dst.getAbsolutePath() + ".");
        Result copy = copyFile(ctx, src, dst);
        if (!copy.ok) return Result.fail("Couldn't move the file.");
        deleteRecursive(src);
        return Result.ok("Moved to " + dst.getAbsolutePath() + ".");
    }

    private static byte[] readAllBytes(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 2 * 1024 * 1024)];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n <= 0) break;
                off += n;
            }
            if (off == buf.length) return buf;
            byte[] out = new byte[off];
            System.arraycopy(buf, 0, out, 0, off);
            return out;
        }
    }

    private static boolean deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    if (!deleteRecursive(k)) return false;
                }
            }
        }
        return f.delete();
    }
}
