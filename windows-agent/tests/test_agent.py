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

from machi_agent import Agent, Clipboard, TokenStore, make_handler, parse_command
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


if __name__ == "__main__":
    unittest.main()
