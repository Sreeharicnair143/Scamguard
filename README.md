## 🆕 Latest Updates (December 2026) — Sentinel Dialer UI/UX Overhaul, Swipe Call Screen & Offline Multilingual ASR

### 🎨 Sentinel Dialer UI/UX & Material 3 `DayNight` Overhaul
- **Custom Brand Identity (Light, Dark & System):** Replaced hardcoded dark-navy styling and UI emojis with a tailored Material 3 **`DayNight.NoActionBar`** Teal-Slate / Emerald-Shield palette (`values/colors.xml` + `values-night/colors.xml` + `values/attrs.xml`) and **39 uniform 24dp vector drawables** (`ic_*.xml`). Switch themes instantaneously from the search bar **`⋮`** menu (**System / Light / Dark**), persisted across cold launches via `ScamGuardApp` + `ThemeManager`.
- **Clean 4-Destination Navigation:** Reorganized the bottom bar into **Recents**, **Contacts**, **ScamGuard** (segmented hub toggling between **Scam ID** and **Live Transcriber** — fixing the old `"Transcripter"` typo while preserving `EXTRA_OPEN_TAB` `1..5`), and **Keypad**.
- **Smart Grouped Call Logs (`CallLogGrouper` & `RecentsAdapter`):**
  - Groups consecutive same-day calls from the same normalized phone number with **`(N)`** count badges and date section headers (**`Today`**, **`Yesterday`**, **`Earlier this week`**, **`Older`**).
  - Non-truncated timestamps, human-readable durations (`56m 33s`, never `3393s`), semantic coral tinting for missed/declined calls, and compact status pills (`Blocked`, `Spam`, `Rec`, `Verified`).
  - Tap any row to smoothly expand an inline drawer (**Call**, **Message**, **History (`N`)**, **Block / Report** or **Contact Info**). **History (`N`)** opens a full bottom sheet listing every individual call in the burst with an inline **Play** button when a matching recording exists.
- **Real Contact Photos & Lean Caching (`ContactPhotoLoader`):** Asynchronously loads contact thumbnails on `Dispatchers.IO` with a bounded **6 MB `LruCache`**, negative-hit caching, and `WeakReference` + tag checks (zero LeakCanary leaks).
- **Upgraded Search, Favorites, Contacts & T9 Keypad:**
  - Floating pill search bar with protection shield indicator, **Voice Search** (`RecognizerIntent`), and **Appearance & Quick Settings** bottom sheet (theme toggle, Default Dialer status, Shizuku status, offline ASR model summary).
  - **Collapsible Favorites strip** (persists expanded/collapsed state) + searchable **Manage Favorites** bottom sheet (`+ Add`).
  - Alphabetical **Contacts** list with Google account filter and **`+ New Contact`** FAB.
  - Tactile **T9 Keypad** with haptics, live T9 contact suggestion strip, long-press `0` for `+`, tap display to copy / long-press to paste, long-press backspace to clear, and direct Caller ID lookup.
- **Redesigned Incoming & Active Call Screen (`InCallActivity` & `SwipeCallSliderView`):**
  - **Zero-dependency `SwipeCallSliderView`** (`app/src/main/java/com/example/scamguard/ui/SwipeCallSliderView.kt`): centered frosted glass track (`72dp`), `60dp` thumb (`76dp` hit-box), multi-touch-safe drag physics, `±72%` commit threshold, smooth emerald/coral tint & `0°→135°` hang-up icon morphing, `CLOCK_TICK` + `CONFIRM`/`REJECT` haptics, `OvershootInterpolator` spring-back, traveling idle chevrons, TalkBack custom actions, and full animator cleanup on stop/detach.
  - **Threat-Reactive Atmospheric Backgrounds:** Layered radial gradients (`bg_incall_safe/unknown/suspicious/scam.xml`) fading to deep obsidian-slate (`#0A0F14`) tinted dynamically from `ScamIntelligenceRepo` (`Saved Contact`/`Verified Safe`, `Unknown Caller`, `Suspicious Caller`, `Likely Scam`/`Blocked Caller`).
  - **Cutout & Capsule Inset Fix:** Uses `maxOf(systemBars.top, displayCutout.top) + 24dp` so the caller status pill clears camera punch-holes and ColorOS live capsules (`1 device`), while preserving the original comfortable one-handed vertical height of the answer/decline zone (`~96–99dp` center above `systemBars.bottom`).
  - **Harmonized Active Call Screen:** Smooth `~220ms` crossfade on answer into a compact `92dp` avatar (with matched `frameAvatarContainer` spacing and live tabular timer), translucent **Live ASR Transcript** card with concise tier badge (`Downlink` / `Voice` / `Mic` + active language), tabular `RMS` readout (`fontFeatureSettings="tnum"`, zero header truncation), and preserved `btnAsrRedetectLang`, secondary `Add Call` / `Merge Calls` pills, a 5-button frosted glass dock (**Mute**, **Keypad**, **Speaker**, **Record**, **Hold**), and a `68dp` **End Call** button. Strict lock-screen isolation (`singleInstance`, `finishAndRemoveTask()`) and zero-leak animator lifecycle preserved.

