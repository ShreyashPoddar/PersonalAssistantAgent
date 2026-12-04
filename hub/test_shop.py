"""cd hub && python test_shop.py"""
import json
import threading
import unittest
import urllib.error
import urllib.request

import shop


class PickTest(unittest.TestCase):
    OFFERS = shop.normalize([
        {"key": "a", "name": "Aashirvaad Red Chilli Powder", "price": 45, "qtyText": "1 pack (100 g)"},
        {"key": "b", "name": "Aashirvaad Red Chilli Powder", "price": 217, "qtyText": "500 g"},
        {"key": "c", "name": "Aachi Chilli Powder", "price": 52, "qtyText": "100 g"},
        {"key": "d", "name": "Orika Hot Red Chilli Powder", "price": 76, "qtyText": "200 g"},
        {"key": "e", "name": "Chilli Flakes", "price": 20, "qtyText": "100 g"},
        {"key": "f", "name": "bad", "price": "x"},
    ])

    def test_qty(self):
        self.assertEqual((100.0, "g"), shop.qty("1 pack (100 g)"))
        self.assertEqual((5000.0, "g"), shop.qty("1 pc (5 kg)"))
        self.assertEqual((400.0, "g"), shop.qty("2 x 200 g"))
        self.assertEqual((1000.0, "ml"), shop.qty("1 L"))
        # multi-packs with longer unit spellings keep the multiplier
        self.assertEqual((1000.0, "g"), shop.qty("2 x 500 gms"))
        self.assertEqual((2000.0, "ml"), shop.qty("2 x 1 litre"))
        self.assertEqual((3000.0, "g"), shop.qty("3 x 1 kgs"))
        self.assertEqual((2000.0, "ml"), shop.qty("2 liters"))

    def test_cheapest_per_gram(self):
        best, n = shop.pick(self.OFFERS, shop.Wants("red chilli powder"))
        # Orika (38/100 g) is a local brand: skipped; Aashirvaad 500 g (43.4/100 g) wins among the 3 known brands
        self.assertEqual(("b", 3), (best["key"], n))
        # naming the brand lets it in
        self.assertEqual("d", shop.pick(self.OFFERS, shop.Wants("orika red chilli powder", None, "orika"))[0]["key"])

    def test_local_brands_and_produce(self):
        self.assertIsNone(shop.known_brand("Daily Good Red Chilli Powder"))
        self.assertIsNone(shop.known_brand("Hot Red Chilli Powder | Lal Mirch"))
        self.assertEqual("tata sampann", shop.known_brand("Tata Sampann Chilli Powder"))
        onion = shop.normalize([{"key": "o", "name": "Onion (Vengayam)", "price": 30, "qtyText": "1 kg"}])
        self.assertEqual("o", shop.pick(onion, shop.Wants("onion"))[0]["key"])      # fresh produce: no brand needed

    def test_limits_never_relaxed(self):
        self.assertEqual("a", shop.pick(self.OFFERS, shop.Wants("red chilli powder", (100.0, "g")))[0]["key"])
        self.assertEqual("b", shop.pick(self.OFFERS, shop.Wants("chilli powder", None, "aashirvaad"))[0]["key"])
        self.assertIsNone(shop.pick(self.OFFERS, shop.Wants("red chilli powder", (1000.0, "g")))[0])
        self.assertIsNone(shop.pick(self.OFFERS, shop.Wants("red chilli powder", None, "everest"))[0])

    def test_other_products_are_not_it(self):
        self.assertFalse(shop.relevant("Sakthi IDLI CHILLI POWDER", "red chilli powder"))
        self.assertFalse(shop.relevant("MTR Kashmiri Chilli Powder", "red chilli powder"))
        self.assertTrue(shop.relevant("MTR Kashmiri Chilli Powder", "kashmiri chilli powder"))
        self.assertTrue(shop.relevant("Aashirvaad Lal Mirch/ Chilli Powder (Milagai Podi)", "red chilli powder"))

    def test_say(self):
        job = {"app": "blinkit", "query": "red chilli powder", "size": [100, "g"], "brand": None}
        res = {"status": "added", "best": self.OFFERS[0], "matching": 2}
        self.assertIn("Blinkit cart", shop.say(job, res))
        self.assertIn("100 g pack", shop.say(job, res))
        self.assertIn("added nothing", shop.say(job, {"status": "nomatch"}))


