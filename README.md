# Vision

**Vision** is a voice-controlled Android assistant that answers only to its enrolled speaker.

- 🎙️ **First-run enrollment:** say **"Hello" three times**. Vision builds a voiceprint on the phone and checks every wake word / command against it.
- 🌙 **Wake & sleep:** wake word is strictly **"Vision"** (**"Hey Vision"**, **"Hi Vision"** and **"Ok Vision"** are ignored). Vision replies with a short chime, no "Yes?" speech. If no enrolled-user voice is heard for **10 seconds**, Vision goes back to **sleep mode** silently.
- 🎙️ **Natural female voices (HI + EN):** automatically prefers Google Speech Recognition & Synthesis HD/neural **female** voices for both Hindi (`hi-IN`) and Indian-English (`en-IN`), with natural pitch (`1.00`), speed presets, speech cleanup, a voice picker, and a bilingual sample test button.
- 🎨 **Vision orb:** for questions/conversation the **Vision Portal plasma-ring orb** floats over the screen and blurs/darkens the background (Android 12+ real blur). The ring waves with your live mic level while listening and animates while thinking/speaking. Pure phone actions stay completely silent and show **no orb**. When you are inside another app or game, the orb shrinks into a small **corner orb**.
- 🛑 **Barge-in:** while Vision is answering you, just start speaking — it stops its own voice immediately, listens to your new sentence and replies to that instead.
- ⚡ **Setup once, always ready (no 24h session option):** Vision auto-starts once voice is enrolled and Microphone permission is granted — no Start/Stop buttons and no 24-hour session cap. Runs continuously until you say **"stop vision"**, tap **Stop** in the notification, or toggle the **Vision Quick Settings tile**. Delayed/waiting tasks (up to 24h) remain built in automatically with no setting.
- 🧩 **Icon-free mode + boot auto-start:** optionally hide Vision's launcher icon after setup while keeping it removable in **Settings → Apps → Vision** (reopen via notification **Settings**, Quick Settings tile, or **"open vision settings"**). Restarts automatically after reboot/update (with Android 14/15 fallback notification if needed).
- 📴 **Offline speech:** bundled **Vosk** Indian-English model (8 kHz) — no internet needed for wake word, enrollment or built-in commands. A no-final safety net treats a settled partial as the full sentence after ~1.8 s, so long sentences are heard even when Vosk never emits a final result.
- 🧠 **Offline rules + optional free cloud brain:** common Hinglish/English commands work offline; open-ended commands can use a self-hosted **GPT-OSS 20B Colab brain** (auto-discovery, auto-refresh, live SSE streaming pass-through) and/or any OpenAI-compatible endpoint with a **free API key you enter in the app**. Vision never depends on Colab — without it, offline rules + your fallback key still work.
- 🔐 **Saved mobile PIN unlock + one-time secrets:** save your numeric phone PIN encrypted with Android Keystore and say **"unlock phone"** on the lock screen. For a bank OTP/password, tap the field and say **"type otp 123456"** or **"type password ..."** — Vision types it once and never stores, speaks, logs or sends it to any AI.
- 📱 **Phone control:** open/launch apps, tap text, type, scroll, read the screen, volume, brightness, torch, Wi-Fi/Bluetooth settings, media keys, calls, SMS, uninstall, power menu, lock/unlock screen, front/back photo capture, scheduled tasks, internet search/browser access, and file read/write/edit/delete/list/copy/move (with All-files access).
- 🎨 **New identity:** the **Vision Portal** app icon — a glowing violet → magenta → cyan plasma ring with a particle orb, adaptive icon (API 26+), themed monochrome icon, and matching in-app header logo and violet/indigo theme.
- ⚡ **Snappy replies:** low-reasoning GPT-OSS settings, short timeouts, cached Colab endpoint with quick fallback to Gemini so a dead Colab tunnel doesn't stall commands, and sentence-by-sentence streaming TTS that starts speaking as soon as the first words arrive.
- 🌌 **Dark cosmic UI (v1.3.0):** the Vision dashboard has a dark violet gradient theme, glassy cards and violet/cyan accents while keeping the existing **Vision Portal** logo unchanged.

## Download

