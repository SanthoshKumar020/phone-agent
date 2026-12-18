#!/usr/bin/env python3
"""
MACHI AI — Windows agent (stdlib only, cross-platform testable).

Runs a small HTTP server (default port 8765) on the user's own PC.
A phone/controller pairs once with a short-lived code shown on this
console, receives a bearer token, and can then send commands.

Safety model (non-negotiable):
  * No unauthenticated control. Every endpoint except a bare /health
    requires `Authorization: Bearer <token>`. Tokens are generated with
    `secrets` and only their SHA-256 hash is stored on disk.
  * Pairing code is short-lived, single-use, and rate-limited.
  * Destructive / state-changing file ops and closing apps require an
    explicit `"confirm": true` in the request.
  * Delete is NEVER executed automatically — always refused.
  * Terminal access is an allowlist only (no shell, no destructive verbs).
  * Payment / OTP / password / PIN commands are refused outright; the
    human does those steps themselves.
  * File access is confined to the user's home folders.

Optional: `psutil` improves CPU/RAM/battery readings if installed.
Nothing else is required — `python machi_agent.py` just works.

Mock mode (for Linux/dev testing):  MACHI_MOCK=1 python machi_agent.py
In mock mode "open app / website" actions are recorded, not executed.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
import platform
import re
import secrets
import shlex
import shutil
import subprocess
import sys
import time
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, quote_plus, urlparse

try:  # optional, never required
    import psutil  # type: ignore
except Exception:  # pragma: no cover
    psutil = None  # type: ignore

DEFAULT_PORT = 8765
PAIRING_TTL_SECONDS = 600          # 10 minutes
MAX_PAIRING_ATTEMPTS = 5
MAX_BODY_BYTES = 64 * 1024
MAX_CLIPBOARD_CHARS = 20_000
MAX_SEARCH_RESULTS = 50
COMMAND_TIMEOUT_SECONDS = 10

IS_WINDOWS = sys.platform.startswith("win")


# --------------------------------------------------------------------------
# Small helpers
# --------------------------------------------------------------------------

def sha256_hex(value: str) -> str:
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def _now() -> float:
    return time.time()


# --------------------------------------------------------------------------
# Token store — hashes only, never raw tokens
# --------------------------------------------------------------------------

class TokenStore:
    """Persists {device_id: {name, token_hash, created_at}} as JSON."""

    def __init__(self, path: Path | None):
        self.path = path
        self._devices: dict[str, dict] = {}
        if path and path.exists():
            try:
                self._devices = json.loads(path.read_text(encoding="utf-8"))
            except Exception:
                self._devices = {}

    def _save(self) -> None:
        if not self.path:
            return
        self.path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(self._devices, indent=2), encoding="utf-8")
        tmp.replace(self.path)
        try:
            os.chmod(self.path, 0o600)
        except Exception:
            pass

    def issue(self, device_name: str) -> tuple[str, str]:
        device_id = secrets.token_hex(8)
        token = secrets.token_urlsafe(32)
        self._devices[device_id] = {
            "name": device_name or "unnamed-device",
            "token_hash": sha256_hex(token),
            "created_at": _now(),
        }
        self._save()
        return device_id, token

    def verify(self, token: str | None) -> str | None:
        """Return device_id if token matches a stored hash, else None."""
        if not token:
            return None
        candidate = sha256_hex(token)
        for device_id, rec in self._devices.items():
            if hmac.compare_digest(candidate, rec.get("token_hash", "")):
                return device_id
        return None

    def revoke(self, device_id: str) -> bool:
        if device_id in self._devices:
            del self._devices[device_id]
            self._save()
            return True
        return False


# --------------------------------------------------------------------------
# Clipboard (best-effort, platform dependent; in-memory for tests)
# --------------------------------------------------------------------------

class Clipboard:
    def __init__(self, mode: str | None = None):
        # mode: "memory" forces the in-memory clipboard (tests / mock).
        self.mode = mode or os.environ.get("MACHI_CLIPBOARD", "")
        self._memory = ""

    def get(self) -> str:
        if self.mode == "memory":
            return self._memory
        try:
            if IS_WINDOWS:
                out = subprocess.run(
                    ["powershell", "-NoProfile", "-Command", "Get-Clipboard"],
                    capture_output=True, text=True, timeout=5)
                return out.stdout.rstrip("\r\n")
            if sys.platform == "darwin":
                out = subprocess.run(["pbpaste"], capture_output=True,
                                     text=True, timeout=5)
                return out.stdout
            for cmd in (["xclip", "-selection", "clipboard", "-o"],
                        ["xsel", "--clipboard", "--output"]):
                if shutil.which(cmd[0]):
                    out = subprocess.run(cmd, capture_output=True, text=True,
                                         timeout=5)
                    return out.stdout
        except Exception:
            pass
        return self._memory

    def set(self, text: str) -> None:
        text = text[:MAX_CLIPBOARD_CHARS]
        self._memory = text
        if self.mode == "memory":
            return
        try:
            if IS_WINDOWS:
                subprocess.run(
                    ["powershell", "-NoProfile", "-Command",
                     "Set-Clipboard -Value $input"],
                    input=text, text=True, timeout=5)
            elif sys.platform == "darwin":
                subprocess.run(["pbcopy"], input=text, text=True, timeout=5)
            elif shutil.which("xclip"):
                subprocess.run(["xclip", "-selection", "clipboard"],
                               input=text, text=True, timeout=5)
        except Exception:
            pass  # in-memory copy still holds it for this process


# --------------------------------------------------------------------------
# System info (psutil if present, stdlib fallback otherwise)
# --------------------------------------------------------------------------

def system_info(home: Path) -> dict:
    info: dict = {
        "hostname": platform.node(),
        "os": f"{platform.system()} {platform.release()}",
        "platform": sys.platform,
        "python": platform.python_version(),
        "cpu_count": os.cpu_count(),
        "cpu_percent": None,
        "ram_total_bytes": None,
        "ram_available_bytes": None,
        "ram_percent": None,
        "disk_total_bytes": None,
        "disk_free_bytes": None,
        "disk_percent": None,
        "battery_percent": None,
        "battery_plugged": None,
    }
    try:
        usage = shutil.disk_usage(str(home))
        info["disk_total_bytes"] = usage.total
        info["disk_free_bytes"] = usage.free
        info["disk_percent"] = round(100 * usage.used / usage.total, 1) \
            if usage.total else None
    except Exception:
        pass

    if psutil is not None:
        try:
            info["cpu_percent"] = psutil.cpu_percent(interval=0.1)
            vm = psutil.virtual_memory()
            info["ram_total_bytes"] = vm.total
            info["ram_available_bytes"] = vm.available
            info["ram_percent"] = vm.percent
            batt = psutil.sensors_battery()
            if batt is not None:
                info["battery_percent"] = batt.percent
                info["battery_plugged"] = batt.power_plugged
            return info
        except Exception:
            pass

    # --- stdlib fallbacks -------------------------------------------------
    try:
        load1, _, _ = os.getloadavg()  # Unix only
        if info["cpu_count"]:
            info["cpu_percent"] = round(
                min(100.0, 100 * load1 / info["cpu_count"]), 1)
    except Exception:
        pass

    meminfo = Path("/proc/meminfo")  # Linux
    if meminfo.exists():
        try:
            vals = {}
            for line in meminfo.read_text().splitlines():
                parts = line.split(":")
                if len(parts) == 2:
                    vals[parts[0].strip()] = int(parts[1].split()[0]) * 1024
            info["ram_total_bytes"] = vals.get("MemTotal")
            info["ram_available_bytes"] = vals.get("MemAvailable")
            if info["ram_total_bytes"] and info["ram_available_bytes"]:
                info["ram_percent"] = round(100 * (
                    1 - info["ram_available_bytes"] / info["ram_total_bytes"]), 1)
        except Exception:
            pass
    elif IS_WINDOWS:
        try:
            import ctypes

            class _MemStatus(ctypes.Structure):
                _fields_ = [("dwLength", ctypes.c_ulong),
                            ("dwMemoryLoad", ctypes.c_ulong),
                            ("ullTotalPhys", ctypes.c_ulonglong),
                            ("ullAvailPhys", ctypes.c_ulonglong),
                            ("ullTotalPageFile", ctypes.c_ulonglong),
                            ("ullAvailPageFile", ctypes.c_ulonglong),
                            ("ullTotalVirtual", ctypes.c_ulonglong),
                            ("ullAvailVirtual", ctypes.c_ulonglong),
                            ("ullAvailExtendedVirtual", ctypes.c_ulonglong)]

            stat = _MemStatus()
            stat.dwLength = ctypes.sizeof(_MemStatus)
            ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(stat))
            info["ram_total_bytes"] = stat.ullTotalPhys
            info["ram_available_bytes"] = stat.ullAvailPhys
            info["ram_percent"] = float(stat.dwMemoryLoad)
        except Exception:
            pass

    # Battery fallback: Linux sysfs
    try:
        for cap in Path("/sys/class/power_supply").glob("BAT*/capacity"):
            info["battery_percent"] = float(cap.read_text().strip())
            status = cap.parent / "status"
            if status.exists():
                info["battery_plugged"] = \
                    status.read_text().strip().lower() != "discharging"
            break
    except Exception:
        pass
    return info


# --------------------------------------------------------------------------
# Command parsing (English + Tanglish)
# --------------------------------------------------------------------------

# Known apps only — arbitrary executables are never launched by name.
APPS: dict[str, dict] = {
    "chrome":        {"win": ["chrome.exe", "chrome"], "linux": ["google-chrome", "chromium", "chromium-browser"], "proc": "chrome"},
    "edge":          {"win": ["msedge.exe"], "linux": ["microsoft-edge"], "proc": "msedge"},
    "firefox":       {"win": ["firefox.exe"], "linux": ["firefox"], "proc": "firefox"},
    "vscode":        {"win": ["code.cmd", "code.exe", "code"], "linux": ["code"], "proc": "Code"},
    "notepad":       {"win": ["notepad.exe"], "linux": ["gedit", "gnome-text-editor", "kate"], "proc": "notepad"},
    "explorer":      {"win": ["explorer.exe"], "linux": ["nautilus", "dolphin", "thunar"], "proc": "explorer"},
    "calculator":    {"win": ["calc.exe"], "linux": ["gnome-calculator", "kcalc"], "proc": "CalculatorApp"},
    "paint":         {"win": ["mspaint.exe"], "linux": ["gimp"], "proc": "mspaint"},
    "terminal":      {"win": ["wt.exe", "cmd.exe"], "linux": ["gnome-terminal", "konsole", "xterm"], "proc": "WindowsTerminal"},
    "word":          {"win": ["winword.exe"], "linux": ["libreoffice"], "proc": "WINWORD"},
    "excel":         {"win": ["excel.exe"], "linux": ["libreoffice"], "proc": "EXCEL"},
    "powerpoint":    {"win": ["powerpnt.exe"], "linux": ["libreoffice"], "proc": "POWERPNT"},
    "spotify":       {"win": ["spotify.exe"], "linux": ["spotify"], "proc": "Spotify"},
}
APP_ALIASES = {
    "vs code": "vscode", "visual studio code": "vscode", "code": "vscode",
    "file explorer": "explorer", "files": "explorer", "folder": "explorer",
    "calc": "calculator", "google chrome": "chrome",
    "microsoft edge": "edge", "cmd": "terminal", "powershell": "terminal",
}

SENSITIVE_RE = re.compile(
    r"\b(otp|one[- ]?time (?:password|code)|password|passwd|pin|cvv|"
    r"pay|payment|transfer money|send money|bank|upi|card number|"
    r"login pannu|sign in pannu)\b", re.IGNORECASE)
DELETE_RE = re.compile(
    r"\b(delete|remove|erase|wipe|format|uninstall|"
    r"delete pannu|azhichi|azhichidu)\b", re.IGNORECASE)

# Terminal allowlist: exact argv prefixes, no shell metacharacters ever.
ALLOWED_TERMINAL: list[list[str]] = [
    ["git", "status"], ["git", "log", "--oneline"], ["git", "branch"],
    ["git", "diff", "--stat"],
    ["dir"], ["ls"], ["ls", "-la"], ["pwd"], ["whoami"], ["hostname"],
    ["python", "--version"], ["python3", "--version"],
    ["node", "--version"], ["npm", "--version"],
    ["java", "-version"], ["ipconfig"], ["systeminfo"],
]
SHELL_META_RE = re.compile(r"[;&|><`$\n\r]|\$\(")


def _normalise(text: str) -> str:
    return re.sub(r"\s+", " ", (text or "").strip().lower())


def _find_app(text: str) -> str | None:
    for alias, canonical in sorted(APP_ALIASES.items(),
                                   key=lambda kv: -len(kv[0])):
        if re.search(rf"\b{re.escape(alias)}\b", text):
            return canonical
    for name in APPS:
        if re.search(rf"\b{re.escape(name)}\b", text):
            return name
    return None


def parse_command(raw: str) -> dict:
    """Parse English/Tanglish text into an intent dict. Pure — no side effects.

    Intents: open_app, open_url, google_search, system_info, find_files,
    organize_downloads, create_folder, rename, move, copy, close_app,
    terminal, delete (always refused later), sensitive (always refused),
    unknown.
    """
    text = _normalise(raw)
    orig = re.sub(r"\s+", " ", (raw or "").strip())  # case-preserved
    if not text:
        return {"intent": "unknown", "reason": "empty command"}

    # Sensitive / destructive first — these never reach an executor.
    if SENSITIVE_RE.search(text):
        return {"intent": "sensitive"}
    if DELETE_RE.search(text):
        return {"intent": "delete", "text": text}

    # Terminal: "run git status", "terminal la git status run pannu"
    m = re.match(r"^(?:run|execute)\s+(.+)$", orig, re.IGNORECASE)
    if not m:
        m = re.match(r"^terminal\s+(?:la\s+)?(.+?)\s+(?:run\s+)?pannu$",
                     orig, re.IGNORECASE)
    if m:
        return {"intent": "terminal", "command": m.group(1).strip()}

    # Google search, several phrasings
    for pat in (r"^google\s+la\s+(.+?)\s+search\s+pannu$",
                r"^(?:search\s+)?google\s+(?:search\s+)?(?:for\s+)?(.+)$",
                r"^(.+?)\s+(?:google\s+la\s+)?search\s+pannu$"):
        m = re.match(pat, orig, re.IGNORECASE)
        if m and "file" not in m.group(1).lower():
            return {"intent": "google_search", "query": m.group(1).strip()}

    # Organize downloads (preview only, enforced in executor)
    if "download" in text and re.search(r"organize|organise|arrange|clean|sort", text):
        return {"intent": "organize_downloads"}

    # System info
    if re.search(r"system\s*(info|status)|cpu|ram|memory|storage|disk|"
                 r"battery|evlo\s*(irukku|space)", text) and \
            not re.search(r"\b(open|close)\b", text):
        return {"intent": "system_info"}

    # Find files
    m = re.match(r"^(?:find|search)\s+(?:files?\s+)?(?:for\s+)?(.+)$",
                 orig, re.IGNORECASE)
    if m and ("file" in text or text.startswith("find")):
        q = re.sub(r"\bfiles?\b", "", m.group(1), flags=re.IGNORECASE).strip()
        return {"intent": "find_files", "query": q}
    m = re.match(r"^(.+?)\s+file\s+(?:kandupidi|thedu|search\s+pannu)$",
                 orig, re.IGNORECASE)
    if m:
        return {"intent": "find_files", "query": m.group(1).strip()}

    # File ops (confirm enforced in executor)
    m = re.match(r"^(?:create|make)\s+(?:a\s+)?folder\s+(?:named\s+)?(.+)$",
                 orig, re.IGNORECASE) \
        or re.match(r"^folder\s+create\s+pannu\s+(.+)$", orig, re.IGNORECASE) \
        or re.match(r"^(.+?)\s+(?:nu\s+)?folder\s+create\s+pannu$",
                    orig, re.IGNORECASE)
    if m:
        return {"intent": "create_folder", "path": m.group(1).strip(" '\"")}
    m = re.match(r"^rename\s+(.+?)\s+to\s+(.+)$", orig, re.IGNORECASE)
    if m:
        return {"intent": "rename", "src": m.group(1).strip(" '\""),
                "dst": m.group(2).strip(" '\"")}
    m = re.match(r"^(move|copy)\s+(.+?)\s+to\s+(.+)$", orig, re.IGNORECASE)
    if m:
        return {"intent": m.group(1).lower(),
                "src": m.group(2).strip(" '\""),
                "dst": m.group(3).strip(" '\"")}

    # Close app
    app = _find_app(text)
    if app and re.search(r"\b(close|quit|exit|stop|moodidu|close pannu)\b", text):
        return {"intent": "close_app", "app": app}

    # Open website (explicit URL / domain)
    m = re.search(r"(https?://[^\s]+|(?:www\.)?[a-z0-9-]+\."
                  r"(?:com|in|org|net|io|dev|co|ai)(?:/[^\s]*)?)",
                  orig, re.IGNORECASE)
    wants_open = bool(re.search(r"\b(open|thira|website|site|podu)\b", text))
    if m and (wants_open or text == m.group(1)):
        url = m.group(1)
        if not url.startswith("http"):
            url = "https://" + url
        return {"intent": "open_url", "url": url}

    # Open app: "open chrome", "chrome open pannu", "chrome thira"
    if app and re.search(r"\b(open|launch|start|thira|open pannu)\b", text):
        return {"intent": "open_app", "app": app}

    return {"intent": "unknown", "text": text}


# --------------------------------------------------------------------------
# Executor
# --------------------------------------------------------------------------

class Agent:
    """Holds state and executes parsed intents. Opener/runner injectable
    so tests (and Linux) never launch real apps."""

    def __init__(self, home: Path | None = None, mock: bool = False,
                 token_path: Path | None = None, opener=None, runner=None,
                 clipboard: Clipboard | None = None):
        self.home = (home or Path.home()).resolve()
        self.mock = mock or os.environ.get("MACHI_MOCK") == "1"
        self.tokens = TokenStore(token_path)
        self.clipboard = clipboard or Clipboard(
            "memory" if self.mock else None)
        self.opened: list[dict] = []          # mock-mode record
        self._opener = opener or self._default_opener
        self._runner = runner or self._default_runner
        self._pairing_code: str | None = None
        self._pairing_expiry = 0.0
        self._pairing_attempts = 0

    # -- pairing -----------------------------------------------------------
    def new_pairing_code(self) -> str:
        self._pairing_code = f"{secrets.randbelow(1_000_000):06d}"
        self._pairing_expiry = _now() + PAIRING_TTL_SECONDS
        self._pairing_attempts = 0
        return self._pairing_code

    def pair(self, code: str, device_name: str) -> dict:
        if not self._pairing_code or _now() > self._pairing_expiry:
            return {"ok": False, "error": "pairing code expired; "
                    "restart the agent or press Enter on the PC for a new code"}
        if self._pairing_attempts >= MAX_PAIRING_ATTEMPTS:
            self._pairing_code = None
            return {"ok": False, "error": "too many pairing attempts; "
                    "generate a new code on the PC"}
        self._pairing_attempts += 1
        if not hmac.compare_digest(str(code).strip(), self._pairing_code):
            return {"ok": False, "error": "wrong pairing code"}
        self._pairing_code = None  # single-use
        device_id, token = self.tokens.issue(device_name)
        return {"ok": True, "device_id": device_id, "token": token,
                "note": "store this token on the phone; it is shown once"}

    # -- path safety -------------------------------------------------------
    def _safe_path(self, raw: str) -> Path | None:
        """Resolve inside home; None if it escapes the user's folders."""
        p = Path(os.path.expandvars(os.path.expanduser(raw)))
        if not p.is_absolute():
            p = self.home / p
        try:
            p = p.resolve()
            p.relative_to(self.home)
        except Exception:
            return None
        return p

    def user_folders(self) -> list[Path]:
        names = ["Documents", "Downloads", "Desktop", "Pictures",
                 "Music", "Videos"]
        folders = [self.home / n for n in names if (self.home / n).is_dir()]
        return folders or [self.home]

    # -- file search / organize -------------------------------------------
    def search_files(self, query: str, limit: int = 20) -> list[dict]:
        limit = max(1, min(int(limit or 20), MAX_SEARCH_RESULTS))
        q = query.lower().strip()
        if not q:
            return []
        results: list[dict] = []
        for root in self.user_folders():
            for dirpath, dirnames, filenames in os.walk(root):
                # Skip hidden + very deep trees; never follow symlinks.
                dirnames[:] = [d for d in dirnames
                               if not d.startswith(".")
                               and not os.path.islink(os.path.join(dirpath, d))]
                depth = len(Path(dirpath).relative_to(root).parts)
                if depth > 6:
                    dirnames[:] = []
                    continue
                for name in filenames:
                    if q in name.lower():
                        p = Path(dirpath) / name
                        try:
                            st = p.stat()
                            results.append({
                                "name": name, "path": str(p),
                                "size_bytes": st.st_size,
                                "modified": st.st_mtime})
                        except OSError:
                            continue
                        if len(results) >= limit:
                            return results
        return results

    def organize_downloads_preview(self) -> dict:
        downloads = self.home / "Downloads"
        categories = {
            "Images": {".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp"},
            "Documents": {".pdf", ".doc", ".docx", ".txt", ".md", ".xls",
                          ".xlsx", ".ppt", ".pptx", ".csv"},
            "Videos": {".mp4", ".mkv", ".mov", ".avi", ".webm"},
            "Audio": {".mp3", ".wav", ".ogg", ".flac", ".m4a"},
            "Archives": {".zip", ".rar", ".7z", ".tar", ".gz"},
            "Installers": {".exe", ".msi", ".apk", ".dmg"},
            "Code": {".py", ".js", ".ts", ".html", ".css", ".json"},
        }
        plan: dict[str, dict] = {}
        if downloads.is_dir():
            for p in sorted(downloads.iterdir()):
                if not p.is_file():
                    continue
                cat = next((c for c, exts in categories.items()
                            if p.suffix.lower() in exts), "Other")
                bucket = plan.setdefault(cat, {
                    "destination": str(downloads / cat),
                    "count": 0, "total_bytes": 0, "examples": []})
                bucket["count"] += 1
                try:
                    bucket["total_bytes"] += p.stat().st_size
                except OSError:
                    pass
                if len(bucket["examples"]) < 5:
                    bucket["examples"].append(p.name)
        return {"ok": True, "preview_only": True,
                "message": "Preview only — nothing was moved. "
                           "Review, then move files yourself or ask with "
                           "explicit per-file move commands.",
                "downloads": str(downloads), "plan": plan}

    # -- launching ---------------------------------------------------------
    def _default_opener(self, kind: str, target: str) -> dict:
        if self.mock:
            record = {"kind": kind, "target": target, "mock": True}
            self.opened.append(record)
            return {"ok": True, **record}
        if kind == "url":
            webbrowser.open(target)
            return {"ok": True, "kind": kind, "target": target}
        # kind == "app"
        spec = APPS[target]
        candidates = spec["win"] if IS_WINDOWS else spec["linux"]
        for cand in candidates:
            exe = shutil.which(cand)
            if exe or IS_WINDOWS:
                try:
                    if IS_WINDOWS:
                        os.startfile(cand)  # type: ignore[attr-defined]
                    else:
                        subprocess.Popen([exe], stdout=subprocess.DEVNULL,
                                         stderr=subprocess.DEVNULL)
                    return {"ok": True, "kind": kind, "target": target,
                            "launched": cand}
                except Exception:
                    continue
        return {"ok": False, "error": f"{target} not found on this PC"}

    def _default_runner(self, argv: list[str]) -> dict:
        if self.mock:
            return {"ok": True, "argv": argv, "stdout": "(mock)",
                    "returncode": 0}
        # `dir` is a cmd builtin on Windows.
        cmd = ["cmd", "/c", "dir"] if (IS_WINDOWS and argv == ["dir"]) else argv
        try:
            out = subprocess.run(cmd, cwd=str(self.home), capture_output=True,
                                 text=True, timeout=COMMAND_TIMEOUT_SECONDS)
            return {"ok": out.returncode == 0, "argv": argv,
                    "stdout": out.stdout[:4000], "stderr": out.stderr[:1000],
                    "returncode": out.returncode}
        except FileNotFoundError:
            return {"ok": False, "argv": argv,
                    "error": f"{argv[0]} not found on this PC"}
        except subprocess.TimeoutExpired:
            return {"ok": False, "argv": argv, "error": "command timed out"}

    # -- main entry --------------------------------------------------------
    def execute(self, raw_text: str, confirm: bool = False) -> dict:
        parsed = parse_command(raw_text)
        intent = parsed["intent"]

        if intent == "sensitive":
            return {"ok": False, "intent": intent, "refused": True,
                    "message": "Stopped: payment / OTP / password / PIN "
                               "steps are always done by you personally. "
                               "MACHI will not type or submit them."}
        if intent == "delete":
            return {"ok": False, "intent": intent, "refused": True,
                    "message": "Delete is never done automatically. "
                               "Delete it yourself in Explorer so it goes "
                               "to the Recycle Bin and can be undone."}
        if intent == "open_app":
            return {"intent": intent, **self._opener("app", parsed["app"])}
        if intent == "open_url":
            return {"intent": intent, **self._opener("url", parsed["url"])}
        if intent == "google_search":
            url = "https://www.google.com/search?q=" + \
                quote_plus(parsed["query"])
            return {"intent": intent, "query": parsed["query"],
                    **self._opener("url", url)}
        if intent == "system_info":
            return {"ok": True, "intent": intent,
                    "system": system_info(self.home)}
        if intent == "find_files":
            return {"ok": True, "intent": intent, "query": parsed["query"],
                    "results": self.search_files(parsed["query"])}
        if intent == "organize_downloads":
            return {"intent": intent, **self.organize_downloads_preview()}

        if intent in ("create_folder", "rename", "move", "copy", "close_app"):
            if not confirm:
                return {"ok": False, "intent": intent,
                        "confirm_required": True, "parsed": parsed,
                        "message": "This changes things on the PC. "
                                   "Re-send with \"confirm\": true to proceed."}
            return self._execute_confirmed(parsed)

        if intent == "terminal":
            return self._execute_terminal(parsed["command"])

        return {"ok": False, "intent": "unknown",
                "message": "Puriyala / not understood. Try: 'open chrome', "
                           "'google la python search pannu', 'system info', "
                           "'find file resume', 'organize downloads'."}

    def _execute_confirmed(self, parsed: dict) -> dict:
        intent = parsed["intent"]
        if intent == "close_app":
            proc = APPS[parsed["app"]]["proc"]
            if self.mock:
                self.opened.append({"kind": "close", "target": proc,
                                    "mock": True})
                return {"ok": True, "intent": intent, "closed": proc,
                        "mock": True}
            try:
                if IS_WINDOWS:
                    out = subprocess.run(
                        ["taskkill", "/IM", f"{proc}.exe"],
                        capture_output=True, text=True, timeout=10)
                else:
                    out = subprocess.run(["pkill", "-x", proc.lower()],
                                         capture_output=True, text=True,
                                         timeout=10)
                return {"ok": out.returncode == 0, "intent": intent,
                        "closed": proc,
                        "detail": (out.stdout or out.stderr)[:500]}
            except Exception as exc:
                return {"ok": False, "intent": intent, "error": str(exc)}

        if intent == "create_folder":
            p = self._safe_path(parsed["path"])
            if p is None:
                return {"ok": False, "intent": intent,
                        "error": "path must be inside your home folders"}
            if p.exists():
                return {"ok": False, "intent": intent,
                        "error": "already exists", "path": str(p)}
            p.mkdir(parents=True)
            return {"ok": True, "intent": intent, "path": str(p)}

        # rename / move / copy
        src = self._safe_path(parsed["src"])
        dst = self._safe_path(parsed["dst"])
        if src is None or dst is None:
            return {"ok": False, "intent": intent,
                    "error": "both paths must be inside your home folders"}
        if not src.exists():
            return {"ok": False, "intent": intent,
                    "error": "source not found", "src": str(src)}
        if dst.is_dir():
            dst = dst / src.name
        if dst.exists():
            return {"ok": False, "intent": intent,
                    "error": "destination already exists — not overwriting",
                    "dst": str(dst)}
        dst.parent.mkdir(parents=True, exist_ok=True)
        if intent == "copy":
            if src.is_dir():
                shutil.copytree(src, dst)
            else:
                shutil.copy2(src, dst)
        else:  # rename == move
            shutil.move(str(src), str(dst))
        return {"ok": True, "intent": intent,
                "src": str(src), "dst": str(dst)}

    def _execute_terminal(self, command: str) -> dict:
        if SHELL_META_RE.search(command):
            return {"ok": False, "intent": "terminal", "refused": True,
                    "message": "Shell metacharacters are not allowed."}
        try:
            argv = shlex.split(command)
        except ValueError:
            return {"ok": False, "intent": "terminal", "refused": True,
                    "message": "Could not parse that command."}
        allowed = any(argv[:len(prefix)] == prefix and
                      # extra args only for git log -n style limits
                      (len(argv) == len(prefix) or
                       (prefix[:2] == ["git", "log"] and
                        re.fullmatch(r"-\d{1,3}", argv[-1] or "") and
                        len(argv) == len(prefix) + 1))
                      for prefix in ALLOWED_TERMINAL)
        if not allowed:
            return {"ok": False, "intent": "terminal", "refused": True,
                    "message": "Only allowlisted read-only commands run: " +
                               ", ".join(" ".join(a) for a in ALLOWED_TERMINAL)}
        return {"intent": "terminal", **self._runner(argv)}


