"""compact (chat-note prompt + history split) and gmail_statements (PDF part walk, fetch/store/read) with the model
and Gmail faked; no network, no laptop model, no real mail."""
import base64
import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import compact
import gmail_statements as gs


class FakeResp(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


class CompactTest(unittest.TestCase):
    def test_lines_names(self):
        turns = [{"who": "paa", "text": "hi"}, {"who": "owner", "text": "ok"}, {"who": "them", "text": "x" * 900}]
        out = compact._lines(turns, "Asha").splitlines()
        self.assertEqual(out[0], "PA: hi")
        self.assertEqual(out[1], "Owner: ok")
        self.assertTrue(out[2].startswith("Asha: ") and len(out[2]) == len("Asha: ") + 500)
        self.assertTrue(compact._lines([{"who": "x", "text": "y"}], 'the group "G"').startswith("Member: "))

    def test_lines_keeps_last_40(self):
        turns = [{"who": "paa", "text": str(i)} for i in range(50)]
        lines = compact._lines(turns, "A").splitlines()
        self.assertEqual(len(lines), 40)
        self.assertEqual(lines[0], "PA: 10")

    def test_split_history(self):
        h = [{"who": "summary", "text": "old note"}, "junk", None,
             *[{"who": "them", "text": str(i)} for i in range(15)]]
        notes, recent = compact.split_history(h, last=12)
        self.assertEqual(notes, "- old note")
        self.assertEqual(len(recent), 12)
        self.assertEqual(recent[-1]["text"], "14")
        self.assertEqual(compact.split_history(None), ("", []))

    def _run(self, **kw):
        seen = {}

        def fake(req, timeout=None):
            seen["url"] = req.full_url
            seen["body"] = json.loads(req.data)
            return FakeResp(json.dumps({"choices": [{"message": {"content": "  note " + "y" * 700}}]}).encode())

        with mock.patch("urllib.request.urlopen", fake):
            out = compact.compact("http://m:1/", **kw)
        return out, seen

    def test_compact_payload(self):
        out, seen = self._run(kind="person", name="Asha", notes=[], turns=[{"who": "them", "text": "call me"}])
        self.assertEqual(seen["url"], "http://m:1/v1/chat/completions")
        self.assertTrue(out.startswith("note") and len(out) == 600)
        b = seen["body"]
        self.assertEqual(b["lora"], [{"id": 0, "scale": 0.0}])          # base model, not the task adapter
        self.assertFalse(b["chat_template_kwargs"]["enable_thinking"])
        sys_msg = b["messages"][0]["content"]
        self.assertIn("Summarise the conversation", sys_msg)
        self.assertIn("Asha: call me", sys_msg)

    def test_compact_group_and_merge(self):
        _, seen = self._run(kind="group", name="Lab", notes=["a"], turns=[{"who": "m", "text": "hi"}], owner="Sam")
        s = seen["body"]["messages"][0]["content"]
        self.assertIn("group chat", s)
        self.assertIn('the group "Lab"', s)
        self.assertIn("for its owner Sam", s)
        _, seen = self._run(kind="owner", name="", notes=["a", "b"], turns=[])
        s = seen["body"]["messages"][0]["content"]
        self.assertIn("Merge everything below", s)
        self.assertIn("the owner", s)


class GmailTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = Path(self.tmp.name) / "statements"
        self.p = mock.patch.object(gs, "STORE", self.store)
        self.p.start()

    def tearDown(self):
        self.p.stop()
        self.tmp.cleanup()

    def test_pdf_parts_nested(self):
        payload = {"parts": [
            {"filename": "a.pdf", "body": {"attachmentId": "1"}},
            {"filename": "b.PDF", "body": {}},                          # no attachment id: skipped
            {"filename": "", "parts": [{"filename": "c.Pdf", "body": {"attachmentId": "3"}},
                                       {"filename": "d.png", "body": {"attachmentId": "4"}}]}]}
        self.assertEqual([p["filename"] for p in gs._pdf_parts(payload)], ["a.pdf", "c.Pdf"])

    def _fake_get(self, data=b"%PDF-1.4 x"):
        enc = base64.urlsafe_b64encode(data).decode().rstrip("=")
        msgs = {"m1": {"payload": {"parts": [{"filename": "../../evil name.PDF", "body": {"attachmentId": "a1"}}]}},
                "m2": {"payload": {"filename": "st.pdf", "body": {"attachmentId": "a2"}}}}
        calls = []

        def get(path, token):
            calls.append(path)
            if path.startswith("/messages?"):
                return {"messages": [{"id": "m1"}, {"id": "m2"}]}
            if "/attachments/" in path:
                return {"data": enc}
            return msgs[path.split("/")[2].split("?")[0]]
        return get, calls

    def test_fetch_store_read(self):
        get, calls = self._fake_get()
        with mock.patch.object(gs, "ready", return_value=True), mock.patch.object(gs, "_access", return_value="t"), \
                mock.patch.object(gs, "_get", get):
            new = gs.fetch()
            self.assertEqual(len(new), 2)
            for n in new:
                self.assertNotIn("/", n)
                self.assertNotIn("\\", n)
                self.assertEqual((self.store / n).read_bytes(), b"%PDF-1.4 x")
                self.assertEqual(gs.read(n), b"%PDF-1.4 x")       # upper-case .PDF is served too
            n_att = sum("/attachments/" in c for c in calls)
            self.assertEqual(gs.fetch(), [])                        # already stored: no second download
            self.assertEqual(sum("/attachments/" in c for c in calls), n_att)
        self.assertEqual(sorted(x["id"] for x in gs.listing()), sorted(new))

    def test_read_refuses_other_files(self):
        self.store.mkdir(parents=True)
        (self.store / "x.txt").write_text("no")
        outside = Path(self.tmp.name) / "secret.pdf"
        outside.write_bytes(b"s")
        self.assertIsNone(gs.read("x.txt"))
        self.assertIsNone(gs.read("../secret.pdf"))
        self.assertIsNone(gs.read("missing.pdf"))

    def test_not_ready(self):
        with mock.patch.object(gs, "ready", return_value=False):
            self.assertEqual(gs.fetch(), [])
        self.assertEqual(gs.listing(), [])


if __name__ == "__main__":
    unittest.main()
