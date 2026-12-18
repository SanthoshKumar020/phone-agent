"""Run:  python -m unittest discover -s tests -v   (from windows-agent/)"""
import json
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from machi_agent import (PAIRING_TTL_SECONDS, Agent, Clipboard, TokenStore,
                         make_handler, pairing_payload,
                         parse_command, parse_pairing_payload)
import machi_uia
from http.server import ThreadingHTTPServer


class AgentTestBase(unittest.TestCase):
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


class TestParser(unittest.TestCase):
    def test_open_app_english_and_tanglish(self):
        self.assertEqual(parse_command("open chrome"),
                         {"intent": "open_app", "app": "chrome"})
        self.assertEqual(parse_command("chrome open pannu")["app"], "chrome")
        self.assertEqual(parse_command("vscode open pannu")["app"], "vscode")
        self.assertEqual(parse_command("open vs code")["app"], "vscode")
        self.assertEqual(parse_command("notepad thira")["app"], "notepad")
        self.assertEqual(parse_command("file explorer open pannu")["app"],
                         "explorer")

    def test_google_search_phrasings(self):
        for text in ("search google for python decorators",
                     "google search python decorators",
                     "google la python decorators search pannu"):
            parsed = parse_command(text)
            self.assertEqual(parsed["intent"], "google_search", text)
            self.assertIn("python decorators", parsed["query"])

    def test_open_website(self):
        self.assertEqual(parse_command("open youtube.com")["url"],
                         "https://youtube.com")
        self.assertEqual(
            parse_command("https://example.com/page open pannu")["intent"],
            "open_url")

    def test_system_info_and_find(self):
        self.assertEqual(parse_command("system info")["intent"], "system_info")
        self.assertEqual(parse_command("ram evlo irukku")["intent"],
                         "system_info")
        self.assertEqual(parse_command("battery status")["intent"],
                         "system_info")
        self.assertEqual(parse_command("find file resume"),
                         {"intent": "find_files", "query": "resume"})
        self.assertEqual(parse_command("resume file kandupidi")["query"],
                         "resume")

    def test_sensitive_and_delete_flagged_first(self):
        self.assertEqual(parse_command("otp enter pannu")["intent"],
                         "sensitive")
        self.assertEqual(parse_command("pay the electricity bill")["intent"],
                         "sensitive")
        self.assertEqual(parse_command("delete old.pdf")["intent"], "delete")


class TestPairingAndTokens(AgentTestBase):
    def test_pairing_single_use_and_token_hashed_on_disk(self):
        code = self.agent.new_pairing_code()
        result = self.agent.pair(code, "my phone")
        self.assertTrue(result["ok"])
        # code cannot be reused
        self.assertFalse(self.agent.pair(code, "other")["ok"])
        # raw token never touches disk, only its hash
        on_disk = (self.home / "tokens.json").read_text()
        self.assertNotIn(result["token"], on_disk)
        self.assertEqual(self.agent.tokens.verify(result["token"]),
                         result["device_id"])
        self.assertIsNone(self.agent.tokens.verify("wrong-token"))

    def test_wrong_code_and_attempt_limit(self):
        code = self.agent.new_pairing_code()
        wrong = "000000" if code != "000000" else "111111"
        for _ in range(5):
            self.assertFalse(self.agent.pair(wrong, "x")["ok"])
        # after the limit, even the correct code is refused
        self.assertFalse(self.agent.pair(code, "x")["ok"])


