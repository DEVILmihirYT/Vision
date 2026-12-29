package com.devilmihir.vision;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rule-based Hinglish/English command parser. Handles common phone actions
 * fully offline; anything else can optionally go to the user's cloud brain.
 */
public final class CommandProcessor {
    private static final long PENDING_TIMEOUT_MS = 15000L;

    private static final Set<String> YES_WORDS = new HashSet<>(Arrays.asList(
            "yes", "yeah", "yep", "yup", "haan", "han", "ha", "ji", "ji haan", "ok", "okay",
            "sure", "confirm", "confirmed", "karo", "kardo", "kro", "bilkul", "sahi", "correct",
            "right", "affirmative", "y", "haan karo", "kar do", "kardo", "do it", "go ahead",
            "yes do it", "haan bilkul", "yes please", "please do"));

    private static final Set<String> NO_WORDS = new HashSet<>(Arrays.asList(
            "no", "nope", "nahi", "nahin", "na", "cancel", "ruko", "mat", "mat karo", "abort",
            "negative", "n", "stop", "don't", "dont", "do not", "na karo", "cancel it"));

    private static final Pattern SAFETY_BLOCK = Pattern.compile(
            ".*\\b(password|passcode|pass code|otp|pin|upi|bank|banking|payment|payments|"
                    + "pay bill|pay money|credit card|debit card|cvv|net banking|send money|"
                    + "transfer money|money transfer|balance check|account number)\\b.*");

    private static final Pattern PATH_HINT = Pattern.compile(
            ".*(/|\\\\|\\bsdcard\\b|^~|\\bdot\\b|\\.[a-z0-9]{2,5}$|"
                    + "\\b(file|folder|directory)\\b|"
                    + "^(download|downloads|documents|dcim|pictures|photos|music|movies|alarms|"
                    + "ringtones|notifications|podcasts|audiobooks)\\b).*",
            Pattern.DOTALL);

    private static final Pattern PHOTO_CMD = Pattern.compile(
            "^(?:please\\s+)?(?:camera\\s+se\\s+)?(?:"
                    + "(?:take|click|capture|snap|kheencho|kheench|khincho|khinch|le|lo|lelo)\\s+"
                    + "(?:a\\s+|an\\s+|ek\\s+|my\\s+|the\\s+)?(?:photo|picture|pic|selfie|tasveer|image)"
                    + "|(?:photo|picture|pic|selfie|tasveer|image|photo\\s+camera)\\s+(?:se\\s+)?"
                    + "(?:click|take|capture|kheencho|kheench|khincho|khinch|le|lo|lelo)"
                    + ")\\s*(?:karo|karna|kar\\s+do|do|now|please|lelo)?$");

    private static final Pattern DELAY_PREFIX = Pattern.compile(
            "^(\\d+(?:\\.\\d+)?|[a-z]+)\\s*"
                    + "(seconds?|secs?|minutes?|mins?|hours?|hrs?|ghant[ae]|ghanto|ghanton|min|sec|hr|s|m|h)\\b"
                    + "\\s*(?:ke\\s+baad|ke\\s+bad|baad|bad|mein|me|after|later)?\\s*(.*)$");

    private static final Pattern DELAY_SUFFIX = Pattern.compile(
            "^(.+?)\\s+(\\d+(?:\\.\\d+)?|[a-z]+)\\s*"
                    + "(seconds?|secs?|minutes?|mins?|hours?|hrs?|ghant[ae]|ghanto|ghanton|min|sec|hr|s|m|h)"
                    + "\\s+(?:ke\\s+baad|ke\\s+bad|baad|bad|mein|me|later)$");

    private static final Pattern DELAY_SUFFIX_EN = Pattern.compile(
            "^(.+?)\\s+(?:after|in)\\s+(\\d+(?:\\.\\d+)?|[a-z]+)\\s*"
                    + "(seconds?|secs?|minutes?|mins?|hours?|hrs?|ghant[ae]|ghanto|ghanton|min|sec|hr|s|m|h)$");

    /** Destructive / outward actions are never scheduled silently. */
    private static final Pattern SCHEDULE_UNSAFE = Pattern.compile(
            ".*\\b(uninstall|delete|remove|erase|format|wipe|power\\s+off|shut\\s*down|restart|reboot|"
                    + "send|sms|text|message|whatsapp|telegram|call|dial|pay|payment|bank|transfer|"
                    + "order|purchase)\\b.*");

    private static final Pattern SCHEDULE_SECRET = Pattern.compile(
            ".*\\b(otp|password|passcode|pass\\s+code|pin|secret|upi|bank|banking|payment|"
                    + "credit\\s+card|debit\\s+card|cvv|account\\s+number)\\b.*");

    private final Context ctx;
    private final Prefs prefs;
    private final VisionHost host;
    private final SpeechOutput speech;
    private final LlmBrain llm;
    private LlmBrain.OrbHost orbHost;

    private volatile Runnable pendingAction = null;
    private volatile long pendingAt = 0L;

    /**
     * Pure phone actions stay silent: no spoken confirmation and no orb. Only
     * conversational answers (questions, info, help, errors, confirmations)
     * speak and show the orb.
     */
    private boolean silentTurn = true;

    /** Rough intent check: does this sound like a question / conversation rather than an action? */
    private static final Pattern QUESTION_LIKE = Pattern.compile(
            ".*\\b(what|why|how|when|where|who|whom|whose|which|is|are|was|were|can|could|"
                    + "should|would|will|tell\\s+me|explain|describe|define|meaning|compare|"
                    + "difference|translate|calculate|solve|suggest|recommend|give\\s+me|"
                    + "kya|kyaa|kaun|kaise|kaisay|kyu|kyun|kab|kahan|kitna|kitne|kitni|batao|bata|"
                    + "samjhao|samjha|matlab|joke|story|shayari|news|weather|mausam|capital|price|"
                    + "rate|score|result|summary|summarize|hello|hi|hey|good\\s+morning|good\\s+evening|"
                    + "good\\s+night|thanks|thank\\s+you|who\\s+are\\s+you|your\\s+name|tum\\s+kaun|"
                    + "aap\\s+kaun|search|browse|internet|web|google|dhundo|dhoondo|khojo).*",
            Pattern.DOTALL);

