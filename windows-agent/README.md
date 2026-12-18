# MACHI AI — Windows Agent

Runs on your Windows PC and lets your phone (MACHI AI app) control it
over your home Wi-Fi. **Python standard library only — no pip install
needed.** Optional `psutil` gives nicer CPU/RAM/battery numbers.

## Run

```bat
python machi_agent.py
```

The console shows a **6-digit pairing code** (valid 10 minutes, single
use). Keep the window open; `Ctrl+C` stops the agent.

Options: `--port 8765` (default), `--host 127.0.0.1` (same-PC only,
no LAN pairing), `--mock` (record open/close actions instead of doing
them — for testing on Linux/dev machines).

> Windows Firewall will ask once — allow it on **Private** networks only.
> Never port-forward this agent to the internet.

## Pairing + auth

```http
POST /pair            {"code": "123456", "device_name": "my phone"}
→ {"ok": true, "device_id": "...", "token": "..."}   (token shown once)
```

Every other endpoint needs `Authorization: Bearer <token>`
(or `X-Machi-Token: <token>`). Tokens are generated with `secrets`;
only their SHA-256 hash is stored in `~/.machi-agent/tokens.json`
(override the folder with `MACHI_AGENT_DATA`). Wrong pairing codes are
rate-limited (5 attempts, then the code dies).

## Endpoints

| Method | Path | Auth | What |
|---|---|---|---|
| GET | `/health` | – | bare liveness, no info |
| POST | `/pair` | code | exchange pairing code for a token |
| GET | `/status` | token | CPU / RAM / disk / battery / OS |
| POST | `/command` | token | `{"text": "...", "confirm": false}` |
| GET/POST | `/clipboard` | token | read / set clipboard text |
| GET/POST | `/files/search?q=resume` | token | search your user folders |

## Commands (English + Tanglish)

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

- No unauthenticated control — everything except `/health` needs a token.
- **Delete is never executed**, even with confirm. Delete in Explorer
  yourself so it lands in the Recycle Bin.
- **Payment / OTP / password / PIN commands are refused** — those steps
  are always yours to type.
- File paths can't escape your home folders; overwrites are refused.
- Clipboard is capped at 20,000 characters; request bodies at 64 KB.

## Tests

```bash
python -m unittest discover -s tests -v
```

Tests run anywhere (Linux included) — mock mode records app launches
instead of performing them.
