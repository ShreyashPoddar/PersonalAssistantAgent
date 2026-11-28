"""Hub tests: state creation, pinning fingerprint, auth, and a real HTTPS round trip on localhost.

    cd hub && python test_server.py
"""
import json
import ssl
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

import server


class HubTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = Path(tempfile.mkdtemp())
        cls.cert, cls.key, cls.token = server.ensure_state(cls.tmp)
        cls.real_mode_file = server.MODE_FILE
        server.MODE_FILE = cls.tmp / "llm_mode"   # the laptop's real ~/.paa-hub/llm_mode must not leak into tests
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(cls.cert, cls.key)
        cls.srv = ThreadingHTTPServer(("127.0.0.1", 0), server.make_handler(cls.token, 0))
        cls.srv.socket = ctx.wrap_socket(cls.srv.socket, server_side=True)
        cls.port = cls.srv.server_address[1]
        threading.Thread(target=cls.srv.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.srv.shutdown()
        server.MODE_FILE = cls.real_mode_file

    def call(self, path, token=None, body=None):
        ctx = ssl.create_default_context()
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE  # the phone pins the fingerprint instead
        req = urllib.request.Request(f"https://127.0.0.1:{self.port}{path}", data=json.dumps(body).encode() if body else None)
        if token:
            req.add_header("Authorization", f"Bearer {token}")
        try:
            with urllib.request.urlopen(req, context=ctx, timeout=5) as r:
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read())

    def test_state_is_reused(self):
        cert2, _, token2 = server.ensure_state(self.tmp)
        self.assertEqual(self.token, token2)
        self.assertEqual(server.cert_sha256(self.cert), server.cert_sha256(cert2))
        self.assertEqual(64, len(server.cert_sha256(self.cert)))

    def test_auth(self):
        self.assertTrue(server.authorized(f"Bearer {self.token}", self.token))
        self.assertFalse(server.authorized("Bearer nope", self.token))
        self.assertFalse(server.authorized(None, self.token))

    def test_health_and_pair(self):
        self.assertEqual(401, self.call("/health")[0])
        code, body = self.call("/health", self.token)
        self.assertEqual(200, code)
        self.assertTrue(body["ok"])
        code, body = self.call("/pair", self.token, {"device": "iQOO"})
        self.assertEqual((200, True, "iQOO"), (code, body["paired"], body["device"]))

    def test_extract_without_model(self):
        self.assertEqual(401, self.call("/extract", None, {"prompt": "x"})[0])
        self.assertEqual(503, self.call("/extract", self.token, {"prompt": "x"})[0])

    def test_extract_forwards_prompt(self):
        seen = []
        fake = lambda url, mode, prompt: seen.append((url, mode, prompt)) or '{"tasks": [], "reason": "chat", "done": [], "update": []}'
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(self.cert, self.key)
        srv = ThreadingHTTPServer(("127.0.0.1", 0), server.make_handler(self.token, 0, "http://127.0.0.1:1", "rules", fake))
        srv.socket = ctx.wrap_socket(srv.socket, server_side=True)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        port, self.port = self.port, srv.server_address[1]
        try:
            code, body = self.call("/extract", self.token, {"prompt": "Owner: A or B, batch 2027\nMessage: \"hi\""})
            self.assertEqual(200, code)
            self.assertEqual([], json.loads(body["output"])["tasks"])
            self.assertEqual("rules", seen[0][1])
            self.assertEqual(400, self.call("/extract", self.token, {"prompt": ""})[0])
            failing = lambda *a: (_ for _ in ()).throw(TimeoutError())
            srv.RequestHandlerClass = server.make_handler(self.token, 0, "http://127.0.0.1:1", "rules", failing)
            self.assertEqual(502, self.call("/extract", self.token, {"prompt": "x"})[0])
        finally:
            self.port = port
            srv.shutdown()

    def test_mode_file_switches_prompt(self):
        try:
            self.assertEqual("rules", server.current_mode("rules"))      # no file: the default
            server.MODE_FILE.write_text("student\n")
            self.assertEqual("student", server.current_mode("rules"))
            server.MODE_FILE.write_text("bogus")
            self.assertEqual("rules", server.current_mode("rules"))      # unknown value: the default
        finally:
            server.MODE_FILE.unlink(missing_ok=True)

    def test_rules_prompt_uses_owner_line(self):
        self.assertEqual(("A or B", 2027), server.owner_from_prompt("Now: x\nOwner: A or B, batch 2027\nMessage: y"))
        msgs = server.llm_messages("Owner: A or B, batch 2027\nMessage: y", "rules")
        self.assertEqual(["system", "user"], [m["role"] for m in msgs])
        self.assertIn("A or B", msgs[0]["content"])
        self.assertEqual([{"role": "user", "content": "p"}], server.llm_messages("p", "student"))

    def test_payload(self):
        p = server.pairing_payload("192.168.1.9", 8765, "t", "ab" * 32)
        self.assertEqual({"v", "host", "port", "token", "cert_sha256"}, set(p))


class WaitForTailscaleTest(unittest.TestCase):
    def test_returns_ip_once_connected(self):
        answers = iter([None, None, "100.105.0.1"])
        slept = []
        ip = server.wait_for_tailscale(60, probe=lambda: next(answers), sleep=slept.append, step=5)
        self.assertEqual(ip, "100.105.0.1")
        self.assertEqual(slept, [5, 5])

    def test_gives_up_after_timeout(self):
        slept = []
        ip = server.wait_for_tailscale(12, probe=lambda: None, sleep=slept.append, step=5)
        self.assertIsNone(ip)
        self.assertEqual(sum(slept), 15)

    def test_no_wait_when_timeout_zero(self):
        slept = []
        self.assertIsNone(server.wait_for_tailscale(0, probe=lambda: None, sleep=slept.append))
        self.assertEqual(slept, [])


if __name__ == "__main__":
    unittest.main()
