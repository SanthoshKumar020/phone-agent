# MACHI AI — Backend

Device registry + task queue (SQLite), for when the phone and PC are
not on the same Wi-Fi. **Python standard library only** — FastAPI is
not required. If you later want FastAPI, the `Backend` class in
`machi_backend.py` is framework-free and can be wrapped directly.

## Run

```bash
# set a stable admin token (recommended), otherwise one is generated
# and printed once at startup
MACHI_BACKEND_ADMIN_TOKEN=<long-random-string> python machi_backend.py
# → http://0.0.0.0:8766, db ./machi_backend.sqlite3
# options: --host, --port, --db  (or MACHI_BACKEND_DB)
```

Put it behind HTTPS (reverse proxy / tunnel) before exposing it
beyond your LAN — bearer tokens over plain HTTP on the open internet
can be sniffed.

## Flow

```http
# 1. Admin mints a pairing code (optionally capping the scopes it grants)
POST /pairing-codes            Authorization: Bearer <admin token>
                               {"scopes": ["status", "screen", "control"]}
→ {"pairing_code": "123456", "ttl_seconds": 300, ...}  (300 s, single-use)

# 2. PC agent registers with that code (may narrow scopes, never widen)
POST /devices                  {"name": "my pc", "platform": "windows",
                                "pairing_code": "123456",
                                "scopes": ["control"]}
→ {"device_id": "...", "token": "...", "scopes": [...]}  (token shown once)

# 3. Controller queues a task for that PC
POST /tasks                    Authorization: Bearer <admin token>
                               {"device_id": "...", "text": "open chrome"}

# 4. PC polls its own queue and reports back
GET   /tasks?status=queued     Authorization: Bearer <device token>
PATCH /tasks/<id>              {"status": "done", "result": {"ok": true}}
```

## Endpoints

| Method | Path | Auth |
|---|---|---|
| GET | `/health` | – (bare liveness) |
| POST | `/pairing-codes` | admin (optional `scopes` cap) |
| POST | `/devices` | pairing code in body |
| GET | `/devices` | admin |
| GET | `/devices/me` | device |
| POST | `/devices/<id>/revoke` | admin, or the device itself (`me`) |
| DELETE | `/devices/<id>` | admin, or the device itself (`me`) |
| POST/PATCH | `/devices/<id>/scopes` | admin |
| GET | `/audit?limit=100` | admin |
| POST | `/tasks` | admin |
| GET | `/tasks` (`?device_id=`, `?status=`) | admin = all, device = own only |
| GET | `/tasks/<id>` | admin or owning device |
| PATCH | `/tasks/<id>` | admin or owning device |

Task statuses: `queued → running → done | failed`.

## Safety

- Pairing codes and device tokens are stored **only as SHA-256
  hashes** in SQLite; raw values are shown once at creation. Codes
  expire after **300 s** and expired codes are purged on mint.
- Devices carry **scopes** (`status/screen/control/clipboard/files/
  admin`, same vocabulary as the Windows agent). Tasks queue only
  for devices with `control` (screen-read tasks: `screen` or
  `control`).
- **Revoke** kills a device's token immediately and fails its
  queued/running tasks. Pairing, registration, revoke, scope
  changes and task lifecycle are recorded in an **audit log**
  (`GET /audit`, admin only; no tokens/codes ever logged).
- A device token can see/complete **only its own tasks**.
- **Delete and payment/OTP/password/PIN tasks are rejected at queue
  time** and never reach a PC. State-changing tasks (create folder,
  rename/move/copy, close app) need `"confirm": true`.
- The Windows agent re-checks all of this on its side too.

## Tests

```bash
python -m unittest discover -s tests -v
```
