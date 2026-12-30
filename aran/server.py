"""HTTP server for Aran: static HUD, local assistant API and OpenAI-compatible API.

Uses only the standard library (ThreadingHTTPServer). Every /v1 route is guarded
against CSRF and DNS rebinding (Origin + Host + JSON preflight + security headers)
and can additionally require an API key when bound beyond localhost.
"""

from __future__ import annotations

import datetime as _dt
import hmac
import json
import logging
import re
import threading
import time
import urllib.parse
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

from .brain import AranBrain
from .config import VERSION, Config, check_bind_safety, is_loopback_host
from .store import Store

logger = logging.getLogger("aran.server")

STATIC_DIR = Path(__file__).with_name("static")
_LOCAL_HOSTS = {"127.0.0.1", "localhost", "::1"}
_MAX_BODY_BYTES = 1_000_000
_CONTENT_TYPES = {
    ".html": "text/html; charset=utf-8",
    ".js": "text/javascript; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".svg": "image/svg+xml",
    ".png": "image/png",
    ".ico": "image/x-icon",
    ".json": "application/json; charset=utf-8",
    ".webmanifest": "application/manifest+json",
}


class HttpFail(Exception):
    def __init__(self, status: int, message: str) -> None:
        super().__init__(message)
        self.status = status
        self.message = message


class AranApp:
    def __init__(
        self,
        config: Config,
        *,
        store: Store | None = None,
        brain: AranBrain | None = None,
    ) -> None:
        config.ensure_dirs()
        self.config = config
        self.store = store or (brain.store if brain is not None else Store(config.db_path))
        self.brain = brain or AranBrain(config, self.store)
        self.started = time.time()


# --------------------------------------------------------------------------- handler


class AranHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = f"Aran/{VERSION}"
    sys_version = ""

    @property
    def app(self) -> AranApp:
        return self.server.app  # type: ignore[attr-defined]

    # -- logging -------------------------------------------------------------
    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        logger.info("%s - %s", self.address_string(), format % args)

    # -- security helpers ----------------------------------------------------
    def _security_headers(self) -> None:
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Permissions-Policy", "camera=(), microphone=(self), geolocation=()")
        self.send_header("Cross-Origin-Resource-Policy", "same-origin")
        self.send_header(
            "Content-Security-Policy",
            "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
            "img-src 'self' data:; connect-src 'self'; media-src 'self' blob:; "
            "frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
        )

    def _host_ok(self, raw_host: str | None) -> bool:
        host = (raw_host or "").strip().lower()
        if not host:
            return False
        if host.startswith("["):
            hostname = host[1 : host.find("]")] if "]" in host else host
        else:
            hostname = host.split(":")[0]
        if hostname in _LOCAL_HOSTS:
            return True
        cfg = self.app.config
        if not is_loopback_host(cfg.host):
            # LAN mode is allowed only with an API key (checked separately).
            return bool(cfg.api_key)
        return hostname == cfg.host.lower()

    def _origin_ok(self) -> bool:
        origin = self.headers.get("Origin")
        if origin is None:
            return True
        parsed = urllib.parse.urlparse(origin)
        if parsed.scheme != "http":
            return False
        hostname = (parsed.hostname or "").lower()
        try:
            port = parsed.port or 80
        except ValueError:
            return False
        actual_port = self.server.server_address[1]
        if port != actual_port:
            return False
        cfg = self.app.config
        if hostname in _LOCAL_HOSTS:
            return True
        if not is_loopback_host(cfg.host):
            return hostname == cfg.host.lower() or bool(cfg.api_key)
        return hostname == cfg.host.lower()

    def _check_auth(self) -> None:
        api_key = self.app.config.api_key
        if not api_key:
            return
        header = self.headers.get("Authorization", "")
        scheme, _, token = header.partition(" ")
        if scheme.lower() != "bearer" or not hmac.compare_digest(
            token.encode("utf-8", "ignore"), api_key.encode("utf-8", "ignore")
        ):
            raise HttpFail(401, "Missing or invalid API key")

    def _guard(self, path: str, *, need_json: bool = False) -> None:
        if not self._host_ok(self.headers.get("Host")):
            raise HttpFail(403, "Host not allowed")
        if not self._origin_ok():
            raise HttpFail(403, "Origin not allowed")
        if self.command in {"POST", "DELETE", "PUT", "PATCH"}:
            if self.headers.get("Sec-Fetch-Site", "").lower() == "cross-site":
                raise HttpFail(403, "Cross-site request blocked")
        if path.startswith("/v1/"):
            self._check_auth()
        if need_json:
            ctype = self.headers.get("Content-Type", "").split(";")[0].strip().lower()
            if ctype != "application/json":
                raise HttpFail(415, "Content-Type must be application/json")

    # -- response helpers ----------------------------------------------------
    def _send_bytes(
        self,
        status: int,
        body: bytes,
        content_type: str,
        *,
        cache: str = "no-store",
        extra_headers: dict[str, str] | None = None,
    ) -> None:
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", cache)
        self._security_headers()
        for key, value in (extra_headers or {}).items():
            self.send_header(key, value)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _send_json(self, status: int, payload: Any) -> None:
        body = json.dumps(payload, ensure_ascii=False, default=str).encode("utf-8")
        self._send_bytes(status, body, "application/json; charset=utf-8")

    def _send_error_json(self, status: int, message: str) -> None:
        # Close the connection on errors: we may be rejecting a request before its
        # body was read, and unread bytes would otherwise corrupt keep-alive parsing.
        self.close_connection = True
        self._send_bytes(
            status,
            json.dumps(
                {"error": {"message": message, "type": "aran_error"}}, ensure_ascii=False
            ).encode("utf-8"),
            "application/json; charset=utf-8",
            extra_headers={"Connection": "close"},
        )

    def _read_json(self) -> dict[str, Any]:
        raw_length = self.headers.get("Content-Length")
        try:
            length = int(raw_length or "0")
        except ValueError as exc:
            raise HttpFail(400, "Invalid Content-Length") from exc
        if length < 0:
            raise HttpFail(400, "Invalid Content-Length")
        if length > _MAX_BODY_BYTES:
            raise HttpFail(413, "Request body too large")
        raw = self.rfile.read(length) if length else b"{}"
        try:
            data = json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise HttpFail(400, "Invalid JSON body") from exc
        if not isinstance(data, dict):
            raise HttpFail(400, "JSON body must be an object")
        return data

    def _begin_chunked(self, content_type: str) -> None:
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Accel-Buffering", "no")
        self.send_header("Transfer-Encoding", "chunked")
        self._security_headers()
        self.end_headers()

    def _write_chunk(self, data: bytes) -> None:
        if not data:
            return
        self.wfile.write(f"{len(data):x}\r\n".encode("ascii") + data + b"\r\n")
        self.wfile.flush()

    def _end_chunked(self) -> None:
        self.wfile.write(b"0\r\n\r\n")
        self.wfile.flush()

    # -- static files --------------------------------------------------------
    def _serve_static(self, name: str) -> None:
        if name in ("", "/"):
            filename = "index.html"
        else:
            filename = name.lstrip("/")
            if not re.fullmatch(r"[A-Za-z0-9._-]+", filename) or filename.startswith("."):
                raise HttpFail(404, "Not found")
        base = STATIC_DIR.resolve()
        target = (base / filename).resolve()
        if base not in target.parents and target != base:
            raise HttpFail(404, "Not found")
        if not target.is_file():
            raise HttpFail(404, "Not found")
        content_type = _CONTENT_TYPES.get(target.suffix.lower(), "application/octet-stream")
        body = target.read_bytes()
        self._send_bytes(200, body, content_type, cache="no-cache")

    # -- dispatch ------------------------------------------------------------
    def do_GET(self) -> None:
        self._run("GET")

    def do_HEAD(self) -> None:
        self._run("GET")

    def do_POST(self) -> None:
        self._run("POST")

    def do_DELETE(self) -> None:
        self._run("DELETE")

    def do_OPTIONS(self) -> None:
        self._run("OPTIONS")

    def _run(self, method: str) -> None:
        try:
            self._dispatch(method)
        except HttpFail as exc:
            try:
                self._send_error_json(exc.status, exc.message)
            except OSError:
                pass
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            pass
        except Exception:
            logger.exception("request failed: %s %s", method, self.path)
            try:
                self._send_error_json(500, "Internal server error")
            except OSError:
                pass

    def _dispatch(self, method: str) -> None:
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path
        query = urllib.parse.parse_qs(parsed.query)

        if method == "OPTIONS":
            self.send_response(204)
            self.send_header("Allow", "GET, HEAD, POST, DELETE")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return

        if method == "GET":
            if path in ("/", "/index.html"):
                self._guard(path)
                self._serve_static("/")
                return
            if path.startswith("/static/"):
                self._guard(path)
                self._serve_static(path[len("/static/") :])
                return
            if path == "/favicon.ico":
                favicon = STATIC_DIR / "favicon.svg"
                if favicon.is_file():
                    self._guard(path)
                    self._send_bytes(200, favicon.read_bytes(), "image/svg+xml", cache="public, max-age=3600")
                    return
                raise HttpFail(404, "Not found")
            if path == "/health":
                self._guard(path)
                self._send_json(
                    200,
                    {
                        "status": "ok",
                        "name": self.app.config.assistant_name,
                        "version": VERSION,
                        "uptime_seconds": round(time.time() - self.app.started, 1),
                    },
                )
                return
            self._guard(path)
            self._route_get(path, query)
            return

        if method == "POST":
            self._route_post(path)
            return

        if method == "DELETE":
            self._guard(path)
            match = re.fullmatch(r"/v1/memory/(\d+)", path)
            if match:
                deleted = self.app.store.delete_memory_id(int(match.group(1)))
                self._send_json(200, {"deleted": deleted})
                return
            raise HttpFail(404, "Not found")

        raise HttpFail(405, "Method not allowed")

    # -- GET routes ----------------------------------------------------------
    def _route_get(self, path: str, query: dict[str, list[str]]) -> None:
        app = self.app
        if path == "/v1/info":
            engine = app.brain.engine
            models: list[str] = []
            providers: list[dict[str, Any]] = []
            try:
                if hasattr(engine, "models"):
                    models = engine.models()
                if hasattr(engine, "providers_status"):
                    providers = engine.providers_status()
            except Exception:
                providers = []
            self._send_json(
                200,
                {
                    "name": app.config.assistant_name,
                    "version": VERSION,
                    "wake_word": app.config.wake_word,
                    "call_me": app.config.call_me,
                    "model": models[0] if models else None,
                    "models": models,
                    "providers": providers,
                    "features": [
                        "streaming",
                        "tools",
                        "memory",
                        "reminders",
                        "approvals",
                        "openai_compatible_api",
                        "voice_ui",
                    ],
                    "pending_approvals": app.store.count_pending(),
                    "telemetry": False,
                },
            )
            return
        if path == "/v1/models":
            engine = app.brain.engine
            models = engine.models() if hasattr(engine, "models") else []
            self._send_json(
                200,
                {
                    "object": "list",
                    "data": [
                        {"id": model, "object": "model", "created": 0, "owned_by": "aran"}
                        for model in models
                    ],
                },
            )
            return
        if path == "/v1/actions":
            limit = 100
            if "limit" in query:
                try:
                    limit = int(query["limit"][0])
                except ValueError:
                    raise HttpFail(400, "Invalid limit")
            self._send_json(200, {"actions": app.store.recent_actions(limit)})
            return
        if path == "/v1/memory":
            self._send_json(200, {"facts": app.store.list_memory()})
            return
        if path == "/v1/reminders":
            reminders = []
            for item in app.store.list_reminders():
                when = _dt.datetime.fromtimestamp(item["due"])
                reminders.append(
                    {
                        "id": item["id"],
                        "due": item["due"],
                        "when": when.strftime("%Y-%m-%d %H:%M"),
                        "text": item["text"],
                    }
                )
            self._send_json(200, {"reminders": reminders})
            return
        if path == "/v1/approvals/pending":
            pending = []
            for item in app.store.list_pending_approvals():
                pending.append(
                    {
                        "id": item["id"],
                        "conversation_id": item["conversation_id"],
                        "action": item["action"],
                        "description": item["description"],
                        "created": item["created"],
                    }
                )
            self._send_json(200, {"approvals": pending})
            return
        if path == "/v1/notifications":
            due = app.store.due_reminders()
            self._send_json(
                200,
                {
                    "reminders": [
                        {
                            "id": r["id"],
                            "text": r["text"],
                            "when": _dt.datetime.fromtimestamp(r["due"]).strftime("%Y-%m-%d %H:%M"),
                        }
                        for r in due
                    ]
                },
            )
            return
        raise HttpFail(404, "Not found")

    # -- POST routes ---------------------------------------------------------
    def _route_post(self, path: str) -> None:
        app = self.app

        if path in ("/v1/reply", "/v1/reply/stream", "/v1/chat/completions"):
            self._guard(path, need_json=True)
            body = self._read_json()
            messages = body.get("messages")
            if not isinstance(messages, list) or not messages:
                raise HttpFail(400, "messages must be a non-empty list")
            if len(messages) > 80:
                messages = messages[-80:]
            conversation_id = str(
                body.get("conversation_id") or body.get("user") or "hud"
            )[:80]

            if path == "/v1/reply":
                text, pending = app.brain.reply(conversation_id, messages)
                self._send_json(
                    200,
                    {"text": text, "approval_pending": pending, "conversation_id": conversation_id},
                )
                return

            if path == "/v1/reply/stream":
                events = bool(body.get("events", False))
                self._begin_chunked("text/plain; charset=utf-8")
                try:
                    self._stream_events(conversation_id, messages, events)
                except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                    return
                self._end_chunked()
                return

            # OpenAI-compatible /v1/chat/completions
            stream = bool(body.get("stream", False))
            model = str(body.get("model") or "")
            if not model:
                models = app.brain.engine.models() if hasattr(app.brain.engine, "models") else []
                model = models[0] if models else app.config.assistant_name.lower()
            completion_id = f"chatcmpl-{uuid.uuid4().hex[:24]}"
            created = int(time.time())
            if not stream:
                text, _ = app.brain.reply(conversation_id, messages)
                words = len(text.split())
                self._send_json(
                    200,
                    {
                        "id": completion_id,
                        "object": "chat.completion",
                        "created": created,
                        "model": model,
                        "choices": [
                            {
                                "index": 0,
                                "message": {"role": "assistant", "content": text},
                                "finish_reason": "stop",
                            }
                        ],
                        "usage": {
                            "prompt_tokens": 0,
                            "completion_tokens": words,
                            "total_tokens": words,
                        },
                    },
                )
                return
            self._begin_chunked("text/event-stream; charset=utf-8")
            try:
                for item in app.brain.reply_events(conversation_id, messages):
                    if not isinstance(item, str) or not item:
                        continue
                    chunk = {
                        "id": completion_id,
                        "object": "chat.completion.chunk",
                        "created": created,
                        "model": model,
                        "choices": [{"index": 0, "delta": {"content": item}, "finish_reason": None}],
                    }
                    self._write_chunk(b"data: " + json.dumps(chunk, ensure_ascii=False).encode("utf-8") + b"\n\n")
                end_chunk = {
                    "id": completion_id,
                    "object": "chat.completion.chunk",
                    "created": created,
                    "model": model,
                    "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}],
                }
                self._write_chunk(b"data: " + json.dumps(end_chunk).encode("utf-8") + b"\n\n")
                self._write_chunk(b"data: [DONE]\n\n")
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                return
            except Exception:
                logger.exception("chat stream failed")
                err = {"error": {"message": "Internal server error", "type": "aran_error"}}
                try:
                    self._write_chunk(b"data: " + json.dumps(err).encode("utf-8") + b"\n\n")
                    self._write_chunk(b"data: [DONE]\n\n")
                except OSError:
                    return
            self._end_chunked()
            return

        match = re.fullmatch(r"/v1/approvals/([A-Za-z0-9_-]+)/(approve|deny)", path)
        if match:
            self._guard(path, need_json=True)
            self._read_json()
            approval_id, verb = match.group(1), match.group(2)
            result = app.brain.resolve_approval(approval_id, verb == "approve")
            if not result.get("ok"):
                raise HttpFail(404, str(result.get("error") or "Not found"))
            self._send_json(200, result)
            return

        raise HttpFail(404, "Not found")

    def _stream_events(self, conversation_id: str, messages: list[Any], events: bool) -> None:
        try:
            for item in self.app.brain.reply_events(conversation_id, messages):
                if isinstance(item, str):
                    self._write_chunk(item.encode("utf-8"))
                elif events and isinstance(item, dict):
                    frame = "\x1e" + json.dumps(item, ensure_ascii=False, separators=(",", ":")) + "\n"
                    self._write_chunk(frame.encode("utf-8"))
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            raise
        except Exception:
            logger.exception("reply stream failed")
            if events:
                self._write_chunk(b"\x1e" + json.dumps({"type": "error"}).encode("utf-8") + b"\n")
            self._write_chunk(b" Sorry, something went wrong there.")


