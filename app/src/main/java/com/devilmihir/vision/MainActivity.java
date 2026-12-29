package com.devilmihir.vision;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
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
import android.widget.SeekBar;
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
 * Vision setup & settings screen:
 * - No "24h session" option and no manual Start/Stop buttons (Vision auto-starts
 *   once voice is enrolled and Microphone is allowed, and runs continuously until
 *   stopped via "stop vision", notification Stop, or the Quick Settings tile).
 * - Guided one-shot permission setup walks through every permission up front so
 *   Vision and Colab auto-reconnect work silently afterward without popups.
 * - Female natural Hindi + English voice preview & picker.
 * - Option to hide the launcher icon after setup (stays removable in Settings -> Apps).
 */
public class MainActivity extends Activity {
    public static final String EXTRA_OPEN_SETTINGS = "com.devilmihir.vision.OPEN_SETTINGS";

    private static final int REQ_CORE = 100;
    private static final int REQ_EXTRA = 101;
    private static final int REQ_FILES_LEGACY = 102;

    // Dark violet cosmic palette (Vision Portal logo stays untouched).
    private static final int COL_NAVY = 0xFFF3EEFF;
    private static final int COL_VIOLET = 0xFF7C3AED;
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
    private SpeechOutput previewSpeech;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private TextView statusView;
    private TextView enrollInfoView;
    private TextView voiceInfoView;
    private TextView testResultView;
    private TextView sensitivityLabel;
    private SeekBar sensitivityBar;
    private Button sensEasyBtn;
    private Button sensBalBtn;
    private Button sensStrictBtn;
    private TextView brainStatusView;
    private TextView pinStatusView;
    private TextView iconStatusView;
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
    private Button resumeBtn;
    private Button wizardBtn;
    private Button iconToggleBtn;
    private Button testBtn;
    private Button rateSlowBtn;
    private Button rateNormBtn;
    private Button rateFastBtn;

    private boolean reenrollMode = false;
    private boolean busy = false;
    private boolean guidedWizard = false;
    private boolean waitingForSpecialPerm = false;
    private int wizardStep = 0;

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
        previewSpeech = new SpeechOutput(this);

        // Fresh manual open (not via notification Settings) clears a previous manual stop.
        Intent launch = getIntent();
        boolean fromSettings = launch != null && launch.getBooleanExtra(EXTRA_OPEN_SETTINGS, false);
        if (!fromSettings && prefs.isEnrolled() && hasMicPermission() && prefs.isUserStopped()) {
            prefs.setUserStopped(false);
        }

        buildUi();
        loadBrainSettings();
        updateRateButtons();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        boolean fromSettings = intent != null && intent.getBooleanExtra(EXTRA_OPEN_SETTINGS, false);
        if (!fromSettings && prefs.isEnrolled() && hasMicPermission() && prefs.isUserStopped()) {
            prefs.setUserStopped(false);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        main.removeCallbacks(refresher);
        main.post(refresher);
        if (guidedWizard && waitingForSpecialPerm) {
            waitingForSpecialPerm = false;
            main.postDelayed(this::advanceWizard, 350L);
        } else {
            maybeAutoStart();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        main.removeCallbacks(refresher);
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(refresher);
        if (previewSpeech != null) {
            try { previewSpeech.shutdown(); } catch (Throwable ignored) {}
            previewSpeech = null;
        }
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

        // ---- Hero header (keeps the Vision Portal logo unchanged) ----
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
        kicker.setText("SETUP ONCE • FEMALE HI / EN • AUTO-START");
        kicker.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.2f);
        kicker.setTextColor(COL_CYAN);
        kicker.setLetterSpacing(0.09f);
        kicker.setPadding(0, dp(2), 0, 0);
        titleCol.addView(kicker);
        headerRow.addView(titleCol);
        hero.addView(headerRow);

        TextView subtitle = new TextView(this);
        subtitle.setText("Say only \"Vision\" to wake (\"Hey Vision\" is ignored). Only your enrolled voice "
                + "is accepted. Pure actions stay silent; questions show the glowing orb and reply in a natural "
                + "female Hindi/English voice. Interrupt Vision any time by speaking.");
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.6f);
        subtitle.setTextColor(COL_MUTED);
        subtitle.setLineSpacing(0f, 1.16f);
        subtitle.setPadding(0, dp(12), 0, 0);
        hero.addView(subtitle);
        root.addView(hero);

