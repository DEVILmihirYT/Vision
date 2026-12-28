# Vision

**Vision** is a voice-controlled Android assistant that answers only to its enrolled speaker.

- 🎙️ **First-run enrollment:** record **"Hello Vision, I'm &lt;your name&gt;"** three times. Vision builds a voiceprint on the phone and checks every wake word / command against it.
- 🌙 **Wake & sleep:** wake with **"Hey Vision"**. If no enrolled-user voice is heard for **10 seconds**, Vision goes back to **sleep mode** and needs **"Hey Vision"** again.
- ⏱️ **Up to 24 hours:** runs as a foreground service with a microphone type + wake lock, for a maximum of 24 hours or until you say **"stop vision"** (or tap Stop).
- 📴 **Offline speech:** bundled **Vosk** Indian-English model (8 kHz) — no internet needed for wake word, enrollment or built-in commands.
- 🧠 **Offline rules + optional free cloud brain:** common Hinglish/English commands work offline; open-ended commands can use any OpenAI-compatible endpoint with a **free API key you enter in the app**.
- 📱 **Phone control:** open/launch apps, tap text, type, scroll, read the screen, volume, brightness, torch, Wi-Fi/Bluetooth settings, media keys, calls, SMS, uninstall, power menu, lock screen, and file read/write/edit/delete/list/copy/move (with All-files access).

## Download