class BillTest(unittest.TestCase):
    ZEPTO = "Bill Summary|Item Total|₹60|₹39|Delivery Fee|₹30|Free above ₹149 (Unlock by adding ₹110 more)|Handling Fee|₹15|To Pay|₹105|₹84"
    INSTAMART = "BILL DETAILS|Item Total|₹225.00|₹153.00|Handling Fee|₹12.85|₹12.00|Delivery Partner Fee|₹34.00|FREE|To Pay|₹271.85|₹165"
    BLINKIT = ("Bill details|Items total|Saved ₹25|₹70|₹45|Delivery charge|₹35|Handling charge|₹6|Small cart charge|₹20|"
               "Grand total|₹106|Your total savings|₹25|Shop for ₹104 more to|save ₹35|on delivery charge")

    def bill(self, t):
        return shop.parse_bill(t.replace("|", chr(10)))

    def test_parse(self):
        z = self.bill(self.ZEPTO)
        self.assertEqual((39, 30, 15, 84, 149), (z["items"], z["delivery"], z["handling"], z["total"], z["free_at"]))
        i = self.bill(self.INSTAMART)
        self.assertEqual((153, 0, 34, 12, 165), (i["items"], i["delivery"], i["delivery_full"], i["handling"], i["total"]))
        b = self.bill(self.BLINKIT)
        self.assertEqual((45, 35, 6, 20, 106, 149), (b["items"], b["delivery"], b["handling"], b["small_cart"], b["total"], b["free_at"]))
        self.assertIsNone(shop.parse_bill("no bill here"))

    def test_fees_from_learned_rules(self):
        import tempfile
        from pathlib import Path
        p = Path(tempfile.mkdtemp()) / "fees.json"
        f = shop.learn_fees("blinkit", self.bill(self.BLINKIT), p)
        small = shop.fees_for(f, 45)
        self.assertEqual((35, 6, 20, 61, 104), (small["delivery"], small["handling"], small["small_cart"], small["fees"], small["to_free"]))
        big = shop.fees_for(f, 300)
        self.assertEqual((0, 0), (big["delivery"], big["to_free"]))
        self.assertEqual(0, big["small_cart"])    # above the free-delivery line a cart isn't "small"
        self.assertEqual(20, shop.fees_for(f, 100)["small_cart"])   # unsure and below it: counted
        f = shop.learn_fees("blinkit", {"items": 200, "total": 206, "handling": 6, "delivery": 0}, p)
        self.assertEqual(0, shop.fees_for(f, 250)["small_cart"])
        self.assertIsNone(shop.fees_for(None, 100))


class LocationTest(unittest.TestCase):
    def test_nearest_saved_address(self):
        saved = [{"label": "Home", "lat": 28.60, "lng": 77.20, "texts": ["Flat 1, Sample Towers"]},
                 {"label": "College", "lat": 28.623, "lng": 77.213, "texts": ["Main Block, Example College"]},
                 {"label": "PG", "lat": 19.07, "lng": 72.87, "texts": ["Room 2, Demo Hostel"]}]
        best, d = shop.nearest(saved, (28.622, 77.214))
        self.assertEqual("College", best["label"])
        self.assertLess(d, 0.3)
        self.assertEqual("PG", shop.nearest(saved, (19.08, 72.86))[0]["label"])

    def test_state_readers(self):
        import json as j
        bl = {"ls": {"addressesV2": j.dumps({"addresses": {"addresses_data": [
            {"label": "Home", "latitude": "28.6", "longitude": "77.2", "display_address": "Flat 1, Sample Towers"}]}})},
              "ck": {"gr_1_lat": "28.6", "gr_1_lon": "77.2"}}
        saved, cur = shop._blinkit_state(bl)
        self.assertEqual(("Home (Flat 1)", (28.6, 77.2)), (saved[0]["label"], cur))
        sw = {"ls": {}, "ck": {"userLocation": j.dumps({"lat": 28.6, "lng": 77.2, "address": "Sample Towers"})}}
        self.assertEqual((28.6, 77.2), shop._swiggy_state(sw)[1])

    def test_far_shops_are_skipped_and_said(self):
        locs = {"blinkit": {"status": "same", "label": "Home", "km": 0.1},
                "zepto": {"status": "switched", "label": "Other", "km": 240.0}}
        self.assertTrue(shop.usable(locs["blinkit"]))
        self.assertFalse(shop.usable(locs["zepto"]))
        text = shop.say_location(locs)
        self.assertIn("Blinkit → your 'Home' address", text)
        self.assertIn("Zepto skipped", text)