---

### ✨ Offline Multilingual Live Transcription & Shizuku

ScamGuard AI can **listen to live phone calls completely offline** (no internet, no cloud server, no data leaving your phone) and turn the caller's voice into text in **English, Malayalam, or Hindi**.

- **Automatic Language Detection on Calls:** When someone calls you, ScamGuard listens to the first ~2.5 seconds of their speech, automatically figures out whether they are speaking **English**, **Malayalam**, or **Hindi**, frees the detector from memory, and transcribes the call live (including the opening words it just heard).
- **Manual Language Picker Off-Call (`ScamGuard → Live Transcriber`):** When you are *not* on a call, you can manually pick **English**, **Malayalam**, or **Hindi** to test your microphone offline (`Start Mic Test`). During a real call, the app automatically switches to **Auto** mode.
- **Works in Both Earpiece & Speaker:** Using **Shizuku** (explained below), ScamGuard captures the caller's voice directly — whether you hold the phone to your ear or use speakerphone.
- **Removed Old Zipformer 20M Fallback (-41.6 MB):** The older English-only fallback model bundled inside the app was deleted so the APK stays smaller and cleaner.

---

### 📦 App Size & AI Model Sizes (Exact Measured Values)

> **Why are the models stored outside the APK?** Putting ~696 MB of AI models inside the APK would make the app huge to install and waste extra phone storage. Storing them in the app's external folder (`asr-models/`) keeps the APK smaller and lets you update models without reinstalling the app.

| Component / File | Language / Purpose | Storage Location | Exact Size |
| :--- | :--- | :--- | :--- |
| **`app-debug.apk`** *(includes `sherpa-onnx-2.0.4.aar` at 55.42 MB, UI, Telecom, ML Kit & LeakCanary)* | Android app (debug build) | Installed App | **147.19 MB** |
| **`en/model.int8.onnx`** | English speech-to-text (NeMo FastConformer CTC) | External `asr-models/` | **166.52 MB** |
| **`en/tokens.txt`** | English vocabulary list | External `asr-models/` | **0.01 MB** (11 KB) |
| **`ml/model.int8.onnx`** | Malayalam speech-to-text (AI4Bharat IndicConformer CTC) | External `asr-models/` | **188.44 MB** |
| **`hi/model.int8.onnx`** | Hindi speech-to-text (AI4Bharat IndicConformer CTC) | External `asr-models/` | **188.44 MB** |
| **`tokens.txt`** | Shared Malayalam & Hindi vocabulary list | External `asr-models/` | **0.06 MB** (66 KB) |
| **`ten-vad.onnx`** | Voice Activity Detection (ignores silence & noise) | External `asr-models/` | **0.32 MB** (332 KB) |
| **`lid/base-encoder.int8.onnx`** | Auto Language Detector — audio encoder (Whisper Base INT8) | External `asr-models/` | **27.77 MB** |
| **`lid/base-decoder.int8.onnx`** | Auto Language Detector — classifier decoder (Whisper Base INT8) | External `asr-models/` | **124.62 MB** |
| **Total External Models Required on Phone** | All 3 languages + VAD + Auto LID | `asr-models/` | **696.19 MB** |
| **Total Combined Footprint (Debug APK + Models)** | Everything needed to run on a phone | App + `asr-models/` | **843.37 MB** |

*(Note: A **release** APK built without debug tools like LeakCanary and with R8 code shrinking enabled will be smaller than the 147.19 MB debug APK. Only **one** language model is loaded into memory at a time.)*

---

### 🧠 RAM Consumption & Speed Benchmarks
Measured on a real **Realme RMX3660** (Snapdragon 695 5G · **6 GB RAM** · Android 15):

