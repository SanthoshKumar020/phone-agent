# MACHI AI — Windows Agent

Runs on your Windows PC and lets your phone (MACHI AI app) control it
over your home Wi-Fi. **Python standard library only — no pip install
needed** for the core agent. Optional packages unlock extras:

| Package | Unlocks | Install |
|---|---|---|
| `pywinauto` | UIA screen control: see the screen, click/type/scroll by element name | `pip install pywinauto` (Windows) |
| `pyautogui` | last-resort coordinate click/type/scroll when UIA + Win32 both fail | `pip install pyautogui` (Windows) |
| `qrcode` | pairing QR code printed in the console | `pip install qrcode` |
| `psutil` | nicer CPU/RAM/battery numbers | `pip install psutil` |

Without `pywinauto`, screen commands reply with a clear fallback
message ("pywinauto install pannu machi") and everything else —
open app, files, system info — keeps working.

## Run

```bat
python machi_agent.py
```

The console shows the PC's LAN IP, a **6-digit pairing code** (valid
**300 seconds**, single use), and a QR-pairing payload:

```
QR payload: machi://pair?ip=192.168.1.5&code=123456&exp=1766090000
```

With `qrcode` installed, an ASCII QR code of that payload is printed
too — scan it from the phone, or type the IP + code manually.
Keep the window open; `Ctrl+C` stops the agent.

Options: `--port 8765` (default), `--host 127.0.0.1` (same-PC only,
no LAN pairing), `--ip <lan-ip>` (override the IP advertised in the
QR payload), `--no-qr`, `--mock` (fake screen + recorded actions,
for testing on Linux/dev machines).

> Windows Firewall will ask once — allow it on **Private** networks only.
> Never port-forward this agent to the internet.

## Pairing + auth + scopes

```http
POST /pair   {"code": "123456", "device_name": "my phone",
              "scopes": ["status", "screen", "control"]}
→ {"ok": true, "device_id": "...", "token": "...", "scopes": [...]}
```

Every other endpoint needs `Authorization: Bearer <token>`
(or `X-Machi-Token: <token>`). Tokens are generated with `secrets`;
only their SHA-256 hash is stored in `~/.machi-agent/tokens.json`
(override the folder with `MACHI_AGENT_DATA`). Wrong pairing codes
are rate-limited (5 attempts, then the code dies).

Each device carries **scopes**; out-of-scope calls get `403`:

| Scope | Allows |
|---|---|
| `status` | `/status`, "system info" |
| `screen` | `/screen`, "screen la enna irukku" |
| `control` | `/command`, `/ui/click`, `/ui/type`, `/ui/scroll` |
| `clipboard` | `/clipboard` read/write |
| `files` | `/files/search`, find/organize commands |
| `admin` | list/revoke/re-scope **other** devices, mint pairing codes, full audit log |

Default pairing grants everything except `admin`. Ask for `admin`
explicitly in the `/pair` body only for a device you fully trust
(the person entering the code is standing at the PC). A device may
**narrow its own scopes** any time; widening needs an admin device.

**Revoke:** `POST /devices/<id>/revoke` or `DELETE /devices/<id>`
(self or admin; `me` works as the id). The token dies immediately.

**Audit log:** pairing, commands, UI actions, scope changes, revokes
and auth failures are appended to `~/.machi-agent/audit.log` (JSONL)
and readable via `GET /audit` (admin = everything, a device = only
its own events). Tokens, pairing codes and typed text are **never**
logged — typed text is recorded as a character count only.

## Screen control (UIA-first)

With `pywinauto` installed on Windows, the agent walks the UI
Automation tree of the open windows, **prunes** it (invisible and
offscreen elements dropped, unnamed wrapper panes collapsed, capped
at 300 elements), and acts on elements by **Name or AutomationId**
using UIA patterns — Invoke for buttons, Toggle for checkboxes,
SelectionItem for list/tab items, Value for text fields, Scroll for
scrollable areas. Fallback chain, in order: **UIA patterns → Win32
window messages** (`BM_CLICK` / `WM_SETTEXT` / `WM_VSCROLL`, no extra
install) **→ pywinauto element click/keystrokes → PyAutoGUI
coordinates last** (optional install). The reply always says which
rung acted (`"via": "invoke-pattern"`, `"win32-message"`,
`"pyautogui-last-resort"`, ...). Desktop/window handles and the
element tree are cached briefly (invalidated after every action),
AutomationId lookup (`click id:saveBtn`) hits an index, and waiting
for an element polls until a ~1.5 s deadline instead of fixed sleeps.
Element not found? The reply lists what *is* on screen.