class TestExecute(AgentTestBase):
    def test_open_app_and_search_are_mocked(self):
        r = self.agent.execute("chrome open pannu")
        self.assertTrue(r["ok"] and r["mock"])
        r = self.agent.execute("google la machi ai search pannu")
        self.assertIn("google.com/search?q=machi+ai", r["target"])
        self.assertEqual(len(self.agent.opened), 2)

    def test_system_info_shape(self):
        r = self.agent.execute("system info")
        self.assertTrue(r["ok"])
        for key in ("cpu_count", "disk_free_bytes", "ram_total_bytes"):
            self.assertIn(key, r["system"])

    def test_find_files_confined_to_user_folders(self):
        (self.home / "Documents" / "resume-final.pdf").write_text("x")
        r = self.agent.execute("find file resume")
        self.assertEqual([x["name"] for x in r["results"]],
                         ["resume-final.pdf"])

    def test_organize_downloads_preview_only(self):
        f = self.home / "Downloads" / "photo.jpg"
        f.write_bytes(b"1234")
        (self.home / "Downloads" / "notes.pdf").write_bytes(b"12")
        r = self.agent.execute("downloads organize pannu")
        self.assertTrue(r["preview_only"])
        self.assertEqual(r["plan"]["Images"]["count"], 1)
        self.assertEqual(r["plan"]["Documents"]["count"], 1)
        self.assertTrue(f.exists())  # nothing moved

    def test_create_folder_requires_confirm(self):
        r = self.agent.execute("create folder Projects")
        self.assertTrue(r["confirm_required"])
        self.assertFalse((self.home / "Projects").exists())
        r = self.agent.execute("create folder Projects", confirm=True)
        self.assertTrue(r["ok"])
        self.assertTrue((self.home / "Projects").is_dir())

    def test_move_copy_rename_confirm_and_no_overwrite(self):
        src = self.home / "Documents" / "a.txt"
        src.write_text("hello")
        self.assertTrue(self.agent.execute(
            "copy Documents/a.txt to Documents/b.txt")["confirm_required"])
        r = self.agent.execute("copy Documents/a.txt to Documents/b.txt",
                               confirm=True)
        self.assertTrue(r["ok"] and src.exists())
        # overwrite refused
        r = self.agent.execute("copy Documents/a.txt to Documents/b.txt",
                               confirm=True)
        self.assertFalse(r["ok"])
        r = self.agent.execute("rename Documents/b.txt to Documents/c.txt",
                               confirm=True)
        self.assertTrue(r["ok"])
        self.assertTrue((self.home / "Documents" / "c.txt").exists())

    def test_path_escape_refused(self):
        r = self.agent.execute("create folder ../outside", confirm=True)
        self.assertFalse(r["ok"])
        r = self.agent.execute("copy Documents/a.txt to /etc/passwd-copy",
                               confirm=True)
        self.assertFalse(r["ok"])

    def test_close_app_requires_confirm(self):
        self.assertTrue(self.agent.execute("close chrome")
                        ["confirm_required"])
        r = self.agent.execute("chrome close pannu", confirm=True)
        self.assertTrue(r["ok"] and r["mock"])

    def test_terminal_allowlist_only(self):
        self.assertTrue(self.agent.execute("run git status")["ok"])
        self.assertTrue(self.agent.execute("run python --version")["ok"])
        self.assertTrue(self.agent.execute(
            "terminal la git status run pannu")["ok"])
        for bad in ("run rm -rf /", "run del file.txt",
                    "run git status; rm x", "run shutdown /s",
                    "run format c:"):
            r = self.agent.execute(bad)
            self.assertFalse(r["ok"], bad)
            self.assertTrue(r.get("refused"), bad)

    def test_delete_and_sensitive_always_refused(self):
        for text in ("delete Documents/a.txt", "otp type pannu",
                     "pay 500 rupees", "password enter pannu"):
            r = self.agent.execute(text, confirm=True)  # even confirmed
            self.assertFalse(r["ok"], text)
            self.assertTrue(r["refused"], text)

    def test_unknown_command(self):
        self.assertEqual(self.agent.execute("sing a song")["intent"],
                         "unknown")


class TestHttp(AgentTestBase):
    def setUp(self):
        super().setUp()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0),
                                          make_handler(self.agent))
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever,
                                       daemon=True)
        self.thread.start()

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

    def test_no_unauthenticated_control(self):
        for method, path, body in (
                ("GET", "/status", None),
                ("POST", "/command", {"text": "open chrome"}),
                ("GET", "/clipboard", None),
                ("GET", "/files/search?q=x", None)):
            code, _ = self._req(method, path, body)
            self.assertEqual(code, 401, path)
        code, body = self._req("GET", "/health")
        self.assertEqual((code, body["ok"]), (200, True))

    def test_pair_then_command_clipboard_search(self):
        code = self.agent.new_pairing_code()
        status, body = self._req("POST", "/pair",
                                 {"code": code, "device_name": "phone"})
        self.assertEqual(status, 200)
        token = body["token"]

        status, body = self._req("POST", "/command",
                                 {"text": "open notepad"}, token)
        self.assertTrue(body["ok"])

        self._req("POST", "/clipboard", {"text": "vanakkam"}, token)
        status, body = self._req("GET", "/clipboard", token=token)
        self.assertEqual(body["text"], "vanakkam")

        (self.home / "Documents" / "invoice-2026.pdf").write_text("x")
        status, body = self._req("GET", "/files/search?q=invoice",
                                 token=token)
        self.assertEqual(len(body["results"]), 1)

        status, body = self._req("GET", "/status", token=token)
        self.assertTrue(body["ok"] and "system" in body)


