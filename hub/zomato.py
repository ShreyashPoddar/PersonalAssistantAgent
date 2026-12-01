"""Zomato through the Android emulator on this laptop (its website doesn't take orders, and it blocks automated browsers).

The emulator is started hidden only for a Zomato request (from the `paa-zomato-hl` snapshot) and shut down after a few
idle minutes. The Zomato app inside it is the owner's own login. This module reads the screen with `uiautomator dump`
and taps with `adb input`. It searches, reads dish prices, adds dishes to the cart and reads the cart's bill.

It NEVER goes past the cart. A tap whose label looks like paying, ordering, a tip, a trial or a payment method is
refused (`SafetyError`), and so is any tap on the payment screen. Placing the order stays with the owner.
Nothing here is logged except counts and statuses (no addresses, no dish history).
"""
from __future__ import annotations

import html
import os
import re
import subprocess
import threading
import time
from pathlib import Path

SDK = Path(os.environ.get("ANDROID_SDK_ROOT") or Path.home() / "AppData/Local/Android/Sdk")
ADB = str(SDK / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb"))
EMULATOR = str(SDK / "emulator" / ("emulator.exe" if os.name == "nt" else "emulator"))
AVD = "Pixel_10_Pro_XL"
SNAPSHOT = "paa-zomato-hl"
SERIAL = "emulator-5554"
PKG = "com.application.zomato"
IDLE_SHUTDOWN_S = 10 * 60
MAX_MENUS = 2          # restaurants whose menus are checked for a multi-dish order
MENU_BUDGET_S = 150    # ...within this long (the phone waits at most 5 minutes in all)

# labels never to tap (anything about money leaving, or extras the owner didn't ask for)
NEVER = re.compile(r"(?i)\b(pay|paying|payment|place order|proceed|checkout|add money|add payment|upi|card|wallet|"
                   r"tip|claim|trial|subscribe|gold|schedule|apply|coupon|cancel order)\b")
# below these, cards are other dishes or closed restaurants
END = re.compile(r"(?i)^no more restaurants serving|^restaurants serving dishes similar|^restaurants not delivering")
CLOSED = re.compile(r"(?i)no delivery partners nearby|not delivering currently|currently closed|opens (at|tomorrow)|not accepting orders")
PAY_SCREEN = re.compile(r"(?i)^bill total: ₹|pay by any upi app|add credit or debit cards")


class SafetyError(RuntimeError):
    pass


def _num(s: str) -> float | None:
    m = re.findall(r"₹\s?([\d,]+(?:\.\d+)?)", s or "")
    return float(m[-1].replace(",", "")) if m else None


def _first(s: str) -> float | None:
    m = re.search(r"₹\s?([\d,]+(?:\.\d+)?)", s or "")
    return float(m.group(1).replace(",", "")) if m else None


def _bounds(b: str) -> tuple[int, int, int, int]:
    x1, y1, x2, y2 = map(int, re.findall(r"-?\d+", b)[:4])
    return x1, y1, x2, y2


def parse_nodes(xml: str) -> list[dict]:
    out = []
    for m in re.finditer(r"<node [^>]*?/?>", xml):
        n = m.group(0)
        g = lambda k: html.unescape((re.search(r"\b" + k + r'="([^"]*)"', n) or [None, ""])[1])
        try:
            b = _bounds(g("bounds"))
        except ValueError:
            continue
        out.append({"t": g("text"), "d": g("content-desc"), "id": g("resource-id").split("/")[-1], "b": b,
                    "click": g("clickable") == "true"})
    return out


def label(n: dict) -> str:
    return (n["t"] or n["d"] or "").strip()


# ── reading Zomato's screens (pure functions: tested without an emulator) ──────────────────────────────────────────

def read_cards(nodes: list[dict], bare: bool = False) -> list[dict]:
    """Restaurant cards in search results. Each card has a heart "Double tap to add <restaurant> to collections" at
    its top right, and on the same band its featured dish "<dish>" + " · ₹<price>". bare: also cards that show no
    dish (only the restaurant: the dish is on its menu), as {name: None, price: None, y: the heart's top}."""
    hearts = [(m.group(1), n["b"]) for n in nodes for m in [re.match(r"Double tap to add (.+) to collections$", n["d"])] if m]
    cards = []
    for rest, (_, y1, _, y2) in hearts:
        band = [n for n in nodes if n["b"][1] >= y1 - 80 and n["b"][3] <= y2 + 80 and n["t"]]
        price = next((n for n in band if re.match(r"^\s*·\s*₹[\d,]+", n["t"])), None)
        if not price:
            if bare:
                cards.append({"restaurant": rest, "name": None, "price": None, "y": y1, "ad": False})
            continue
        dish = next((n for n in band if n is not price and abs(n["b"][1] - price["b"][1]) < 20 and n["b"][2] <= price["b"][0] + 5), None)
        if dish:
            cards.append({"restaurant": rest, "name": dish["t"].strip(), "price": _first(price["t"]), "y": dish["b"][1],
                          "ad": any(n["t"] == "Ad" and abs(n["b"][1] - price["b"][1]) < 20 for n in band)})
    return cards


def read_menu_dishes(nodes: list[dict]) -> list[dict]:
    """Dishes on a restaurant's menu: dish_name, dish_final_price and the ADD/stepper next to it."""
    names = [n for n in nodes if n["id"] == "dish_name"]
    out = []
    for nm in names:
        price = next((p for p in nodes if p["id"] == "dish_final_price" and 0 <= p["b"][1] - nm["b"][1] < 200), None)
        add = next((a for a in nodes if a["id"] == "text_view_title" and a["d"] == "ADD" and 0 < a["b"][1] - nm["b"][1] < 700
                    and a["b"][0] > 700), None)
        qty = next((a for a in nodes if a["id"] == "text_view_title" and re.fullmatch(r"\d+", label(a)) and 0 < a["b"][1] - nm["b"][1] < 700
                    and a["b"][0] > 700), None)
        if price:
            out.append({"name": label(nm), "price": _num(label(price)), "add": add, "qty": int(label(qty)) if qty else 0,
                        "custom": any(c["id"] == "dish_customisation" and 0 < c["b"][1] - nm["b"][1] < 800 for c in nodes)})
    return out


def read_cart_lines(nodes: list[dict]) -> list[dict]:
    """Cart item lines: the dish ('title', in content-desc) with an "Edit" button under it, its count in the
    stepper on the same row and the line's price ('right_title') below."""
    out = []
    for n in nodes:
        if n["id"] == "title" and n["d"] and not n["t"] and any(label(m).startswith("Edit") and 0 < m["b"][1] - n["b"][1] < 220 for m in nodes):
            p = next((q for q in nodes if q["id"] == "right_title" and 0 < q["b"][1] - n["b"][1] < 150 and _num(label(q))), None)
            cnt = next((q for q in nodes if q["id"] == "text_view_title" and re.fullmatch(r"\d+", label(q)) and abs(q["b"][1] - n["b"][1]) < 40), None)
            if p:
                out.append({"name": n["d"], "price": _num(label(p)), "count": int(label(cnt)) if cnt else 1})
    return out


def read_bill(nodes: list[dict]) -> dict | None:
    """The cart's "Total Bill ₹423.51 ₹381.51" line: struck-through price first, the last ₹ is what's paid."""
    tot = next((n for n in nodes if label(n).startswith("Total Bill")), None)
    if not tot or _num(label(tot)) is None:
        return None
    lines = read_cart_lines(nodes)
    return {"total": _num(label(tot)), "items": sum(ln["price"] for ln in lines), "lines": lines}


def required_choices(nodes: list[dict]) -> list[dict]:
    """In a dish's customisation sheet: for each "Required • Select any 1 option" group, its cheapest option (an
    option without a price is the base one = cheapest). Optional groups (add-ons, extras) are left alone."""
    heads = sorted((n for n in nodes if re.match(r"(?i)^(required|select up to|optional)", label(n))), key=lambda n: n["b"][1])
    out = []
    for k, h in enumerate(heads):
        if not label(h).lower().startswith("required"):
            continue
        end = heads[k + 1]["b"][1] - 80 if k + 1 < len(heads) else 2700
        opts = [n for n in nodes if n["t"] and h["b"][3] < n["b"][1] < end and 100 < n["b"][0] < 400
                and not re.match(r"(?i)^out of stock", n["t"]) and not n["t"].startswith("₹")]
        opts = [o for o in opts if not any(re.match(r"(?i)^out of stock", label(x)) and 0 < x["b"][1] - o["b"][1] < 100 for x in nodes)]
        price = lambda o: next((_num(label(p)) for p in nodes if label(p).startswith("₹") and abs(p["b"][1] - o["b"][1]) < 30 and p["b"][0] > 900), 0) or 0
        if opts:
            out.append(min(opts, key=price))
    return out


def on_pay_screen(nodes: list[dict]) -> bool:
    return any(PAY_SCREEN.search(label(n)) for n in nodes)


# ── the emulator ──────────────────────────────────────────────────────────────────────────────────────────────────

class Emulator:
    def __init__(self):
        self.lock = threading.RLock()
        self.proc = None
        self.last_used = 0.0
        self._timer = None

    def adb(self, *a, timeout=40) -> str:
        r = subprocess.run([ADB, "-s", SERIAL, *a], capture_output=True, timeout=timeout)
        return r.stdout.decode("utf-8", "replace")

    def sh(self, *a, timeout=40) -> str:
        return self.adb("shell", *a, timeout=timeout)

    def online(self) -> bool:
        try:
            return self.sh("getprop", "sys.boot_completed", timeout=10).strip() == "1"
        except (subprocess.TimeoutExpired, OSError):
            return False

    def start(self, wait_s=240) -> bool:
        with self.lock:
            self.last_used = time.time()
            if self.online():
                return True
            if not Path(EMULATOR).exists():
                return False
            flags = subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0
            self.proc = subprocess.Popen([EMULATOR, "-avd", AVD, "-snapshot", SNAPSHOT, "-no-snapshot-save", "-no-window",
                                          "-no-audio", "-no-boot-anim"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                         creationflags=flags)
            end = time.time() + wait_s
            while time.time() < end:
                if self.online():
                    self._arm_shutdown()
                    return True
                time.sleep(3)
            return False

    def _arm_shutdown(self):
        if self._timer:
            self._timer.cancel()
        self._timer = threading.Timer(IDLE_SHUTDOWN_S, self._idle_check)
        self._timer.daemon = True
        self._timer.start()

    def _idle_check(self):
        with self.lock:
            if time.time() - self.last_used >= IDLE_SHUTDOWN_S - 5:
                self.stop()
            else:
                self._arm_shutdown()

    def stop(self):
        try:
            self.adb("emu", "kill", timeout=20)
        except (subprocess.TimeoutExpired, OSError):
            pass
        if self.proc:
            try:
                self.proc.wait(20)
            except subprocess.TimeoutExpired:
                self.proc.kill()
            self.proc = None

    def nodes(self) -> list[dict]:
        self.last_used = time.time()
        self.sh("uiautomator", "dump", "/sdcard/paa-ui.xml", timeout=60)
        return parse_nodes(self.adb("exec-out", "cat", "/sdcard/paa-ui.xml"))

    def tap(self, n: dict, nodes: list[dict] | None = None):
        """Tap a node — refused when its label (or the screen) is about paying/ordering."""
        if NEVER.search(label(n)) or (nodes is not None and on_pay_screen(nodes)):
            raise SafetyError(f"refused tap: {label(n)[:40]!r}")
        x1, y1, x2, y2 = n["b"]
        self.sh("input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
        self.last_used = time.time()

    def key(self, code: int):
        self.sh("input", "keyevent", str(code))

    def text(self, s: str):
        s = re.sub(r"[^\w .,&'-]", "", s)[:60].replace(" ", "%s")
        self.sh("input", "text", s)

    def swipe_up(self, px=1000):
        self.sh("input", "swipe", "700", str(600 + px), "700", "600", "1200")


# ── the flows ─────────────────────────────────────────────────────────────────────────────────────────────────────

def _home_box(ns):   # the home feed's search bar (its search page has a different one)
    return next((n for n in ns if n["d"] == "Double tap to open search page" and n["id"] == "search_edit_text"), None)


def _on_search(ns):
    return any(n["d"].startswith("Type to search") for n in ns)


def _find(nodes, pat, field=None):
    for n in nodes:
        vals = [n[field]] if field else [n["t"], n["d"]]
        if any(v and re.search(pat, v) for v in vals):
            return n
    return None


class Zomato:
    def __init__(self, emu: Emulator | None = None):
        self.emu = emu or Emulator()
        self.lock = threading.Lock()

    # home screen in delivery mode on a saved address
    def home(self, fresh: bool = False) -> str | None:
        e = self.emu
        if not e.start():
            return "the emulator didn't start"
        if not fresh:   # already in Zomato: back out to the home feed (much faster than restarting the app)
            for _ in range(4):
                ns = e.nodes()
                if on_pay_screen(ns):
                    e.key(4)
                    time.sleep(1.5)
                    continue
                if _home_box(ns) and not _on_search(ns):
                    return None
                if PKG not in e.sh("dumpsys", "activity", "activities").split("topResumedActivity")[-1][:200]:
                    break
                e.key(4)
                time.sleep(1.5)
        e.sh("am", "force-stop", PKG)
        e.sh("monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1")
        for _ in range(12):
            time.sleep(2.5)
            ns = e.nodes()
            if any(n["id"] == "popup_title" for n in ns):   # promos ("Gold icon?", trials): say no / back out
                no = next((n for n in ns if n["id"] == "negative_button"), None)
                e.tap(no) if no and re.match(r"(?i)^(no|not now|skip|later|cancel|close)", label(no)) else e.key(4)
                continue
            if _find(ns, r"^Select a saved address$"):
                row = next((n for n in ns if n["id"] == "tv_title" and n["t"] not in ("Search location manually", "")), None)
                if not row:
                    return "Zomato has no saved address"
                e.tap(row)
                continue
            if _home_box(ns):
                return None
            if _find(ns, r"(?i)log ?in|sign ?in|continue with phone"):
                return "Zomato isn't logged in on the laptop"
            if _find(ns, r"^Delivery$"):
                e.tap(_find(ns, r"^Delivery$"))
                continue
            # a tooltip/overlay ("You can now place orders in advance") hides the home screen: back out of it,
            # and bring Zomato back if that left the app
            if PKG not in e.sh("dumpsys", "activity", "activities").split("topResumedActivity")[-1][:200]:
                e.sh("monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1")
            else:
                e.key(4)
        return "Zomato's home screen didn't load"

    def search(self, query: str, pages: int = 4) -> list[dict]:
        e = self.emu
        ns = e.nodes()
        box = _home_box(ns)
        if not box:
            return []
        for _ in range(4):   # open the search page (the first tap can land while the feed is still settling)
            e.tap(box)
            time.sleep(2.5)
            if _on_search(e.nodes()):
                break
        else:
            return []
        # The field reports only its hint (never the typed text), so: focus it, clear it, type, Enter, and check that
        # result cards appeared; once more if not (the page can open before the field takes input).
        for _ in range(2):
            ns = e.nodes()
            field = next((n for n in ns if n["id"] == "edittext" and n["t"].startswith("Type to search")), None)
            if field:
                e.tap(field)
                time.sleep(1)
            clear = next((n for n in ns if n["id"] == "iconCross"), None)
            if clear:
                e.tap(clear)
                time.sleep(1)
            e.text(query)
            time.sleep(1.5)
            e.key(66)
            time.sleep(4)
            ns = e.nodes()
            if _on_search(ns) and (read_cards(ns) or _find(ns, r"^ALL RESTAURANTS$")):
                break
        seen: dict[str, dict] = {}
        for _ in range(pages):
            ns = e.nodes()
            stop = next((n["b"][1] for n in ns if END.search(label(n))), None)
            for c in read_cards(ns, bare=True):
                if stop is None or c["y"] < stop:
                    seen.setdefault(c["restaurant"], c)
            if stop is not None:
                break
            e.swipe_up(900)
            time.sleep(1.5)
        return list(seen.values())

    def open_restaurant(self, query: str, restaurant: str) -> bool:
        """From search results for [query], open [restaurant]'s card (scrolling down to find it)."""
        e = self.emu
        for _ in range(8):
            ns = e.nodes()
            for c in read_cards(ns, bare=True):
                if c["restaurant"] == restaurant and c["y"] < 2300:   # lower down, its picture is off screen: scroll first
                    y = c["y"] + (200 if c["name"] else 250)   # the picture: below the dish line, or below the heart
                    e.tap({"t": c["name"] or restaurant, "d": "", "b": (100, y, 800, y + 200)}, ns)
                    time.sleep(4)
                    return any(n["id"] == "toolbar_arrow_back" for n in e.nodes())
            e.swipe_up(900)
            time.sleep(1.5)
        return False

    def _menu_search(self, dish: str) -> list[dict]:
        """The menu's own search ("Search in <restaurant>"); returns only the results layer's nodes (the menu
        underneath is in the same dump, after the "Double tap on the card to add" marker)."""
        e = self.emu
        ns = e.nodes()
        icon = next((n for n in ns if n["id"] == "leftIcon" and n["b"][1] < 400), None)
        if not icon:
            return []
        e.tap(icon, ns)
        time.sleep(2)
        field = next((n for n in e.nodes() if n["id"] == "edittext" and n["t"].startswith("Search in")), None)
        if not field:
            return []
        e.tap(field)
        time.sleep(1)
        e.text(dish)
        time.sleep(3.5)
        ns = e.nodes()
        cut = next((k for k, n in enumerate(ns) if n["id"] == "tap_to_add_message"), len(ns))
        return ns[:cut]

    def add_dish(self, dish: str, count: int = 1) -> dict:
        """On a restaurant menu: find the dish (the menu opens on "Best in <query>"; else the menu's search), ADD it,
        set the count in the customisation sheet (defaults for the rest) and press "Add item"."""
        e = self.emu
        ns = e.nodes()
        if on_pay_screen(ns):
            raise SafetyError("on the payment screen")
        pick = lambda nodes: next((d for d in read_menu_dishes(nodes) if d["name"].lower() == dish.lower()), None)
        row = pick(ns)
        if not (row and (row["add"] or row["qty"])):
            ns = self._menu_search(dish)
            row = pick(ns)
        if not row:
            return {"status": "error", "reason": f"couldn't find {dish} on the menu"}
        if row["qty"] >= count:
            return {"status": "already", "name": row["name"], "price": row["price"]}
        if not row["add"]:
            return {"status": "error", "reason": f"{dish} is out of stock or already in the cart"}
        e.tap(row["add"], ns)
        time.sleep(2.5)
        ns = e.nodes()
        if _find(ns, r"(?i)replace cart|items already in cart|start a new cart|reset cart|from another restaurant"):
            e.key(4)
            return {"status": "error", "reason": "the Zomato cart has dishes from another restaurant — I didn't replace them"}
        btn = _find(ns, r"^Add item(?!s)")
        if btn:   # the sheet: required choices first (cheapest option of each), then the count, then "Add item"
            for opt in required_choices(ns):
                e.tap(opt)
                time.sleep(1)
            ns = e.nodes()
            btn = _find(ns, r"^Add item(?!s)") or btn
            plus = next((n for n in ns if n["click"] and n["t"] == "" and abs(n["b"][1] - btn["b"][1]) < 80 and n["b"][2] < btn["b"][0]), None)
            for _ in range(count - 1):
                if plus:
                    e.tap(plus)
                    time.sleep(1)
            e.tap(_find(e.nodes(), r"^Add item(?!s)") or btn)
            closed = False
            for _ in range(3):   # the sheet takes a moment to close
                time.sleep(2)
                if not _find(e.nodes(), r"^Add item(?!s)"):
                    closed = True
                    break
            if not closed:   # still open: a required choice the defaults don't cover
                e.key(4)
                return {"status": "error", "reason": f"{dish} needs a choice (size/type) — pick it in the app"}
        else:   # plain dish: the row now has a stepper; + for the rest
            for _ in range(count - 1):
                ns = e.nodes()
                r = pick(ns)
                plus = next((n for n in ns if n["id"] == "button_add" and r and r["qty"] and n["b"][0] > 1100
                             and abs(n["b"][1] - (r["add"] or n)["b"][1]) < 300), None) if r else None
                if not plus:
                    break
                e.tap(plus, ns)
                time.sleep(2)
        return {"status": "added", "name": dish, "price": row["price"]}

    def read_cart(self) -> dict | None:
        """Open the cart from the menu's bottom bar ("N items added · Continue"), read the bill, come back."""
        e = self.emu
        ns = e.nodes()
        cont = next((n for n in ns if n["d"] == "Continue" and n["id"] == "right_title"), None)
        if not cont:
            return None
        e.tap(cont, ns)
        time.sleep(4)
        bill, lines = None, {}
        for _ in range(4):
            ns = e.nodes()
            if on_pay_screen(ns):   # never stay on the payment screen
                e.key(4)
                time.sleep(2)
                continue
            close = next((n for n in ns if n["id"] == "closeButton"), None)
            if close:   # an upsell sheet ("add items worth ₹X to unlock…"): close it, add nothing
                e.tap(close)
                time.sleep(2)
                continue
            for ln in read_cart_lines(ns):   # the item lines are at the top, the bill further down
                lines.setdefault(ln["name"], ln)
            bill = read_bill(ns)
            if bill:
                break
            e.swipe_up(1200)
            time.sleep(1.5)
        e.key(4)
        if bill:
            bill["lines"] = list(lines.values())
            bill["items"] = sum(ln["price"] for ln in bill["lines"])
        return bill


def _rel(name: str, query: str) -> bool:
    try:
        from shop import relevant_dish
    except ImportError:
        from hub.shop import relevant_dish
    return relevant_dish(name, query)


def food(items: list[dict], dry: bool = False, z: Zomato | None = None) -> dict:
    """Same result shape as shop.food (so shop.say_food words it): read every dish, keep restaurants whose featured
    dish matches all of them (or the one the owner named), pick the lowest total, add each dish there."""
    z = z or ZOMATO
    with z.lock:
        err = z.home(fresh=True)
        if err:
            return {"status": "error", "app": "zomato", "items": items, "picked": {}, "choices": 0,
                    "added": {0: {"status": "error", "reason": err}}}
        # 1) the first dish: every open restaurant's card for it (cheapest first)
        it0 = items[0]
        cands = {}
        bare = []   # restaurants whose card shows no dish: the dish may be on their menu
        for c in z.search(it0["query"] + (" " + it0["restaurant"] if it0.get("restaurant") else "")):
            if it0.get("restaurant") and it0["restaurant"].lower() not in c["restaurant"].lower():
                continue
            if not c["name"]:
                if c["restaurant"] not in bare:
                    bare.append(c["restaurant"])
                continue
            if not _rel(c["name"], it0["query"]) or not c["price"]:
                continue
            if c["restaurant"] not in cands or c["price"] < cands[c["restaurant"]]["price"]:
                cands[c["restaurant"]] = {"name": c["name"], "price": c["price"], "restaurant": c["restaurant"]}
        by_rest: dict[str, dict] = {r: {0: o} for r, o in cands.items()}
        # 2) a card shows one dish, so for more dishes open the cheapest few restaurants and look the rest up in
        #    their menus (reading only); with too few cards, also open restaurants whose card showed no dish
        look = sorted(cands, key=lambda r: cands[r]["price"])[:MAX_MENUS] if len(items) > 1 else []
        look += [r for r in bare if r not in cands][:max(0, MAX_MENUS - len(cands))]
        if look:
            started = time.time()
            for rest in look:
                if time.time() - started > MENU_BUDGET_S:
                    break
                z.home()
                z.search(it0["query"] + (" " + it0["restaurant"] if it0.get("restaurant") else ""), pages=0)
                if not z.open_restaurant(it0["query"], rest):
                    continue
                by_rest.setdefault(rest, {})
                for i, it in enumerate(items):
                    if i in by_rest[rest]:
                        continue
                    hits = [d for d in read_menu_dishes(z._menu_search(it["query"])) if d["add"] and d["price"] and _rel(d["name"], it["query"])]
                    if hits:
                        h = min(hits, key=lambda d: d["price"])
                        by_rest[rest][i] = {"name": h["name"], "price": h["price"], "restaurant": rest}
                    z.emu.key(4)   # close the menu search
                    time.sleep(1.5)
        full = {k: v for k, v in by_rest.items() if len(v) == len(items)}
        if not full:
            return {"status": "nomatch", "app": "zomato", "items": items, "found": {}, "restaurants": len(by_rest)}
        rest = min(full, key=lambda k: sum(o["price"] * items[i].get("count", 1) for i, o in full[k].items()))
        picked = full[rest]
        if dry:
            return {"status": "dry", "app": "zomato", "items": items, "restaurant": rest, "picked": picked, "choices": len(full)}
        # restaurants (home kitchens most) drop in and out of the list: if the cheapest can't be opened or isn't
        # delivering now, add at the next cheapest that has everything
        order = sorted(full, key=lambda k: sum(o["price"] * items[i].get("count", 1) for i, o in full[k].items()))
        out = None
        for rest in order[:3]:
            out = _add_locked(z, items, rest, full[rest], len(full))
            if out["status"] == "added" or out.get("added", {}).get(0, {}).get("why") not in ("gone", "closed"):
                break
        return out


def add_picked(items: list[dict], rest: str, picked: dict, choices: int = 1, z: Zomato | None = None) -> dict:
    """Add dishes a dry food() run already chose (no second comparison): picked {i: {name, price}} at restaurant rest."""
    z = z or ZOMATO
    with z.lock:
        err = z.home(fresh=True)
        if err:
            return {"status": "error", "app": "zomato", "items": items, "restaurant": rest, "picked": picked,
                    "choices": choices, "added": {0: {"status": "error", "reason": err}}}
        return _add_locked(z, items, rest, picked, choices)


def _add_locked(z: Zomato, items: list[dict], rest: str, picked: dict, choices: int) -> dict:
    """Open rest's menu and add each picked dish with its count, then read the bill. Caller holds z.lock."""
    added = {}
    z.home()
    z.search(items[0]["query"], pages=0)
    opened = z.open_restaurant(items[0]["query"], rest)
    if not opened:   # the dish search lists restaurants a little differently each time: search the restaurant itself
        z.home()
        z.search(rest, pages=0)
        opened = z.open_restaurant(rest, rest)
    if not opened:
        return {"status": "error", "app": "zomato", "items": items, "restaurant": rest, "picked": picked,
                "choices": choices, "added": {0: {"status": "error", "reason": f"couldn't open {rest}", "why": "gone"}}}
    shut = _find(z.emu.nodes(), CLOSED)
    if shut:   # the restaurant can't deliver right now
        return {"status": "error", "app": "zomato", "items": items, "restaurant": rest, "picked": picked,
                "choices": choices, "added": {0: {"status": "error", "reason": f"{rest} isn't delivering right now ({label(shut)[:60]})", "why": "closed"}}}
    for i, o in picked.items():
        try:
            added[i] = z.add_dish(o["name"], items[i].get("count", 1))
        except SafetyError as ex:
            added[i] = {"status": "error", "reason": str(ex)}
            break
    n_ok = sum(r.get("status") in ("added", "already") for r in added.values())
    final = None
    if n_ok:
        try:
            final = z.read_cart()
        except SafetyError:
            final = None
    return {"status": "added" if n_ok else "error", "app": "zomato", "items": items, "restaurant": rest,
            "picked": picked, "added": added, "choices": choices, "final": final}


def prewarm() -> None:
    """Start booting the emulator in the background (a Zomato / food request was just understood; the /shop call
    follows a few seconds later). No-op when it's already up; the idle timer shuts it down if nothing comes."""
    if not ZOMATO.emu.online():
        threading.Thread(target=ZOMATO.emu.start, daemon=True, name="zomato-prewarm").start()


ZOMATO = Zomato()
