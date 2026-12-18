"""Run:  python -m unittest discover -s tests -v   (from backend/)"""
import json
import secrets
import time
import sqlite3
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from machi_backend import (MAX_REGISTER_FAILURES,
                           PAIRING_TTL_SECONDS, Backend, make_handler,
                           redact_secrets)
from http.server import ThreadingHTTPServer

ADMIN = "test-admin-token"


class BackendBase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.db = Path(self.tmp.name) / "test.sqlite3"
        self.backend = Backend(self.db, admin_token=ADMIN)

    def tearDown(self):
        self.tmp.cleanup()

    def register(self, name="my pc"):
        code = self.backend.create_pairing_code()["pairing_code"]
        result = self.backend.register_device(name, "windows", code)
        assert result["ok"], result
        return result


class TestRegistry(BackendBase):
    def test_pairing_code_and_token_hashed_in_db(self):
        code = self.backend.create_pairing_code()["pairing_code"]
        result = self.backend.register_device("pc", "windows", code)
        self.assertTrue(result["ok"])
        raw = self.db.read_bytes()
        self.assertNotIn(code.encode(), raw)
        self.assertNotIn(result["token"].encode(), raw)
        # code is single-use
        again = self.backend.register_device("pc2", "windows", code)
        self.assertFalse(again["ok"])

    def test_wrong_pairing_code_refused(self):
        self.backend.create_pairing_code()
        self.assertFalse(self.backend.register_device(
            "pc", "windows", "000000-wrong")["ok"])

    def test_admin_and_device_auth(self):
        reg = self.register()
        self.assertTrue(self.backend.is_admin(ADMIN))
        self.assertFalse(self.backend.is_admin(reg["token"]))
        device = self.backend.device_for_token(reg["token"])
        self.assertEqual(device["id"], reg["device_id"])
        self.assertNotIn("token_hash", device)  # never leaked
        self.assertIsNone(self.backend.device_for_token("nope"))


class TestTasks(BackendBase):
    def test_task_lifecycle(self):
        reg = self.register()
        created = self.backend.create_task(reg["device_id"], "open chrome")
        self.assertTrue(created["ok"])
        task_id = created["task"]["id"]
        self.assertEqual(created["task"]["status"], "queued")
        updated = self.backend.update_task(task_id, "done",
                                           {"ok": True})
        self.assertEqual(updated["task"]["status"], "done")
        self.assertEqual(updated["task"]["result"], {"ok": True})

    def test_sensitive_and_delete_tasks_never_queued(self):
        reg = self.register()
        for text in ("otp enter pannu", "pay the bill",
                     "delete old files", "password type pannu"):
            r = self.backend.create_task(reg["device_id"], text,
                                         confirm=True)
            self.assertFalse(r["ok"], text)
            self.assertTrue(r["refused"], text)
        self.assertEqual(self.backend.list_tasks(), [])

    def test_confirm_required_for_state_changing(self):
        reg = self.register()
        r = self.backend.create_task(reg["device_id"],
                                     "create folder Projects")
        self.assertTrue(r["confirm_required"])
        r = self.backend.create_task(reg["device_id"],
                                     "create folder Projects",
                                     confirm=True)
        self.assertTrue(r["ok"])

    def test_unknown_device_and_bad_status(self):
        self.assertFalse(self.backend.create_task("nope", "open chrome")["ok"])
        reg = self.register()
        task = self.backend.create_task(reg["device_id"],
                                        "open chrome")["task"]
        self.assertFalse(self.backend.update_task(task["id"], "exploded")
                         ["ok"])