class OrderTest(unittest.TestCase):
    def run_order(self, answer):
        """answer(job) -> (steps results, page text) from a fake extension."""
        jobs = shop.Jobs()
        seen = {}

        def fake():
            job = jobs.next(5)
            seen["job"] = job
            steps, text = answer(job)
            jobs.finish(job["id"], "page", "", json.dumps({"steps": steps, "text": text, "frameText": []}))

        t = threading.Thread(target=fake)
        t.start()
        r = shop.place_order(jobs, "blinkit", 106.0, timeout=10)
        t.join(5)
        return r, seen["job"]

    def test_steps_carry_the_confirmed_total_and_order_flag(self):
        st = shop.order_steps("blinkit", 106.0)
        self.assertIn({"expect": "₹106"}, st)
        self.assertTrue(st[-1]["final"])
        self.assertIsNone(shop.order_steps("instamart", 50.0))
        r, job = self.run_order(lambda j: ([{"ok": True}] * len(j["steps"]), "Order placed! Arriving in 10 mins"))
        self.assertTrue(job["order"])
        self.assertEqual("placed", r["status"])

    def test_no_cod_total_changed_and_unknown(self):
        n = len(shop.order_steps("blinkit", 106.0))
        r, _ = self.run_order(lambda j: ([{"ok": True}] * 3 + [{"ok": False, "why": "rejected", "said": "Cash on delivery is not available between 12:00 AM and 6:00 AM"}], ""))
        self.assertEqual("nocod", r["status"])
        self.assertIn("isn't possible", shop.say_order("blinkit", 106, r))
        r, _ = self.run_order(lambda j: ([{"ok": True}, {"ok": False, "why": "expected text not on the page"}], ""))
        self.assertTrue(r["total_changed"])
        self.assertIn("total changed", shop.say_order("blinkit", 106, r))
        r, _ = self.run_order(lambda j: ([{"ok": True}] * n, "Select Payment Method"))
        self.assertEqual("unknown", r["status"])
        self.assertIn("won't retry", shop.say_order("blinkit", 106, r))

    def test_preview_words(self):
        p = {"status": "ok", "bill": {"items": 45.0, "total": 106.0}}
        t = shop.say_preview("blinkit", p)
        self.assertIn("₹106", t)
        self.assertIn("Say yes", t)
        self.assertIn("isn't set up", shop.say_preview("minutes", {"status": "unsupported"}))

    def test_other_fees_are_counted(self):
        b = shop.parse_bill(chr(10).join(["Item Total", "₹157.00", "Handling Fee", "₹12.00", "Delivery Partner Fee", "₹34.00",
                                          "FREE", "Late Night Fee", "₹10.00", "To Pay", "₹179"]))
        self.assertEqual((157, 12, 0, 10, 179), (b["items"], b["handling"], b["delivery"], b["other"], b["total"]))