Grab the latest APK from **[Releases](https://github.com/DEVILmihirYT/Vision/releases/latest)**:

- `Vision-v1.0.1.apk` — arm64-v8a, Android 8.0+ (API 26+), signed with the CI debug key for direct sideloading. (v1.0.0 had an initial release; use v1.0.1 or newer.)
- Minimum tested target: Android 15 (moto g35 5G class device).

## First-time setup

1. **Install the APK** (allow "Install unknown apps" for your browser/files app if asked).
2. Open **Vision**.
3. **Voice enrollment:** type your name, tap **Record Enrollment (3 samples)**, and say
   **"Hello Vision, I'm &lt;your name&gt;"** three times (4 seconds per sample).
   Vision checks the phrase with the offline recognizer and saves your voiceprint locally.
4. Tap the permission buttons in section 2:
   - **Grant Microphone + Notifications**
   - **Enable Accessibility Service** → find **Vision phone control** and turn it on
   - **Grant All Files Access** → allow "manage all files"
   - **Grant Contacts / SMS / Call / Camera** (needed for calls, SMS, contacts, torch)
   - **Allow Modify System Settings** (needed for brightness)
   - **Disable Battery Optimization** → Allow (keeps the 24h mic session alive)
5. Optional: **Test my voice** (3 seconds) to see your match score vs. the threshold.
6. Tap **Start 24h Session**. A persistent notification appears: *Vision is sleeping — say "Hey Vision"*.

## How to use

```
You:  "Hey Vision"
Vision: "Yes?"
You:  "Open YouTube"
Vision: "Opening YouTube."
...  (no user voice for 10 seconds)
Vision: "Going to sleep."

You:  "Hey Vision, open WhatsApp"      ← wake + command in one breath works too
You:  "Tap Search"
You:  "Type best biryani near me"
You:  "Scroll down"
You:  "Read screen"
You:  "Stop vision"                     ← ends the 24h session
```

While sleeping, anything other than the wake word (or the wake word spoken by someone whose voiceprint does not match) is ignored. Every command while awake is also speaker-verified. With no verified user voice for 10 seconds Vision returns to sleep mode; it only wakes again on **"Hey Vision"**.

### Supported built-in commands (offline, Hinglish + English)

| Area | Examples |
|---|---|
| Session | `stop vision`, `sleep`, `so jao`, `go to sleep` |
| Apps | `open youtube`, `launch whatsapp`, `kholo instagram`, `open settings`, `open camera` |
| Screen control | `tap Search`, `click Login`, `type hello world`, `likho hello`, `clear text`, `scroll down/up/left/right`, `read screen`, `what is on screen`, `back`, `home`, `recents`, `open notifications`, `open quick settings` |
| Web / maps | `open google.com` / `open google dot com`, `open website example.com`, `search for cricket score`, `google news`, `navigate to Delhi airport` |
| Volume / screen | `volume up`, `volume down`, `mute`, `unmute`, `set volume to 60`, `brightness up`, `brightness down`, `set brightness to 40`, `flashlight on/off` |
| Connectivity / media | `wifi on`, `wifi off`, `bluetooth on/off`, `play music`, `pause music`, `next song`, `previous song` |
| Calls / SMS | `call Mihir`, `call 9876543210`, `message to Mihir saying hello`, `send sms to 9876543210 hello` |
| Apps mgmt / power | `uninstall app YouTube`, `delete app Paytm`, `lock screen`, `restart phone`, `power off phone` |
| Files | `list files`, `list files in download`, `read file download notes dot txt`, `write hello world to download notes dot txt`, `create file download todo.txt with buy milk`, `append more text to download notes dot txt`, `edit file download notes.txt replace old with new`, `replace old with new in file download notes.txt`, `copy download a.txt to download b.txt`, `move download a.txt to download b.txt`, `create folder download Vision`, `delete download notes dot txt` |
| Info | `time`, `date`, `battery`, `help` |

**File tips:** say paths conversationally. `download notes dot txt` → `/sdcard/Download/notes.txt`; spaces in filenames become underscores. All-file commands need **All files access**. Delete always asks **"Say yes to confirm, or no to cancel."**

**Confirmation:** delete, uninstall, call, SMS, power off and restart ask for a spoken **yes** first. Say **no** / **nahi** / **cancel** to abort.

**Hard limits:** Vision refuses passwords, PINs, OTPs, banking and payments. It cannot press hardware keys directly, enter OTP screens, or do silent/root operations.

## Optional cloud brain (free API key, never embedded)

For open-ended commands (e.g. *"open WhatsApp and message Mom that I'll be late"* → multi-step planning), Vision can call an OpenAI-compatible chat-completions endpoint:

1. Get a **free** API key from e.g. [Google AI Studio](https://aistudio.google.com/apikey) (Gemini has an OpenAI-compatible endpoint).
2. In Vision → section 4: tick **Enable cloud brain**, paste your key, keep the default URL
   `https://generativelanguage.googleapis.com/v1beta/openai/chat/completions` and model `gemini-3.5-flash-lite` (or your own compatible URL/model), tap **Save brain settings**.

- The key is stored **only on your phone** in Vision's private SharedPreferences; it is **not** in this repo or APK.
- Without internet or key, Vision still works fully offline with the built-in rules.
- The cloud brain receives the command text and the current screen's visible text. Don't use it on sensitive screens.
- Safety guard runs before the brain: passwords/OTPs/banking/payments are always refused.

## Architecture

| Piece | File |
|---|---|
| Dashboard, enrollment, speaker test, permissions, brain settings | `MainActivity.java` |
| 24h foreground service, 10s sleep state machine, speaker gate, Vosk loop | `VisionService.java` |
| Wake-word variants & stripping | `Wake.java` |
| MFCC + delta voiceprint (48-D cosine) | `VoicePrint.java` |
| Accessibility actions (tap text, type, scroll, read screen, switches, dialogs) | `VisionAccessibilityService.java` |
| Apps, files, volume, brightness, torch, SMS, calls, power, uninstall | `PhoneActions.java` |
| Offline Hinglish/English command rules + confirmations | `CommandProcessor.java` |
| Optional OpenAI-compatible 2-round agent loop | `LlmBrain.java` |
| Android TTS with self-echo mute | `SpeechOutput.java` |
| Bundled Vosk model extraction | `VoskModelManager.java` |

**Audio pipeline:** `AudioRecord 16 kHz mono → ring buffer (8 s) → 2:1 downsample to 8 kHz → Vosk (8 kHz Indian-English model)`. The ring buffer feeds the MFCC voiceprint only after Vosk produces a partial/final transcript. TTS playback mutes and resets the recognizer so Vision never triggers on its own voice.

**24h cap:** `SESSION_MAX_MS = 24h`, tracked monotonically (`SystemClock.elapsedRealtime`) and stopped automatically. Stop also happens on `"stop vision"`, the notification **Stop Vision** action, or the in-app Stop button.

## Build

The repo builds the APK automatically in GitHub Actions (`.github/workflows/build-release.yml`):

- JDK 17, Gradle 8.7, Android Gradle Plugin 8.6.1, compileSdk 35, targetSdk 34, minSdk 26, ABI arm64-v8a.
- The offline Vosk Indian-English model (`vosk-model-small-en-in-0.4.zip`, ~38 MB) is downloaded from `alphacephei.com` during the build and copied into `app/src/main/assets/model-en-in/` — it is not committed to git.
- Vosk engine: `com.alphacephei:vosk-android:0.3.47` (Apache-2.0) from Maven Central.
- Pushing a `v*` tag builds `app-release.apk` and publishes it to GitHub Releases as `Vision-<tag>.apk`.

Local build (if you have the Android SDK): run the same model download step, then `gradle assembleRelease`.

## Honest limitations

- **Voiceprint is lightweight, not bank-grade.** It is an MFCC mean/std/delta cosine similarity with a threshold calibrated from your 3 enrollment samples (0.68–0.85). Same-speaker commands in a new tone or noisy place may occasionally be rejected; a very similar voice may occasionally pass. Re-enroll in your normal speaking environment and use **Test my voice** to check. Do not rely on it as a security boundary for sensitive data.
- **24h continuous mic is subject to Android/OEM limits.** It uses a foreground service with type `microphone`, a partial wake lock, and battery-optimization exemption, but aggressive OEM battery savers or Android background restrictions can still kill it. Keep the notification visible and disable battery optimization for Vision.
- **Background app launching** relies on the AccessibilityService (system-bound service exemption). If Accessibility is off, opening apps/URLs from the background may be blocked.
- **Power off/restart & Wi-Fi/Bluetooth toggles** open the system power/settings UI and try to tap the right control via Accessibility. On some OEM skins you may need to confirm manually. Without root/Shizuku, a true silent reboot or silent uninstall is not possible.
- **Recognition accuracy** depends on the small Indian-English Vosk model; it is best for English/Hinglish command words. Pure Hindi or heavy accents may be misrecognized; the optional cloud brain can recover open-ended requests when online.
- **Free brain limits:** free-tier keys have rate limits; Vision reports a friendly message if rejected/limited.
- **No passwords/OTPs/banking/payments** — hard-coded refusal, by design.

## Privacy

- Voiceprint, name, session logs and optional API key stay in the app's private storage on the phone.
- Offline speech recognition runs entirely on-device with Vosk.
- Only if you enable the optional cloud brain does the command text + visible screen text go to the endpoint you configured.

## License

MIT — see [LICENSE](LICENSE). Bundled Vosk model is distributed under its own Apache-2.0 terms by Alpha Cephei / Vosk.