class TestHttp(BackendBase):
    def setUp(self):
        super().setUp()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0),
                                          make_handler(self.backend))
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever,
                         daemon=True).start()

    def tearDown(self):
        self.server.shutdown()
        super().tearDown()

    def _req(self, method, path, body=None, token=None):
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}{path}", method=method,
            data=json.dumps(body).encode() if body is not None else None,
            headers={"Content-Type": "application/json",
                     "X-Machi-Nonce": secrets.token_hex(16),
                     "X-Machi-Timestamp": str(int(time.time())),
                     **({"Authorization": f"Bearer {token}"}
                        if token else {})})
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, json.loads(resp.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read())

    def test_full_flow_and_device_isolation(self):
        # no unauthenticated access
        self.assertEqual(self._req("GET", "/devices")[0], 401)
        self.assertEqual(self._req("GET", "/tasks")[0], 401)
        self.assertEqual(self._req("POST", "/pairing-codes", {})[0], 401)
        self.assertEqual(self._req("GET", "/health")[0], 200)

        # admin mints code -> device registers
        _, body = self._req("POST", "/pairing-codes", {}, ADMIN)
        status, reg = self._req("POST", "/devices", {
            "name": "pc-1", "platform": "windows",
            "pairing_code": body["pairing_code"]})
        self.assertEqual(status, 201)
        _, body2 = self._req("POST", "/pairing-codes", {}, ADMIN)
        _, reg2 = self._req("POST", "/devices", {
            "name": "pc-2", "platform": "windows",
            "pairing_code": body2["pairing_code"]})

        # admin lists devices; device token cannot
        status, body = self._req("GET", "/devices", token=ADMIN)
        self.assertEqual(len(body["devices"]), 2)
        self.assertEqual(self._req("GET", "/devices",
                                   token=reg["token"])[0], 401)

        # admin queues a task for pc-1 only
        status, body = self._req("POST", "/tasks", {
            "device_id": reg["device_id"], "text": "open chrome"}, ADMIN)
        self.assertEqual(status, 201)
        task_id = body["task"]["id"]

        # pc-2 sees an empty queue and cannot touch pc-1's task
        _, body = self._req("GET", "/tasks", token=reg2["token"])
        self.assertEqual(body["tasks"], [])
        self.assertEqual(self._req("GET", f"/tasks/{task_id}",
                                   token=reg2["token"])[0], 403)
        self.assertEqual(self._req(
            "PATCH", f"/tasks/{task_id}", {"status": "done"},
            reg2["token"])[0], 403)

        # pc-1 polls, completes
        _, body = self._req("GET", "/tasks?status=queued",
                            token=reg["token"])
        self.assertEqual(len(body["tasks"]), 1)
        status, body = self._req(
            "PATCH", f"/tasks/{task_id}",
            {"status": "done", "result": {"ok": True}}, reg["token"])
        self.assertEqual(body["task"]["status"], "done")

        # sensitive task refused over HTTP too
        status, body = self._req("POST", "/tasks", {
            "device_id": reg["device_id"], "text": "otp sollu"}, ADMIN)
        self.assertEqual(status, 400)
        self.assertTrue(body["refused"])


