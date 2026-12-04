"""command.clean / fix and ask.clean_plan / language / format_snippets on made-up commands (no model needed)."""
import io
import json
import unittest
from unittest import mock

import ask
import command


def raw(intent="other", **kw):
    d = {"intent": intent, "title": None, "when": None, "scope": None, "app": "none", "restaurant": None,
         "items": [], "contact": None, "body": None}
    d.update(kw)
    return d


def item(q, amount=None, unit=None, brand=None, count=1):
    return {"query": q, "amount": amount, "unit": unit, "brand": brand, "count": count}


class CleanTest(unittest.TestCase):
    def test_bad_input_is_other(self):
        for r in (None, [], "x", {"intent": "launch_rockets"}, {}):
            out = command.clean(r)
            self.assertEqual(out["intent"], "other")
            self.assertEqual(out["items"], [])
            self.assertEqual(set(out), set(command.SCHEMA["properties"]))

    def test_short_output_filled_back(self):
        # the model may leave out fields that don't apply (only intent is required); clean() fills the defaults
        self.assertEqual(command.SCHEMA["required"], ["intent"])
        out = command.clean({"intent": "call", "contact": "papa"})
        self.assertEqual(set(out), set(command.SCHEMA["properties"]))
        self.assertEqual((out["contact"], out["app"], out["items"], out["when"]), ("papa", "none", [], None))

    def test_examples_are_short(self):
        # few-shot answers show only the fields that apply, compact, so the model copies the short form
        answers = [m for m in command.messages("x", "now") if m["role"] == "assistant"]
        self.assertEqual(len(answers), len(command.EXAMPLES))
        for m in answers:
            self.assertNotIn(": ", m["content"])
            self.assertNotIn('"body":null', m["content"])
            self.assertIn('"intent":', m["content"])

    def test_unknown_app_and_bad_when(self):
        out = command.clean(raw("task_add", title="  pay rent  ", app="amazon", when="tomorrow 5pm"))
        self.assertEqual(out["app"], "none")
        self.assertIsNone(out["when"])
        self.assertEqual(out["title"], "pay rent")

    def test_good_when_kept(self):
        self.assertEqual(command.clean(raw("alarm", when="2026-12-01 07:30"))["when"], "2026-12-01 07:30")
        self.assertEqual(command.clean(raw("task_add", when="2026-12-01"))["when"], "2026-12-01")

    def test_long_text_cut(self):
        self.assertEqual(len(command.clean(raw("message", body="a" * 500))["body"]), 200)

    def test_items_cleaned(self):
        out = command.clean(raw("shop_buy", app="zepto", items=[
            item("  Toned   MILK ", 1, "ml", "Amul", 3),
            item("", 2, "g"),                       # empty query dropped
            item("eggs", None, "pc", None, 0),      # count floor 1, no size without amount
            item("rice", "x", "kg", None, "lots"),  # bad amount/unit/count
            item("atta", 5, "g", None, 99),         # count capped 20
        ]))
        self.assertEqual(out["items"], [
            {"query": "amul toned milk", "size": [1.0, "ml"], "brand": "amul", "count": 3},
            {"query": "eggs", "size": None, "brand": None, "count": 1},
            {"query": "rice", "size": None, "brand": None, "count": 1},
            {"query": "atta", "size": [5.0, "g"], "brand": None, "count": 20},
        ])

    def test_brand_not_doubled(self):
        out = command.clean(raw("shop_buy", items=[item("amul butter", brand="Amul")]))
        self.assertEqual(out["items"][0]["query"], "amul butter")

    def test_at_most_eight_items(self):
        out = command.clean(raw("shop_buy", items=[item(f"thing {i}") for i in range(12)]))
        self.assertEqual(len(out["items"]), 8)

    def test_shop_without_items_is_other(self):
        self.assertEqual(command.clean(raw("shop_buy", app="zepto"))["intent"], "other")
        self.assertEqual(command.clean(raw("shop_compare"))["intent"], "other")

    def test_shop_without_app_means_all(self):
        self.assertEqual(command.clean(raw("shop_buy", items=[item("milk")]))["app"], "all")
        self.assertEqual(command.clean(raw("shop_compare", items=[item("milk")]))["app"], "all")
        self.assertEqual(command.clean(raw("shop_add_compared"))["app"], "none")


