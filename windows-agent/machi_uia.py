#!/usr/bin/env python3
"""
MACHI AI — Windows UI Automation (UIA-first) layer.

Lets the agent see and operate the foreground Windows UI the way a
screen reader does: walk the UIA element tree, prune it down to the
elements a human would name, then click / type / scroll by element
Name or AutomationId using UIA control patterns (Invoke, Toggle,
SelectionItem, Value, Scroll) — never raw screen coordinates unless
every pattern is missing, and even then the result says so.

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

try:  # optional, Windows-only in practice
    from pywinauto import Desktop as _Desktop  # type: ignore
except Exception:  # pragma: no cover - exercised on Linux (absent)
    _Desktop = None  # type: ignore

IS_WINDOWS = sys.platform.startswith("win")
PYWINAUTO_AVAILABLE = _Desktop is not None

MAX_DEPTH = 14          # raw tree walk
MAX_RAW_NODES = 800     # raw tree walk budget across all windows
MAX_WINDOWS = 10
PRUNE_MAX_DEPTH = 10
PRUNE_MAX_NODES = 300
PRUNE_MAX_CHILDREN = 60
MAX_NAME_CHARS = 120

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
              patterns=None, children=None, element=None) -> dict:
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
        "_el": element,
    }


def public_node(node: dict) -> dict:
    """JSON-safe copy (drops the live `_el` handle)."""
    return {k: ([public_node(c) for c in v] if k == "children" else v)
            for k, v in node.items() if not k.startswith("_")}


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

    def click_input(self):
        self._record("click_input")

    def type_keys(self, text, **_kw):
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
    wrapper = make_node("", "", "Pane", children=[save, search, agree,
                                                  hidden])
    window = make_node("Untitled - Notepad", "", "Window",
                       class_name="Notepad",
                       children=[wrapper, editor])
    return [window]


# --------------------------------------------------------------------------
# Controller
# --------------------------------------------------------------------------

class UIAController:
    """UIA-first screen control. Inject `tree_provider` in tests;
    `mock=True` uses the fake sample tree; otherwise pywinauto."""

    def __init__(self, mock: bool = False, tree_provider=None):
        self.mock = mock
        self.actions: list = []            # mock-mode pattern calls
        self._tree_provider = tree_provider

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
    def tree(self) -> list[dict]:
        if self._tree_provider is not None:
            return self._tree_provider()
        if self.mock:
            return sample_tree(self.actions)
        return self._pywinauto_tree()

    def _pywinauto_tree(self) -> list[dict]:  # pragma: no cover - Windows
        desktop = _Desktop(backend="uia")
        try:
            windows = desktop.windows(visible_only=True)
        except Exception:
            windows = desktop.windows()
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
                patterns=patterns, element=wrapper)
            if depth < MAX_DEPTH:
                for child in safe(lambda: wrapper.children(), []) or []:
                    built = build(child, depth + 1)
                    if built is not None:
                        node["children"].append(built)
            return node

        roots = []
        for win in windows[:MAX_WINDOWS]:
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
                "windows": pruned["windows"], "stats": pruned["stats"]}

    # -- element lookup with a helpful not-found message -------------------
    def _locate(self, action: str, target: str):
        """(node, error_dict). Exactly one of the two is not None."""
        try:
            roots = self.tree()
        except Exception as exc:
            return None, {"ok": False, "action": action, "fallback": True,
                          "message": f"Screen read panna mudiyala ({exc})."}
        found = find_element(roots, target)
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

    # -- click via patterns -------------------------------------------------
    def click(self, target: str) -> dict:
        ok, _ = self.available()
        if not ok:
            return self._fallback("click")
        node, error = self._locate("click", target)
        if error:
            return error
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
        for via, fn in attempts:
            try:
                fn()
                return {"ok": True, "action": "click", "via": via,
                        "target": self._target_info(node),
                        "message": f"'{node['name'] or target}' click "
                                   f"panniten machi ({via})."}
            except Exception:
                continue
        # Last resort only: a coordinate click on the element's own rect.
        try:
            el.click_input()
            return {"ok": True, "action": "click",
                    "via": "click_input-fallback",
                    "target": self._target_info(node),
                    "message": f"'{node['name'] or target}' click panniten "
                               "machi (pattern illa, element mela direct "
                               "click)."}
        except Exception:
            return {"ok": False, "action": "click", "fallback": True,
                    "target": self._target_info(node),
                    "message": f"'{node['name'] or target}' irukku aana "
                               "click panna mudiyala machi — nee oru "
                               "click pannidu, apram naan continue panren."}

    # -- type via Value pattern ---------------------------------------------
    def type_text(self, text: str, target: str | None = None) -> dict:
        ok, _ = self.available()
        if not ok:
            return self._fallback("type")
        if target:
            node, error = self._locate("type", target)
            if error:
                return error
        else:
            node = self._first_editable()
            if node is None:
                return {"ok": False, "action": "type", "fallback": True,
                        "message": "Type panna field edhuvum kaanom machi. "
                                   "Field peru sollu ('type hello in "
                                   "search') illa first andha box click pannu."}
        el = node.get("_el")
        attempts = [
            ("value-pattern", lambda: _set_value(el, text)),
            ("set_edit_text", lambda: el.set_edit_text(text)),
        ]
        for via, fn in attempts:
            try:
                fn()
                return {"ok": True, "action": "type", "via": via,
                        "target": self._target_info(node),
                        "chars": len(text),
                        "message": f"'{node['name'] or 'field'}' la type "
                                   f"panniten machi ({via})."}
            except Exception:
                continue
        try:  # focus + keystrokes, pywinauto special chars escaped
            el.set_focus()
            el.type_keys(_escape_type_keys(text), with_spaces=True)
            return {"ok": True, "action": "type", "via": "type_keys-fallback",
                    "target": self._target_info(node), "chars": len(text),
                    "message": f"'{node['name'] or 'field'}' la type "
                               "panniten machi (keystrokes)."}
        except Exception:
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
               target: str | None = None) -> dict:
        ok, _ = self.available()
        if not ok:
            return self._fallback("scroll")
        direction = (direction or "down").lower()
        if direction not in ("down", "up", "left", "right"):
            direction = "down"
        if target:
            node, error = self._locate("scroll", target)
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
        attempts = [
            ("scroll-pattern",
             lambda: el.iface_scroll.Scroll(horiz, vert)),
            ("scroll-method", lambda: el.scroll(direction)),
        ]
        for via, fn in attempts:
            try:
                fn()
                return {"ok": True, "action": "scroll", "via": via,
                        "direction": direction,
                        "target": self._target_info(node),
                        "message": f"{direction} scroll panniten machi "
                                   f"({via})."}
            except Exception:
                continue
        key = {"down": "{PGDN}", "up": "{PGUP}",
               "right": "{RIGHT}", "left": "{LEFT}"}[direction]
        try:
            el.set_focus()
            el.type_keys(key)
            return {"ok": True, "action": "scroll",
                    "via": "key-fallback", "direction": direction,
                    "target": self._target_info(node),
                    "message": f"{direction} scroll panniten machi "
                               "(Page key)."}
        except Exception:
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