class TestUiParser(unittest.TestCase):
    def test_screen_click_type_scroll(self):
        self.assertEqual(parse_command("screen la enna irukku")["intent"],
                         "ui_screen")
        self.assertEqual(parse_command("what is on the screen")["intent"],
                         "ui_screen")
        self.assertEqual(parse_command("click save"),
                         {"intent": "ui_click", "target": "save"})
        self.assertEqual(parse_command("save button click pannu")["target"],
                         "save")
        self.assertEqual(parse_command("click id:saveBtn")["target"],
                         "id:saveBtn")
        self.assertEqual(parse_command("type hello in search"),
                         {"intent": "ui_type", "text": "hello",
                          "target": "search"})
        parsed = parse_command("search box la vanakkam type pannu")
        self.assertEqual((parsed["text"], parsed["target"]),
                         ("vanakkam", "search box"))
        self.assertEqual(parse_command("scroll")["direction"], "down")
        self.assertEqual(parse_command("scroll down pannu")["direction"],
                         "down")
        self.assertEqual(parse_command("keezha scroll pannu")["direction"],
                         "down")
        self.assertEqual(parse_command("mela scroll pannu")["direction"],
                         "up")
        parsed = parse_command("scroll up in editor")
        self.assertEqual((parsed["direction"], parsed["target"]),
                         ("up", "editor"))

    def test_ui_sensitive_still_refused_first(self):
        self.assertEqual(parse_command("click pay button")["intent"],
                         "sensitive")
        self.assertEqual(parse_command("type my password")["intent"],
                         "sensitive")


class TestUiaTree(unittest.TestCase):
    def test_prune_promotes_wrappers_drops_hidden(self):
        actions = []
        pruned = machi_uia.prune_tree(machi_uia.sample_tree(actions))
        names = [n["name"] for n in machi_uia._iter_nodes(pruned["windows"])]
        self.assertIn("Save", names)          # promoted out of the Pane
        self.assertIn("Untitled - Notepad", names)
        self.assertNotIn("Secret", names)     # invisible dropped
        self.assertNotIn("", [n["name"] for n in
                              machi_uia._iter_nodes(pruned["windows"])
                              if n["control_type"] == "Pane"])
        self.assertGreater(pruned["stats"]["dropped"], 0)
        # pruned tree is JSON-safe (no live handles)
        json.dumps(pruned)

    def test_prune_caps_nodes(self):
        kids = [machi_uia.make_node(f"Btn{i}", "", "Button")
                for i in range(50)]
        root = machi_uia.make_node("Win", "", "Window", children=kids)
        pruned = machi_uia.prune_tree([root], max_nodes=5)
        self.assertLessEqual(pruned["stats"]["kept"], 5)

    def test_find_by_id_name_and_substring(self):
        roots = machi_uia.sample_tree([])
        self.assertEqual(
            machi_uia.find_element(roots, "id:saveBtn")["node"]["name"],
            "Save")
        self.assertEqual(
            machi_uia.find_element(roots, "#searchBox")["node"]["name"],
            "Search")
        self.assertEqual(
            machi_uia.find_element(roots, "save")["node"]["name"], "Save")
        self.assertEqual(
            machi_uia.find_element(roots, "agree")["node"]["name"],
            "I agree")
        self.assertIsNone(
            machi_uia.find_element(roots, "nonexistent")["node"])
        # invisible elements never match
        self.assertIsNone(
            machi_uia.find_element(roots, "secret")["node"])


