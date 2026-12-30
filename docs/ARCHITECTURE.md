# Architecture

Aran has two runtimes that share the same product design, prompt strategy,
tool names, approval semantics, event protocol and HUD assets:

1. **Python** (`aran/`) — the reference implementation: standard library only,
   local HTTP server, browser HUD, CLI.
2. **Android** (`android/`) — a standalone APK with a pure-Java port of the
   core, the same HUD in a WebView, SQLite persistence and native
   TextToSpeech/SpeechRecognizer bridges.

Neither runtime requires a frontend build step, a Python dependency install, or
Gradle/AndroidX.

---

## 1. Design principles

- **Local-first:** the HTTP server binds loopback by default; all data
  (memory, reminders, action log, approvals, notes) stays on the device.
- **No telemetry:** nothing is sent anywhere except the user-configured model
  provider and the explicit tool endpoints (Open-Meteo, DuckDuckGo).
- **Model-agnostic:** any OpenAI-compatible chat completions endpoint works;
  providers are tried in order **cloud → local** and fallback happens only if
  the first provider fails before streaming any token.
- **Small trusted core:** Python uses only the standard library; Android uses
  only Android framework APIs and the framework's built-in `org.json`.
- **Safety in depth:** tool gating, path confinement, sensitive-file denylist,
  permission checks, untrusted-data wrappers, secret redaction, explicit
  approval for side effects, strict CSP and browser-origin guards.
- **Clean-room:** no code copied from OpenUltron/OpenJarvis; see
  [`REVERSE_ENGINEERING.md`](REVERSE_ENGINEERING.md) and `NOTICE`.

---

## 2. High-level flow

```mermaid
sequenceDiagram
    autonumber
    participant UI as HUD / API client
    participant HTTP as Local HTTP server
    participant Brain
    participant ToolBox
    participant Store as SQLite
    participant Engine as Engine router
    participant Model as OpenAI-compatible model

    UI->>HTTP: POST /v1/reply/stream {messages, events:true}
    HTTP->>HTTP: Host/Origin/Content-Type/Sec-Fetch-Site guards
    HTTP->>Brain: replyEvents(conversationId, messages, sink)
    Brain->>Store: pending approval for conversation?
    alt pending approval and last message is strict yes/no
        Brain->>ToolBox: approve() or deny()
        Brain->>Store: resolve + log action
        Brain-->>UI: result text (no model call)
    else normal turn
        Brain->>ToolBox: instant command? (time/date/calc/greeting/help)
        opt instant match
            Brain-->>UI: instant answer (no model call)
        end
        Brain->>Store: memory facts (redacted) for guard prompt
        Brain->>UI: effort frame easy
        opt live question (weather / current events)
            Brain->>ToolBox: prefetch weather or web search
            ToolBox->>Store: log action
            Brain->>UI: effort frame normal
        end
        loop up to max_tool_rounds (8)
            Brain->>Engine: streamChat(conversation, tool schemas)
            Engine->>Model: POST /chat/completions stream:true
            Model-->>Engine: SSE text/tool_calls deltas
            Engine-->>Brain: text deltas + assembled message
            Brain-->>UI: text chunks (streamed, markup hidden)
            alt tool_calls present
                Brain->>UI: effort frame + tool start frame
                Brain->>ToolBox: execute(name, args, lastUserText)
                ToolBox-->>Brain: result (redacted/wrapped) or approval request
                Brain->>Store: log action (+ create pending approval)
                Brain->>UI: tool end frame (+ approval frame + description)
                Brain->>Model: append assistant tool_calls + tool result
            else plain answer
                Brain-->>UI: done
            end
        end
    end
```

