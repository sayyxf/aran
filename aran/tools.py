"""Tool implementations and instant commands for Aran."""

from __future__ import annotations

import ast
import datetime as _dt
import html
import json
import math
import os
import platform
import re
import shutil
import sys
import urllib.error
import urllib.parse
import urllib.request
from html.parser import HTMLParser
from pathlib import Path
from typing import Any

from .config import Config
from .safety import looks_secret, wrap_untrusted
from .store import Store

# --------------------------------------------------------------------------- helpers

_REMEMBER_ASK = re.compile(
    r"\b(remember|don'?t forget|note (that|down)|keep in mind|yaad rakh|save (this|that))\b"
    r"|நினைவில்|ஞாபகம்",
    re.I,
)
_FORGET_ASK = re.compile(r"\b(forget|delete|remove|erase|bhool)\b|மறந்து|நீக்கு", re.I)
_REMIND_ASK = re.compile(
    r"\b(remind|reminder|alarm|wake me|alert me|yaad dila|notify me)\b|நினைவூட்டு", re.I
)
_WRITE_ASK = re.compile(
    r"\b(write|save|create|make|note|add|store|append|update|prepare|draft)\b|எழுது|சேமி", re.I
)

_SENSITIVE_NAME_PARTS = (
    ".env",
    "cloud-keys",
    "id_rsa",
    "id_ed25519",
    "id_dsa",
    "id_ecdsa",
    ".pem",
    ".key",
    ".p12",
    ".pfx",
    "credentials",
    "secret",
    "token",
    ".netrc",
    ".npmrc",
    ".pypirc",
    ".git-credentials",
    "shadow",
    "cookies",
    "aran.db",
    "config.toml",
)

_SKIP_DIRS = {
    ".git",
    ".hg",
    ".svn",
    "node_modules",
    "__pycache__",
    ".venv",
    "venv",
    "env",
    ".cache",
    ".local",
    ".config",
    ".npm",
    ".pnpm-store",
    "site-packages",
    "proc",
    "sys",
    "dev",
    "Android",
    "vendor",
    "dist-info",
}

_WEATHER_CODES = {
    0: "clear sky",
    1: "mainly clear",
    2: "partly cloudy",
    3: "overcast",
    45: "fog",
    48: "depositing rime fog",
    51: "light drizzle",
    53: "moderate drizzle",
    55: "dense drizzle",
    61: "slight rain",
    63: "moderate rain",
    65: "heavy rain",
    66: "freezing rain",
    67: "heavy freezing rain",
    71: "slight snow",
    73: "moderate snow",
    75: "heavy snow",
    77: "snow grains",
    80: "slight rain showers",
    81: "moderate rain showers",
    82: "violent rain showers",
    85: "slight snow showers",
    86: "heavy snow showers",
    95: "thunderstorm",
    96: "thunderstorm with hail",
    99: "thunderstorm with heavy hail",
}


def is_sensitive_filename(name: str) -> bool:
    low = name.lower()
    if any(part in low for part in _SENSITIVE_NAME_PARTS):
        return True
    return low.endswith((".pem", ".key", ".p12", ".pfx", ".keystore"))


def _wrap_ok(result: Any) -> str:
    return json.dumps(result, ensure_ascii=False, default=str)


