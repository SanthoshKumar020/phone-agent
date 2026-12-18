"""Round 2 reliability/security: parallel pairing-code brute force,
send/order task confirmation gate, body limits, handler error
survival, socket timeout.

Run: python3 -m unittest discover -s backend/tests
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


class Base(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.backend = Backend(Path(self.tmp.name) / "test.sqlite3",
                               admin_token=ADMIN)
        code = self.backend.create_pairing_code()["pairing_code"]
        reg = self.backend.register_device("pc", "windows", code)
        assert reg["ok"], reg
        self.device_id = reg["device_id"]

    def tearDown(self):
        self.tmp.cleanup()


class TestRegisterBurst(Base):
    def test_parallel_wrong_codes_are_rate_limited(self):
        self.backend.create_pairing_code()  # fresh code, cap reset
        results = []
        barrier = threading.Barrier(30)

        def guess():
            barrier.wait()
            results.append(
                self.backend.register_device("x", "windows", "000000"))

        threads = [threading.Thread(target=guess) for _ in range(30)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=10)
        limited = [r for r in results if r.get("rate_limited")]
        # Only the first MAX_REGISTER_FAILURES guesses may be checked;
        # the rest of the burst must be refused, not queued as guesses.
        self.assertGreaterEqual(len(limited), 20, results)
        self.assertLessEqual(len(self.backend._register_failures), 10)


class TestSendOrderTaskGate(Base):
    def test_send_order_buy_submit_discard_need_confirm(self):
        for text in ("click send", "click place order", "click buy now",
                     "click submit", "click discard"):
            r = self.backend.create_task(self.device_id, text)
            self.assertFalse(r["ok"], (text, r))
            self.assertTrue(r.get("confirm_required"), (text, r))
        self.assertEqual(self.backend.list_tasks(), [])  # none queued
        r = self.backend.create_task(self.device_id, "click send",
                                     confirm=True)
        self.assertTrue(r["ok"], r)

    def test_checkout_never_queued_even_confirmed(self):
        r = self.backend.create_task(self.device_id, "click checkout",
                                     confirm=True)
        self.assertFalse(r["ok"], r)
        self.assertTrue(r.get("refused"), r)
        self.assertEqual(self.backend.list_tasks(), [])


class TestHttpHardening(Base):
    def setUp(self):
        super().setUp()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0),
                                          make_handler(self.backend))
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever,
                         daemon=True).start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        super().tearDown()

    def _raw(self, method, path, data, token=None):
        headers = {"Content-Type": "application/json",
                   "X-Machi-Nonce": secrets.token_hex(16),
                   "X-Machi-Timestamp": str(int(time.time()))}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}{path}", method=method,
            data=data, headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, json.loads(resp.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read())

    def test_handler_has_finite_socket_timeout(self):
        timeout = make_handler(self.backend).timeout
        self.assertIsNotNone(timeout)
        self.assertGreater(timeout, 0)
        self.assertLessEqual(timeout, 30)

    def test_oversized_body_413_and_malformed_400(self):
        status, body = self._raw("POST", "/devices", b"x" * 70_000)
        self.assertEqual(status, 413, body)
        self.assertFalse(body["ok"])
        status, body = self._raw("POST", "/devices", b"{not json")
        self.assertEqual(status, 400, body)
        self.assertFalse(body["ok"])
        status, body = self._raw("GET", "/health", None)
        self.assertEqual((status, body["ok"]), (200, True))

    def test_handler_exception_is_json_500_and_server_survives(self):
        original = self.backend.list_devices

        def boom():
            raise RuntimeError("simulated failure")

        self.backend.list_devices = boom
        try:
            status, body = self._raw("GET", "/devices", None, token=ADMIN)
        finally:
            self.backend.list_devices = original
        self.assertEqual(status, 500, body)
        self.assertFalse(body["ok"])
        status, body = self._raw("GET", "/health", None)
        self.assertEqual((status, body["ok"]), (200, True))


if __name__ == "__main__":
    unittest.main()