# --------------------------------------------------------------------------- server factory


class AranHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, address: tuple[str, int], app: AranApp) -> None:
        self.app = app
        super().__init__(address, AranHandler)


def make_server(config: Config, app: AranApp | None = None, *, host: str | None = None, port: int | None = None) -> AranHTTPServer:
    bind_host = host if host is not None else config.host
    bind_port = port if port is not None else config.port
    app = app or AranApp(config)
    return AranHTTPServer((bind_host, bind_port), app)


def serve(config: Config) -> None:
    check_bind_safety(config.host, config.api_key)
    app = AranApp(config)
    server = make_server(config, app)
    actual_host, actual_port = server.server_address[:2]
    if config.cloud.api_key:
        key_state = "cloud API key loaded"
    else:
        key_state = "no cloud API key (local gateway/Ollama only)"
    print(
        f"\n  {config.assistant_name} {VERSION} — local-first assistant\n"
        f"  HUD:  http://localhost:{actual_port}/\n"
        f"  API:  http://localhost:{actual_port}/v1\n"
        f"  Data: {config.home}\n"
        f"  Mode: {key_state}\n\n"
        "  Press Ctrl+C to stop.\n",
        flush=True,
    )
    if not is_loopback_host(config.host):
        print(f"  Listening on {actual_host}:{actual_port} with API-key auth enabled.", flush=True)
    try:
        server.serve_forever(poll_interval=0.2)
    except KeyboardInterrupt:
        print("\n  Stopping Aran...", flush=True)
    finally:
        server.shutdown()
        server.server_close()
        try:
            app.store.close()
        except Exception:
            pass


def start_in_thread(
    config: Config, *, app: AranApp | None = None
) -> tuple[AranHTTPServer, threading.Thread]:
    server = make_server(config, app)
    thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
    thread.start()
    return server, thread
