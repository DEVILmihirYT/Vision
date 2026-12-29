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
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.ToneGenerator;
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
 * Always-ready Vision listening service.
 *
 * Pipeline: AudioRecord 16 kHz -> ring buffer (for voiceprint) -> 2:1 downsample
 * to 8 kHz -> Vosk Indian-English recognizer (8 kHz model).
 *
 * State machine: sleeping -> "Vision" (not "Hey Vision") + enrolled speaker ->
 * awake -> commands (each speaker-verified) -> 10 s without verified user voice
 * -> sleeping. Runs continuously until stopped via "stop vision", notification
 * Stop, or the Quick Settings tile. Delayed/waiting tasks (built-in max 24 h)
 * run through the persisted TaskScheduler even while Vision is asleep.
 */
public class VisionService extends Service implements VisionHost {
    private static final String TAG = "VisionService";
    public static final String ACTION_START = "com.devilmihir.vision.action.START";
    public static final String ACTION_STOP = "com.devilmihir.vision.action.STOP";
    public static final String ACTION_PAUSE_FOR_ENROLL = "com.devilmihir.vision.action.PAUSE_FOR_ENROLL";
    public static final String ACTION_RELOAD_VOICE = "com.devilmihir.vision.action.RELOAD_VOICE";

    private static final String CHANNEL_ID = "vision_session";
    private static final int NOTIF_ID = 1001;
    private static final long WAKELOCK_CHUNK_MS = 4L * 60L * 60L * 1000L;
    private static final long WAKELOCK_RENEW_MS = 30L * 60L * 1000L;
    private static final long COLAB_CHECK_MS = 3L * 60L * 1000L;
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
    private OrbOverlay orb;
    private volatile long orbShownAtMs = 0L;
    private ToneGenerator wakeTone;

    private volatile boolean running = false;
    private volatile boolean stopping = false;
    private volatile boolean awake = false;
    private volatile boolean processing = false;
    private volatile boolean sessionStarted = false;
    private volatile long sessionStartMs = 0L;      // wall clock, for diagnostics
    private volatile long sessionStartMono = 0L;
    private volatile long lastUserVoiceMs = 0L;
    private long lastWakeAttemptMs = 0L;            // audio thread only
    private volatile boolean bargeInArmed = false;

    private final Runnable wakeLockRenewer = new Runnable() {
        @Override
        public void run() {
            if (!running || stopping) return;
            acquireWakeLock();
            mainHandler.postDelayed(this, WAKELOCK_RENEW_MS);
        }
    };

    private final Runnable colabChecker = new Runnable() {
        @Override
        public void run() {
            if (!running || stopping) return;
            if (prefs.isLlmEnabled() && !prefs.getDiscoveryUrl().isEmpty()) {
                Thread t = new Thread(() -> {
                    LlmBrain.backgroundHealthCheck(VisionService.this, prefs);
                    mainHandler.post(VisionService.this::updateNotification);
                }, "VisionColabCheck");
                t.setDaemon(true);
                t.start();
            }
            mainHandler.postDelayed(this, COLAB_CHECK_MS);
        }
    };