## Endpoints

| Method | Path | Scope | What |
|---|---|---|---|
| GET | `/health` | – | bare liveness, no info |
| POST | `/pair` | code | exchange pairing code for a token |
| POST | `/pairing-code` | admin | mint a fresh code + QR payload |
| GET | `/status` | status | CPU / RAM / disk / battery / OS |
| GET | `/screen` | screen | pruned UIA tree + spoken summary |
| POST | `/command` | per intent | `{"text": "...", "confirm": false}` |
| POST | `/ui/click` | control | `{"target": "save"}` or `{"target": "id:saveBtn"}`; destructive targets need `"confirm": true` |
| POST | `/ui/type` | control | `{"text": "hello", "target": "search"}` |
| POST | `/ui/scroll` | control | `{"direction": "down", "target": "editor"}` |
| GET/POST | `/clipboard` | clipboard | read / set clipboard text |
| GET/POST | `/files/search?q=resume` | files | search your user folders |
| GET | `/devices` | any (admin = all) | paired devices + scopes |
| POST | `/devices/<id>/revoke` | self/admin | revoke a device |
| DELETE | `/devices/<id>` | self/admin | same |
| POST | `/devices/<id>/scopes` | self-narrow/admin | change scopes |
| GET | `/audit?limit=100` | any (admin = all) | audit log entries |

## Commands (English + Tanglish)

- `screen la enna irukku` · `what is on the screen`
- `click save` · `save button click pannu` · `click id:saveBtn`
- `type hello in search` · `search box la vanakkam type pannu` ·
  `type hello` (first text field)
- `scroll` · `scroll down pannu` · `keezha scroll pannu` ·
  `mela scroll pannu` · `scroll up in editor`
- `open chrome` · `chrome open pannu` · `vscode open pannu` ·
  `notepad thira` · `file explorer open pannu`
  (known apps only: chrome, edge, firefox, vscode, notepad, explorer,
  calculator, paint, terminal, word, excel, powerpoint, spotify)
- `search google for python` · `google la python search pannu`
- `open youtube.com` · `youtube.com open pannu`
- `system info` · `ram evlo irukku` · `battery status` · `storage evlo irukku`
- `find file resume` · `resume file kandupidi`
- `organize downloads` — **preview only**, nothing is moved
- `create folder Projects` · `rename a.txt to b.txt` ·
  `move x to Documents/x` · `copy x to y` · `close chrome`
  — all require `"confirm": true`, stay inside your home folders,
  and never overwrite
- `run git status` — terminal is an **allowlist** of read-only
  commands (`git status`, `dir`, `ls`, `python --version`, `whoami`,
  `hostname`, `ipconfig`, …). No shell, no metacharacters.

## Safety rules (built in, not optional)

- No unauthenticated control — everything except `/health` needs a
  token, and every endpoint checks the device's scopes.
- **Delete is never executed**, even with confirm — including
  clicking a Delete button. Delete in Explorer yourself so it lands
  in the Recycle Bin.
- **Payment / OTP / password / PIN commands are refused** — those
  steps are always yours to type, on screen too, confirm or not.
- **Destructive UI targets need confirm** — Discard, Don't save,
  Close, Shutdown, Restart, Sign out, Reset, Overwrite and friends
  reply `confirm_required` until re-sent with `"confirm": true`
  (both `/command` and `/ui/click`).
- File paths can't escape your home folders; overwrites are refused.
- Clipboard is capped at 20,000 characters; request bodies at 64 KB.

## Tests

```bash
python -m unittest discover -s tests -v
```

Tests run anywhere (Linux included) — mock mode drives a fake UIA
element tree and records the pattern calls instead of touching a
real screen.