class BasketTest(unittest.TestCase):
    PRICES = {  # shop → item → price (100 g / 5 kg packs); minutes has no atta
        "zepto": {"chilli": 39, "atta": 260}, "blinkit": {"chilli": 45, "atta": 230},
        "instamart": {"chilli": 24, "atta": 290}, "minutes": {"chilli": 20},
    }

    def setUp(self):
        import tempfile
        from pathlib import Path
        self._real_fees = shop.FEES_FILE
        shop.FEES_FILE = Path(tempfile.mkdtemp()) / "fees.json"   # never touch the laptop's learned fees
        self.BILLS = {}

    def tearDown(self):
        shop.FEES_FILE = self._real_fees

    def run_basket(self, items, apps=None, phone_apps=()):
        jobs = shop.Jobs()
        added = []

        def fake_extension():
            while True:
                job = jobs.next(2)
                if not job:
                    return
                if job.get("kind") == "page":   # cart bills: from BILLS when given, else an empty cart
                    jobs.finish(job["id"], "page", "", self.BILLS.get(next((a for a, (u, _) in shop.CARTS.items() if job["url"].startswith(u)), ""), ""))
                    continue
                key = "chilli" if "chilli" in job["query"] else "atta"
                p = self.PRICES[job["app"]].get(key)
                name = "Everest Red Chilli Powder" if key == "chilli" else "Aashirvaad Atta"
                jobs.offers(job["id"], [{"key": "k", "name": name, "price": p, "qtyText": "100 g" if key == "chilli" else "5 kg"}] if p else [])
                if p and not job["dry"]:
                    added.append((job["app"], key))
                jobs.finish(job["id"], ("dry" if job["dry"] else "added") if p else "nomatch")

        t = threading.Thread(target=fake_extension)
        t.start()
        out = shop.basket(jobs, items, apps, phone_apps=phone_apps)
        t.join(10)
        return out, added

    BILLS = {}
    ITEMS = [{"query": "red chilli powder", "size": [100.0, "g"], "brand": None},
             {"query": "atta", "size": [5000.0, "g"], "brand": None}]

    def test_lowest_total_for_the_whole_list_wins(self):
        out, added = self.run_basket(self.ITEMS)
        # blinkit 275 < zepto 299 < instamart 314; minutes is cheapest for chilli but has no atta
        self.assertEqual("blinkit", out["winner"])
        self.assertEqual([("blinkit", "chilli"), ("blinkit", "atta")], sorted(added, key=lambda x: x[1] != "chilli"))
        text = shop.say_basket(out)
        self.assertIn("Cheapest with fees: Blinkit", text)
        self.assertIn("2 of 2", text)
        self.assertIn("no atta", text)

    def test_fees_can_change_the_winner(self):
        # Blinkit's items are cheapest (275 vs Zepto 299) but its cart bill shows 35 delivery + 6 handling + 20 small cart
        # below its free-delivery line; Zepto's bill: free delivery above 149, handling 15 → Zepto wins with fees.
        bl = BillTest.BLINKIT.replace("Shop for ₹104 more to|save ₹35|on delivery charge", "Shop for ₹1000 more to|save ₹35|on delivery charge")
        self.BILLS = {"blinkit": bl.replace("|", chr(10)), "zepto": BillTest.ZEPTO.replace("|", chr(10))}
        out, added = self.run_basket(self.ITEMS)
        self.assertEqual("zepto", out["winner"])
        text = shop.say_basket(out)
        self.assertIn("Blinkit ₹336", text)            # 275 + 35 + 6 + 20
        self.assertIn("free delivery with", text)

    def test_zepto_win_is_left_to_the_phone_app(self):
        bl = BillTest.BLINKIT.replace("Shop for ₹104 more to|save ₹35|on delivery charge", "Shop for ₹1000 more to|save ₹35|on delivery charge")
        self.BILLS = {"blinkit": bl.replace("|", chr(10)), "zepto": BillTest.ZEPTO.replace("|", chr(10))}
        out, added = self.run_basket(self.ITEMS, phone_apps={"zepto"})
        self.assertEqual(("phone", "zepto"), (out["status"], out["winner"]))
        self.assertEqual([], added)   # nothing added to Zepto's website cart
        text = shop.say_basket(out)
        self.assertIn("Zepto — adding 2 of 2 in your phone's Zepto app", text)
        self.assertNotIn("[test]", text)
        self.assertNotIn("and pay", text)

    def test_one_shop_many_items(self):
        out, added = self.run_basket(self.ITEMS, ["zepto"])
        self.assertEqual(2, len(added))
        self.assertIn("Zepto — added 2 of 2", shop.say_basket(out))


class ExtApiTest(unittest.TestCase):
    def setUp(self):
        self.jobs = shop.Jobs()
        self.srv = shop.start_ext_server(self.jobs, port=0)
        self.port = self.srv.server_address[1]
        self.srv.RequestHandlerClass = shop.make_ext_handler(self.jobs, self.port)

    def tearDown(self):
        self.srv.shutdown()

    def call(self, path, body=None, origin=shop.EXT_ORIGIN):
        req = urllib.request.Request(f"http://127.0.0.1:{self.port}{path}", data=json.dumps(body).encode() if body is not None else None)
        if origin:
            req.add_header("Origin", origin)
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            return e.code, None

    def test_only_the_extension(self):
        self.assertEqual(401, self.call("/ext/next", {}, origin=None)[0])
        self.assertEqual(401, self.call("/ext/next", {}, origin="https://evil.example")[0])
        self.assertEqual(401, self.call("/ext/next", {}, origin="chrome-extension://someotherextensionid")[0])

    def test_round_trip(self):
        job = self.jobs.submit("blinkit", "red chilli powder", [100.0, "g"], None)
        self.assertIn("blinkit.com/s/?q=red%20chilli%20powder", job["url"])
        out = {}
        t = threading.Thread(target=lambda: out.update(r=self.jobs.wait(job["id"], 10)))
        t.start()
        code, got = self.call("/ext/next", {})
        self.assertEqual((200, job["id"]), (code, got["job"]["id"]))
        code, ans = self.call("/ext/offers", {"id": job["id"], "offers": [
            {"key": "k1", "name": "Aachi Chilli Powder", "price": 52, "qtyText": "100 g"},
            {"key": "k2", "name": "Hot Red Chilli Powder", "price": 57, "qtyText": "100 g"}]})
        self.assertEqual("k1", ans["pick"])
        self.call("/ext/result", {"id": job["id"], "status": "added"})
        t.join(5)
        self.assertEqual("added", out["r"]["status"])
        self.assertEqual("k1", out["r"]["best"]["key"])
        self.assertTrue(self.jobs.extension_alive())


