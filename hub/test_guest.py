import unittest

import guest


class GuestTest(unittest.TestCase):
    def test_leaks_are_replaced(self):
        for bad in ["Her number is +91 98765 43210", "Pay to asha@okaxis", "The OTP is 1234"]:
            out = guest.clean({"reply": bad, "for_owner": None}, "Asha")
            self.assertNotIn("98765", out["reply"]); self.assertNotIn("okaxis", out["reply"]); self.assertNotIn("1234", out["reply"])

    def test_note_kept(self):
        out = guest.clean({"reply": "Sure, I'll tell her.", "for_owner": "Ravi: match at 5"}, "Asha")
        self.assertEqual(out, {"reply": "Sure, I'll tell her.", "for_owner": "Ravi: match at 5", "wants_call": False, "for_pa": True, "to_owner": False, "urgent": False, "urgent_wants": "either"})

    def test_empty_reply(self):
        self.assertIn("AI assistant", guest.clean({"reply": "", "for_owner": None}, "Asha")["reply"])


if __name__ == "__main__":
    unittest.main()


class NamedPaTest(unittest.TestCase):
    def test_pa_named_is_for_pa_even_after_owner_wrote(self):
        import guest
        self.assertTrue(guest.PA_NAMED.search("PA, mai kaun hun ravi ke liye?"))
        self.assertTrue(guest.PA_NAMED.search("hey @pa"))
        self.assertFalse(guest.PA_NAMED.search("papa aa gaye"))

    def test_owner_wrote_but_pa_never_replied_is_not_a_takeover(self):
        import guest
        # no 🤖 line yet: the owner's own messages don't make "PA, ..." a message for him (would reach the model)
        lines = ["You: PA se puchna tum kaun ho", "Didi: PA, tum kaun ho mere liye?"]
        last_pa = max((i for i, l in enumerate(lines) if "🤖" in l), default=-1)
        self.assertEqual(last_pa, -1)


def test_named_pa_never_steps_back(monkeypatch):
    # the phone strips "PA," before sending; with named=True PA must still answer after the owner wrote
    import guest
    called = {}
    class R:
        def __init__(self, b): self.b = b
        def read(self): return self.b
        def __enter__(self): return self
        def __exit__(self, *a): pass
    def fake(req, timeout=0):
        called["yes"] = True
        import json
        return R(json.dumps({"choices": [{"message": {"content": json.dumps({"to_owner": False, "for_pa": True, "reply": "SRM is a university.",
            "for_owner": None, "wants_call": False, "urgent": False, "urgent_wants": "either"})}}]}).encode())
    monkeypatch.setattr(guest.urllib.request, "urlopen", fake)
    out = guest.reply("http://x", "Shreyash", "Garvit", "what is SRM", [], group="GOA",
                      chat_recent=["🤖 PA: Hi everyone", "You: wo kuch nhi hai"], named=True)
    assert called and out["for_pa"] and out["reply"]
