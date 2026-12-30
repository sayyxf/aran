# HTTP API reference

Aran exposes a small local HTTP API for the HUD and for programmatic clients.
The Python server listens on `127.0.0.1:8765` by default; the Android app runs
the same API on `127.0.0.1:8765` (or an ephemeral loopback port if 8765 is
busy) while the activity is alive.

- Base URL: `http://127.0.0.1:8765`
- Request/response bodies are UTF-8 JSON unless noted.
- Errors use `{"error": {"message": "...", "type": "aran_error"}}` with an
  appropriate HTTP status (`400`, `401`, `403`, `404`, `405`, `413`, `415`,
  `500`).

---

## 1. Security guards

Every request is checked before routing:

| Check | Rule |
|---|---|
| `Host` | Must be a loopback host (`localhost`, `127.0.0.1`, `::1`, `[::1]`) or the configured bind host, with the actual listening port if one is given. |
| `Origin` (if sent) | Must be `http://localhost:<port>`, `http://127.0.0.1:<port>` (or the configured host) on the **actual** server port. |
| `Sec-Fetch-Site` | `POST`/`DELETE` with `cross-site` is rejected (`403`). |
| `Content-Type` | `POST` must be `application/json` (`415` otherwise). Empty JSON body is accepted as `{}`; non-object JSON is rejected (`400`). |
| Body size | Capped at 1 MB (`413`). |
| `/v1/*` auth | Python only, and only when `ARAN_API_KEY` is set: requires `Authorization: Bearer <key>` (`401` otherwise). Android has no token layer. |
| CORS | **No** `Access-Control-Allow-Origin` header is ever sent. `OPTIONS` returns `204` with `Allow: GET, HEAD, POST, DELETE`. |

Response headers on every route: `Content-Type`, `Content-Length` (or chunked
transfer), `Cache-Control: no-store` for API/HTML, `X-Content-Type-Options:
nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`,
`Permissions-Policy: camera=(), microphone=(self), geolocation=()`,
`Cross-Origin-Resource-Policy: same-origin`, and a `Content-Security-Policy`:

```text
default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline';
img-src 'self' data:; connect-src 'self'; media-src 'self' blob:;
frame-ancestors 'none'; base-uri 'none'; form-action 'self'
```

Scripts have no `'unsafe-inline'` and no `'unsafe-eval'`; `'unsafe-inline'` is
allowed for styles only (the HUD sets element styles from JS), and
`media-src blob:` exists for audio playback.

`POST`/`PUT` with a body larger than 1 MB, or a malformed `Content-Length`, is
rejected before reading.

---

## 2. HUD & static

| Method | Path | Notes |
|---|---|---|
| `GET`/`HEAD` | `/` or `/index.html` | HUD HTML (`aran/static/index.html`). |
| `GET`/`HEAD` | `/static/<name>` | Flat allow-listed assets: `index.html`, `style.css`, `app.js`, `favicon.svg`. No slashes, no dotfiles, no traversal (`404` otherwise). |
| `GET`/`HEAD` | `/favicon.ico` | Serves `favicon.svg` as `image/svg+xml` (Python) or 404 if missing. |
| `GET` | `/health` | Liveness, see below. |

### `GET /health`

```json
{
  "status": "ok",
  "name": "Aran",
  "version": "0.1.0",
  "uptime_seconds": 12.4
}
```

---

## 3. Chat endpoints

All three accept the same request body:

```json
{
  "messages": [
    {"role": "user", "content": "what is the time?"}
  ],
  "conversation_id": "optional-id"
}
```

- `messages` must be a non-empty list. Only the last 80 are considered at the
  edge; the brain keeps the last 24 `user`/`assistant` messages after dropping
  client `system` messages and non-text content.
- `conversation_id` may be omitted; `user` is accepted as a fallback; default
  `hud`. It scopes pending approvals.
- Client-supplied `system` messages are **discarded**. The guard prompt is
  built server-side on every turn.
- Tool results are never accepted from the client.

### 3.1 `POST /v1/reply` — non-streaming

Response `200`:

```json
{"text": "It is 14:05 on Saturday, 30 December 2026.", "approval_pending": false, "conversation_id": "hud"}
```

`approval_pending` is `true` when the turn ended by preparing an action that
needs approval.

### 3.2 `POST /v1/reply/stream` — chunked text + optional frames

`Content-Type: text/plain; charset=utf-8`, HTTP/1.1 chunked transfer. Plain
text deltas are written as they are produced. If the request includes
`"events": true`, JSON status frames are interleaved as:

```text
\x1e{"type":"effort","level":"easy","round":0}\n
It is 14:05 ...
\x1e{"type":"effort","level":"normal","round":1}\n
\x1e{"type":"tool","name":"get_weather","phase":"start"}\n
\x1e{"type":"tool","name":"get_weather","phase":"end"}\n
\x1e{"type":"approval","id":"ab12...","action":"write_file","description":"Write note.md ..."}\n
```

- Frames start with the ASCII record separator `\x1e` and end with `\n`; a
  client splits on `\x1e` and parses each JSON object, treating the rest as
  text. Text is never emitted inside a frame line.
- If an unexpected server error occurs mid-stream: with `events: true` a final
  `\x1e{"type":"error"}\n` frame is written, then the fallback text
  ` Sorry, something went wrong there.`

Frame types:

| `type` | Fields | Meaning |
|---|---|---|
| `effort` | `level`: `easy`/`normal`/`hard`, `round` | Current effort tier and tool-loop round. |
| `tool` | `name`, `phase`: `start`/`end` | A tool call started or finished. |
| `approval` | `id`, `action`, `description` | A side effect is prepared and waiting for approval. The turn stops after this frame. |
| `error` | — | Stream ended because of a server-side failure. |

