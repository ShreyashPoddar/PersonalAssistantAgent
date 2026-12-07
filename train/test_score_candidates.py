import unittest

from score_candidates import category_diff, scales_for, verdict


def S(passed, false, **cats):
    return {"passed": passed, "cases": 64, "false_tasks": false,
            "by_category": {k.replace("_", " "): v for k, v in cats.items()}}


class ScoreCandidatesTest(unittest.TestCase):
    def test_more_passed_ships(self):
        self.assertTrue(verdict(S(59, 3, request="16/18"), S(60, 5, request="15/18"))[0])

    def test_fewer_passed_rejected(self):
        self.assertFalse(verdict(S(59, 3), S(58, 0))[0])

    def test_equal_passed_needs_fewer_false_tasks(self):
        self.assertFalse(verdict(S(59, 3), S(59, 3))[0])
        self.assertTrue(verdict(S(59, 3, money="3/3"), S(59, 2, money="3/3"))[0])

    def test_equal_passed_with_collapse_rejected(self):
        ok, why = verdict(S(59, 3, owner_named="8/8", request="16/18"), S(59, 2, owner_named="6/8", request="18/18"))
        self.assertFalse(ok)
        self.assertIn("owner named", why)
        self.assertFalse(verdict(S(59, 3, vague="1/1", request="16/18"), S(59, 2, vague="0/1", request="17/18"))[0])

    def test_scales_turn_on_one_candidate(self):
        self.assertEqual(scales_for(2, 3), "0:0,1:0,2:1,3:0")
        self.assertEqual(scales_for(1, 1), "0:0,1:1")

    def test_category_diff(self):
        self.assertEqual(category_diff(S(59, 3, request="16/18", money="3/3"), S(57, 3, request="14/18", money="3/3")),
                         "request 14/18 (-2)")
        self.assertEqual(category_diff(S(59, 3, money="3/3"), S(59, 3, money="3/3")), "same per category")


if __name__ == "__main__":
    unittest.main()
