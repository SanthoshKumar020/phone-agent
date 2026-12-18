#!/usr/bin/env python3
"""
MACHI AI — Windows UI Automation (UIA-first) layer.

Lets the agent see and operate the foreground Windows UI the way a
screen reader does: walk the UIA element tree, prune it down to the
elements a human would name, then click / type / scroll by element
Name or AutomationId using UIA control patterns (Invoke, Toggle,
SelectionItem, Value, Scroll). Fallback chain, in order: UIA patterns
-> Win32 window messages (BM_CLICK / WM_SETTEXT / WM_VSCROLL via
ctypes, no extra dependency) -> pywinauto element click/keystrokes ->
PyAutoGUI coordinate click/type/scroll LAST (optional install). The
result's "via" always says which rung acted.

Fast paths: the pywinauto Desktop objects and top-level window handles
are cached (revalidated, short TTL), the element tree is cached for a
fraction of a second and invalidated after every successful action,
AutomationId lookups hit an index, and element waits poll immediately
then every ~50 ms until a deadline — no fixed sleeps.

Safety (enforced here, not just in the agent's text parser, so direct
/UIA callers get it too): delete / payment / OTP / password / PIN
targets or typed text are REFUSED outright, even with confirm.
Destructive-but-legitimate targets (Discard, Don't save, Close,
Shutdown, Restart, Sign out, Reset, Overwrite, ...) require
confirm=True.

`pywinauto` is OPTIONAL. Without it (or off Windows) every action
returns a clear fallback message instead of crashing, and the rest of
the agent (open app, files, system info, ...) keeps working:

    pip install pywinauto        # Windows only

For tests / Linux dev, `UIAController(mock=True)` drives a small fake
element tree whose elements record the pattern calls made on them.
"""

from __future__ import annotations

import re
import sys
import time

try:  # optional, Windows-only in practice
    from pywinauto import Desktop as _Desktop  # type: ignore
except Exception:  # pragma: no cover - exercised on Linux (absent)
    _Desktop = None  # type: ignore

try:  # optional LAST-resort coordinate backend; never required
    import pyautogui as _pyautogui  # type: ignore
except Exception:
    _pyautogui = None  # type: ignore

IS_WINDOWS = sys.platform.startswith("win")
PYWINAUTO_AVAILABLE = _Desktop is not None
PYAUTOGUI_AVAILABLE = _pyautogui is not None

MAX_DEPTH = 14          # raw tree walk
MAX_RAW_NODES = 800     # raw tree walk budget across all windows
MAX_WINDOWS = 10
PRUNE_MAX_DEPTH = 10
PRUNE_MAX_NODES = 300
PRUNE_MAX_CHILDREN = 60
MAX_NAME_CHARS = 120
TREE_CACHE_TTL = 0.35       # s; invalidated after every action anyway
WINDOW_CACHE_TTL = 2.0      # s; handles revalidated before reuse
WAIT_TIMEOUT = 1.5          # s; element-appear polling deadline
WAIT_POLL_INTERVAL = 0.05   # s between polls (first check is instant)

# Refused outright (confirm does NOT override): destructive deletion
# and credential/payment steps are always the human's own hands.
REFUSED_RE = re.compile(
    r"\b(delete|remove|erase|wipe|format|uninstall|destroy|"
    r"pay|payment|checkout|otp|one time (?:password|code)|password|"
    r"passwd|pin|cvv|upi|card number|bank transfer|transfer money|"
    r"send money)\b", re.IGNORECASE)
# Destructive but sometimes legitimate: needs explicit confirm=True.
# Send / order / buy / submit are here too: a message or order leaving
# the PC always needs the human's confirmation, never a bare click.
DESTRUCTIVE_RE = re.compile(
    r"^\s*(?:close|order)\s*$|\b(discard|don'?t save|do not save|"
    r"close without saving|shut ?down|restart|sign out|log ?out|"
    r"reset|overwrite|replace file|empty (?:the )?recycle|"
    r"clear (?:all|history|data|cache)|"
    r"send|place order|order now|buy(?: now)?|submit)\b",
    re.IGNORECASE)


def _classify_text(value) -> str:
    """'deleteBtn' / 'pay_now' -> 'delete btn' / 'pay now' for matching."""
    text = re.sub(r"(?<=[a-z0-9])(?=[A-Z])", " ", str(value or ""))
    return re.sub(r"[^A-Za-z0-9']+", " ", text).strip().lower()


def classify_target(*values) -> str:
    """'refused' | 'confirm' | 'ok' for an element name/id/request."""
    blob = " ".join(_classify_text(v) for v in values if v)
    if REFUSED_RE.search(blob):
        return "refused"
    if DESTRUCTIVE_RE.search(blob):
        return "confirm"
    return "ok"