| State / Task | Measured Value | What It Means |
| :--- | :--- | :--- |
| **Idle (No Call, No ASR)** | **~108 MB PSS** (`110,168 KB`, native heap ~17 MB) | Very light when sitting in the background |
| **Active Call / Active Transcription** *(1 language + TEN VAD loaded)* | **~322 MB PSS** (`329,578 KB`, native heap ~216 MB) | Fits comfortably on a 6 GB RAM phone |
| **Whisper Base Language Detection** *(one-shot at call start)* | **2.1 – 2.7 seconds** | Detects EN/ML/HI, then **immediately frees** its RAM |
| **Speech Model + TEN VAD Startup** | **1.16 s** (`ml`) · **1.88 s** warm (`en`) · **2.49 s** cold (`en`) · TEN VAD: **9 – 24 ms** | Fast enough that opening words are buffered & replayed |
| **Live Malayalam Transcript Speed** | **~170 ms** between finalized sentences | Near real-time captions during a call |
| **After Call Ends** | Native RAM drops from **~216 MB → ~17 MB** | Zero memory leaks; cleans up immediately |

---

### 🤔 What Is Shizuku? (And Do You Need It?)
**The Problem:** On modern Android phones (Android 10–15), Google blocks normal apps from recording or listening to the **other person's voice** during a phone call for privacy reasons. If you try without special access, the microphone only receives silence (`RMS 0.0000`).

**How Shizuku Solves It (No Root Needed):** **Shizuku** is a popular, free, open-source Android app that safely lets trusted apps (like ScamGuard) borrow Android's built-in **developer/ADB permission** (`com.android.shell`) to capture incoming call audio (`VOICE_DOWNLINK`) in **both earpiece and speakerphone** — **without rooting** your phone or unlocking the bootloader.

**Do teammates need Shizuku?**
| What You Want to Do | Shizuku Required? |
| :--- | :--- |
| Build the project, use the dialer, contacts, SMS replies, call logs | **No** |
| Test offline transcription in **ScamGuard → Live Transcriber (`Start Mic Test`)** | **No** |
| Transcribe **live incoming phone calls** (earpiece + speaker) on Android 12–15 | **Yes** |

---

### 📲 Step-by-Step Shizuku Setup Guide (For Beginners & Teammates)
Follow these steps once on your Android phone (Android 11 or newer):

1. **Install Shizuku**
   - Install **Shizuku** from the Google Play Store (or official GitHub releases: `RikkaApps/Shizuku`).
2. **Turn On Developer Options**
   - Go to **Settings → About phone → Build number** (or *Version* on Realme/OPPO/OnePlus).
   - Tap **Build number** **7 times** until you see *"You are now a developer!"*.
3. **Disable Permission Monitoring *(Important for Realme / OPPO / OnePlus / Xiaomi!)***
   - Go to **Settings → System / Additional settings → Developer options**.
   - Scroll down and **turn ON** *Disable permission monitoring* (or on Xiaomi/MIUI, turn ON *USB debugging (Security settings)*).
   - *Skipping this step causes Shizuku to show: `"The permission of adb is limited"`.*
4. **Start Shizuku via Wireless Debugging (No PC Needed)**
   - Connect your phone to **Wi-Fi** (Wireless Debugging requires Wi-Fi).
   - In **Developer options**, enable **Wireless debugging**.
   - Open the **Shizuku** app → tap **Pairing** under *"Start via Wireless debugging"*.
   - Tap **Developer options** inside Shizuku, go to **Wireless debugging → Pair device with pairing code**, and enter the **6-digit code** into the Shizuku notification.
   - Return to **Shizuku** and tap **Start**. Wait until it says **`Shizuku is running`**.
5. **Grant Shizuku Permission to ScamGuard**
   - Open **ScamGuard** → go to **ScamGuard → Live Transcriber** (or tap **`⋮`** → **Shizuku Audio Helper**).
   - Tap **`Grant Shizuku`** and press **Allow always** on the popup.
   - The badge will turn green: **`Shizuku: Ready`**.

> **⚠️ Good to Know:** If you **restart/reboot your phone**, Shizuku stops automatically (this is an Android security rule). Just open the Shizuku app and tap **Start** under Wireless Debugging again — you don't need to re-pair!

---

### 📥 Putting the AI Models on Your Phone (One-Time Setup)
Because the model files are large (~696 MB total), they are excluded from Git. Download them once on your computer into `app/models-staging/`:

