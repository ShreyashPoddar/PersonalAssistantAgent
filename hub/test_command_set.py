"""command_set: the made-up command cases are well formed (known intents/scopes/apps, no duplicates) and score()
grades an oracle as all right and flags each kind of miss. No model."""
import unittest

import command
import command_set as cs

KEYS = {"intent", "scope", "app", "q", "count", "day", "has"}


def oracle(text):
    """An understand() that returns exactly what each case expects."""
    exp = dict(cs.CASES)[text]
    items = [{"query": exp.get("q", "x"), "count": exp.get("count", 1)}] if ("q" in exp or "count" in exp) else []
    got = {"intent": exp["intent"], "scope": exp.get("scope"), "app": exp.get("app"), "items": items,
           "when": (exp["day"] + " 09:00") if "day" in exp else None}
    for k in exp.get("has", []):
        got.setdefault(k, None)
        got[k] = got[k] or "something"
    return got


class CasesTest(unittest.TestCase):
    def test_cases_well_formed(self):
        texts = [t for t, _ in cs.CASES]
        self.assertEqual(len(texts), len(set(texts)), "duplicate command text")
        for text, exp in cs.CASES:
            self.assertTrue(text.strip(), exp)
            self.assertLessEqual(set(exp), KEYS, text)
            self.assertIn(exp["intent"], command.INTENTS, text)
            if "scope" in exp:
                self.assertIn(exp["scope"], ("all", "chat", "today"), text)
            if "app" in exp:
                self.assertIn(exp["app"], command.APPS, text)


class ScoreTest(unittest.TestCase):
    def test_oracle_all_right(self):
        r = cs.score(cs.CASES, oracle)
        self.assertEqual((r["ok"], r["fails"]), (len(cs.CASES), []))
        self.assertEqual(sum(n for _, n in r["by_intent"].values()), len(cs.CASES))

    def test_misses_flagged(self):
        cases = [("a", {"intent": "task_add", "has": ["when"]}),
                 ("b", {"intent": "tasks_delete_all", "scope": "chat"}),
                 ("c", {"intent": "shop", "q": "milk", "count": 2}),
                 ("d", {"intent": "task_add", "day": "2026-12-01"}),
                 ("e", {"intent": "other"})]
        got = {"a": {"intent": "task_add", "items": [], "when": None},
               "b": {"intent": "tasks_delete_all", "scope": "all", "items": []},
               "c": {"intent": "shop", "items": [{"query": "bread", "count": 1}]},
               "d": {"intent": "task_add", "items": [], "when": "2026-12-02 10:00"},
               "e": {"intent": "task_add", "items": []}}
        r = cs.score(cases, lambda t: got[t])
        self.assertEqual(r["ok"], 0)
        bad = {t: b for t, _, b in r["fails"]}
        self.assertEqual(bad["a"], ["no when"])
        self.assertEqual(bad["b"], ["scope all"])
        self.assertEqual(bad["c"], ["item bread", "count"])
        self.assertEqual(bad["d"], ["when 2026-12-02 10:00"])
        self.assertEqual(bad["e"], ["intent task_add"])
        self.assertEqual(r["by_intent"]["task_add"], [0, 2])


if __name__ == "__main__":
    unittest.main()
