package com.devilmihir.vision;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioRecord;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The 24-hour listening session.
 *
 * Pipeline: AudioRecord 16 kHz -> ring buffer (for voiceprint) -> 2:1 downsample
 * to 8 kHz -> Vosk Indian-English recognizer (8 kHz model).
 *
 * State machine: sleeping -> "Vision" + enrolled speaker -> awake ->
 * commands (each speaker-verified) -> 10 s without verified user voice -> sleeping.
 * Delayed/waiting tasks (up to 24 h) run through the persisted TaskScheduler
 * even while Vision is asleep. Session stops at 24 h, on "stop vision", from
 * the notification, or in-app Stop.
 */
public class VisionService extends Service implements VisionHost {
    private static final String TAG = "VisionService";
    public static final String ACTION_START = "com.devilmihir.vision.action.START";
    public static final String ACTION_STOP = "com.devilmihir.vision.action.STOP";

    private static final String CHANNEL_ID = "vision_session";
    private static final int NOTIF_ID = 1001;
    public static final long SESSION_MAX_MS = 24L * 60L * 60L * 1000L;
    private static final long SLEEP_TIMEOUT_MS = 10_000L;
    private static final int WAKE_TAIL_SAMPLES = AudioUtil.SAMPLE_RATE * 5 / 2;  // 2.5 s
    private static final int FINAL_TAIL_SAMPLES = AudioUtil.SAMPLE_RATE * 4;     // 4 s
    private static final int RING_SECONDS = 8;
    private static final int CHUNK = 1600; // 0.1 s at 16 kHz

    private final short[] ring = new short[AudioUtil.SAMPLE_RATE * RING_SECONDS];
    private int ringPos = 0;
    private int ringFilled = 0;

    private Handler mainHandler;
    private Prefs prefs;
    private SpeechOutput speech;
    private CommandProcessor processor;
    private TaskScheduler scheduler;
    private PowerManager.WakeLock wakeLock;
    private ExecutorService commandExecutor;
    private final AtomicInteger pendingOps = new AtomicInteger(0);

    private volatile boolean running = false;
    private volatile boolean stopping = false;
    private volatile boolean awake = false;
    private volatile boolean processing = false;
    private volatile boolean sessionStarted = false;
    private volatile long sessionStartMs = 0L;      // wall clock, for display
    private volatile long sessionStartMono = 0L;    // monotonic, for the 24 h cap
    private volatile long lastUserVoiceMs = 0L;
    private long lastWakeAttemptMs = 0L;            // audio thread only

    private Thread audioThread;
    private volatile AudioRecord audioRecord;
    private volatile Model model;
    private volatile Recognizer recognizer;
    private final AtomicBoolean commandQueued = new AtomicBoolean(false);

