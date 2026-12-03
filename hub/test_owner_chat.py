"""owner_chat.reply with the model faked: system prompt carries owner/about (with fallbacks), summary notes go into the
system text, history roles map pa→assistant, base model only (LoRA scale 0), output trimmed. Made-up data only."""
import io
import json
import unittest
from unittest import mock

import owner_chat


class FakeResp(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


def fake(content):
    seen = {}

    def urlopen(req, timeout=None):
        seen["url"] = req.full_url
        seen["body"] = json.loads(req.data)
        return FakeResp(json.dumps({"choices": [{"message": {"content": content}}]}).encode())
    return seen, urlopen


class Reply(unittest.TestCase):
    def test_prompt_and_roles(self):
        seen, uo = fake("  Sure, done.  ")
        hist = [{"who": "summary", "text": "talked about exams"}, {"who": "owner", "text": "hi"},
                {"who": "pa", "text": "hello"}, "junk"]
        with mock.patch("urllib.request.urlopen", uo):
            out = owner_chat.reply("http://x:1/", "Testname", "remind me", about="likes tea", history=hist)
        self.assertEqual(out, "Sure, done.")
        self.assertEqual(seen["url"], "http://x:1/v1/chat/completions")
        b = seen["body"]
        self.assertEqual(b["lora"], [{"id": 0, "scale": 0.0}])
        sys_text = b["messages"][0]["content"]
        self.assertIn("Testname", sys_text)
        self.assertIn("likes tea", sys_text)
        self.assertIn("talked about exams", sys_text)
        self.assertEqual([m["role"] for m in b["messages"]], ["system", "user", "assistant", "user"])
        self.assertEqual(b["messages"][-1]["content"], "remind me")

    def test_fallbacks_and_limits(self):
        seen, uo = fake("x" * 5000)
        with mock.patch("urllib.request.urlopen", uo):
            out = owner_chat.reply("http://x:1", "", "y" * 4000)
        self.assertEqual(len(out), 1200)
        sys_text = seen["body"]["messages"][0]["content"]
        self.assertIn("the owner", sys_text)
        self.assertIn("(nothing yet)", sys_text)
        self.assertNotIn("Earlier chats", sys_text)
        self.assertEqual(len(seen["body"]["messages"][-1]["content"]), 1500)


if __name__ == "__main__":
    unittest.main()
