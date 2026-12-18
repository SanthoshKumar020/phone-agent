#!/usr/bin/env python3
"""
MACHI AI — backend (stdlib only; FastAPI not required).

Device registry + task queue backed by SQLite. This is the rendezvous
point when phone and PC are not on the same LAN:

  controller (admin token) --POST /tasks-->  backend  <--poll-- PC agent
  PC agent --PATCH /tasks/{id} {status, result}--> backend

Auth model:
  * Admin/controller token: set MACHI_BACKEND_ADMIN_TOKEN, or one is
    generated and printed once at startup. Only its SHA-256 hash is kept.
  * Pairing codes: admin mints one (POST /pairing-codes); a device
    registers with it (POST /devices) and gets its own bearer token.
    Pairing codes and device tokens are stored ONLY as SHA-256 hashes.
  * A device token can see/complete only its own tasks.
  * No unauthenticated access except a bare GET /health.

Safety: tasks asking for delete / payment / OTP / password / PIN are
rejected at queue time, before they ever reach a PC. The Windows agent
enforces the same rules again on its side (defence in depth).

Run:  python machi_backend.py            # port 8766, ./machi_backend.sqlite3
      MACHI_BACKEND_ADMIN_TOKEN=... python machi_backend.py --port 8766
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
import re
import secrets
import sqlite3
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

DEFAULT_PORT = 8766
PAIRING_TTL_SECONDS = 600
MAX_BODY_BYTES = 64 * 1024

SENSITIVE_RE = re.compile(
    r"\b(otp|one[- ]?time (?:password|code)|password|passwd|pin|cvv|"
    r"pay|payment|transfer money|send money|bank|upi|card number)\b",
    re.IGNORECASE)
DELETE_RE = re.compile(
    r"\b(delete|remove|erase|wipe|format|uninstall|delete pannu|azhichi)\b",
    re.IGNORECASE)
CONFIRM_INTENTS_RE = re.compile(
    r"^(create|make)\s+(a\s+)?folder\b|^rename\b|^move\b|^copy\b|"
    r"\b(close|quit)\b.*\b(chrome|vscode|notepad|explorer|firefox|edge)\b|"
    r"\b(chrome|vscode|notepad|explorer|firefox|edge)\b.*\bclose\b",
    re.IGNORECASE)


def sha256_hex(value: str) -> str:
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


class Backend:
    """SQLite-backed registry + queue. Thread-safe via a single lock."""

    def __init__(self, db_path: str | Path = ":memory:",
                 admin_token: str | None = None):
        self.db_path = str(db_path)
        self._lock = threading.Lock()
        self._conn = sqlite3.connect(self.db_path, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._init_schema()
        # Admin token: explicit > env > generated (returned for printing).
        self.generated_admin_token: str | None = None
        token = admin_token or os.environ.get("MACHI_BACKEND_ADMIN_TOKEN")
        if not token:
            token = secrets.token_urlsafe(32)
            self.generated_admin_token = token
        self._admin_hash = sha256_hex(token)

    # -- schema ------------------------------------------------------------
    def _init_schema(self) -> None:
        with self._lock, self._conn:
            self._conn.executescript("""
                CREATE TABLE IF NOT EXISTS devices (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    platform TEXT NOT NULL DEFAULT '',
                    token_hash TEXT NOT NULL,
                    created_at REAL NOT NULL,
                    last_seen REAL
                );
                CREATE TABLE IF NOT EXISTS pairing_codes (
                    code_hash TEXT PRIMARY KEY,
                    expires_at REAL NOT NULL,
                    used_at REAL
                );
                CREATE TABLE IF NOT EXISTS tasks (
                    id TEXT PRIMARY KEY,
                    device_id TEXT NOT NULL REFERENCES devices(id),
                    text TEXT NOT NULL,
                    confirm INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL DEFAULT 'queued',
                    result TEXT,
                    created_at REAL NOT NULL,
                    updated_at REAL NOT NULL
                );
            """)

    # -- auth --------------------------------------------------------------
    def is_admin(self, token: str | None) -> bool:
        return bool(token) and hmac.compare_digest(
            sha256_hex(token), self._admin_hash)

    def device_for_token(self, token: str | None) -> dict | None:
        if not token:
            return None
        candidate = sha256_hex(token)
        with self._lock:
            rows = self._conn.execute(
                "SELECT * FROM devices").fetchall()
        for row in rows:
            if hmac.compare_digest(candidate, row["token_hash"]):
                return self._public_device(row)
        return None

    @staticmethod
    def _public_device(row: sqlite3.Row) -> dict:
        return {"id": row["id"], "name": row["name"],
                "platform": row["platform"],
                "created_at": row["created_at"],
                "last_seen": row["last_seen"]}

    # -- pairing / devices -------------------------------------------------
    def create_pairing_code(self) -> dict:
        code = f"{secrets.randbelow(1_000_000):06d}"
        expires = time.time() + PAIRING_TTL_SECONDS
        with self._lock, self._conn:
            self._conn.execute(
                "INSERT OR REPLACE INTO pairing_codes VALUES (?, ?, NULL)",
                (sha256_hex(code), expires))
        return {"ok": True, "pairing_code": code, "expires_at": expires,
                "note": "single-use, 10 minutes; only its hash is stored"}

    def register_device(self, name: str, platform_name: str,
                        pairing_code: str) -> dict:
        if not name.strip():
            return {"ok": False, "error": "device name required"}
        code_hash = sha256_hex(str(pairing_code).strip())
        with self._lock, self._conn:
            row = self._conn.execute(
                "SELECT * FROM pairing_codes WHERE code_hash = ?",
                (code_hash,)).fetchone()
            if row is None or row["used_at"] is not None \
                    or time.time() > row["expires_at"]:
                return {"ok": False,
                        "error": "invalid, used, or expired pairing code"}
            self._conn.execute(
                "UPDATE pairing_codes SET used_at = ? WHERE code_hash = ?",
                (time.time(), code_hash))
            device_id = secrets.token_hex(8)
            token = secrets.token_urlsafe(32)
            now = time.time()
            self._conn.execute(
                "INSERT INTO devices VALUES (?, ?, ?, ?, ?, ?)",
                (device_id, name.strip(), platform_name or "",
                 sha256_hex(token), now, now))
        return {"ok": True, "device_id": device_id, "token": token,
                "note": "store this token on the device; shown once"}

    def list_devices(self) -> list[dict]:
        with self._lock:
            rows = self._conn.execute(
                "SELECT * FROM devices ORDER BY created_at").fetchall()
        return [self._public_device(r) for r in rows]

    def touch_device(self, device_id: str) -> None:
        with self._lock, self._conn:
            self._conn.execute(
                "UPDATE devices SET last_seen = ? WHERE id = ?",
                (time.time(), device_id))

    # -- tasks -------------------------------------------------------------
    def create_task(self, device_id: str, text: str,
                    confirm: bool = False) -> dict:
        text = (text or "").strip()
        if not text:
            return {"ok": False, "error": "task text required"}
        if SENSITIVE_RE.search(text):
            return {"ok": False, "refused": True,
                    "error": "payment / OTP / password / PIN tasks are "
                             "never queued; the human does those steps"}
        if DELETE_RE.search(text):
            return {"ok": False, "refused": True,
                    "error": "delete tasks are never queued"}
        if CONFIRM_INTENTS_RE.search(text) and not confirm:
            return {"ok": False, "confirm_required": True,
                    "error": "this changes things on the PC; re-send "
                             "with \"confirm\": true"}
        with self._lock, self._conn:
            device = self._conn.execute(
                "SELECT id FROM devices WHERE id = ?",
                (device_id,)).fetchone()
            if device is None:
                return {"ok": False, "error": "unknown device_id"}
            task_id = secrets.token_hex(8)
            now = time.time()
            self._conn.execute(
                "INSERT INTO tasks VALUES (?, ?, ?, ?, 'queued', NULL, ?, ?)",
                (task_id, device_id, text, 1 if confirm else 0, now, now))
        return {"ok": True, "task": self.get_task(task_id)}

    @staticmethod
    def _public_task(row: sqlite3.Row) -> dict:
        return {"id": row["id"], "device_id": row["device_id"],
                "text": row["text"], "confirm": bool(row["confirm"]),
                "status": row["status"],
                "result": json.loads(row["result"]) if row["result"] else None,
                "created_at": row["created_at"],
                "updated_at": row["updated_at"]}

    def get_task(self, task_id: str) -> dict | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM tasks WHERE id = ?", (task_id,)).fetchone()
        return self._public_task(row) if row else None

    def list_tasks(self, device_id: str | None = None,
                   status: str | None = None) -> list[dict]:
        query, params = "SELECT * FROM tasks WHERE 1=1", []
        if device_id:
            query += " AND device_id = ?"
            params.append(device_id)
        if status:
            query += " AND status = ?"
            params.append(status)
        query += " ORDER BY created_at"
        with self._lock:
            rows = self._conn.execute(query, params).fetchall()
        return [self._public_task(r) for r in rows]

    def update_task(self, task_id: str, status: str,
                    result: dict | None = None) -> dict:
        if status not in ("queued", "running", "done", "failed"):
            return {"ok": False, "error": "status must be queued, running, "
                                          "done, or failed"}
        with self._lock, self._conn:
            cur = self._conn.execute(
                "UPDATE tasks SET status = ?, result = ?, updated_at = ? "
                "WHERE id = ?",
                (status, json.dumps(result) if result is not None else None,
                 time.time(), task_id))
            if cur.rowcount == 0:
                return {"ok": False, "error": "unknown task id"}
        return {"ok": True, "task": self.get_task(task_id)}


# --------------------------------------------------------------------------
# HTTP server
# --------------------------------------------------------------------------

def make_handler(backend: Backend):
    class Handler(BaseHTTPRequestHandler):
        server_version = "MachiBackend/1.0"

        def log_message(self, fmt, *args):
            sys.stderr.write("[machi-backend] " + (fmt % args) + "\n")

        def _send(self, code: int, payload: dict) -> None:
            body = json.dumps(payload).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def _body(self) -> dict:
            length = int(self.headers.get("Content-Length") or 0)
            if length > MAX_BODY_BYTES:
                return {}
            raw = self.rfile.read(length) if length else b"{}"
            try:
                data = json.loads(raw or b"{}")
                return data if isinstance(data, dict) else {}
            except Exception:
                return {}

        def _token(self) -> str:
            header = self.headers.get("Authorization", "")
            if header.lower().startswith("bearer "):
                return header[7:].strip()
            return self.headers.get("X-Machi-Token", "").strip()

        def _admin_or_401(self) -> bool:
            if backend.is_admin(self._token()):
                return True
            self._send(401, {"ok": False, "error": "admin token required"})
            return False

        # -- routes --------------------------------------------------------
        def do_GET(self):
            parsed = urlparse(self.path)
            qs = parse_qs(parsed.query)
            if parsed.path == "/health":
                return self._send(200, {"ok": True,
                                        "service": "machi-backend"})
            if parsed.path == "/devices":
                if not self._admin_or_401():
                    return
                return self._send(200, {"ok": True,
                                        "devices": backend.list_devices()})
            if parsed.path == "/devices/me":
                device = backend.device_for_token(self._token())
                if not device:
                    return self._send(401, {"ok": False,
                                            "error": "device token required"})
                backend.touch_device(device["id"])
                return self._send(200, {"ok": True, "device": device})
            if parsed.path == "/tasks":
                status = (qs.get("status") or [None])[0]
                if backend.is_admin(self._token()):
                    device_id = (qs.get("device_id") or [None])[0]
                    return self._send(200, {"ok": True, "tasks":
                                            backend.list_tasks(device_id,
                                                               status)})
                device = backend.device_for_token(self._token())
                if device:  # a device only ever sees its own queue
                    backend.touch_device(device["id"])
                    return self._send(200, {"ok": True, "tasks":
                                            backend.list_tasks(device["id"],
                                                               status)})
                return self._send(401, {"ok": False,
                                        "error": "admin or device token required"})
            m = re.match(r"^/tasks/([A-Za-z0-9]+)$", parsed.path)
            if m:
                task = backend.get_task(m.group(1))
                if not task:
                    return self._send(404, {"ok": False,
                                            "error": "unknown task id"})
                if backend.is_admin(self._token()):
                    return self._send(200, {"ok": True, "task": task})
                device = backend.device_for_token(self._token())
                if device and device["id"] == task["device_id"]:
                    return self._send(200, {"ok": True, "task": task})
                return self._send(403, {"ok": False, "error": "not your task"})
            return self._send(404, {"ok": False, "error": "not found"})

        def do_POST(self):
            parsed = urlparse(self.path)
            data = self._body()
            if parsed.path == "/pairing-codes":
                if not self._admin_or_401():
                    return
                return self._send(201, backend.create_pairing_code())
            if parsed.path == "/devices":
                result = backend.register_device(
                    str(data.get("name", "")),
                    str(data.get("platform", "")),
                    str(data.get("pairing_code", "")))
                return self._send(201 if result["ok"] else 401, result)
            if parsed.path == "/tasks":
                if not self._admin_or_401():
                    return
                result = backend.create_task(
                    str(data.get("device_id", "")),
                    str(data.get("text", "")),
                    confirm=bool(data.get("confirm")))
                code = 201 if result["ok"] else 400
                return self._send(code, result)
            return self._send(404, {"ok": False, "error": "not found"})

        def do_PATCH(self):
            parsed = urlparse(self.path)
            m = re.match(r"^/tasks/([A-Za-z0-9]+)$", parsed.path)
            if not m:
                return self._send(404, {"ok": False, "error": "not found"})
            task = backend.get_task(m.group(1))
            if not task:
                return self._send(404, {"ok": False,
                                        "error": "unknown task id"})
            device = backend.device_for_token(self._token())
            if not (backend.is_admin(self._token()) or
                    (device and device["id"] == task["device_id"])):
                return self._send(403, {"ok": False,
                                        "error": "only the owning device "
                                                 "(or admin) updates a task"})
            data = self._body()
            result = backend.update_task(
                m.group(1), str(data.get("status", "")),
                data.get("result") if isinstance(data.get("result"), dict)
                else None)
            return self._send(200 if result["ok"] else 400, result)

    return Handler


def serve(host: str = "0.0.0.0", port: int = DEFAULT_PORT,
          db_path: str | Path = "machi_backend.sqlite3",
          admin_token: str | None = None) -> ThreadingHTTPServer:
    backend = Backend(db_path, admin_token=admin_token)
    server = ThreadingHTTPServer((host, port), make_handler(backend))
    print("=" * 56)
    print("  MACHI AI backend (device registry + task queue)")
    print(f"  Listening on http://{host}:{port}   db={db_path}")
    if backend.generated_admin_token:
        print("  Admin token (generated, shown once — save it now):")
        print(f"    {backend.generated_admin_token}")
        print("  Next time set MACHI_BACKEND_ADMIN_TOKEN to reuse a token.")
    print("  Mint a pairing code:  POST /pairing-codes  (admin token)")
    print("=" * 56, flush=True)
    server.backend = backend  # type: ignore[attr-defined]
    return server


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="MACHI AI backend")
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=DEFAULT_PORT)
    ap.add_argument("--db", default=os.environ.get(
        "MACHI_BACKEND_DB", "machi_backend.sqlite3"))
    args = ap.parse_args(argv)
    server = serve(args.host, args.port, db_path=args.db)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nMACHI backend stopped.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
