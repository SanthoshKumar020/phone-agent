"""Worker 6 reliability: duplicate execution, timeouts, cancellation of
bad input, error-recovery messages, confirmation flow, concurrency.

Run:  python -m unittest discover -s tests -v   (from windows-agent/)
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

from machi_agent import Agent, Clipboard, make_handler
from http.server import ThreadingHTTPServer


class ReliabilityBase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.home = Path(self.tmp.name)
        (self.home / "Downloads").mkdir()
        (self.home / "Documents").mkdir()
        self.agent = Agent(home=self.home, mock=True,
                           token_path=self.home / "tokens.json",
                           clipboard=Clipboard("memory"))

    def tearDown(self):
        self.tmp.cleanup()


class TestNoDuplicateExecution(ReliabilityBase):
    def test_same_request_id_executes_once(self):
        r1 = self.agent.execute("chrome open pannu", request_id="req-1",
                                device_id="phone")
        r2 = self.agent.execute("chrome open pannu", request_id="req-1",
                                device_id="phone")
        self.assertTrue(r1["ok"])
        self.assertTrue(r2["ok"])
        self.assertTrue(r2.get("duplicate"))
        self.assertEqual(len(self.agent.opened), 1)  # not opened twice

    def test_different_request_id_executes_again(self):
        self.agent.execute("chrome open pannu", request_id="req-1",
                           device_id="phone")
        r = self.agent.execute("chrome open pannu", request_id="req-2",
                               device_id="phone")
        self.assertFalse(r.get("duplicate"))
        self.assertEqual(len(self.agent.opened), 2)

    def test_same_request_id_other_device_executes(self):
        self.agent.execute("chrome open pannu", request_id="req-1",
                           device_id="phone")
        r = self.agent.execute("chrome open pannu", request_id="req-1",
                               device_id="tablet")
        self.assertFalse(r.get("duplicate"))
        self.assertEqual(len(self.agent.opened), 2)

    def test_no_request_id_always_executes(self):
        self.agent.execute("chrome open pannu")
        self.agent.execute("chrome open pannu")
        self.assertEqual(len(self.agent.opened), 2)

    def test_confirmed_retry_is_duplicate_not_already_exists(self):
        # Two-step confirm: token first, then confirmed execution.
        ask = self.agent.execute("create folder Projects",
                                 device_id="phone")
        self.assertTrue(ask["confirm_required"])
        r1 = self.agent.execute(
            "create folder Projects", confirm=True,
            confirm_token=ask["confirm_token"],
            request_id="mk-1", device_id="phone")
        # Retry (e.g. response lost): same request_id, token already
        # spent — must return the cached result, not re-execute.
        r2 = self.agent.execute(
            "create folder Projects", confirm=True,
            confirm_token=ask["confirm_token"],
            request_id="mk-1", device_id="phone")
        self.assertTrue(r1["ok"])
        self.assertTrue(r2["ok"] and r2.get("duplicate"))
        self.assertTrue((self.home / "Projects").is_dir())


class TestConfirmationFlow(ReliabilityBase):
    def test_unconfirmed_does_not_execute_then_confirm_does(self):
        r = self.agent.execute("create folder Projects")
        self.assertTrue(r["confirm_required"])
        self.assertIn("confirm", r["message"].lower())
        self.assertFalse((self.home / "Projects").exists())
        r = self.agent.execute("create folder Projects", confirm=True)
        self.assertTrue(r["ok"])
        self.assertTrue((self.home / "Projects").is_dir())

    def test_sensitive_refused_even_confirmed_with_recovery_message(self):
        r = self.agent.execute("otp enter pannu", confirm=True)
        self.assertFalse(r["ok"])
        self.assertTrue(r["refused"])
        self.assertIn("personally", r["message"])


class TestErrorRecovery(ReliabilityBase):
    def test_opener_exception_becomes_recovery_message_not_crash(self):
        def boom(kind, target):
            raise RuntimeError("opener exploded")
        self.agent._opener = boom
        r = self.agent.execute("open chrome")  # must not raise
        self.assertFalse(r["ok"])
        self.assertIn("try", r["message"].lower())
        # agent still usable afterwards
        self.agent._opener = self.agent._default_opener
        self.assertTrue(self.agent.execute("open chrome")["ok"])

    def test_ui_exception_becomes_recovery_message(self):
        class BoomUia:
            def click(self, target, confirm=False):
                raise RuntimeError("uia exploded")
        self.agent.uia = BoomUia()
        r = self.agent.execute("click save")  # must not raise
        self.assertFalse(r["ok"])
        self.assertIn("try", r["message"].lower())

    def test_terminal_timeout_reported_not_hung(self):
        self.agent._runner = lambda argv: {
            "ok": False, "argv": argv, "error": "command timed out"}
        start = time.time()
        r = self.agent.execute("run git status")
        self.assertLess(time.time() - start, 5)
        self.assertFalse(r["ok"])
        self.assertIn("timed out", r["error"])

    def test_unknown_and_empty_give_suggestions(self):
        for text in ("sing a song", "", "   "):
            r = self.agent.execute(text)
            self.assertFalse(r["ok"], text)
            self.assertIn("open chrome", r["message"])  # recovery hint

    def test_copy_missing_source_error_message(self):
        r = self.agent.execute("copy Documents/nope.txt to Documents/x.txt",
                               confirm=True)
        self.assertFalse(r["ok"])
        self.assertIn("not found", r["error"])


class TestConcurrency(ReliabilityBase):
    def test_executions_are_serialized(self):
        active = []
        peak = [0]
        lock = threading.Lock()

        def slow_opener(kind, target):
            with lock:
                active.append(1)
                peak[0] = max(peak[0], len(active))
            time.sleep(0.15)
            with lock:
                active.pop()
            return {"ok": True, "kind": kind, "target": target}

        self.agent._opener = slow_opener
        threads = [threading.Thread(
            target=self.agent.execute, args=("open chrome",))
            for _ in range(4)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=10)
        self.assertEqual(peak[0], 1)  # never two commands at once


class TestHttpReliability(ReliabilityBase):
    def setUp(self):
        super().setUp()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0),
                                          make_handler(self.agent))
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever,
                         daemon=True).start()
        code = self.agent.new_pairing_code()
        status, body = self._req("POST", "/pair",
                                 {"code": code, "device_name": "phone"})
        assert status == 200, body
        self.token = body["token"]

    def tearDown(self):
        self.server.shutdown()
        super().tearDown()

    def _req(self, method, path, body=None, token=None):
        # Fresh nonce+timestamp: harmless if the handler ignores them,
        # required if replay guard is on.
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

    def test_phone_field_aliases_command_and_confirmed(self):
        # Android DeviceLink sends {"command": ..., "confirmed": ...};
        # the agent must accept that spelling, not just text/confirm.
        status, body = self._req(
            "POST", "/command",
            {"command": "create folder FromPhone", "confirmed": True},
            self.token)
        self.assertEqual(status, 200)
        self.assertTrue(body["confirm_required"], body)
        status, body = self._req(
            "POST", "/command",
            {"command": "create folder FromPhone", "confirmed": True,
             "confirm_token": body["confirm_token"]},
            self.token)
        self.assertEqual(status, 200)
        self.assertTrue(body["ok"], body)
        self.assertTrue((self.home / "FromPhone").is_dir())

    def test_http_duplicate_request_id(self):
        payload = {"text": "open notepad", "request_id": "http-1"}
        _, r1 = self._req("POST", "/command", payload, self.token)
        _, r2 = self._req("POST", "/command", payload, self.token)
        self.assertTrue(r1["ok"])
        self.assertTrue(r2.get("duplicate"))
        self.assertEqual(len(self.agent.opened), 1)

    def test_malformed_limit_is_json_error_and_server_survives(self):
        status, body = self._req("GET", "/files/search?q=x&limit=abc",
                                 token=self.token)
        self.assertIn(status, (200, 400))
        self.assertIn("ok", body)  # JSON, not a dropped connection
        status, body = self._req("GET", "/health")
        self.assertEqual((status, body["ok"]), (200, True))
        status, body = self._req("GET", "/audit?limit=xyz",
                                 token=self.token)
        self.assertIn(status, (200, 400))
        self.assertIn("ok", body)


if __name__ == "__main__":
    unittest.main()
