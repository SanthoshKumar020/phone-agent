"""Worker 6 reliability: no duplicate task execution, terminal-state
protection, cancellation, error-recovery messages.

Run:  python -m unittest discover -s tests -v   (from backend/)
"""
import json
import secrets
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from machi_backend import Backend, make_handler
from http.server import ThreadingHTTPServer

ADMIN = "test-admin-token"


class ReliabilityBase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.backend = Backend(Path(self.tmp.name) / "test.sqlite3",
                               admin_token=ADMIN)
        code = self.backend.create_pairing_code()["pairing_code"]
        reg = self.backend.register_device("pc", "windows", code)
        assert reg["ok"], reg
        self.device_id = reg["device_id"]
        self.token = reg["token"]

    def tearDown(self):
        self.tmp.cleanup()

    def queue(self, text="open chrome", **kw):
        result = self.backend.create_task(self.device_id, text, **kw)
        assert result["ok"], result
        return result


class TestNoDuplicateTasks(ReliabilityBase):
    def test_identical_active_task_is_deduped(self):
        first = self.queue()
        second = self.queue()  # e.g. controller retry after a timeout
        self.assertEqual(first["task"]["id"], second["task"]["id"])
        self.assertTrue(second.get("duplicate"))
        self.assertEqual(len(self.backend.list_tasks()), 1)

    def test_same_text_allowed_again_after_done(self):
        first = self.queue()
        self.backend.update_task(first["task"]["id"], "done", {"ok": True})
        second = self.queue()
        self.assertNotEqual(first["task"]["id"], second["task"]["id"])
        self.assertFalse(second.get("duplicate"))

    def test_same_text_other_device_not_deduped(self):
        code = self.backend.create_pairing_code()["pairing_code"]
        other = self.backend.register_device("pc2", "windows", code)
        first = self.queue()
        second = self.backend.create_task(other["device_id"], "open chrome")
        self.assertTrue(second["ok"])
        self.assertNotEqual(first["task"]["id"], second["task"]["id"])


class TestTaskTransitions(ReliabilityBase):
    def test_happy_path_queued_running_done(self):
        task = self.queue()["task"]
        r = self.backend.update_task(task["id"], "running")
        self.assertTrue(r["ok"])
        r = self.backend.update_task(task["id"], "done", {"ok": True})
        self.assertTrue(r["ok"])
        self.assertEqual(r["task"]["result"], {"ok": True})

    def test_done_is_terminal_result_preserved(self):
        task = self.queue()["task"]
        self.backend.update_task(task["id"], "done", {"ok": True})
        for status in ("queued", "running", "failed", "cancelled"):
            r = self.backend.update_task(task["id"], status,
                                         {"ok": False})
            self.assertFalse(r["ok"], status)
        final = self.backend.get_task(task["id"])
        self.assertEqual(final["status"], "done")
        self.assertEqual(final["result"], {"ok": True})

    def test_failed_is_terminal(self):
        task = self.queue()["task"]
        self.backend.update_task(task["id"], "failed", {"ok": False})
        self.assertFalse(self.backend.update_task(task["id"], "done")["ok"])
        self.assertEqual(self.backend.get_task(task["id"])["status"],
                         "failed")

    def test_running_cannot_go_back_to_queued(self):
        task = self.queue()["task"]
        self.backend.update_task(task["id"], "running")
        self.assertFalse(
            self.backend.update_task(task["id"], "queued")["ok"])
        self.assertEqual(self.backend.get_task(task["id"])["status"],
                         "running")

    def test_cancel_queued_task_then_device_cannot_complete_it(self):
        task = self.queue()["task"]
        r = self.backend.update_task(task["id"], "cancelled")
        self.assertTrue(r["ok"], r)
        self.assertEqual(r["task"]["status"], "cancelled")
        # Late device report must not resurrect a cancelled task.
        self.assertFalse(self.backend.update_task(
            task["id"], "done", {"ok": True})["ok"])
        self.assertEqual(self.backend.get_task(task["id"])["status"],
                         "cancelled")

    def test_cancel_running_task(self):
        task = self.queue()["task"]
        self.backend.update_task(task["id"], "running")
        self.assertTrue(
            self.backend.update_task(task["id"], "cancelled")["ok"])

    def test_bad_status_and_unknown_task_error_messages(self):
        task = self.queue()["task"]
        r = self.backend.update_task(task["id"], "exploded")
        self.assertFalse(r["ok"])
        self.assertIn("status", r["error"])
        r = self.backend.update_task("nope", "done")
        self.assertFalse(r["ok"])
        self.assertIn("unknown", r["error"])


class TestHttpReliability(ReliabilityBase):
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
        headers = {"Content-Type": "application/json",
                   "X-Machi-Nonce": secrets.token_hex(16),
                   "X-Machi-Timestamp": str(int(time.time()))}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}{path}", method=method,
            data=json.dumps(body).encode() if body is not None else None,
            headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, json.loads(resp.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read())

    def test_malformed_audit_limit_is_json_error_server_survives(self):
        status, body = self._req("GET", "/audit?limit=abc", token=ADMIN)
        self.assertIn(status, (200, 400))
        self.assertIn("ok", body)  # JSON, not a dropped connection
        status, body = self._req("GET", "/health")
        self.assertEqual((status, body["ok"]), (200, True))


if __name__ == "__main__":
    unittest.main()