Grab the latest APK from **[Releases](https://github.com/DEVILmihirYT/Vision/releases/latest)**:

- `Vision-v1.3.2.apk` — arm64-v8a, Android 8.0+ (API 26+). Adds **Live Screen Vision** (`AccessibilityService.takeScreenshot()`, no MediaProjection popup), built-in **`video-eye` v0.1.6** engine (live screen watching + saved/latest video analysis with exact near-duplicate frame dropping), smart multimodal routing to Gemini/vision fallback, and persistent release-keystore signing support via GitHub Secrets (`VISION_KEYSTORE_B64`). *(If upgrading from an older random-debug-key build like v1.1.1/v1.3.0/v1.3.1, uninstall Vision once first.)*
- Minimum tested target: Android 15 (moto g35 5G class device).

## First-time setup

1. **Install the APK** (allow "Install unknown apps" for your browser/files app if asked).
2. Open **Vision**.
3. **Voice enrollment (section 1):** type your name, tap **Record Enrollment (3 samples)**, and say
   **"Hello"** three times (4 seconds per sample).
   Vision checks the phrase with the offline recognizer and saves your voiceprint locally.
4. Tap **Grant All Permissions (guided setup)** in **section 2** once — it walks through Microphone/Notifications, Contacts/SMS/Call/Camera/Bluetooth Audio, Accessibility Service, Display Over Other Apps, All Files Access, Modify System Settings, and Battery Optimization sequentially.
5. **Section 3 — Female natural voice (HI + EN):** tap **Test Hindi + English female voice**, pick specific voices if you like, or open **Google TTS Voice Settings** to download HD voice packs.
6. **Section 4 — Mobile PIN:** enter your lock-screen numeric PIN (4–10 digits) and tap **Save PIN (encrypted on this phone)**.
7. **Section 5:** optional **Test my voice** (3 seconds) to check your match score vs. the threshold.
8. **Section 6 — Cloud brain:** paste the Colab **Discovery JSON URL** and/or a free fallback Gemini/Groq key.
9. **Section 7 (optional):** tap **Finish Setup & Hide App Icon** to remove the icon from your home screen / app drawer (it stays in **Settings → Apps → Vision** for uninstall). Vision auto-starts as soon as enrollment and Microphone permission are complete.

## How to use

```
You:  "Vision"
Vision: (short chime — no "Yes?", orb stays hidden)
You:  "Open YouTube"
Vision: (opens YouTube silently — pure actions have no speech and no orb)
...  (no user voice for 10 seconds)
Vision: (silently goes back to sleep)

You:  "Vision, open WhatsApp"          ← wake + command in one breath works too
You:  "Tap Search"
You:  "Type best biryani near me"
You:  "Scroll down"
You:  "Read screen"                    ← informational answer: orb + speech
You:  "Stop vision"                     ← ends the 24h session

You:  "Vision, what is a black hole?"  ← conversation: full orb + blurred background, waves while listening/speaking
Vision: "Black hole ek aisa area hai jahan gravity itni strong hai ki roshni bhi bahar nahi nikal sakti..."
You:  "wait, explain in simple words" ← barge-in: Vision stops mid-answer and replies to the new question

While playing a game/app:
You:  "Vision, what does this icon mean?" ← small corner orb, game stays usable, background not blurred
```

While sleeping, anything other than the wake word (or the wake word spoken by someone whose voiceprint does not match) is ignored. Every command while awake is also speaker-verified. With no verified user voice for 10 seconds Vision returns to sleep mode; it only wakes again on **"Vision"**.

### Supported built-in commands (offline, Hinglish + English)

| Area | Examples |
|---|---|
| Control | `stop vision`, `open vision settings`, `sleep`, `so jao`, `stop`, `chup` |
| Apps | `open youtube`, `launch whatsapp`, `kholo instagram`, `open settings`, `open camera` |
| Screen control | `tap Search`, `click Login`, `type hello world`, `likho hello`, `clear text`, `scroll down/up/left/right`, `read screen`, `what is on screen`, `back`, `home`, `recents`, `open notifications`, `open quick settings` |
| Web / maps | `open google.com` / `open google dot com`, `open website example.com`, `search for cricket score`, `google news`, `navigate to Delhi airport` |
| Volume / screen | `volume up`, `volume down`, `mute`, `unmute`, `set volume to 60`, `brightness up`, `brightness down`, `set brightness to 40`, `flashlight on/off` |
| Connectivity / media | `wifi on`, `wifi off`, `bluetooth on/off`, `play music`, `pause music`, `next song`, `previous song` |
| Calls / SMS | `call Mihir`, `call 9876543210`, `message to Mihir saying hello`, `send sms to 9876543210 hello` |
| Apps mgmt / power | `uninstall app YouTube`, `delete app Paytm`, `lock screen`, `unlock phone` / `pin dalo`, `restart phone`, `power off phone` |
| PIN / secrets | `unlock phone`, `pin dalo`, `type otp 123456`, `otp dalo 123456`, `type otp is 1 2 3 4 5 6`, `type password blue42`, `enter password blue42`, `my password is blue42` (typed once, never saved) |
| Files | `list files`, `list files in download`, `read file download notes dot txt`, `write hello world to download notes dot txt`, `create file download todo.txt with buy milk`, `append more text to download notes dot txt`, `edit file download notes.txt replace old with new`, `replace old with new in file download notes.txt`, `copy download a.txt to download b.txt`, `move download a.txt to download b.txt`, `create folder download Vision`, `delete download notes dot txt` |
| Info | `time`, `date`, `battery`, `help` |

**File tips:** say paths conversationally. `download notes dot txt` → `/sdcard/Download/notes.txt`; spaces in filenames become underscores. All-file commands need **All files access**. Delete always asks **"Say yes to confirm, or no to cancel."**

**Confirmation:** delete, uninstall, call, SMS, power off and restart ask for a spoken **yes** first. Say **no** / **nahi** / **cancel** to abort.

## Saved mobile PIN & one-time secrets (bank OTP / password)

- **Phone PIN unlock:** save your numeric lock-screen PIN in Vision → section 3. It is encrypted with an AES-256-GCM key in **Android Keystore**; the key never leaves the Keystore and the PIN is never spoken, logged, or sent to any brain. On the lock screen, wake Vision with **"Vision"** and say **"unlock phone"** (or **"pin dalo"**). Vision enters the PIN into the lock-screen PIN pad/field using Accessibility, then clears it from memory. Requires Accessibility enabled and screen on (Vision wakes the display).
- **One-time OTP / bank password:** focus the field (tap it once), then say **"type otp 123456"**, **"type otp is 1 2 3 4 5 6"**, **"type password blue42"**, or **"my password is blue42"**. Vision types the value once into the focused field via Accessibility (`ACTION_SET_TEXT`, no clipboard) and **does not save, repeat, speak aloud, log, or send it to any AI brain** — the safety guard runs before the cloud brain, and password/PIN fields are excluded from screen reading. Banking transfers, payments, card details and balance actions are still always refused.
- **Limits:** speech recognition can mishear digits/letters (especially symbols in passwords), so verify the field before submitting; the PIN pad works on stock Android 15-style lock screens but OEM lock screens may differ; if the first attempt fails, unlock manually and check the saved PIN. The voiceprint is lightweight, not a bank-grade lock on the saved PIN.

**Hard limits:** Vision still refuses payments, transfers, credit/debit card details, CVV, UPI and bank actions. It cannot bypass locks, enter a PIN you haven't saved/typed once, or do silent/root operations.

## Optional cloud brain: Colab GPT-OSS 20B + fallback

For open-ended commands (e.g. *"open WhatsApp and message Mom that I'll be late"* → multi-step planning), Vision can use an OpenAI-compatible chat-completions endpoint. Recommended setup:

### A. Free GPT-OSS 20B on Google Colab (optional, auto-discovered)

A ready Colab notebook **`Vision_GPT_OSS_20B_Server.ipynb`** (in the user's Google Drive → `Colab Notebooks`) runs **OpenAI `gpt-oss:20b`** (Ollama, MXFP4) on a free **Tesla T4** GPU and publishes a tiny JSON discovery file:

1. Open the notebook in Colab: `Runtime → Change runtime type → T4 GPU → Save`, then `Runtime → Run all`.
2. Wait 3–6 minutes on first run: it installs Ollama + cloudflared, pulls `gpt-oss:20b` (~13 GB), warms it on GPU, starts a Bearer-protected proxy on port 8000 and a Cloudflare quick tunnel, and prints the **Discovery JSON URL** (e.g. `https://jsonstorage.com/...`).
3. In Vision → section 5, paste **only the Discovery JSON URL** into **Colab discovery JSON URL**, tap **Save brain settings**, then **Refresh Colab discovery now** (or just ask a question — Vision fetches it automatically).
4. **Leave the notebook tab open** on Wi-Fi + charger. Its last cell keeps the runtime busy and installs a JS auto-reconnect helper that re-clicks Connect/Reconnect dialogs every 30 s. A background watchdog keeps Ollama, the proxy and the tunnel alive and republishes the discovery JSON whenever the tunnel URL changes.

**Streaming:** the proxy passes OpenAI-style SSE chunks through live, and Vision speaks the `say` field sentence-by-sentence as it streams, so the first words start within about a second instead of waiting for the whole reply.

**Auto-connect & failover in Vision:** Vision caches the discovered endpoint/key for 3 minutes, re-reads the discovery JSON when stale or when a request fails, retries once if the tunnel URL/key actually changed, and otherwise falls back quickly to your direct endpoint (e.g. Gemini). After a Colab failure, the next 45 seconds prefer the fallback so voice replies stay fast. If the notebook is restarted and prints a new tunnel URL, Vision picks it up automatically from the same Discovery JSON URL.

**Honest limits:** a free Colab VM can still be reclaimed (max ~12 h session, idle/usage limits, or if the tab is closed/backgrounded aggressively). The Android app cannot start a dead Colab VM on its own (that needs browser + Google login) — open the notebook and **Run all** again; Vision then auto-fetches the new endpoint. The discovery bin on jsonstorage expires after 30 days without a write (each heartbeat/restart extends it). The notebook embeds the write key for that discovery bin — **do not share the notebook publicly**; make your own bin/key if you fork it. Streaming keeps perceived latency low; simple replies still need the model's first tokens (~1–2 s) plus network/TTS latency. Keep the tab open for the VM to stay alive.

### B. Free fallback API key (recommended so Vision still answers if Colab stops)

1. Get a **free** API key from e.g. [Google AI Studio](https://aistudio.google.com/apikey) (Gemini has an OpenAI-compatible endpoint).
2. In Vision → section 5, paste it into **Fallback / direct API key**, keep the default URL
   `https://generativelanguage.googleapis.com/v1beta/openai/chat/completions` and model `gemini-3.5-flash-lite` (or your own compatible URL/model), tap **Save brain settings**.
3. Both fields can be set together: Vision tries Colab GPT-OSS first, then Gemini. If only one is set, it uses that one. Without any of them, Vision still works fully offline with the built-in rules.

- Keys are stored **only on your phone** in Vision's private SharedPreferences; they are **not** in this repo or APK.
- The cloud brain receives the command text and the current screen's visible text (password fields are excluded; secret/banking commands are blocked before the brain). Don't use it on sensitive screens.
- Safety guard runs before the brain: banking/payments/cards are always refused; one-time OTP/password typing is handled locally and never sent to any brain.

## Architecture

| Piece | File |
|---|---|
| Dashboard, enrollment, speaker test, permissions, PIN & brain settings | `MainActivity.java` |
| Keystore-encrypted phone PIN storage (AES-GCM) | `SecretStore.java` |
| 24h foreground service, 10s sleep state machine, speaker gate, Vosk loop | `VisionService.java` |
| Wake-word variants & stripping | `Wake.java` |
| Floating Vision orb (full/corner, blur, mic waves, auto-mode) | `OrbOverlay.java` |
| MFCC + delta voiceprint (48-D cosine) | `VoicePrint.java` |
| Accessibility actions (tap text, type, scroll, read screen, switches, dialogs, lock-screen PIN, one-time secret typing) | `VisionAccessibilityService.java` |
| Apps, files, volume, brightness, torch, SMS, calls, power, uninstall, PIN unlock, one-time secret typing | `PhoneActions.java` |
| Offline Hinglish/English command rules + confirmations | `CommandProcessor.java` |
| Optional OpenAI-compatible 2-round agent loop + Colab discovery/auto-refresh/failover | `LlmBrain.java` |
| Android TTS with bilingual voices, streaming queue, barge-in cancel | `SpeechOutput.java` |
| Bundled Vosk model extraction | `VoskModelManager.java` |

**Audio pipeline:** `AudioRecord 16 kHz mono → ring buffer (8 s) → 2:1 downsample to 8 kHz → Vosk (8 kHz Indian-English model)`. The ring buffer feeds the MFCC voiceprint only after Vosk produces a partial/final transcript. While TTS speaks, the mic stays open just for verified barge-in (the enrolled voiceprint pauses TTS and cancels the in-flight brain stream); after speech/reset the recognizer is cleared so Vision never triggers on its own voice. A settled partial (no final from Vosk) is promoted to a full sentence after ~1.8 s (normal) or ~0.9 s (barge-in).

**Continuous service + 24h task cap:** `VisionService` runs continuously with periodic WakeLock renewal until stopped via `"stop vision"`, the notification **Stop** action, or the **Vision Quick Settings tile**. Delayed/waiting tasks in `TaskScheduler` have a built-in `MAX_DELAY_MS = 24h` limit (no user setting).

## Build

The repo builds the APK automatically in GitHub Actions (`.github/workflows/build-release.yml`):

- JDK 17, Gradle 8.7, Android Gradle Plugin 8.6.1, compileSdk 35, targetSdk 34, minSdk 26, ABI arm64-v8a.
- The offline Vosk Indian-English model (`vosk-model-small-en-in-0.4.zip`, ~38 MB) is downloaded from `alphacephei.com` during the build and copied into `app/src/main/assets/model-en-in/` — it is not committed to git.
- Vosk engine: `com.alphacephei:vosk-android:0.3.47` (Apache-2.0) from Maven Central.
- Pushing a `v*` tag builds `app-release.apk` and publishes it to GitHub Releases as `Vision-<tag>.apk`.

Local build (if you have the Android SDK): run the same model download step, then `gradle assembleRelease`.

## Honest limitations

- **Voiceprint is lightweight, not bank-grade.** It is an MFCC mean/std/delta cosine similarity with a threshold calibrated from your 3 enrollment samples (0.62–0.78). Same-speaker commands in a new tone or noisy place may occasionally be rejected; a very similar voice may occasionally pass. Re-enroll in your normal speaking environment and use **Test my voice** to check. Do not rely on it as a security boundary for sensitive data — especially since the saved PIN can be unlocked by a verified-sounding voice command.
- **24h continuous mic is subject to Android/OEM limits.** It uses a foreground service with type `microphone`, a partial wake lock, and battery-optimization exemption, but aggressive OEM battery savers or Android background restrictions can still kill it. Keep the notification visible and disable battery optimization for Vision.
- **Colab auto-reconnect is best-effort.** The notebook's JS helper only works while the Colab tab stays open in a browser; a fully reclaimed free Colab VM must be started again with **Run all** (Vision then picks up the new endpoint from the discovery JSON automatically). Free Colab limits (~12 h max session, GPU quota/idle reclaim) apply and are outside Vision's control. The app itself has no Colab dependency.
- **PIN unlock & one-time secret typing depend on Accessibility and the phone's UI.** Stock Android/Pixel-style lock-screen PIN pads and most EditText fields work; some OEM lock screens or custom banking keyboards may not expose nodes or may block `ACTION_SET_TEXT`. Speech recognition may mishear digits/letters (especially symbols), so check the field. The PIN is Keystore-encrypted at rest, but the app decrypts it when a speaker-verified "unlock phone" command runs.
- **Banking/payment actions remain blocked.** Vision refuses transfers, payments, UPI, card details, CVV and balance checks; it only types a one-time OTP/password you dictate into a field you focused. It never stores, repeats, logs or sends those values to any AI.
- **Background app launching** relies on the AccessibilityService (system-bound service exemption). If Accessibility is off, opening apps/URLs from the background may be blocked.
- **Power off/restart & Wi-Fi/Bluetooth toggles** open the system power/settings UI and try to tap the right control via Accessibility. On some OEM skins you may need to confirm manually. Without root/Shizuku, a true silent reboot or silent uninstall is not possible.
- **Recognition accuracy** depends on the small Indian-English Vosk model; it is best for English/Hinglish command words. Pure Hindi or heavy accents may be misrecognized; the optional cloud brain can recover open-ended requests when online.
- **Free brain limits:** free-tier keys have rate limits; Vision reports a friendly message if rejected/limited. GPT-OSS 20B on a free T4 is slower than cloud Gemini; streaming hides some of that, but complex multi-action commands still take a few seconds.
- **Orb/blur limits:** the floating orb needs the "Display over other apps" permission. True background blur needs Android 12+; on older phones Vision falls back to a dark violet scrim. Corner mode relies on the Accessibility service to know which app is in front.

## Privacy

- Voiceprint, name, PIN ciphertext, session state and optional API keys/discovery cache stay in the app's private storage on the phone (`allowBackup=false`).
- Offline speech recognition runs entirely on-device with Vosk; transcripts are not persisted or logged.
- The phone PIN is encrypted with Android Keystore (AES-256-GCM) and only decrypted transiently when you say **"unlock phone"**.
- One-time OTPs/passwords are typed directly into the focused field, are never stored or logged, and never reach TTS or the cloud brain; password/PIN fields are excluded from screen text.
- Only if you enable the optional cloud brain does the command text + visible screen text go to the endpoint you configured (Colab GPT-OSS or your direct provider).

## License

MIT — see [LICENSE](LICENSE). Bundled Vosk model is distributed under its own Apache-2.0 terms by Alpha Cephei / Vosk.
