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
# 1. Admin mints a pairing code
POST /pairing-codes            Authorization: Bearer <admin token>
→ {"pairing_code": "123456", ...}          (10 min, single-use)

# 2. PC agent registers with that code
POST /devices                  {"name": "my pc", "platform": "windows",
                                "pairing_code": "123456"}
→ {"device_id": "...", "token": "..."}     (token shown once)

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
| POST | `/pairing-codes` | admin |
| POST | `/devices` | pairing code in body |
| GET | `/devices` | admin |
| GET | `/devices/me` | device |
| POST | `/tasks` | admin |
| GET | `/tasks` (`?device_id=`, `?status=`) | admin = all, device = own only |
| GET | `/tasks/<id>` | admin or owning device |
| PATCH | `/tasks/<id>` | admin or owning device |

Task statuses: `queued → running → done | failed`.

## Safety

- Pairing codes and device tokens are stored **only as SHA-256
  hashes** in SQLite; raw values are shown once at creation.
- A device token can see/complete **only its own tasks**.
- **Delete and payment/OTP/password/PIN tasks are rejected at queue
  time** and never reach a PC. State-changing tasks (create folder,
  rename/move/copy, close app) need `"confirm": true`.
- The Windows agent re-checks all of this on its side too.

## Tests

```bash
python -m unittest discover -s tests -v
```