If the model announces a tool action without calling one ("Let me check
that…"), the brain nudges it once by appending a user instruction to actually
use tools. If all rounds are exhausted, it makes one final tool-free completion.

---

## 3. Python implementation

### 3.1 Modules

| Module | Responsibility |
|---|---|
| `aran/__main__.py` | `python -m aran` entry point |
| `aran/cli.py` | `serve`, `ask`, `doctor`, `init` subcommands |
| `aran/config.py` | Defaults, TOML parsing, environment overrides, `keys.env` loading, path helpers, loopback/bind safety |
| `aran/store.py` | SQLite schema and thread-safe data access |
| `aran/safety.py` | Secret redaction (`redact`) and untrusted-data wrapper (`wrap_untrusted`) |
| `aran/tools.py` | Instant command handlers, 13 tool JSON schemas, gating rules, tool execution and approval-side effects |
| `aran/engine.py` | `OpenAICompatEngine` HTTP client (streaming SSE + non-streaming) and cloud→local router |
| `aran/brain.py` | Guard prompt, history cleaning, approval state machine, tool-call loop, text tool-call parsing, prefetch, announce nudge, event frames |
| `aran/server.py` | `ThreadingHTTPServer`, request guards, security headers, static asset serving, chunked streaming, `/v1/*` routes |
| `aran/static/` | HUD: `index.html`, `style.css`, `app.js`, `favicon.svg` |

### 3.2 Server & request lifecycle

- `AranHTTPServer` subclasses `ThreadingHTTPServer`. `AranHandler` implements
  `GET`, `HEAD`, `POST`, `DELETE`, `OPTIONS`; body parsing is capped at 1 MB
  and only JSON objects are accepted for JSON endpoints.
- Guards run before dispatching:
  - `Host` must be a loopback host (`localhost`, `127.0.0.1`, `::1`) or the
    configured bind host; the actual listening port is also validated for
    `Origin`.
  - `Origin`, when present, must be `http://localhost:<port>` or
    `http://127.0.0.1:<port>` (or the configured host on the actual port).
  - `POST`/`DELETE` with `Sec-Fetch-Site: cross-site` is rejected (403).
  - `POST` requires `Content-Type: application/json` (415).
  - `/v1/*` requires `Authorization: Bearer <ARAN_API_KEY>` only when an API
    key is configured. The bundled HUD does not attach the key.
  - Non-loopback binding is refused at startup unless `ARAN_API_KEY` is set.
- Response headers include `X-Content-Type-Options: nosniff`,
  `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`,
  `Permissions-Policy`, `Cross-Origin-Resource-Policy: same-origin` and a
  strict CSP. There is no `Access-Control-Allow-Origin` header.
- Static serving only allows flat allow-listed filenames in `aran/static/`
  (no slashes, no dotfiles, no path traversal).
- Streaming endpoints use HTTP/1.1 chunked transfer encoding. `/v1/reply/stream`
  interleaves plain text with `\x1e{json}\n` frames when `events: true`.
  `/v1/chat/completions` emits standard OpenAI SSE (`data: {...}\n\n`,
  `data: [DONE]\n\n`) with text only.

### 3.3 Brain and engine

- `clean_history` keeps only `user`/`assistant` roles, discards client system
  messages, converts content to text and caps history at the last 24 messages.
- Guard prompt is built **server-side every turn**, including current local
  time, `call_me`, and remembered facts redacted through `secret_values()`.
- Pending approvals are scoped by `conversation_id` (API clients may pass
  `user` as a fallback; default `hud`). A strict yes/no resolves the pending
  action without calling the model; anything else discards the pending
  approval and processes the message as a fresh turn.
- `OpenAICompatEngine.streamChat` parses SSE lines, collects content deltas
  and tool-call fragments keyed by `index`, assembles complete tool calls and
  returns a message object. Errors include the provider name and HTTP status;
  error bodies are passed through `redact()`.
- `EngineRouter` tries providers in order. Once any text delta has been sent
  to the caller, an error is not retried on the next provider (avoids mixed
  partial answers). `chat()` (non-streaming) always falls through to the next
  provider on failure.

### 3.4 SQLite schema

Both runtimes use the same logical schema (`aran.db`):

```sql
CREATE TABLE IF NOT EXISTS memory (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    fact TEXT UNIQUE NOT NULL,
    ts REAL NOT NULL
);
CREATE TABLE IF NOT EXISTS reminders (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    due REAL NOT NULL,
    text TEXT NOT NULL,
    done INTEGER NOT NULL DEFAULT 0,
    notified INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS actions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    ts REAL NOT NULL,
    channel TEXT NOT NULL,
    tool TEXT NOT NULL,
    args TEXT NOT NULL,
    result TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS approvals (
    id TEXT PRIMARY KEY,
    conversation_id TEXT NOT NULL,
    created REAL NOT NULL,
    action TEXT NOT NULL,
    args TEXT NOT NULL,
    description TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'pending'
);
CREATE TABLE IF NOT EXISTS kv (
    k TEXT PRIMARY KEY,
    v TEXT NOT NULL
);
```

- `memory` is trimmed to the newest 200 facts (40 fed into the guard prompt).
- `actions` trims to the newest 5000 rows; args/results are truncated.
- `approvals.status` is one of `pending`, `approved`, `denied`, `discarded`.
- `due_reminders` selects open, un-notified reminders whose `due <= now` and
  marks them notified/done in the same transaction so they fire once.

---

## 4. Android implementation

### 4.1 Source layout

```text
com.aran.assistant.core/
├── Config.java       # providers, limits, paths, secret values
├── Store.java        # persistence interface + row types
├── MemStore.java     # in-memory Store for JVM tests only
├── Safety.java       # redaction + untrusted wrapper (Java port)
├── ToolBox.java      # 13 tools + instant commands (Java port)
├── Engine.java       # OpenAICompatEngine + EngineRouter (HttpURLConnection)
├── Brain.java        # conversation brain, tool loop, approvals, frames
└── HttpServer.java   # loopback HTTP/1.1 server for HUD + /v1 API

com.aran.assistant.app/
├── MainActivity.java # WebView, lifecycle, native TTS/STT, settings dialog
├── AndroidStore.java # SQLiteOpenHelper implementation of Store
└── AppConfig.java    # SharedPreferences <-> Config mapping
```

### 4.2 App startup and server lifecycle

1. `MainActivity.onCreate` loads `Config` from SharedPreferences (`AppConfig.load`),
   creates `AndroidStore`, and builds `EngineRouter`, `ToolBox` and `Brain`.
2. A `FrameLayout` holds a full-screen `WebView` with JavaScript enabled,
   DOM storage enabled, file/content access disabled and the `AranNative`
   JavaScript interface added.
3. `HttpServer` is started on a **background thread** (`aran-http-start`) to
   avoid main-thread network restrictions. It tries `127.0.0.1:8765`; if that
   port is busy, it binds an ephemeral loopback port. Once bound, the URL is
   posted to the main thread and loaded in the WebView.
4. The HUD's relative `fetch('/v1/...')` calls hit the in-app loopback server.
   Static requests map `/`, `/index.html` to `assets/index.html`, and
   `/static/<name>` to flat asset names (`app.js`, `style.css`, etc.).
5. `onDestroy` sets a `destroyed` flag, dismisses the settings dialog, cancels
   callbacks, finishes any active speech session, shuts down TTS, removes the
   JavaScript interface, destroys the WebView, stops the HTTP server and closes
   the database helper.

`HttpServer` handles one request per connection and always sends
`Connection: close`. Request bodies are capped at 1 MB; `/v1/reply/stream` is
chunked plain text with optional `\x1e` JSON frames; `/v1/chat/completions`
supports JSON and SSE streaming. The guard logic mirrors the Python server:
loopback `Host`, matching `Origin` port, rejection of `Sec-Fetch-Site:
cross-site`, JSON content type for POST, strict CSP/security headers and flat
asset allow-listing. Android has no Bearer-token auth layer on its loopback
server (see [`SECURITY.md`](SECURITY.md)).

### 4.3 Storage and settings

- `AndroidStore` implements the SQLite schema above using `SQLiteOpenHelper`
  (`aran.db`, version 1). All methods are `synchronized`; it backs memory,
  reminders, actions, approvals and a `kv` table.
- `AppConfig` stores provider and assistant settings in the app-private
  SharedPreferences file `aran_settings`: `cloud_url`, `cloud_model`,
  `cloud_key`, `local_url`, `local_model`, `local_key`, `call_me`, plus a
  `first_run` flag. `refreshEnabled()` recomputes each provider's `enabled`
  flag from the URL/model fields before `providers()` is called, so a
  previously disabled provider can be re-enabled from the settings dialog.
- Defaults match the Python app: cloud `http://127.0.0.1:20128/v1` /
  `aran-free`; local `http://127.0.0.1:11434/v1` / `qwen3.5:2b`; empty keys;
  `call_me = boss`.
- Android file tools are rooted at the app-specific external files directory
  (falling back to `filesDir`); notes live in `filesDir/notes`. No storage
  permission is requested, and arbitrary phone storage is inaccessible.
- Saving the settings dialog calls `AppConfig.save`, rebuilds the engine,
  toolbox and brain, and reloads the WebView. The HTTP server keeps running
  on the same origin, so port and localStorage stay stable.

### 4.4 HUD and native voice bridge

The HUD assets are copied verbatim from `aran/static/` into
`android/app/src/main/assets/` by `build.sh`. `app.js` checks for the bridge:

```js
const NATIVE = !!(window.AranNative && typeof window.AranNative.speak === 'function');
```

When present:

- **Settings button:** a `⚙` icon button is inserted next to the mic button and
  calls `AranNative.openSettings()`.
- **Text-to-speech:** `speak(text, onDone)` calls `AranNative.speak(...)`
  instead of `speechSynthesis.speak`. The Java side uses `TextToSpeech`
  (prefers `en-IN`, falls back to `en-GB`/`en-US`, rate 1.05, pitch 0.92).
  `UtteranceProgressListener.onDone/onError` invoke
  `window.__aranNativeSpeechDone()` via `evaluateJavascript`. The JS side keeps
  a fallback timeout (`min(90 s, 3.5 s + 95 ms/char)`) so a missing engine
  cannot wedge the HUD.
- **Speech recognition:** `SpeechRecognitionCtor` is replaced by a small
  `NativeSpeechRecognition` shim implementing the subset of the Web Speech API
  the HUD uses (`start/stop/abort`, `onstart/onresult/onerror/onend`,
  `continuous`, `interimResults`, `lang`). Each instance gets an id and calls
  `AranNative.startListening(id, continuous)`.
- **Java recognizer:** `MainActivity` checks/requests `RECORD_AUDIO` at runtime,
  creates a `SpeechRecognizer` on the main thread, starts
  `ACTION_RECOGNIZE_SPEECH` with `LANGUAGE_MODEL_FREE_FORM`, `en-IN`,
  partial results and max 1 result. Callbacks are dispatched back with:

  ```js
  window.__aranNativeDispatch({ "id": "rec1", "type": "partial|result|error|end",
                                "transcript": "…", "error": "not-allowed|no-speech|…" })
  ```

  Push-to-talk calls `stopListening` and waits for a final result (2.5 s
  fallback before finishing); the continuous wake-word mode is cancelled and
  restarted in cycles by the HUD. Persistent recognizer errors (client, busy,
  audio, permissions, network) are delayed 1.8 s before `end` to slow restart
  loops. A 20 s safety timer ends any session that never completes.
- Voice input and output are only active when the user enables them in the
  HUD; microphone permission is requested at first launch and again on demand
  if previously denied.

### 4.5 Packaging (no Gradle)

`android/build.sh` performs:

1. Asset sync + `node --check` (if Node is available) + icon generation.
2. JVM core tests (`javac` + `java CoreTest` with `sdk/json.jar`).
3. `aapt2 compile` / `aapt2 link` against `android.jar` (platform 35,
   minSdk 26, targetSdk 34), generating `R.java` and a base APK with assets.
4. `javac -source 8 -target 8 -cp android.jar`, `jar`, `d8 --release --min-api 26`
   with `--lib android.jar`.
5. Copy base APK, add `classes.dex` via `zip`, sign with `apksigner`
   (v1+v2+v3), verify and print `aapt2 dump badging` + SHA-256.

`resources.arsc` stays stored (method 0) and 4-byte aligned as required for
targetSdk 30+; `META-INF` signature files and `classes.dex` are valid for
minSdk 26+.

---

## 5. Tool and safety model (both runtimes)

- **Gating before action:** tools such as `remember`, `set_reminder` and
  `write_file` only act when the last user message matches an intent pattern
  (e.g. "remember", "remind", "write/save/note"). Otherwise they return a
  refusal string explaining that the user did not ask for that action.
- **Approval:** `write_file` validates the target path inside the notes folder
  and returns an approval payload instead of writing. `Brain.runTool` stores a
  pending approval and returns "Prepared but NOT done yet" to the model; the
  turn stops and the HUD shows the approval card. `approve` re-validates the
  target and writes, then resolves the approval and logs the action.
- **Path confinement:** `read_text_file` and `find_files` resolve paths and
  reject anything outside the allowed root; `write_file` only allows basenames
  in the notes folder. Secret-like names (`.env`, `keys.env`, `id_rsa*`,
  `*.pem`, `*.key`, `credentials`, `secret`, `token`, `aran.db`, `config.toml`,
  etc.) are refused or skipped.
- **Outbound HTTP tools:** weather and search allow only HTTPS hosts on a
  fixed allowlist and re-check redirects against it; response size is capped
  (300 KB for search); results are wrapped as untrusted data.
- **Calculator:** no `eval`/`exec`; Python parses with `ast` and walks a small
  node allowlist; Java uses a recursive-descent expression parser. Both limit
  expression length, exponent size and disallow huge results.
- **Redaction:** applied to tool results, memory fed to the prompt, action log
  args/results, engine error bodies and secrets returned by `secret_values()`
  (configured API keys and secret-looking environment values). Not applied to
  the user's outbound message (documented gap).

---

## 6. Extending Aran

To add a tool consistently:

1. Add the schema and implementation in `aran/tools.py` (instant/prefetch
   heuristics if needed) and register its name in the dispatch logic.
2. Port schema + implementation to `android/app/src/main/java/com/aran/assistant/core/ToolBox.java`.
3. If the tool has side effects, return the approval payload
   (`confirm`, `action`, `args`) and implement the approved side in
   `approve()`; never mutate before approval.
4. If it can return untrusted text, wrap it with `Safety.wrapUntrusted` and
   redaction happens automatically.
5. Add Python tests in `tests/test_aran.py` and Java checks in
   `android/tests/CoreTest.java`, then run `python -m unittest discover -s tests`
   and `bash android/build.sh`.

Other extension points:

- **Providers:** adjust defaults in `aran/config.py` and `android/.../Config.java`
  (or configure at runtime); the engine router automatically tries
  `config.providers()`.
- **HUD:** edit only `aran/static/*`; Android assets are synced by
  `android/build.sh`. Keep scripts external (`script-src 'self'`) and use
  `textContent` for model output.
- **Persistence:** both `Store` implementations expose the same interface;
  schema changes require updating Python `store.py`, Android `AndroidStore`
  and incrementing its database version with an upgrade path.
