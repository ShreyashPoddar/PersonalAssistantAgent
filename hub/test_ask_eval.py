"""ask_eval.lang_ok and the scoring loop, with ask.answer faked (no model needed)."""
import io
import sys
import unittest
from unittest import mock

import ask_eval


class LangOk(unittest.TestCase):
    def test_hindi_needs_devanagari(self):
        self.assertTrue(ask_eval.lang_ok("मम्मी ने दूध और ब्रेड लाने को कहा", "hindi"))
        self.assertFalse(ask_eval.lang_ok("Mummy ne doodh aur bread bola", "hindi"))

    def test_english_and_hinglish_reject_devanagari(self):
        self.assertTrue(ask_eval.lang_ok("Your train is on 12 Dec at 6 AM", "english"))
        self.assertTrue(ask_eval.lang_ok("Lab meeting 5 baje hai", "hinglish"))
        self.assertFalse(ask_eval.lang_ok("लैब मीटिंग 5 बजे है", "hinglish"))

    def test_a_few_hindi_words_in_english_is_still_english(self):
        self.assertTrue(ask_eval.lang_ok("Mummy (मम्मी) asked for milk and bread from the shop on the way home", "english"))

    def test_empty_answer(self):
        self.assertTrue(ask_eval.lang_ok("", "english"))
        self.assertFalse(ask_eval.lang_ok("", "hindi"))


class Cases(unittest.TestCase):
    def test_cases_are_well_formed(self):
        for q, need, lang in ask_eval.CASES:
            self.assertIn(lang, ("english", "hinglish", "hindi"))
            self.assertTrue(need and all(group for group in need), q)
            for group in need:
                for alt in group:
                    self.assertEqual(alt, alt.lower(), "alternatives are matched against the lowercased answer")

    def test_records_are_made_up_shape(self):
        for r in ask_eval.RECORDS:
            self.assertEqual(set(r), {"src", "when", "title", "text"})


class Main(unittest.TestCase):
    def run_main(self, answer):
        out = io.StringIO()
        out.reconfigure = lambda **kw: None
        with mock.patch.object(ask_eval.ask, "answer", side_effect=answer), \
                mock.patch.object(sys, "argv", ["ask_eval.py"]), mock.patch.object(sys, "stdout", out):
            ask_eval.main()
        return out.getvalue()

    def test_errors_count_as_bad_not_crash(self):
        def boom(*a, **kw):
            raise TimeoutError

        text = self.run_main(boom)
        n = len(ask_eval.CASES)
        self.assertIn(f"facts 0/{n}", text)
        self.assertIn("(error TimeoutError)", text)

    def test_perfect_answers_score_full(self):
        def good(llm, q, now, records, timeout):
            for cq, need, lang in ask_eval.CASES:
                if cq == q:
                    words = " ".join(group[0] for group in need)
                    return ("उत्तर " * 20 + words) if lang == "hindi" else words
            raise AssertionError(q)

        text = self.run_main(good)
        n = len(ask_eval.CASES)
        self.assertIn(f"facts {n}/{n}, language {n}/{n}", text)


if __name__ == "__main__":
    unittest.main()