1. **`ten-vad.onnx`** (332 KB): From `https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models` *(must be this Sherpa-ONNX version, NOT the raw `TEN-framework` file, or the app will crash).*
2. **`tokens.txt`**, **`en/model.int8.onnx`**, **`en/tokens.txt`**, **`ml/model.int8.onnx`**, **`hi/model.int8.onnx`**: From `https://huggingface.co/parismitaglobalsolutions/indicconformer-sherpa-onnx`.
3. **`lid/base-encoder.int8.onnx`** & **`lid/base-decoder.int8.onnx`**: From `https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base`.

Then connect your phone via USB (with USB debugging ON) and push them using **Windows PowerShell**:
```powershell
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$dst = "/sdcard/Android/data/com.example.scamguard/files/asr-models"
& $adb shell "mkdir -p $dst/en $dst/ml $dst/hi $dst/lid"
& $adb push app\models-staging\ten-vad.onnx "$dst/ten-vad.onnx"
& $adb push app\models-staging\tokens.txt "$dst/tokens.txt"
& $adb push app\models-staging\en\tokens.txt "$dst/en/tokens.txt"
& $adb push app\models-staging\en\model.int8.onnx "$dst/en/model.int8.onnx"
& $adb push app\models-staging\ml\model.int8.onnx "$dst/ml/model.int8.onnx"
& $adb push app\models-staging\hi\model.int8.onnx "$dst/hi/model.int8.onnx"
& $adb push app\models-staging\lid\base-encoder.int8.onnx "$dst/lid/base-encoder.int8.onnx"
& $adb push app\models-staging\lid\base-decoder.int8.onnx "$dst/lid/base-decoder.int8.onnx"
```
Once pushed, open **ScamGuard → Live Transcriber**, tap the language button, and confirm **English**, **Malayalam**, and **Hindi** all show **`Ready`**.

#### 🤖 Alternative Method (Easiest): Let an AI Coding Agent Do It for You
Don't want to download or run commands manually? Connect your phone via USB (with **USB debugging ON**), open this project in Android Studio / Antigravity / Cursor / Claude Code, and **copy-paste this prompt**:

```text
Set up all required offline AI models for ScamGuard AI on my connected Android phone.

Requirements:
1. Ensure `app/models-staging/` is listed in `.gitignore` (do not commit any `.onnx` files).
2. Download these exact 8 files into `app/models-staging/` (skip any file that already exists with the exact expected byte size):
   - `app/models-staging/ten-vad.onnx` (332211 bytes — MUST be from Sherpa-ONNX releases with metadata, NOT the raw TEN-framework file):
     https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/ten-vad.onnx
   - `app/models-staging/tokens.txt` (67605 bytes):
     https://huggingface.co/parismitaglobalsolutions/indicconformer-sherpa-onnx/resolve/main/tokens.txt
   - `app/models-staging/en/tokens.txt` (11433 bytes):
     https://huggingface.co/parismitaglobalsolutions/indicconformer-sherpa-onnx/resolve/main/en/tokens.txt
   - `app/models-staging/en/model.int8.onnx` (174610057 bytes):
     https://huggingface.co/parismitaglobalsolutions/indicconformer-sherpa-onnx/resolve/main/en/model.int8.onnx
   - `app/models-staging/ml/model.int8.onnx` (197595555 bytes):
     https://huggingface.co/parismitaglobalsolutions/indicconformer-sherpa-onnx/resolve/main/ml/model.int8.onnx
   - `app/models-staging/hi/model.int8.onnx` (197595593 bytes):
     https://huggingface.co/parismitaglobalsolutions/indicconformer-sherpa-onnx/resolve/main/hi/model.int8.onnx
   - `app/models-staging/lid/base-encoder.int8.onnx` (29120534 bytes):
     https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base/resolve/main/base-encoder.int8.onnx
   - `app/models-staging/lid/base-decoder.int8.onnx` (130672026 bytes):
     https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base/resolve/main/base-decoder.int8.onnx
3. Use `curl -L --fail --retry 3` and verify every downloaded file's exact byte size. Stop and retry if any size mismatches.
4. Detect `adb` on my OS (Windows: `%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe`; macOS/Linux: `adb`), confirm a device is connected via `adb devices`, and check free space via `adb shell df -h /data` (warn me if under 1 GB).
5. Push all 8 files preserving subfolders to `/sdcard/Android/data/com.example.scamguard/files/asr-models/` (`en/`, `ml/`, `hi/`, `lid/`).
6. Verify all 8 file sizes on the phone with `adb shell ls -la`, check if `shizuku_server` is running (`adb shell ps -A | grep shizuku`), and report a concise summary. Do not modify any Kotlin/Java source files.
```