class TestUiaActions(AgentTestBase):
    def test_click_type_scroll_via_patterns(self):
        r = self.agent.execute("click save")
        self.assertTrue(r["ok"] and r["via"] == "invoke-pattern")
        r = self.agent.execute("click I agree")
        self.assertEqual(r["via"], "toggle-pattern")
        r = self.agent.execute("type hello in search")
        self.assertTrue(r["ok"])
        r = self.agent.execute("scroll down")
        self.assertTrue(r["ok"] and r["direction"] == "down")
        self.assertIn(("invoke", "Save"), self.agent.uia.actions)
        self.assertIn(("set_value", "Search", "hello"),
                      self.agent.uia.actions)

    def test_screen_describe(self):
        r = self.agent.execute("screen la enna irukku")
        self.assertTrue(r["ok"])
        self.assertIn("Notepad", r["message"])
        self.assertIn("Save", r["message"])
        self.assertTrue(r["windows"])

    def test_not_found_fallback_lists_visible(self):
        r = self.agent.execute("click nonexistent")
        self.assertFalse(r["ok"])
        self.assertTrue(r["fallback"])
        self.assertIn("Save", r["message"])
        self.assertNotIn("Secret", r["message"])

    def test_no_pywinauto_fallback_message(self):
        controller = machi_uia.UIAController(mock=False)
        if machi_uia.IS_WINDOWS and machi_uia.PYWINAUTO_AVAILABLE:
            self.skipTest("real pywinauto present")
        for result in (controller.screen(), controller.click("save"),
                       controller.type_text("hi"),
                       controller.scroll("down")):
            self.assertFalse(result["ok"])
            self.assertTrue(result["fallback"])
            self.assertIn("pywinauto", result["message"])


class TestQrPairing(AgentTestBase):
    def test_ttl_300_and_payload_roundtrip(self):
        self.assertEqual(PAIRING_TTL_SECONDS, 300)
        info = self.agent.pairing_info("192.168.1.5")
        self.assertTrue(info["payload"].startswith(
            "machi://pair?ip=192.168.1.5&code="))
        self.assertIn("&exp=", info["payload"])
        parsed = parse_pairing_payload(info["payload"])
        self.assertEqual(parsed["ip"], "192.168.1.5")
        self.assertEqual(parsed["code"], info["code"])
        self.assertFalse(parsed["expired"])
        self.assertEqual(info["ttl_seconds"], 300)

    def test_payload_parse_rejects_garbage_and_expired(self):
        self.assertIsNone(parse_pairing_payload("https://example.com"))
        self.assertIsNone(parse_pairing_payload("machi://pair?ip=x"))
        old = pairing_payload("10.0.0.2", "123456", 1000)
        self.assertTrue(parse_pairing_payload(old)["expired"])

    def test_expired_code_refused(self):
        code = self.agent.new_pairing_code()
        self.agent._pairing_expiry = 0  # simulate TTL passing
        self.assertFalse(self.agent.pair(code, "phone")["ok"])


class TestScopesRevokeAudit(AgentTestBase):
    def pair(self, scopes=None, name="phone"):
        code = self.agent.new_pairing_code()
        result = self.agent.pair(code, name, scopes=scopes)
        assert result["ok"], result
        return result

    def test_default_and_requested_scopes(self):
        result = self.pair()
        self.assertIn("control", result["scopes"])
        self.assertNotIn("admin", result["scopes"])
        result = self.pair(scopes=["status"], name="watcher")
        self.assertEqual(result["scopes"], ["status"])
        code = self.agent.new_pairing_code()
        self.assertFalse(self.agent.pair(code, "x",
                                         scopes=["root"])["ok"])

    def test_revoke_self_and_admin_only_for_others(self):
        phone = self.pair()
        other = self.pair(name="tablet")
        # non-admin cannot revoke another device
        r = self.agent.revoke_device(phone["device_id"],
                                     other["device_id"])
        self.assertEqual((r["ok"], r["status"]), (False, 403))
        # self-revoke works and kills the token
        r = self.agent.revoke_device(phone["device_id"],
                                     phone["device_id"])
        self.assertTrue(r["ok"])
        self.assertIsNone(self.agent.tokens.verify(phone["token"]))
        # admin can revoke others
        admin = self.pair(scopes=["admin", "control"], name="admin")
        r = self.agent.revoke_device(admin["device_id"],
                                     other["device_id"])
        self.assertTrue(r["ok"])
        self.assertIsNone(self.agent.tokens.verify(other["token"]))

    def test_scope_narrow_self_widen_needs_admin(self):
        phone = self.pair()
        r = self.agent.set_device_scopes(phone["device_id"],
                                         phone["device_id"], ["status"])
        self.assertTrue(r["ok"])
        r = self.agent.set_device_scopes(phone["device_id"],
                                         phone["device_id"],
                                         ["status", "admin"])
        self.assertEqual((r["ok"], r["status"]), (False, 403))

    def test_audit_log_no_secrets_no_typed_text(self):
        phone = self.pair()
        self.agent.execute("type secretword in search",
                           device_id=phone["device_id"])
        self.agent.execute("click save", device_id=phone["device_id"])
        entries = self.agent.audit.entries()
        events = [e["event"] for e in entries]
        self.assertIn("paired", events)
        self.assertEqual(events.count("command"), 2)
        blob = json.dumps(entries)
        self.assertNotIn(phone["token"], blob)
        self.assertNotIn("secretword", blob)   # typed text never logged
        on_disk = (self.home / "audit.log").read_text()
        self.assertNotIn(phone["token"], on_disk)
        self.assertNotIn("secretword", on_disk)


