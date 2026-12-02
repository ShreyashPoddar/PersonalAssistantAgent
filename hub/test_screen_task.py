import unittest

from screen_task import clean


class CleanTest(unittest.TestCase):
    def test_keeps_good_task(self):
        out = clean({"tasks": [{"title": "Submit  lab record", "due": "2026-12-03T19:30", "urgency": "high", "alarm": True,
                                "why": "Rohan's message"}], "none_reason": None})
        self.assertEqual(out["tasks"][0]["title"], "Submit lab record")
        self.assertTrue(out["tasks"][0]["alarm"])

    def test_no_alarm_without_time(self):
        out = clean({"tasks": [{"title": "Buy notebook", "due": None, "urgency": "low", "alarm": True, "why": "x"}], "none_reason": None})
        self.assertFalse(out["tasks"][0]["alarm"])

    def test_bad_due_and_urgency_fixed(self):
        t = clean({"tasks": [{"title": "Pay fee", "due": "tomorrow", "urgency": "asap", "alarm": False, "why": ""}],
                   "none_reason": None})["tasks"][0]
        self.assertIsNone(t["due"])
        self.assertEqual(t["urgency"], "normal")

    def test_drops_secrets_and_junk(self):
        out = clean({"tasks": [{"title": "Enter OTP", "due": None, "urgency": "high", "alarm": False, "why": ""},
                               {"title": "ok", "due": None, "urgency": "low", "alarm": False, "why": ""}],
                     "none_reason": "ads only"})
        self.assertEqual(out["tasks"], [])
        self.assertEqual(out["none_reason"], "ads only")

    def test_at_most_three(self):
        out = clean({"tasks": [{"title": f"Task number {i}", "due": None, "urgency": "low", "alarm": False, "why": ""}
                               for i in range(6)], "none_reason": None})
        self.assertEqual(len(out["tasks"]), 3)


if __name__ == "__main__":
    unittest.main()


class OwnerTookOverTest(unittest.TestCase):
    def test_owner_wrote_after_pa_means_for_owner(self):
        import guest
        r = guest.reply("http://127.0.0.1:9", "Ravi", "Aman", "bro you coming?", [], continuing=True,
                        chat_recent=["Aman: PA is he free?", "🤖 PA: busy till 8", "You: haan 9 baje aaunga"])
        self.assertTrue(r["to_owner"])