    // ---------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = new Prefs(this);
        mainHandler = new Handler(Looper.getMainLooper());
        speech = new SpeechOutput(this);
        scheduler = new TaskScheduler(this);
        processor = new CommandProcessor(this, prefs, this, speech);
        commandExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "VisionCommand");
            t.setDaemon(true);
            return t;
        });
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopByUser("Stopping Vision.");
            return START_NOT_STICKY;
        }
        if (!sessionStarted) {
            startSession();
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void startSession() {
        sessionStarted = true;

        // Must call startForeground promptly after startForegroundService().
        startForegroundCompat(buildNotification("Vision is starting",
                "Loading the offline voice engine..."));

        if (!prefs.isEnrolled()) {
            failSession("No voice enrollment found. Open Vision and enroll your voice first.");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            failSession("Microphone permission is missing. Open Vision and grant Microphone.");
            return;
        }

        running = true;
        stopping = false;
        awake = false;
        processing = false;
        commandQueued.set(false);
        sessionStartMs = System.currentTimeMillis();
        sessionStartMono = SystemClock.elapsedRealtime();
        lastUserVoiceMs = sessionStartMono;
        prefs.setSessionStart(sessionStartMs);
        prefs.setRunning(true);
        prefs.setSleeping(true);
        prefs.setModelReady(false);
        prefs.setLastError("");
        acquireWakeLock();
        scheduler.start(this::onScheduledTaskDue);
        updateNotification();

        audioThread = new Thread(this::audioLoop, "VisionAudio");
        audioThread.start();
    }

    @Override
    public void onDestroy() {
        running = false;
        try { if (scheduler != null) scheduler.stop(false); } catch (Throwable ignored) {}
        if (audioThread != null) {
            try { audioThread.interrupt(); } catch (Throwable ignored) {}
            try { audioThread.join(1300); } catch (Throwable ignored) {}
        }
        try {
            AudioRecord r = audioRecord;
            if (r != null) r.release();
        } catch (Throwable ignored) {}
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {}
        try {
            if (commandExecutor != null) commandExecutor.shutdownNow();
        } catch (Throwable ignored) {}
        try {
            if (speech != null) speech.shutdown();
        } catch (Throwable ignored) {}
        try {
            prefs.setRunning(false);
            prefs.setSleeping(true);
            prefs.setSessionStart(0L);
        } catch (Throwable ignored) {}
        try { stopForeground(true); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Vision:session");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(SESSION_MAX_MS + 5 * 60 * 1000L);
        } catch (Throwable ignored) {}
    }

    // ---------------------------------------------------------------------
    // Notification
    // ---------------------------------------------------------------------

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Vision session",
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Shows Vision's 24-hour listening session");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String title, String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stop = new Intent(this, VisionService.class).setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_vision)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Vision", stopIntent);
        return b.build();
    }

    private void startForegroundCompat(Notification n) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                int types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                // Camera type lets Vision take a requested photo while the app is in the background.
                if (Build.VERSION.SDK_INT >= 30
                        && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
                }
                startForeground(NOTIF_ID, n, types);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable t) {
            Log.e(TAG, "startForeground failed", t);
        }
    }

    private void updateNotification() {
        try {
            if (!sessionStarted) return;
            String title = awake ? "Vision is awake — listening"
                    : "Vision is sleeping — say \"Vision\"";
            long elapsed = Math.max(0L, System.currentTimeMillis() - sessionStartMs);
            long left = Math.max(0L, SESSION_MAX_MS - elapsed);
            long totalMin = left / 60000L;
            String time = String.format(Locale.US, "%dh %02dm", totalMin / 60, totalMin % 60);
            String text = "Time left: " + time + " (24h max) • Enrolled speaker only";
            int scheduled = scheduler == null ? 0 : scheduler.count();
            if (scheduled > 0) text += " • " + scheduled + " scheduled";
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(title, text));
        } catch (Throwable ignored) {}
    }

    // ---------------------------------------------------------------------
    // Audio pipeline
    // ---------------------------------------------------------------------

    private void audioLoop() {
        AudioRecord rec = null;
        Model localModel = null;
        Recognizer localRecognizer = null;
        try {
            String modelPath = VoskModelManager.ensureModel(this);
            if (!running) return;
            localModel = new Model(modelPath);
            // The bundled Indian-English model is an 8 kHz model.
            localRecognizer = new Recognizer(localModel, 8000.0f);
            if (!running) return;

            rec = AudioUtil.createRecorder();
            if (rec == null) throw new IOException("Microphone is not available");
            rec.startRecording();
            if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IOException("Microphone could not start");
            }
            audioRecord = rec;
            model = localModel;
            recognizer = localRecognizer;
            prefs.setModelReady(true);
            prefs.setLastError("");
            updateNotification();

            short[] buf = new short[CHUNK];
            boolean suppressedPrev = false;
            long lastPartialCheck = 0L;
            long lastAwakeVoiceCheck = 0L;
            int readErrors = 0;

            while (running) {
                int n = rec.read(buf, 0, CHUNK);
                long nowMono = SystemClock.elapsedRealtime();

                // 24-hour hard cap.
                if (nowMono - sessionStartMono >= SESSION_MAX_MS) {
                    mainHandler.post(this::stopByTimeLimit);
                    break;
                }

                if (n < 0) {
                    readErrors++;
                    if (readErrors > 25) throw new IOException("Microphone read failed (" + n + ")");
                    try { Thread.sleep(50); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    continue;
                }
                readErrors = 0;
                if (n == 0) continue;

                boolean suppress = processing || stopping || speech.isSpeaking();
                if (suppress) {
                    suppressedPrev = true;
                } else {
                    if (suppressedPrev) {
                        // Fresh start after TTS / command execution: clear stale audio.
                        suppressedPrev = false;
                        try { localRecognizer.reset(); } catch (Throwable ignored) {}
                        clearRing();
                        lastUserVoiceMs = nowMono;
                        lastPartialCheck = 0L;
                        lastAwakeVoiceCheck = 0L;
                    }
                    ringAppend(buf, n);
                    short[] ds = AudioUtil.downsample2(buf, n);
                    boolean end = localRecognizer.acceptWaveForm(ds, ds.length);
                    if (end) {
                        String text = parseField(localRecognizer.getResult(), "text");
                        handleFinal(text, nowMono);
                    } else if (nowMono - lastPartialCheck >= 250L) {
                        lastPartialCheck = nowMono;
                        String partial = parseField(localRecognizer.getPartialResult(), "partial");
                        if (!awake) {
                            handlePartial(partial, nowMono);
                        } else if (!partial.isEmpty() && nowMono - lastAwakeVoiceCheck >= 500L) {
                            // User is mid-sentence: verified partial speech keeps the 10s sleep timer alive.
                            lastAwakeVoiceCheck = nowMono;
                            float sim = verifySpeaker(WAKE_TAIL_SAMPLES);
                            if (sim >= 0 && sim >= prefs.getThreshold()) {
                                lastUserVoiceMs = nowMono;
                                prefs.setLastHeard(System.currentTimeMillis());
                            }
                        }
                    }
                }

                // Sleep mode after 10 s with no verified enrolled-user voice while awake.
                if (running && awake && !processing && !speech.isSpeaking() && !stopping) {
                    if (nowMono - lastUserVoiceMs >= SLEEP_TIMEOUT_MS) {
                        goToSleepInternal(true);
                    }
                }
            }
        } catch (Throwable t) {
            if (running && !stopping) {
                Log.e(TAG, "Audio loop error", t);
                String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                failSession("Voice engine error: " + msg);
            }
        } finally {
            running = false;
            try { if (rec != null) rec.stop(); } catch (Throwable ignored) {}
            try { if (rec != null) rec.release(); } catch (Throwable ignored) {}
            try { if (localRecognizer != null) localRecognizer.close(); } catch (Throwable ignored) {}
            try { if (localModel != null) localModel.close(); } catch (Throwable ignored) {}
            if (audioRecord == rec) audioRecord = null;
            if (recognizer == localRecognizer) recognizer = null;
            if (model == localModel) model = null;
        }
    }

    private static String parseField(String json, String key) {
        if (json == null) return "";
        try {
            return new JSONObject(json).optString(key, "").trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private void ringAppend(short[] buf, int n) {
        int len = Math.min(n, ring.length);
        int srcStart = n - len;
        for (int i = 0; i < len; i++) {
            ring[ringPos] = buf[srcStart + i];
            ringPos++;
            if (ringPos >= ring.length) ringPos = 0;
            if (ringFilled < ring.length) ringFilled++;
        }
    }

    private void clearRing() {
        ringPos = 0;
        ringFilled = 0;
    }

    /** Returns cosine similarity vs the enrolled voiceprint, or -1 if not enough speech. */
    private float verifySpeaker(int tailSamples) {
        float[] enrolled = VoicePrint.decode(prefs.getVoiceprint());
        if (enrolled == null) return -1f;
        float[] emb = VoicePrint.embedFromRing(ring, ring.length, ringFilled, ringPos, tailSamples);
        if (emb == null) return -1f;
        float sim = VoicePrint.similarity(emb, enrolled);
        prefs.setLastScore(sim);
        return sim;
    }

    // ---------------------------------------------------------------------
    // Wake / sleep / commands (audio thread)
    // ---------------------------------------------------------------------

    private void handlePartial(String partial, long nowMono) {
        if (awake || partial.isEmpty()) return;
        if (!Wake.contains(partial)) return;
        if (nowMono - lastWakeAttemptMs < 1500L) return;
        lastWakeAttemptMs = nowMono;
        float sim = verifySpeaker(WAKE_TAIL_SAMPLES);
        if (sim >= 0 && sim >= prefs.getThreshold()) {
            prefs.setLastHeard(System.currentTimeMillis());
            wakeUp(nowMono);
        }
    }

    private void handleFinal(String text, long nowMono) {
        if (text == null) return;
        String trimmed = text.trim();
        if (trimmed.isEmpty()) return;
        if (Wake.normalize(trimmed).isEmpty()) return;

        if (!awake) {
            if (!Wake.contains(trimmed)) return;
            float sim = verifySpeaker(FINAL_TAIL_SAMPLES);
            if (sim < 0 || sim < prefs.getThreshold()) return;
            prefs.setLastHeard(System.currentTimeMillis());
            wakeUp(nowMono);
            String rest = Wake.remainderAfterWake(trimmed);
            if (rest.isEmpty()) {
                speech.speak("Yes?");
            } else {
                dispatchCommand(rest);
            }
        } else {
            // Already awake: every final utterance must pass the speaker check.
            float sim = verifySpeaker(FINAL_TAIL_SAMPLES);
            if (sim < 0 || sim < prefs.getThreshold()) return;
            prefs.setLastHeard(System.currentTimeMillis());
            lastUserVoiceMs = nowMono;
            String cmd;
            if (Wake.startsWithWake(trimmed)) {
                cmd = Wake.stripLeading(trimmed);
                if (cmd.isEmpty()) {
                    speech.speak("Yes?");
                    return;
                }
            } else {
                cmd = trimmed;
            }
            dispatchCommand(cmd);
        }
    }

    private void wakeUp(long nowMono) {
        awake = true;
        lastUserVoiceMs = nowMono;
        prefs.setSleeping(false);
        updateNotification();
    }

    private void goToSleepInternal(boolean announce) {
        if (!awake) return;
        awake = false;
        processor.clearPending();
        prefs.setSleeping(true);
        updateNotification();
        if (announce) speech.speak("Going to sleep.");
    }

    private void dispatchCommand(String command) {
        if (command == null || command.trim().isEmpty()) return;
        if (!commandQueued.compareAndSet(false, true)) return;
        pendingOps.incrementAndGet();
        processing = true;
        final String cmd = command.trim();
        try {
            commandExecutor.execute(() -> {
                try {
                    processor.process(cmd);
                } catch (Throwable t) {
                    Log.e(TAG, "Command error", t);
                    prefs.setLastError("Command error: "
                            + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
                    speech.speak("Something went wrong with that command.");
                } finally {
                    commandQueued.set(false);
                    processing = pendingOps.decrementAndGet() > 0;
                }
            });
        } catch (Throwable t) {
            commandQueued.set(false);
            processing = pendingOps.decrementAndGet() > 0;
        }
    }

    /** Runs a delayed task (or a reminder) once its due time arrives. */
    private void onScheduledTaskDue(String cmd) {
        if (cmd == null) return;
        final String command = cmd.trim();
        if (command.isEmpty() || stopping) return;
        if (!running) return;
        if (command.startsWith("__remind__:")) {
            String text = command.substring("__remind__:".length()).trim();
            if (!text.isEmpty()) {
                prefs.setLastHeard(System.currentTimeMillis());
                speech.speak("Reminder: " + text);
            }
            return;
        }
        pendingOps.incrementAndGet();
        processing = true;
        try {
            commandExecutor.execute(() -> {
                try {
                    processor.process(command);
                } catch (Throwable t) {
                    Log.e(TAG, "Scheduled command error", t);
                    prefs.setLastError("Scheduled command error: "
                            + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
                } finally {
                    processing = pendingOps.decrementAndGet() > 0;
                    mainHandler.post(this::updateNotification);
                }
            });
        } catch (Throwable t) {
            processing = pendingOps.decrementAndGet() > 0;
        }
    }

    // ---------------------------------------------------------------------
    // Host callbacks (called from command worker) and stopping
    // ---------------------------------------------------------------------

    @Override
    public void requestSleep() {
        mainHandler.post(() -> {
            if (!running) return;
            goToSleepInternal(true);
        });
    }

    @Override
    public void requestStop() {
        mainHandler.post(() -> stopByUser("Stopping Vision. Goodbye."));
    }

    @Override
    public long scheduleTask(String command, long delayMs) {
        if (!running || stopping || scheduler == null) return -1L;
        if (command == null || command.trim().isEmpty()) return -1L;
        long due = scheduler.schedule(command.trim(), delayMs);
        if (due > 0L) mainHandler.post(this::updateNotification);
        return due;
    }

    private void stopByUser(String message) {
        if (stopping) return;
        stopping = true;
        running = false;
        awake = false;
        prefs.setRunning(false);
        prefs.setSleeping(true);
        try { if (scheduler != null) scheduler.stop(true); } catch (Throwable ignored) {}
        processor.clearPending();
        speech.speak(message);
        mainHandler.postDelayed(() -> {
            try { stopForeground(true); } catch (Throwable ignored) {}
            stopSelf();
        }, 2200L);
    }

    private void stopByTimeLimit() {
        if (stopping) return;
        stopping = true;
        running = false;
        awake = false;
        prefs.setRunning(false);
        prefs.setSleeping(true);
        try { if (scheduler != null) scheduler.stop(true); } catch (Throwable ignored) {}
        processor.clearPending();
        speech.speak("Twenty four hours complete. Stopping Vision.");
        mainHandler.postDelayed(() -> {
            try { stopForeground(true); } catch (Throwable ignored) {}
            stopSelf();
        }, 2800L);
    }

    private void failSession(String message) {
        stopping = true;
        running = false;
        awake = false;
        try { if (scheduler != null) scheduler.stop(true); } catch (Throwable ignored) {}
        try {
            prefs.setRunning(false);
            prefs.setSleeping(true);
            prefs.setLastError(message);
        } catch (Throwable ignored) {}
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification("Vision stopped", message));
        } catch (Throwable ignored) {}
        try { speech.speak("Vision stopped. " + message); } catch (Throwable ignored) {}
        mainHandler.postDelayed(() -> {
            try { stopForeground(true); } catch (Throwable ignored) {}
            stopSelf();
        }, 3000L);
    }
}
