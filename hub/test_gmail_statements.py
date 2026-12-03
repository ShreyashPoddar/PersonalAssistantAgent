"""gmail_statements with Gmail faked: PDF parts found at any depth, fetch() saves only new PDFs under safe names, read()
refuses paths outside the store and non-PDFs, listing() of an empty store. No network, no token, made-up data only."""
import base64
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import gmail_statements as gs


def part(name, att=None, parts=None):
    p = {"filename": name, "body": {"attachmentId": att} if att else {}}
    if parts:
        p["parts"] = parts
    return p


class PdfParts(unittest.TestCase):
    def test_nested_and_filters(self):
        payload = part("", parts=[
            part("body.html"),
            part("Statement.PDF", "a1"),
            part("", parts=[part("inner.pdf", "a2"), part("noatt.pdf")]),
        ])
        self.assertEqual([p["body"]["attachmentId"] for p in gs._pdf_parts(payload)], ["a1", "a2"])

    def test_no_parts(self):
        self.assertEqual(list(gs._pdf_parts({})), [])


class Store(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = Path(self.tmp.name) / "statements"
        self.p = mock.patch.object(gs, "STORE", self.store)
        self.p.start()

    def tearDown(self):
        self.p.stop()
        self.tmp.cleanup()

    def fake_get(self, msgs):
        data = base64.urlsafe_b64encode(b"%PDF-1.4 test").decode().rstrip("=")
        calls = []

        def get(path, token):
            calls.append(path)
            if path.startswith("/messages?"):
                return {"messages": [{"id": m} for m in msgs]}
            if "/attachments/" in path:
                return {"data": data}
            mid = path.split("/")[2].split("?")[0]
            return {"payload": msgs[mid]}
        return calls, get

    def test_fetch_saves_new_only(self):
        msgs = {"m1": part("", parts=[part("My Bank/stmt Nov.pdf", "x1")]), "m2": part("x.txt", "x2")}
        calls, get = self.fake_get(msgs)
        with mock.patch.object(gs, "ready", return_value=True), mock.patch.object(gs, "_access", return_value="t"), \
                mock.patch.object(gs, "_get", side_effect=get):
            new = gs.fetch()
            self.assertEqual(new, ["m1-My_Bank_stmt_Nov.pdf"])
            self.assertEqual((self.store / new[0]).read_bytes(), b"%PDF-1.4 test")
            n_att = sum("/attachments/" in c for c in calls)
            self.assertEqual(gs.fetch(), [])                       # already stored: not downloaded again
            self.assertEqual(sum("/attachments/" in c for c in calls), n_att)

    def test_fetch_not_ready(self):
        with mock.patch.object(gs, "ready", return_value=False), mock.patch.object(gs, "_get") as g:
            self.assertEqual(gs.fetch(), [])
            g.assert_not_called()

    def test_read_and_listing(self):
        self.assertEqual(gs.listing(), [])
        self.store.mkdir(parents=True)
        (self.store / "a.pdf").write_bytes(b"%PDF")
        (self.store / "b.txt").write_bytes(b"no")
        (Path(self.tmp.name) / "outside.pdf").write_bytes(b"secret")
        self.assertEqual(gs.read("a.pdf"), b"%PDF")
        self.assertIsNone(gs.read("b.txt"))
        self.assertIsNone(gs.read("../outside.pdf"))
        self.assertIsNone(gs.read("missing.pdf"))
        self.assertEqual([x["id"] for x in gs.listing()], ["a.pdf"])


if __name__ == "__main__":
    unittest.main()