class TestHttpScopesUi(AgentTestBase):
    def setUp(self):
        super().setUp()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0),
                                          make_handler(self.agent))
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

    def _pair(self, scopes=None, name="phone"):
        code = self.agent.new_pairing_code()
        body = {"code": code, "device_name": name}
        if scopes is not None:
            body["scopes"] = scopes
        status, result = self._req("POST", "/pair", body)
        assert status == 200, result
        return result

    def test_scope_enforcement_403(self):
        watcher = self._pair(scopes=["status"], name="watcher")
        self.assertEqual(self._req("GET", "/status",
                                   token=watcher["token"])[0], 200)
        self.assertEqual(self._req("POST", "/command",
                                   {"text": "click save"},
                                   watcher["token"])[0], 403)
        self.assertEqual(self._req("GET", "/screen",
                                   token=watcher["token"])[0], 403)
        self.assertEqual(self._req("GET", "/clipboard",
                                   token=watcher["token"])[0], 403)

    def test_screen_and_ui_endpoints(self):
        phone = self._pair()
        status, body = self._req("GET", "/screen", token=phone["token"])
        self.assertEqual(status, 200)
        self.assertIn("Notepad", body["message"])
        status, body = self._req("POST", "/ui/click",
                                 {"target": "save"}, phone["token"])
        self.assertTrue(body["ok"] and body["via"] == "invoke-pattern")
        status, body = self._req("POST", "/ui/type",
                                 {"text": "vanakkam", "target": "search"},
                                 phone["token"])
        self.assertTrue(body["ok"])
        status, body = self._req("POST", "/ui/scroll",
                                 {"direction": "up"}, phone["token"])
        self.assertTrue(body["ok"] and body["direction"] == "up")
        # sensitive UI action refused even via direct endpoint
        status, body = self._req("POST", "/ui/click",
                                 {"target": "pay now"}, phone["token"])
        self.assertTrue(body["refused"])

    def test_devices_revoke_and_audit_endpoints(self):
        phone = self._pair()
        admin = self._pair(scopes=["admin", "control"], name="admin")
        # non-admin sees only itself; admin sees all
        _, body = self._req("GET", "/devices", token=phone["token"])
        self.assertEqual(len(body["devices"]), 1)
        _, body = self._req("GET", "/devices", token=admin["token"])
        self.assertEqual(len(body["devices"]), 2)
        self.assertNotIn("token_hash", json.dumps(body))
        # admin mints a fresh pairing code with QR payload
        status, body = self._req("POST", "/pairing-code",
                                 {"ip": "192.168.1.9"}, admin["token"])
        self.assertEqual(status, 201)
        self.assertTrue(body["payload"].startswith(
            "machi://pair?ip=192.168.1.9&code="))
        self.assertEqual(self._req("POST", "/pairing-code", {},
                                   phone["token"])[0], 403)
        # audit: admin sees pairing events, phone only its own
        _, body = self._req("GET", "/audit", token=admin["token"])
        self.assertIn("paired", [e["event"] for e in body["audit"]])
        # admin revokes phone -> token dead
        status, _ = self._req(
            "POST", f"/devices/{phone['device_id']}/revoke", {},
            admin["token"])
        self.assertEqual(status, 200)
        self.assertEqual(self._req("GET", "/status",
                                   token=phone["token"])[0], 401)
        # self-revoke via DELETE /devices/me
        status, _ = self._req("DELETE", "/devices/me",
                              token=admin["token"])
        self.assertEqual(status, 200)
        self.assertEqual(self._req("GET", "/devices",
                                   token=admin["token"])[0], 401)


if __name__ == "__main__":
    unittest.main()
