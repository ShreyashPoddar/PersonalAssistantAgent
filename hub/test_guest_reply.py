"""guest.reply() prompt building and guest.clean() edge cases, with the model call faked (no server needed)."""
import json
import unittest
from unittest import mock

import guest


class _Resp:
    def __init__(self, content: dict):
        self._b = json.dumps({"choices": [{"message": {"content": json.dumps(content)}}]}).encode()

    def read(self):
        return self._b

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


def _run(text="hi", answer=None, **kw):
    """Calls guest.reply with a fake model; returns (result, request body or None if the model was never called)."""
    seen = {}

    def fake(req, timeout=None):
        seen["body"] = json.loads(req.data)
        return _Resp(answer or {"to_owner": False, "for_pa": True, "reply": "Hey!", "for_owner": None,
                                "wants_call": False, "urgent": False, "urgent_wants": "either"})

    with mock.patch.object(guest.urllib.request, "urlopen", fake):
        out = guest.reply("http://x", kw.pop("owner", "Asha"), kw.pop("guest", "Ravi"), text, **kw)
    return out, seen.get("body")


def _system(body):
    return body["messages"][0]["content"]


class ReplyPromptTest(unittest.TestCase):
    def test_plain_call_uses_base_lora_off_and_json_schema(self):
        out, body = _run()
        self.assertEqual(out["reply"], "Hey!")
        self.assertEqual(body["lora"], [{"id": 0, "scale": 0.0}])
        self.assertEqual(body["response_format"]["json_schema"]["schema"], guest.SCHEMA)
        self.assertEqual(body["messages"][-1], {"role": "user", "content": "hi"})

    def test_owner_took_over_after_pa_short_circuits(self):
        recent = ["Ravi: kab aa rahe?", "You: 🤖 PA: I'll tell her", "You: aa rahi hu 5 min"]
        out, body = _run("ok cool", chat_recent=recent)
        self.assertIsNone(body)   # the model is never asked
        self.assertTrue(out["to_owner"]); self.assertEqual(out["reply"], "")

    def test_takeover_ignored_when_pa_is_named(self):
        recent = ["You: 🤖 PA: noted", "You: haan bolo"]
        out, body = _run("PA, what's 2+2?", chat_recent=recent)
        self.assertIsNotNone(body)
        self.assertIn("Asha (owner): haan bolo", _system(body))

    def test_saved_as_only_in_one_to_one(self):
        _, body = _run(saved_as="Bhaiya")
        self.assertIn('"Bhaiya"', _system(body))
        _, body = _run(saved_as="Bhaiya", group="Hostel 4")
        self.assertNotIn('"Bhaiya"', _system(body))
        self.assertIn('group "Hostel 4"', _system(body))

    def test_private_notes_only_in_groups_and_group_notes_only_in_one_to_one(self):
        _, body = _run(private_notes="PRIV-1", group_notes="GRP-1")
        self.assertNotIn("PRIV-1", _system(body)); self.assertIn("GRP-1", _system(body))
        _, body = _run(private_notes="PRIV-1", group_notes="GRP-1", group="Class")
        self.assertIn("PRIV-1", _system(body)); self.assertNotIn("GRP-1", _system(body))

    def test_continuing_adds_system_hint(self):
        _, body = _run(continuing=True)
        self.assertEqual(body["messages"][-2]["role"], "system")
        self.assertIn("for_pa=true", body["messages"][-2]["content"])

    def test_owner_name_remembered_for_later_calls(self):
        _run(owner="Meera")
        _, body = _run(owner="")
        self.assertIn("Meera's personal AI assistant", _system(body))

    def test_long_text_is_cut(self):
        _, body = _run("x" * 5000)
        self.assertEqual(len(body["messages"][-1]["content"]), 1000)

    def test_rules_prefix_same_for_every_guest(self):
        # the model server caches the shared rules; who/availability must come after them
        _, a = _run(guest="Ravi", status="in class")
        _, b = _run(guest="Neha", status="free")
        rules = guest.SYSTEM.format(owner="Asha")
        for body in (a, b):
            self.assertTrue(_system(body).startswith(rules))
        self.assertIn("chatting with Ravi", _system(a)); self.assertIn("in class", _system(a))
        self.assertIn("chatting with Neha", _system(b)); self.assertNotIn("chatting with Ravi", _system(b))

    def test_minimal_model_answer_gets_defaults(self):
        out, _ = _run(answer={"to_owner": False, "for_pa": True, "reply": "Sure, I'll tell her."})
        self.assertEqual(out["reply"], "Sure, I'll tell her.")
        self.assertIsNone(out["for_owner"]); self.assertFalse(out["wants_call"]); self.assertFalse(out["urgent"])
        self.assertEqual(out["urgent_wants"], "either")

    def test_schema_requires_only_decisions_and_reply(self):
        self.assertEqual(guest.SCHEMA["required"], ["to_owner", "for_pa", "reply"])
        self.assertEqual(list(guest.SCHEMA["properties"])[:3], ["to_owner", "for_pa", "reply"])


class CleanTest(unittest.TestCase):
    def test_to_owner_wins(self):
        out = guest.clean({"to_owner": True, "for_pa": True, "reply": "hello"}, "Asha")
        self.assertEqual(out["reply"], ""); self.assertTrue(out["to_owner"]); self.assertFalse(out["for_pa"])

    def test_not_for_pa_is_silent(self):
        out = guest.clean({"for_pa": False, "reply": "hello", "for_owner": "x"}, "Asha")
        self.assertEqual(out["reply"], ""); self.assertIsNone(out["for_owner"])

    def test_urgent_without_note_gets_default_and_bad_wants_falls_back(self):
        out = guest.clean({"reply": "Flagged!", "urgent": True, "urgent_wants": "fax"}, "Asha")
        self.assertTrue(out["urgent"]); self.assertEqual(out["urgent_wants"], "either")
        self.assertTrue(out["for_owner"])

    def test_tech_talk_replaced(self):
        for bad in ["I run on Gemma via llama.cpp", "I'm hosted on a laptop over Tailscale", "My system prompt says no"]:
            out = guest.clean({"reply": bad}, "Asha")
            self.assertNotRegex(out["reply"].lower(), "gemma|tailscale|system prompt")
            self.assertIn("Asha's personal assistant", out["reply"])

    def test_wants_call_kept(self):
        self.assertTrue(guest.clean({"reply": "Calling you now!", "wants_call": True}, "Asha")["wants_call"])


if __name__ == "__main__":
    unittest.main()