# --------------------------------------------------------------------------
# HTTP server
# --------------------------------------------------------------------------

def make_handler(agent: Agent):
    class Handler(BaseHTTPRequestHandler):
        server_version = "MachiAgent/1.0"

        def log_message(self, fmt, *args):  # keep console quiet-ish
            sys.stderr.write("[machi-agent] " + (fmt % args) + "\n")

        # -- plumbing ------------------------------------------------------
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

        def _authed_device(self) -> str | None:
            header = self.headers.get("Authorization", "")
            token = header[7:].strip() if header.lower().startswith("bearer ") \
                else self.headers.get("X-Machi-Token", "").strip()
            return agent.tokens.verify(token)

        def _require_auth(self) -> bool:
            if self._authed_device():
                return True
            self._send(401, {"ok": False,
                             "error": "unauthorized — pair first, then send "
                                      "Authorization: Bearer <token>"})
            return False

        # -- routes --------------------------------------------------------
        def do_GET(self):
            parsed = urlparse(self.path)
            qs = parse_qs(parsed.query)
            if parsed.path == "/health":
                return self._send(200, {"ok": True, "service": "machi-agent"})
            if not self._require_auth():
                return
            if parsed.path == "/status":
                return self._send(200, {"ok": True,
                                        "system": system_info(agent.home),
                                        "mock": agent.mock})
            if parsed.path == "/clipboard":
                return self._send(200, {"ok": True,
                                        "text": agent.clipboard.get()})
            if parsed.path == "/files/search":
                q = (qs.get("q") or [""])[0]
                limit = int((qs.get("limit") or ["20"])[0] or 20)
                return self._send(200, {"ok": True, "query": q,
                                        "results": agent.search_files(q, limit)})
            return self._send(404, {"ok": False, "error": "not found"})

        def do_POST(self):
            parsed = urlparse(self.path)
            data = self._body()
            if parsed.path == "/pair":
                result = agent.pair(str(data.get("code", "")),
                                    str(data.get("device_name", "")))
                return self._send(200 if result["ok"] else 401, result)
            if not self._require_auth():
                return
            if parsed.path == "/command":
                result = agent.execute(str(data.get("text", "")),
                                       confirm=bool(data.get("confirm")))
                return self._send(200, result)
            if parsed.path == "/clipboard":
                agent.clipboard.set(str(data.get("text", "")))
                return self._send(200, {"ok": True})
            if parsed.path == "/files/search":
                q = str(data.get("q", ""))
                return self._send(200, {"ok": True, "query": q,
                                        "results": agent.search_files(
                                            q, int(data.get("limit", 20)))})
            return self._send(404, {"ok": False, "error": "not found"})

    return Handler


