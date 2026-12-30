# Testing & verification

Aran has two automated test suites and a set of APK packaging checks. Both
suites are dependency-free:

- **Python:** `unittest` from the standard library, 43 test cases.
- **Java core:** a plain `main()` harness (`CoreTest.java`) with 140 assertions,
  runnable on any JDK 17 with `org.json` on the classpath.

```bash
# Python — 43 tests, no third-party packages
python -m unittest discover -s tests -v

# Java core + full APK build (runs the 140 checks first)
cd android && bash build.sh
```

Expected output ends with:

```text
Ran 43 tests in ...          OK
Ran 140 checks, OK
```

---

## 1. Python test suite (`tests/test_aran.py`)

43 `unittest` cases covering:

| Area | What is exercised |
|---|---|
| Safety / redaction | Key-format vectors (`sk-or-v1-…`, `nvapi-…`, `ghp_…`, PEM blocks, JWTs, Bearer, labelled passwords, OTPs, Luhn-valid cards), safe strings (`10:30 on 12 March 2026`, order numbers) left untouched, `wrap_untrusted` envelope. |
| Calculator | Basic arithmetic, precedence, rejected `eval`-style input, imports/attribute access, oversized exponents/lengths. |
| Time & reminders | `HH:MM`, `today`/`tomorrow HH:MM`, ISO dates, `in_minutes`, past-time rejection, due/notified once semantics. |
| Config | Defaults, env overrides, TOML + `keys.env` precedence, API key never exposed via `public_dict()`. |
| Instant commands | Time, date, arithmetic, greetings, identity, help answered with no engine call. |
| Tool gating | `remember` requires explicit ask and refuses secrets; `write_file` requires approval and stays inside notes; `read_text_file` / `find_files` path confinement and secret-name refusal. |
| Approvals | Strict yes/no regex (including "yes but change the subject" → not an approval), pending-per-conversation, cancel/deny, single-use ids. |
| Brain | Prompt-injection system role dropped, memory injected redacted, tool loop streams `\x1e` frames (effort/tool/approval), text-embedded `<tool_call>` parsing, announce-only nudge, offline fallback message, fallback to local only before first token, no-provider error. |
| HTTP server | `/`, `/health`, `/v1/info`, `/v1/models`, `/v1/reply`, `/v1/reply/stream`, `/v1/chat/completions` (JSON + SSE), memory/reminders/actions/notifications, approval approve/deny, static assets + traversal refusal, security headers, Host/Origin/Content-Type/`Sec-Fetch-Site` guards, body validation, API-key auth. |
| CLI | `init` and `doctor`. |

Run a single test:

```bash
python -m unittest tests.test_aran.BrainTests.test_approval_flow_and_non_yes_is_not_approval -v
```

---

## 2. Java core suite (`android/tests/CoreTest.java`)

A single-file harness compiled with `javac -source 8 -target 8` against
`org.json` and the portable core classes. Each `check(cond, name)` prints a
failure and increments the failure count; the process exits non-zero if any
check fails, otherwise prints `Ran 140 checks, OK`. Groups:

| Group | Coverage |
|---|---|
| `testSafety` | Secret redaction vectors, safe strings, untrusted wrapper. |
| `testCalculator` | Arithmetic, precedence, division by zero, rejected input, exponent/size limits. |
| `testTimeAndInstant` | Time/date parsing, past rejection, instant commands. |
| `testToolsAndApprovals` | Memory gating/secret refusal, reminders, file tools rooted in a temp workspace, secret-name refusal, `write_file` approval + approve/deny, path confinement. |
| `testBrain` | Guard prompt + redaction, tool loop with a fake engine, text-embedded tool calls, announce-only nudge, approval lifecycle (including "yes but …"), approval id reuse, offline fallback, provider fallback before first token, no-provider error. |
| `testRealHttpEngine` | A real `com.sun.net.httpserver` stub speaking OpenAI SSE: text deltas, tool-call fragment assembly, Bearer auth header, HTTP 400 error body surfaced (redacted), cloud → local fallback on pre-stream failure, no-provider error. |
| `testHttpServer` | Loopback server routes and guards: Host/Origin/Content-Type/`Sec-Fetch-Site`, body validation, static assets and traversal, `/health`, `/v1/info`, `/v1/models`, `/v1/reply`, `/v1/reply/stream` frames, `/v1/chat/completions` JSON + SSE, memory/reminder/actions/notification routes, approval HTTP flow. |

The JVM tests use `MemStore` (in-memory `Store`), not Android SQLite;
`AndroidStore` is compiled against `android.jar` during the APK build and is
covered by the manual checklist below.

Run manually (from `android/`, assuming the jars described in
[`../android/sdk/README.md`](../android/sdk/README.md) are present):

```bash
mkdir -p build/classes build/test-classes
javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -cp sdk/json.jar \
  -d build/classes $(find app/src/main/java/com/aran/assistant/core -name '*.java')
javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -cp sdk/json.jar:build/classes \
  -d build/test-classes tests/CoreTest.java
java -cp sdk/json.jar:build/classes:build/test-classes CoreTest
```

---

## 3. APK packaging checks

`android/build.sh` signs and verifies the APK; the following properties were
also checked directly on the released artifact:

