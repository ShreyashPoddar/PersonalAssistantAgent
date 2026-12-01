"""Offline tests for hub/zomato.py's screen readers and its tap guard (synthetic nodes, no emulator)."""
import unittest

import zomato


def n(t="", d="", id="", b=(0, 0, 10, 10), click=False):
    return {"t": t, "d": d, "id": id, "b": b, "click": click}


class Cards(unittest.TestCase):
    def test_card_reads_restaurant_dish_and_first_price(self):
        ns = [n(t="Paneer Butter Masala", b=(132, 1498, 508, 1545)), n(t=" · ₹270", b=(508, 1498, 616, 1545)),
              n(d="Double tap to add Disco Biryani to collections", b=(1158, 1450, 1308, 1600)),
              n(t="Veg Momo", b=(132, 2498, 400, 2545)), n(t=" · ₹149 ₹439", b=(400, 2498, 616, 2545)),
              n(d="Double tap to add WOW! Momo to collections", b=(1158, 2450, 1308, 2600))]
        cards = zomato.read_cards(ns)
        self.assertEqual([("Disco Biryani", "Paneer Butter Masala", 270.0), ("WOW! Momo", "Veg Momo", 149.0)],
                         [(c["restaurant"], c["name"], c["price"]) for c in cards])

    def test_card_without_dish_line_is_skipped(self):
        ns = [n(d="Double tap to add X to collections", b=(1158, 450, 1308, 600))]
        self.assertEqual([], zomato.read_cards(ns))
        self.assertEqual([{"restaurant": "X", "name": None, "price": None, "y": 450, "ad": False}], zomato.read_cards(ns, bare=True))


class Menu(unittest.TestCase):
    def test_dish_with_add_and_out_of_stock(self):
        ns = [n(d="Paneer Butter Masala", id="dish_name", b=(36, 728, 525, 795)),
              n(d="₹330", id="dish_final_price", b=(36, 819, 133, 879)),
              n(d="ADD", id="text_view_title", b=(978, 1055, 1175, 1175), click=True),
              n(d="customisable", id="dish_customisation", b=(900, 1181, 1260, 1236)),
              n(d="Buter Naan", id="dish_name", b=(36, 1549, 302, 1620)),
              n(d="₹95", id="dish_final_price", b=(36, 1644, 108, 1704)),
              n(d="Out of stock", id="dish_customisation", b=(900, 1917, 1260, 1968))]
        d = zomato.read_menu_dishes(ns)
        self.assertEqual(("Paneer Butter Masala", 330.0, True, True), (d[0]["name"], d[0]["price"], bool(d[0]["add"]), d[0]["custom"]))
        self.assertEqual(("Buter Naan", 95.0, False), (d[1]["name"], d[1]["price"], bool(d[1]["add"])))


class Bill(unittest.TestCase):
    def test_total_is_the_last_price_and_lines_counted(self):
        ns = [n(d="Paneer Butter Masala", id="title", b=(156, 941, 589, 996)), n(t="Edit", id="button", b=(156, 1008, 268, 1063)),
              n(t="2", id="text_view_title", b=(1128, 941, 1200, 1019)), n(d="₹660", id="right_title", b=(1185, 1031, 1272, 1082)),
              n(d="Total Bill ₹423.51 ₹381.51", id="title", b=(156, 1849, 649, 1904))]
        b = zomato.read_bill(ns)
        self.assertEqual(381.51, b["total"])
        self.assertEqual([{"name": "Paneer Butter Masala", "price": 660.0, "count": 2}], b["lines"])

    def test_no_bill_line(self):
        self.assertIsNone(zomato.read_bill([n(t="Menu")]))


class Guard(unittest.TestCase):
    def setUp(self):
        self.taps = []
        e = zomato.Emulator()
        e.sh = lambda *a, **k: self.taps.append(a) or ""
        self.e = e

    def test_refuses_money_labels(self):
        for t in ("Add Payment Method", "Pay ₹381", "Place Order", "Proceed to pay", "Add Money", "₹10 tip", "Claim this offer"):
            with self.assertRaises(zomato.SafetyError, msg=t):
                self.e.tap(n(t=t, b=(0, 0, 100, 100)))
        self.assertEqual([], self.taps)

    def test_refuses_anything_on_the_payment_screen(self):
        with self.assertRaises(zomato.SafetyError):
            self.e.tap(n(t="Mobikwik"), [n(t="Bill total: ₹381.51")])

    def test_allows_add_item_and_continue(self):
        self.e.tap(n(t="Add item ₹330", b=(660, 2777, 1032, 2847)))
        self.e.tap(n(d="Continue", b=(1019, 2763, 1224, 2825)))
        self.assertEqual(2, len(self.taps))


class DishMatch(unittest.TestCase):
    def test_menu_misspellings_match_but_other_dishes_dont(self):
        self.assertTrue(zomato._rel("Panner butter masala(250ml)", "paneer butter masala"))
        self.assertTrue(zomato._rel("Paneer Biryanni", "paneer biryani"))
        self.assertFalse(zomato._rel("Paneer Tikka Masala", "paneer butter masala"))
        self.assertFalse(zomato._rel("Butter Chicken", "paneer butter masala"))


if __name__ == "__main__":
    unittest.main()