# Control types a human would refer to by name; always kept when named.
INTERACTIVE_TYPES = {
    "Button", "Edit", "CheckBox", "RadioButton", "ComboBox", "ListItem",
    "MenuItem", "TabItem", "Hyperlink", "Slider", "Document", "TreeItem",
    "DataItem", "SplitButton", "Spinner", "ProgressBar",
}
# Wrapper types dropped (children promoted) when they carry no name/id.
WRAPPER_TYPES = {"Pane", "Group", "Custom", "Window", "TitleBar",
                 "ToolBar", "StatusBar", "ScrollBar", "Separator", "Thumb"}

# UIA ScrollAmount enum values (for IScrollProvider.Scroll).
_SCROLL_NO_AMOUNT = 2
_SCROLL_LARGE_DECREMENT = 0
_SCROLL_LARGE_INCREMENT = 4

FALLBACK_NO_UIA = (
    "Screen control illa machi: pywinauto install pannala / idhu Windows "
    "illa. PC la `pip install pywinauto` pannitu agent restart pannu. "
    "Adhu varaikkum open app / system info / file search commands work aagum."
)


def _clean_name(value) -> str:
    return re.sub(r"\s+", " ", str(value or "")).strip()[:MAX_NAME_CHARS]


def make_node(name="", automation_id="", control_type="", class_name="",
              rect=None, enabled=True, visible=True, offscreen=False,
              patterns=None, children=None, element=None,
              handle=None) -> dict:
    """One UIA element as a plain dict. `_el` is the live handle (never
    serialised); everything else is JSON-safe."""
    return {
        "name": _clean_name(name),
        "automation_id": str(automation_id or ""),
        "control_type": str(control_type or ""),
        "class_name": str(class_name or ""),
        "rect": list(rect) if rect else None,
        "enabled": bool(enabled),
        "visible": bool(visible),
        "offscreen": bool(offscreen),
        "patterns": list(patterns or []),
        "children": list(children or []),
        "handle": handle,          # HWND for Win32 fallback; not sent out
        "_el": element,
    }


def public_node(node: dict) -> dict:
    """JSON-safe copy (drops the live `_el` handle)."""
    return {k: ([public_node(c) for c in v] if k == "children" else v)
            for k, v in node.items()
            if not k.startswith("_") and k != "handle"}


# --------------------------------------------------------------------------
# Tree pruning — raw UIA trees are huge; keep what a human can name.
# --------------------------------------------------------------------------

def prune_tree(roots: list[dict], max_depth: int = PRUNE_MAX_DEPTH,
               max_nodes: int = PRUNE_MAX_NODES,
               max_children: int = PRUNE_MAX_CHILDREN) -> dict:
    """Prune raw roots -> {windows: [...], stats: {raw, kept, dropped}}.

    Rules: invisible/offscreen subtrees go; unnamed wrapper containers
    (Pane/Group/Custom/...) are dropped and their children promoted;
    named or interactive elements stay; depth/node/child caps bound
    the payload. Top-level windows always stay (they name the screen).
    """
    stats = {"raw": 0, "kept": 0}
    budget = [max_nodes]

    def walk(node: dict, depth: int, is_root: bool) -> list[dict]:
        stats["raw"] += 1
        if not is_root and (not node.get("visible", True)
                            or node.get("offscreen")):
            return []
        kids: list[dict] = []
        if depth < max_depth:
            for child in node.get("children", []):
                kids.extend(walk(child, depth + 1, False))
                if len(kids) >= max_children:
                    kids = kids[:max_children]
                    break
        named = bool(node.get("name") or node.get("automation_id"))
        keep = is_root or named or \
            node.get("control_type") in INTERACTIVE_TYPES
        if not keep:                      # unnamed wrapper: promote kids
            return kids
        if budget[0] <= 0:
            return []
        budget[0] -= 1
        stats["kept"] += 1
        out = public_node({**node, "children": []})
        out["children"] = kids
        return [out]

    windows: list[dict] = []
    for root in roots[:MAX_WINDOWS]:
        windows.extend(walk(root, 0, True))
    stats["dropped"] = stats["raw"] - stats["kept"]
    return {"windows": windows, "stats": stats}


def _iter_nodes(roots: list[dict]):
    for root in roots:
        yield root
        yield from _iter_nodes(root.get("children", []))


