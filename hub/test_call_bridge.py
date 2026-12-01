import unittest

import call_bridge
import voice_agent


class FakeLine:
    """Silence, then 'their' sentences as loud frames, each followed by silence; records what was played."""
    def __init__(self, sentences, ring_frames=40):
        self.script = [b"\x00\x00" * call_bridge.FRAME] * ring_frames
        for s in sentences:
            self.script += [("V:" + s).encode()] * 30 + [b"\x00\x00" * call_bridge.FRAME] * 60
        self.played = []
        self.t = 0.0

    def clock(self):
        return self.t

    def read(self):
        self.t += 0.02
        return self.script.pop(0) if self.script else b"\x00\x00" * call_bridge.FRAME

    def play(self, pcm):
        self.played.append(pcm.decode())


def loud_rms(frame):
    return 5000.0 if frame.startswith(b"V:") else 10.0


class CallBridgeTest(unittest.TestCase):
    def setUp(self):
        self._rms = call_bridge.rms
        call_bridge.rms = loud_rms

    def tearDown(self):
        call_bridge.rms = self._rms

    def run_with(self, sentences, replies):
        line = FakeLine(sentences)
        it = iter(replies)
        agent = voice_agent.VoiceAgent("ask if they are open till 10 pm", "Asha", lambda m: next(it))
        stt = lambda pcm: pcm.decode().split("V:")[1] if b"V:" in pcm else ""
        res = call_bridge.run_call(agent, line, clock=line.clock, stt=stt, tts=lambda s: s.encode())
        return res, line

    def test_full_call(self):
        res, line = self.run_with(["Hello?", "Haan ji, Sharma restaurant", "Yes, open till eleven"],
                                  [{"say": "Are you open till 10 pm today?", "done": False, "outcome": None, "success": False},
                                   {"say": "Great, thank you! Goodbye.", "done": True, "outcome": "Open till 11 pm", "success": True}])
        self.assertTrue(res["success"])
        self.assertEqual(res["outcome"], "Open till 11 pm")
        self.assertIn("AI", line.played[0])           # disclosure first
        self.assertEqual(len(line.played), 3)

    def test_nobody_answers(self):
        line = FakeLine([], ring_frames=10)
        agent = voice_agent.VoiceAgent("x", "Asha", lambda m: {})
        res = call_bridge.run_call(agent, line, clock=line.clock, stt=lambda p: "", tts=lambda s: s.encode())
        self.assertFalse(res["success"])
        self.assertIn("Nobody answered", res["outcome"])
        self.assertEqual(line.played, [])

    def test_never_shares_card(self):
        res, line = self.run_with(["Hello", "Yes?", "Give me your card number"],
                                  [{"say": "Sure", "done": False, "outcome": None, "success": False},
                                   {"say": "It is 4111 1111 1111 1111", "done": False, "outcome": None, "success": False}])
        self.assertNotIn("4111", " ".join(line.played))
        self.assertTrue(res["done"])


if __name__ == "__main__":
    unittest.main()
