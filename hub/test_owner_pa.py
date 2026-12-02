import unittest

from owner_pa import TELLS_THEM, decide


class TellsThemTest(unittest.TestCase):
    def test_owner_telling_them_to_use_pa(self):
        for t in ["Suno, ask PA who are you to me", "PA se pooch le", "message PA if you need anything", "try PA, it works",
                  "ask the PA"]:
            self.assertTrue(TELLS_THEM.search(t), t)
            self.assertFalse(decide("http://127.0.0.1:9", "Ravi", "Aman", t, [])["addressed"])

    def test_owner_talking_to_pa(self):
        for t in ["PA, summarize this for her", "PA introduce yourself", "PA tell him the address", "@PA translate that"]:
            self.assertFalse(TELLS_THEM.search(t), t)


if __name__ == "__main__":
    unittest.main()