def find_element(roots: list[dict], query: str) -> dict:
    """Best match for `query` by AutomationId or Name.

    `id:<automation-id>` / `#<automation-id>` forces an id lookup.
    Scoring: id exact > name exact > name prefix > name substring >
    all query words present. Disabled/invisible elements are skipped
    unless nothing else matches. Returns {node, score, candidates}.
    """
    q = _clean_name(query).lower()
    if not q:
        return {"node": None, "score": 0, "candidates": []}
    id_only = q.startswith(("id:", "#"))
    if id_only:
        q = q.split(":", 1)[-1].lstrip("#").strip()
    scored: list[tuple[int, dict]] = []
    for node in _iter_nodes(roots):
        if node.get("offscreen") or not node.get("visible", True):
            continue
        name = node.get("name", "").lower()
        aid = node.get("automation_id", "").lower()
        score = 0
        if aid and aid == q:
            score = 100
        elif not id_only and name == q:
            score = 90
        elif not id_only and name.startswith(q):
            score = 70
        elif not id_only and q in name:
            score = 60
        elif not id_only and name and \
                all(w in name for w in q.split()):
            score = 40
        if id_only and score == 100:   # exact AutomationId: done, fast
            return {"node": node, "score": score + 5,
                    "candidates": [{"name": node["name"],
                                    "automation_id": node["automation_id"],
                                    "control_type": node["control_type"]}]}
        if score:
            if node.get("control_type") in INTERACTIVE_TYPES:
                score += 5
            if not node.get("enabled", True):
                score -= 30
            scored.append((score, node))
    scored.sort(key=lambda s: -s[0])
    candidates = [{"name": n["name"], "automation_id": n["automation_id"],
                   "control_type": n["control_type"]}
                  for _, n in scored[:5]]
    if not scored:
        return {"node": None, "score": 0, "candidates": []}
    return {"node": scored[0][1], "score": scored[0][0],
            "candidates": candidates}


def describe_screen(pruned: dict) -> str:
    """One speakable Tanglish summary: 'Screen la ... irukku'."""
    windows = pruned.get("windows", [])
    if not windows:
        return "Screen la edhuvum theriyala machi — oru window open pannu."
    parts = []
    for win in windows[:3]:
        title = win.get("name") or win.get("class_name") or "window"
        buttons, fields, links = [], [], []
        for node in _iter_nodes([win]):
            label = node.get("name")
            if not label or node is win:
                continue
            ct = node.get("control_type")
            if ct == "Button" and len(buttons) < 8:
                buttons.append(label)
            elif ct in ("Edit", "Document", "ComboBox") and len(fields) < 5:
                fields.append(label)
            elif ct == "Hyperlink" and len(links) < 5:
                links.append(label)
        seg = f"'{title}' window"
        if buttons:
            seg += f", buttons: {', '.join(buttons)}"
        if fields:
            seg += f", type panna fields: {', '.join(fields)}"
        if links:
            seg += f", links: {', '.join(links)}"
        parts.append(seg)
    return "Screen la " + "; ".join(parts) + " irukku machi."


# --------------------------------------------------------------------------
# Fake elements (mock mode / tests) — record every pattern call.
# --------------------------------------------------------------------------

class FakeElement:
    """Duck-typed stand-in for a pywinauto UIAWrapper."""

    def __init__(self, actions: list, label: str, patterns=()):
        self.actions = actions
        self.label = label
        self._patterns = set(patterns)

    def _record(self, action, *args):
        self.actions.append((action, self.label, *args))

    def invoke(self):
        if "Invoke" not in self._patterns:
            raise RuntimeError("no Invoke pattern")
        self._record("invoke")

    def toggle(self):
        if "Toggle" not in self._patterns:
            raise RuntimeError("no Toggle pattern")
        self._record("toggle")

    def select(self):
        if "SelectionItem" not in self._patterns:
            raise RuntimeError("no SelectionItem pattern")
        self._record("select")

    def set_edit_text(self, text):
        if "Value" not in self._patterns:
            raise RuntimeError("no Value pattern")
        self._record("set_value", text)

    def scroll(self, direction, amount="large"):
        if "Scroll" not in self._patterns:
            raise RuntimeError("no Scroll pattern")
        self._record("scroll", direction)

    def expand(self):
        if "ExpandCollapse" not in self._patterns:
            raise RuntimeError("no ExpandCollapse pattern")
        self._record("expand")

    def click_input(self):
        if "ClickInput" not in self._patterns:
            raise RuntimeError("no click_input")
        self._record("click_input")

    def type_keys(self, text, **_kw):
        if "TypeKeys" not in self._patterns:
            raise RuntimeError("no type_keys")
        self._record("type_keys", text)

    def set_focus(self):
        self._record("set_focus")