    public CommandProcessor(Context ctx, Prefs prefs, VisionHost host, SpeechOutput speech) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = prefs;
        this.host = host;
        this.speech = speech;
        this.llm = new LlmBrain(this.ctx, prefs, host, speech);
    }

    /** Aborts any in-flight cloud brain request/stream (used for barge-in). */
    public void cancelBrainWork() {
        try { llm.cancelCurrent(); } catch (Throwable ignored) {}
    }

    /** Passes the orb controller through to the brain so it can animate while thinking/speaking. */
    public void setOrbHost(LlmBrain.OrbHost orbHost) {
        this.orbHost = orbHost;
        llm.setOrbHost(orbHost);
    }

    public synchronized boolean hasPendingConfirmation() {
        if (pendingAction == null) return false;
        if (SystemClock.elapsedRealtime() - pendingAt > PENDING_TIMEOUT_MS) {
            pendingAction = null;
            return false;
        }
        return true;
    }

    public synchronized void clearPending() {
        pendingAction = null;
    }

    private synchronized void setPending(Runnable action) {
        pendingAction = action;
        pendingAt = SystemClock.elapsedRealtime();
    }

    private synchronized Runnable takePending() {
        Runnable r = pendingAction;
        pendingAction = null;
        return r;
    }

    private void confirm(String prompt, Runnable action) {
        setPending(action);
        // Confirmation prompts are safety-critical and always spoken.
        speech.speak(prompt + " Say yes to confirm, or no to cancel.");
    }

    /** Result of a pure phone action: silent on success, speaks only failures. */
    private void say(PhoneActions.Result r) {
        if (r == null) return;
        if (!silentTurn || !r.ok) speech.speak(r.message);
    }

    /** Result that is itself the answer (battery, file contents, folder listing): always spoken. */
    private void sayAnswer(PhoneActions.Result r) {
        if (r == null) return;
        ensureOrbForAnswer();
        speech.speak(r.message);
    }

    private void ensureOrbForAnswer() {
        if (orbHost != null) {
            try { orbHost.onBrainThinking(); } catch (Throwable ignored) {}
        }
    }

    /** Conversational speech (answers, help, refusals, errors): shows the orb and speaks. */
    private void answerSpeak(String text) {
        if (text == null || text.trim().isEmpty()) return;
        ensureOrbForAnswer();
        speech.speak(text);
    }

    /** Action feedback: success stays silent; failures are spoken so nothing fails invisibly. */
    private void actionSpeak(boolean ok, String okMessage) {
        if (!ok) speech.speak(okMessage);
    }

    private void hideOrbForAction() {
        if (orbHost != null) {
            try { orbHost.onBrainAction(); } catch (Throwable ignored) {}
        }
    }

    public static boolean isQuestionLike(String text) {
        if (text == null) return false;
        String t = text.trim();
        if (t.isEmpty()) return false;
        if (t.endsWith("?")) return true;
        return QUESTION_LIKE.matcher(Wake.normalize(t)).matches();
    }

    private boolean handleConfirmation(String norm) {
        Runnable pending;
        synchronized (this) {
            if (pendingAction == null) return false;
            if (SystemClock.elapsedRealtime() - pendingAt > PENDING_TIMEOUT_MS) {
                pendingAction = null;
                return false;
            }
            pending = pendingAction;
        }
        if (YES_WORDS.contains(norm)) {
            takePending();
            silentTurn = true;
            hideOrbForAction();
            pending.run();
            return true;
        }
        if (NO_WORDS.contains(norm)) {
            takePending();
            answerSpeak("Cancelled.");
            return true;
        }
        // User said something else: drop the pending action and process the new command.
        takePending();
        return false;
    }

    /** Entry point. rawText is the speaker-verified transcript (without the wake phrase). */
    public void process(String rawText) {
        if (rawText == null) return;
        final String original = rawText.trim();
        if (original.isEmpty()) return;
        // A new user turn has begun: lift any barge-in speech suppression from
        // the previous reply (the single command worker guarantees the old
        // turn has fully finished before this point).
        speech.beginNewTurn();
        final String lower = original.toLowerCase(Locale.ROOT);
        final String norm = Wake.normalize(original);

        silentTurn = true;
        if (handleConfirmation(norm)) return;
        hideOrbForAction();

        // ---- Vision control ----
        if (isStopSession(norm)) {
            host.requestStop();
            return;
        }
        if (isSleepCommand(norm)) {
            host.requestSleep();
            return;
        }
        if (isOpenSettingsCommand(norm)) {
            try {
                android.content.Intent i = new android.content.Intent(ctx, MainActivity.class)
                        .putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
                ctx.startActivity(i);
            } catch (Throwable t) {
                answerSpeak("I couldn't open Vision settings.");
            }
            return;
        }

        // ---- One-time secret typing (typed once; never stored, spoken back, or sent to a brain) ----
        if (handleOneTimeSecret(original, lower)) return;

        // ---- Saved mobile PIN unlock (PIN is Keystore-encrypted on this phone) ----
        if (handleUnlock(norm)) return;

        // ---- Safety guard (banking, payments, card details and anything secret-related we can't do safely) ----
        if (SAFETY_BLOCK.matcher(norm).matches()) {
            answerSpeak("Sorry, I cannot do banking, payments, transfers or card actions. "
                    + "To type an OTP or password once, say: type otp 123456. "
                    + "To unlock the phone with your saved PIN, say: unlock phone.");
            return;
        }

        // ---- Delayed / waiting tasks (up to 24 h, runs even while Vision sleeps) ----
        if (handleDelayedTask(norm)) return;

        // ---- Uninstall app (must come before file delete) ----
        if (handleUninstall(original, lower)) return;

        // ---- Power / restart / lock ----
        if (handlePowerAndLock(norm)) return;

        // ---- Calls & SMS ----
        if (handleSms(original, lower)) return;
        if (handleCall(original, lower)) return;

        // ---- Files ----
        if (handleFiles(original, lower)) return;

        // ---- Clearing text fields ----
        if (norm.equals("clear text") || norm.equals("clear the text") || norm.equals("clear field")
                || norm.equals("clear the field") || norm.equals("clear text field")) {
            VisionAccessibilityService acc = VisionAccessibilityService.getInstance();
            if (acc == null) {
                speech.speak("Accessibility is off. Enable Vision's accessibility service first.");
            } else {
                boolean ok = acc.setTextOnFocused("");
                actionSpeak(ok, "I couldn't find a text field.");
            }
            return;
        }

        // ---- Navigation & browser ----
        if (handleGlobalPanels(norm)) return;
        if (handleSearchAndWeb(original, lower, norm)) return;

        // ---- Photos (background camera capture) ----
        if (handlePhoto(norm)) return;

        // ---- Live screen vision & video-eye v0.1.6 ----
        if (handleVideoEye(original, lower, norm)) return;
        if (handleReadScreen(original, norm)) return;
        if (handleScroll(norm)) return;
        if (handleTap(original, lower)) return;
        if (handleType(original, lower)) return;

        // ---- Open / launch apps ----
        if (handleOpenApp(original, lower, norm)) return;

        // ---- Volume / brightness / torch / connectivity / media ----
        if (handleVolume(norm)) return;
        if (handleBrightness(norm)) return;
        if (handleTorch(norm)) return;
        if (handleConnectivity(norm)) return;
        if (handleMedia(norm)) return;

        // ---- Small talk / info ----
        if (handleInfo(norm)) return;

        // ---- Optional cloud brain fallback ----
        if (llm.isConfigured()) {
            boolean conversational = isQuestionLike(original);
            silentTurn = !conversational;
            llm.handle(original, conversational);
        } else {
            answerSpeak("I don't know that command yet. Add a free brain key in Vision settings, or say help.");
        }
    }

    // ---------------------------------------------------------------------
    // Saved PIN unlock & one-time secret typing
    // ---------------------------------------------------------------------

    private boolean handleUnlock(String n) {
        boolean unlock = n.equals("unlock") || n.equals("unlock phone") || n.equals("unlock the phone")
                || n.equals("unlock my phone") || n.equals("unlock screen") || n.equals("unlock the screen")
                || n.equals("phone unlock") || n.equals("phone unlock karo") || n.equals("mobile unlock")
                || n.equals("mobile unlock karo") || n.equals("unlock karo") || n.equals("unlock kar do")
                || n.equals("unlock phone karo") || n.equals("phone kholo") || n.equals("mobile kholo")
                || n.equals("screen kholo") || n.equals("phone open karo") || n.equals("unlock karo phone")
                || n.equals("screen unlock karo") || n.equals("lock open karo")
                || n.equals("pin dalo") || n.equals("pin daalo") || n.equals("pin daal do")
                || n.equals("pin enter karo") || n.equals("enter pin") || n.equals("enter the pin")
                || n.equals("pin se unlock karo") || n.equals("pin se kholo");
        if (!unlock) return false;
        say(PhoneActions.unlockWithSavedPin(ctx));
        return true;
    }

    /** Digits/words like "one two three" -> "123". Returns null if not purely numeric. */
    private static String convertSpokenDigits(String raw) {
        if (raw == null) return null;
        String[] tokens = raw.trim().toLowerCase(Locale.ROOT).split("[\\s\\-,]+");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tokens.length; i++) {
            String tok = tokens[i];
            if (tok.isEmpty()) continue;
            if (tok.equals("double") || tok.equals("triple")) {
                if (i + 1 >= tokens.length) return null;
                String d = tokenDigit(tokens[++i]);
                if (d == null) return null;
                sb.append(d);
                if (tok.equals("triple")) sb.append(d);
                sb.append(d);
                continue;
            }
            String d = tokenDigit(tok);
            if (d == null) return null;
            sb.append(d);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static String tokenDigit(String tok) {
        if (tok == null || tok.isEmpty()) return null;
        boolean allDigits = true;
        for (int i = 0; i < tok.length(); i++) {
            if (!Character.isDigit(tok.charAt(i))) { allDigits = false; break; }
        }
        if (allDigits) return tok;
        switch (tok) {
            case "zero": case "oh": case "o": return "0";
            case "one": return "1";
            case "two": case "to": case "too": return "2";
            case "three": return "3";
            case "four": case "for": return "4";
            case "five": return "5";
            case "six": return "6";
            case "seven": return "7";
            case "eight": case "ate": return "8";
            case "nine": return "9";
            default: return null;
        }
    }

    /**
     * Handles explicit one-time secret entry like "type otp 123456",
     * "enter password blue42", "otp dalo 123456", "my password is blue42".
     * The secret is typed into the focused field once and then dropped: it is
     * never saved, logged, spoken aloud, or sent to the cloud brain.
     */
    private boolean handleOneTimeSecret(String original, String lower) {
        String kind = "(password|passcode|pass\\s+code|otp|pin|secret\\s+code)";
        Matcher m = Pattern.compile(
                "^(?:type|enter|fill|likho|write|put)\\s+(?:the\\s+|my\\s+|this\\s+|one\\s+time\\s+)?"
                        + kind + "\\s*[:\\-]?\\s+(.+)$").matcher(lower);
        if (!m.matches()) {
            m = Pattern.compile("^" + kind
                    + "\\s+(?:dalo|daal\\s+do|daalo|likho|type\\s+karo|enter\\s+karo|fill\\s+karo)\\s+(.+)$")
                    .matcher(lower);
        }
        if (!m.matches()) {
            m = Pattern.compile("^(?:my\\s+|the\\s+)?" + kind + "\\s+(?:is|hai)\\s+(.+)$").matcher(lower);
        }
        if (!m.matches()) {
            // Plain numeric form while a field is already focused: "otp 123456", "pin 4321".
            m = Pattern.compile("^(otp|pin)\\s*[:\\-]?\\s+(.+)$").matcher(lower);
        }
        if (!m.matches()) return false;

        String label = m.group(1).replaceAll("\\s+", " ");
        String rawValue = orig(original, m, 2).trim();
        // "type my password is blue42" / "enter otp is 123456" -> drop the copula.
        String rawLower = rawValue.toLowerCase(Locale.ROOT);
        if (rawLower.startsWith("is ")) rawValue = rawValue.substring(3).trim();
        else if (rawLower.startsWith("hai ")) rawValue = rawValue.substring(4).trim();
        if (rawValue.isEmpty()) return false;

        boolean numericKind = label.equals("otp") || label.equals("pin") || label.equals("secret code");
        String value;
        if (numericKind) {
            value = convertSpokenDigits(rawValue);
            if (value == null || value.length() < 3) return false;
        } else {
            String vn = Wake.normalize(rawValue);
            if (vn.isEmpty()) return false;
            // Don't treat "password kya hai / change karo / bhool gaya" style questions as a secret.
            if (vn.equals("kya hai") || vn.equals("kya h") || vn.equals("batao")
                    || vn.equals("change karo") || vn.equals("reset karo")
                    || vn.equals("bhool gaya") || vn.equals("bhul gaya")
                    || vn.equals("bhool gya") || vn.equals("dalo") || vn.equals("daal do")
                    || vn.equals("likho") || vn.equals("type karo") || vn.equals("enter karo")) {
                return false;
            }
            if (rawValue.length() > 128) rawValue = rawValue.substring(0, 128);
            value = rawValue;
        }
        say(PhoneActions.typeSecretOnce(ctx, label, value));
        value = null;
        return true;
    }

    // ---------------------------------------------------------------------
    // Session / power
    // ---------------------------------------------------------------------

    private static boolean isStopSession(String n) {
        return n.equals("stop vision") || n.equals("stop listening")
                || n.equals("stop working") || n.equals("shut down vision")
                || n.equals("turn off vision") || n.equals("band karo vision")
                || n.equals("exit vision") || n.equals("vision stop")
                || n.equals("vision band karo") || n.equals("vision off");
    }

    private static boolean isSleepCommand(String n) {
        return n.equals("stop") || n.equals("sleep") || n.equals("sleep mode")
                || n.equals("go to sleep") || n.equals("so jao") || n.equals("so ja")
                || n.equals("so jao vision") || n.equals("sleep now") || n.equals("rest now")
                || n.equals("chup") || n.equals("chup ho jao") || n.equals("ruk jao")
                || n.equals("bas") || n.equals("bas karo") || n.equals("quiet");
    }

    private static boolean isOpenSettingsCommand(String n) {
        return n.equals("vision settings") || n.equals("open vision settings")
                || n.equals("show vision") || n.equals("show vision app")
                || n.equals("open vision") || n.equals("open vision app");
    }

    private boolean handlePowerAndLock(String n) {
        if (n.equals("lock") || n.equals("lock screen") || n.equals("lock the screen")
                || n.equals("lock phone") || n.equals("lock the phone")
                || n.equals("screen lock") || n.equals("screen lock karo")
                || n.equals("phone lock karo")) {
            say(PhoneActions.lockScreen());
            return true;
        }
        if (n.equals("restart") || n.equals("restart phone") || n.equals("restart the phone")
                || n.equals("phone restart") || n.equals("phone restart karo")
                || n.equals("mobile restart") || n.equals("restart mobile")
                || n.equals("reboot") || n.equals("reboot phone") || n.equals("phone reboot karo")) {
            confirm("Restart the phone?", () -> say(PhoneActions.powerMenu(true)));
            return true;
        }
        if (n.equals("power off") || n.equals("power off phone") || n.equals("power off the phone")
                || n.equals("shut down") || n.equals("shut down phone")
                || n.equals("shut down the phone") || n.equals("phone off")
                || n.equals("phone off karo") || n.equals("switch off phone")
                || n.equals("mobile off") || n.equals("mobile off karo")
                || n.equals("phone band karo") || n.equals("band karo phone")) {
            confirm("Power off the phone?", () -> say(PhoneActions.powerMenu(false)));
            return true;
        }
        return false;
    }

    private boolean handleUninstall(String original, String lower) {
        Matcher m = Pattern.compile(
                "^(?:uninstall|remove|delete)\\s+(?:the\\s+|this\\s+)?app\\s+(.+)$").matcher(lower);
        if (!m.matches()) {
            m = Pattern.compile("^uninstall\\s+(.+)$").matcher(lower);
            if (!m.matches()) return false;
        }
        String app = orig(original, m, 1);
        confirm("Uninstall " + app + "?", () -> say(PhoneActions.uninstallApp(ctx, app)));
        return true;
    }

    // ---------------------------------------------------------------------
    // Calls / SMS
    // ---------------------------------------------------------------------

    private boolean handleSms(String original, String lower) {
        Matcher m = Pattern.compile(
                "^(?:send\\s+)?(?:a\\s+|an\\s+)?(?:message|sms|text)\\s+to\\s+(.+?)\\s+"
                        + "(?:saying|that|with\\s+(?:the\\s+)?(?:message|text)|message)\\s+(.+)$")
                .matcher(lower);
        if (!m.matches()) {
            m = Pattern.compile(
                    "^(?:send\\s+)?(?:message|sms|text)\\s+(\\+?[0-9][0-9\\s-]{5,})\\s+(.+)$")
                    .matcher(lower);
        }
        if (!m.matches()) return false;
        String recipientArg = orig(original, m, 1);
        String body = orig(original, m, 2);
        PhoneActions.Contact contact = PhoneActions.resolveRecipient(ctx, recipientArg);
        if (contact == null) {
            answerSpeak("I couldn't find contact " + recipientArg
                    + ". Grant contacts permission, or say message followed by a phone number.");
            return true;
        }
        String label = contact.name.equals(contact.number) ? contact.number : contact.name;
        confirm("Send message to " + label + " saying " + body + "?",
                () -> say(PhoneActions.sendSms(ctx, contact.number, body)));
        return true;
    }

    private boolean handleCall(String original, String lower) {
        Matcher m = Pattern.compile(
                "^(?:make\\s+a\\s+call\\s+to|call|dial|phone)\\s+(.+)$").matcher(lower);
        if (!m.matches()) return false;
        String targetArg = orig(original, m, 1).replaceAll("\\s+on\\s+whatsapp$", "").trim();
        if (targetArg.isEmpty()) return false;
        PhoneActions.Contact contact = PhoneActions.resolveRecipient(ctx, targetArg);
        if (contact == null) {
            answerSpeak("I couldn't find contact " + targetArg
                    + ". Grant contacts permission, or say call followed by a phone number.");
            return true;
        }
        String label = contact.name.equals(contact.number) ? contact.number : contact.name;
        confirm("Call " + label + " at " + contact.number + "?",
                () -> say(PhoneActions.placeCall(ctx, contact.number)));
        return true;
    }

    // ---------------------------------------------------------------------
    // Files
    // ---------------------------------------------------------------------

    private static String orig(String original, Matcher m, int group) {
        try {
            return original.substring(m.start(group), m.end(group)).trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static boolean looksLikePath(String argLower) {
        String a = argLower.trim();
        if (a.isEmpty()) return false;
        return PATH_HINT.matcher(a).matches();
    }

    private static File resolve(String spokenArg) {
        return PhoneActions.resolveSpokenPath(spokenArg);
    }

    private boolean handleFiles(String original, String lower) {
        Matcher m;

        // read file <path>
        m = Pattern.compile("^(?:read|show|padho)\\s+(?:the\\s+)?file\\s+(.+)$").matcher(lower);
        if (m.matches()) {
            File f = resolve(orig(original, m, 1));
            sayAnswer(PhoneActions.readFile(ctx, f));
            return true;
        }

        // read <path-like>
        m = Pattern.compile("^(?:read|padho)\\s+(.+)$").matcher(lower);
        if (m.matches()) {
            String arg = orig(original, m, 1);
            if (looksLikePath(arg.toLowerCase(Locale.ROOT))) {
                File f = resolve(arg);
                sayAnswer(PhoneActions.readFile(ctx, f));
                return true;
            }
        }

        // write file <path> with <content>
        m = Pattern.compile("^(?:write|save)\\s+file\\s+(.+?)\\s+(?:with|containing|saying)\\s+(.+)$")
                .matcher(lower);
        if (m.matches()) {
            File f = resolve(orig(original, m, 1));
            String content = orig(original, m, 2);
            say(PhoneActions.writeFile(ctx, f, content, false));
            return true;
        }

        // create file <path> with <content>
        m = Pattern.compile("^(?:create|make|new)\\s+(?:a\\s+)?file\\s+(.+?)\\s+(?:with|containing|saying)\\s+(.+)$")
                .matcher(lower);
        if (m.matches()) {
            File f = resolve(orig(original, m, 1));
            String content = orig(original, m, 2);
            say(PhoneActions.writeFile(ctx, f, content, false));
            return true;
        }

        // create file <path> (empty)
        m = Pattern.compile("^(?:create|make|new)\\s+(?:a\\s+)?file\\s+(.+)$").matcher(lower);
        if (m.matches()) {
            File f = resolve(orig(original, m, 1));
            say(PhoneActions.writeFile(ctx, f, "", false));
            return true;
        }

        // append <content> to <path>
        m = Pattern.compile("^(?:append|add)\\s+(.+?)\\s+(?:to|into)\\s+(?:the\\s+)?(?:file\\s+)?(.+)$")
                .matcher(lower);
        if (m.matches()) {
            File f = resolve(orig(original, m, 2));
            String content = orig(original, m, 1);
            say(PhoneActions.writeFile(ctx, f, content, true));
            return true;
        }

        // write/save <content> to <path>
        m = Pattern.compile("^(?:write|save|likho|likh\\s+do)\\s+(.+?)\\s+(?:to|into|in)\\s+(?:the\\s+)?(?:file\\s+)?(.+)$")
                .matcher(lower);
        if (m.matches()) {
            File f = resolve(orig(original, m, 2));
            String content = orig(original, m, 1);
            say(PhoneActions.writeFile(ctx, f, content, false));
            return true;
        }

        // edit file <path> replace <old> with <new>
        m = Pattern.compile("^(?:edit|change)\\s+file\\s+(.+?)\\s+replace\\s+(.+?)\\s+with\\s+(.+)$")
                .matcher(lower);
        if (m.matches()) {
            File f = resolve(orig(original, m, 1));
            String oldT = orig(original, m, 2);
            String newT = orig(original, m, 3);
            say(PhoneActions.editFile(ctx, f, oldT, newT));
            return true;
        }

        // replace <old> with <new> in file <path>
        m = Pattern.compile("^replace\\s+(.+?)\\s+with\\s+(.+?)\\s+in\\s+file\\s+(.+)$").matcher(lower);
        if (m.matches()) {
            File f = resolve(orig(original, m, 3));
            String oldT = orig(original, m, 1);
            String newT = orig(original, m, 2);
            say(PhoneActions.editFile(ctx, f, oldT, newT));
            return true;
        }

        // list files [in <folder>]
        m = Pattern.compile("^(?:list|show|ls)\\s+(?:the\\s+)?files(?:\\s+(?:in|inside|of|from)\\s+(.+))?$")
                .matcher(lower);
        if (m.matches()) {
            String arg = m.group(1) != null ? orig(original, m, 1) : "";
            File dir = arg.isEmpty() ? new File("/sdcard") : resolve(arg);
            sayAnswer(PhoneActions.listDir(ctx, dir));
            return true;
        }

        // list <common folder>
        m = Pattern.compile("^(?:list|ls|show)\\s+(?:the\\s+)?(?:folder\\s+|files\\s+(?:in\\s+)?)?(download|downloads|documents|dcim|pictures|photos|music|movies|alarms|ringtones|notifications|podcasts|audiobooks|sdcard)(?:\\s+folder)?$")
                .matcher(lower);
        if (m.matches()) {
            String arg = orig(original, m, 1);
            File dir = arg.equals("sdcard") ? new File("/sdcard") : resolve(arg);
            sayAnswer(PhoneActions.listDir(ctx, dir));
            return true;
        }

        // create folder <path>
        m = Pattern.compile("^(?:create|make|new)\\s+(?:a\\s+)?(?:folder|directory|dir)\\s+(.+)$")
                .matcher(lower);
        if (!m.matches()) {
            m = Pattern.compile("^mkdir\\s+(.+)$").matcher(lower);
        }
        if (m.matches()) {
            File f = resolve(orig(original, m, 1));
            say(PhoneActions.makeDir(ctx, f));
            return true;
        }

        // copy <src> to <dst>
        m = Pattern.compile("^copy\\s+(?:file\\s+)?(.+?)\\s+to\\s+(.+)$").matcher(lower);
        if (m.matches()) {
            File src = resolve(orig(original, m, 1));
            File dst = resolve(orig(original, m, 2));
            say(PhoneActions.copyFile(ctx, src, dst));
            return true;
        }

        // move/rename <src> to <dst>
        m = Pattern.compile("^(?:move|rename)\\s+(?:file\\s+)?(.+?)\\s+to\\s+(.+)$").matcher(lower);
        if (m.matches()) {
            File src = resolve(orig(original, m, 1));
            File dst = resolve(orig(original, m, 2));
            say(PhoneActions.moveFile(ctx, src, dst));
            return true;
        }

        // delete <path-like> (needs confirmation)
        m = Pattern.compile("^(?:delete|remove|hatao|mita|mita\\s+do)\\s+(?:the\\s+)?(?:file\\s+|folder\\s+|directory\\s+)?(.+)$")
                .matcher(lower);
        if (m.matches()) {
            String arg = orig(original, m, 1);
            String lowerArg = arg.toLowerCase(Locale.ROOT);
            boolean hadExplicitKind = lower.matches("^(?:delete|remove|hatao|mita|mita\\s+do)\\s+(?:the\\s+)?(?:file|folder|directory)\\s+.*");
            if (hadExplicitKind || looksLikePath(lowerArg)) {
                if (arg.equalsIgnoreCase("text") || arg.startsWith("text ")) return false;
                File f = resolve(arg);
                confirm("Delete " + f.getAbsolutePath() + "?",
                        () -> say(PhoneActions.deleteFile(ctx, f)));
                return true;
            }
        }

        return false;
    }

    // ---------------------------------------------------------------------
    // Global panels / search / web
    // ---------------------------------------------------------------------

    private boolean handleGlobalPanels(String n) {
        VisionAccessibilityService acc = VisionAccessibilityService.getInstance();
        if (n.equals("home") || n.equals("go home") || n.equals("home screen")
                || n.equals("go to home") || n.equals("press home") || n.equals("press the home button")
                || n.equals("launcher") || n.equals("home kholo")) {
            globalAction(acc, AccessibilityService.GLOBAL_ACTION_HOME, "Going home.");
            return true;
        }
        if (n.equals("back") || n.equals("go back") || n.equals("back karo") || n.equals("wapas")
                || n.equals("wapas jao") || n.equals("wapas chalo") || n.equals("press back")
                || n.equals("press the back button") || n.equals("previous screen")) {
            globalAction(acc, AccessibilityService.GLOBAL_ACTION_BACK, "Going back.");
            return true;
        }
        if (n.equals("recents") || n.equals("recent apps") || n.equals("recent")
                || n.equals("show recents") || n.equals("recent apps dikhao")) {
            globalAction(acc, AccessibilityService.GLOBAL_ACTION_RECENTS, "Opening recent apps.");
            return true;
        }
        if (n.equals("notifications") || n.equals("open notifications") || n.equals("show notifications")
                || n.equals("notification panel") || n.equals("notification shade")
                || n.equals("pull down notifications")) {
            globalAction(acc, AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, "Opening notifications.");
            return true;
        }
        if (n.equals("quick settings") || n.equals("open quick settings")
                || n.equals("quick settings panel")) {
            globalAction(acc, AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS, "Opening quick settings.");
            return true;
        }
        return false;
    }

    private void globalAction(VisionAccessibilityService acc, int action, String okMessage) {
        if (acc == null) {
            speech.speak("Accessibility is off. Enable Vision's accessibility service first.");
            return;
        }
        boolean ok = acc.globalAction(action);
        actionSpeak(ok, "I couldn't do that.");
    }

    private boolean handleSearchAndWeb(String original, String lower, String n) {
        Matcher m = Pattern.compile("^(?:navigate\\s+to|directions\\s+to|map\\s+of|show\\s+me\\s+on\\s+map)\\s+(.+)$")
                .matcher(lower);
        if (m.matches()) {
            say(PhoneActions.navigateTo(ctx, orig(original, m, 1)));
            return true;
        }
        // ---- Internet lookup answered by the Colab core (Obscura browser search), not just opening Google ----
        m = Pattern.compile("^(?:search|look\\s*up|lookup|find|dhundo|dhoondo|khojo)\\s+"
                + "(?:on\\s+|the\\s+)?(?:internet|web|online|net)\\s+(?:for\\s+|about\\s+)?(.+)$").matcher(lower);
        if (m.matches()) {
            webSearchWithBrainOrDirect(orig(original, m, 1));
            return true;
        }
        m = Pattern.compile("^(?:internet|net|web)\\s+(?:par|pe|me|mein)\\s+(.+?)\\s+"
                + "(?:dhundo|dhoondo|khojo|search\\s+karo|dekho|check\\s+karo)$").matcher(lower);
        if (m.matches()) {
            webSearchWithBrainOrDirect(orig(original, m, 1));
            return true;
        }
        m = Pattern.compile("^(?:google\\s+par|google\\s+pe)\\s+(.+?)\\s+"
                + "(?:dhundo|dhoondo|khojo|search\\s+karo)$").matcher(lower);
        if (m.matches()) {
            webSearchWithBrainOrDirect(orig(original, m, 1));
            return true;
        }
        // ---- Browse a page with Obscura (through the Colab core) and read it back ----
        m = Pattern.compile("^(?:browse|read\\s+(?:the\\s+)?(?:page|website|site|webpage|article|link)|"
                + "page\\s+padho|website\\s+padho)\\s+(.+)$").matcher(lower);
        if (m.matches()) {
            String arg = orig(original, m, 1);
            String u = spokenUrl(arg);
            String check = u.toLowerCase(Locale.ROOT);
            if (check.contains(".") || check.startsWith("http") || check.startsWith("www")) {
                browseWithBrainOrDirect(u);
            } else {
                webSearchWithBrainOrDirect(arg);
            }
            return true;
        }
        m = Pattern.compile("^(?:search\\s+(?:the\\s+)?(?:google|web|internet)\\s+for|search\\s+for|google|search)\\s+(.+)$")
                .matcher(lower);
        if (m.matches()) {
            String q = orig(original, m, 1);
            // "search web for ..." is handled above; plain "search ..." opens Google in the browser.
            say(PhoneActions.webSearch(ctx, q));
            return true;
        }
        m = Pattern.compile("^(?:open\\s+(?:website|site|url|link)\\s+|go\\s+to\\s+)(.+)$").matcher(lower);
        if (m.matches()) {
            String arg = orig(original, m, 1);
            String u = spokenUrl(arg);
            String check = u.toLowerCase(Locale.ROOT);
            if (check.contains(".") || check.startsWith("http") || check.startsWith("www")) {
                say(PhoneActions.openUrl(ctx, u));
                return true;
            }
        }
        return false;
    }

    private void webSearchWithBrainOrDirect(String query) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return;
        ensureOrbForAnswer();
        if (llm.isConfigured()) {
            silentTurn = false;
            llm.handle("Search the web for \"" + q + "\" and tell me the answer in a short natural reply.", true);
        } else {
            String results = WebTools.search(prefs, q);
            speech.speak("Here is what I found. " + speakable(results, 550));
        }
    }

    private void browseWithBrainOrDirect(String url) {
        if (url == null || url.trim().isEmpty()) return;
        ensureOrbForAnswer();
        if (llm.isConfigured()) {
            silentTurn = false;
            llm.handle("Use the browser to open " + url + " and tell me what it says in a short natural reply.", true);
        } else {
            String content = WebTools.fetchPage(prefs, url);
            speech.speak("Here is what the page says. " + speakable(content, 650));
        }
    }

    private static String speakable(String text, int max) {
        if (text == null) return "";
        String s = text.replaceAll("(?i)https?://\\S+", " ");
        s = s.replaceAll("[#*_`>]+", " ");
        s = s.replaceAll("\\s+", " ").trim();
        if (s.length() <= max) return s;
        String cut = s.substring(0, max);
        int dot = Math.max(cut.lastIndexOf(". "), Math.max(cut.lastIndexOf("? "), cut.lastIndexOf("! ")));
        if (dot > max / 2) cut = cut.substring(0, dot + 1);
        return cut.trim();
    }

    /** Converts speech-recognised URLs ("google dot com slash search") to plain URLs. */
    private static String spokenUrl(String raw) {
        String u = raw == null ? "" : raw.trim();
        u = u.replaceAll("(?i)\\s+dot\\s+", ".");
        u = u.replaceAll("(?i)\\s+slash\\s+", "/");
        u = u.replaceAll("(?i)\\s+colon\\s+", ":");
        u = u.replaceAll("\\s*([./:])\\s*", "$1");
        if (u.startsWith("www.")) u = "https://" + u;
        return u;
    }

    // ---------------------------------------------------------------------
    // Delayed tasks + photo
    // ---------------------------------------------------------------------

    private boolean handleDelayedTask(String norm) {
        if (norm == null || norm.trim().isEmpty()) return false;

        String command = null;
        long seconds = -1L;
        Matcher prefix = DELAY_PREFIX.matcher(norm);
        if (prefix.matches()) {
            String amount = prefix.group(1);
            String unit = prefix.group(2);
            String rest = prefix.group(3);
            Long n = spokenNumber(amount);
            if (n != null && rest != null) {
                seconds = n * unitSeconds(unit);
                command = rest.trim();
            }
        }

        if (seconds < 0L) {
            Matcher suffixEn = DELAY_SUFFIX_EN.matcher(norm);
            if (suffixEn.matches()) {
                Long n = spokenNumber(suffixEn.group(2));
                if (n != null) {
                    seconds = n * unitSeconds(suffixEn.group(3));
                    command = suffixEn.group(1).trim();
                }
            }
        }

        if (seconds < 0L) {
            Matcher suffix = DELAY_SUFFIX.matcher(norm);
            if (suffix.matches()) {
                Long n = spokenNumber(suffix.group(2));
                if (n != null) {
                    seconds = n * unitSeconds(suffix.group(3));
                    command = suffix.group(1).trim();
                }
            }
        }

        if (seconds < 0L || command == null || command.isEmpty()) return false;
        if (seconds <= 0L || seconds * 1000L > TaskScheduler.MAX_DELAY_MS) {
            answerSpeak("The delay must be from one second up to twenty four hours.");
            return true;
        }

        String cNorm = Wake.normalize(command);
        if (SCHEDULE_SECRET.matcher(cNorm).matches()) {
            answerSpeak("Sorry, I won't schedule passwords, OTPs, PINs or banking details.");
            return true;
        }
        if (SCHEDULE_UNSAFE.matcher(cNorm).matches()) {
            answerSpeak("That delayed action needs direct confirmation and isn't safe to schedule automatically.");
            return true;
        }

        long due = host.scheduleTask(command, seconds * 1000L);
        if (due <= 0L) {
            answerSpeak("I couldn't schedule that. Vision must be running and the delay under twenty four hours.");
        }
        // Success is silent: scheduling is a pure action.
        return true;
    }

    private static Long spokenNumber(String s) {
        if (s == null) return null;
        String n = s.trim().toLowerCase(Locale.ROOT);
        if (n.matches("\\d+(?:\\.\\d+)?")) {
            try { return (long) Math.ceil(Double.parseDouble(n)); } catch (Throwable t) { return null; }
        }
        switch (n) {
            case "ek": case "one": case "a": case "an": return 1L;
            case "do": case "two": return 2L;
            case "teen": case "three": return 3L;
            case "char": case "four": return 4L;
            case "paanch": case "five": return 5L;
            case "chhah": case "six": return 6L;
            case "saat": case "seven": return 7L;
            case "aath": case "eight": return 8L;
            case "nau": case "nine": return 9L;
            case "das": case "ten": return 10L;
            case "barah": case "twelve": return 12L;
            case "pandrah": case "fifteen": return 15L;
            case "tees": case "thirty": return 30L;
            default: return null;
        }
    }

    private static long unitSeconds(String unit) {
        if (unit == null) return 1L;
        String u = unit.toLowerCase(Locale.ROOT);
        if (u.matches("s|sec|secs|second|seconds")) return 1L;
        if (u.matches("m|min|mins|minute|minutes")) return 60L;
        if (u.matches("h|hr|hrs|hour|hours|ghanta|ghante|ghanto|ghanton")) return 3600L;
        return 1L;
    }

    private boolean handlePhoto(String n) {
        if (!PHOTO_CMD.matcher(n).matches()
                && !n.equals("photo") && !n.equals("take photo") && !n.equals("click photo")
                && !n.equals("photo kheencho") && !n.equals("tasveer kheencho")
                && !n.equals("selfie") && !n.equals("take selfie")) return false;
        boolean front = n.contains("selfie") || n.contains("front camera")
                || n.contains("selfie camera") || n.contains("saamne");
        say(PhoneActions.takePhoto(ctx, front));
        return true;
    }

    // ---------------------------------------------------------------------
    // Screen vision / video-eye v0.1.6 / scroll / tap / type
    // ---------------------------------------------------------------------

    private boolean handleVideoEye(String original, String lower, String n) {
        boolean watchLive = n.contains("watch screen") || n.contains("watch my screen")
                || n.contains("watch the screen") || n.contains("watch this video")
                || n.contains("watch what is happening") || n.contains("screen video dekho")
                || n.contains("live screen dekho") || n.startsWith("watch for ");
        boolean analyzeVid = n.contains("latest video") || n.contains("last video")
                || n.contains("recent video") || n.contains("video eye")
                || n.contains("analyze video") || n.contains("summarise video")
                || n.contains("summarize video") || n.contains("is video me kya hai")
                || n.contains("video me kya hai") || n.contains("video dekho")
                || n.contains("video samjhao");
        if (!watchLive && !analyzeVid) return false;

        if (!llm.isConfigured()) {
            answerSpeak("Video-eye ke frames samajhne ke liye Settings section 6 me ek free Gemini API key daal do.");
            return true;
        }
        if (watchLive) {
            VisionAccessibilityService acc = VisionAccessibilityService.getInstance();
            if (acc == null) {
                answerSpeak("Accessibility is off. Enable Vision phone control to watch the screen.");
                return true;
            }
            if (acc.hasSensitiveScreen()) {
                answerSpeak("Main banking ya password screen record nahi karti.");
                return true;
            }
            double secs = 4.0;
            Matcher m = Pattern.compile("(\\d{1,2})\\s*(?:s|sec|secs|second|seconds)").matcher(n);
            if (m.find()) {
                try { secs = Math.max(1.0, Math.min(15.0, Double.parseDouble(m.group(1)))); } catch (Throwable ignored) {}
            }
            hideOrbForAction();
            try { Thread.sleep(180); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            VideoEyeEngine.PackResult pack = VideoEyeEngine.watchScreen(ctx, acc, secs, 0.6, 8);
            llm.handleVisual(original, pack);
            return true;
        }

        // Saved / latest video file analysis via video-eye v0.1.6.
        String path = "latest";
        Matcher fm = Pattern.compile("(?:analyze|summarize|summarise|video eye|watch)\\s+(?:the\\s+)?(?:video\\s+)?(.+\\.(?:mp4|mov|mkv|webm|3gp))$").matcher(lower);
        if (fm.find()) {
            String candidate = fm.group(1).trim();
            java.io.File f = new java.io.File(candidate);
            if (f.isFile()) path = f.getAbsolutePath();
        }
        VideoEyeEngine.PackResult pack = VideoEyeEngine.analyzeVideoFile(
                ctx, path, VideoEyeEngine.DEFAULT_INTERVAL_SEC, 10);
        llm.handleVisual(original, pack);
        return true;
    }

    private boolean handleReadScreen(String original, String n) {
        boolean readTextOnly = n.equals("read screen") || n.equals("read the screen")
                || n.equals("read screen aloud") || n.equals("read what is on screen")
                || n.equals("read what is on the screen") || n.equals("screen padho")
                || n.equals("padho screen") || n.equals("screen read karo");
        boolean visualScreen = n.equals("what is on screen") || n.equals("whats on screen")
                || n.equals("what is on the screen") || n.equals("whats on the screen")
                || n.equals("what is on my screen") || n.equals("whats on my screen")
                || n.equals("tell me what is on the screen") || n.equals("screen pe kya hai")
                || n.equals("screen par kya hai") || n.equals("screen pe kya chal raha hai")
                || n.equals("screen par kya chal raha hai") || n.equals("screen me kya chal raha hai")
                || n.equals("screen dekho") || n.equals("screen dekho to")
                || n.equals("look at screen") || n.equals("look at my screen")
                || n.equals("see screen") || n.equals("see my screen")
                || n.equals("describe screen") || n.equals("describe my screen")
                || n.equals("what is happening on screen") || n.equals("whats happening on screen")
                || n.equals("whats playing") || n.equals("what is playing")
                || n.equals("ye kya hai") || n.equals("yeh kya hai")
                || n.equals("what is this");
        if (!readTextOnly && !visualScreen) return false;

        VisionAccessibilityService acc = VisionAccessibilityService.getInstance();
        if (acc == null) {
            speech.speak("Accessibility is off. Enable Vision's accessibility service first.");
            return true;
        }
        String text = acc.getScreenText();
        if (visualScreen && llm.isConfigured()) {
            if (acc.hasSensitiveScreen()) {
                answerSpeak("Main banking ya password screen ki photo nahi leti.");
                return true;
            }
            hideOrbForAction();
            try { Thread.sleep(180); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            byte[] jpg = acc.captureScreenJpeg(720, 70);
            if (jpg != null && jpg.length > 0) {
                llm.handleScreenQuestion(original, jpg, text);
                return true;
            }
        }
        if (text == null || text.isEmpty()) {
            if (visualScreen && !llm.isConfigured()) {
                answerSpeak("No readable text found. Add a free Gemini API key in Vision settings to let me see images and videos.");
            } else {
                answerSpeak("The screen has no readable text.");
            }
        } else {
            if (text.length() > 900) text = text.substring(0, 900) + ", and more.";
            answerSpeak("Screen says: " + text);
        }
        return true;
    }

    private boolean handleScroll(String n) {
        boolean pageUp = n.equals("page up") || n.equals("previous page");
        boolean pageDown = n.equals("page down") || n.equals("next page");
        if (!n.contains("scroll") && !n.contains("skroll") && !n.contains("swipe") && !pageUp && !pageDown) {
            return false;
        }
        if (n.contains("volume") || n.contains("brightness")) return false;
        String dir = "down";
        if (n.contains("left") || n.contains("baaye")) dir = "left";
        else if (n.contains("right") || n.contains("daaye")) dir = "right";
        else if (n.contains("up") || n.contains("upar") || n.contains("upper") || pageUp) dir = "up";
        else if (n.contains("down") || n.contains("neeche") || n.contains("niche") || pageDown) dir = "down";

        VisionAccessibilityService acc = VisionAccessibilityService.getInstance();
        if (acc == null) {
            speech.speak("Accessibility is off. Enable Vision's accessibility service first.");
            return true;
        }
        boolean ok = acc.scroll(dir);
        actionSpeak(ok, "I couldn't scroll.");
        return true;
    }

    private boolean handleTap(String original, String lower) {
        Matcher m = Pattern.compile("^(?:tap|click|dabao|select|choose|touch)\\s+(.+)$").matcher(lower);
        if (!m.matches()) {
            m = Pattern.compile("^press\\s+(.+)$").matcher(lower);
        }
        if (!m.matches()) return false;
        String target = orig(original, m, 1);
        if (target.equals("enter") || target.equals("the enter key") || target.equals("keyboard enter")) {
            // Pressing arbitrary keys is not available without an IME; ask the brain or skip.
            speech.speak("I can't press hardware keys directly. Tap the on-screen button instead.");
            return true;
        }
        VisionAccessibilityService acc = VisionAccessibilityService.getInstance();
        if (acc == null) {
            speech.speak("Accessibility is off. Enable Vision's accessibility service first.");
            return true;
        }
        boolean ok = acc.clickText(target);
        actionSpeak(ok, "I couldn't find " + target + " on screen.");
        return true;
    }

    private boolean handleType(String original, String lower) {
        Matcher m = Pattern.compile("^(?:type|likho|enter|fill|write)\\s+(.+)$").matcher(lower);
        if (!m.matches()) return false;
        // If this looked like a file write, handleFiles already consumed it.
        String text = orig(original, m, 1);
        if (text.isEmpty()) return false;
        VisionAccessibilityService acc = VisionAccessibilityService.getInstance();
        if (acc == null) {
            speech.speak("Accessibility is off. Enable Vision's accessibility service first.");
            return true;
        }
        boolean ok = acc.setTextOnFocused(text);
        actionSpeak(ok, "I couldn't find a text field on screen.");
        return true;
    }

    // ---------------------------------------------------------------------
    // Open app / URL / settings pages
    // ---------------------------------------------------------------------

    private boolean handleOpenApp(String original, String lower, String n) {
        Matcher m = Pattern.compile("^(?:open|launch|start|go\\s+to|kholo|khol|chalao|chalu\\s+karo)\\s+(.+)$")
                .matcher(lower);
        if (!m.matches()) return false;
        String arg = orig(original, m, 1);
        String argN = Wake.normalize(arg);
        if (argN.isEmpty()) return false;

        if (argN.equals("wifi settings") || argN.equals("wi fi settings") || argN.equals("wifi")) {
            openSettings(Settings.ACTION_WIFI_SETTINGS, "Opening Wi-Fi settings.");
            return true;
        }
        if (argN.equals("bluetooth settings") || argN.equals("bluetooth")) {
            openSettings(Settings.ACTION_BLUETOOTH_SETTINGS, "Opening Bluetooth settings.");
            return true;
        }
        if (argN.equals("settings")) {
            say(PhoneActions.launchApp(ctx, "settings"));
            return true;
        }
        // URL-like argument ("open google.com" or "open google dot com")
        String maybeUrl = spokenUrl(arg);
        String check = maybeUrl.toLowerCase(Locale.ROOT);
        boolean looksUrl = arg.contains(".") || argN.contains(" dot ")
                || check.startsWith("http") || check.startsWith("www.");
        if (looksUrl && !argN.endsWith(" settings") && !maybeUrl.contains(" ")) {
            say(PhoneActions.openUrl(ctx, maybeUrl));
            return true;
        }
        PhoneActions.Result r = PhoneActions.launchApp(ctx, arg);
        if (!r.ok && r.message.startsWith("I couldn't find an app") && llm.isConfigured()) {
            llm.handle(original, false);
        } else {
            say(r);
        }
        return true;
    }

    private void openSettings(String action, String okMessage) {
        try {
            Intent i = new Intent(action);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            // Success is silent; pure actions give no spoken confirmation.
        } catch (Throwable t) {
            speech.speak("I couldn't open that settings page.");
        }
    }

    // ---------------------------------------------------------------------
    // Volume / brightness / torch / connectivity / media
    // ---------------------------------------------------------------------

    private boolean handleVolume(String n) {
        Matcher m = Pattern.compile("^(?:set\\s+)?volume(?:\\s+to)?\\s+(\\d{1,3})(?:\\s*percent|\\s*%)?$")
                .matcher(n);
        if (m.matches()) {
            say(PhoneActions.setVolumePercent(ctx, Integer.parseInt(m.group(1))));
            return true;
        }
        if (n.equals("mute") || n.equals("mute volume") || n.equals("volume mute")
                || n.equals("mute karo") || n.equals("silence phone")) {
            say(PhoneActions.mute(ctx, true));
            return true;
        }
        if (n.equals("unmute") || n.equals("unmute volume") || n.equals("volume unmute")
                || n.equals("unmute karo")) {
            say(PhoneActions.mute(ctx, false));
            return true;
        }
        if (n.equals("max volume") || n.equals("full volume") || n.equals("volume full")
                || n.equals("volume max")) {
            say(PhoneActions.setVolumePercent(ctx, 100));
            return true;
        }
        if (n.equals("half volume")) {
            say(PhoneActions.setVolumePercent(ctx, 50));
            return true;
        }
        if (n.equals("volume up") || n.equals("increase volume") || n.equals("volume badhao")
                || n.equals("volume up karo") || n.equals("louder") || n.equals("sound up")
                || n.equals("volume high karo")) {
            say(PhoneActions.adjustVolume(ctx, true, 2));
            return true;
        }
        if (n.equals("volume down") || n.equals("decrease volume") || n.equals("volume kam karo")
                || n.equals("volume down karo") || n.equals("quieter") || n.equals("sound down")
                || n.equals("volume low karo")) {
            say(PhoneActions.adjustVolume(ctx, false, 2));
            return true;
        }
        return false;
    }

    private boolean handleBrightness(String n) {
        Matcher m = Pattern.compile("^(?:set\\s+)?(?:screen\\s+)?brightness(?:\\s+to)?\\s+(\\d{1,3})(?:\\s*percent|\\s*%)?$")
                .matcher(n);
        if (m.matches()) {
            say(PhoneActions.setBrightnessPercent(ctx, Integer.parseInt(m.group(1))));
            return true;
        }
        if (n.equals("brightness up") || n.equals("increase brightness") || n.equals("brightness badhao")
                || n.equals("brighter") || n.equals("screen bright karo") || n.equals("brightness high karo")) {
            say(PhoneActions.adjustBrightness(ctx, 15));
            return true;
        }
        if (n.equals("brightness down") || n.equals("decrease brightness") || n.equals("brightness kam karo")
                || n.equals("dim screen") || n.equals("dimmer") || n.equals("brightness low karo")) {
            say(PhoneActions.adjustBrightness(ctx, -15));
            return true;
        }
        if (n.equals("full brightness") || n.equals("max brightness")) {
            say(PhoneActions.setBrightnessPercent(ctx, 100));
            return true;
        }
        return false;
    }

    private boolean handleTorch(String n) {
        if (n.equals("flashlight off") || n.equals("torch off") || n.equals("light off")
                || n.equals("flashlight band karo") || n.equals("torch band karo")
                || n.equals("turn off flashlight") || n.equals("turn off torch")) {
            say(PhoneActions.setTorch(ctx, false));
            return true;
        }
        if (n.equals("flashlight on") || n.equals("torch on") || n.equals("light on")
                || n.equals("flashlight chalu karo") || n.equals("torch chalu karo")
                || n.equals("turn on flashlight") || n.equals("turn on torch")) {
            say(PhoneActions.setTorch(ctx, true));
            return true;
        }
        return false;
    }

    private boolean handleConnectivity(String n) {
        boolean on = n.contains(" on") || n.endsWith(" on") || n.contains("chalu") || n.contains("enable")
                || n.contains("start");
        boolean off = n.contains(" off") || n.endsWith(" off") || n.contains("band") || n.contains("disable")
                || n.contains("stop");
        boolean mentionsWifi = n.contains("wifi") || n.contains("wi fi");
        boolean mentionsBt = n.contains("bluetooth");
        if (mentionsWifi && (on || off) && !n.contains("settings")) {
            say(PhoneActions.toggleWifi(ctx, on && !off));
            return true;
        }
        if (mentionsBt && (on || off) && !n.contains("settings")) {
            say(PhoneActions.toggleBluetooth(ctx, on && !off));
            return true;
        }
        return false;
    }

    private boolean handleMedia(String n) {
        if (n.equals("play music") || n.equals("play song") || n.equals("resume music")
                || n.equals("music play karo") || n.equals("play song on music")) {
            say(PhoneActions.mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PLAY));
            return true;
        }
        if (n.equals("pause") || n.equals("pause music") || n.equals("pause song")
                || n.equals("pause karo") || n.equals("music pause karo")) {
            say(PhoneActions.mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE));
            return true;
        }
        if (n.equals("play pause") || n.equals("toggle music")) {
            say(PhoneActions.mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
            return true;
        }
        if (n.equals("next song") || n.equals("next track") || n.equals("next music")
                || n.equals("next")) {
            say(PhoneActions.mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_NEXT));
            return true;
        }
        if (n.equals("previous song") || n.equals("previous track") || n.equals("previous music")
                || n.equals("previous")) {
            say(PhoneActions.mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS));
            return true;
        }
        if (n.equals("stop music") || n.equals("stop song")) {
            say(PhoneActions.mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_STOP));
            return true;
        }
        return false;
    }

    // ---------------------------------------------------------------------
    // Info / small talk / help
    // ---------------------------------------------------------------------

    private boolean handleInfo(String n) {
        if (n.equals("help") || n.equals("what can you do") || n.equals("what can you do for me")
                || n.equals("commands") || n.equals("features") || n.equals("kya kar sakte ho")
                || n.equals("tum kya kar sakte ho")) {
            answerSpeak("I can open apps, tap and type, scroll, see your screen and watch videos with video-eye, "
                    + "change volume, brightness, torch, Wi-Fi and Bluetooth, control music, take photos, and schedule "
                    + "waiting tasks for up to twenty four hours. I can search and browse the internet, "
                    + "lock or unlock the phone with your saved PIN, manage files, call, text, uninstall "
                    + "apps, and use the power menu. Say Vision to wake me, and stop vision to turn me off. "
                    + "Say screen pe kya hai, watch screen 5 seconds, or latest video dekho to use Vision Eye. "
                    + "Say open vision settings any time to adjust voice or permissions.");
            return true;
        }
        if (n.equals("time") || n.equals("what time is it") || n.equals("whats the time")
                || n.equals("current time") || n.equals("samay kya hai") || n.equals("kitne baje hai")) {
            String t = new SimpleDateFormat("h:mm a", Locale.US).format(new Date());
            answerSpeak("It is " + t + ".");
            return true;
        }
        if (n.equals("date") || n.equals("whats the date") || n.equals("todays date")
                || n.equals("what is the date") || n.equals("aaj ki date")
                || n.equals("whats todays date") || n.equals("aaj ka din")) {
            String d = new SimpleDateFormat("EEEE, d MMMM yyyy", Locale.US).format(new Date());
            answerSpeak("Today is " + d + ".");
            return true;
        }
        if (n.equals("battery") || n.equals("battery percentage") || n.equals("battery status")
                || n.equals("battery level") || n.equals("how much battery")) {
            sayAnswer(PhoneActions.batteryStatus(ctx));
            return true;
        }
        return false;
    }
}
