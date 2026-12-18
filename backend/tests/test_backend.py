"""Run:  python -m unittest discover -s tests -v   (from backend/)"""
import json
import sqlite3
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from machi_backend import Backend, make_handler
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


if __name__ == "__main__":
    unittest.main()