def sample_tree(actions: list) -> list[dict]:
    """Small Notepad-like tree for mock mode and tests."""
    def el(label, patterns=()):
        return FakeElement(actions, label, patterns)

    save = make_node("Save", "saveBtn", "Button", patterns=["Invoke"],
                     element=el("Save", ["Invoke"]))
    search = make_node("Search", "searchBox", "Edit", patterns=["Value"],
                       element=el("Search", ["Value"]))
    agree = make_node("I agree", "", "CheckBox", patterns=["Toggle"],
                      element=el("I agree", ["Toggle"]))
    editor = make_node("Text editor", "editor", "Document",
                       patterns=["Value", "Scroll"],
                       element=el("Text editor", ["Value", "Scroll"]))
    hidden = make_node("Secret", "secretBtn", "Button", visible=False,
                       patterns=["Invoke"],
                       element=el("Secret", ["Invoke"]))
    legacy = make_node("Legacy", "legacyBtn", "Button", patterns=[],
                       rect=[10, 10, 110, 50], handle=4242,
                       element=el("Legacy", []))
    plain = make_node("Plain", "plainBox", "Edit", patterns=[],
                      rect=[10, 60, 210, 90], handle=4243,
                      element=el("Plain", []))
    discard = make_node("Discard", "discardBtn", "Button",
                        patterns=["Invoke"],
                        element=el("Discard", ["Invoke"]))
    wrapper = make_node("", "", "Pane", children=[save, search, agree,
                                                  hidden, legacy, plain,
                                                  discard])
    window = make_node("Untitled - Notepad", "", "Window",
                       class_name="Notepad",
                       children=[wrapper, editor])
    return [window]


# --------------------------------------------------------------------------
# Fallback backends: Win32 messages, then PyAutoGUI coordinates LAST.
# Both are injectable so tests record calls instead of touching a screen.
# --------------------------------------------------------------------------

class Win32Backend:
    """ctypes SendMessageW rung: BM_CLICK / WM_SETTEXT / WM_VSCROLL.

    Needs the element's HWND (captured during the UIA walk). Raises on
    non-Windows / missing handle so the chain falls through.
    """
    _BM_CLICK, _WM_SETTEXT = 0x00F5, 0x000C
    _WM_VSCROLL, _WM_HSCROLL = 0x0115, 0x0114
    _SB_PAGEUP, _SB_PAGEDOWN = 2, 3

    def _send(self, handle, msg, wparam=0, lparam=0):
        if not IS_WINDOWS or not handle:
            raise RuntimeError("win32 backend unavailable / no handle")
        import ctypes
        result = ctypes.windll.user32.SendMessageW(  # type: ignore
            int(handle), msg, wparam, lparam)
        return result

    def click(self, handle):
        self._send(handle, self._BM_CLICK)

    def set_text(self, handle, text):
        if not IS_WINDOWS or not handle:
            raise RuntimeError("win32 backend unavailable / no handle")
        import ctypes
        buf = ctypes.create_unicode_buffer(text)  # lives across the call
        self._send(handle, self._WM_SETTEXT, 0, ctypes.addressof(buf))

    def scroll(self, handle, direction):
        if direction in ("down", "up"):
            self._send(handle, self._WM_VSCROLL,
                       self._SB_PAGEDOWN if direction == "down"
                       else self._SB_PAGEUP)
        else:
            self._send(handle, self._WM_HSCROLL,
                       self._SB_PAGEDOWN if direction == "right"
                       else self._SB_PAGEUP)


class PyAutoGUIBackend:
    """Coordinate rung of last resort (optional `pyautogui` install)."""

    def __init__(self, module=None):
        self._gui = module if module is not None else _pyautogui

    def _require(self):
        if self._gui is None:
            raise RuntimeError("pyautogui not installed")
        return self._gui

    def click(self, x, y):
        self._require().click(x, y)

    def type_text(self, x, y, text):
        gui = self._require()
        gui.click(x, y)
        gui.write(text, interval=0)

    def scroll(self, x, y, direction):
        gui = self._require()
        gui.moveTo(x, y)
        amount = 600
        if direction == "down":
            gui.scroll(-amount)
        elif direction == "up":
            gui.scroll(amount)
        elif direction == "right":
            gui.hscroll(amount)
        else:
            gui.hscroll(-amount)


class _RecordingWin32:
    """Mock Win32 rung: succeeds only with a handle, records the call."""
    def __init__(self, actions, fail=False):
        self.actions, self.fail = actions, fail
    def _go(self, action, handle, *args):
        if self.fail or not handle:
            raise RuntimeError("win32 rung unavailable")
        self.actions.append((action, handle, *args))
    def click(self, handle): self._go("win32_click", handle)
    def set_text(self, handle, text): self._go("win32_set_text", handle, text)
    def scroll(self, handle, direction): self._go("win32_scroll", handle, direction)