def calculate(expression: str) -> str:
    """Safely evaluate arithmetic without eval()."""
    expr = str(expression).strip()
    if not expr or len(expr) > 200:
        raise ValueError("expression too long or empty")
    try:
        tree = ast.parse(expr, mode="eval")
    except SyntaxError as exc:
        raise ValueError("invalid expression") from exc
    operations: dict[type[ast.operator], Any] = {
        ast.Add: lambda a, b: a + b,
        ast.Sub: lambda a, b: a - b,
        ast.Mult: lambda a, b: a * b,
        ast.Div: lambda a, b: a / b,
        ast.FloorDiv: lambda a, b: a // b,
        ast.Mod: lambda a, b: a % b,
        ast.Pow: lambda a, b: a**b,
    }
    limits = {ast.Add: 1e15, ast.Sub: 1e15, ast.Mult: 1e15, ast.Div: 1e15, ast.FloorDiv: 1e15, ast.Mod: 1e15}

    def _eval(node: ast.AST) -> float | int:
        if isinstance(node, ast.Expression):
            return _eval(node.body)
        if isinstance(node, ast.Constant):
            if isinstance(node.value, bool) or not isinstance(node.value, (int, float)):
                raise ValueError("only numbers are allowed")
            return node.value
        if isinstance(node, ast.UnaryOp) and isinstance(node.op, (ast.UAdd, ast.USub)):
            val = _eval(node.operand)
            return val if isinstance(node.op, ast.UAdd) else -val
        if isinstance(node, ast.BinOp) and type(node.op) in operations:
            left = _eval(node.left)
            right = _eval(node.right)
            if isinstance(node.op, ast.Pow):
                if abs(right) > 1000 or abs(left) > 1e6:
                    raise ValueError("exponent too large")
                try:
                    result = left**right
                except OverflowError as exc:
                    raise ValueError("number too large") from exc
                mag = abs(result)
                if isinstance(mag, complex) or mag > 1e15:
                    raise ValueError("number too large")
                return result
            if isinstance(node.op, (ast.Div, ast.FloorDiv, ast.Mod)) and right == 0:
                raise ValueError("division by zero")
            result = operations[type(node.op)](left, right)
            if not isinstance(result, complex) and (
                not math.isfinite(float(result)) or abs(result) > limits.get(type(node.op), 1e15)
            ):
                raise ValueError("number too large")
            return result
        if isinstance(node, ast.BinOp):
            raise ValueError("unsupported operator")
        raise ValueError("unsupported expression")

    result = _eval(tree)
    if isinstance(result, float):
        if not math.isfinite(result):
            raise ValueError("result is not finite")
        if result.is_integer():
            return str(int(result))
        return f"{result:.10g}"
    return str(result)


def parse_when(
    at: Any = None, in_minutes: Any = None, *, now: _dt.datetime | None = None
) -> _dt.datetime | None:
    """Parse a reminder time: local YYYY-MM-DD HH:MM, HH:MM, 'today/tomorrow HH:MM' or minutes."""
    now = now or _dt.datetime.now()
    if in_minutes not in (None, ""):
        try:
            minutes = float(in_minutes)
        except (TypeError, ValueError):
            return None
        if not math.isfinite(minutes) or minutes < 0 or minutes > 60 * 24 * 366:
            return None
        return now + _dt.timedelta(minutes=minutes)
    if not at:
        return None
    text = str(at).strip()
    for fmt in ("%Y-%m-%d %H:%M", "%Y-%m-%dT%H:%M", "%Y-%m-%d %I:%M %p", "%d-%m-%Y %H:%M"):
        try:
            return _dt.datetime.strptime(text, fmt)
        except ValueError:
            continue

    def _time_only(value: str) -> _dt.time | None:
        for fmt in ("%H:%M", "%I:%M %p", "%I %p"):
            try:
                return _dt.datetime.strptime(value.strip(), fmt).time()
            except ValueError:
                continue
        return None

    t = _time_only(text)
    if t is not None:
        candidate = now.replace(hour=t.hour, minute=t.minute, second=0, microsecond=0)
        if candidate < now:
            candidate += _dt.timedelta(days=1)
        return candidate

    match = re.match(r"^(today|tomorrow)\s+(.+)$", text, re.I)
    if match:
        t = _time_only(match.group(2))
        if t is None:
            return None
        day = now
        if match.group(1).lower() == "tomorrow":
            day = now + _dt.timedelta(days=1)
        return day.replace(hour=t.hour, minute=t.minute, second=0, microsecond=0)
    return None


def _clean_filler(text: str) -> str:
    value = text.strip()
    value = re.sub(r"^(hey|hi|hello|ok|okay)[\s,]+", "", value, flags=re.I)
    value = re.sub(r"^(please|can you|could you|would you)[\s,]+", "", value, flags=re.I)
    value = re.sub(r"^(aran|அரண்)[\s,:]+", "", value, flags=re.I)
    return value.strip(" \t?!.,")


