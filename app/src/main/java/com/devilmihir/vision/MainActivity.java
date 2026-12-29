package com.devilmihir.vision;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Vision dashboard: voice enrollment, permissions checklist, 24h session
 * controls, speaker test and optional free cloud-brain settings.
 */
public class MainActivity extends Activity {
    private static final int REQ_CORE = 100;
    private static final int REQ_EXTRA = 101;
    private static final int REQ_FILES_LEGACY = 102;

    // Dark violet cosmic palette (logo itself stays untouched).
    private static final int COL_NAVY = 0xFFF3EEFF;
    private static final int COL_VIOLET = 0xFF7C3AED;
    private static final int COL_RED = 0xFFDC2626;
    private static final int COL_BLUE = 0xFF9333EA;
    private static final int COL_TEXT = 0xFFE4DCFF;
    private static final int COL_MUTED = 0xFFA99BD6;
    private static final int COL_LIGHT_BTN = 0xFF2A1A5E;
    private static final int COL_CARD = 0xCC151033;
    private static final int COL_CARD_STROKE = 0xFF3B2A75;
    private static final int COL_INPUT = 0xFF120A2E;
    private static final int COL_HINT = 0xFF8B7BB8;
    private static final int COL_CYAN = 0xFF67E8F9;
    private static final int COL_BG_TOP = 0xFF07051A;
    private static final int COL_BG_BOTTOM = 0xFF150A3A;

    private Prefs prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private TextView statusView;
    private TextView enrollInfoView;
    private TextView testResultView;
    private TextView brainStatusView;
    private TextView pinStatusView;
    private EditText nameInput;
    private EditText keyInput;
    private EditText urlInput;
    private EditText modelInput;
    private EditText discoveryInput;
    private EditText pinInput;
    private CheckBox llmCheck;
    private LinearLayout enrollFields;
    private Button enrollBtn;
    private Button reenrollBtn;
    private Button startBtn;
    private Button stopBtn;
    private Button testBtn;

    private boolean reenrollMode = false;
    private boolean busy = false;