class FoodBestTest(unittest.TestCase):
    ITEMS = [{"query": "paneer butter masala", "count": 2}, {"query": "butter naan", "count": 1}]

    def dry(self, app, rest, p1, p2):
        return {"status": "dry", "app": app, "items": self.ITEMS, "restaurant": rest, "choices": 3,
                "picked": {0: {"name": "Paneer Butter Masala", "price": p1}, 1: {"name": "Butter Naan", "price": p2}}}

    def test_cheaper_food_total_wins_and_only_it_is_added(self):
        calls = []
        reads = {"swiggy": self.dry("swiggy", "A", 300, 60), "zomato": self.dry("zomato", "B", 280, 70)}   # 660 vs 630
        r = shop.food_best(reads, False, lambda a, o: calls.append(a) or {**o, "status": "added", "added": {}, "final": None}, fees={})
        self.assertEqual(("zomato", ["zomato"], {"swiggy": 660, "zomato": 630}), (r["winner"], calls, r["costs"]))
        t = shop.say_food_best(r)
        self.assertTrue(t.startswith("Food only: Zomato ₹630 (B) vs Swiggy ₹660 (A)."), t)
        self.assertIn("Added from B on Zomato", t)

    def test_dry_adds_nothing_and_one_app_missing(self):
        reads = {"swiggy": self.dry("swiggy", "A", 300, 60),
                 "zomato": {"status": "nomatch", "app": "zomato", "items": self.ITEMS, "found": {}, "restaurants": 0}}
        r = shop.food_best(reads, True, lambda a, o: self.fail("added in a dry run"), fees={})
        self.assertEqual("swiggy", r["winner"])
        self.assertTrue(shop.say_food_best(r).startswith("Only Swiggy had it. [test] would add"))

    def test_known_fees_can_flip_the_winner(self):
        reads = {"swiggy": self.dry("swiggy", "A", 300, 60), "zomato": self.dry("zomato", "B", 280, 70)}   # 660 vs 630
        fees = {"food:swiggy": {"fees": [20, 25, 30]}, "food:zomato": {"fees": [70]}}                    # 685 vs 700
        r = shop.food_best(reads, True, None, fees=fees)
        self.assertEqual(("swiggy", {"swiggy": 685, "zomato": 700}), (r["winner"], r["costs"]))
        self.assertTrue(shop.say_food_best(r).startswith("About, with usual fees: Swiggy ₹685"))

    def test_bill_fees_are_learned(self):
        import tempfile, pathlib
        p = pathlib.Path(tempfile.mkdtemp()) / "fees.json"
        out = {**self.dry("zomato", "B", 280, 70), "status": "added", "final": {"total": 680.5}}   # food 630
        shop.note_food_bill(out, p)
        shop.note_food_bill({**out, "final": {"total": 99999}}, p)   # misread: ignored
        self.assertEqual(50.5, shop.food_fee("zomato", json.loads(p.read_text())))

    def test_neither_has_it(self):
        no = {"status": "nomatch", "items": self.ITEMS, "found": {}, "restaurants": 0}
        r = shop.food_best({"swiggy": {**no, "app": "swiggy"}, "zomato": {**no, "app": "zomato"}}, False, None, fees={})
        self.assertIsNone(r["winner"])
        self.assertIn("Neither Swiggy nor Zomato", shop.say_food_best(r))


if __name__ == "__main__":
    unittest.main()
