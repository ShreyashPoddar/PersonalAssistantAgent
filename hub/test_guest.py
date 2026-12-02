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
