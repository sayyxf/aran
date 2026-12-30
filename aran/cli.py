"""Command line interface for Aran: serve (default), ask, doctor, init."""

from __future__ import annotations

import argparse
import os
import sys
from pathlib import Path

from .brain import AranBrain
from .config import (
    VERSION,
    check_bind_safety,
    get_home,
    load_config,
    write_default_config,
)
from .engine import EngineRouter
from .server import STATIC_DIR, serve
from .store import Store


def _cmd_serve(args: argparse.Namespace) -> int:
    config = load_config()
    if args.host is not None:
        config.host = args.host
    if args.port is not None:
        config.port = args.port
    check_bind_safety(config.host, config.api_key)
    serve(config)
    return 0


def _cmd_ask(args: argparse.Namespace) -> int:
    config = load_config()
    question = " ".join(args.question).strip()
    if not question:
        print("Usage: aran ask \"your question\"", file=sys.stderr)
        return 2
    brain = AranBrain(config)
    messages = [{"role": "user", "content": question}]
    try:
        for item in brain.reply_events("cli", messages):
            if isinstance(item, str):
                print(item, end="", flush=True)
        print()
        if brain.store.pending_approval("cli") is not None:
            print("(A pending action needs approval: use the HUD or the /v1/approvals API.)")
    finally:
        brain.store.close()
    return 0


def _cmd_doctor(_args: argparse.Namespace) -> int:
    print(f"Aran {VERSION} doctor")
    print(f"  home: {get_home()}")
    ok = True
    if sys.version_info >= (3, 11):
        print(f"  [ok] Python {sys.version.split()[0]}")
    else:
        ok = False
        print(f"  [fail] Python {sys.version.split()[0]} (need 3.11+)")
    try:
        config = load_config()
        print(f"  [ok] config loaded ({config.config_path})" if config.config_path.exists() else "  [ok] default config (no config.toml yet — run `aran init`)")
    except Exception as exc:
        print(f"  [fail] config: {exc}")
        return 1
    try:
        config.ensure_dirs()
        probe = config.home / ".write-test"
        probe.write_text("ok", encoding="utf-8")
        probe.unlink()
        print(f"  [ok] data directory writable: {config.home}")
    except Exception as exc:
        print(f"  [fail] data directory: {exc}")
        ok = False
    try:
        store = Store(config.db_path)
        brain = AranBrain(config, store=store)
        print(f"  [ok] database ready ({len(store.list_memory())} facts, {store.count_pending()} pending approvals)")
        print(f"  [ok] tools: {', '.join(sorted(brain.toolbox.names()))}")
        store.close()
    except Exception as exc:
        print(f"  [fail] database/brain: {exc}")
        ok = False
    try:
        router = EngineRouter(config)
        providers = router.providers_status(check_health=True)
        if not providers:
            print("  [warn] no model providers configured — offline instant commands still work")
        for item in providers:
            state = "ok" if item.get("healthy") else "unreachable"
            print(
                f"  [{'ok' if item.get('healthy') else 'warn'}] provider {item.get('name')}: "
                f"{item.get('model')} @ {item.get('base_url')} ({state})"
            )
    except Exception as exc:
        print(f"  [warn] engine check: {exc}")
    if not (STATIC_DIR / "index.html").is_file():
        print("  [fail] HUD static files missing")
        ok = False
    else:
        print("  [ok] HUD static files present")
    if config.api_key:
        print("  [ok] API key set for /v1 routes")
    print("doctor:", "ready" if ok else "problems found")
    return 0 if ok else 1


def _cmd_init(args: argparse.Namespace) -> int:
    config_path = get_home() / "config.toml"
    created = write_default_config(config_path, force=args.force)
    if created:
        print(f"Wrote default config to {config_path}")
        print("Edit it to point at your cloud gateway/Ollama, then run: aran serve")
    else:
        print(f"Config already exists at {config_path} (use --force to overwrite)")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="aran", description="Aran — local-first personal AI assistant"
    )
    parser.add_argument("--version", action="version", version=f"Aran {VERSION}")
    sub = parser.add_subparsers(dest="command")

    p_serve = sub.add_parser("serve", help="run the HUD + local API server (default)")
    p_serve.add_argument("--host", default=None, help="bind host (default 127.0.0.1)")
    p_serve.add_argument("--port", type=int, default=None, help="bind port (default 8765)")
    p_serve.set_defaults(func=_cmd_serve)

    p_ask = sub.add_parser("ask", help="ask one question and print the answer")
    p_ask.add_argument("question", nargs="+")
    p_ask.set_defaults(func=_cmd_ask)

    p_doctor = sub.add_parser("doctor", help="check configuration, database and providers")
    p_doctor.set_defaults(func=_cmd_doctor)

    p_init = sub.add_parser("init", help="write the default config.toml")
    p_init.add_argument("--force", action="store_true")
    p_init.set_defaults(func=_cmd_init)
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if not getattr(args, "command", None):
        args = parser.parse_args(["serve"])
    return int(args.func(args) or 0)


if __name__ == "__main__":
    raise SystemExit(main())
