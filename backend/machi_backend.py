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
  * Pairing codes: admin mints one (POST /pairing-codes, optionally
    with the scopes it may grant); a device registers with it
    (POST /devices) and gets its own bearer token. Codes expire after
    300 s, are single-use, and expired codes are purged on mint.
    Pairing codes and device tokens are stored ONLY as SHA-256 hashes.
  * Devices carry scopes (status / screen / control / clipboard /
    files / admin); a registering device may narrow the code's scopes
    but never widen them. Tasks are only queued for devices holding
    the control scope (screen-read tasks need screen or control).
  * Revoke: admin revokes any device, a device revokes itself.
    Revoking kills its token immediately and fails its queued tasks.
  * Pairing, registration, revoke, scope changes and task lifecycle
    land in an audit_log table (admin-readable; no secrets logged).
  * A device token can see/complete only its own tasks.
  * No unauthenticated access except a bare GET /health.
  * Replay guard: every mutating request (except single-use pairing
    registration) must carry a fresh X-Machi-Nonce + X-Machi-Timestamp
    (within 120 s); a reused nonce is refused. Registration itself is
    rate-limited after repeated wrong pairing codes.
  * Screen text returned by a device is untrusted data: secret values
    (OTP/password/PIN/card) are redacted from results and the audit
    log, and screen results are flagged untrusted for the consumer.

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
PAIRING_TTL_SECONDS = 300          # 5 minutes, same as the Windows agent
MAX_BODY_BYTES = 64 * 1024
REQUEST_TIMEOUT_SECONDS = 15       # socket timeout: no hung threads
NONCE_WINDOW_SECONDS = 120         # timestamp skew / replay window
MAX_REGISTER_FAILURES = 10         # wrong pairing codes per TTL window

# Same scope vocabulary as the Windows agent.
ALL_SCOPES = {"status", "screen", "control", "clipboard", "files", "admin"}
DEFAULT_SCOPES = ["status", "screen", "control", "clipboard", "files"]
SCREEN_TASK_RE = re.compile(
    r"screen\s+la\s+enna|what(?:'s| is) on (?:the )?screen", re.IGNORECASE)


def validate_scopes(scopes) -> list[str] | None:
    """Normalise a scope list; None if it names unknown scopes."""
    if scopes is None:
        return list(DEFAULT_SCOPES)
    if isinstance(scopes, str):
        scopes = [s.strip() for s in scopes.split(",") if s.strip()]
    if not isinstance(scopes, (list, tuple, set)):
        return None
    wanted = [str(s).strip().lower() for s in scopes if str(s).strip()]
    if any(s not in ALL_SCOPES for s in wanted):
        return None
    return sorted(set(wanted))

SENSITIVE_RE = re.compile(
    r"\b(otp|one[- ]?time (?:password|code)|password|passwd|pin|cvv|"
    r"pay|payment|checkout|transfer money|send money|bank|upi|"
    r"card number|login pannu|sign in pannu)\b",
    re.IGNORECASE)
DELETE_RE = re.compile(
    r"\b(delete|remove|erase|wipe|format|uninstall|delete pannu|azhichi)\b",
    re.IGNORECASE)
CONFIRM_INTENTS_RE = re.compile(
    r"^(create|make)\s+(a\s+)?folder\b|^rename\b|^move\b|^copy\b|"
    r"\b(close|quit)\b.*\b(chrome|vscode|notepad|explorer|firefox|edge)\b|"
    r"\b(chrome|vscode|notepad|explorer|firefox|edge)\b.*\bclose\b|"
    # Send / order / buy / submit and destructive UI targets: queued
    # only with the human's confirm flag (agent re-checks on the PC).
    r"\bclick\b.*\b(send|order|buy|submit|discard|don'?t save|"
    r"shut ?down|restart|sign out)\b|"
    r"^(send|order|buy|submit)\b",
    re.IGNORECASE)


def sha256_hex(value: str) -> str:
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


# Secret VALUES (not just the words): "otp is 123456", "123456 is your
# otp", card-like digit runs. Redacted from results/audit; refused in tasks.
_LABELED_SECRET_RE = re.compile(
    r"\b(otp|one[- ]?time (?:password|code)|password|passwd|passcode|"
    r"pin|cvv|upi pin|secret key|api key)\b\s*(?:is|:|=)?\s*\S+",
    re.IGNORECASE)