# --------------------------------------------------------------------------- HTTP with allowlist


class _SafeRedirectHandler(urllib.request.HTTPRedirectHandler):
    def __init__(self, allowed_hosts: set[str]) -> None:
        super().__init__()
        self.allowed_hosts = allowed_hosts

    def redirect_request(self, req, fp, code, msg, headers, newurl):  # type: ignore[override]
        parsed = urllib.parse.urlparse(newurl)
        if parsed.scheme != "https" or (parsed.hostname or "").lower() not in self.allowed_hosts:
            raise urllib.error.URLError("redirect to a non-allowlisted host blocked")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def http_get_allowlisted(
    url: str, allowed_hosts: set[str], *, timeout: float = 8.0, max_bytes: int = 300_000
) -> str:
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme != "https" or (parsed.hostname or "").lower() not in allowed_hosts:
        raise ValueError("URL is not on the outbound allowlist")
    request = urllib.request.Request(
        url,
        headers={
            "User-Agent": "Aran/0.1 (local personal assistant)",
            "Accept": "application/json,text/html;q=0.9,*/*;q=0.5",
        },
    )
    opener = urllib.request.build_opener(_SafeRedirectHandler(allowed_hosts))
    with opener.open(request, timeout=timeout) as response:
        data = response.read(max_bytes + 1)
    if len(data) > max_bytes:
        raise ValueError("response too large")
    return data.decode("utf-8", errors="replace")


class _DuckParser(HTMLParser):
    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.results: list[dict[str, str]] = []
        self._mode: str | None = None
        self._href = ""
        self._buf: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        if tag != "a":
            return
        attr = {k: (v or "") for k, v in attrs}
        classes = attr.get("class", "")
        if "result__a" in classes:
            self._mode = "title"
            self._href = attr.get("href", "")
            self._buf = []
        elif "result__snippet" in classes:
            self._mode = "snippet"
            self._buf = []

    def handle_data(self, data: str) -> None:
        if self._mode:
            self._buf.append(data)

    def handle_endtag(self, tag: str) -> None:
        if tag != "a" or not self._mode:
            return
        text = " ".join("".join(self._buf).split())
        if self._mode == "title":
            href = self._href
            if "uddg=" in href:
                parsed = urllib.parse.urlparse(href)
                target = urllib.parse.parse_qs(parsed.query).get("uddg", [""])[0]
                if target:
                    href = urllib.parse.unquote(target)
            if href.startswith("//"):
                href = "https:" + href
            if text and href.startswith(("http://", "https://")) and len(self.results) < 6:
                self.results.append({"title": html.unescape(text), "url": href, "snippet": ""})
        elif self._mode == "snippet" and self.results and not self.results[-1]["snippet"]:
            self.results[-1]["snippet"] = html.unescape(text)
        self._mode = None
        self._buf = []


# --------------------------------------------------------------------------- toolbox