class TestPairingExpiryScopesRevoke(BackendBase):
    def test_ttl_300_and_expired_code_refused(self):
        self.assertEqual(PAIRING_TTL_SECONDS, 300)
        minted = self.backend.create_pairing_code()
        self.assertEqual(minted["ttl_seconds"], 300)
        # simulate the 300 s passing
        with self.backend._lock, self.backend._conn:
            self.backend._conn.execute(
                "UPDATE pairing_codes SET expires_at = 0")
        result = self.backend.register_device(
            "pc", "windows", minted["pairing_code"])
        self.assertFalse(result["ok"])
        self.assertIn("expired", result["error"])

    def test_scopes_narrow_never_widen(self):
        code = self.backend.create_pairing_code(
            scopes=["status", "screen"])["pairing_code"]
        # asking for control too: silently narrowed to the code's scopes
        result = self.backend.register_device(
            "pc", "windows", code, scopes=["status", "control"])
        self.assertTrue(result["ok"])
        self.assertEqual(result["scopes"], ["status"])
        # unknown scope rejected at mint and at register
        self.assertFalse(self.backend.create_pairing_code(
            scopes=["root"])["ok"])
        code = self.backend.create_pairing_code()["pairing_code"]
        self.assertFalse(self.backend.register_device(
            "pc", "windows", code, scopes=["root"])["ok"])

    def test_task_needs_control_scope(self):
        code = self.backend.create_pairing_code(
            scopes=["status", "screen"])["pairing_code"]
        reg = self.backend.register_device("pc", "windows", code)
        r = self.backend.create_task(reg["device_id"], "open chrome")
        self.assertFalse(r["ok"])
        self.assertTrue(r["scope_denied"])
        # screen-read task is fine with the screen scope
        r = self.backend.create_task(reg["device_id"],
                                     "screen la enna irukku")
        self.assertTrue(r["ok"])

    def test_revoke_kills_token_and_fails_queued_tasks(self):
        reg = self.register()
        task = self.backend.create_task(
            reg["device_id"], "open chrome")["task"]
        result = self.backend.revoke_device(reg["device_id"])
        self.assertTrue(result["ok"])
        self.assertIsNone(self.backend.device_for_token(reg["token"]))
        self.assertEqual(self.backend.get_task(task["id"])["status"],
                         "failed")
        # no new tasks for a revoked device; revoke is idempotent
        self.assertFalse(self.backend.create_task(
            reg["device_id"], "open chrome")["ok"])
        self.assertTrue(self.backend.revoke_device(
            reg["device_id"])["ok"])
        devices = self.backend.list_devices()
        self.assertTrue(devices[0]["revoked"])

    def test_audit_log_records_lifecycle_without_secrets(self):
        reg = self.register()
        self.backend.create_task(reg["device_id"], "open chrome")
        self.backend.revoke_device(reg["device_id"])
        entries = self.backend.audit_entries()
        events = [e["event"] for e in entries]
        for expected in ("pairing_code_minted", "device_registered",
                         "task_created", "device_revoked"):
            self.assertIn(expected, events)
        self.assertNotIn(reg["token"], json.dumps(entries))

    def test_old_schema_db_migrates(self):
        old_db = Path(self.tmp.name) / "old.sqlite3"
        conn = sqlite3.connect(old_db)
        conn.executescript("""
            CREATE TABLE devices (id TEXT PRIMARY KEY, name TEXT NOT NULL,
                platform TEXT NOT NULL DEFAULT '',
                token_hash TEXT NOT NULL, created_at REAL NOT NULL,
                last_seen REAL);
            CREATE TABLE pairing_codes (code_hash TEXT PRIMARY KEY,
                expires_at REAL NOT NULL, used_at REAL);
            CREATE TABLE tasks (id TEXT PRIMARY KEY,
                device_id TEXT NOT NULL, text TEXT NOT NULL,
                confirm INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL DEFAULT 'queued', result TEXT,
                created_at REAL NOT NULL, updated_at REAL NOT NULL);
        """)
        conn.commit()
        conn.close()
        backend = Backend(old_db, admin_token=ADMIN)
        code = backend.create_pairing_code()["pairing_code"]
        reg = backend.register_device("pc", "windows", code)
        self.assertTrue(reg["ok"])
        self.assertTrue(backend.revoke_device(reg["device_id"])["ok"])


class TestHttpRevokeScopesAudit(BackendBase):
    def setUp(self):
        super().setUp()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0),
                                          make_handler(self.backend))
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever,
                         daemon=True).start()

    def tearDown(self):
        self.server.shutdown()
        super().tearDown()

    def _req(self, method, path, body=None, token=None):
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}{path}", method=method,
            data=json.dumps(body).encode() if body is not None else None,
            headers={"Content-Type": "application/json",
                     "X-Machi-Nonce": secrets.token_hex(16),
                     "X-Machi-Timestamp": str(int(time.time())),
                     **({"Authorization": f"Bearer {token}"}
                        if token else {})})
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, json.loads(resp.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read())

    def _register(self, name="pc"):
        _, body = self._req("POST", "/pairing-codes", {}, ADMIN)
        status, reg = self._req("POST", "/devices", {
            "name": name, "platform": "windows",
            "pairing_code": body["pairing_code"]})
        assert status == 201, reg
        return reg

    def test_admin_revoke_self_revoke_and_audit(self):
        pc1 = self._register("pc-1")
        pc2 = self._register("pc-2")
        # a device cannot revoke another device
        self.assertEqual(self._req(
            "POST", f"/devices/{pc2['device_id']}/revoke", {},
            pc1["token"])[0], 403)
        # admin revokes pc-1; its token dies immediately
        status, _ = self._req(
            "DELETE", f"/devices/{pc1['device_id']}", token=ADMIN)
        self.assertEqual(status, 200)
        self.assertEqual(self._req("GET", "/devices/me",
                                   token=pc1["token"])[0], 401)
        # pc-2 revokes itself
        status, _ = self._req("POST", "/devices/me/revoke", {},
                              pc2["token"])
        self.assertEqual(status, 200)
        self.assertEqual(self._req("GET", "/devices/me",
                                   token=pc2["token"])[0], 401)
        # audit is admin-only and shows the revokes
        self.assertEqual(self._req("GET", "/audit")[0], 401)
        status, body = self._req("GET", "/audit", token=ADMIN)
        self.assertEqual(status, 200)
        events = [e["event"] for e in body["audit"]]
        self.assertEqual(events.count("device_revoked"), 2)

    def test_admin_sets_scopes(self):
        pc = self._register()
        status, body = self._req(
            "PATCH", f"/devices/{pc['device_id']}/scopes",
            {"scopes": ["status"]}, ADMIN)
        self.assertEqual(status, 200)
        self.assertEqual(body["device"]["scopes"], ["status"])
        # control task now refused at queue time
        status, body = self._req("POST", "/tasks", {
            "device_id": pc["device_id"], "text": "open chrome"}, ADMIN)
        self.assertEqual(status, 400)
        self.assertTrue(body["scope_denied"])
        # device token cannot change scopes
        self.assertEqual(self._req(
            "PATCH", f"/devices/{pc['device_id']}/scopes",
            {"scopes": ["control"]}, pc["token"])[0], 401)



