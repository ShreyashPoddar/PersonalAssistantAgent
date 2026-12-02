"""shop_parse.clean / is_dish and task_same.same (model replies faked; no laptop model needed)."""
import io
import json
import unittest
from unittest import mock

import shop_parse
import task_same


def item(q, amount=None, unit=None, brand=None, count=1):
    return {"query": q, "amount": amount, "unit": unit, "brand": brand, "count": count}


def req(app="none", compare=False, items=(), restaurant=None, shopping=True):
    return {"shopping": shopping, "compare": compare, "app": app, "restaurant": restaurant, "items": list(items)}


class CleanTest(unittest.TestCase):
    def test_not_shopping(self):
        self.assertIsNone(shop_parse.clean(req(shopping=False, items=[item("milk")])))
        self.assertIsNone(shop_parse.clean("milk"))
        self.assertIsNone(shop_parse.clean(req(items=[])))

    def test_brand_size_count(self):
        out = shop_parse.clean(req(app="blinkit", items=[item("Milk", 500, "ml", "Amul", 2)]))
        self.assertEqual(out["app"], "blinkit")
        self.assertEqual(out["items"], [{"query": "amul milk", "size": [500.0, "ml"], "brand": "amul", "count": 2}])

    def test_bad_values(self):
        out = shop_parse.clean(req(app="zepto", items=[item("sugar", "lots", "kg", None, "x"), item("123"), item("  ")]))
        self.assertEqual(out["items"], [{"query": "sugar", "size": None, "brand": None, "count": 1}])
        out = shop_parse.clean(req(app="zepto", items=[item("rice", count=99)]))
        self.assertEqual(out["items"][0]["count"], 20)

    def test_non_dict_items_skipped(self):
        out = shop_parse.clean(req(app="zepto", items=["milk", None, item("curd")]))
        self.assertEqual([i["query"] for i in out["items"]], ["curd"])

    def test_unknown_app_and_compare(self):
        self.assertEqual(shop_parse.clean(req(app="amazon", items=[item("salt")]))["app"], "none")
        self.assertEqual(shop_parse.clean(req(app="none", compare=True, items=[item("salt")]))["app"], "all")

    def test_dish_goes_to_food(self):
        out = shop_parse.clean(req(app="none", items=[item("chicken biryani")], restaurant="Paradise"))
        self.assertEqual(out["app"], "food")
        self.assertEqual(out["items"][0]["restaurant"], "paradise")
        self.assertIsNone(out["items"][0]["size"])
        # a named grocery app keeps the request; restaurant ignored there
        out = shop_parse.clean(req(app="zepto", items=[item("biryani masala", 100, "g")], restaurant="x"))
        self.assertEqual(out["app"], "zepto")
        self.assertNotIn("restaurant", out["items"][0])

    def test_is_dish(self):
        self.assertTrue(shop_parse.is_dish("paneer butter masala"))
        self.assertTrue(shop_parse.is_dish("बिरयानी"))
        self.assertFalse(shop_parse.is_dish("dosa batter"))
        self.assertFalse(shop_parse.is_dish("frozen naan 400 g"))
        self.assertFalse(shop_parse.is_dish("milk"))


def fake_reply(content):
    body = json.dumps({"choices": [{"message": {"content": content}}]}).encode()
    return mock.patch("urllib.request.urlopen", return_value=io.BytesIO(body))


class ParseTest(unittest.TestCase):
    def test_parse_ok_and_garbage(self):
        with fake_reply(json.dumps(req(app="zepto", items=[item("white peas", 500, "g")]))):
            self.assertEqual(shop_parse.parse("http://x", "zepto se aadha kilo safed matar")["items"][0]["size"], [500.0, "g"])
        with fake_reply("not json"):
            self.assertIsNone(shop_parse.parse("http://x", "hi"))


class SameTest(unittest.TestCase):
    TASKS = [{"title": "Pay A 500", "due": None}, {"title": "Submit DBMS assignment", "due": "2026-12-03"}]

    def test_empty_list_skips_model(self):
        with mock.patch("urllib.request.urlopen") as u:
            self.assertEqual(task_same.same("http://x", "t", "", []), -1)
            u.assert_not_called()

    def test_index_range(self):
        for reply, want in [('{"same": 1}', 1), ('{"same": -1}', -1), ('{"same": 5}', -1), ('{"same": -3}', -1)]:
            with fake_reply(reply):
                self.assertEqual(task_same.same("http://x", 'DBMS "assignment"', "", self.TASKS), want, reply)



class SizeTest(unittest.TestCase):
    def test_said_sizes(self):
        self.assertEqual(shop_parse.said_sizes("2 kg atta, 1.5 litre oil, 500 gm dahi, 200ml cream"),
                         [[2000.0, "g"], [1500.0, "ml"], [500.0, "g"], [200.0, "ml"]])
        self.assertEqual(shop_parse.said_sizes("ek kilo chini, 1 laddoo"), [])
        self.assertEqual(shop_parse.said_sizes(None), [])

    def test_fix_sizes_kg_written_as_g(self):
        items = [{"query": "atta", "size": [1.0, "g"]}, {"query": "oil", "size": [1.0, "ml"]}, {"query": "salt", "size": None}]
        shop_parse.fix_sizes(items, "1 kg atta, 1 litre oil, namak")
        self.assertEqual([i["size"] for i in items], [[1000.0, "g"], [1000.0, "ml"], None])

    def test_fix_sizes_keeps_right_and_said_sizes(self):
        items = [{"query": "atta", "size": [2000.0, "g"]}, {"query": "saffron", "size": [2.0, "g"]}]
        shop_parse.fix_sizes(items, "2 kg atta and 2 g saffron")
        self.assertEqual([i["size"] for i in items], [[2000.0, "g"], [2.0, "g"]])

if __name__ == "__main__":
    unittest.main()