    private final Runnable refresher = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            main.postDelayed(this, 1000L);
        }
    };

    // ---------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            getWindow().setStatusBarColor(COL_BG_TOP);
            getWindow().setNavigationBarColor(COL_BG_TOP);
            getWindow().getDecorView().setSystemUiVisibility(0);
        } catch (Throwable ignored) {}
        prefs = new Prefs(this);
        buildUi();
        loadBrainSettings();

        if (!prefs.isEnrolled() && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            main.postDelayed(this::requestCorePermissions, 500L);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        main.removeCallbacks(refresher);
        main.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        main.removeCallbacks(refresher);
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(refresher);
        io.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------------
    // UI construction
    // ---------------------------------------------------------------------

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        GradientDrawable pageBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{COL_BG_TOP, 0xFF0D0726, COL_BG_BOTTOM});
        scroll.setBackground(pageBg);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(18), dp(16), dp(30));
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- Hero header (keeps the original Vision Portal logo) ----
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable heroBg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF24125C, 0xFF120A30, 0xFF1B0B42});
        heroBg.setCornerRadius(dp(24));
        heroBg.setStroke(dp(1), 0xFF4C35A6);
        hero.setBackground(heroBg);
        hero.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        heroLp.setMargins(0, 0, 0, dp(16));
        hero.setLayoutParams(heroLp);
        hero.setElevation(dp(6));

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_vision_logo);
        logo.setContentDescription("Vision logo");
        int logoSize = dp(66);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(logoSize, logoSize);
        logoLp.setMargins(0, 0, dp(14), 0);
        headerRow.addView(logo, logoLp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("VISION");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 31);
        title.setTextColor(COL_NAVY);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setLetterSpacing(0.16f);
        titleCol.addView(title);
        TextView kicker = new TextView(this);
        kicker.setText("VOICE ASSISTANT  •  HINGLISH + ENGLISH");
        kicker.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        kicker.setTextColor(COL_CYAN);
        kicker.setLetterSpacing(0.10f);
        kicker.setPadding(0, dp(2), 0, 0);
        titleCol.addView(kicker);
        headerRow.addView(titleCol);
        hero.addView(headerRow);

        TextView subtitle = new TextView(this);
        subtitle.setText("Answers only to its enrolled speaker. Say \"Vision\" to wake — ask anything, "
                + "or give a phone command. Pure actions stay silent; questions show the orb and blur.");
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.8f);
        subtitle.setTextColor(COL_MUTED);
        subtitle.setLineSpacing(0f, 1.16f);
        subtitle.setPadding(0, dp(12), 0, 0);
        hero.addView(subtitle);
        root.addView(hero);

        // ---- Session card ----
        LinearLayout sessionCard = makeCard();
        sessionCard.addView(sectionTitle("24-hour session"));
        sessionCard.addView(body("Wake word: \"Vision\" — no \"Hey\" needed. After waking, speak a command. "
                + "Only your enrolled voice can control Vision. With no enrolled-user voice for 10 seconds, "
                + "Vision sleeps and needs \"Vision\" again. Say \"stop vision\" or tap Stop to end the session. "
                + "Delayed tasks work for up to 24 hours while the session is alive (no extra setting). "
                + "The floating Vision orb appears for conversations (dimmed screen or corner mode inside "
                + "apps/games) and animates while listening/thinking/speaking. Actions stay silent — "
                + "interrupt Vision any time by just speaking while it talks."));
        statusView = new TextView(this);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        statusView.setTextColor(COL_TEXT);
        statusView.setLineSpacing(0f, 1.18f);
        statusView.setPadding(0, dp(8), 0, dp(8));
        sessionCard.addView(statusView);

        LinearLayout sessionRow = new LinearLayout(this);
        sessionRow.setOrientation(LinearLayout.HORIZONTAL);
        startBtn = makeButton("Start 24h Session", COL_VIOLET, 0xFFFFFFFF);
        startBtn.setOnClickListener(v -> startSession());
        stopBtn = makeButton("Stop", COL_RED, 0xFFFFFFFF);
        stopBtn.setOnClickListener(v -> stopSession());
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp1.setMargins(0, 0, dp(6), 0);
        sessionRow.addView(startBtn, lp1);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.55f);
        sessionRow.addView(stopBtn, lp2);
        sessionCard.addView(sessionRow);
        root.addView(sessionCard);

        // ---- Enrollment card ----
        LinearLayout enrollCard = makeCard();
        enrollCard.addView(sectionTitle("1. Voice enrollment — say \"Hello\" ×3"));
        enrollInfoView = body("");
        enrollCard.addView(enrollInfoView);

        enrollFields = new LinearLayout(this);
        enrollFields.setOrientation(LinearLayout.VERTICAL);
        nameInput = makeEditText("Your name", InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PERSON_NAME | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        enrollFields.addView(nameInput, editLp());
        enrollBtn = makeButton("Record enrollment — say \"Hello\" ×3", COL_BLUE, 0xFFFFFFFF);
        enrollBtn.setOnClickListener(v -> startEnrollment());
        enrollFields.addView(enrollBtn);
        enrollCard.addView(enrollFields);

        reenrollBtn = makeButton("Re-enroll voice (replace saved voiceprint)", COL_LIGHT_BTN, COL_NAVY);
        reenrollBtn.setOnClickListener(v -> {
            if (busy) return;
            if (prefs.isRunning()) {
                toast("Stop the 24h session before re-enrolling.");
                return;
            }
            reenrollMode = true;
            nameInput.setText(prefs.getName());
            refreshStatus();
        });
        enrollCard.addView(reenrollBtn);
        root.addView(enrollCard);

        // ---- Permissions card ----
        LinearLayout permCard = makeCard();
        permCard.addView(sectionTitle("2. Permissions & access"));
        permCard.addView(body("Tap each button and allow access. Accessibility lets Vision tap, type, "
                + "read the screen and open apps from the background. All-files access lets Vision "
                + "read, write, edit and delete files. Battery optimization off keeps the 24h "
                + "microphone service alive."));
        addButton(permCard, "Grant Microphone + Notifications", v -> requestCorePermissions());
        addButton(permCard, "Enable Accessibility Service", v -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                toast("Find \"Vision phone control\" and turn it on.");
            } catch (Throwable t) {
                toast("Couldn't open Accessibility settings.");
            }
        });
        addButton(permCard, "Grant All Files Access", v -> requestAllFiles());
        addButton(permCard, "Grant Contacts / SMS / Call / Camera", v -> requestExtraPermissions());
        addButton(permCard, "Allow Display Over Other Apps (Vision orb)", v -> {
            if (OrbOverlay.canDraw(this)) {
                toast("Overlay permission is already granted.");
            } else {
                try {
                    startActivity(OrbOverlay.settingsIntent(this));
                    toast("Allow display over other apps so the Vision orb can appear.");
                } catch (Throwable t) {
                    toast("Couldn't open the overlay permission settings.");
                }
            }
        });
        addButton(permCard, "Allow Modify System Settings (brightness)", v -> requestWriteSettings());
        addButton(permCard, "Disable Battery Optimization", v -> requestIgnoreBattery());
        root.addView(permCard);

        // ---- Mobile PIN / one-time secrets card ----
        LinearLayout pinCard = makeCard();
        pinCard.addView(sectionTitle("3. Mobile PIN & one-time secrets"));
        pinCard.addView(body("Say \"unlock phone\" (or \"pin dalo\") and Vision enters your saved phone PIN "
                + "on the lock screen. The PIN is encrypted with Android Keystore and stored only on this "
                + "phone; Vision never speaks it, logs it or sends it to the AI. For a bank OTP or password, "
                + "tap the field first, then say \"type otp 123456\" or \"type password ...\" — Vision types "
                + "it once and does not save, repeat or send it to any brain. Vision still refuses payments, "
                + "transfers and card actions."));
        pinInput = makeEditText("Phone PIN (4–10 digits)", InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pinInput.setFilters(new android.text.InputFilter[]{
                new android.text.InputFilter.LengthFilter(10)});
        pinCard.addView(pinInput, editLp());
        Button savePin = makeButton("Save PIN (encrypted on this phone)", COL_LIGHT_BTN, COL_NAVY);
        savePin.setOnClickListener(v -> savePin());
        pinCard.addView(savePin);
        Button removePin = makeButton("Remove saved PIN", COL_LIGHT_BTN, COL_NAVY);
        removePin.setOnClickListener(v -> removePin());
        pinCard.addView(removePin);
        pinStatusView = body("");
        pinStatusView.setPadding(0, dp(8), 0, 0);
        pinCard.addView(pinStatusView);
        root.addView(pinCard);

        // ---- Speaker test card ----
        LinearLayout testCard = makeCard();
        testCard.addView(sectionTitle("4. Speaker check"));
        testCard.addView(body("Record 3 seconds of any sentence to check how closely it matches your "
                + "saved voiceprint. This is a lightweight on-device check, not bank-grade biometrics."));
        testBtn = makeButton("Test my voice (3 seconds)", COL_LIGHT_BTN, COL_NAVY);
        testBtn.setOnClickListener(v -> startVoiceTest());
        LinearLayout.LayoutParams testLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        testLp.setMargins(0, dp(8), 0, 0);
        testCard.addView(testBtn, testLp);
        testResultView = body("");
        testResultView.setPadding(0, dp(8), 0, 0);
        testCard.addView(testResultView);
        root.addView(testCard);

        // ---- Brain card ----
        LinearLayout brainCard = makeCard();
        brainCard.addView(sectionTitle("5. Optional cloud brain (Colab GPT-OSS 20B + fallback)"));
        brainCard.addView(body("Offline rules handle common commands. For open-ended requests, paste the "
                + "\"Discovery JSON URL\" printed by the Vision GPT-OSS 20B Colab notebook: Vision fetches "
                + "the tunnel endpoint + key from it, auto-refreshes when the notebook restarts, and falls "
                + "back to the direct endpoint below if Colab is offline. Paste a free Google Gemini API "
                + "key + default URL as fallback (recommended). Keys stay only on this phone and are never "
                + "built into the APK. The app does not depend on Colab."));

        llmCheck = new CheckBox(this);
        llmCheck.setText("Enable cloud brain for open-ended commands");
        llmCheck.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        llmCheck.setTextColor(COL_TEXT);
        llmCheck.setButtonTintList(ColorStateList.valueOf(0xFFA855F7));
        llmCheck.setPadding(0, dp(6), 0, 0);
        brainCard.addView(llmCheck);

        discoveryInput = makeEditText("Colab discovery JSON URL (optional, e.g. https://jsonstorage.com/...)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        brainCard.addView(discoveryInput, editLp());

        keyInput = makeEditText("Fallback / direct API key (stored only on this phone)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        brainCard.addView(keyInput, editLp());
        urlInput = makeEditText("Direct endpoint URL (default: Gemini OpenAI-compatible)", InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI);
        brainCard.addView(urlInput, editLp());
        modelInput = makeEditText("Direct model (default: " + Prefs.DEFAULT_LLM_MODEL + ")", InputType.TYPE_CLASS_TEXT);
        brainCard.addView(modelInput, editLp());
        Button saveBrain = makeButton("Save brain settings", COL_LIGHT_BTN, COL_NAVY);
        saveBrain.setOnClickListener(v -> saveBrainSettings());
        brainCard.addView(saveBrain);
        Button refreshDiscovery = makeButton("Refresh Colab discovery now", COL_LIGHT_BTN, COL_NAVY);
        refreshDiscovery.setOnClickListener(v -> refreshDiscoveryNow());
        brainCard.addView(refreshDiscovery);
        brainStatusView = body("");
        brainStatusView.setPadding(0, dp(8), 0, 0);
        brainCard.addView(brainStatusView);
        root.addView(brainCard);

        // ---- Footer ----
        TextView footer = new TextView(this);
        footer.setText("Notes: Offline speech recognition uses the bundled Vosk Indian-English "
                + "model. Vision refuses banking payments/transfers and card details. It can enter "
                + "your saved phone PIN on the lock screen and type a one-time OTP/password into the "
                + "focused field on request, but never saves, speaks, logs or sends those secrets to "
                + "the AI. Power off/restart, uninstall and some Wi-Fi/Bluetooth toggles depend on "
                + "the phone's Accessibility UI. No root/Shizuku: silent uninstall and true reboot "
                + "are not possible. OEM battery savers can still stop long microphone sessions, "
                + "so disable battery optimization for Vision.");
        footer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        footer.setTextColor(COL_MUTED);
        footer.setLineSpacing(0f, 1.15f);
        footer.setPadding(dp(4), dp(2), dp(4), 0);
        root.addView(footer);

        setContentView(scroll);
        updatePinStatus();
        refreshStatus();
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COL_CARD);
        bg.setCornerRadius(dp(20));
        bg.setStroke(dp(1), COL_CARD_STROKE);
        card.setBackground(bg);
        card.setPadding(dp(17), dp(15), dp(17), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(15));
        card.setLayoutParams(lp);
        card.setElevation(dp(2));
        return card;
    }

    private TextView sectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        tv.setTextColor(COL_NAVY);
        tv.setTypeface(null, android.graphics.Typeface.BOLD);
        tv.setPadding(0, 0, 0, dp(7));
        return tv;
    }

    private TextView body(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.2f);
        tv.setTextColor(COL_TEXT);
        tv.setLineSpacing(0f, 1.18f);
        return tv;
    }

    private EditText makeEditText(String hint, int inputType) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setInputType(inputType);
        et.setSingleLine(true);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        et.setTextColor(COL_NAVY);
        et.setHintTextColor(COL_HINT);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COL_INPUT);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), 0xFF44328A);
        et.setBackground(bg);
        et.setPadding(dp(13), dp(11), dp(13), dp(11));
        return et;
    }

    private LinearLayout.LayoutParams editLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(10), 0, 0);
        return lp;
    }

    private Button makeButton(String text, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTextColor(textColor);
        b.setTypeface(null, android.graphics.Typeface.BOLD);
        b.setBackgroundTintList(ColorStateList.valueOf(bgColor));
        b.setPadding(dp(12), dp(9), dp(12), dp(9));
        b.setMinHeight(dp(46));
        b.setStateListAnimator(null);
        b.setLetterSpacing(0.02f);
        return b;
    }

    private void addButton(LinearLayout parent, String text, View.OnClickListener l) {
        Button b = makeButton(text, COL_LIGHT_BTN, COL_NAVY);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(8), 0, 0);
        parent.addView(b, lp);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    // ---------------------------------------------------------------------
    // Status refresh
    // ---------------------------------------------------------------------

    private void refreshStatus() {
        boolean enrolled = prefs.isEnrolled();
        boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        boolean notif = Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        boolean acc = VisionAccessibilityService.isEnabled(this);
        boolean overlay = OrbOverlay.canDraw(this);
        boolean files = PhoneActions.hasFileAccess(this);
        boolean writeSet = Settings.System.canWrite(this);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean battery = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        int extras = 0;
        String[] extraPerms = new String[]{
                Manifest.permission.READ_CONTACTS, Manifest.permission.SEND_SMS,
                Manifest.permission.CALL_PHONE, Manifest.permission.CAMERA};
        for (String p : extraPerms) {
            if (checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) extras++;
        }

        StringBuilder sb = new StringBuilder();
        if (enrolled) {
            sb.append("Voice profile: ENROLLED as ").append(prefs.getName())
                    .append(" (threshold ").append(String.format(Locale.US, "%.2f", prefs.getThreshold()))
                    .append(")\n");
        } else {
            sb.append("Voice profile: NOT ENROLLED\n");
        }
        sb.append("Mic: ").append(mic ? "OK" : "MISSING")
                .append(" • Notifications: ").append(notif ? "OK" : "MISSING").append('\n');
        sb.append("Accessibility: ").append(acc ? "ON" : "OFF")
                .append(" • Overlay (orb): ").append(overlay ? "ON" : "OFF")
                .append(" • All files: ").append(files ? "ON" : "OFF").append('\n');
        sb.append("Modify settings: ").append(writeSet ? "ON" : "OFF")
                .append(" • Battery opt off: ").append(battery ? "YES" : "NO").append('\n');
        sb.append("Contacts / SMS / Call / Camera: ").append(extras).append("/4 granted\n");

        if (prefs.isRunning()) {
            boolean sleeping = prefs.isSleeping();
            long started = prefs.getSessionStart();
            long elapsed = started > 0 ? Math.max(0L, System.currentTimeMillis() - started) : 0L;
            long left = Math.max(0L, VisionService.SESSION_MAX_MS - elapsed);
            long mins = left / 60000L;
            sb.append("Session: RUNNING — ")
                    .append(sleeping ? "SLEEPING (say \"Vision\")" : "AWAKE (listening)").append('\n');
            sb.append("Time left: ").append(String.format(Locale.US, "%dh %02dm", mins / 60, mins % 60))
                    .append(" of 24h\n");
            float score = prefs.getLastScore();
            if (score >= 0f) {
                sb.append("Last voice match: ").append(String.format(Locale.US, "%.2f", score))
                        .append(" (need ").append(String.format(Locale.US, "%.2f", prefs.getThreshold())).append(")");
                long heard = prefs.getLastHeard();
                if (heard > 0) {
                    long ago = Math.max(0L, (System.currentTimeMillis() - heard) / 1000L);
                    sb.append(" • last accepted ").append(ago).append("s ago");
                }
                sb.append('\n');
            }
            if (!prefs.isModelReady()) sb.append("Loading offline voice model...\n");
            String err = prefs.getLastError();
            if (!err.isEmpty()) sb.append("Last error: ").append(err).append('\n');
        } else {
            sb.append("Session: STOPPED\n");
            String err = prefs.getLastError();
            if (!err.isEmpty()) sb.append("Last note: ").append(err).append('\n');
        }
        statusView.setText(sb.toString());

        if (!busy) {
            if (enrolled && !reenrollMode) {
                enrollInfoView.setText("Enrolled as " + prefs.getName()
                        + ". Voiceprint is saved only on this phone. To change it, tap Re-enroll below.");
                enrollFields.setVisibility(View.GONE);
                reenrollBtn.setVisibility(View.VISIBLE);
            } else {
                enrollInfoView.setText("Enter your name and tap Record. You will say only \"Hello\" three times "
                        + "(4 seconds per sample). Samples are checked with the offline recognizer and turned "
                        + "into your voiceprint. No long phrase is required.");
                enrollFields.setVisibility(View.VISIBLE);
                reenrollBtn.setVisibility(View.GONE);
            }
        }
        enrollBtn.setEnabled(!busy && !prefs.isRunning());
        reenrollBtn.setEnabled(!busy && !prefs.isRunning());
        startBtn.setEnabled(!busy && !prefs.isRunning());
        stopBtn.setEnabled(prefs.isRunning());
        testBtn.setEnabled(!busy && enrolled);
    }

    // ---------------------------------------------------------------------
    // Permissions
    // ---------------------------------------------------------------------

    private void requestCorePermissions() {
        List<String> perms = new ArrayList<>();
        perms.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS);
        requestPermissions(perms.toArray(new String[0]), REQ_CORE);
    }

    private void requestExtraPermissions() {
        requestPermissions(new String[]{
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.SEND_SMS,
                Manifest.permission.CALL_PHONE,
                Manifest.permission.CAMERA
        }, REQ_EXTRA);
    }

    private void requestAllFiles() {
        if (Build.VERSION.SDK_INT >= 30) {
            if (Environment.isExternalStorageManager()) {
                toast("All files access is already granted.");
                return;
            }
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
                toast("Turn on \"Allow access to manage all files\" for Vision.");
            } catch (Throwable t) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (Throwable t2) {
                    toast("Couldn't open All files access settings.");
                }
            }
        } else {
            requestPermissions(new String[]{
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE
            }, REQ_FILES_LEGACY);
        }
    }

    private void requestWriteSettings() {
        if (Settings.System.canWrite(this)) {
            toast("Modify system settings is already allowed.");
            return;
        }
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
            toast("Allow \"Modify system settings\" for Vision.");
        } catch (Throwable t) {
            toast("Couldn't open Modify system settings page.");
        }
    }

    private void requestIgnoreBattery() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
            toast("Battery optimization is already disabled for Vision.");
            return;
        }
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
            toast("Choose Allow to keep the 24h session alive.");
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Throwable t2) {
                toast("Couldn't open battery optimization settings.");
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CORE) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                toast("Microphone permission is required for enrollment and \"Vision\".");
            }
        } else if (requestCode == REQ_EXTRA) {
            toast("Extra permissions updated.");
        }
        refreshStatus();
    }

    // ---------------------------------------------------------------------
    // Enrollment / speaker test
    // ---------------------------------------------------------------------

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static String parseTextField(String json, String key) {
        if (json == null) return "";
        try {
            return new JSONObject(json).optString(key, "").trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static boolean looksLikeEnrollmentPhrase(String transcript, String name) {
        String t = Wake.normalize(transcript);
        if (t.isEmpty()) return false;
        // The whole enrollment phrase is just "Hello" (said 3 times, once per
        // sample), so Vosk often returns a single word. Accept any greeting in
        // the transcript, including one-word results.
        if (t.matches("^(?:.*\\s)?(?:hello|helo|hallo|hlo|hello\\s+hello|hi|hay|hey|vision|visual"
                + "|wishing|wejan)(?:\\s+.*)?$")) {
            return true;
        }
        // Be forgiving if Vosk mangled the phrase but clearly heard the user's name.
        String n = Wake.normalize(name);
        if (!n.isEmpty()) {
            String first = n.split("\\s+")[0];
            if (first.length() >= 3 && t.contains(first)) return true;
        }
        return false;
    }

    private void startEnrollment() {
        if (busy) return;
        if (prefs.isRunning()) {
            toast("Stop the 24h session before enrolling.");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("Grant Microphone permission first.");
            requestCorePermissions();
            return;
        }
        String name = nameInput.getText().toString().trim();
        if (name.isEmpty()) {
            nameInput.setError("Enter your name");
            toast("Enter your name first.");
            return;
        }
        if (name.length() > 40) name = name.substring(0, 40);
        final String finalName = name;
        final String phrase = "Hello";

        busy = true;
        setBusyUi(true);
        enrollInfoView.setText("Preparing the offline voice model (first time can take a few seconds)...");

        io.execute(() -> {
            Model model = null;
            Recognizer recognizer = null;
            try {
                String path = VoskModelManager.ensureModel(this);
                model = new Model(path);
                recognizer = new Recognizer(model, 8000.0f);

                List<float[]> embeddings = new ArrayList<>();
                for (int i = 0; i < 3; i++) {
                    final int idx = i + 1;
                    postUi(() -> enrollInfoView.setText("Recording sample " + idx + " of 3. Say: \""
                            + phrase + "\""));
                    sleepQuiet(1100);
                    short[] pcm = AudioUtil.recordSeconds(4);
                    if (pcm == null) throw new IOException("Recording failed. Check the microphone.");

                    short[] ds = AudioUtil.downsample2(pcm, pcm.length);
                    recognizer.acceptWaveForm(ds, ds.length);
                    String transcript = parseTextField(recognizer.getFinalResult(), "text");
                    recognizer.reset();

                    final String heard = transcript.isEmpty() ? "(nothing recognized)" : transcript;
                    postUi(() -> enrollInfoView.setText("Sample " + idx + " heard: \"" + heard + "\""));
                    sleepQuiet(800);

                    float[] emb = VoicePrint.embed(pcm, pcm.length);
                    if (emb == null) {
                        throw new IOException("Sample " + idx + " had no clear speech. "
                                + "Please try again in a quieter place, a little louder.");
                    }
                    if (!looksLikeEnrollmentPhrase(transcript, finalName)) {
                        throw new IOException("Sample " + idx + " didn't sound like the phrase "
                                + "(heard \"" + heard + "\"). Please say \"" + phrase + "\" clearly.");
                    }
                    embeddings.add(emb);
                    sleepQuiet(500);
                }

                float[] centroid = VoicePrint.centroid(embeddings);
                if (centroid == null) throw new IOException("Could not build a voiceprint.");

                float minSim = 1f;
                StringBuilder sims = new StringBuilder();
                for (int i = 0; i < embeddings.size(); i++) {
                    float s = VoicePrint.similarity(embeddings.get(i), centroid);
                    if (s < minSim) minSim = s;
                    sims.append(String.format(Locale.US, "%.2f", s));
                    if (i < embeddings.size() - 1) sims.append(", ");
                }
                float threshold = Math.max(0.62f, Math.min(0.78f, minSim - 0.18f));
                String encoded = VoicePrint.encode(centroid);
                if (encoded == null || encoded.isEmpty()) throw new IOException("Could not encode voiceprint.");

                prefs.saveVoiceprint(finalName, encoded, threshold);
                prefs.setLastError("");
                final String done = "Enrolled " + finalName + "! Sample match scores: " + sims
                        + ". Match threshold set to " + String.format(Locale.US, "%.2f", threshold)
                        + ". Tap \"Test my voice\" to check, then Start 24h Session.";
                postUi(() -> {
                    busy = false;
                    reenrollMode = false;
                    setBusyUi(false);
                    enrollInfoView.setText(done);
                    toast("Voice enrolled!");
                    refreshStatus();
                });
            } catch (Throwable t) {
                final String err = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                postUi(() -> {
                    busy = false;
                    setBusyUi(false);
                    enrollInfoView.setText("Enrollment failed: " + err);
                    toast("Enrollment failed. Please try again.");
                    refreshStatus();
                });
            } finally {
                try { if (recognizer != null) recognizer.close(); } catch (Throwable ignored) {}
                try { if (model != null) model.close(); } catch (Throwable ignored) {}
            }
        });
    }

    private void startVoiceTest() {
        if (busy) return;
        if (!prefs.isEnrolled()) {
            toast("Enroll your voice first.");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("Grant Microphone permission first.");
            requestCorePermissions();
            return;
        }
        busy = true;
        setBusyUi(true);
        testResultView.setText("Recording for 3 seconds... say any sentence now.");

        io.execute(() -> {
            sleepQuiet(500);
            short[] pcm = AudioUtil.recordSeconds(3);
            if (pcm == null) {
                postUi(() -> {
                    busy = false;
                    setBusyUi(false);
                    testResultView.setText("Recording failed. Check the microphone and try again.");
                    refreshStatus();
                });
                return;
            }
            float[] emb = VoicePrint.embed(pcm, pcm.length);
            float[] enrolled = VoicePrint.decode(prefs.getVoiceprint());
            if (emb == null || enrolled == null) {
                postUi(() -> {
                    busy = false;
                    setBusyUi(false);
                    testResultView.setText("No clear speech detected. Try again a little louder.");
                    refreshStatus();
                });
                return;
            }
            float sim = VoicePrint.similarity(emb, enrolled);
            float thr = prefs.getThreshold();
            boolean match = sim >= thr;
            prefs.setLastScore(sim);
            final String result = "Match score: " + String.format(Locale.US, "%.2f", sim)
                    + " (threshold " + String.format(Locale.US, "%.2f", thr) + ") — "
                    + (match ? "MATCH: this sounds like " + prefs.getName() + "."
                    : "NO MATCH: try again, or re-enroll if your voice keeps failing.");
            postUi(() -> {
                busy = false;
                setBusyUi(false);
                testResultView.setText(result);
                refreshStatus();
            });
        });
    }

    private void setBusyUi(boolean isBusy) {
        enrollBtn.setEnabled(!isBusy && !prefs.isRunning());
        reenrollBtn.setEnabled(!isBusy && !prefs.isRunning());
        startBtn.setEnabled(!isBusy && !prefs.isRunning());
        testBtn.setEnabled(!isBusy && prefs.isEnrolled());
        nameInput.setEnabled(!isBusy);
    }

    private void postUi(Runnable r) {
        main.post(r);
    }

    // ---------------------------------------------------------------------
    // Session start / stop
    // ---------------------------------------------------------------------

    private void startSession() {
        if (busy) return;
        if (prefs.isRunning()) {
            toast("Vision is already running.");
            return;
        }
        if (!prefs.isEnrolled()) {
            toast("Enroll your voice first (section 1).");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("Microphone permission is required.");
            requestCorePermissions();
            return;
        }
        boolean needNotif = Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED;
        try {
            Intent svc = new Intent(this, VisionService.class).setAction(VisionService.ACTION_START);
            startForegroundService(svc);
            toast("Starting Vision...");
            if (needNotif) requestCorePermissions();
            main.postDelayed(this::refreshStatus, 1200L);
        } catch (Throwable t) {
            toast("Couldn't start Vision: " + t.getMessage());
        }
    }

    private void stopSession() {
        try {
            stopService(new Intent(this, VisionService.class));
        } catch (Throwable ignored) {}
        prefs.setRunning(false);
        prefs.setSleeping(true);
        prefs.setSessionStart(0L);
        toast("Vision stopped.");
        main.postDelayed(this::refreshStatus, 300L);
    }

    // ---------------------------------------------------------------------
    // Brain settings
    // ---------------------------------------------------------------------

    private void loadBrainSettings() {
        llmCheck.setChecked(prefs.isLlmEnabled());
        discoveryInput.setText(prefs.getDiscoveryUrl());
        keyInput.setText(prefs.getLlmKey());
        urlInput.setText(prefs.getLlmUrl());
        modelInput.setText(prefs.getLlmModel());
        updateBrainStatus();
    }

    private void saveBrainSettings() {
        String key = keyInput.getText().toString().trim();
        String discovery = discoveryInput.getText().toString().trim();
        boolean enabled = llmCheck.isChecked();
        if (enabled && key.isEmpty() && discovery.isEmpty()) {
            toast("Paste a Colab discovery URL or a free API key, or uncheck the cloud brain.");
            return;
        }
        if (!discovery.isEmpty() && !discovery.startsWith("https://")) {
            toast("Discovery JSON URL must start with https://");
            return;
        }
        String url = urlInput.getText().toString().trim();
        if (url.isEmpty()) url = Prefs.DEFAULT_LLM_URL;
        if (!url.startsWith("https://")) {
            toast("Endpoint URL must start with https://");
            return;
        }
        String model = modelInput.getText().toString().trim();
        if (model.isEmpty()) model = Prefs.DEFAULT_LLM_MODEL;
        String oldDiscovery = prefs.getDiscoveryUrl();
        prefs.saveLlm(enabled, key, url, model);
        if (!discovery.equals(oldDiscovery)) {
            prefs.setDiscoveryUrl(discovery);
            prefs.clearDiscovered();
        }
        updateBrainStatus();
        toast("Brain settings saved on this phone.");
    }

    private void refreshDiscoveryNow() {
        String discovery = discoveryInput.getText().toString().trim();
        if (!discovery.startsWith("https://")) {
            toast("Paste the Colab discovery JSON URL first, then Save.");
            return;
        }
        toast("Checking Colab discovery...");
        final String d = discovery;
        io.execute(() -> {
            String old = prefs.getDiscoveryUrl();
            prefs.setDiscoveryUrl(d);
            if (!d.equals(old)) prefs.clearDiscovered();
            final String msg = LlmBrain.refreshDiscoveryForUi(prefs);
            postUi(() -> {
                toast(msg);
                updateBrainStatus();
            });
        });
    }

    private void updateBrainStatus() {
        StringBuilder sb = new StringBuilder();
        if (prefs.hasUsableLlm()) {
            sb.append("Brain: ON\n");
            String disc = prefs.getDiscoveryUrl();
            if (!disc.isEmpty()) {
                String status = prefs.getDiscoveredStatus();
                if ("ready".equalsIgnoreCase(status) && !prefs.getDiscoveredUrl().isEmpty()) {
                    long ago = Math.max(0L, (System.currentTimeMillis() - prefs.getDiscoveredAt()) / 1000L);
                    sb.append("Colab GPT-OSS via discovery: READY (updated ").append(ago)
                            .append("s ago) — auto-refreshes\n");
                } else if (!status.isEmpty() && !"ready".equalsIgnoreCase(status)) {
                    sb.append("Colab GPT-OSS: ").append(status)
                            .append(" — will retry on next command\n");
                } else {
                    sb.append("Colab GPT-OSS: not fetched yet — tap Refresh or just ask a question\n");
                }
            } else {
                sb.append("Colab discovery: not set (add the notebook's Discovery JSON URL to auto-connect)\n");
            }
            String key = prefs.getLlmKey();
            if (!key.isEmpty()) {
                String tail = key.length() >= 4 ? key.substring(key.length() - 4) : "****";
                sb.append("Fallback endpoint: ").append(prefs.getLlmModel())
                        .append(" • key ending ").append(tail).append(" (on this phone only)\n");
            } else if (!disc.isEmpty()) {
                sb.append("Fallback endpoint: none (add a free Gemini key so Vision still answers if Colab stops)\n");
            }
        } else if (prefs.isLlmEnabled()) {
            sb.append("Brain: ON but no discovery URL or API key is saved. Add one or uncheck the brain.");
        } else {
            sb.append("Brain: OFF — using offline rules only.");
        }
        brainStatusView.setText(sb.toString().trim());
    }

    // ---------------------------------------------------------------------
    // Mobile PIN settings (encrypted with Android Keystore)
    // ---------------------------------------------------------------------

    private void updatePinStatus() {
        if (pinStatusView == null) return;
        if (SecretStore.hasPin(this)) {
            pinStatusView.setText("PIN: SAVED — encrypted with Android Keystore on this phone. "
                    + "Say \"unlock phone\" on the lock screen.");
        } else {
            pinStatusView.setText("PIN: not saved. Vision cannot unlock the lock screen yet.");
        }
    }

    private void savePin() {
        String pin = pinInput.getText().toString().trim();
        if (pin.length() < 4 || pin.length() > 10 || !pin.matches("[0-9]+")) {
            toast("Enter a numeric PIN of 4 to 10 digits.");
            return;
        }
        boolean ok = SecretStore.savePin(this, pin);
        pin = null;
        pinInput.setText("");
        if (!ok) {
            toast("Couldn't encrypt the PIN with Android Keystore. PIN not saved.");
            return;
        }
        updatePinStatus();
        toast("PIN saved encrypted on this phone.");
    }

    private void removePin() {
        SecretStore.clearPin(this);
        pinInput.setText("");
        updatePinStatus();
        toast("Saved PIN removed.");
    }
}