---

### 📖 Plain-English Glossary of Technical Terms
| Term | Simple Meaning |
| :--- | :--- |
| **ASR** *(Automatic Speech Recognition)* | Technology that converts spoken voice into written text (speech-to-text). |
| **Sherpa-ONNX** | The offline AI engine library (`sherpa-onnx-2.0.4.aar`) that runs the speech models directly on your phone's CPU with no internet. |
| **ONNX & `int8`** | A standard format for AI models. **`int8`** means the numbers inside the model are compressed (quantized) to 8-bit integers so the file is much smaller and runs faster on phones with very little accuracy loss. |
| **CTC** *(Connectionist Temporal Classification)* | A fast type of speech-to-text model design that maps audio straight to letters/words — ideal for live phone captions. |
| **VAD / TEN VAD** *(Voice Activity Detection)* | A tiny helper AI (`ten-vad.onnx`, 332 KB) that detects *"is someone speaking right now or is it just silence/noise?"* so the main AI doesn't waste battery decoding silence. |
| **LID** *(Language Identification)* | A helper AI (Whisper Base INT8) that listens to ~2.5 seconds of audio to guess whether the caller is speaking English, Malayalam, or Hindi. |
| **Tokens (`tokens.txt`)** | A dictionary/lookup file mapping the model's internal ID numbers back into actual letters and syllables (English, Malayalam, or Hindi). |
| **`VOICE_DOWNLINK`** | Android's internal audio channel containing **only the incoming caller's voice** coming down from the phone call — separate from your own voice. |
| **Shizuku** | A free no-root app that lets ScamGuard borrow Android's shell permission to read `VOICE_DOWNLINK` audio safely. |
| **`UserService` & AIDL** | Android's way for ScamGuard to run a tiny background audio helper inside Shizuku's process and talk to it securely (`ICallAudioService.aidl`). |
| **`adb`** *(Android Debug Bridge)* | Google's official command-line tool (included with Android Studio) for installing apps, copying model files to a phone, and reading logs (`logcat`). |
| **PSS / RAM** *(Proportional Set Size)* | The most accurate way Android measures how much phone memory (RAM) an app is actually using right now. |
| **Native Heap** | Memory used by C/C++ libraries (like the Sherpa-ONNX AI engine) rather than Kotlin/Java code. |
| **`ROLE_DIALER`** | The special Android permission/role that lets ScamGuard replace the built-in Phone app. |
| **Foreground Service** | A background task that shows a persistent notification so Android does not kill it during an active phone call (especially when the screen turns off against your ear). |
| **LeakCanary** | A debug-only tool built into ScamGuard that warns developers if any screen or object stays stuck in memory after closing. |
| **`ViewBinding`** | An Android feature that connects Kotlin code safely to XML layout views (buttons, text boxes, cards). |

---

### 📂 New / Updated ASR Files
```text
app/src/main/
├── aidl/com/example/scamguard/asr/ICallAudioService.aidl
└── java/com/example/scamguard/asr/
    ├── AsrLanguage.kt               # EN/ML/HI/TEN VAD/LID file paths & strict ISO mapping
    ├── AsrSessionManager.kt         # Thread-safe live UI state & transcript history
    ├── CallAsrPipeline.kt           # 3-tier pipeline + TEN VAD language detection & audio replay
    ├── NlpTranscriptContract.kt     # Interface ready for Phase II scam-detection AI
    ├── SherpaAsrEngine.kt           # Offline FastConformer/IndicConformer CTC + TEN VAD engine
    ├── ShizukuAudioManager.kt       # Shizuku connection, timeout handling & error reporting
    ├── ShizukuDownlinkService.kt    # VOICE_DOWNLINK capture with com.android.shell attribution
    └── SpokenLanguageDetector.kt    # One-shot Whisper Base/Tiny INT8 LID with instant RAM release
```

---

# 🛡️ ScamGuard AI — Smart Android Dialer & Telecom Fraud Protection