### 3.3 `POST /v1/chat/completions` — OpenAI-compatible

Request fields: `messages` (required), `model` (optional; default is the first
configured model or `"aran"`), `stream` (default `false`),
`conversation_id`/`user` (optional). Other OpenAI fields are accepted and
ignored.

Non-streaming response:

```json
{
  "id": "chatcmpl-3f7c2a1b9d8e4f6a0b1c2d3e",
  "object": "chat.completion",
  "created": 1798620300,
  "model": "aran-free",
  "choices": [
    {"index": 0, "message": {"role": "assistant", "content": "Hello!"}, "finish_reason": "stop"}
  ],
  "usage": {"prompt_tokens": 0, "completion_tokens": 1, "total_tokens": 1}
}
```

`usage` is approximate (word count); Aran does not receive real token counts
from the upstream provider.

Streaming (`"stream": true`): `Content-Type: text/event-stream; charset=utf-8`
with `data: {chunk}\n\n` lines. Each chunk is a `chat.completion.chunk` with
`choices[0].delta.content`; the final chunk has `delta: {}` and
`finish_reason: "stop"`, followed by `data: [DONE]\n\n`. Only text is sent
(tool status frames are not included). A mid-stream failure emits
`data: {"error": {"message": "Internal server error", "type": "aran_error"}}\n\n`
then `data: [DONE]\n\n`.

---

## 4. Memory, reminders, actions, approvals

| Method | Path | Request / response |
|---|---|---|
| `GET` | `/v1/memory` | `{"facts": [{"id": 1, "fact": "...", "ts": 1798620300.0}]}` |
| `DELETE` | `/v1/memory/<id>` | `{"deleted": true}` (idempotent; `false` if nothing matched). |
| `GET` | `/v1/reminders` | `{"reminders": [{"id": 1, "due": 1798623900.0, "when": "2026-12-30 14:15", "text": "..."}]}` — open, un-notified reminders. |
| `GET` | `/v1/notifications` | `{"reminders": [{"id": 1, "text": "...", "when": "2026-12-30 14:15"}]}` — due reminders; each is marked notified/done once so it fires only once. |
| `GET` | `/v1/actions?limit=n` | `{"actions": [{"id": 1, "ts": ..., "channel": "hud", "tool": "calculate", "args": "...", "result": "..."}]}`. Default 100, capped at 500. Non-integer `limit` → `400`. |
| `GET` | `/v1/approvals/pending` | `{"approvals": [{"id": "...", "conversation_id": "hud", "action": "write_file", "description": "...", "created": 1798620300.0}]}` |
| `POST` | `/v1/approvals/<id>/approve` | Body `{}`. `200` `{"ok": true, "status": "approved", "result": "..."}`; unknown id → `404`. |
| `POST` | `/v1/approvals/<id>/deny` | Body `{}`. `200` `{"ok": true, "status": "denied", "result": "Okay, cancelled."}`; unknown id → `404`. |

Approval ids are single-use: after approve/deny (or the brain discarding a
pending approval when the user replies with something other than a strict
yes/no), resolving the same id again returns `404`. Approving `write_file`
re-validates that the target is a safe note filename inside the notes folder.

---

## 5. Info & models

### `GET /v1/info`

```json
{
  "name": "Aran",
  "version": "0.1.0",
  "wake_word": "aran",
  "call_me": "boss",
  "model": "aran-free",
  "models": ["aran-free", "qwen3.5:2b"],
  "providers": [{"name": "cloud", "model": "aran-free", "enabled": true}, {"name": "local", "model": "qwen3.5:2b", "enabled": true}],
  "features": ["streaming", "tools", "memory", "reminders", "approvals", "openai_compatible_api", "voice_ui"],
  "pending_approvals": 0,
  "telemetry": false
}
```

API keys are never returned.

### `GET /v1/models`

```json
{
  "object": "list",
  "data": [{"id": "aran-free", "object": "model", "created": 0, "owned_by": "aran"}]
}
```

---

## 6. Examples

```bash
# Health
curl -s http://127.0.0.1:8765/health

# Streaming reply with status frames
curl -s -N -X POST http://127.0.0.1:8765/v1/reply/stream \
  -H 'Content-Type: application/json' \
  -d '{"events":true,"messages":[{"role":"user","content":"what is the time?"}]}'

# OpenAI-compatible chat completion
curl -s -X POST http://127.0.0.1:8765/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -d '{"model":"aran-free","messages":[{"role":"user","content":"hello"}]}'

# OpenAI-compatible streaming
curl -s -N -X POST http://127.0.0.1:8765/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -d '{"model":"aran-free","stream":true,"messages":[{"role":"user","content":"hello"}]}'

# With API key auth enabled (Python LAN mode)
curl -s -H "Authorization: Bearer $ARAN_API_KEY" http://127.0.0.1:8765/v1/info || true

# Approve a pending write
curl -s -X POST http://127.0.0.1:8765/v1/approvals/<id>/approve \
  -H 'Content-Type: application/json' -d '{}'
```

Error example (`400`):

```json
{"error": {"message": "messages must be a non-empty list", "type": "aran_error"}}
```

---

## 7. Android differences

- Same routes and payloads; the server binds `127.0.0.1` only while the app
  activity is alive and picks an ephemeral port if 8765 is taken (the HUD is
  loaded from the chosen port; there is no fixed discovery endpoint).
- No `ARAN_API_KEY` Bearer check on Android (loopback only; see
  [`SECURITY.md`](SECURITY.md)).
- `system_info` reports Android/Java values instead of Python ones; provider
  and assistant settings come from SharedPreferences instead of
  `config.toml`/environment variables.
