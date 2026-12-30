"""Configuration for Aran — a local-first personal AI assistant.

Aran is an independent, clean-room implementation inspired by the architecture
documented in docs/REVERSE_ENGINEERING.md. It uses only the Python standard
library so it runs anywhere Python 3.11+ is available.
"""

from __future__ import annotations

import os
import tomllib
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

APP_NAME = "Aran"
VERSION = "0.1.0"


def get_home() -> Path:
    """Data/config directory. Override with ARAN_HOME (useful for tests)."""
    return Path(os.environ.get("ARAN_HOME", str(Path.home() / ".aran"))).expanduser()


DEFAULT_CONFIG_TOML = """\
# Aran configuration — created by `aran init`
# Keys may also be provided through environment variables (see README).

[server]
host = "127.0.0.1"
port = 8765
# api_key = ""   # required if you bind to a non-loopback address

[assistant]
name = "Aran"
wake_word = "aran"
call_me = "boss"
# creator = ""   # kept on this machine only; never sent to a model
# workspace = "~"  # root folder the file tools may read

[cloud]
# Any OpenAI-compatible endpoint (OmniRoute, OpenRouter, OpenAI, vLLM...)
base_url = "http://127.0.0.1:20128/v1"
model = "aran-free"
api_key = ""

[local]
# Ollama's OpenAI-compatible endpoint, used when the cloud provider fails.
enabled = true
base_url = "http://127.0.0.1:11434/v1"
model = "qwen3.5:2b"

[limits]
max_tool_rounds = 8
max_tokens = 700
timeout_seconds = 60
"""


@dataclass
class ProviderConfig:
    name: str = "cloud"
    base_url: str = "http://127.0.0.1:20128/v1"
    model: str = "aran-free"
    api_key: str = ""
    enabled: bool = True
    timeout: float = 60.0
    max_tokens: int = 700
    reasoning_effort: str = "none"

    def clean_base_url(self) -> str:
        return self.base_url.rstrip("/")

    def public_dict(self) -> dict[str, Any]:
        """Safe description for the HUD/API — never includes the API key."""
        return {
            "name": self.name,
            "base_url": self.clean_base_url(),
            "model": self.model,
            "enabled": self.enabled,
            "has_api_key": bool(self.api_key),
        }


@dataclass
class Config:
    home: Path
    host: str = "127.0.0.1"
    port: int = 8765
    api_key: str = ""
    assistant_name: str = "Aran"
    wake_word: str = "aran"
    call_me: str = "boss"
    creator: str = ""
    workspace: str = "~"
    cloud: ProviderConfig = field(
        default_factory=lambda: ProviderConfig(
            name="cloud",
            base_url="http://127.0.0.1:20128/v1",
            model="aran-free",
            reasoning_effort="none",
        )
    )
    local: ProviderConfig = field(
        default_factory=lambda: ProviderConfig(
            name="local",
            base_url="http://127.0.0.1:11434/v1",
            model="qwen3.5:2b",
            api_key="",
            reasoning_effort="",
        )
    )
    max_tool_rounds: int = 8
    max_tokens: int = 700
    timeout_seconds: float = 60.0

    # -- paths ---------------------------------------------------------------
    @property
    def data_dir(self) -> Path:
        return self.home

    @property
    def db_path(self) -> Path:
        return self.home / "aran.db"

    @property
    def notes_dir(self) -> Path:
        return self.home / "notes"

    @property
    def config_path(self) -> Path:
        return self.home / "config.toml"

    @property
    def keys_path(self) -> Path:
        return self.home / "keys.env"

    def workspace_path(self) -> Path:
        return Path(self.workspace).expanduser().resolve()

    def ensure_dirs(self) -> None:
        self.home.mkdir(parents=True, exist_ok=True, mode=0o700)
        self.notes_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
        try:
            os.chmod(self.home, 0o700)
        except OSError:
            pass

    def secret_values(self) -> list[str]:
        values = {self.api_key, self.cloud.api_key, self.local.api_key}
        values.update(read_keys_file(self.keys_path).values())
        return sorted((v for v in values if v and len(v) >= 6), key=len, reverse=True)

    def providers(self) -> list[ProviderConfig]:
        items = [self.cloud]
        if self.local.enabled:
            items.append(self.local)
        return [p for p in items if p.enabled and p.base_url and p.model]


def read_keys_file(path: Path) -> dict[str, str]:
    """Read simple KEY=VALUE lines from keys.env without executing anything."""
    out: dict[str, str] = {}
    try:
        text = path.read_text(encoding="utf-8")
    except OSError:
        return out
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        key, value = key.strip(), value.strip().strip('"').strip("'")
        if key:
            out[key] = value
    return out


def _merge_provider(defaults: ProviderConfig, raw: dict[str, Any], name: str) -> ProviderConfig:
    return ProviderConfig(
        name=name,
        base_url=str(raw.get("base_url", defaults.base_url)),
        model=str(raw.get("model", defaults.model)),
        api_key=str(raw.get("api_key", defaults.api_key) or ""),
        enabled=bool(raw.get("enabled", defaults.enabled)),
        timeout=float(raw.get("timeout", defaults.timeout)),
        max_tokens=int(raw.get("max_tokens", defaults.max_tokens)),
        reasoning_effort=str(raw.get("reasoning_effort", defaults.reasoning_effort)),
    )