**ScamGuard AI** is a privacy-preserving, Material You dark-themed replacement Default Phone Dialer (`ROLE_DIALER`) and In-Call application for Android. It replaces the default phone application to provide proactive caller reputation, crowdsourced spam blocking, built-in call recording with an interactive media player, and a context-aware call management experience—while remaining architecturally ready for real-time on-device Edge AI threat detection.

---

## ✨ Key Features & Architecture

### 1. Smart In-Call Service (`ScamGuardInCallService`)
The core background telephony service extending Android's `InCallService` to manage the complete call lifecycle:
- **Context-Aware Incoming Call Presentation**:
  - **Phone Locked / Screen Off**: Wakes the screen and launches the full-screen incoming-call UI directly over the lock screen (`showWhenLocked` / `turnScreenOn`) so users can view caller details and answer or decline without unlocking the phone.
  - **Phone Unlocked / Using Another App**: Displays a non-intrusive, high-priority `NotificationCompat.CallStyle` heads-up banner with **Answer** and **Decline** actions without interrupting the user's active app.
- **Persistent Ongoing-Call Notification**: Maintains a native `CallStyle` foreground service notification when the app is minimized, complete with a live chronometer timer and working **Mute**, **Speaker**, **Hold/Resume**, and **End Call** actions.
- **Complete Call & Audio Controls**: Handles answering, rejecting, holding/resuming, inline 3x4 DTMF keypad tones, speakerphone/earpiece/Bluetooth routing, and **Add Call** with carrier conference call merging via the `⋮ More` menu.

### 2. Scam Intelligence & Caller ID (`ScamIntelligenceRepo`)
A local threat-intelligence and contact management repository designed to evaluate callers and block unwanted spam:
- **Caller Reputation & Heuristics**: Evaluates incoming and dialed phone numbers, assigning risk levels (`SAFE`, `SUSPICIOUS`, `CRITICAL_SCAM`) and automatically flagging TRAI `140`-series promotional telemarketers vs. `160`-series transactional banking/service lines.
- **Community Spam Reporting & Auto-Blocking**: Allows users to tag unknown caller names, categorize scams (e.g., Digital Arrest, CBI/Authority Impersonation, Courier Fraud, OTP Phishing), and automatically reject incoming calls from blacklisted numbers.
- **Canonical Contact Deduplication & Account Filtering**: Normalizes phone numbers into 10-digit canonical keys to prevent duplicate contact rows and supports filtering contacts by synced Google Accounts.
- **Searchable Favorites Management**: Features a searchable **Manage Favorites** bottom sheet (`+ Add`) with instant name/number filtering and a horizontal quick-dial Favorites strip at the top of the Recents and Contacts tabs.

### 3. Built-In Call Recording & Interactive Audio Player
- **Hardware-Verified Call Recording**: Captures active call audio (where supported by the device and Android OS) into `.m4a` AAC files stored inside the app's dedicated `CallRecordings` directory.
- **Persistent Metadata Tracking**: Logs the caller's name, phone number, recording timestamp, duration, and file path in persistent JSON metadata with automatic disk discovery across app restarts.
- **Interactive Media Player Bottom Sheet**: Tapping any saved recording opens a custom player featuring **Play/Pause**, a scrubbable **`SeekBar`**, live elapsed/total time (`00:00 / 00:00`), media speaker routing (`USAGE_MEDIA`), and file deletion cleanup.

### 4. Swipe-Up Quick SMS Replies
- Enables users to swipe up (or tap) the **💬 Reply with SMS** pill on the incoming-call screen to send preset or custom SMS replies via `SmsManager` and automatically terminate the incoming call (with built-in VoLTE/IMS modem retry handling).