    private Thread audioThread;
    private volatile AudioRecord audioRecord;
    private volatile Model model;
    private volatile Recognizer recognizer;
    private final AtomicBoolean commandQueued = new AtomicBoolean(false);
    // Barge-in: a few words of verified speech while Vision speaks pause TTS so
    // the user's new sentence is captured cleanly, then the reply resumes.
    private static final long BARGE_MIN_SILENCE_MS = 900L;
    private volatile long bargeVoiceEndMono = 0L;
    private String partialCommand = null;   // audio thread only
    private long partialAtMono = 0L;        // audio thread only
    private long partialChangedMono = 0L;   // audio thread only
    private static final long PARTIAL_LIFETIME_MS = 7000L;
    private long lastSpeechGapStart = 0L;   // audio thread only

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
        orb = OrbOverlay.get(this);
        try {
            processor.setOrbHost(new LlmBrain.OrbHost() {
                @Override public void onBrainThinking() { if (awake) showOrb(OrbOverlay.STATE_THINKING); }
                @Override public void onBrainSpeaking() { orbState(OrbOverlay.STATE_SPEAKING); }
                @Override public void onBrainDone() { orbState(OrbOverlay.STATE_LISTENING); }
                @Override public void onBrainAction() { hideOrbNow(); }
            });
        } catch (Throwable ignored) {}
        // Wake itself only plays a short chime (orb stays hidden). Any spoken
        // answer, question or error while awake brings up the orb in speaking
        // state; pure silent actions never reach this callback.
        speech.setOnSpeechStart(() -> {
            if (awake) showOrb(OrbOverlay.STATE_SPEAKING);
            else orbState(OrbOverlay.STATE_SPEAKING);
        });
        speech.setOnSpeechDone(() -> {
            orbState(OrbOverlay.STATE_LISTENING);
            if (!awake) orb.hide(300L);
        });
        try {
            wakeTone = new ToneGenerator(AudioManager.STREAM_MUSIC, 55);
        } catch (Throwable ignored) {}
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
            prefs.setUserStopped(true);
            stopByUser("Stopping Vision.");
            return START_NOT_STICKY;
        }
        if (ACTION_PAUSE_FOR_ENROLL.equals(action)) {
            stopQuietForEnroll();
            return START_NOT_STICKY;
        }
        if (ACTION_RELOAD_VOICE.equals(action)) {
            if (speech != null) speech.reloadVoicesFromPrefs();
            updateNotification();
            return sessionStarted ? START_STICKY : START_NOT_STICKY;
        }
        if (intent == null && prefs.isUserStopped()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        prefs.setUserStopped(false);
        if (!sessionStarted) {
            startSession();
        } else {
            updateNotification();
        }
        return START_STICKY;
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
        mainHandler.removeCallbacks(wakeLockRenewer);
        mainHandler.postDelayed(wakeLockRenewer, WAKELOCK_RENEW_MS);
        mainHandler.removeCallbacks(colabChecker);
        mainHandler.postDelayed(colabChecker, 15_000L);
        scheduler.start(this::onScheduledTaskDue);
        updateNotification();
        VisionTileService.requestRefresh(this);

        audioThread = new Thread(this::audioLoop, "VisionAudio");
        audioThread.start();
    }

    @Override
    public void onDestroy() {
        running = false;
        if (mainHandler != null) {
            mainHandler.removeCallbacks(wakeLockRenewer);
            mainHandler.removeCallbacks(colabChecker);
        }
        try { if (scheduler != null) scheduler.stop(false); } catch (Throwable ignored) {}
        try { if (orb != null) orb.hide(0L); } catch (Throwable ignored) {}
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
            if (wakeTone != null) wakeTone.release();
        } catch (Throwable ignored) {}
        wakeTone = null;
        try {
            prefs.setRunning(false);
            prefs.setSleeping(true);
            prefs.setSessionStart(0L);
        } catch (Throwable ignored) {}
        VisionTileService.requestRefresh(this);
        try { stopForeground(true); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Vision:assistant");
                wakeLock.setReferenceCounted(false);
            }
            wakeLock.acquire(WAKELOCK_CHUNK_MS);
        } catch (Throwable ignored) {}
    }

    // ---------------------------------------------------------------------
    // Notification
    // ---------------------------------------------------------------------

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Vision assistant",
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Keeps Vision listening in the background");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String title, String text) {
        Intent open = new Intent(this, MainActivity.class)
                .putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true);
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
                .addAction(android.R.drawable.ic_menu_preferences, "Settings", contentIntent)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent);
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
            StringBuilder text = new StringBuilder("Speaker verified • Female voice (HI/EN)");
            if (prefs.isLlmEnabled() && !prefs.getDiscoveryUrl().isEmpty()) {
                String cs = prefs.getColabState();
                if ("ready".equalsIgnoreCase(cs)) text.append(" • Colab live");
                else if (!prefs.getLlmKey().isEmpty()) text.append(" • Fallback ready");
            }
            int scheduled = scheduler == null ? 0 : scheduler.count();
            if (scheduled > 0) text.append(" • ").append(scheduled).append(" scheduled");
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(title, text.toString()));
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
            boolean needReset = false;      // recognizer holds stale/suppressed audio
            boolean bargeCapture = false;   // barge speech started; TTS is paused and recognizer stays alive
            boolean lastWasBargeWindow = false;
            boolean prevSpeaking = false;
            long lastPartialCheck = 0L;
            long lastAwakeVoiceCheck = 0L;
            int readErrors = 0;

            while (running) {
                int n = rec.read(buf, 0, CHUNK);
                long nowMono = SystemClock.elapsedRealtime();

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

                // Live mic level for the listening orb wave (music-visualizer style).
                if (awake) {
                    double sum = 0.0;
                    for (int i = 0; i < n; i++) {
                        double v = buf[i];
                        sum += v * v;
                    }
                    float rms = (float) Math.sqrt(sum / (double) n);
                    float lvl = (rms - 100f) / 4200f;
                    if (lvl < 0f) lvl = 0f;
                    if (lvl > 1f) lvl = 1f;
                    try { if (orb != null) orb.updateLevel(lvl); } catch (Throwable ignored) {}
                }

                boolean speakingNow = speech.isSpeaking();
                // While a command executes we normally keep Vosk out of the mic,
                // but if TTS is already speaking (streaming brain reply) the barge
                // window must stay open so the user can interrupt mid-answer.
                boolean busy = (processing && !speakingNow) || stopping;

                if (busy) {
                    // Command executing / stopping: keep the mic out of Vosk and
                    // remember to reset before the next real listen window.
                    prevSpeaking = speakingNow;
                    needReset = true;
                    lastWasBargeWindow = false;
                    bargeCapture = false;
                    partialCommand = null;
                    partialAtMono = 0L;
                    partialChangedMono = 0L;
                    lastSpeechGapStart = 0L;
                    lastUserVoiceMs = nowMono;
                    continue;
                }

                boolean bargeWindow = speakingNow || bargeCapture;
                if (bargeWindow) {
                    lastWasBargeWindow = true;
                    // Fresh start when TTS just began after a command: drop stale audio.
                    if (needReset || (speakingNow && !prevSpeaking)) {
                        needReset = false;
                        safeReset(localRecognizer);
                        clearRing();
                        lastUserVoiceMs = nowMono;
                        lastPartialCheck = 0L;
                        lastAwakeVoiceCheck = 0L;
                        partialCommand = null;
                        partialAtMono = 0L;
                        partialChangedMono = 0L;
                        lastSpeechGapStart = 0L;
                    }

                    ringAppend(buf, n);
                    short[] ds = AudioUtil.downsample2(buf, n);
                    boolean end = localRecognizer.acceptWaveForm(ds, ds.length);
                    if (end) {
                        String text = parseField(localRecognizer.getResult(), "text");
                        bargeCapture = false;
                        partialCommand = null;
                        partialAtMono = 0L;
                        partialChangedMono = 0L;
                        lastSpeechGapStart = 0L;
                        handleBargeFinal(text, nowMono);
                        needReset = true;
                    } else if (nowMono - lastPartialCheck >= 250L) {
                        lastPartialCheck = nowMono;
                        String partial = parseField(localRecognizer.getPartialResult(), "partial");
                        if (!partial.isEmpty() && Wake.normalize(partial).length() >= 2) {
                            if (!partial.equals(partialCommand)) {
                                partialCommand = partial;
                                partialChangedMono = nowMono;
                            }
                            partialAtMono = nowMono;
                            boolean paused = trackBargeVoice(nowMono);
                            if (paused) bargeCapture = true;
                        }
                    }

                    // Barge sentence finished with a pause (Vosk sometimes never emits a final).
                    if (bargeCapture && partialCommand != null
                            && nowMono - partialChangedMono >= BARGE_MIN_SILENCE_MS
                            && nowMono - lastUserVoiceMs < 5000L) {
                        String text = partialCommand;
                        bargeCapture = false;
                        partialCommand = null;
                        partialAtMono = 0L;
                        partialChangedMono = 0L;
                        lastSpeechGapStart = 0L;
                        handleBargeFinal(text, nowMono);
                        needReset = true;
                    }
                } else {
                    // Normal listening window. Reset after suppressed audio, after a
                    // finished TTS reply, or when a barge attempt fell back to listening.
                    if (lastWasBargeWindow) {
                        needReset = true;
                        lastWasBargeWindow = false;
                    }
                    if (needReset) {
                        needReset = false;
                        safeReset(localRecognizer);
                        clearRing();
                        lastUserVoiceMs = nowMono;
                        lastPartialCheck = 0L;
                        lastAwakeVoiceCheck = 0L;
                        partialCommand = null;
                        partialAtMono = 0L;
                        partialChangedMono = 0L;
                        lastSpeechGapStart = 0L;
                    }
                    ringAppend(buf, n);
                    short[] ds = AudioUtil.downsample2(buf, n);
                    boolean end = localRecognizer.acceptWaveForm(ds, ds.length);
                    if (end) {
                        String text = parseField(localRecognizer.getResult(), "text");
                        handleFinal(text, nowMono);
                        needReset = true;
                        partialCommand = null;
                        partialAtMono = 0L;
                        partialChangedMono = 0L;
                        lastSpeechGapStart = 0L;
                    } else if (nowMono - lastPartialCheck >= 250L) {
                        lastPartialCheck = nowMono;
                        String partial = parseField(localRecognizer.getPartialResult(), "partial");
                        if (!awake) {
                            handlePartial(partial, nowMono);
                        } else {
                            if (!partial.isEmpty()) {
                                // Keep the newest partial as the growing sentence.
                                if (!partial.equals(partialCommand)) {
                                    partialCommand = partial;
                                    partialChangedMono = nowMono;
                                }
                                partialAtMono = nowMono;
                            }
                            if (!partial.isEmpty() && nowMono - lastAwakeVoiceCheck >= 500L) {
                                lastAwakeVoiceCheck = nowMono;
                                float sim = verifySpeaker(WAKE_TAIL_SAMPLES);
                                if (sim >= 0 && sim >= prefs.getThreshold()) {
                                    lastUserVoiceMs = nowMono;
                                    prefs.setLastHeard(System.currentTimeMillis());
                                }
                            }
                        }
                    }
                    // No-final safety: the partial stopped growing and stayed
                    // unchanged for a while, so treat it as the user's full sentence.
                    if (awake && partialCommand != null
                            && nowMono - partialChangedMono > 1800L
                            && nowMono - lastUserVoiceMs < 9000L) {
                        String text = partialCommand;
                        partialCommand = null;
                        partialAtMono = 0L;
                        partialChangedMono = 0L;
                        lastSpeechGapStart = 0L;
                        safeReset(localRecognizer);
                        handleFinal(text, nowMono);
                        needReset = true;
                    }
                }

                prevSpeaking = speakingNow;

                // Sleep silently after 10 s with no verified enrolled-user voice while awake.
                if (running && awake && !processing && !bargeCapture && !speech.isSpeaking() && !stopping) {
                    if (nowMono - lastUserVoiceMs >= SLEEP_TIMEOUT_MS) {
                        goToSleepInternal(false);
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

    private static void safeReset(Recognizer r) {
        try { if (r != null) r.reset(); } catch (Throwable ignored) {}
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
        if (nowMono - lastWakeAttemptMs < 1200L) return;
        lastWakeAttemptMs = nowMono;
        float sim = verifySpeaker(WAKE_TAIL_SAMPLES);
        // Slightly relaxed gate on the short single wake word ("Vision" vs "Hello" enrollment).
        if (sim >= 0 && sim >= prefs.getThreshold() * 0.90f) {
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
            if (sim < 0 || sim < prefs.getThreshold() * 0.90f) return;
            prefs.setLastHeard(System.currentTimeMillis());
            wakeUp(nowMono);
            String rest = Wake.remainderAfterWake(trimmed);
            if (!rest.isEmpty()) dispatchCommand(rest);
        } else {
            // Already awake: every final utterance must pass the speaker check.
            float sim = verifySpeaker(FINAL_TAIL_SAMPLES);
            if (sim < 0 || sim < prefs.getThreshold()) return;
            prefs.setLastHeard(System.currentTimeMillis());
            lastUserVoiceMs = nowMono;
            String cmd;
            if (Wake.startsWithWake(trimmed)) {
                cmd = Wake.stripLeading(trimmed);
                if (cmd.isEmpty()) return;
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
        VisionTileService.requestRefresh(this);
        // Wake reacts with a tiny chime only: no speech and no orb until the
        // user actually asks something conversational.
        playWakeCue();
    }

    private void playWakeCue() {
        try {
            if (wakeTone == null) wakeTone = new ToneGenerator(AudioManager.STREAM_MUSIC, 55);
            wakeTone.startTone(ToneGenerator.TONE_PROP_BEEP, 90);
        } catch (Throwable ignored) {}
    }

    // ---------------------------------------------------------------------
    // Barge-in (audio thread)
    // ---------------------------------------------------------------------

    /**
     * Detects verified user speech while Vision is speaking and pauses TTS.
     * Returns true when this call paused TTS (barge capture is now active).
     */
    private boolean trackBargeVoice(long nowMono) {
        if (!awake || stopping || !running) return false;
        float sim = verifySpeaker(WAKE_TAIL_SAMPLES);
        if (sim >= 0 && sim >= prefs.getThreshold() * 0.88f) {
            lastUserVoiceMs = nowMono;
            prefs.setLastHeard(System.currentTimeMillis());
            if (!speech.isSpeaking()) return false;
            // Verified interruption: pause TTS and abort any in-flight brain
            // request immediately so the old answer cannot restart.
            speech.pauseForBargeIn();
            orbState(OrbOverlay.STATE_LISTENING);
            try { processor.cancelBrainWork(); } catch (Throwable ignored) {}
            bargeVoiceEndMono = nowMono;
            return true;
        }
        return false;
    }

    /**
     * Handles a final/complete barge-in sentence. Returns true when a command or
     * sleep was dispatched; false when it fell back to plain listening.
     */
    private boolean handleBargeFinal(String text, long nowMono) {
        if (text == null) return false;
        String trimmed = text.trim();
        if (trimmed.isEmpty()) return false;
        float sim = verifySpeaker(FINAL_TAIL_SAMPLES);
        if (sim < 0 || sim < prefs.getThreshold() * 0.88f) return false;
        prefs.setLastHeard(System.currentTimeMillis());
        lastUserVoiceMs = nowMono;
        speech.cancelForBargeIn();
        String cmd = trimmed;
        if (Wake.startsWithWake(trimmed)) {
            cmd = Wake.stripLeading(trimmed);
        }
        if (cmd.isEmpty()) {
            // User interrupted just to get Vision's attention: stay listening.
            showOrb(OrbOverlay.STATE_LISTENING);
            return false;
        }
        if (isSleepIntent(cmd)) {
            requestSleep();
            return true;
        }
        // Orb stays hidden here; conversational commands open it from the
        // processor, while pure actions run silently.
        try { processor.cancelBrainWork(); } catch (Throwable ignored) {}
        dispatchCommandInternal(cmd, true);
        return true;
    }

    private static boolean isSleepIntent(String cmd) {
        String n = Wake.normalize(cmd);
        return n.equals("stop") || n.equals("stop vision") || n.equals("chup ho jao")
                || n.equals("quiet") || n.equals("silence") || n.equals("ruk jao")
                || n.equals("bas karo") || n.equals("band karo") || n.equals("shut up");
    }

    /** Shows the orb in a mode picked from the current foreground app. */
    private void showOrb(int state) {
        try {
            int mode = OrbOverlay.autoMode(this);
            orb.show(mode, state);
            orbShownAtMs = SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {}
    }

    private void hideOrbNow() {
        try {
            orb.hide(0L);
            orbShownAtMs = 0L;
        } catch (Throwable ignored) {}
    }

    private void orbState(int state) {
        try { orb.setState(state); } catch (Throwable ignored) {}
    }

    private void goToSleepInternal(boolean announce) {
        if (!awake) return;
        awake = false;
        processor.clearPending();
        prefs.setSleeping(true);
        updateNotification();
        VisionTileService.requestRefresh(this);
        try { speech.stop(); } catch (Throwable ignored) {}
        try { orb.hide(120L); } catch (Throwable ignored) {}
        orbShownAtMs = 0L;
        // Sleep is silent so Vision never talks or pops the orb just to sleep.
    }

    private void dispatchCommand(String command) {
        dispatchCommandInternal(command, false);
    }

    private void dispatchCommandInternal(String command, boolean force) {
        if (command == null || command.trim().isEmpty()) return;
        if (!force) {
            if (!commandQueued.compareAndSet(false, true)) return;
        } else {
            // Barge-in: the old turn was aborted; queue the new command even if
            // the worker is still unwinding the cancelled request.
            commandQueued.set(true);
        }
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
                speech.beginNewTurn();
                showOrb(OrbOverlay.STATE_SPEAKING);
                speech.speak("Reminder: " + text);
                mainHandler.postDelayed(() -> orbState(OrbOverlay.STATE_LISTENING), 3500L);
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
            goToSleepInternal(false);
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
        mainHandler.removeCallbacks(wakeLockRenewer);
        mainHandler.removeCallbacks(colabChecker);
        prefs.setUserStopped(true);
        prefs.setRunning(false);
        prefs.setSleeping(true);
        try { if (scheduler != null) scheduler.stop(true); } catch (Throwable ignored) {}
        processor.clearPending();
        hideOrbNow();
        VisionTileService.requestRefresh(this);
        speech.beginNewTurn();
        speech.speak(message);
        mainHandler.postDelayed(() -> {
            try { stopForeground(true); } catch (Throwable ignored) {}
            stopSelf();
        }, 2000L);
    }

    private void stopQuietForEnroll() {
        if (stopping) return;
        stopping = true;
        running = false;
        awake = false;
        mainHandler.removeCallbacks(wakeLockRenewer);
        mainHandler.removeCallbacks(colabChecker);
        prefs.setRunning(false);
        prefs.setSleeping(true);
        processor.clearPending();
        hideOrbNow();
        VisionTileService.requestRefresh(this);
        try { stopForeground(true); } catch (Throwable ignored) {}
        stopSelf();
    }

    private void failSession(String message) {
        stopping = true;
        running = false;
        awake = false;
        hideOrbNow();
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
        try { speech.beginNewTurn(); speech.speak("Vision stopped. " + message); } catch (Throwable ignored) {}
        mainHandler.postDelayed(() -> {
            try { stopForeground(true); } catch (Throwable ignored) {}
            stopSelf();
        }, 3000L);
    }
}
