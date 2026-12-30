# Aran Android app (அரண்)

A self-contained Android app for **Aran**, the clean-room reimplementation of
the OpenUltron assistant experience. It embeds a pure-Java port of Aran's core
(no Python on the phone), serves the same HUD from `127.0.0.1` on the device,
and shows it in a full-screen WebView. Native Android TextToSpeech and
SpeechRecognizer are bridged into the HUD for voice output and voice input.

- Installable APK: [`dist/Aran-0.1.0-android.apk`](dist/Aran-0.1.0-android.apk)
- Package: `com.aran.assistant` · label: **Aran**
- Version: `0.1.0-android` (versionCode 1) · minSdk **26** (Android 8.0) · targetSdk 34
- Permissions: `INTERNET`, `RECORD_AUDIO` (runtime prompt for voice input)
- License: Apache-2.0 (see `../LICENSE` and `../NOTICE`); original OpenUltron
  v1.1.0 upload was used for reading only and never modified.

## Install

1. Copy `dist/Aran-0.1.0-android.apk` to the phone (or open it from this path
   with a file manager).
2. Tap it and allow **Install unknown apps** for the file manager/browser if
   prompted.
3. Open **Aran**. Grant the microphone permission if you want voice input.
4. Tap the **⚙** button next to the microphone button in the HUD and connect a
   model (see below). This is required for general conversation; instant
   commands work without it.

The APK is signed with a local self-signed key (`aran-release.keystore`,
alias `aran`). Keep that keystore to sign future updates; it is not a Play
Store publishing key.

## Connect an AI model

Open **⚙ Settings** inside the app:

| Field | What to enter |
|---|---|
| Cloud base URL | Any OpenAI-compatible `/v1` URL, e.g. `https://openrouter.ai/api/v1`, `https://api.openai.com/v1`, `https://api.groq.com/openai/v1` |
| Cloud model | The model id for that provider, e.g. `openai/gpt-4o-mini` or `llama-3.3-70b-versatile` |
| Cloud API key | Your key for that provider |
| Local base URL | A second OpenAI-compatible endpoint, e.g. Ollama on a PC: `http://192.168.1.10:11434/v1` |
| Local model | Model name served there, e.g. `qwen2.5:3b` |
| Local API key | Optional; only if your local server requires one |
| Call me | How Aran addresses you (default `boss`) |

Leave a URL or model empty to disable that provider. Provider order is
**cloud → local**; Aran falls back to local only if cloud fails before
streaming any text. To use Ollama on your Wi-Fi network, start it on the PC
with `OLLAMA_HOST=0.0.0.0` (and allow port 11434 in the PC firewall), then use
the PC's LAN IP in Local base URL. `http://` is allowed in this app because
local servers usually have no TLS; prefer `https://` for cloud providers.

Settings and keys are stored only in this app's private SharedPreferences
(backup disabled). Saving reloads the HUD with the new providers.

## What works in the app

- Streaming chat HUD with status orb, engine pill, memory/reminders/activity
  panels and approval cards (same assets as the desktop HUD).
- Tool use through an OpenAI-compatible model: calculator, current
  time/date, memory (remember / recall / forget), reminders, web search
  (DuckDuckGo HTML), weather (Open-Meteo, no key), reading/searching notes
  and writing notes with an explicit **approval gate**.
- Approval gate: risky writes are prepared but not executed until the user
  explicitly says yes/approves; approvals can also be approved/denied from the
  API/HUD cards.
- Instant, model-free commands: time, date, simple arithmetic, greetings,
  identity and help. These work with no network and no model configured.
- Secret redaction in tool results, action logs and memory prompts.
- Local persistence in SQLite (`aran.db`): memory facts, reminders, action
  log, pending approvals.
- Optional local OpenAI-compatible HTTP API on `127.0.0.1:8765` (falls back
  to another free port if 8765 is busy): `/health`, `/v1/info`, `/v1/models`,
  `/v1/reply`, `/v1/reply/stream`, `/v1/chat/completions`, `/v1/memory`,
  `/v1/reminders`, `/v1/notifications`, `/v1/actions`,
  `/v1/approvals/*`. It is bound to loopback only and only while the app
  process is alive; other devices cannot reach it.
- Voice output via Android `TextToSpeech` (prefers `en-IN`, falls back to
  en-GB/en-US; needs a TTS engine installed on the phone).
- Voice input via Android `SpeechRecognizer` (`en-IN`): push-to-talk button
  and a best-effort hands-free wake-word toggle ("Aran"/"Arun"/"அரண்").
  Speech recognition availability and offline support depend on the phone's
  speech service and downloaded offline language packs.

## Android limitations (read this)

- **No Python runtime.** The app is a Java port of the core; the Python
  project in the parent folder remains the reference implementation and
  desktop/CLI version.
- **No background daemon.** The HUD server runs only while the Aran activity
  is alive. Reminders are delivered in the HUD while the app is open; there
  are no system notifications/AlarmManager alerts after the app is closed or
  the process is killed.
- **Files are sandboxed** to the app's private directories (`filesDir`, its
  `notes/` folder, and the app-specific external files directory). The file
  tools cannot read arbitrary phone storage, and secret-like filenames
  (`.env`, keys, etc.) are refused even there.
- **Voice** requires a system speech recognizer and TTS engine. If no speech
  service is available, typing and text replies still work. The wake-word
  toggle is best-effort and restarts recognition in cycles; push-to-talk is
  more reliable. Auto-prompted microphone permission is asked at first launch
  and again when you first tap the mic if denied.
- **Model required for conversation.** Without a configured model (or with no
  internet/LAN access to it), only instant commands work; general questions
  show an offline message.
- **Settings security.** API keys live in app-private storage but are not
  hardware-encrypted; the app disables Android backup.
- **No Gradle/AndroidX.** Built with plain framework Java APIs so it compiles
  against the local SDK jars only.

## Build from source

Requirements on the build machine: JDK 17 (`javac`, `java`, `jar`,
`keytool`), Termux `aapt2`, `zip`, `python3`, optionally `node` for a JS
syntax check, and these local jars:

- `sdk/platform-tmp/android-35/android.jar` (Android SDK platform 35)
- `sdk/bt-tmp/android-15/lib/d8.jar` (Android build-tools D8)
- `sdk/bt-tmp/android-15/lib/apksigner.jar` (Android build-tools apksigner)
- `sdk/json.jar` (org.json, used only for JVM tests)

Run:

```bash
cd android
bash build.sh
```

The script syncs HUD assets from `../aran/static/`, runs the 140-check JVM core
test suite (`tests/CoreTest.java`), compiles resources and Java, dexes, signs
and verifies `dist/Aran-0.1.0-android.apk`.

Layout:

- `app/src/main/java/com/aran/assistant/core/` — portable Java core (Config,
  Safety, Store, MemStore, ToolBox, Engine, Brain, HttpServer)
- `app/src/main/java/com/aran/assistant/app/` — Android glue (MainActivity
  with the `@JavascriptInterface` `Bridge`, AndroidStore SQLite, AppConfig)
- `app/src/main/assets/` — HUD (`index.html`, `style.css`, `app.js`,
  `favicon.svg`), copied from `../aran/static/`
- `app/src/main/res/` — manifest resources, theme, generated launcher icons
- `tests/CoreTest.java` — plain-Java test harness (safety redaction,
  calculator, date parsing, memory/reminders/files, approval flow, brain tool
  loop, HTTP server guards/routes/OpenAI compatibility, real HTTP engine)
- `tools/make_icons.py` — pure-Python PNG launcher icon generator