class _RecordingPyAutoGUI:
    """Mock PyAutoGUI rung: records coordinate calls."""
    def __init__(self, actions, fail=False):
        self.actions, self.fail = actions, fail
    def _go(self, action, *args):
        if self.fail:
            raise RuntimeError("pyautogui rung unavailable")
        self.actions.append((action, *args))
    def click(self, x, y): self._go("pyautogui_click", x, y)
    def type_text(self, x, y, text): self._go("pyautogui_type", x, y, text)
    def scroll(self, x, y, direction): self._go("pyautogui_scroll", x, y, direction)


def _center(node: dict) -> tuple[int, int]:
    rect = node.get("rect")
    if not rect or len(rect) != 4 or rect[2] <= rect[0] or rect[3] <= rect[1]:
        raise RuntimeError("element has no usable rect")
    return (int((rect[0] + rect[2]) / 2), int((rect[1] + rect[3]) / 2))


# --------------------------------------------------------------------------
# Controller
# --------------------------------------------------------------------------

class UIAController:
    """UIA-first screen control. Inject `tree_provider` in tests;
    `mock=True` uses the fake sample tree; otherwise pywinauto."""

    def __init__(self, mock: bool = False, tree_provider=None,
                 win32=None, pyautogui=None,
                 wait_timeout: float = WAIT_TIMEOUT,
                 poll_interval: float = WAIT_POLL_INTERVAL,
                 tree_cache_ttl: float = TREE_CACHE_TTL,
                 clock_fn=time.monotonic, sleep_fn=time.sleep):
        self.mock = mock
        self.actions: list = []            # mock-mode pattern calls
        self._tree_provider = tree_provider
        self.wait_timeout = wait_timeout
        self.poll_interval = poll_interval
        self.tree_cache_ttl = tree_cache_ttl
        self._clock, self._sleep = clock_fn, sleep_fn
        # Fallback rungs: recording fakes in mock, real backends otherwise.
        self.win32 = win32 or (_RecordingWin32(self.actions) if mock
                               else Win32Backend())
        self.pyautogui = pyautogui or (
            _RecordingPyAutoGUI(self.actions) if mock
            else PyAutoGUIBackend())
        # Caches: Desktop objects, window handles/wrappers, element tree.
        self._desktops: dict = {}
        self._window_cache: list = []      # [(handle, wrapper)]
        self._window_cache_at = 0.0
        self._tree_cache: list[dict] | None = None
        self._tree_cache_at = 0.0
        self._id_index: dict[str, dict] = {}
        self.cache_stats = {"tree_hits": 0, "tree_misses": 0,
                            "window_hits": 0, "window_misses": 0}

    # -- availability ------------------------------------------------------
    def available(self) -> tuple[bool, str]:
        if self.mock or self._tree_provider is not None:
            return True, "mock" if self.mock else "injected"
        if not IS_WINDOWS:
            return False, FALLBACK_NO_UIA
        if not PYWINAUTO_AVAILABLE:
            return False, FALLBACK_NO_UIA
        return True, "pywinauto"

    def _fallback(self, action: str) -> dict:
        return {"ok": False, "action": action, "fallback": True,
                "message": FALLBACK_NO_UIA}

    # -- tree acquisition --------------------------------------------------
    def invalidate_cache(self) -> None:
        """Drop the element-tree cache (screen changed / after actions)."""
        self._tree_cache = None
        self._id_index = {}

    def tree(self, force_refresh: bool = False) -> list[dict]:
        now = self._clock()
        if (not force_refresh and self._tree_cache is not None
                and now - self._tree_cache_at < self.tree_cache_ttl):
            self.cache_stats["tree_hits"] += 1
            return self._tree_cache
        self.cache_stats["tree_misses"] += 1
        if self._tree_provider is not None:
            roots = self._tree_provider()
        elif self.mock:
            roots = sample_tree(self.actions)
        else:
            roots = self._pywinauto_tree()
        self._tree_cache, self._tree_cache_at = roots, now
        self._id_index = {
            n["automation_id"].lower(): n for n in _iter_nodes(roots)
            if n.get("automation_id") and n.get("visible", True)
            and not n.get("offscreen")}
        return roots

    def _desktop(self, backend: str = "uia"):
        if backend not in self._desktops:
            self._desktops[backend] = _Desktop(backend=backend)
        return self._desktops[backend]

    def _windows(self) -> list:
        """Top-level windows, handles cached + revalidated (fast path)."""
        now = self._clock()
        if (self._window_cache
                and now - self._window_cache_at < WINDOW_CACHE_TTL):
            try:
                if all(w.is_visible() for _h, w in self._window_cache):
                    self.cache_stats["window_hits"] += 1
                    return [w for _h, w in self._window_cache]
            except Exception:
                pass  # stale handle: refresh below
        self.cache_stats["window_misses"] += 1
        desktop = self._desktop("uia")
        try:
            windows = desktop.windows(visible_only=True)
        except Exception:
            windows = desktop.windows()
        windows = list(windows)[:MAX_WINDOWS]
        self._window_cache = [
            (getattr(w, "handle", None), w) for w in windows]
        self._window_cache_at = now
        return windows

    def _pywinauto_tree(self) -> list[dict]:  # pragma: no cover - Windows
        windows = self._windows()
        budget = [MAX_RAW_NODES]

        def build(wrapper, depth: int) -> dict | None:
            if budget[0] <= 0 or depth > MAX_DEPTH:
                return None
            budget[0] -= 1
            info = getattr(wrapper, "element_info", None)

            def safe(fn, default=None):
                try:
                    return fn()
                except Exception:
                    return default

            rect = safe(lambda: wrapper.rectangle())
            patterns = []
            for pat, iface in (("Invoke", "iface_invoke"),
                               ("Toggle", "iface_toggle"),
                               ("SelectionItem", "iface_selection_item"),
                               ("Value", "iface_value"),
                               ("Scroll", "iface_scroll"),
                               ("ExpandCollapse", "iface_expand_collapse"),
                               ("Text", "iface_text")):
                if safe(lambda i=iface: getattr(wrapper, i)) is not None:
                    patterns.append(pat)
            node = make_node(
                name=safe(lambda: wrapper.window_text(), "") or
                safe(lambda: info.name, ""),
                automation_id=safe(lambda: info.automation_id, ""),
                control_type=safe(lambda: info.control_type, ""),
                class_name=safe(lambda: info.class_name, ""),
                rect=[rect.left, rect.top, rect.right, rect.bottom]
                if rect else None,
                enabled=safe(lambda: wrapper.is_enabled(), True),
                visible=safe(lambda: wrapper.is_visible(), True),
                offscreen=bool(safe(lambda: wrapper.is_offscreen(), False)),
                patterns=patterns, element=wrapper,
                handle=safe(lambda: wrapper.handle))
            if depth < MAX_DEPTH:
                for child in safe(lambda: wrapper.children(), []) or []:
                    built = build(child, depth + 1)
                    if built is not None:
                        node["children"].append(built)
            return node

        roots = []
        for win in windows:
            built = build(win, 0)
            if built is not None:
                roots.append(built)
        return roots

    # -- screen ------------------------------------------------------------
    def screen(self) -> dict:
        ok, _ = self.available()
        if not ok:
            return self._fallback("screen")
        try:
            pruned = prune_tree(self.tree())
        except Exception as exc:  # COM hiccup: element vanished mid-walk
            return {"ok": False, "action": "screen", "fallback": True,
                    "message": f"Screen read panna mudiyala machi ({exc}). "
                               "Konjam wait panni marupadiyum kelu."}
        return {"ok": True, "action": "screen",
                "message": describe_screen(pruned),
                "windows": pruned["windows"], "stats": pruned["stats"],
                "cache": dict(self.cache_stats)}

    # -- element lookup with a helpful not-found message -------------------
    def wait_for(self, target: str, timeout: float | None = None):
        """Poll for `target` until found or deadline. First check is
        immediate; between polls sleep only the remaining slice.
        Returns (node_or_None, roots). No fixed sleeps."""
        deadline = self._clock() + (self.wait_timeout
                                     if timeout is None else timeout)
        roots: list[dict] = []
        while True:
            roots = self.tree(force_refresh=bool(roots))
            q = _clean_name(target).lower()
            if q.startswith(("id:", "#")):
                node = self._id_index.get(
                    q.split(":", 1)[-1].lstrip("#").strip())
                if node is not None:
                    return node, roots
            found = find_element(roots, target)
            if found["node"] is not None:
                return found["node"], roots
            remaining = deadline - self._clock()
            if remaining <= 0:
                return None, roots
            self._sleep(min(self.poll_interval, remaining))

    def _locate(self, action: str, target: str,
                timeout: float | None = None):
        """(node, error_dict). Exactly one of the two is not None."""
        try:
            node, roots = self.wait_for(target, timeout)
        except Exception as exc:
            return None, {"ok": False, "action": action, "fallback": True,
                          "message": f"Screen read panna mudiyala ({exc})."}
        found = {"node": node, "candidates": []}
        if found["node"] is None:
            visible = [n["name"] for n in _iter_nodes(roots)
                       if n.get("name") and n.get("visible", True)
                       and not n.get("offscreen")
                       and n.get("control_type") in INTERACTIVE_TYPES][:8]
            return None, {
                "ok": False, "action": action, "fallback": True,
                "message": f"'{target}' screen la kaanom machi. "
                           + (f" Irukkuradhu: {', '.join(visible)}. "
                              if visible else "")
                           + "'Screen la enna irukku' nu kelu, list solren.",
                "candidates": found["candidates"]}
        return found["node"], None

    @staticmethod
    def _target_info(node: dict) -> dict:
        return {"name": node["name"],
                "automation_id": node["automation_id"],
                "control_type": node["control_type"]}

    def _safety_gate(self, action: str, node: dict | None,
                     confirm: bool, *extra) -> dict | None:
        """Refusal / confirm-required dict, or None to proceed."""
        values = list(extra)
        if node is not None:
            values += [node.get("name"), node.get("automation_id")]
        verdict = classify_target(*values)
        label = (node or {}).get("name") or (extra[0] if extra else action)
        if verdict == "refused":
            return {"ok": False, "action": action, "refused": True,
                    "target": self._target_info(node) if node else None,
                    "message": f"'{label}' refused machi: delete / "
                               "payment / OTP / password steps nee dhaan "
                               "pannanum, confirm kuduthalum naan panna "
                               "maaten."}
        if verdict == "confirm" and not confirm:
            return {"ok": False, "action": action,
                    "confirm_required": True,
                    "target": self._target_info(node) if node else None,
                    "message": f"'{label}' destructive action machi — "
                               "confirm=true kudutha dhaan pannuven."}
        return None

    # -- click via patterns -------------------------------------------------
    def click(self, target: str, confirm: bool = False,
              timeout: float | None = None) -> dict:
        ok, _ = self.available()
        if not ok:
            return self._fallback("click")
        gate = self._safety_gate("click", None, confirm, target)
        if gate and gate.get("refused"):
            return gate
        node, error = self._locate("click", target, timeout)
        if error:
            return error
        gate = self._safety_gate("click", node, confirm, target)
        if gate:
            return gate
        el, ct = node.get("_el"), node.get("control_type")
        # Pattern order depends on the control: checkboxes toggle,
        # list/tab/radio items select, everything else invokes.
        attempts = []
        if ct == "CheckBox":
            attempts += [("toggle-pattern", lambda: el.toggle())]
        if ct in ("ListItem", "TabItem", "RadioButton", "TreeItem"):
            attempts += [("selection-pattern", lambda: el.select())]
        attempts += [
            ("invoke-pattern", lambda: _invoke(el)),
            ("toggle-pattern", lambda: el.toggle()),
            ("selection-pattern", lambda: el.select()),
            ("expand-pattern", lambda: el.expand()),
        ]
        attempts += [
            ("win32-message", lambda: self.win32.click(node.get("handle"))),
            ("click_input-fallback", lambda: el.click_input()),
            ("pyautogui-last-resort",
             lambda: self.pyautogui.click(*_center(node))),
        ]
        for via, fn in attempts:
            try:
                fn()
                self.invalidate_cache()
                return {"ok": True, "action": "click", "via": via,
                        "target": self._target_info(node),
                        "message": f"'{node['name'] or target}' click "
                                   f"panniten machi ({via})."}
            except Exception:
                continue
        if True:
            return {"ok": False, "action": "click", "fallback": True,
                    "target": self._target_info(node),
                    "message": f"'{node['name'] or target}' irukku aana "
                               "click panna mudiyala machi — nee oru "
                               "click pannidu, apram naan continue panren."}

    # -- type via Value pattern ---------------------------------------------
    def type_text(self, text: str, target: str | None = None,
                  confirm: bool = False,
                  timeout: float | None = None) -> dict:
        ok, _ = self.available()
        if not ok:
            return self._fallback("type")
        gate = self._safety_gate("type", None, True, target or "", text)
        if gate:      # credential/payment text or field: refused
            return gate
        if target:
            node, error = self._locate("type", target, timeout)
            if error:
                return error
            gate = self._safety_gate("type", node, True)
            if gate:
                return gate
        else:
            node = self._first_editable()
            if node is None:
                return {"ok": False, "action": "type", "fallback": True,
                        "message": "Type panna field edhuvum kaanom machi. "
                                   "Field peru sollu ('type hello in "
                                   "search') illa first andha box click pannu."}
        el = node.get("_el")

        def _type_keys():
            el.set_focus()
            el.type_keys(_escape_type_keys(text), with_spaces=True)

        attempts = [
            ("value-pattern", lambda: _set_value(el, text)),
            ("set_edit_text", lambda: el.set_edit_text(text)),
            ("win32-message",
             lambda: self.win32.set_text(node.get("handle"), text)),
            ("type_keys-fallback", _type_keys),
            ("pyautogui-last-resort",
             lambda: self.pyautogui.type_text(*_center(node), text)),
        ]
        for via, fn in attempts:
            try:
                fn()
                self.invalidate_cache()
                return {"ok": True, "action": "type", "via": via,
                        "target": self._target_info(node),
                        "chars": len(text),
                        "message": f"'{node['name'] or 'field'}' la type "
                                   f"panniten machi ({via})."}
            except Exception:
                continue
        if True:
            return {"ok": False, "action": "type", "fallback": True,
                    "target": self._target_info(node),
                    "message": f"'{node['name'] or 'field'}' la type panna "
                               "mudiyala machi — read-only a irukkalam. "
                               "Nee type pannidu."}

    def _first_editable(self) -> dict | None:
        try:
            roots = self.tree()
        except Exception:
            return None
        for node in _iter_nodes(roots):
            if node.get("control_type") in ("Edit", "Document", "ComboBox") \
                    and node.get("enabled", True) \
                    and node.get("visible", True) \
                    and not node.get("offscreen"):
                return node
        return None

    # -- scroll via Scroll pattern ------------------------------------------
    def scroll(self, direction: str = "down",
               target: str | None = None,
               timeout: float | None = None) -> dict:
        ok, _ = self.available()
        if not ok:
            return self._fallback("scroll")
        direction = (direction or "down").lower()
        if direction not in ("down", "up", "left", "right"):
            direction = "down"
        if target:
            node, error = self._locate("scroll", target, timeout)
            if error:
                return error
        else:
            node = self._first_scrollable()
            if node is None:
                return {"ok": False, "action": "scroll", "fallback": True,
                        "message": "Scroll panna edhuvum kaanom machi — "
                                   "indha screen scroll aagura maadhiri "
                                   "theriyala."}
        el = node.get("_el")
        horiz = _SCROLL_NO_AMOUNT
        vert = _SCROLL_NO_AMOUNT
        if direction == "down":
            vert = _SCROLL_LARGE_INCREMENT
        elif direction == "up":
            vert = _SCROLL_LARGE_DECREMENT
        elif direction == "right":
            horiz = _SCROLL_LARGE_INCREMENT
        else:
            horiz = _SCROLL_LARGE_DECREMENT
        key = {"down": "{PGDN}", "up": "{PGUP}",
               "right": "{RIGHT}", "left": "{LEFT}"}[direction]

        def _key():
            el.set_focus()
            el.type_keys(key)

        attempts = [
            ("scroll-pattern",
             lambda: el.iface_scroll.Scroll(horiz, vert)),
            ("scroll-method", lambda: el.scroll(direction)),
            ("win32-message",
             lambda: self.win32.scroll(node.get("handle"), direction)),
            ("key-fallback", _key),
            ("pyautogui-last-resort",
             lambda: self.pyautogui.scroll(*_center(node), direction)),
        ]
        for via, fn in attempts:
            try:
                fn()
                self.invalidate_cache()
                return {"ok": True, "action": "scroll", "via": via,
                        "direction": direction,
                        "target": self._target_info(node),
                        "message": f"{direction} scroll panniten machi "
                                   f"({via})."}
            except Exception:
                continue
        if True:
            return {"ok": False, "action": "scroll", "fallback": True,
                    "direction": direction,
                    "target": self._target_info(node),
                    "message": "Scroll panna mudiyala machi — mouse wheel "
                               "nee use pannidu."}

    def _first_scrollable(self) -> dict | None:
        try:
            roots = self.tree()
        except Exception:
            return None
        fallback = None
        for node in _iter_nodes(roots):
            if not node.get("visible", True) or node.get("offscreen"):
                continue
            if "Scroll" in node.get("patterns", []):
                return node
            if fallback is None and \
                    node.get("control_type") in ("Document", "List",
                                                 "Tree", "DataGrid"):
                fallback = node
        return fallback or (roots[0] if roots else None)


def _invoke(el) -> None:
    """InvokePattern, preferring the raw COM interface when present."""
    iface = getattr(el, "iface_invoke", None)
    if iface is not None:
        iface.Invoke()
        return
    el.invoke()


def _set_value(el, text: str) -> None:
    """ValuePattern.SetValue; refuses read-only fields."""
    iface = getattr(el, "iface_value", None)
    if iface is None:
        raise RuntimeError("no Value pattern")
    if getattr(iface, "CurrentIsReadOnly", False):
        raise RuntimeError("field is read-only")
    iface.SetValue(text)


def _escape_type_keys(text: str) -> str:
    """Escape pywinauto type_keys syntax chars so text types literally."""
    out = []
    for ch in text:
        if ch in "{}()+^%~[]":
            out.append("{" + ch + "}")
        elif ch == "\n":
            out.append("{ENTER}")
        else:
            out.append(ch)
    return "".join(out)