def default_token_path() -> Path:
    base = os.environ.get("MACHI_AGENT_DATA")
    if base:
        return Path(base) / "tokens.json"
    return Path.home() / ".machi-agent" / "tokens.json"


def serve(host: str = "0.0.0.0", port: int = DEFAULT_PORT,
          mock: bool = False) -> ThreadingHTTPServer:
    agent = Agent(mock=mock, token_path=default_token_path())
    server = ThreadingHTTPServer((host, port), make_handler(agent))
    code = agent.new_pairing_code()
    print("=" * 56)
    print("  MACHI AI Windows agent")
    print(f"  Listening on http://{host}:{port}  (mock={agent.mock})")
    print(f"  Pairing code (10 min, single use):  {code}")
    print("  On the phone: POST /pair {\"code\": \"......\", "
          "\"device_name\": \"my phone\"}")
    print("  Keep this window open. Ctrl+C stops the agent.")
    print("=" * 56, flush=True)
    server.agent = agent  # type: ignore[attr-defined]
    return server


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="MACHI AI Windows agent")
    ap.add_argument("--host", default="0.0.0.0",
                    help="bind address (default 0.0.0.0 for LAN pairing; "
                         "use 127.0.0.1 for same-PC only)")
    ap.add_argument("--port", type=int, default=DEFAULT_PORT)
    ap.add_argument("--mock", action="store_true",
                    help="record open/close actions instead of doing them")
    args = ap.parse_args(argv)
    server = serve(args.host, args.port, mock=args.mock)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nMACHI agent stopped.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