def load_config(path: Path | None = None) -> Config:
    """Load config.toml (if present), then apply environment overrides."""
    home = get_home()
    cfg_path = path or (home / "config.toml")
    raw: dict[str, Any] = {}
    if cfg_path.exists():
        try:
            with cfg_path.open("rb") as fh:
                data = tomllib.load(fh)
            if isinstance(data, dict):
                raw = data
        except (OSError, tomllib.TOMLDecodeError) as exc:
            raise ValueError(f"Cannot read {cfg_path}: {exc}") from exc

    cfg = Config(home=home)
    server = raw.get("server", {}) if isinstance(raw.get("server"), dict) else {}
    assistant = raw.get("assistant", {}) if isinstance(raw.get("assistant"), dict) else {}
    cloud = raw.get("cloud", {}) if isinstance(raw.get("cloud"), dict) else {}
    local = raw.get("local", {}) if isinstance(raw.get("local"), dict) else {}
    limits = raw.get("limits", {}) if isinstance(raw.get("limits"), dict) else {}

    cfg.host = str(server.get("host", cfg.host))
    cfg.port = int(server.get("port", cfg.port))
    cfg.api_key = str(server.get("api_key", cfg.api_key) or "")
    cfg.assistant_name = str(assistant.get("name", cfg.assistant_name))
    cfg.wake_word = str(assistant.get("wake_word", cfg.wake_word))
    cfg.call_me = str(assistant.get("call_me", cfg.call_me))
    cfg.creator = str(assistant.get("creator", cfg.creator) or "")
    cfg.workspace = str(assistant.get("workspace", cfg.workspace) or "~")
    cfg.cloud = _merge_provider(cfg.cloud, cloud, "cloud")
    cfg.local = _merge_provider(cfg.local, local, "local")
    cfg.max_tool_rounds = max(1, min(int(limits.get("max_tool_rounds", cfg.max_tool_rounds)), 24))
    cfg.max_tokens = max(64, min(int(limits.get("max_tokens", cfg.max_tokens)), 8192))
    cfg.timeout_seconds = max(2.0, float(limits.get("timeout_seconds", cfg.timeout_seconds)))
    cfg.cloud.timeout = cfg.cloud.timeout or cfg.timeout_seconds
    cfg.local.timeout = cfg.local.timeout or cfg.timeout_seconds

    # keys.env fills in missing provider keys (never overrides config/env).
    keys = read_keys_file(cfg.keys_path)
    if not cfg.cloud.api_key:
        cfg.cloud.api_key = keys.get("ARAN_CLOUD_API_KEY") or keys.get("OPENAI_API_KEY", "")
    if not cfg.api_key:
        cfg.api_key = keys.get("ARAN_API_KEY", "")

    # Environment overrides.
    cfg.host = os.environ.get("ARAN_HOST", cfg.host)
    try:
        cfg.port = int(os.environ.get("ARAN_PORT", str(cfg.port)))
    except ValueError:
        pass
    cfg.api_key = os.environ.get("ARAN_API_KEY", cfg.api_key)
    if "ARAN_CLOUD_URL" in os.environ:
        cfg.cloud.base_url = os.environ["ARAN_CLOUD_URL"]
    if "ARAN_CLOUD_MODEL" in os.environ:
        cfg.cloud.model = os.environ["ARAN_CLOUD_MODEL"]
    if "ARAN_CLOUD_KEY" in os.environ:
        cfg.cloud.api_key = os.environ["ARAN_CLOUD_KEY"]
    if "ARAN_LOCAL_URL" in os.environ:
        cfg.local.base_url = os.environ["ARAN_LOCAL_URL"]
    if "ARAN_LOCAL_MODEL" in os.environ:
        cfg.local.model = os.environ["ARAN_LOCAL_MODEL"]
    if os.environ.get("ARAN_NO_LOCAL", "").lower() in {"1", "true", "yes"}:
        cfg.local.enabled = False
    if "ARAN_WORKSPACE" in os.environ:
        cfg.workspace = os.environ["ARAN_WORKSPACE"]
    if "ARAN_CALL_ME" in os.environ:
        cfg.call_me = os.environ["ARAN_CALL_ME"]

    # API keys in the environment are also used for redaction.
    if not cfg.cloud.api_key:
        cfg.cloud.api_key = os.environ.get("ARAN_CLOUD_KEY", "")
    return cfg


def is_loopback_host(host: str) -> bool:
    import ipaddress

    if host in ("localhost", ""):
        return True
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return False


def check_bind_safety(host: str, api_key: str) -> None:
    """Refuse to expose the assistant on a network without an API key."""
    if not is_loopback_host(host) and not api_key:
        raise SystemExit(
            f"Refusing to bind to {host!r} without an API key. "
            "Set ARAN_API_KEY (or [server] api_key) first."
        )


def write_default_config(cfg_path: Path, *, force: bool = False) -> bool:
    if cfg_path.exists() and not force:
        return False
    cfg_path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    cfg_path.write_text(DEFAULT_CONFIG_TOML, encoding="utf-8")
    try:
        os.chmod(cfg_path, 0o600)
    except OSError:
        pass
    return True