_CODE_BEFORE_LABEL_RE = re.compile(
    r"\b\d{4,8}\b(?=\s+(?:is\s+)?(?:your\s+)?"
    r"(?:otp|one[- ]?time|verification code)\b)", re.IGNORECASE)
_CARD_LIKE_RE = re.compile(r"\b(?:\d[ -]?){12,18}\d\b")


def redact_secrets(text: str) -> str:
    out = _LABELED_SECRET_RE.sub(r"\1 [redacted]", str(text))
    out = _CODE_BEFORE_LABEL_RE.sub("[redacted]", out)
    return _CARD_LIKE_RE.sub("[redacted]", out)


def redact_obj(value):
    """Recursively redact secret values in JSON-shaped data."""
    if isinstance(value, str):
        return redact_secrets(value)
    if isinstance(value, dict):
        return {k: redact_obj(v) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [redact_obj(v) for v in value]
    return value


def contains_secret_value(text: str) -> bool:
    return bool(_CARD_LIKE_RE.search(text or ""))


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
        self._nonces: dict[tuple[str, str], float] = {}   # replay cache
        self._register_failures: list[float] = []         # brute-force cap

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
                    last_seen REAL,
                    scopes TEXT NOT NULL DEFAULT '[]',
                    revoked_at REAL
                );
                CREATE TABLE IF NOT EXISTS pairing_codes (
                    code_hash TEXT PRIMARY KEY,
                    expires_at REAL NOT NULL,
                    used_at REAL,
                    scopes TEXT NOT NULL DEFAULT '[]'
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
                CREATE TABLE IF NOT EXISTS audit_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts REAL NOT NULL,
                    actor TEXT NOT NULL,
                    event TEXT NOT NULL,
                    detail TEXT NOT NULL DEFAULT '{}'
                );
            """)
            # Migrate databases created before scopes/revoke/audit.
            for table, column, ddl in (
                    ("devices", "scopes",
                     "ALTER TABLE devices ADD COLUMN scopes "
                     "TEXT NOT NULL DEFAULT '[]'"),
                    ("devices", "revoked_at",
                     "ALTER TABLE devices ADD COLUMN revoked_at REAL"),
                    ("pairing_codes", "scopes",
                     "ALTER TABLE pairing_codes ADD COLUMN scopes "
                     "TEXT NOT NULL DEFAULT '[]'")):
                cols = {r[1] for r in self._conn.execute(
                    f"PRAGMA table_info({table})")}
                if column not in cols:
                    self._conn.execute(ddl)

    # -- audit -------------------------------------------------------------
    def _audit(self, actor: str, event: str, **detail) -> None:
        """Append one audit row. Caller must hold the lock; detail must
        never contain tokens or pairing codes (secret values in free
        text are redacted here as a second line of defence)."""
        self._conn.execute(
            "INSERT INTO audit_log (ts, actor, event, detail) "
            "VALUES (?, ?, ?, ?)",
            (time.time(), actor, event, json.dumps(redact_obj(detail))))

    def check_nonce(self, identity: str, nonce: str | None,
                    timestamp: str | None) -> tuple[bool, str]:
        """Anti-replay: fresh nonce + timestamp within the window.

        Note this stops a captured request being re-sent verbatim; it
        does not make a sniffed bearer token safe on plain HTTP."""
        if not nonce or not (16 <= len(nonce) <= 128):
            return False, "X-Machi-Nonce header (16-128 chars) required"
        try:
            ts = float(timestamp or "")
        except ValueError:
            return False, "X-Machi-Timestamp header required"
        now = time.time()
        if abs(now - ts) > NONCE_WINDOW_SECONDS:
            return False, "timestamp outside replay window"
        with self._lock:
            self._nonces = {k: exp for k, exp in self._nonces.items()
                            if exp > now}
            key = (identity, nonce)
            if key in self._nonces:
                return False, "nonce already used (replay refused)"
            self._nonces[key] = now + NONCE_WINDOW_SECONDS * 2
        return True, ""

    def audit_entries(self, limit: int = 100) -> list[dict]:
        with self._lock:
            rows = self._conn.execute(
                "SELECT * FROM audit_log ORDER BY id DESC LIMIT ?",
                (max(1, min(int(limit or 100), 500)),)).fetchall()
        return [{"id": r["id"], "ts": r["ts"], "actor": r["actor"],
                 "event": r["event"],
                 "detail": json.loads(r["detail"] or "{}")}
                for r in reversed(rows)]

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
                "SELECT * FROM devices WHERE revoked_at IS NULL").fetchall()
        for row in rows:
            if hmac.compare_digest(candidate, row["token_hash"]):
                return self._public_device(row)
        return None

    @staticmethod
    def _device_scopes(row: sqlite3.Row) -> list[str]:
        try:
            scopes = json.loads(row["scopes"] or "[]")
        except Exception:
            scopes = []
        # Devices registered before scopes existed get the defaults.
        return scopes or list(DEFAULT_SCOPES)

    @classmethod
    def _public_device(cls, row: sqlite3.Row) -> dict:
        return {"id": row["id"], "name": row["name"],
                "platform": row["platform"],
                "scopes": cls._device_scopes(row),
                "revoked": row["revoked_at"] is not None,
                "created_at": row["created_at"],
                "last_seen": row["last_seen"]}

    # -- pairing / devices -------------------------------------------------
    def create_pairing_code(self, scopes=None) -> dict:
        granted = validate_scopes(scopes)
        if granted is None:
            return {"ok": False,
                    "error": "unknown scope; valid scopes: " +
                             ", ".join(sorted(ALL_SCOPES))}
        code = f"{secrets.randbelow(1_000_000):06d}"
        expires = time.time() + PAIRING_TTL_SECONDS
        with self._lock, self._conn:
            self._register_failures = []  # admin minting resets the cap
            # Purge dead codes so expiry is enforced, not just checked.
            self._conn.execute(
                "DELETE FROM pairing_codes WHERE expires_at < ?",
                (time.time(),))
            self._conn.execute(
                "INSERT OR REPLACE INTO pairing_codes "
                "(code_hash, expires_at, used_at, scopes) "
                "VALUES (?, ?, NULL, ?)",
                (sha256_hex(code), expires, json.dumps(granted)))
            self._audit("admin", "pairing_code_minted", scopes=granted,
                        ttl_seconds=PAIRING_TTL_SECONDS)
        return {"ok": True, "pairing_code": code, "expires_at": expires,
                "ttl_seconds": PAIRING_TTL_SECONDS, "scopes": granted,
                "note": f"single-use, {PAIRING_TTL_SECONDS}s; "
                        "only its hash is stored"}

    def register_device(self, name: str, platform_name: str,
                        pairing_code: str, scopes=None) -> dict:
        if not name.strip():
            return {"ok": False, "error": "device name required"}
        requested = validate_scopes(scopes) if scopes is not None else None
        if scopes is not None and requested is None:
            return {"ok": False,
                    "error": "unknown scope; valid scopes: " +
                             ", ".join(sorted(ALL_SCOPES))}
        code_hash = sha256_hex(str(pairing_code).strip())
        now = time.time()
        # Rate-limit check AND failure recording happen under the same
        # lock: checking before the lock let a parallel burst of
        # guesses all pass the check before any failure was recorded.
        with self._lock, self._conn:
            self._register_failures = [
                t for t in self._register_failures
                if now - t < PAIRING_TTL_SECONDS]
            if len(self._register_failures) >= MAX_REGISTER_FAILURES:
                self._audit("anonymous", "register_rate_limited",
                            failures=len(self._register_failures))
                return {"ok": False, "rate_limited": True,
                        "error": "too many wrong pairing codes; admin "
                                 "must mint a fresh code"}
            row = self._conn.execute(
                "SELECT * FROM pairing_codes WHERE code_hash = ?",
                (code_hash,)).fetchone()
            if row is None or row["used_at"] is not None \
                    or time.time() > row["expires_at"]:
                self._register_failures.append(now)
                self._audit("anonymous", "register_failed",
                            reason="invalid_used_or_expired_code")
                return {"ok": False,
                        "error": "invalid, used, or expired pairing code "
                                 f"({PAIRING_TTL_SECONDS}s limit)"}
            try:
                granted = json.loads(row["scopes"] or "[]") \
                    or list(DEFAULT_SCOPES)
            except Exception:
                granted = list(DEFAULT_SCOPES)
            # A device may narrow the code's scopes, never widen them.
            effective = sorted(set(requested) & set(granted)) \
                if requested is not None else sorted(granted)
            self._conn.execute(
                "UPDATE pairing_codes SET used_at = ? WHERE code_hash = ?",
                (time.time(), code_hash))
            device_id = secrets.token_hex(8)
            token = secrets.token_urlsafe(32)
            now = time.time()
            self._conn.execute(
                "INSERT INTO devices (id, name, platform, token_hash, "
                "created_at, last_seen, scopes, revoked_at) "
                "VALUES (?, ?, ?, ?, ?, ?, ?, NULL)",
                (device_id, name.strip(), platform_name or "",
                 sha256_hex(token), now, now, json.dumps(effective)))
            self._audit(device_id, "device_registered",
                        name=name.strip(), platform=platform_name or "",
                        scopes=effective)
        return {"ok": True, "device_id": device_id, "token": token,
                "scopes": effective,
                "note": "store this token on the device; shown once"}

    def revoke_device(self, device_id: str, actor: str = "admin") -> dict:
        """Kill a device's token now and fail its queued/running tasks."""
        with self._lock, self._conn:
            row = self._conn.execute(
                "SELECT * FROM devices WHERE id = ?",
                (device_id,)).fetchone()
            if row is None:
                return {"ok": False, "error": "unknown device_id"}
            if row["revoked_at"] is not None:
                return {"ok": True, "revoked": device_id,
                        "note": "already revoked"}
            now = time.time()
            self._conn.execute(
                "UPDATE devices SET revoked_at = ?, token_hash = '' "
                "WHERE id = ?", (now, device_id))
            cur = self._conn.execute(
                "UPDATE tasks SET status = 'failed', result = ?, "
                "updated_at = ? WHERE device_id = ? "
                "AND status IN ('queued', 'running')",
                (json.dumps({"ok": False,
                             "error": "device revoked"}), now, device_id))
            self._audit(actor, "device_revoked", device_id=device_id,
                        tasks_failed=cur.rowcount)
        return {"ok": True, "revoked": device_id}

    def set_device_scopes(self, device_id: str, scopes,
                          actor: str = "admin") -> dict:
        wanted = validate_scopes(scopes)
        if wanted is None:
            return {"ok": False,
                    "error": "unknown scope; valid scopes: " +
                             ", ".join(sorted(ALL_SCOPES))}
        with self._lock, self._conn:
            row = self._conn.execute(
                "SELECT * FROM devices WHERE id = ?",
                (device_id,)).fetchone()
            if row is None:
                return {"ok": False, "error": "unknown device_id"}
            self._conn.execute(
                "UPDATE devices SET scopes = ? WHERE id = ?",
                (json.dumps(wanted), device_id))
            self._audit(actor, "scopes_changed", device_id=device_id,
                        scopes=wanted)
            row = self._conn.execute(
                "SELECT * FROM devices WHERE id = ?",
                (device_id,)).fetchone()
        return {"ok": True, "device": self._public_device(row)}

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
        if SENSITIVE_RE.search(text) or contains_secret_value(text):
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
                "SELECT * FROM devices WHERE id = ?",
                (device_id,)).fetchone()
            if device is None:
                return {"ok": False, "error": "unknown device_id"}
            if device["revoked_at"] is not None:
                return {"ok": False, "error": "device is revoked"}
            scopes = set(self._device_scopes(device))
            needed = {"screen", "control"} if SCREEN_TASK_RE.search(text) \
                else {"control"}
            if not (needed & scopes):
                return {"ok": False, "scope_denied": True,
                        "error": "device scope illa — task needs one of: "
                                 + ", ".join(sorted(needed))}
            # No duplicate execution: an identical task still queued/
            # running for this device is the same job (e.g. controller
            # retry after a timeout) — return it instead of queueing
            # a second copy. Same text is fine again once it finishes.
            existing = self._conn.execute(
                "SELECT * FROM tasks WHERE device_id = ? AND text = ? "
                "AND status IN ('queued', 'running') "
                "ORDER BY created_at LIMIT 1",
                (device_id, text)).fetchone()
            if existing is not None:
                return {"ok": True, "duplicate": True,
                        "task": self._public_task(existing)}
            task_id = secrets.token_hex(8)
            now = time.time()
            self._conn.execute(
                "INSERT INTO tasks VALUES (?, ?, ?, ?, 'queued', NULL, ?, ?)",
                (task_id, device_id, text, 1 if confirm else 0, now, now))
            self._audit("admin", "task_created", task_id=task_id,
                        device_id=device_id, text=text[:120])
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

    # Legal task lifecycle; done/failed/cancelled are terminal so a
    # late or duplicate device report can never resurrect a task
    # (which would execute it a second time) or overwrite its result.
    TASK_TRANSITIONS = {
        "queued": {"running", "done", "failed", "cancelled"},
        "running": {"done", "failed", "cancelled"},
        "done": set(),
        "failed": set(),
        "cancelled": set(),
    }

    def update_task(self, task_id: str, status: str,
                    result: dict | None = None) -> dict:
        if status not in self.TASK_TRANSITIONS:
            return {"ok": False, "error": "status must be queued, running, "
                                          "done, failed, or cancelled"}
        if result is not None:
            # Device-returned text (esp. screen contents) is untrusted:
            # redact secret values before it is stored or shown onward.
            result = redact_obj(result)
            if {"screen", "windows", "message"} & set(result):
                result["untrusted_screen_text"] = True
        with self._lock, self._conn:
            row = self._conn.execute(
                "SELECT status FROM tasks WHERE id = ?",
                (task_id,)).fetchone()
            if row is None:
                return {"ok": False, "error": "unknown task id"}
            if status not in self.TASK_TRANSITIONS.get(row["status"], set()):
                return {"ok": False,
                        "error": f"task is {row['status']} (final); "
                                 f"cannot move to {status}"}
            self._conn.execute(
                "UPDATE tasks SET status = ?, result = ?, updated_at = ? "
                "WHERE id = ?",
                (status, json.dumps(result) if result is not None else None,
                 time.time(), task_id))
            self._audit("device", "task_updated", task_id=task_id,
                        status=status)
        return {"ok": True, "task": self.get_task(task_id)}