class FixTest(unittest.TestCase):
    def shop(self, text, intent="shop_buy", app="all", items=None):
        return command.fix(command.clean(raw(intent, app=app, items=items or [item("milk")])), text)

    def test_named_shop_wins(self):
        self.assertEqual(self.shop("order milk from instamart", app="swiggy")["app"], "instamart")
        self.assertEqual(self.shop("zepto se doodh mangao")["app"], "zepto")
        self.assertEqual(self.shop("flipkart minutes pe milk")["app"], "minutes")

    def test_swiggy_or_zomato_is_food(self):
        self.assertEqual(self.shop("swiggy ya zomato se biryani", items=[item("biryani")])["app"], "food")

    def test_dish_without_shop_is_food(self):
        self.assertEqual(self.shop("order a chicken biryani", items=[item("chicken biryani")])["app"], "food")
        # grocery words keep it a grocery buy
        self.assertEqual(self.shop("buy 200 g biryani masala", items=[item("biryani masala")])["app"], "all")
        self.assertEqual(self.shop("biryani on all apps", items=[item("biryani")])["app"], "all")

    def test_compare_with_buy_verb_is_buy(self):
        self.assertEqual(self.shop("get milk wherever it's cheapest", intent="shop_compare")["intent"], "shop_buy")
        self.assertEqual(self.shop("how much is milk, I want to buy", intent="shop_compare")["intent"], "shop_compare")
        self.assertEqual(self.shop("compare milk prices", intent="shop_compare")["intent"], "shop_compare")

    def test_wake_up_title_only_when_asked(self):
        out = command.fix(command.clean(raw("ring_me", title="Wake up")), "call me now")
        self.assertIsNone(out["title"])
        out = command.fix(command.clean(raw("ring_me", title="Wake up")), "wake me up at 7")
        self.assertEqual(out["title"], "Wake up")
        out = command.fix(command.clean(raw("ring_me", title="Wake up")), "mujhe 6 baje utha dena")
        self.assertEqual(out["title"], "Wake up")

    def test_kg_size_fixed(self):
        out = self.shop("buy 2 kg atta", items=[item("atta", 2, "g")])
        self.assertEqual(out["items"][0]["size"], [2000.0, "g"])

    def test_non_shop_untouched(self):
        out = command.fix(command.clean(raw("task_add", title="call zepto support")), "remind me to call zepto support")
        self.assertEqual(out["app"], "none")
        self.assertEqual(out["intent"], "task_add")


class UnderstandTest(unittest.TestCase):
    def fake(self, content):
        body = json.dumps({"choices": [{"message": {"content": content}}]}).encode()
        cm = mock.MagicMock()
        cm.__enter__.return_value = io.BytesIO(body)
        return mock.patch("urllib.request.urlopen", return_value=cm)

    def test_parses_and_fixes(self):
        with self.fake(json.dumps(raw("shop_buy", app="swiggy", items=[item("milk")]))) as m:
            out = command.understand("http://x", "instamart se milk", "now")
        self.assertEqual(out["app"], "instamart")
        sent = json.loads(m.call_args[0][0].data)
        self.assertEqual(sent["lora"], [{"id": 0, "scale": 0.0}])   # chat-task adapter off

    def test_bad_json_is_other(self):
        with self.fake("not json"):
            self.assertEqual(command.understand("http://x", "hello", "now")["intent"], "other")


class AskTest(unittest.TestCase):
    def test_language(self):
        self.assertEqual(ask.language("कल क्या है?"), "hindi")
        self.assertEqual(ask.language("kal kya hai"), "hinglish")
        self.assertEqual(ask.language("what is due tomorrow"), "english")

    def test_clean_plan(self):
        p = ask.clean_plan({"keywords": ["Rent", "rent", "x", " Fees "], "people": ["Amit"],
                            "sources": ["sms", "bogus"], "days": 9999}, "when is rent due")
        self.assertEqual(p["keywords"], ["rent", "fees", "amit"])
        self.assertEqual(p["people"], ["amit"])
        self.assertEqual(p["sources"], ["sms"])
        self.assertEqual(p["days"], 400)
        self.assertEqual(p["language"], "english")

    def test_clean_plan_defaults(self):
        p = ask.clean_plan({"days": "soon"}, "paisa kab aaya")
        self.assertEqual(p["days"], 30)
        self.assertEqual(p["sources"], ["chats", "sms", "tasks", "money", "memory"])
        self.assertEqual(p["language"], "hinglish")
        self.assertEqual(ask.clean_plan({"days": 0}, "q")["days"], 30)

    def test_clean_plan_bad_shapes(self):
        # a bare string field is one item, not a list of letters; a non-object plan falls back to defaults
        p = ask.clean_plan({"keywords": "rent", "people": "Amit", "sources": "sms", "days": 7}, "rent kab")
        self.assertEqual(p["keywords"], ["rent", "amit"])
        self.assertEqual(p["people"], ["amit"])
        self.assertEqual(p["sources"], ["sms"])
        for bad in ([], ["rent"], "rent", None, 5):
            q = ask.clean_plan(bad, "when is rent due")
            self.assertEqual(q["keywords"], [])
            self.assertEqual(q["days"], 30)
        self.assertEqual(ask.clean_plan({"keywords": [{"a": 1}, "fees", None]}, "q")["keywords"], ["fees"])

    def test_format_snippets_me_first_and_budget(self):
        snips = [{"src": "chats", "when": "d1", "title": "t", "text": "x" * 1000},
                 {"src": "me", "when": "", "title": "profile", "text": "y" * 5000}]
        out = ask.format_snippets(snips).split("\n")
        self.assertTrue(out[0].startswith("[me"))
        self.assertEqual(out[0].count("y"), 3600)
        self.assertEqual(out[1].count("x"), 600)
        self.assertEqual(len(ask.format_snippets(snips, budget=3700).split("\n")), 1)
        self.assertEqual(ask.format_snippets([]), "(no records found)")


if __name__ == "__main__":
    unittest.main()
