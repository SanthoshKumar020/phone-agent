"""Round 2 reliability/security: send/order confirmation gate, body
limits that must not burn pairing attempts, handler error survival,
socket timeout, corrupt token store.

Run: python3 -m unittest discover -s windows-agent/tests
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

import machi_agent
import machi_uia
from machi_agent import Agent, Clipboard, TokenStore, make_handler
from http.server import ThreadingHTTPServer


def tree_with(actions, *labels):
    kids = [
        machi_uia.make_node(
            label, "", "Button", patterns=["Invoke"],
            element=machi_uia.FakeElement(actions, label, ["Invoke"]))
        for label in labels
    ]
    return [machi_uia.make_node("App", "", "Window", children=kids)]


class Base(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.home = Path(self.tmp.name)
        self.agent = Agent(home=self.home, mock=True,
                           token_path=self.home / "tokens.json",
                           clipboard=Clipboard("memory"))

    def tearDown(self):
        self.tmp.cleanup()


class TestSendOrderConfirmGate(Base):
    def test_classify_send_order_buy_submit_as_confirm(self):
        for label in ("Send", "Place order", "Order now", "Buy now",
                      "Buy", "Submit", "Send message"):
            self.assertEqual(machi_uia.classify_target(label), "confirm",
                             label)
        # Navigation / ordinary labels stay ungated.
        for label in ("Save", "Search", "Sender details", "Orders"):
            self.assertEqual(machi_uia.classify_target(label), "ok", label)

    def test_click_send_needs_confirm_token_then_executes(self):
        actions = []
        controller = machi_uia.UIAController(
            tree_provider=lambda: tree_with(actions, "Send", "Save"),
            wait_timeout=0)
        agent = Agent(home=self.home, mock=True, uia=controller)
        ask = agent.execute("click send", device_id="phone")
        self.assertFalse(ask["ok"], ask)
        self.assertTrue(ask.get("confirm_required"), ask)
        self.assertEqual(actions, [])  # nothing clicked yet
        done = agent.execute("click send", confirm=True,
                             confirm_token=ask["confirm_token"],
                             device_id="phone")
        self.assertTrue(done["ok"], done)
        self.assertEqual(actions, [("invoke", "Send")])

    def test_click_buy_now_unconfirmed_does_not_execute(self):
        actions = []
        controller = machi_uia.UIAController(
            tree_provider=lambda: tree_with(actions, "Buy now"),
            wait_timeout=0)
        agent = Agent(home=self.home, mock=True, uia=controller)
        r = agent.execute("click buy now", device_id="phone")
        self.assertTrue(r.get("confirm_required"), r)
        self.assertEqual(actions, [])


class TestTokenStoreCorrupt(Base):
    def test_non_dict_token_file_does_not_crash(self):
        path = self.home / "tokens.json"
        path.write_text('["not", "a", "dict"]', encoding="utf-8")
        store = TokenStore(path)
        device_id, token = store.issue("phone")
        self.assertEqual(store.verify(token), device_id)


class TestHttpHardening(Base):
    def setUp(self):
        super().setUp()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0),
                                          make_handler(self.agent))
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
        timeout = make_handler(self.agent).timeout
        self.assertIsNotNone(timeout)
        self.assertGreater(timeout, 0)
        self.assertLessEqual(timeout, 30)

    def test_oversized_and_malformed_pair_bodies_do_not_burn_attempts(self):
        code = self.agent.new_pairing_code()
        for _ in range(6):  # more than MAX_PAIRING_ATTEMPTS
            status, body = self._raw("POST", "/pair", b"x" * 70_000)
            self.assertEqual(status, 413, body)
            self.assertFalse(body["ok"])
        for _ in range(6):
            status, body = self._raw("POST", "/pair", b"{not json")
            self.assertEqual(status, 400, body)
            self.assertFalse(body["ok"])
        # The real code still pairs: garbage never counted as a guess.
        status, body = self._raw(
            "POST", "/pair",
            json.dumps({"code": code, "device_name": "phone"}).encode())
        self.assertEqual(status, 200, body)
        self.assertTrue(body["ok"])

    def test_handler_exception_is_json_500_and_server_survives(self):
        code = self.agent.new_pairing_code()
        status, body = self._raw(
            "POST", "/pair",
            json.dumps({"code": code, "device_name": "phone"}).encode())
        self.assertEqual(status, 200, body)
        token = body["token"]
        original = machi_agent.system_info

        def boom(home):
            raise RuntimeError("simulated failure")

        machi_agent.system_info = boom
        try:
            status, body = self._raw("GET", "/status", None, token=token)
        finally:
            machi_agent.system_info = original
        self.assertEqual(status, 500, body)
        self.assertFalse(body["ok"])
        status, body = self._raw("GET", "/health", None)
        self.assertEqual((status, body["ok"]), (200, True))


if __name__ == "__main__":
    unittest.main()