class ToolBox:
    def __init__(self, config: Config, store: Store) -> None:
        self.config = config
        self.store = store
        self._schemas = self._build_schemas()
        self._names = {schema["function"]["name"] for schema in self._schemas}

    # -- schemas -------------------------------------------------------------
    @staticmethod
    def _fn(name: str, description: str, properties: dict[str, Any] | None = None, required: list[str] | None = None) -> dict[str, Any]:
        parameters: dict[str, Any] = {"type": "object", "properties": properties or {}}
        if required:
            parameters["required"] = required
        return {"type": "function", "function": {"name": name, "description": description, "parameters": parameters}}

    def _build_schemas(self) -> list[dict[str, Any]]:
        s = {"type": "string"}
        i = {"type": "integer"}
        fn = self._fn
        return [
            fn(
                "remember",
                "Save a fact the user explicitly asked you to remember (e.g. 'remember I live in Chennai').",
                {"fact": s},
                ["fact"],
            ),
            fn("forget", "Delete a remembered fact the user asked you to forget.", {"fact": s}, ["fact"]),
            fn("recall", "List everything the user asked you to remember."),
            fn(
                "set_reminder",
                "Set a reminder/alarm. Give 'at' as local 'YYYY-MM-DD HH:MM', 'HH:MM', "
                "'today HH:MM', 'tomorrow HH:MM' OR 'in_minutes'.",
                {"text": s, "at": s, "in_minutes": i},
                ["text"],
            ),
            fn("list_reminders", "List upcoming reminders."),
            fn("cancel_reminder", "Cancel a reminder by its id or words.", {"id_or_text": s}, ["id_or_text"]),
            fn(
                "get_weather",
                "Live current weather and today/tomorrow forecast for a city or place.",
                {"location": s},
                ["location"],
            ),
            fn(
                "web_search",
                "Search the web for current information (news, prices, facts, events). "
                "Returns titles, links and snippets.",
                {"query": s},
                ["query"],
            ),
            fn(
                "calculate",
                "Evaluate an arithmetic expression safely (+, -, *, /, //, %, **, parentheses).",
                {"expression": s},
                ["expression"],
            ),
            fn(
                "find_files",
                "Find files in the user's allowed folders, newest first. name = words in the file name, "
                "kind = extension like pdf/jpg/docx, folder = subfolder name.",
                {"name": s, "kind": s, "folder": s},
            ),
            fn(
                "read_text_file",
                "Read a small text file from the user's allowed folders. Secrets and key files are refused.",
                {"path": s, "max_chars": i},
                ["path"],
            ),
            fn(
                "write_file",
                "Prepare a text file for the user to approve. This does NOT write yet; the user must confirm. "
                "Files go into Aran's private notes folder.",
                {"path": s, "content": s},
                ["path", "content"],
            ),
            fn("system_info", "Basic information about this computer (OS, Python, CPU, disk)."),
        ]

    def schemas(self) -> list[dict[str, Any]]:
        return self._schemas

    def names(self) -> set[str]:
        return set(self._names)

    # -- instant commands ----------------------------------------------------
    def instant(self, said: str) -> str | None:
        text = _clean_filler(said)
        if not text:
            return None
        now = _dt.datetime.now()
        if re.fullmatch(
            r"(what(?:'s| is)? (?:the )?time(?: is it)?(?: now)?|what time is it(?: now)?|"
            r"current time|time kya hai|மணி என்ன)",
            text,
            re.I,
        ):
            return f"It's {now:%I:%M %p}.".replace(" 0", " ")
        if re.fullmatch(
            r"(what(?:'s| is)? (?:the )?(?:date|day)(?: today)?|what day is (?:it|today)|"
            r"today'?s date|date kya hai|இன்று என்ன தேதி|தேதி என்ன)",
            text,
            re.I,
        ):
            return f"Today is {now:%A, %d %B %Y}."
        calc = re.fullmatch(
            r"(?:what is|what's|calculate|compute|how much is)\s+([0-9\s+\-*/().%]+?)\??",
            text,
            re.I,
        )
        if calc:
            try:
                return f"That's {calculate(calc.group(1))}."
            except ValueError:
                return "I can only do simple arithmetic there."
        if re.fullmatch(r"(hi|hello|hey|vanakkam|வணக்கம்)", text, re.I):
            return f"Hello {self.config.call_me}. I'm {self.config.assistant_name}. How can I help?"
        if re.fullmatch(
            r"(who are you|what are you|introduce yourself|உன்னை யார்|நீ யார்)",
            text,
            re.I,
        ):
            maker = f" by {self.config.creator}" if self.config.creator else ""
            return (
                f"I'm {self.config.assistant_name}, a local-first personal AI assistant running on this "
                f"machine{maker}. Your data stays here unless you send a question to a cloud model."
            )
        if re.fullmatch(r"(what can you do|help|what are your (?:features|tools))", text, re.I):
            return (
                "I can chat with a cloud or local model, remember facts, set reminders, do arithmetic, "
                "fetch weather, search the web, search and read files, write approved notes, and run an "
                "OpenAI-compatible API on localhost."
            )
        return None

    # -- path helpers --------------------------------------------------------
    def _read_roots(self) -> list[Path]:
        roots: list[Path] = []
        for candidate in (self.config.workspace_path(), Path.home().resolve()):
            try:
                resolved = candidate.resolve()
            except OSError:
                continue
            if resolved.exists() and resolved.is_dir() and resolved not in roots:
                roots.append(resolved)
        return roots

    def _allow_read(self, path: Path) -> Path | None:
        try:
            resolved = path.expanduser().resolve(strict=False)
        except OSError:
            return None
        if not any(resolved == root or root in resolved.parents for root in self._read_roots()):
            return None
        return resolved

    def _notes_target(self, raw_path: str) -> Path | None:
        notes = self.config.notes_dir.resolve()
        candidate = Path(str(raw_path)).expanduser()
        if not candidate.is_absolute():
            candidate = notes / candidate
        try:
            resolved = candidate.resolve(strict=False)
        except OSError:
            return None
        if resolved == notes or notes not in resolved.parents:
            return None
        return resolved

    # -- outbound services ---------------------------------------------------
    def get_weather(self, location: str) -> str:
        location = str(location or "").strip()[:120]
        if not location:
            return "I need a city or place name for the weather."
        try:
            geo_url = "https://geocoding-api.open-meteo.com/v1/search?" + urllib.parse.urlencode(
                {"name": location, "count": 1, "language": "en", "format": "json"}
            )
            geo_raw = http_get_allowlisted(geo_url, {"geocoding-api.open-meteo.com"})
            geo = json.loads(geo_raw).get("results") or []
            if not geo:
                return f"I couldn't find a place called {location}."
            place = geo[0]
            forecast_url = "https://api.open-meteo.com/v1/forecast?" + urllib.parse.urlencode(
                {
                    "latitude": place["latitude"],
                    "longitude": place["longitude"],
                    "current": "temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m",
                    "daily": "temperature_2m_max,temperature_2m_min,weather_code",
                    "forecast_days": 2,
                    "timezone": "auto",
                }
            )
            raw = http_get_allowlisted(forecast_url, {"api.open-meteo.com"})
            data = json.loads(raw)
        except Exception as exc:  # network problems must never crash the chat
            return f"Tool failed: weather service unavailable ({type(exc).__name__})."
        current = data.get("current") or {}
        daily = data.get("daily") or {}
        code = int(current.get("weather_code", -1))
        payload = {
            "place": ", ".join(x for x in (place.get("name"), place.get("admin1"), place.get("country")) if x),
            "current": {
                "temperature_c": current.get("temperature_2m"),
                "humidity_percent": current.get("relative_humidity_2m"),
                "wind_kmh": current.get("wind_speed_10m"),
                "condition": _WEATHER_CODES.get(code, "unknown"),
            },
            "forecast": [
                {
                    "date": (daily.get("time") or [])[i] if i < len(daily.get("time") or []) else "",
                    "high_c": (daily.get("temperature_2m_max") or [])[i] if i < len(daily.get("temperature_2m_max") or []) else None,
                    "low_c": (daily.get("temperature_2m_min") or [])[i] if i < len(daily.get("temperature_2m_min") or []) else None,
                    "condition": _WEATHER_CODES.get(int((daily.get("weather_code") or [])[i]) if i < len(daily.get("weather_code") or []) else -1, "unknown"),
                }
                for i in range(min(2, len(daily.get("time") or [])))
            ],
        }
        return wrap_untrusted("weather service", payload)

    def web_search(self, query: str) -> str:
        query = str(query or "").strip()[:300]
        if not query:
            return "I need a search query."
        try:
            url = "https://html.duckduckgo.com/html/?" + urllib.parse.urlencode({"q": query})
            page = http_get_allowlisted(url, {"html.duckduckgo.com"})
            parser = _DuckParser()
            parser.feed(page)
            results = parser.results[:5]
        except Exception as exc:
            return f"Tool failed: web search unavailable ({type(exc).__name__})."
        if not results:
            return wrap_untrusted("web search", {"query": query, "results": [], "note": "No results returned."})
        return wrap_untrusted("web search", {"query": query, "results": results})

    # -- filesystem ----------------------------------------------------------
    def find_files(self, name: str = "", kind: str = "", folder: str = "") -> str:
        name = str(name or "").strip().lower()[:80]
        kind = str(kind or "").strip().lower().lstrip(".")[:12]
        folder = str(folder or "").strip()[:60]
        if folder and not re.fullmatch(r"[\w .-]+", folder, re.UNICODE):
            return "Tool failed: invalid folder name."
        roots = self._read_roots()
        if not roots:
            return "No readable folders are configured."
        found: list[tuple[float, int, str]] = []
        visited = 0
        for root in roots:
            for dirpath, dirnames, filenames in os.walk(root, topdown=True, followlinks=False):
                visited += 1
                if visited > 1500 or len(found) >= 60:
                    break
                depth = len(Path(dirpath).relative_to(root).parts)
                dirnames[:] = [
                    d
                    for d in dirnames
                    if not d.startswith(".") and d not in _SKIP_DIRS and depth < 4
                ]
                if folder and folder.lower() not in Path(dirpath).name.lower() and depth == 0:
                    # at root, only descend into matching folders when a folder filter was given
                    dirnames[:] = [d for d in dirnames if folder.lower() in d.lower()]
                for filename in filenames:
                    if len(found) >= 60:
                        break
                    low = filename.lower()
                    if is_sensitive_filename(filename):
                        continue
                    if name and name not in low:
                        continue
                    if kind and not low.endswith("." + kind):
                        continue
                    full = Path(dirpath) / filename
                    try:
                        stat = full.stat()
                    except OSError:
                        continue
                    if not full.is_file():
                        continue
                    found.append((stat.st_mtime, stat.st_size, str(full)))
            if visited > 1500 or len(found) >= 60:
                break
        if not found:
            return wrap_untrusted("file search on this computer", {"files": []})
        found.sort(reverse=True)
        rows = [
            {
                "path": path,
                "name": Path(path).name,
                "size_kb": round(size / 1024, 1),
                "modified": _dt.datetime.fromtimestamp(mtime).strftime("%d %b %Y %H:%M"),
            }
            for mtime, size, path in found[:30]
        ]
        return wrap_untrusted("file search on this computer", {"files": rows})

    def read_text_file(self, path: str, max_chars: int = 8000) -> str:
        if not path:
            return "I need a file path to read."
        target = self._allow_read(Path(str(path)))
        if target is None:
            return "I can only read files inside the configured workspace/home folders."
        if is_sensitive_filename(target.name):
            return "I won't read secret, credential or key files."
        try:
            if not target.exists() or not target.is_file():
                return f"File not found: {target.name}"
            if target.stat().st_size > 1_000_000:
                return "That file is too large to read."
            limit = max(1, min(int(max_chars or 8000), 20_000))
            with target.open("r", encoding="utf-8", errors="replace") as fh:
                content = fh.read(limit + 1)
        except (OSError, ValueError) as exc:
            return f"Tool failed: {type(exc).__name__}."
        truncated = len(content) > limit
        content = content[:limit]
        header = f"{target} (showing up to {limit} chars{', truncated' if truncated else ''}):\n"
        return wrap_untrusted("a file on this computer", header + content)

    def prepare_write_file(self, path: str, content: str) -> Any:
        raw = str(path or "").strip()
        content = str(content or "")
        if not raw:
            return "I need a file name for the note."
        if len(content) > 100_000:
            return "That note is too large (limit 100,000 characters)."
        target = self._notes_target(raw)
        if target is None:
            return "I can only write notes inside Aran's private notes folder."
        notes = self.config.notes_dir.resolve()
        rel = str(target.relative_to(notes))
        return {
            "confirm": f"I'm about to save {rel} ({len(content)} chars) in your Aran notes folder. "
            "Say yes to write it, or cancel.",
            "action": "write_file",
            "args": {"path": str(target), "content": content},
        }

    # -- dispatcher ----------------------------------------------------------
    def execute(self, name: str, args: dict[str, Any], said: str = "") -> Any:
        args = args if isinstance(args, dict) else {}
        if name == "remember":
            fact = re.sub(r"\s+", " ", str(args.get("fact", ""))).strip()[:300]
            if not _REMEMBER_ASK.search(said):
                return "Only save memories when the user explicitly asks you to remember something."
            if not fact:
                return "Nothing to remember."
            if looks_secret(fact, self.config.secret_values()):
                return "I don't store passwords, codes or keys. Keep those in a password manager."
            created = self.store.add_memory(fact)
            return f"Remembered: {fact}" if created else "I already had that saved."

        if name == "forget":
            words = str(args.get("fact", "")).strip()
            if not words or not _FORGET_ASK.search(said):
                return "Only forget things when the user asks."
            removed = self.store.forget_memory(words)
            return f"Forgot {removed} thing(s)." if removed else "I had nothing like that saved."

        if name == "recall":
            return wrap_untrusted("the user's saved notes", {"remembered": self.store.memory_facts(200)})

        if name == "set_reminder":
            text = str(args.get("text", "")).strip()[:200]
            if not _REMIND_ASK.search(said):
                return "Only set reminders when the user asks for one."
            when = parse_when(args.get("at"), args.get("in_minutes"))
            if not text or when is None:
                return "I need what to remind about and when (local 'YYYY-MM-DD HH:MM' or in_minutes)."
            if when < _dt.datetime.now() - _dt.timedelta(minutes=1):
                return f"{when:%Y-%m-%d %H:%M} is in the past. Ask the user for the right time."
            self.store.add_reminder(when.timestamp(), text)
            return f"Reminder set for {when:%A %d %B, %I:%M %p}: {text}"

        if name == "list_reminders":
            rows = []
            for item in self.store.list_reminders():
                when = _dt.datetime.fromtimestamp(item["due"])
                rows.append({"id": item["id"], "when": when.strftime("%Y-%m-%d %H:%M"), "text": item["text"]})
            return wrap_untrusted("the user's reminders", {"reminders": rows})

        if name == "cancel_reminder":
            key = str(args.get("id_or_text", "")).strip()
            if not key:
                return "Give me a reminder id or some words from it."
            removed = self.store.cancel_reminder(key)
            return f"Cancelled {removed} reminder(s)." if removed else "No matching reminder."

        if name == "get_weather":
            return self.get_weather(str(args.get("location", "")))

        if name == "web_search":
            return self.web_search(str(args.get("query", "")))

        if name == "calculate":
            try:
                return calculate(str(args.get("expression", "")))
            except ValueError as exc:
                return f"I couldn't calculate that: {exc}"

        if name == "find_files":
            return self.find_files(
                str(args.get("name", "")), str(args.get("kind", "")), str(args.get("folder", ""))
            )

        if name == "read_text_file":
            return self.read_text_file(str(args.get("path", "")), int(args.get("max_chars") or 8000))

        if name == "write_file":
            if not _WRITE_ASK.search(said):
                return "Only prepare files when the user asks you to write something."
            return self.prepare_write_file(str(args.get("path", "")), str(args.get("content", "")))

        if name == "system_info":
            try:
                usage = shutil.disk_usage(str(Path.home()))
                info = {
                    "platform": platform.platform(),
                    "python": sys.version.split()[0],
                    "cpu_count": os.cpu_count(),
                    "home_disk_free_gb": round(usage.free / (1024**3), 1),
                    "local_time": _dt.datetime.now().strftime("%A %d %B %Y, %I:%M %p"),
                }
            except OSError:
                info = {"platform": platform.platform(), "python": sys.version.split()[0]}
            return wrap_untrusted("system information", info)

        return f"Unknown tool {name}"

    def approve(self, action: str, args: dict[str, Any]) -> str:
        """Execute an action the user explicitly approved."""
        if action == "write_file":
            target = self._notes_target(str(args.get("path", "")))
            if target is None:
                return "I refused to write outside Aran's notes folder."
            content = str(args.get("content", ""))
            try:
                target.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
                target.write_text(content, encoding="utf-8")
            except OSError as exc:
                return f"I couldn't write that file: {type(exc).__name__}."
            return f"Wrote {target.name} ({len(content)} chars) in your Aran notes folder."
        return f"Unknown approved action: {action}"
