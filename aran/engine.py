"""Inference engine layer: OpenAI-compatible HTTP providers with fallback.

Works with OmniRoute, Ollama (/v1), OpenRouter, OpenAI, vLLM, llama.cpp and
anything else exposing /v1/chat/completions. Uses only urllib.
"""

from __future__ import annotations

import json
import urllib.error
import urllib.request
from typing import Any, Generator, Iterator

from .config import Config, ProviderConfig


class EngineError(RuntimeError):
    """Raised when a provider cannot complete a request."""


def _endpoint(base_url: str, path: str) -> str:
    return base_url.rstrip("/") + "/" + path.lstrip("/")


class OpenAICompatEngine:
    def __init__(self, provider: ProviderConfig, *, default_timeout: float = 60.0) -> None:
        self.provider = provider
        self.timeout = provider.timeout or default_timeout

    # -- HTTP helpers --------------------------------------------------------
    def _headers(self) -> dict[str, str]:
        headers = {
            "Content-Type": "application/json",
            "Accept": "application/json",
            "User-Agent": "Aran/0.1",
        }
        if self.provider.api_key:
            headers["Authorization"] = f"Bearer {self.provider.api_key}"
        return headers

    def _error_message(self, exc: urllib.error.HTTPError) -> str:
        detail = ""
        try:
            raw = exc.read(1000).decode("utf-8", errors="replace")
            try:
                body = json.loads(raw)
                err = body.get("error") if isinstance(body, dict) else None
                if isinstance(err, dict):
                    detail = str(err.get("message") or err.get("code") or "")
                elif err:
                    detail = str(err)
                elif isinstance(body, dict) and body.get("detail"):
                    detail = str(body["detail"])
            except json.JSONDecodeError:
                detail = raw.strip()
        except Exception:
            detail = ""
        detail = " ".join(detail.split())[:240]
        return f"{self.provider.name} HTTP {exc.code}" + (f": {detail}" if detail else "")

    def _body(
        self,
        messages: list[dict[str, Any]],
        tools: list[dict[str, Any]] | None,
        *,
        stream: bool,
        max_tokens: int | None = None,
    ) -> dict[str, Any]:
        body: dict[str, Any] = {
            "model": self.provider.model,
            "messages": messages,
            "max_tokens": int(max_tokens or self.provider.max_tokens),
            "stream": stream,
        }
        if tools:
            body["tools"] = tools
        if self.provider.reasoning_effort:
            body["reasoning_effort"] = self.provider.reasoning_effort
        return body

    def _open(self, path: str, body: dict[str, Any] | None = None, *, timeout: float | None = None):
        url = _endpoint(self.provider.clean_base_url(), path)
        data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
        request = urllib.request.Request(url, data=data, headers=self._headers(), method="POST" if data else "GET")
        try:
            return urllib.request.urlopen(request, timeout=timeout or self.timeout)
        except urllib.error.HTTPError as exc:
            raise EngineError(self._error_message(exc)) from exc
        except urllib.error.URLError as exc:
            reason = getattr(exc, "reason", exc)
            raise EngineError(f"{self.provider.name} unreachable: {reason}") from exc
        except TimeoutError as exc:
            raise EngineError(f"{self.provider.name} timed out") from exc
        except OSError as exc:
            raise EngineError(f"{self.provider.name} connection failed: {exc}") from exc

    # -- public API ----------------------------------------------------------
    def health(self) -> bool:
        try:
            with self._open("models", timeout=min(2.0, self.timeout)) as response:
                return 200 <= getattr(response, "status", 200) < 500
        except EngineError:
            return False

    def chat(
        self,
        messages: list[dict[str, Any]],
        tools: list[dict[str, Any]] | None = None,
        *,
        max_tokens: int | None = None,
    ) -> dict[str, Any]:
        body = self._body(messages, tools, stream=False, max_tokens=max_tokens)
        with self._open("chat/completions", body) as response:
            try:
                data = json.loads(response.read().decode("utf-8", errors="replace"))
            except (json.JSONDecodeError, UnicodeDecodeError) as exc:
                raise EngineError(f"{self.provider.name} returned invalid JSON") from exc
        try:
            choice = (data.get("choices") or [{}])[0]
            message = choice.get("message") or {}
        except (AttributeError, IndexError) as exc:
            raise EngineError(f"{self.provider.name} returned an unexpected response") from exc
        if not isinstance(message, dict):
            raise EngineError(f"{self.provider.name} returned an unexpected response")
        return {
            "role": "assistant",
            "content": message.get("content") or "",
            "tool_calls": message.get("tool_calls") or None,
        }

    def stream_chat(
        self,
        messages: list[dict[str, Any]],
        tools: list[dict[str, Any]] | None = None,
        *,
        max_tokens: int | None = None,
    ) -> Generator[str, None, dict[str, Any]]:
        """Yield text deltas; return the final assistant message dict."""
        body = self._body(messages, tools, stream=True, max_tokens=max_tokens)
        content_parts: list[str] = []
        calls: dict[int, dict[str, Any]] = {}
        with self._open("chat/completions", body) as response:
            for raw_line in response:
                line = raw_line.decode("utf-8", errors="replace").strip()
                if not line or not line.startswith("data:"):
                    continue
                data_text = line[5:].strip()
                if data_text == "[DONE]":
                    break
                try:
                    event = json.loads(data_text)
                except json.JSONDecodeError:
                    continue
                if isinstance(event, dict) and event.get("error"):
                    err = event["error"]
                    raise EngineError(
                        f"{self.provider.name} stream error: "
                        + str(err.get("message") if isinstance(err, dict) else err)[:200]
                    )
                choice = (event.get("choices") or [{}])[0]
                delta = choice.get("delta") or choice.get("message") or {}
                if not isinstance(delta, dict):
                    continue
                piece = delta.get("content")
                if isinstance(piece, str) and piece:
                    content_parts.append(piece)
                    yield piece
                for tc in delta.get("tool_calls") or []:
                    if not isinstance(tc, dict):
                        continue
                    index = tc.get("index", len(calls))
                    slot = calls.setdefault(
                        index,
                        {
                            "id": "",
                            "type": "function",
                            "function": {"name": "", "arguments": ""},
                        },
                    )
                    fn = tc.get("function") or {}
                    if tc.get("id"):
                        slot["id"] = tc["id"]
                    if fn.get("name") and not slot["function"]["name"]:
                        slot["function"]["name"] = fn["name"]
                    if isinstance(fn.get("arguments"), str):
                        slot["function"]["arguments"] += fn["arguments"]
                # Some local servers return the complete message in one non-delta chunk.
                if choice.get("message") and not delta.get("content") and not delta.get("tool_calls"):
                    msg = choice["message"] or {}
                    piece = msg.get("content")
                    if isinstance(piece, str) and piece:
                        content_parts.append(piece)
                        yield piece
                    for tc in msg.get("tool_calls") or []:
                        if isinstance(tc, dict):
                            index = tc.get("index", len(calls))
                            slot = calls.setdefault(
                                index,
                                {"id": "", "type": "function", "function": {"name": "", "arguments": ""}},
                            )
                            fn = tc.get("function") or {}
                            slot["id"] = tc.get("id") or slot["id"]
                            slot["function"]["name"] = fn.get("name") or slot["function"]["name"]
                            slot["function"]["arguments"] = fn.get("arguments") or slot["function"]["arguments"]
                if choice.get("finish_reason") == "error":
                    raise EngineError(f"{self.provider.name} stream ended with an error")
        ordered = [calls[k] for k in sorted(calls)]
        for i, call in enumerate(ordered):
            if not call.get("id"):
                call["id"] = f"call_{i}"
        return {
            "role": "assistant",
            "content": "".join(content_parts),
            "tool_calls": ordered or None,
        }