| Check | Result |
|---|---|
| `apksigner verify` (min-sdk 21 view) | v1 + v2 + v3 verified |
| `apksigner verify` (default / min-sdk 26 view) | v2 + v3 verified (v1 JAR signatures are not required from API 26; the v1 files are still present) |
| Certificate | `CN=Aran, OU=Personal, O=Aran, L=Chennai, C=IN`; SHA-256 `af9e7a40af6e7842a2f91f4d82c6a053d295eb3627f82f8eaeed3e4e27f675c6` |
| `aapt2 dump badging` | `com.aran.assistant`, versionName `0.1.0-android`, versionCode 1, minSdk 26, targetSdk 34, compileSdk 35, label `Aran`, launchable `com.aran.assistant.app.MainActivity`, permissions INTERNET + RECORD_AUDIO |
| `resources.arsc` | stored (method 0), 4-byte aligned (required for targetSdk ≥ 30) |
| Launcher icons | stored, 4-byte aligned |
| `classes.dex` | present, valid `dex\n038` (min-api 26) |
| HUD assets | byte-identical to `aran/static/{index.html,style.css,app.js,favicon.svg}` (`app.js` passes `node --check`) |
| APK entry count | 15 entries (manifest, resources, 5 icons, dex, 4 assets, signature files) |

The current APK is `android/dist/Aran-0.1.0-android.apk` (140,337 bytes). Its
SHA-256 is printed by `bash build.sh` at the end of each build and is listed in
the top-level `README.md` and in the GitHub release notes. Rebuilding with the
same key and inputs should reproduce the same size and structure; the hash can
change if the signing timestamp (v1/v2 signer attributes) or inputs change.

Keystore: `android/aran-release.keystore` (alias `aran`), password in
`android/.keystore-pass`. **Both are gitignored and must stay private.** Back
them up: future APK updates must be signed with the same key to install over
an existing app without uninstalling (and losing app data).

---

## 4. Manual device checklist (not automated here)

The build and tests ran in a Linux/Android-app-sandbox environment with no
emulator or attached device, so UI/runtime behavior on a real phone is **not**
automated. Suggested checklist after installing the APK:

1. **Launch:** tap the Aran icon → the orb HUD loads (no blank screen, no crash).
2. **Offline commands:** type "what is the time?", "25*4", "help" with no
   model configured → instant answers, no network needed.
3. **Settings:** tap ⚙ → enter a cloud (or local Ollama) URL, model and key →
   Save → HUD reloads and the engine pill shows the configured model.
4. **Chat:** send "hi" → reply streams. Turn airplane mode on and try a
   general question → friendly offline message, no crash.
5. **Tools:** "what's the weather in Chennai?" → weather card/tool chip;
   "what is 144/12?" → calculator result.
6. **Memory:** "remember my favourite colour is blue" → Memory tab shows it;
   delete it in the tab → gone after restart.
7. **Reminders:** "remind me in 2 minutes to stretch" → while the app stays
   open, a due reminder appears/spoken after ~2 min; after closing the app, no
   notification (expected — foreground only).
8. **Approval:** "write a note called test.md saying hello" → approval card,
   nothing written yet; tap Cancel → no file; repeat and Approve → success
   result and the note is saved in app storage.
9. **Permissions:** deny microphone at first launch → typed chat still works;
   tap the mic → permission prompt appears; granting makes push-to-talk work.
10. **Voice:** tap the mic and speak (needs a speech recognizer + TTS engine
    installed) → transcript appears, reply is spoken when voice output is on.
    Toggle the wake-word option and say "Aran" — best effort; if the phone's
    recognizer is weak, use push-to-talk.
11. **Rotation/background:** rotate the phone (state survives), press Home and
    return (server still on the same port), swipe the app away (process exits
    cleanly, no crash on relaunch).
12. **Persistence:** kill and reopen the app → memory, reminders, action log
    and settings are still present.

Files are app-private on Android. To inspect them from a dev machine:

```bash
adb shell run-as com.aran.assistant ls -R files
adb shell run-as com.aran.assistant sqlite3 databases/aran.db '.tables'
```

(Debug builds only; the release APK is not debuggable, so `run-as` will not
work on it — that is expected.)

---

## 5. Continuous integration

`.github/workflows/ci.yml` runs on every push and pull request:

- **Python matrix** (3.11, 3.12, 3.13, 3.14): `python -m unittest discover -s tests -v`.
- **Java core** (JDK 17): downloads `org.json` from Maven Central, compiles the
  portable core and `CoreTest`, and runs the 140 checks.

The full Android SDK build (aapt2/d8/apksigner + SDK platform/build-tools
downloads) is not run in CI to keep it dependency-light; run
`bash android/build.sh` locally or in a dedicated build job with
`ANDROID_HOME` set.

---

## 6. What is *not* verified by automated tests here

- Real-device Android UI, WebView behavior, `TextToSpeech` and
  `SpeechRecognizer` (no emulator/device available during development).
- `AndroidStore` against a real SQLite database (the JVM tests use `MemStore`;
  `AndroidStore` is only compiled).
- Live provider behavior (OpenAI/OpenRouter/Groq/Ollama). The engine tests use
  a local stub server that speaks the same SSE protocol; real provider quirks
  (rate limits, model-specific tool-call formats) may vary.
- Live Open-Meteo / DuckDuckGo responses (their HTML/JSON shape can change).
- Reproducible-build byte equality (signing timestamps can differ), though the
  structure and size are deterministic.
