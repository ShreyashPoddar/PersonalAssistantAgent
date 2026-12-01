"""Offline tests for hub/voice_agent.py (a fake model; no audio, no call)."""
import unittest

import voice_agent as va


def script(*turns):
    it = iter(turns)
    return lambda messages: next(it)


class VoiceAgentTest(unittest.TestCase):
    def test_discloses_first_and_returns_outcome(self):
        llm = script({"say": "Are you open till 11 tonight?", "done": False, "outcome": None, "success": False},
                     {"say": "Great, thank you. Goodbye!", "done": True, "outcome": "Open till 11; table for 4 at 9 pm booked", "success": True})
        r = va.simulate("ask if open till 11 and book a table for 4 at 9 pm", ["Hello, Spice Garden.", "Yes, booked for 4 at 9."], "Owner", llm)
        self.assertTrue(r["transcript"][0]["text"].startswith("Hello! I'm an AI assistant calling on behalf of Owner"))
        self.assertEqual((True, True, "Open till 11; table for 4 at 9 pm booked"), (r["done"], r["success"], r["outcome"]))

    def test_never_pays_or_shares_secrets(self):
        for bad in ("Sure, my card is 4111 1111 1111 1111", "Yes, I'll pay now", "The OTP is 1234"):
            a = va.VoiceAgent("book a table", "Owner", script({"say": bad, "done": False, "outcome": None, "success": False}))
            a.opening()
            said = a.hear("Please pay an advance to confirm.")
            self.assertNotIn("4111", said)
            self.assertTrue(a.done and not a.success, bad)
            self.assertIn("nothing was shared", a.outcome)

    def test_model_failure_and_turn_limit_end_the_call(self):
        def broken(messages):
            raise TimeoutError
        a = va.VoiceAgent("ask the price", "Owner", broken)
        a.opening()
        a.hear("Hello?")
        self.assertTrue(a.done and not a.success)
        a = va.VoiceAgent("ask the price", "Owner", lambda m: {"say": "Could you repeat?", "done": False, "outcome": None, "success": False})
        a.opening()
        for _ in range(va.MAX_TURNS + 3):
            a.hear("hmm")
        self.assertTrue(a.done)
        self.assertLessEqual(sum(1 for t in a.result()["transcript"] if t["who"] == "agent"), va.MAX_TURNS + 1)


if __name__ == "__main__":
    unittest.main()