class EngineRouter:
    """Try providers in order; fall back only if no tokens were streamed yet."""

    def __init__(self, config: Config, engines: list[Any] | None = None) -> None:
        self.config = config
        if engines is not None:
            self.engines = engines
        else:
            self.engines = [
                OpenAICompatEngine(provider, default_timeout=config.timeout_seconds)
                for provider in config.providers()
            ]

    def stream_chat(
        self,
        messages: list[dict[str, Any]],
        tools: list[dict[str, Any]] | None = None,
        *,
        max_tokens: int | None = None,
    ) -> Generator[str, None, dict[str, Any]]:
        if not self.engines:
            raise EngineError("no model provider configured")
        errors: list[str] = []
        for engine in self.engines:
            sent = False
            try:
                gen = engine.stream_chat(messages, tools, max_tokens=max_tokens)
                while True:
                    try:
                        piece = next(gen)
                    except StopIteration as stop:
                        return stop.value or {"role": "assistant", "content": "", "tool_calls": None}
                    sent = True
                    yield piece
            except EngineError as exc:
                errors.append(str(exc))
                if sent:
                    raise EngineError("; ".join(errors)) from exc
                continue
            except Exception as exc:  # defensive: one bad provider shouldn't kill the fallback
                errors.append(f"{getattr(engine.provider, 'name', 'engine')} failed: {type(exc).__name__}")
                if sent:
                    raise EngineError("; ".join(errors)) from exc
                continue
        raise EngineError("; ".join(errors) or "no model provider configured")

    def chat(
        self,
        messages: list[dict[str, Any]],
        tools: list[dict[str, Any]] | None = None,
        *,
        max_tokens: int | None = None,
    ) -> dict[str, Any]:
        if not self.engines:
            raise EngineError("no model provider configured")
        errors: list[str] = []
        for engine in self.engines:
            try:
                return engine.chat(messages, tools, max_tokens=max_tokens)
            except EngineError as exc:
                errors.append(str(exc))
            except Exception as exc:
                errors.append(f"{getattr(engine.provider, 'name', 'engine')} failed: {type(exc).__name__}")
        raise EngineError("; ".join(errors) or "no model provider configured")

    def providers_status(self, *, check_health: bool = False) -> list[dict[str, Any]]:
        out = []
        for engine in self.engines:
            provider = getattr(engine, "provider", None)
            item = provider.public_dict() if provider is not None else {"name": "custom"}
            if check_health:
                try:
                    item["healthy"] = bool(engine.health())
                except Exception:
                    item["healthy"] = False
            out.append(item)
        return out

    def models(self) -> list[str]:
        seen: list[str] = []
        for engine in self.engines:
            provider = getattr(engine, "provider", None)
            model = getattr(provider, "model", None)
            if model and model not in seen:
                seen.append(model)
        return seen
