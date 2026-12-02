"""call_assist (Oyee PA on the owner's calls) and owner_chat (Message-yourself replies) with the model faked: prompt
building, owner vs other-person rules, task cleanup. No network, no laptop model, made-up names only."""
import io
import json
import unittest
from unittest import mock

import call_assist
import owner_chat


class FakeResp(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


def fake_llm(content):
    """urlopen stand-in: records the request body, answers with [content] as the model's message."""
    seen = {}

    def urlopen(req, timeout=None):
        seen["url"] = req.full_url
        seen["body"] = json.loads(req.data)
        return FakeResp(json.dumps({"choices": [{"message": {"content": content}}]}).encode())
    return seen, urlopen


TRANSCRIPT = [{"who": "owner", "text": "see you at 5"}, {"who": "them", "text": "bring the file"}]


class CallAssistTest(unittest.TestCase):
    def run_assist(self, content, **kw):
        seen, op = fake_llm(content)
        with mock.patch("urllib.request.urlopen", op):
            out = call_assist.assist("http://llm/", "Owner A", "remind me", TRANSCRIPT, "2026-01-01 10:00", **kw)
        return seen, out

    def test_owner_prompt_and_task(self):
        seen, out = self.run_assist(json.dumps({"say": " Noted. ", "task": {"title": "Bring file", "when": None}}),
                                    about="likes tea")
        self.assertEqual(seen["url"], "http://llm/v1/chat/completions")
        sys = seen["body"]["messages"][0]["content"]
        self.assertIn("Owner: see you at 5", sys)
        self.assertIn("Other: bring the file", sys)
        self.assertIn("Owner A is the one asking you now.\nWhat you know about Owner A", sys)
        self.assertIn("likes tea", sys)
        self.assertEqual(seen["body"]["lora"], [{"id": 0, "scale": 0.0}])
        self.assertEqual(out, {"say": "Noted.", "task": {"title": "Bring file", "when": None}})

    def test_other_asker_gets_guest_rules_not_profile(self):
        seen, _ = self.run_assist(json.dumps({"say": "ok", "task": None}), asker="other", about="secret plan",
                                  status="in an exam")
        sys = seen["body"]["messages"][0]["content"]
        self.assertIn("The OTHER person on the call is asking you now", sys)
        self.assertIn("in an exam", sys)
        self.assertNotIn("secret plan", sys)

    def test_empty_or_bad_task_dropped(self):
        for task in ({"title": "  ", "when": None}, "call him", None):
            _, out = self.run_assist(json.dumps({"say": "x", "task": task}))
            self.assertIsNone(out["task"])

    def test_empty_transcript_and_limits(self):
        seen, op = fake_llm(json.dumps({"say": "y" * 900, "task": None}))
        with mock.patch("urllib.request.urlopen", op):
            out = call_assist.assist("http://llm", "", "c" * 1000, [], "now")
        sys = seen["body"]["messages"][0]["content"]
        self.assertIn("(nothing yet)", sys)
        self.assertIn("the owner is the one asking you now.", sys)
        self.assertEqual(len(seen["body"]["messages"][1]["content"]), 400)
        self.assertEqual(len(out["say"]), 400)


class OwnerChatTest(unittest.TestCase):
    def test_reply_builds_history(self):
        seen, op = fake_llm("  Sure, done.  ")
        hist = [{"who": "owner", "text": "hi"}, {"who": "pa", "text": "hello"}]
        with mock.patch("urllib.request.urlopen", op):
            out = owner_chat.reply("http://llm", "Owner A", "what's up", about="", history=hist)
        self.assertEqual(out, "Sure, done.")
        msgs = seen["body"]["messages"]
        self.assertEqual(msgs[0]["role"], "system")
        self.assertIn("(nothing yet)", msgs[0]["content"])
        self.assertEqual([m["role"] for m in msgs[1:]], ["user", "assistant", "user"])
        self.assertEqual(msgs[-1]["content"], "what's up")

    def test_reply_no_history(self):
        seen, op = fake_llm("ok")
        with mock.patch("urllib.request.urlopen", op):
            owner_chat.reply("http://llm", "", "x" * 3000)
        self.assertEqual(len(seen["body"]["messages"]), 2)
        self.assertEqual(len(seen["body"]["messages"][1]["content"]), 1500)


if __name__ == "__main__":
    unittest.main()
