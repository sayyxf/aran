# Changelog

All notable changes to Aran are documented here. The format is based on
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project
follows [Semantic Versioning](https://semver.org/) loosely while in 0.x.

## [0.1.0] — 2026-12-30

First public release: clean-room reimplementation of the assistant experience
found in OpenUltron (Ultron) v1.1.0, in two runtimes.

### Added — Python reference app

- Pure standard-library backend (`aran/`): no third-party runtime dependencies,
  Python 3.11+.
- Local HTTP server (`ThreadingHTTPServer`) with browser-origin guards (Host,
  Origin, `Sec-Fetch-Site`, JSON-only POST, 1 MB body cap), strict security
  headers, flat static-asset allow-list and optional `ARAN_API_KEY` Bearer
  auth on `/v1/*`.
- OpenAI-compatible API: `/v1/chat/completions` (JSON + SSE),
  `/v1/reply`, `/v1/reply/stream` with `\x1e{json}` status frames
  (`effort`, `tool`, `approval`, `error`), `/v1/info`, `/v1/models`,
  `/health`, plus memory, reminders, notifications, actions and approvals
  endpoints.
- Brain with server-side guard prompt, history cleaning, tool loop (up to 8
  rounds), native `tool_calls` and text-embedded `<tool_call>` parsing,
  announce-only nudge, weather/search prefetch, offline fallback message.
- Cloud → local provider routing with fallback only before the first streamed
  token; streaming SSE client with tool-call fragment assembly.
- 13 cross-platform tools: `remember`, `forget`, `recall`, `set_reminder`,
  `list_reminders`, `cancel_reminder`, `get_weather`, `web_search`,
  `calculate`, `find_files`, `read_text_file`, `write_file`, `system_info`.
- Strict approval gate for side-effect tools with concise yes/no semantics
  and single-use approval ids.
- Secret redaction for tool output, memory prompts, action logs, errors and
  configured keys; untrusted-data wrapper for web/file/memory content.
- SQLite store (`~/.aran/aran.db`): memory, reminders, actions, approvals, kv.
- Vanilla HTML/CSS/JS neural-orb HUD (Canvas 2D, 10 states), streaming chat,
  approval cards, Activity and Memory tabs, voice via Web Speech API,
  best-effort wake word, orb demo, optional speech output.
- CLI: `python -m aran serve | ask | doctor | init`.
- 43 `unittest` cases.

### Added — Android app

- Standalone APK (`com.aran.assistant`, label **Aran**, `0.1.0-android`,
  minSdk 26, targetSdk 34, compileSdk 35, ~137 KB) built without Gradle or
  AndroidX.
- Pure-Java port of the core (`com.aran.assistant.core`): Config, Store
  interface, MemStore, Safety, ToolBox, Engine, Brain, HttpServer.
- `MainActivity` hosting the same HUD in a full-screen WebView from an
  in-app loopback HTTP server (prefers port 8765, otherwise ephemeral),
  started on a background thread.
- SQLite persistence via `AndroidStore`; settings in app-private
  SharedPreferences (`AppConfig`) with a native ⚙ settings dialog.
- Native `TextToSpeech` output and `SpeechRecognizer` input bridged into the
  HUD through a guarded `window.AranNative` object; runtime microphone
  permission; push-to-talk and best-effort wake word.
- No-Gradle build script (`android/build.sh`: asset sync, JVM tests, aapt2,
  javac, d8, packaging, apksigner) and pure-Python launcher icon generator.
- 140-check Java core test harness including a real-HTTP stub provider test.
- Signed release APK published as a GitHub Release asset.

### Added — documentation & project

- Reverse-engineering report and clean-room mapping
  ([`docs/REVERSE_ENGINEERING.md`](docs/REVERSE_ENGINEERING.md)).
- Architecture, API, security and testing documentation under `docs/`.
- Android install/settings/limitations guide.
- Apache-2.0 license and `NOTICE` with OpenJarvis/Open Ultron attribution.
- GitHub Actions CI for Python 3.11–3.14 and the Java core suite.

### Known limitations

- Raw outbound user messages are not redacted before reaching the model.
- Android reminders only fire while the app is open; no background service or
  system notifications.
- Android file tools are confined to app-private storage; voice depends on
  device speech services.
- No free hosted model gateway is bundled; users connect their own
  OpenAI-compatible endpoint/key or a local model.
- No desktop/PC automation, browser control, Gmail or bug-bounty tools.

[0.1.0]: https://github.com/sayyxf/aran/releases/tag/v0.1.0
