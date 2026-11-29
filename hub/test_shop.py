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

    def test_cheapest_per_gram(self):
        best, n = shop.pick(self.OFFERS, shop.Wants("red chilli powder"))
        self.assertEqual(("d", 4), (best["key"], n))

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


if __name__ == "__main__":
    unittest.main()