### 5. Premium Dialer UI & 6-Tab Recents Filtering
- **Smart T9 Keypad**: Rounded Material You keypad with live contact matching, instant Caller ID lookup, vector handset icons, and one-tap contact saving.
- **6-Tab Call Log Filters**: Filter recent calls instantly by **All**, **Missed**, **Contacts**, **Non-Spam**, **Spam**, and **Recordings**.
- **Modern Contact Action Sheet**: Tapping any contact or call log opens a bottom sheet with aligned **Call**, **Send SMS**, and **Favorite** buttons alongside **Edit Contact** (opening Android's native contact editor without creating duplicates), **Report Scam**, and **Block Number**.

---

## 🛠️ Tech Stack & System Requirements

- **IDE**: [Android Studio](https://developer.android.com/studio) (Ladybug / Meerkat or latest stable version recommended)
- **Language**: Kotlin
- **UI Architecture**: XML Views with `ViewBinding` enabled and programmatic Material You (`GradientDrawable` / `RippleDrawable`) styling
- **JDK Version**: Java 11 (`JavaVersion.VERSION_11`)
- **Android SDK Configuration**:
  - `minSdk = 31` (Android 12.0+)
  - `targetSdk = 37`
  - `compileSdk = 37`
- **Core Android APIs**:
  - `android.telecom.InCallService` & `TelecomManager`
  - `android.app.role.RoleManager` (`ROLE_DIALER`)
  - `androidx.core.app.NotificationCompat.CallStyle`
  - `android.telephony.SmsManager`
  - `android.media.MediaRecorder`, `MediaPlayer`, & `MediaMetadataRetriever`
  - `android.provider.ContactsContract` & `CallLog.Calls`

---

## 📂 Project Structure

```text
app/src/main/
├── AndroidManifest.xml                              # Permissions, ROLE_DIALER intents, InCallActivity (Theme.Scamguard.InCall), InCallService & Receiver
├── aidl/com/example/scamguard/asr/ICallAudioService.aidl
├── java/com/example/scamguard/
│   ├── ScamGuardApp.kt                              # Application entry point applying saved DayNight theme
│   ├── ThemeManager.kt                              # System/Light/Dark mode, edge-to-edge helpers & duration formatter
│   ├── ContactPhotoLoader.kt                        # Async Dispatchers.IO contact thumbnails (bounded 6 MB LruCache)
│   ├── CallLogGrouper.kt                            # Consecutive same-day call grouping, date sections & T9 matching
│   ├── RecentsAdapter.kt                            # Multi-view-type ListAdapter with inline expandable quick drawer
│   ├── DialerListAdapters.kt                        # Contacts, Favorites, Manage Favorites, Shield, History, T9 & Transcript adapters
│   ├── MainActivity.kt                              # 4-destination Sentinel Dialer UI, search, sheets, Hub & recording player
│   ├── InCallActivity.kt                            # Isolated lock-screen caller UI, threat glow, pulse rings & active glass dock
│   ├── ScamGuardInCallService.kt                    # Telecom InCallService, CallStyle Notifications, SMS, ASR & Recorder
│   ├── CallNotificationActionReceiver.kt            # BroadcastReceiver for background notification call actions
│   ├── ScamIntelligenceRepo.kt                      # Caller ID lookup, Spam DB, Favorites & Recordings storage
│   ├── ScamThreatAnalyzer.kt                        # Keyword/coercion risk scorer
│   ├── ui/
│   │   └── SwipeCallSliderView.kt                   # Pure-Kotlin center-thumb swipe Answer/Decline slider with haptics
│   └── asr/                                         # Offline Sherpa-ONNX CTC + TEN VAD + Whisper Base LID + Shizuku pipeline
└── res/
    ├── color/                                       # Material 3 DayNight selector state lists (chips, nav, toggles)
    ├── drawable/                                    # 39 uniform 24dp vector icons, radial call backgrounds, dock & rings
    ├── layout/                                      # activity_main, activity_in_call, item_*, sheet_* & dialog_* layouts
    ├── menu/bottom_nav_menu.xml                     # 4-destination navigation menu
    ├── values/                                      # attrs.xml, Light colors.xml, themes.xml & strings.xml
    └── values-night/                                # Dark OLED-slate colors.xml & themes.xml
```

---

## 🚀 Detailed Setup Guide for Teammates (Android Studio)

Follow these step-by-step instructions to set up, build, and run **ScamGuard AI** on your local machine:

### Prerequisites
1. Install the latest stable version of **[Android Studio](https://developer.android.com/studio)**.
2. A **physical Android smartphone** running **Android 12 (API 31)** or higher is strongly recommended for testing real cellular calls, ringtones, SMS replies, and audio routing (an Android 12+ emulator can also be used for UI testing).

### Step 1: Clone the Repository
Open your terminal (or Git Bash / PowerShell) and run:
```bash
git clone https://github.com/Sreeharicnair143/Scamguard.git
cd Scamguard
```

### Step 2: Open the Project in Android Studio
1. Launch **Android Studio**.
2. Click **Open** on the welcome screen (or go to **File > Open** if another project is already open).
3. Navigate to the cloned `Scamguard` folder, select it, and click **OK**.
4. Android Studio will automatically generate a local `local.properties` file pointing to your machine's Android SDK directory.

### Step 3: Verify SDK & JDK Configuration
1. **Install Android SDK 37**:
   - Go to **Tools > SDK Manager** (or **Settings > Languages & Frameworks > Android SDK**).
   - Under the **SDK Platforms** tab, ensure **Android SDK Platform 37** is checked and installed.
   - Under the **SDK Tools** tab, ensure **Android SDK Build-Tools** and **Android SDK Platform-Tools** are installed.
2. **Verify Gradle JDK 11+**:
   - Go to **File > Settings > Build, Execution, Deployment > Build Tools > Gradle** (or **Android Studio > Settings** on macOS).
   - Ensure **Gradle JDK** is set to **JDK 11** (or Android Studio's embedded JetBrains Runtime **jbr-17 / jbr-21**, which supports compiling target Java 11).

### Step 4: Sync Project with Gradle Files
1. Wait for Android Studio to complete the automatic Gradle sync shown in the bottom status bar.
2. If it does not start automatically, click the **"Sync Project with Gradle Files"** icon (elephant with an arrow) in the top-right toolbar.

> **💡 Windows Build Troubleshooting (File-Locking Fix):**
> If you are building on Windows and see a `FileNotFoundException (...The process cannot access the file because it is being used by another process)` error during compilation, verify that these two lines are present at the bottom of your root `gradle.properties` file:
> ```properties
> org.gradle.workers.max=1
> org.gradle.vfs.watch=false
> ```
> If a background daemon is still holding a lock, open the Android Studio **Terminal** (`Alt + F12`), run `./gradlew --stop`, and click **Run (`▶`)** again.

### Step 5: Connect Your Device & Run the App
1. **On a Physical Android Phone (Recommended)**:
   - Open **Settings > About phone** and tap **Build number** 7 times to unlock Developer Options.
   - Go to **Settings > System > Developer options** and enable **USB debugging** (or **Wireless debugging**).
   - Connect your phone to your PC via USB and tap **Allow** on the USB debugging prompt.
2. Select your connected phone (or virtual emulator) from the device dropdown menu in the top Android Studio toolbar.
3. Click the green **Run (`▶`)** button or press **`Shift + F10`**.

### Step 6: Set ScamGuard as the Default Phone App (`ROLE_DIALER`)
Because ScamGuard replaces the system phone dialer, Android requires it to hold the **Default Phone App** role in order to intercept incoming calls and display the custom in-call screen:
1. **Automatic Prompt**: When you open **ScamGuard** for the first time, it will automatically display the system prompt: *"Set Scamguard as your default phone app?"* — select **Scamguard** and tap **Set as default**.
2. **Grant Runtime Permissions**: Accept the prompts for **Phone**, **Contacts**, **Call Logs**, **SMS**, **Microphone**, and **Notifications**.
3. **Manual Fallback**: If you dismissed the prompt on first launch, either tap the **Enable** banner at the top of the app or configure it manually on your phone via:
   - **Settings > Apps > Default apps > Phone app > Scamguard**

---

## 📊 Verified Device Performance Benchmarks

Profiled on physical Android hardware using Android Studio Profiler, `adb shell dumpsys meminfo`, and `adb shell dumpsys batterystats`:

| Metric Category | Measured Value | Technical Notes |
| :--- | :--- | :--- |
| **Total Memory Footprint (PSS)** | **~121.1 MB** (`121,136 KB`) | Includes UI, active Telecom bindings, and synced contact list |
| **Java / Kotlin Heap** | **~15.2 MB** (`15,232 KB`) | **0 Memory Leaks / 0 Duplicates** verified via Heap Dump analyzer |
| **Native C/C++ Heap** | **~8.0 MB** (`8,052 KB`) | Clean native footprint with ample headroom for Edge AI models |
| **Graphics Buffers** | **~46.7 MB** (`46,752 KB`) | Hardware-accelerated dark UI cards, avatars, and vector drawables |
| **Idle CPU Utilization** | **0% – 1%** | Near-zero background processor load when idle |
| **Active Call / Sync CPU** | **5% – 15%** | Brief spikes during contact queries and audio route transitions |
| **Background Battery Drain** | **Negligible** (`107 ms` partial wakelock) | Releases wakelocks cleanly and enters deep sleep after call end |

---
*Happy Coding!*
