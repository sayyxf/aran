"""SQLite persistence: memory facts, reminders, action log and approvals."""

from __future__ import annotations

import json
import sqlite3
import threading
import time
from pathlib import Path
from typing import Any


class Store:
    def __init__(self, db_path: Path | str) -> None:
        self.db_path = str(db_path)
        Path(self.db_path).parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(self.db_path, timeout=10, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        with self._lock:
            self._conn.executescript(
                """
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
                """
            )
            self._conn.commit()

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    # -- memory --------------------------------------------------------------
    def add_memory(self, fact: str, *, limit: int = 200) -> bool:
        with self._lock, self._conn:
            cur = self._conn.execute(
                "INSERT OR IGNORE INTO memory (fact, ts) VALUES (?, ?)", (fact, time.time())
            )
            if cur.rowcount:
                self._conn.execute(
                    "DELETE FROM memory WHERE id <= (SELECT MAX(id) - ? FROM memory)", (limit,)
                )
            return bool(cur.rowcount)

    def list_memory(self, limit: int = 200) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute(
                "SELECT id, fact, ts FROM memory ORDER BY id ASC LIMIT ?", (limit,)
            ).fetchall()
        return [dict(r) for r in rows]

    def memory_facts(self, limit: int = 40) -> list[str]:
        return [m["fact"] for m in self.list_memory(limit=limit)]

    def forget_memory(self, words: str) -> int:
        with self._lock, self._conn:
            cur = self._conn.execute("DELETE FROM memory WHERE fact LIKE ?", (f"%{words}%",))
            return cur.rowcount

    def delete_memory_id(self, memory_id: int) -> bool:
        with self._lock, self._conn:
            cur = self._conn.execute("DELETE FROM memory WHERE id = ?", (memory_id,))
            return bool(cur.rowcount)

    # -- reminders -----------------------------------------------------------
    def add_reminder(self, due: float, text: str) -> int:
        with self._lock, self._conn:
            cur = self._conn.execute(
                "INSERT INTO reminders (due, text) VALUES (?, ?)", (due, text)
            )
            return int(cur.lastrowid)

    def list_reminders(self, *, include_done: bool = False) -> list[dict[str, Any]]:
        q = "SELECT id, due, text, done, notified FROM reminders"
        if not include_done:
            q += " WHERE done = 0"
        q += " ORDER BY due ASC LIMIT 200"
        with self._lock:
            rows = self._conn.execute(q).fetchall()
        return [dict(r) for r in rows]

    def cancel_reminder(self, key: str) -> int:
        with self._lock, self._conn:
            if key.isdigit():
                cur = self._conn.execute(
                    "UPDATE reminders SET done = 1 WHERE done = 0 AND id = ?", (int(key),)
                )
            else:
                cur = self._conn.execute(
                    "UPDATE reminders SET done = 1 WHERE done = 0 AND text LIKE ?",
                    (f"%{key}%",),
                )
            return cur.rowcount

    def due_reminders(self, now: float | None = None) -> list[dict[str, Any]]:
        now = time.time() if now is None else now
        with self._lock, self._conn:
            rows = self._conn.execute(
                "SELECT id, due, text FROM reminders WHERE done = 0 AND notified = 0 AND due <= ? "
                "ORDER BY due ASC",
                (now,),
            ).fetchall()
            if rows:
                ids = [r["id"] for r in rows]
                marks = ",".join("?" for _ in ids)
                self._conn.execute(
                    f"UPDATE reminders SET notified = 1, done = 1 WHERE id IN ({marks})", ids
                )
        return [dict(r) for r in rows]

    # -- action log ----------------------------------------------------------
    def log_action(
        self, channel: str, tool: str, args: Any, result: str, *, limit: int = 5000
    ) -> None:
        args_text = args if isinstance(args, str) else json.dumps(args, ensure_ascii=False, default=str)
        row = (time.time(), channel[:120], tool[:80], args_text[:500], str(result)[:500])
        with self._lock, self._conn:
            self._conn.execute(
                "INSERT INTO actions (ts, channel, tool, args, result) VALUES (?,?,?,?,?)", row
            )
            self._conn.execute(
                "DELETE FROM actions WHERE id <= (SELECT MAX(id) - ? FROM actions)", (limit,)
            )

    def recent_actions(self, limit: int = 100) -> list[dict[str, Any]]:
        limit = max(1, min(int(limit), 500))
        with self._lock:
            rows = self._conn.execute(
                "SELECT id, ts, channel, tool, args, result FROM actions ORDER BY id DESC LIMIT ?",
                (limit,),
            ).fetchall()
        return [dict(r) for r in rows]

    # -- approvals -----------------------------------------------------------
    def create_approval(
        self,
        approval_id: str,
        conversation_id: str,
        action: str,
        args: dict[str, Any],
        description: str,
    ) -> dict[str, Any]:
        with self._lock, self._conn:
            self._conn.execute(
                "INSERT INTO approvals (id, conversation_id, created, action, args, description) "
                "VALUES (?,?,?,?,?,?)",
                (
                    approval_id,
                    conversation_id,
                    time.time(),
                    action,
                    json.dumps(args, ensure_ascii=False),
                    description,
                ),
            )
        return self.get_approval(approval_id)  # type: ignore[return-value]

    def _row_to_approval(self, row: sqlite3.Row) -> dict[str, Any]:
        item = dict(row)
        try:
            item["args"] = json.loads(item.get("args") or "{}")
        except json.JSONDecodeError:
            item["args"] = {}
        return item

    def get_approval(self, approval_id: str) -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM approvals WHERE id = ?", (approval_id,)
            ).fetchone()
        return self._row_to_approval(row) if row else None

    def pending_approval(self, conversation_id: str) -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM approvals WHERE conversation_id = ? AND status = 'pending' "
                "ORDER BY created DESC LIMIT 1",
                (conversation_id,),
            ).fetchone()
        return self._row_to_approval(row) if row else None

    def list_pending_approvals(self) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute(
                "SELECT * FROM approvals WHERE status = 'pending' ORDER BY created ASC"
            ).fetchall()
        return [self._row_to_approval(r) for r in rows]

    def resolve_approval(self, approval_id: str, status: str) -> bool:
        if status not in {"approved", "denied", "discarded"}:
            raise ValueError("invalid approval status")
        with self._lock, self._conn:
            cur = self._conn.execute(
                "UPDATE approvals SET status = ? WHERE id = ? AND status = 'pending'",
                (status, approval_id),
            )
            return bool(cur.rowcount)

    def count_pending(self) -> int:
        with self._lock:
            row = self._conn.execute(
                "SELECT COUNT(*) AS n FROM approvals WHERE status = 'pending'"
            ).fetchone()
        return int(row["n"]) if row else 0