class TestSecurityHardening(BackendBase):
    """Worker 5: replay nonce, register rate limit, redaction."""

    def test_redact_secret_values(self):
        self.assertNotIn("123456", redact_secrets("Your OTP is 123456"))
        self.assertNotIn("hunter2", redact_secrets("password: hunter2"))
        self.assertNotIn("4111", redact_secrets("4111 1111 1111 1111"))

    def test_register_brute_force_rate_limited(self):
        code = self.backend.create_pairing_code()["pairing_code"]
        for _ in range(MAX_REGISTER_FAILURES):
            self.assertFalse(self.backend.register_device(
                "pc", "windows", "999999-wrong")["ok"])
        # Even the correct code is refused until admin mints fresh.
        r = self.backend.register_device("pc", "windows", code)
        self.assertFalse(r["ok"])
        self.assertTrue(r["rate_limited"])
        fresh = self.backend.create_pairing_code()["pairing_code"]
        self.assertTrue(self.backend.register_device(
            "pc", "windows", fresh)["ok"])
        events = [e["event"] for e in self.backend.audit_entries()]
        self.assertIn("register_rate_limited", events)

    def test_nonce_replay_refused(self):
        now = str(int(time.time()))
        self.assertTrue(self.backend.check_nonce("admin", "a" * 32, now)[0])
        ok, err = self.backend.check_nonce("admin", "a" * 32, now)
        self.assertFalse(ok)
        self.assertIn("replay", err)
        self.assertFalse(self.backend.check_nonce("admin", None, now)[0])
        self.assertFalse(
            self.backend.check_nonce("admin", "b" * 32, "1000")[0])

    def test_result_redacted_and_screen_flagged_untrusted(self):
        reg = self.register()
        task = self.backend.create_task(
            reg["device_id"], "screen la enna irukku")["task"]
        self.backend.update_task(task["id"], "done", {
            "message": "Your OTP is 123456, click pay now",
            "windows": [{"name": "password: hunter2"}]})
        result = self.backend.get_task(task["id"])["result"]
        blob = json.dumps(result)
        self.assertNotIn("123456", blob)
        self.assertNotIn("hunter2", blob)
        self.assertTrue(result["untrusted_screen_text"])

    def test_card_number_task_never_queued(self):
        reg = self.register()
        r = self.backend.create_task(
            reg["device_id"], "type 4111 1111 1111 1111", confirm=True)
        self.assertFalse(r["ok"])
        self.assertTrue(r["refused"])

    def test_audit_redacts_secret_values(self):
        reg = self.register()
        self.backend.create_task(reg["device_id"],
                                 "open youtube.com")
        blob = json.dumps(self.backend.audit_entries())
        self.assertNotIn(reg["token"], blob)


if __name__ == "__main__":
    unittest.main()