        // ---- Live Status card (no Start/Stop buttons, no 24h session option) ----
        LinearLayout statusCard = makeCard();
        statusCard.addView(sectionTitle("Live status"));
        statusCard.addView(body("Vision starts automatically once your voice is enrolled and Microphone "
                + "permission is granted, and stays ready until you say \"stop vision\", tap Stop in the "
                + "notification, or toggle the Vision Quick Settings tile. Waiting/delayed tasks work "
                + "automatically in the background (up to 24h max built in)."));
        statusView = new TextView(this);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.2f);
        statusView.setTextColor(COL_TEXT);
        statusView.setLineSpacing(0f, 1.20f);
        statusView.setPadding(0, dp(9), 0, dp(4));
        statusCard.addView(statusView);

        // Shown only when the user manually stopped Vision and opened Settings.
        resumeBtn = makeButton("Resume Vision now", COL_VIOLET, 0xFFFFFFFF);
        resumeBtn.setOnClickListener(v -> {
            prefs.setUserStopped(false);
            maybeAutoStart();
            refreshStatus();
        });
        resumeBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams resLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        resLp.setMargins(0, dp(8), 0, 0);
        statusCard.addView(resumeBtn, resLp);
        root.addView(statusCard);

        // ---- 1. Enrollment card ----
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
        LinearLayout.LayoutParams eLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        eLp.setMargins(0, dp(10), 0, 0);
        enrollFields.addView(enrollBtn, eLp);
        enrollCard.addView(enrollFields);

        reenrollBtn = makeButton("Re-enroll voice (replace saved voiceprint)", COL_LIGHT_BTN, COL_NAVY);
        reenrollBtn.setOnClickListener(v -> {
            if (busy) return;
            reenrollMode = true;
            nameInput.setText(prefs.getName());
            refreshStatus();
        });
        LinearLayout.LayoutParams reLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        reLp.setMargins(0, dp(8), 0, 0);
        enrollCard.addView(reenrollBtn, reLp);
        root.addView(enrollCard);

        // ---- 2. Guided Permissions card ----
        LinearLayout permCard = makeCard();
        permCard.addView(sectionTitle("2. Permissions & access (one-time setup)"));
        permCard.addView(body("Grant everything once right here — mic, speaker/audio routing, Bluetooth, "
                + "contacts, SMS, call, camera, Accessibility, orb overlay, all files, brightness and battery. "
                + "After setup, Vision and Colab auto-reconnect silently with no permission popups."));
        wizardBtn = makeButton("Grant All Permissions (guided setup)", COL_VIOLET, 0xFFFFFFFF);
        wizardBtn.setOnClickListener(v -> startPermissionWizard());
        LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wLp.setMargins(0, dp(10), 0, dp(4));
        permCard.addView(wizardBtn, wLp);

        addButton(permCard, "Grant Microphone + Notifications", v -> requestCorePermissions());
        addButton(permCard, "Grant Contacts / SMS / Call / Camera / Bluetooth Audio", v -> requestExtraPermissions());
        addButton(permCard, "Enable Accessibility Service", v -> openAccessibilitySettings());
        addButton(permCard, "Allow Display Over Other Apps (Vision orb)", v -> openOverlaySettings());
        addButton(permCard, "Grant All Files Access", v -> requestAllFiles());
        addButton(permCard, "Allow Modify System Settings (brightness)", v -> requestWriteSettings());
        addButton(permCard, "Disable Battery Optimization", v -> requestIgnoreBattery());
        root.addView(permCard);

        // ---- 3. Female Natural Voice card ----
        LinearLayout voiceCard = makeCard();
        voiceCard.addView(sectionTitle("3. Female natural voice (Hindi + English)"));
        voiceCard.addView(body("Vision automatically picks the highest-quality female Hindi (hi-IN) and "
                + "Indian-English (en-IN) voices from Google Speech Recognition & Synthesis, with natural "
                + "pitch and clean speech formatting. Download HD voices in Google TTS settings for the "
                + "most realistic sound."));
        voiceInfoView = body("Loading voice info...");
        voiceInfoView.setPadding(0, dp(8), 0, dp(6));
        voiceInfoView.setTextColor(COL_CYAN);
        voiceCard.addView(voiceInfoView);

        Button testVoiceBtn = makeButton("Test Hindi + English female voice", COL_BLUE, 0xFFFFFFFF);
        testVoiceBtn.setOnClickListener(v -> {
            if (previewSpeech == null || !previewSpeech.isReady()) {
                toast("Voice engine is still loading, try again in a second.");
                return;
            }
            previewSpeech.speakSampleBilingual();
        });
        voiceCard.addView(testVoiceBtn);
        addButton(voiceCard, "Choose Hindi voice (auto = best female)", v -> showVoicePicker("hi"));
        addButton(voiceCard, "Choose English voice (auto = best female)", v -> showVoicePicker("en"));

        LinearLayout rateRow = new LinearLayout(this);
        rateRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rrLp.setMargins(0, dp(8), 0, 0);
        rateSlowBtn = makeButton("0.93× Calm", COL_LIGHT_BTN, COL_NAVY);
        rateNormBtn = makeButton("1.00× Natural", COL_LIGHT_BTN, COL_NAVY);
        rateFastBtn = makeButton("1.08× Quick", COL_LIGHT_BTN, COL_NAVY);
        rateSlowBtn.setOnClickListener(v -> setSpeechRate(0.93f));
        rateNormBtn.setOnClickListener(v -> setSpeechRate(1.00f));
        rateFastBtn.setOnClickListener(v -> setSpeechRate(1.08f));
        LinearLayout.LayoutParams rl1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rl1.setMargins(0, 0, dp(4), 0);
        LinearLayout.LayoutParams rl2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rl2.setMargins(dp(2), 0, dp(2), 0);
        LinearLayout.LayoutParams rl3 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rl3.setMargins(dp(4), 0, 0, 0);
        rateRow.addView(rateSlowBtn, rl1);
        rateRow.addView(rateNormBtn, rl2);
        rateRow.addView(rateFastBtn, rl3);
        voiceCard.addView(rateRow, rrLp);

        addButton(voiceCard, "Open Google TTS Voice Settings (HD packs)", v -> openTtsSettings());
        root.addView(voiceCard);

        // ---- 4. Mobile PIN / one-time secrets card ----
        LinearLayout pinCard = makeCard();
        pinCard.addView(sectionTitle("4. Mobile PIN & one-time secrets"));
        pinCard.addView(body("Say \"unlock phone\" (or \"pin dalo\") and Vision enters your saved phone PIN "
                + "on the lock screen. The PIN is encrypted with Android Keystore and stored only on this "
                + "phone; Vision never speaks it, logs it or sends it to the AI. For a bank OTP or password, "
                + "tap the field first, then say \"type otp 123456\" or \"type password ...\" — Vision types "
                + "it once and forgets it immediately. Payments, transfers and card actions stay blocked."));
        pinInput = makeEditText("Phone PIN (4–10 digits)", InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pinInput.setFilters(new android.text.InputFilter[]{
                new android.text.InputFilter.LengthFilter(10)});
        pinCard.addView(pinInput, editLp());
        Button savePin = makeButton("Save PIN (encrypted on this phone)", COL_LIGHT_BTN, COL_NAVY);
        savePin.setOnClickListener(v -> savePin());
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        spLp.setMargins(0, dp(8), 0, 0);
        pinCard.addView(savePin, spLp);
        addButton(pinCard, "Remove saved PIN", v -> removePin());
        pinStatusView = body("");
        pinStatusView.setPadding(0, dp(8), 0, 0);
        pinCard.addView(pinStatusView);
        root.addView(pinCard);

        // ---- 5. Speaker test card ----
        LinearLayout testCard = makeCard();
        testCard.addView(sectionTitle("5. Speaker verification check"));
        testCard.addView(body("Record 3 seconds of any sentence to check how closely it matches your "
                + "saved voiceprint. Lightweight on-device check, not bank-grade biometrics."));
        testBtn = makeButton("Test my voice (3 seconds)", COL_LIGHT_BTN, COL_NAVY);
        testBtn.setOnClickListener(v -> startVoiceTest());
        LinearLayout.LayoutParams testLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        testLp.setMargins(0, dp(8), 0, 0);
        testCard.addView(testBtn, testLp);
        testResultView = body("");
        testResultView.setPadding(0, dp(8), 0, 0);
        testCard.addView(testResultView);

        sensitivityLabel = body("");
        sensitivityLabel.setPadding(0, dp(12), 0, dp(4));
        sensitivityLabel.setTextColor(COL_CYAN);
        testCard.addView(sensitivityLabel);

        sensitivityBar = new SeekBar(this);
        sensitivityBar.setMax(40); // 0.35 .. 0.75 (step 0.01)
        sensitivityBar.setProgressTintList(ColorStateList.valueOf(0xFFA855F7));
        sensitivityBar.setThumbTintList(ColorStateList.valueOf(COL_CYAN));
        sensitivityBar.setProgress(Math.max(0, Math.min(40, Math.round((prefs.getThreshold() - 0.35f) * 100f))));
        sensitivityBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                float val = 0.35f + progress * 0.01f;
                if (fromUser) prefs.setThreshold(val);
                updateSensitivityUi(val);
            }

            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                refreshStatus();
            }
        });
        testCard.addView(sensitivityBar);

        LinearLayout sensRow = new LinearLayout(this);
        sensRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srLp.setMargins(0, dp(8), 0, 0);
        sensEasyBtn = makeButton("Easy 0.45", COL_LIGHT_BTN, COL_NAVY);
        sensBalBtn = makeButton("Balanced 0.55", COL_LIGHT_BTN, COL_NAVY);
        sensStrictBtn = makeButton("Strict 0.67", COL_LIGHT_BTN, COL_NAVY);
        sensEasyBtn.setOnClickListener(v -> applySensitivity(0.45f));
        sensBalBtn.setOnClickListener(v -> applySensitivity(0.55f));
        sensStrictBtn.setOnClickListener(v -> applySensitivity(0.67f));
        LinearLayout.LayoutParams sl1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        sl1.setMargins(0, 0, dp(4), 0);
        LinearLayout.LayoutParams sl2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        sl2.setMargins(dp(2), 0, dp(2), 0);
        LinearLayout.LayoutParams sl3 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        sl3.setMargins(dp(4), 0, 0, 0);
        sensRow.addView(sensEasyBtn, sl1);
        sensRow.addView(sensBalBtn, sl2);
        sensRow.addView(sensStrictBtn, sl3);
        testCard.addView(sensRow, srLp);
        updateSensitivityUi(prefs.getThreshold());
        root.addView(testCard);

        // ---- 6. Cloud brain card ----
        LinearLayout brainCard = makeCard();
        brainCard.addView(sectionTitle("6. Cloud brain (Colab GPT-OSS 20B + fallback)"));
        brainCard.addView(body("Paste the \"Discovery JSON URL\" from your Colab notebook. Vision refreshes "
                + "it silently in the background every 3 minutes with no permission popups, and reconnects "
                + "automatically whenever the tunnel restarts. Add a free Gemini / Groq API key below as "
                + "fallback — this is also required for live Screen Vision & video-eye v" + VideoEyeEngine.VERSION
                + " (since Colab GPT-OSS 20B is text-only). A fully stopped free Colab VM still needs Run all "
                + "in Colab. Keys stay only on this phone."));

        llmCheck = new CheckBox(this);
        llmCheck.setText("Enable cloud brain for questions & multi-step tasks");
        llmCheck.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        llmCheck.setTextColor(COL_TEXT);
        llmCheck.setButtonTintList(ColorStateList.valueOf(0xFFA855F7));
        llmCheck.setPadding(0, dp(6), 0, 0);
        brainCard.addView(llmCheck);

        discoveryInput = makeEditText("Colab discovery JSON URL (https://jsonstorage.com/...)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        brainCard.addView(discoveryInput, editLp());
        keyInput = makeEditText("Fallback / direct API key (free Gemini / Groq, phone only)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        brainCard.addView(keyInput, editLp());
        urlInput = makeEditText("Direct endpoint URL (default: Gemini OpenAI-compatible)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        brainCard.addView(urlInput, editLp());
        modelInput = makeEditText("Direct model (default: " + Prefs.DEFAULT_LLM_MODEL + ")",
                InputType.TYPE_CLASS_TEXT);
        brainCard.addView(modelInput, editLp());
        addButton(brainCard, "Use local AntiGem AI (Qwen3-0.6B, 127.0.0.1:8080)", v -> {
            llmCheck.setChecked(true);
            discoveryInput.setText("");
            urlInput.setText("http://127.0.0.1:8080/v1/chat/completions");
            modelInput.setText("qwen3-0.6b");
            keyInput.setText("local");
            saveBrainSettings();
        });
        addButton(brainCard, "Save brain settings", v -> saveBrainSettings());
        addButton(brainCard, "Check Colab connection now", v -> refreshDiscoveryNow());
        brainStatusView = body("");
        brainStatusView.setPadding(0, dp(8), 0, 0);
        brainCard.addView(brainStatusView);
        root.addView(brainCard);

        // ---- 7. Icon-free / Finish setup card ----
        LinearLayout iconCard = makeCard();
        iconCard.addView(sectionTitle("7. Finish setup & app icon"));
        iconStatusView = body("");
        iconCard.addView(iconStatusView);
        iconToggleBtn = makeButton("Finish Setup & Hide App Icon", COL_VIOLET, 0xFFFFFFFF);
        iconToggleBtn.setOnClickListener(v -> toggleLauncherIcon());
        LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        icLp.setMargins(0, dp(10), 0, 0);
        iconCard.addView(iconToggleBtn, icLp);
        root.addView(iconCard);

        // ---- Footer ----
        TextView footer = new TextView(this);
        footer.setText("Notes: Offline speech uses the bundled Vosk Indian-English model. Android requires "
                + "an APK for background mic, Accessibility, orb overlay and appearing in Settings → Apps "
                + "(for uninstall); hiding the icon removes it only from your home screen / app drawer. "
                + "Add the Vision Quick Settings tile from the notification shade for one-tap control. "
                + "Banking payments/transfers and card details remain refused. No root/Shizuku: silent "
                + "uninstall and true reboot are not possible.");
        footer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.4f);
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
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.2f);
        tv.setTextColor(COL_NAVY);
        tv.setTypeface(null, android.graphics.Typeface.BOLD);
        tv.setPadding(0, 0, 0, dp(7));
        return tv;
    }

    private TextView body(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.0f);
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
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.6f);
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
    // Status & auto-start
    // ---------------------------------------------------------------------

    private boolean hasMicPermission() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasNotifPermission() {
        return Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasAllExtraPerms() {
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return false;
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) return false;
        if (checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) return false;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return false;
        if (Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        return true;
    }

    private boolean isBatteryIgnored() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void maybeAutoStart() {
        if (busy || reenrollMode) return;
        if (!prefs.isEnrolled() || !hasMicPermission()) return;
        if (prefs.isUserStopped() || prefs.isRunning()) return;
        try {
            Intent svc = new Intent(this, VisionService.class).setAction(VisionService.ACTION_START);
            startForegroundService(svc);
            prefs.setSetupDone(true);
            main.postDelayed(this::refreshStatus, 900L);
        } catch (Throwable t) {
            toast("Couldn't start Vision: " + t.getMessage());
        }
    }

    private void refreshStatus() {
        boolean enrolled = prefs.isEnrolled();
        boolean mic = hasMicPermission();
        boolean notif = hasNotifPermission();
        boolean acc = VisionAccessibilityService.isEnabled(this);
        boolean overlay = OrbOverlay.canDraw(this);
        boolean files = PhoneActions.hasFileAccess(this);
        boolean writeSet = Settings.System.canWrite(this);
        boolean battery = isBatteryIgnored();
        int extras = 0;
        int extraTotal = Build.VERSION.SDK_INT >= 31 ? 5 : 4;
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) extras++;
        if (checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED) extras++;
        if (checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) extras++;
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) extras++;
        if (Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            extras++;
        }

        StringBuilder sb = new StringBuilder();
        if (prefs.isRunning()) {
            sb.append("Vision: ACTIVE — ")
                    .append(prefs.isSleeping() ? "SLEEPING (say \"Vision\")" : "AWAKE (listening)")
                    .append('\n');
        } else if (!enrolled || !mic) {
            sb.append("Vision: WAITING FOR SETUP (enroll voice + allow Microphone)\n");
        } else if (prefs.isUserStopped()) {
            sb.append("Vision: OFF (stopped manually)\n");
        } else {
            sb.append("Vision: STARTING...\n");
        }

        if (enrolled) {
            sb.append("Voice profile: ENROLLED as ").append(prefs.getName())
                    .append(" (threshold ").append(String.format(Locale.US, "%.2f", prefs.getThreshold()))
                    .append(")\n");
        } else {
            sb.append("Voice profile: NOT ENROLLED\n");
        }
        sb.append("Mic + Speaker audio: ").append(mic ? "OK" : "MISSING")
                .append(" • Notifications: ").append(notif ? "OK" : "MISSING").append('\n');
        sb.append("Accessibility: ").append(acc ? "ON" : "OFF")
                .append(" • Orb overlay: ").append(overlay ? "ON" : "OFF")
                .append(" • All files: ").append(files ? "ON" : "OFF").append('\n');
        sb.append("Modify settings: ").append(writeSet ? "ON" : "OFF")
                .append(" • Battery opt off: ").append(battery ? "YES" : "NO").append('\n');
        sb.append("Screen Vision + video-eye v").append(VideoEyeEngine.VERSION).append(": ")
                .append(acc && Build.VERSION.SDK_INT >= 30 && !prefs.getLlmKey().isEmpty()
                        ? "READY"
                        : (!acc ? "Enable Accessibility"
                        : (prefs.getLlmKey().isEmpty() ? "Add Gemini key (sec 6)" : "Android 11+ needed")))
                .append('\n');
        sb.append("Contacts / SMS / Call / Camera").append(Build.VERSION.SDK_INT >= 31 ? " / BT" : "")
                .append(": ").append(extras).append('/').append(extraTotal).append(" granted\n");

        if (prefs.isLlmEnabled() && !prefs.getDiscoveryUrl().isEmpty()) {
            String cs = prefs.getColabState();
            sb.append("Colab brain: ").append(cs.isEmpty() ? "checking..." : cs.toUpperCase(Locale.ROOT)).append('\n');
        }
        String sched = TaskScheduler.describeForUi(this);
        if (!sched.isEmpty()) sb.append("Tasks: ").append(sched).append('\n');

        float score = prefs.getLastScore();
        if (score >= 0f) {
            sb.append("Last voice match: ").append(String.format(Locale.US, "%.2f", score))
                    .append(" (need ").append(String.format(Locale.US, "%.2f", prefs.getThreshold())).append(")");
            long heard = prefs.getLastHeard();
            if (heard > 0) {
                long ago = Math.max(0L, (System.currentTimeMillis() - heard) / 1000L);
                sb.append(" • ").append(ago).append("s ago");
            }
            sb.append('\n');
        }
        if (prefs.isRunning() && !prefs.isModelReady()) sb.append("Loading offline voice model...\n");
        String err = prefs.getLastError();
        if (!err.isEmpty()) sb.append("Last note: ").append(err).append('\n');
        statusView.setText(sb.toString().trim());

        resumeBtn.setVisibility(enrolled && mic && !prefs.isRunning() && prefs.isUserStopped()
                ? View.VISIBLE : View.GONE);

        if (voiceInfoView != null && previewSpeech != null) {
            voiceInfoView.setText(previewSpeech.getVoiceInfo());
        }

        if (!busy) {
            if (enrolled && !reenrollMode) {
                enrollInfoView.setText("Enrolled as " + prefs.getName()
                        + ". Voiceprint stays only on this phone. Tap Re-enroll below to replace it.");
                enrollFields.setVisibility(View.GONE);
                reenrollBtn.setVisibility(View.VISIBLE);
            } else {
                enrollInfoView.setText("Enter your name and tap Record. Say only \"Hello\" three times "
                        + "(4 seconds per sample). Vision starts automatically right after enrollment.");
                enrollFields.setVisibility(View.VISIBLE);
                reenrollBtn.setVisibility(View.GONE);
            }
        }
        enrollBtn.setEnabled(!busy);
        reenrollBtn.setEnabled(!busy);
        testBtn.setEnabled(!busy && enrolled);

        boolean hidden = LauncherHelper.isIconHidden(this);
        if (hidden) {
            iconStatusView.setText("App icon is HIDDEN from the home screen / app drawer. Vision stays "
                    + "installed in Settings → Apps (for uninstall). Reopen settings anytime from the "
                    + "notification Settings button, the Quick Settings tile, or by saying \"open vision settings\".");
            iconToggleBtn.setText("Show App Icon on Home Screen");
            iconToggleBtn.setBackgroundTintList(ColorStateList.valueOf(COL_LIGHT_BTN));
            iconToggleBtn.setTextColor(COL_NAVY);
        } else {
            iconStatusView.setText("Once enrollment and permissions are done, hide Vision's launcher icon "
                    + "so it works cleanly in the background with no app icon clutter. You can still manage "
                    + "it from the notification, Quick Settings tile, or uninstall in Settings → Apps.");
            iconToggleBtn.setText("Finish Setup & Hide App Icon");
            iconToggleBtn.setBackgroundTintList(ColorStateList.valueOf(COL_VIOLET));
            iconToggleBtn.setTextColor(0xFFFFFFFF);
        }
    }

    // ---------------------------------------------------------------------
    // Guided one-shot permission wizard
    // ---------------------------------------------------------------------

    private void startPermissionWizard() {
        guidedWizard = true;
        waitingForSpecialPerm = false;
        wizardStep = 0;
        advanceWizard();
    }

    private void advanceWizard() {
        if (!guidedWizard) return;
        while (wizardStep < 7) {
            int step = wizardStep++;
            if (step == 0 && (!hasMicPermission() || !hasNotifPermission())) {
                toast("Step 1/7: Allow Microphone & Notifications.");
                requestCorePermissions();
                return;
            }
            if (step == 1 && !hasAllExtraPerms()) {
                toast("Step 2/7: Allow Contacts, SMS, Call, Camera & Bluetooth Audio.");
                requestExtraPermissions();
                return;
            }
            if (step == 2 && !VisionAccessibilityService.isEnabled(this)) {
                waitingForSpecialPerm = true;
                openAccessibilitySettings();
                return;
            }
            if (step == 3 && !OrbOverlay.canDraw(this)) {
                waitingForSpecialPerm = true;
                openOverlaySettings();
                return;
            }
            if (step == 4 && !PhoneActions.hasFileAccess(this)) {
                waitingForSpecialPerm = true;
                requestAllFiles();
                return;
            }
            if (step == 5 && !Settings.System.canWrite(this)) {
                waitingForSpecialPerm = true;
                requestWriteSettings();
                return;
            }
            if (step == 6 && !isBatteryIgnored()) {
                waitingForSpecialPerm = true;
                requestIgnoreBattery();
                return;
            }
        }
        guidedWizard = false;
        waitingForSpecialPerm = false;
        toast("All setup steps visited! Vision is ready.");
        refreshStatus();
        maybeAutoStart();
    }

    private void requestCorePermissions() {
        List<String> perms = new ArrayList<>();
        perms.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS);
        requestPermissions(perms.toArray(new String[0]), REQ_CORE);
    }

    private void requestExtraPermissions() {
        List<String> perms = new ArrayList<>();
        perms.add(Manifest.permission.READ_CONTACTS);
        perms.add(Manifest.permission.SEND_SMS);
        perms.add(Manifest.permission.CALL_PHONE);
        perms.add(Manifest.permission.CAMERA);
        if (Build.VERSION.SDK_INT >= 31) perms.add(Manifest.permission.BLUETOOTH_CONNECT);
        requestPermissions(perms.toArray(new String[0]), REQ_EXTRA);
    }

    private void openAccessibilitySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            toast("Find \"Vision phone control\" and turn it ON.");
        } catch (Throwable t) {
            toast("Couldn't open Accessibility settings.");
            waitingForSpecialPerm = false;
        }
    }

    private void openOverlaySettings() {
        if (OrbOverlay.canDraw(this)) {
            toast("Overlay permission is already granted.");
            return;
        }
        try {
            startActivity(OrbOverlay.settingsIntent(this));
            toast("Allow display over other apps for the Vision orb.");
        } catch (Throwable t) {
            toast("Couldn't open overlay settings.");
            waitingForSpecialPerm = false;
        }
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
                    waitingForSpecialPerm = false;
                }
            }
        } else {
            waitingForSpecialPerm = false;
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
            waitingForSpecialPerm = false;
        }
    }

    private void requestIgnoreBattery() {
        if (isBatteryIgnored()) {
            toast("Battery optimization is already disabled for Vision.");
            return;
        }
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
            toast("Choose Allow so Vision stays ready continuously.");
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Throwable t2) {
                toast("Couldn't open battery optimization settings.");
                waitingForSpecialPerm = false;
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CORE && !hasMicPermission()) {
            toast("Microphone permission is required for enrollment and \"Vision\".");
        }
        refreshStatus();
        if (guidedWizard) {
            main.postDelayed(this::advanceWizard, 250L);
        } else {
            maybeAutoStart();
        }
    }

    // ---------------------------------------------------------------------
    // Female natural voice picker & speed
    // ---------------------------------------------------------------------

    private void showVoicePicker(final String lang) {
        if (previewSpeech == null || !previewSpeech.isReady()) {
            toast("Voice engine is still loading, try again in a second.");
            return;
        }
        final List<SpeechOutput.VoiceOption> opts = previewSpeech.listVoicesForLang(lang);
        if (opts.isEmpty()) {
            toast("No " + ("hi".equals(lang) ? "Hindi" : "English") + " voices found. Tap Google TTS Voice Settings.");
            return;
        }
        String current = "hi".equals(lang) ? prefs.getHiVoiceName() : prefs.getEnVoiceName();
        String[] labels = new String[opts.size() + 1];
        labels[0] = "Auto (best female HD voice)";
        int checked = current.isEmpty() ? 0 : -1;
        for (int i = 0; i < opts.size(); i++) {
            labels[i + 1] = opts.get(i).label;
            if (opts.get(i).name.equals(current)) checked = i + 1;
        }
        String title = "hi".equals(lang) ? "Select Hindi female voice" : "Select English female voice";
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    String chosen = which == 0 ? "" : opts.get(which - 1).name;
                    if ("hi".equals(lang)) prefs.setHiVoiceName(chosen);
                    else prefs.setEnVoiceName(chosen);
                    notifyVoiceReload();
                    dialog.dismiss();
                    toast("Voice updated.");
                    main.postDelayed(() -> {
                        refreshStatus();
                        if (previewSpeech != null) previewSpeech.speakSampleBilingual();
                    }, 220L);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void applySensitivity(float val) {
        prefs.setThreshold(val);
        if (sensitivityBar != null) {
            sensitivityBar.setProgress(Math.max(0, Math.min(40, Math.round((val - 0.35f) * 100f))));
        }
        updateSensitivityUi(val);
        refreshStatus();
        toast("Voice sensitivity set to " + String.format(Locale.US, "%.2f", val));
    }

    private void updateSensitivityUi(float val) {
        if (sensitivityLabel != null) {
            sensitivityLabel.setText("Voice match threshold: "
                    + String.format(Locale.US, "%.2f", val)
                    + " (lower = wakes more easily • higher = stricter)");
        }
        if (sensEasyBtn != null && sensBalBtn != null && sensStrictBtn != null) {
            sensEasyBtn.setBackgroundTintList(ColorStateList.valueOf(val <= 0.49f ? COL_VIOLET : COL_LIGHT_BTN));
            sensBalBtn.setBackgroundTintList(ColorStateList.valueOf(val > 0.49f && val <= 0.60f ? COL_VIOLET : COL_LIGHT_BTN));
            sensStrictBtn.setBackgroundTintList(ColorStateList.valueOf(val > 0.60f ? COL_VIOLET : COL_LIGHT_BTN));
        }
    }

    private void setSpeechRate(float rate) {
        prefs.setSpeechRate(rate);
        updateRateButtons();
        notifyVoiceReload();
        toast("Voice speed set to " + String.format(Locale.US, "%.2f×", rate));
    }

    private void updateRateButtons() {
        if (rateSlowBtn == null || rateNormBtn == null || rateFastBtn == null) return;
        float r = prefs.getSpeechRate();
        int sel = COL_VIOLET;
        int off = COL_LIGHT_BTN;
        rateSlowBtn.setBackgroundTintList(ColorStateList.valueOf(r < 0.96f ? sel : off));
        rateNormBtn.setBackgroundTintList(ColorStateList.valueOf(r >= 0.96f && r <= 1.04f ? sel : off));
        rateFastBtn.setBackgroundTintList(ColorStateList.valueOf(r > 1.04f ? sel : off));
    }

    private void notifyVoiceReload() {
        if (previewSpeech != null) previewSpeech.reloadVoicesFromPrefs();
        if (prefs.isRunning()) {
            try {
                startService(new Intent(this, VisionService.class)
                        .setAction(VisionService.ACTION_RELOAD_VOICE));
            } catch (Throwable ignored) {}
        }
    }

    private void openTtsSettings() {
        try {
            startActivity(new Intent("com.android.settings.TTS_SETTINGS"));
            toast("Choose Google Speech Recognition & Synthesis and download HD Hindi & English voices.");
        } catch (Throwable t) {
            toast("Couldn't open TTS settings.");
        }
    }

    // ---------------------------------------------------------------------
    // Launcher icon hide / restore
    // ---------------------------------------------------------------------

    private void toggleLauncherIcon() {
        boolean hidden = LauncherHelper.isIconHidden(this);
        if (hidden) {
            if (LauncherHelper.setIconHidden(this, false)) {
                toast("App icon restored (some launchers update after a moment or restart).");
            } else {
                toast("Couldn't restore app icon.");
            }
            refreshStatus();
            return;
        }
        if (!prefs.isEnrolled() || !hasMicPermission()) {
            toast("Finish voice enrollment and Microphone permission before hiding the icon.");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Hide Vision app icon?")
                .setMessage("Vision will vanish from your home screen and app drawer and run quietly in the background.\n\n"
                        + "• Reopen settings: tap Settings in Vision's notification, add the Vision Quick Settings tile, or say \"open vision settings\".\n"
                        + "• Uninstall anytime: Android Settings → Apps → Vision → Uninstall.\n\n"
                        + "Some launchers need a restart before the icon disappears.")
                .setPositiveButton("Hide & finish", (d, w) -> {
                    prefs.setSetupDone(true);
                    prefs.setUserStopped(false);
                    maybeAutoStart();
                    if (LauncherHelper.setIconHidden(this, true)) {
                        toast("Setup complete! Vision icon hidden.");
                        refreshStatus();
                        main.postDelayed(this::finish, 600L);
                    } else {
                        toast("Couldn't hide app icon on this device.");
                    }
                })
                .setNegativeButton("Keep icon", null)
                .show();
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
        if (t.matches("^(?:.*\\s)?(?:hello|helo|hallo|hlo|hello\\s+hello|hi|hay|hey|vision|visual"
                + "|wishing|wejan)(?:\\s+.*)?$")) {
            return true;
        }
        String n = Wake.normalize(name);
        if (!n.isEmpty()) {
            String first = n.split("\\s+")[0];
            if (first.length() >= 3 && t.contains(first)) return true;
        }
        return false;
    }

    private void pauseServiceForMic() {
        if (!prefs.isRunning()) return;
        try {
            startService(new Intent(this, VisionService.class)
                    .setAction(VisionService.ACTION_PAUSE_FOR_ENROLL));
        } catch (Throwable ignored) {
            try { stopService(new Intent(this, VisionService.class)); } catch (Throwable ignored2) {}
        }
    }

    private void startEnrollment() {
        if (busy) return;
        if (!hasMicPermission()) {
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
        final boolean wasRunning = prefs.isRunning();

        busy = true;
        setBusyUi(true);
        enrollInfoView.setText("Preparing offline voice model (first time takes a few seconds)...");

        io.execute(() -> {
            Model model = null;
            Recognizer recognizer = null;
            try {
                if (wasRunning) {
                    postUi(this::pauseServiceForMic);
                    sleepQuiet(700);
                }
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
                        throw new IOException("Sample " + idx + " didn't sound like \"" + phrase
                                + "\" (heard \"" + heard + "\"). Please say \"" + phrase + "\" clearly.");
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
                float threshold = Math.max(0.45f, Math.min(0.56f, minSim - 0.25f));
                String encoded = VoicePrint.encode(centroid);
                if (encoded == null || encoded.isEmpty()) throw new IOException("Could not encode voiceprint.");

                prefs.saveVoiceprint(finalName, encoded, threshold);
                prefs.setSetupDone(true);
                prefs.setUserStopped(false);
                prefs.setLastError("");
                final String done = "Enrolled " + finalName + "! Sample scores: " + sims
                        + ". Threshold: " + String.format(Locale.US, "%.2f", threshold)
                        + ". Vision is starting automatically — say \"Vision\"!";
                postUi(() -> {
                    busy = false;
                    reenrollMode = false;
                    setBusyUi(false);
                    enrollInfoView.setText(done);
                    toast("Voice enrolled! Vision is starting...");
                    refreshStatus();
                    maybeAutoStart();
                });
            } catch (Throwable t) {
                final String err = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                postUi(() -> {
                    busy = false;
                    setBusyUi(false);
                    enrollInfoView.setText("Enrollment failed: " + err);
                    toast("Enrollment failed. Please try again.");
                    refreshStatus();
                    if (wasRunning) maybeAutoStart();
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
        if (!hasMicPermission()) {
            toast("Grant Microphone permission first.");
            requestCorePermissions();
            return;
        }
        final boolean wasRunning = prefs.isRunning();
        busy = true;
        setBusyUi(true);
        testResultView.setText("Recording for 3 seconds... say any sentence now.");

        io.execute(() -> {
            if (wasRunning) {
                postUi(this::pauseServiceForMic);
                sleepQuiet(650);
            } else {
                sleepQuiet(400);
            }
            short[] pcm = AudioUtil.recordSeconds(3);
            if (pcm == null) {
                postUi(() -> {
                    busy = false;
                    setBusyUi(false);
                    testResultView.setText("Recording failed. Check the microphone and try again.");
                    refreshStatus();
                    if (wasRunning) maybeAutoStart();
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
                    if (wasRunning) maybeAutoStart();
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
                if (wasRunning) maybeAutoStart();
            });
        });
    }

    private void setBusyUi(boolean isBusy) {
        enrollBtn.setEnabled(!isBusy);
        reenrollBtn.setEnabled(!isBusy);
        testBtn.setEnabled(!isBusy && prefs.isEnrolled());
        nameInput.setEnabled(!isBusy);
        wizardBtn.setEnabled(!isBusy);
    }

    private void postUi(Runnable r) {
        main.post(r);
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
        boolean localUrl = LlmBrain.isLocalUrl(url);
        if (!url.startsWith("https://") && !localUrl) {
            toast("Endpoint URL must start with https:// (or http://127.0.0.1 for local AntiGem AI)");
            return;
        }
        if (localUrl && key.isEmpty()) key = "local";
        String model = modelInput.getText().toString().trim();
        if (model.isEmpty()) model = Prefs.DEFAULT_LLM_MODEL;
        String oldDiscovery = prefs.getDiscoveryUrl();
        prefs.saveLlm(enabled, key, url, model);
        if (!discovery.equals(oldDiscovery)) {
            prefs.setDiscoveryUrl(discovery);
            prefs.clearDiscovered();
            prefs.setColabState("");
        }
        updateBrainStatus();
        toast("Brain settings saved on this phone.");
    }

    private void refreshDiscoveryNow() {
        String discovery = discoveryInput.getText().toString().trim();
        if (!discovery.startsWith("https://")) {
            toast("Paste the Colab discovery JSON URL first.");
            return;
        }
        toast("Checking Colab connection...");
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
                String cstate = prefs.getColabState();
                String status = prefs.getDiscoveredStatus();
                if ("ready".equalsIgnoreCase(cstate)) {
                    long ago = Math.max(0L, (System.currentTimeMillis() - prefs.getDiscoveredAt()) / 1000L);
                    sb.append("Colab GPT-OSS: LIVE (checked ").append(ago).append("s ago) — auto-reconnects silently\n");
                } else if (!cstate.isEmpty()) {
                    sb.append("Colab GPT-OSS: ").append(cstate.toUpperCase(Locale.ROOT))
                            .append(" — retrying silently every 3 min\n");
                } else if ("ready".equalsIgnoreCase(status) && !prefs.getDiscoveredUrl().isEmpty()) {
                    sb.append("Colab GPT-OSS: discovery cached — verifying live health\n");
                } else {
                    sb.append("Colab GPT-OSS: not fetched yet — tap Check Colab connection now\n");
                }
            } else {
                sb.append("Colab discovery: not set (optional)\n");
            }
            String key = prefs.getLlmKey();
            if (!key.isEmpty()) {
                String tail = key.length() >= 4 ? key.substring(key.length() - 4) : "****";
                sb.append("Fallback endpoint: ").append(prefs.getLlmModel())
                        .append(" • key ending ").append(tail).append(" (phone only)\n");
            } else if (!disc.isEmpty()) {
                sb.append("Fallback endpoint: none (add a free Gemini / Groq key for 24/7 backup)\n");
            }
        } else if (prefs.isLlmEnabled()) {
            sb.append("Brain: ON but no discovery URL or API key is saved.");
        } else {
            sb.append("Brain: OFF — offline rules only.");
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