# --------------------------------------------------------------------------
# HTTP server
# --------------------------------------------------------------------------

def make_handler(backend: Backend):
    class Handler(BaseHTTPRequestHandler):
        server_version = "MachiBackend/1.0"
        # A client that stalls mid-headers/body must not pin a thread
        # forever (slowloris on the LAN).
        timeout = REQUEST_TIMEOUT_SECONDS

        def log_message(self, fmt, *args):
            sys.stderr.write("[machi-backend] " + (fmt % args) + "\n")

        def handle_one_request(self):
            self._response_sent = False
            try:
                super().handle_one_request()
            except TimeoutError:
                self.close_connection = True  # stalled client: just drop
            except Exception:
                # Never drop the connection silently on a handler bug:
                # JSON 500 if nothing was sent yet, then close.
                self.close_connection = True
                if not getattr(self, "_response_sent", False):
                    try:
                        self._send(500, {"ok": False,
                                         "error": "internal error"})
                    except Exception:
                        pass

        def _send(self, code: int, payload: dict) -> None:
            body = json.dumps(payload).encode("utf-8")
            self._response_sent = True
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def _body(self) -> dict | None:
            """Parsed JSON object, or None after sending 400/413.

            Malformed/oversized bodies are rejected here so they are
            never mistaken for an empty request (which used to burn
            pairing attempts / nonces downstream)."""
            if self.headers.get("Transfer-Encoding"):
                self._send(400, {"ok": False,
                                 "error": "chunked bodies not supported"})
                return None
            try:
                length = int(self.headers.get("Content-Length") or 0)
            except ValueError:
                self._send(400, {"ok": False,
                                 "error": "bad Content-Length"})
                return None
            if length < 0:
                self._send(400, {"ok": False,
                                 "error": "bad Content-Length"})
                return None
            if length > MAX_BODY_BYTES:
                self.close_connection = True  # body left unread
                self._send(413, {"ok": False,
                                 "error": "body too large"})
                return None
            raw = self.rfile.read(length) if length else b"{}"
            try:
                data = json.loads(raw or b"{}")
            except Exception:
                self._send(400, {"ok": False,
                                 "error": "body must be valid JSON"})
                return None
            if not isinstance(data, dict):
                self._send(400, {"ok": False,
                                 "error": "body must be a JSON object"})
                return None
            return data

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

        def _nonce_ok(self, identity: str) -> bool:
            ok, error = backend.check_nonce(
                identity, self.headers.get("X-Machi-Nonce"),
                self.headers.get("X-Machi-Timestamp"))
            if not ok:
                self._send(409, {"ok": False, "error": error,
                                 "replay_guard": True})
            return ok

        def _revoke(self, target: str):
            """Admin revokes any device; a device revokes only itself."""
            if backend.is_admin(self._token()):
                if not self._nonce_ok("admin"):
                    return
                result = backend.revoke_device(target, actor="admin")
                return self._send(200 if result["ok"] else 404, result)
            device = backend.device_for_token(self._token())
            if device and target in ("me", device["id"]):
                if not self._nonce_ok(device["id"]):
                    return
                result = backend.revoke_device(device["id"],
                                               actor=device["id"])
                return self._send(200 if result["ok"] else 404, result)
            return self._send(403, {"ok": False,
                                    "error": "admin token, or the device "
                                             "itself, required to revoke"})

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
            if parsed.path == "/audit":
                if not self._admin_or_401():
                    return
                try:
                    limit = int((qs.get("limit") or ["100"])[0] or 100)
                except ValueError:
                    return self._send(400, {"ok": False,
                                            "error": "limit must be a number"})
                limit = max(1, min(limit, 500))
                return self._send(200, {"ok": True,
                                        "audit": backend.audit_entries(limit)})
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
            if data is None:
                return
            if parsed.path == "/pairing-codes":
                if not self._admin_or_401() or not self._nonce_ok("admin"):
                    return
                result = backend.create_pairing_code(data.get("scopes"))
                return self._send(201 if result["ok"] else 400, result)
            if parsed.path == "/devices":
                result = backend.register_device(
                    str(data.get("name", "")),
                    str(data.get("platform", "")),
                    str(data.get("pairing_code", "")),
                    scopes=data.get("scopes"))
                return self._send(201 if result["ok"] else 401, result)
            m = re.match(r"^/devices/([A-Za-z0-9]+)/revoke$", parsed.path)
            if m:
                return self._revoke(m.group(1))
            m = re.match(r"^/devices/([A-Za-z0-9]+)/scopes$", parsed.path)
            if m:
                if not self._admin_or_401() or not self._nonce_ok("admin"):
                    return
                result = backend.set_device_scopes(m.group(1),
                                                   data.get("scopes"))
                return self._send(200 if result["ok"] else 400, result)
            if parsed.path == "/tasks":
                if not self._admin_or_401() or not self._nonce_ok("admin"):
                    return
                result = backend.create_task(
                    str(data.get("device_id", "")),
                    str(data.get("text", "")),
                    confirm=bool(data.get("confirm")))
                code = 201 if result["ok"] else 400
                return self._send(code, result)
            return self._send(404, {"ok": False, "error": "not found"})

        def do_DELETE(self):
            parsed = urlparse(self.path)
            m = re.match(r"^/devices/([A-Za-z0-9]+)$", parsed.path)
            if not m:
                return self._send(404, {"ok": False, "error": "not found"})
            return self._revoke(m.group(1))

        def do_PATCH(self):
            parsed = urlparse(self.path)
            m = re.match(r"^/devices/([A-Za-z0-9]+)/scopes$", parsed.path)
            if m:
                # Body first: a malformed body must not burn the nonce.
                data = self._body()
                if data is None:
                    return
                if not self._admin_or_401() or not self._nonce_ok("admin"):
                    return
                result = backend.set_device_scopes(m.group(1),
                                                   data.get("scopes"))
                return self._send(200 if result["ok"] else 400, result)
            m = re.match(r"^/tasks/([A-Za-z0-9]+)$", parsed.path)
            if not m:
                return self._send(404, {"ok": False, "error": "not found"})
            data = self._body()
            if data is None:
                return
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
            identity = "admin" if backend.is_admin(self._token()) \
                else device["id"]
            if not self._nonce_ok(identity):
                return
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
