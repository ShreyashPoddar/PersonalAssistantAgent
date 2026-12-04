"""Shopping through the owner's own Chrome (PAA extension) — the hub side.

Phone → hub POST /shop {app, query, size, brand}  →  job queue  →  extension (GET /ext/next on 127.0.0.1 only)
extension reads the search results in a background tab → POST /ext/offers → hub picks the cheapest per 100 g/ml that
keeps the owner's pack size and brand (never relaxed) → extension adds it to the account's cart → POST /ext/result.
The owner opens the app on the phone and pays. Nothing here pays, and the extension never touches checkout.

Product names/prices are shop data (not chat data); logs still carry only ids and counts.
"""
from __future__ import annotations

import json
import re
import sys
import threading
import time
import uuid
from dataclasses import dataclass
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

APPS = {   # app name the phone sends → (label, search URL with {q})
    "zepto": ("Zepto", "https://www.zepto.com/search?query={q}"),
    "blinkit": ("Blinkit", "https://blinkit.com/s/?q={q}"),
    "instamart": ("Swiggy Instamart", "https://www.swiggy.com/instamart/search?custom_back=true&query={q}"),
    "minutes": ("Flipkart Minutes", "https://www.flipkart.com/search?q={q}&marketplace=HYPERLOCAL"),
    "swiggy": ("Swiggy", "https://www.swiggy.com/search?query={q}"),   # food: one restaurant per cart
    "zomato": ("Zomato", ""),   # food, in the laptop's emulator (hub/zomato.py), not the extension
}
FOOD = {"swiggy", "zomato"}
GROCERY = [a for a in APPS if a not in FOOD]   # "all apps" compares grocery shops only

# ── quantities and the pick ──────────────────────────────────────────────────────────────────────────────────────
_UNIT_RE = "kilograms|kilogram|kilos|kg|kgs|kilo|g|gm|gms|gram|grams|gr|ml|l|ltr|ltrs|litre|litres|liter|liters|pc|pcs|piece|pieces"
_ONE = re.compile(r"(\d+(?:\.\d+)?)\s*(" + _UNIT_RE + r")\b")
# "2 x 500 gms" / "2 x 1 litre": every unit spelling _ONE knows, or the multiplier is lost
_TIMES = re.compile(r"(\d+)\s*[x×]\s*(\d+(?:\.\d+)?)\s*(" + _UNIT_RE + r")\b")
_UNITS = {"kilograms": (1000, "g"), "kilogram": (1000, "g"), "kilos": (1000, "g"), "kg": (1000, "g"), "kgs": (1000, "g"), "kilo": (1000, "g"), "g": (1, "g"), "gm": (1, "g"), "gms": (1, "g"),
          "gram": (1, "g"), "grams": (1, "g"), "gr": (1, "g"), "ml": (1, "ml"), "l": (1000, "ml"), "ltr": (1000, "ml"),
          "ltrs": (1000, "ml"), "litre": (1000, "ml"), "litres": (1000, "ml"), "liter": (1000, "ml"), "liters": (1000, "ml"), "pc": (1, "pc"), "pcs": (1, "pc"),
          "piece": (1, "pc"), "pieces": (1, "pc")}


def qty(text: str) -> tuple[float, str] | None:
    """'1 pack (100 g)' → (100, 'g'); '2 x 200 g' → (400, 'g'); '1 pc (5 kg)' → (5000, 'g'); '1 L' → (1000, 'ml')."""
    s = (text or "").lower()
    m = _TIMES.search(s)
    if m:
        f, u = _UNITS[m.group(3)]
        return int(m.group(1)) * float(m.group(2)) * f, u
    m = next((_ONE.search(b) for b in re.findall(r"\(([^)]*)\)", s) if _ONE.search(b)), None) or _ONE.search(s)
    if not m:
        return None
    f, u = _UNITS[m.group(2)]
    return float(m.group(1)) * f, u


_SOFT = {"red", "fresh", "pure", "premium", "best", "good", "cheap", "cheapest", "the", "and", "a", "an", "of", "some",
         "pack", "packet", "packets", "organic", "natural", "original"}
_SPELL = {"chili": "chilli", "chillies": "chilli", "chilies": "chilli", "chillis": "chilli", "tomatoes": "tomato",
          "potatoes": "potato", "dahi": "curd",
          # menu spellings of dishes
          "panner": "paneer", "paner": "paneer", "panir": "paneer", "biriyani": "biryani", "briyani": "biryani",
          "biriani": "biryani", "buter": "butter", "makhni": "makhani", "masaala": "masala", "naans": "naan",
          "dosai": "dosa", "dhosa": "dosa", "chiken": "chicken", "chikken": "chicken"}


def _words(s: str) -> list[str]:
    out = []
    for w in re.split(r"[^a-z0-9]+", (s or "").lower()):
        if not w:
            continue
        w = _SPELL.get(w) or (w[:-1] if len(w) > 3 and w.endswith("s") and not w.endswith("ss") else w)
        out.append(w)
    return out


# Words that make it a different product ("idli chilli powder" is a podi, not chilli powder) unless the owner said them
_OTHER_PRODUCT = {"idli", "idly", "dosa", "sambar", "rasam", "chutney", "biryani", "chaat", "pav", "bhaji", "chole", "garam",
                  "curry", "kitchen", "mix", "seasoning", "flake", "sauce", "chip", "noodle", "peri", "pickle", "achar",
                  "papad", "namkeen", "bhujia", "candy", "toffee", "biscuit", "cookie", "cake", "flavour", "flavoured",
                  "flavor", "essence", "instant", "ready", "combo", "gift", "masala", "paneer", "egg", "tikka", "tandoori",
                  "fry", "pizza", "pasta", "maggi", "kashmiri"}


# How people end a price question — not part of the product ("kabuli chana for wherever you find cheapest")
_FILLER = re.compile(r"\s*\b(?:for |at |from )?(?:wherever|where ever|where|whichever app|which ever app|whichever shop)\b.*$"
                     r"|\s*\b(?:at|for|in) (?:the )?(?:lowest|cheapest|best|lower|least) (?:price|rate|cost)\b.*$"
                     r"|\s*\b(?:that is|which is|that's|thats)? ?(?:the )?cheapest\b.*$"
                     r"|\s*\b(?:jahan|jaha|jidhar|kahin bhi|kahi bhi) .*$|\s*\b(?:please|pls|plz)$", re.I)


def clean_query(q: str) -> str:
    """Drop trailing "wherever it's cheapest / at the lowest price / jahan sasta ho" talk from a product query."""
    out = _FILLER.sub("", q or "").strip(" ,.")
    return out if re.search(r"[a-z]", out) else (q or "").strip()


def _near(a: str, b: str) -> bool:
    """One letter added, dropped or changed (menus misspell: "Panner", "Biryanni"); words of 5+ letters only."""
    if a == b:
        return True
    if min(len(a), len(b)) < 5 or abs(len(a) - len(b)) > 1:
        return False
    if len(a) == len(b):
        return sum(x != y for x, y in zip(a, b)) == 1
    s, l = sorted((a, b), key=len)
    return any(l[:i] + l[i + 1:] == s for i in range(len(l)))


def relevant_dish(name: str, query: str) -> bool:
    """relevant() for restaurant dishes: each wanted word may be misspelt by one letter on the menu."""
    have = _words(name)
    fixed = " ".join(next((h for h in have if _near(h, w)), w) for w in _words(query))
    return relevant(" ".join(have), fixed)


def relevant(name: str, query: str) -> bool:
    have = set(_words(name))
    q = _words(query)
    need = [w for w in q if w not in _SOFT and len(w) >= 2 and not w.isdigit()]
    if not need or not all(w in have for w in need):
        return False
    return not ((have & _OTHER_PRODUCT) - set(q))


@dataclass
class Wants:
    query: str
    size: tuple[float, str] | None = None
    brand: str | None = None
    restaurant: str | None = None   # food: only dishes from a restaurant whose name has these words


# ── known brands only (owner 2026-11-30: "don't add local brand items") ─────────────────────────────────────────
_BRANDS_FILE = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "assets" / "brands.json"
_BRANDS_EXTRA = Path.home() / ".paa-hub" / "brands_extra.json"
_brand_cache: dict = {}


def brand_lists() -> tuple[list, list]:
    """(known brands, fresh produce) — the repo's list plus brands the owner allowed on this laptop."""
    key = tuple(p.stat().st_mtime if p.exists() else 0 for p in (_BRANDS_FILE, _BRANDS_EXTRA))
    if _brand_cache.get("key") != key:
        d = json.loads(_BRANDS_FILE.read_text(encoding="utf-8")) if _BRANDS_FILE.exists() else {}
        extra = json.loads(_BRANDS_EXTRA.read_text(encoding="utf-8")) if _BRANDS_EXTRA.exists() else []
        brands = sorted({" ".join(_words(b)) for b in d.get("brands", []) + list(extra) if _words(b)}, key=len, reverse=True)
        produce = [" ".join(_words(p)) for p in d.get("produce", []) if _words(p)]
        _brand_cache.update(key=key, brands=brands, produce=produce)
    return _brand_cache["brands"], _brand_cache["produce"]


def is_produce(query: str) -> bool:
    q = " ".join(_words(query))
    return any(re.search(rf"\b{re.escape(p)}\b", q) for p in brand_lists()[1])


def known_brand(name: str) -> str | None:
    """The well-known brand a product name starts with (within its first 4 words), or None (local / store brand)."""
    words = _words(name)
    head = " ".join(words[:6])
    for b in brand_lists()[0]:
        bw = b.split()
        for i in range(0, min(4, len(words))):
            if words[i:i + len(bw)] == bw:
                return b
        if head.startswith(b + " "):
            return b
    return None


def fits(o: dict, w: Wants) -> bool:
    if o.get("closed"):
        return False
    if w.restaurant and not all(x in _words(o.get("restaurant", "")) for x in _words(w.restaurant)):
        return False
    if not (relevant_dish if o.get("restaurant") else relevant)(o.get("name", ""), w.query):   # menus misspell dishes
        return False
    # groceries: only well-known brands, unless the owner named one or it's fresh produce; food dishes are exempt
    if not w.brand and not o.get("restaurant") and not is_produce(w.query) and not known_brand(o.get("name", "")):
        return False
    if w.brand and " ".join(_words(w.brand)) not in " ".join(_words(o["name"])):
        return False
    if w.size:
        q = o.get("qty")
        if not q or q[1] != w.size[1] or abs(q[0] - w.size[0]) > w.size[0] * 0.02:
            return False
    return True


def unit_price(o: dict) -> float | None:
    q = o.get("qty")
    if not q or q[0] <= 0:
        return None
    return o["price"] / q[0] if q[1] == "pc" else o["price"] * 100 / q[0]


def pick(offers: list[dict], w: Wants) -> tuple[dict | None, int]:
    """Cheapest per 100 g / 100 ml / pc among offers that fit (ties → lower price). Returns (best, how many fit)."""
    ok = [o for o in offers if fits(o, w) and unit_price(o) is not None]
    if not ok:
        return None, 0
    unit = w.size[1] if w.size else max({o["qty"][1] for o in ok}, key=lambda u: sum(o["qty"][1] == u for o in ok))
    same = [o for o in ok if o["qty"][1] == unit]
    return min(same, key=lambda o: (unit_price(o), o["price"])), len(ok)


def normalize(raw: list[dict]) -> list[dict]:
    """Offers from the extension: {key, name, price, qtyText, options} → with parsed qty (bad rows dropped)."""
    out = []
    for r in raw[:400]:
        try:
            price = float(r["price"])
        except (KeyError, TypeError, ValueError):
            continue
        name = str(r.get("name") or "")[:200]
        if not name or price <= 0:
            continue
        out.append({"key": str(r.get("key") or "")[:200], "name": name, "price": price,
                    "qty": qty(str(r.get("qtyText") or "")) or qty(name), "options": bool(r.get("options")),
                    "restaurant": str(r.get("restaurant") or "")[:80], "closed": bool(r.get("closed"))})
    return out


def fmt_qty(q) -> str:
    if not q:
        return ""
    a, u = q
    if u in ("g", "ml") and a >= 1000 and a % 1000 == 0:
        return f"{int(a // 1000)} {'kg' if u == 'g' else 'L'}"
    return f"{int(a) if a == int(a) else a} {u}"


def say(job: dict, res: dict) -> str:
    """The line the phone shows/speaks."""
    label = APPS.get(job["app"], (job["app"],))[0]
    lim = ", ".join(x for x in [f"{fmt_qty(tuple(job['size']))} pack" if job.get("size") else "",
                                f"{job['brand']} only" if job.get("brand") else ""] if x)
    lim = f" ({lim})" if lim else ""
    st = res.get("status")
    if st == "added":
        b = res["best"]
        up = unit_price(b)
        per = "" if up is None else (f", ₹{up:.1f}/pc" if b["qty"][1] == "pc" else f", ₹{up:.1f}/100{b['qty'][1]}")
        return (f"Added {b['name']}{', ' + fmt_qty(b['qty']) if b.get('qty') else ''} at ₹{b['price']:g}{per} to your "
                f"{label} cart — the cheapest of {res.get('matching', 1)} that fit{lim}. Open {label} on your phone and pay.")
    if st == "dry":
        b = res["best"]
        return f"[test] would add {b['name']} {fmt_qty(b['qty'])} at ₹{b['price']:g} (of {res.get('matching', 1)} that fit){lim}"
    if st == "nomatch":
        return f"Nothing on {label} fits{lim} for \"{job['query']}\" — I added nothing."
    if st == "blocked":
        return f"{label} showed a check or blocked the browser, so I stopped. Open {label} yourself this time."
    if st == "login":
        return f"You're not logged in to {label} in Chrome on the laptop (or it has no delivery address). Log in there once, then ask again."
    return f"I stopped shopping on {label}: {res.get('reason') or 'something went wrong'}. Nothing was added or paid."


# ── delivery location: the owner's saved address nearest the phone ─────────────────────────────────────────────────
def km(a: tuple, b: tuple) -> float:
    import math
    la1, lo1, la2, lo2 = map(math.radians, (a[0], a[1], b[0], b[1]))
    h = math.sin((la2 - la1) / 2) ** 2 + math.cos(la1) * math.cos(la2) * math.sin((lo2 - lo1) / 2) ** 2
    return 2 * 6371 * math.asin(math.sqrt(h))


def _f(x):
    try:
        return float(x)
    except (TypeError, ValueError):
        return None


def _blinkit_state(p: dict):
    ls, ck = p.get("ls", {}), p.get("ck", {})
    saved = []
    try:
        for x in json.loads(ls.get("addressesV2") or "{}").get("addresses", {}).get("addresses_data", []):
            la, lo = _f(x.get("latitude")), _f(x.get("longitude"))
            if la is not None and lo is not None:
                short = (x.get("display_address") or x.get("line1") or "").split(",")[0].strip()[:30]
                saved.append({"label": (x.get("label") or "Saved") + (f" ({short})" if short else ""), "lat": la, "lng": lo,
                              "texts": [t for t in (x.get("display_address"), x.get("line1")) if t]})
    except ValueError:
        pass
    cur = (_f(ck.get("gr_1_lat")), _f(ck.get("gr_1_lon")))
    return saved, (cur if None not in cur else None)


def _zepto_state(p: dict):
    ls, ck = p.get("ls", {}), p.get("ck", {})
    saved = []
    try:
        for x in json.loads(ls.get("userAddresses") or "{}").get("state", {}).get("usersAddresses", []):
            la, lo = _f(x.get("latitude")), _f(x.get("longitude"))
            if la is not None and lo is not None:
                short = (x.get("buildingName") or x.get("flatDetails") or "").split(",")[0].strip()[:30]
                saved.append({"label": (x.get("name") or x.get("type") or "Saved").title() + (f" ({short})" if short else ""), "lat": la, "lng": lo,
                              "texts": [t for t in (x.get("displayText"), x.get("flatDetails"), x.get("buildingName"),
                                                    x.get("googleFormattedAddress")) if t]})
    except ValueError:
        pass
    cur = (_f(ck.get("latitude")), _f(ck.get("longitude")))
    return saved, (cur if None not in cur else None)


def _swiggy_state(p: dict):
    ls, ck = p.get("ls", {}), p.get("ck", {})
    saved, seen = [], set()
    items = []
    try:
        items = json.loads(ls.get("swgy_dweb_recentLocationSearch") or "{}").get("items", [])
    except ValueError:
        pass
    for x in items:
        la, lo = _f(x.get("lat")), _f(x.get("lng"))
        if la is None or lo is None or (round(la, 4), round(lo, 4)) in seen:
            continue
        seen.add((round(la, 4), round(lo, 4)))
        saved.append({"label": x.get("annotation") or x.get("area") or "Saved", "lat": la, "lng": lo,
                      "texts": [t for t in (x.get("address"), x.get("area"), x.get("annotation")) if t]})
    cur = None
    try:
        u = json.loads(ck.get("userLocation") or "{}")
        la, lo = _f(u.get("lat")), _f(u.get("lng"))
        cur = (la, lo) if la is not None and lo is not None else None
    except ValueError:
        pass
    return saved, cur


# site -> (home URL, regex for the header button that opens the location picker, state reader)
LOCATION = {
    "blinkit": ("https://blinkit.com/", r"^delivery in", _blinkit_state),
    "zepto": ("https://www.zepto.com/", r"^select location$|^(home|work|other|hotel|[a-z]+) - ", _zepto_state),
    "instamart": ("https://www.swiggy.com/instamart", r"delivery to|^other$|^home$|^work$", _swiggy_state),
}


def nearest(saved: list, here: tuple):
    if not saved:
        return None, 0.0
    best = min(saved, key=lambda s: km(here, (s["lat"], s["lng"])))
    return best, km(here, (best["lat"], best["lng"]))


def ensure_location(jobs: "Jobs", app: str, here: tuple, timeout: float = 45) -> dict:
    """Put the shop on the owner's saved address nearest [here] (the phone). Returns
    {status: same|switched|failed|unsupported|nosaved, label, km}: km = phone to that address."""
    if app not in LOCATION:
        return {"status": "unsupported"}
    url, opener, state = LOCATION[app]
    j = jobs.submit_page(url, probe=True)
    r = jobs.wait(j["id"], timeout) or {}
    try:
        saved, cur = state(json.loads(r.get("text") or "{}"))
    except ValueError:
        saved, cur = [], None
    best, dist = nearest(saved, here)
    if not best:
        return {"status": "nosaved"}
    out = {"label": best["label"], "km": round(dist, 2)}
    if cur and km(cur, (best["lat"], best["lng"])) < 0.3:
        return {"status": "same", **out}
    j = jobs.submit_page(url, setloc={"open": opener, "targets": best["texts"]})
    r = jobs.wait(j["id"], timeout) or {}
    try:
        res = json.loads(r.get("text") or "{}")
    except ValueError:
        res = {}
    if res.get("clicked"):
        _, now = state(res.get("probe") or {})
        if now and km(now, (best["lat"], best["lng"])) < 0.3:
            return {"status": "switched", **out}
    return {"status": "failed", "reason": res.get("reason") or "the address didn't change", **out}


FAR_KM = 3.0   # nearest saved address further than this from the phone: that shop would deliver somewhere else


_LAST_HERE = Path.home() / ".paa-hub" / "last_here.json"   # laptop only: the phone's last location


def remember_here(here: tuple | None) -> tuple | None:
    """The phone's location for this request; without one, the last location it sent (so a shop that lost its
    address — "Select Location" — still gets the right saved address)."""
    if here:
        try:
            _LAST_HERE.write_text(json.dumps(list(here)))
        except OSError:
            pass
        return here
    try:
        v = json.loads(_LAST_HERE.read_text())
        return (float(v[0]), float(v[1]))
    except (OSError, ValueError, TypeError, IndexError):
        return None


def locate_all(jobs: "Jobs", apps: list, here: tuple | None) -> dict:
    """ensure_location for every shop at once (threads). No phone location (now or before): nothing is changed."""
    here = remember_here(here)
    if not here:
        return {}
    out = {}

    def one(a):
        try:
            out[a] = ensure_location(jobs, a, here)
        except Exception as e:   # never let a location problem stop the shopping
            out[a] = {"status": "failed", "reason": type(e).__name__}
    ts = [threading.Thread(target=one, args=(a,)) for a in apps]
    for t in ts:
        t.start()
    for t in ts:
        t.join(120)
    return out


def usable(loc: dict | None) -> bool:
    """A shop can be used unless its nearest saved address is far from the phone."""
    return not loc or loc.get("status") not in ("same", "switched", "failed") or loc.get("km", 0) <= FAR_KM


def say_location(locs: dict) -> str:
    """One short sentence about where each shop will deliver."""
    if not locs:
        return ""
    parts = []
    for a, l in locs.items():
        name = APPS[a][0]
        st = l.get("status")
        if st in ("same", "switched") and l.get("km", 0) <= FAR_KM:
            parts.append(f"{name} → your '{l['label']}' address" + (" (switched)" if st == "switched" else ""))
        elif st in ("same", "switched", "failed") and l.get("km", 0) > FAR_KM:
            parts.append(f"{name} skipped: no saved address near you (nearest '{l['label']}' is {l['km']:.0f} km away)")
        elif st == "failed":
            parts.append(f"{name}: couldn't switch to '{l.get('label')}' ({l.get('reason')}), using its current address")
        elif st == "unsupported":
            parts.append(f"{name} uses its own default address")
    return ("Delivery: " + "; ".join(parts) + ". ") if parts else ""


# ── ordering (cash on delivery only, after the owner says yes to the exact total) ────────────────────────────────
# Each recipe walks from the shop's page to its final order button. "reject" stops the walk when the shop says COD
# isn't possible; "expect" checks the bill total the owner confirmed is still the total; the final step is clicked once
# and only in an order the owner confirmed. Shops without a recipe can't be ordered from PAA yet.
ORDER = {
    "blinkit": ("https://blinkit.com/", [
        {"css": "[class*=CartButton__Button]"},
        {"expect": "{TOTAL}"},
        {"click": "^proceed to pay$"},
        {"frame": "zpaykit", "reject": "cash on delivery is not available[^.\n]*|cash on delivery is unavailable[^.\n]*"},
        {"frame": "zpaykit", "click": "^cash( on delivery)?$"},
        {"frame": "zpaykit", "click": "^(pay now|place order|place cod order)", "final": True},
    ]),
}
_PLACED = re.compile(r"order (placed|confirmed|successful|received)|order id|arriving in|your order is on|thank you for (your )?order", re.I)


def order_steps(app: str, total: float) -> list | None:
    if app not in ORDER:
        return None
    t = f"{total:,.2f}".rstrip("0").rstrip(".")
    return [dict(st, expect=st["expect"].replace("{TOTAL}", re.escape("₹" + t))) if "expect" in st else dict(st) for st in ORDER[app][1]]


def preview_order(jobs: "Jobs", app: str) -> dict:
    """What ordering now would place: the shop's current cart bill (everything in that cart, not only PAA's items)."""
    if app not in ORDER:
        return {"status": "unsupported"}
    bill = read_cart(jobs, app)
    if not bill:
        return {"status": "empty"}
    return {"status": "ok", "bill": bill}


def place_order(jobs: "Jobs", app: str, total: float, timeout: float = 150) -> dict:
    """Place the order with cash on delivery, only if the cart's total is still [total]. Never retried."""
    steps = order_steps(app, total)
    if not steps:
        return {"status": "unsupported"}
    j = jobs.submit_page(ORDER[app][0], steps=steps, order=True)
    r = jobs.wait(j["id"], timeout) or {}
    try:
        res = json.loads(r.get("text") or "{}")
    except ValueError:
        res = {}
    done = res.get("steps", [])
    last = done[-1] if done else {}
    if last.get("why") == "rejected":
        return {"status": "nocod", "said": last.get("said", "")}
    if len(done) < len(steps) or not last.get("ok"):
        i = len(done) - 1
        return {"status": "stopped", "step": i, "why": last.get("why") or "timed out",
                "total_changed": bool(i >= 0 and "expect" in steps[i])}
    text = (res.get("text") or "") + " " + " ".join(res.get("frameText") or [])
    return {"status": "placed" if _PLACED.search(text) else "unknown"}


def say_preview(app: str, p: dict) -> str:
    name = APPS[app][0]
    if p["status"] == "unsupported":
        return f"Ordering on {name} isn't set up in PAA yet. Open {name} and order there."
    if p["status"] == "empty":
        return f"Your {name} cart looks empty, so there's nothing to order."
    b = p["bill"]
    fees = b["total"] - b["items"]
    return (f"Order on {name} with cash on delivery: items {_rs(b['items'])} + fees {_rs(fees)} = {_rs(b['total'])}. "
            f"That's everything in your {name} cart, including anything that was already there. Say yes to place it.")


def say_order(app: str, total: float, r: dict) -> str:
    name = APPS[app][0]
    st = r["status"]
    if st == "placed":
        return f"Order placed on {name}: {_rs(total)}, cash on delivery. Keep the cash ready."
    if st == "unknown":
        return f"I pressed the order button on {name} but couldn't see a confirmation. Check the {name} app before trying again — I won't retry."
    if st == "nocod":
        return f"{name} says cash on delivery isn't possible right now ({r.get('said')}). Nothing was ordered."
    if st == "unsupported":
        return f"Ordering on {name} isn't set up in PAA yet."
    if r.get("total_changed"):
        return f"The {name} total changed since you confirmed, so I didn't order. Ask again to see the new total."
    return f"I stopped before ordering on {name} ({r.get('why')}). Nothing was ordered."


# ── bills and fees ───────────────────────────────────────────────────────────────────────────────────────────────
CARTS = {   # how to see each shop's cart bill (read only)
    "swiggy": ("https://www.swiggy.com/checkout", ""),
    "zepto": ("https://www.zepto.com/", "^(cart|my cart)$"),
    "blinkit": ("https://blinkit.com/", "css:[class*=CartButton__Button]"),
    "instamart": ("https://www.swiggy.com/instamart/cart", ""),
    "minutes": ("https://www.flipkart.com/viewcart?marketplace=HYPERLOCAL", "^view price details"),
}
FEES_FILE = Path.home() / ".paa-hub" / "shop_fees.json"
_AMT = re.compile(r"^₹\s*([\d,]+(?:\.\d+)?)$")
_LABELS = {
    "items": re.compile(r"^items? total$|^item total$|^items total$", re.I),
    "delivery": re.compile(r"^deliver(?:y)?(?: partner)? (?:fee|charge)s?$", re.I),
    "handling": re.compile(r"^handling (?:fee|charge)s?$", re.I),
    "small_cart": re.compile(r"^small cart (?:fee|charge)s?$", re.I),
    "total": re.compile(r"^(?:to pay|grand total|total amount|order total)$", re.I),
}
_FREE_ABOVE = re.compile(r"free (?:delivery )?(?:above|over|on orders above) ₹\s*([\d,]+)", re.I)
_MORE = re.compile(r"(?:shop for|add(?:ing)?(?: items worth)?|unlock by adding) ₹\s*([\d,]+(?:\.\d+)?) more", re.I)


def _num(x: str) -> float:
    return float(x.replace(",", ""))


def parse_bill(text: str) -> dict | None:
    """Bill lines from a cart page → {items, delivery, delivery_full, handling, small_cart, total, free_at}; None if no bill.
    Amounts follow their label; a struck price comes first and the charged one last; FREE means 0."""
    lines = [l.strip() for l in (text or "").splitlines() if l.strip()]
    out: dict = {}
    for i, l in enumerate(lines):
        for k, rx in _LABELS.items():
            if k in out or not rx.match(l):
                continue
            vals = []
            for v in lines[i + 1:i + 5]:
                if v.upper() == "FREE":
                    vals.append("FREE")
                elif _AMT.match(v):
                    vals.append(_num(_AMT.match(v).group(1)))
                elif vals:
                    break
                elif not re.match(r"^(saved|save)\b", v, re.I):
                    break
            nums = [v for v in vals if v != "FREE"]
            if not vals:
                continue
            out[k] = 0.0 if "FREE" in vals else nums[-1]
            if k == "delivery" and nums:
                out["delivery_full"] = nums[0]
    # any other fee line (late night, surge, rain, platform, packaging...): counted as "other"
    known = [rx for rx in _LABELS.values()]
    other = 0.0
    for i, l in enumerate(lines):
        if re.search(r"(fee|charge|surcharge)s?$", l, re.I) and len(l) < 40 and not any(rx.match(l) for rx in known):
            nxt = [v for v in lines[i + 1:i + 3] if _AMT.match(v) or v.upper() == "FREE"]
            if nxt and nxt[-1].upper() != "FREE":
                other += _num(_AMT.match(nxt[-1]).group(1))
    if other:
        out["other"] = other
    if "items" not in out or "total" not in out:
        return None
    joined = " ".join(lines)
    m = _FREE_ABOVE.search(joined)
    if m:
        out["free_at"] = _num(m.group(1))
    else:
        m = _MORE.search(joined)
        if m and re.search(r"deliver", joined[m.end():m.end() + 60], re.I):
            out["free_at"] = out["items"] + _num(m.group(1))
    return out


def learn_fees(app: str, bill: dict, path: Path = None) -> dict:
    """Remember a shop's fee rules from a bill: handling, delivery and when it's free, small-cart charge and below what."""
    path = path or FEES_FILE
    try:
        all_ = json.loads(path.read_text())
    except (OSError, ValueError):
        all_ = {}
    f = all_.get(app, {})
    t = bill["items"]
    if "handling" in bill:
        f["handling"] = bill["handling"]
    if bill.get("delivery_full") or bill.get("delivery"):
        f["delivery"] = bill.get("delivery") or bill.get("delivery_full")
    if bill.get("free_at"):
        f["free_at"] = bill["free_at"]
    elif bill.get("delivery") == 0 and t:          # free at this total: the threshold is at most here
        f["free_at"] = min(f.get("free_at", t), t)
    if bill.get("small_cart"):
        f["small_cart"] = bill["small_cart"]
        f["small_cart_seen_at"] = max(f.get("small_cart_seen_at", 0), t)
    elif t:
        f["no_small_cart_at"] = min(f.get("no_small_cart_at", t), t)
    f["learned"] = time.strftime("%Y-%m-%d")
    all_[app] = f
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(all_, indent=1))
    return f


def fees_for(f: dict | None, items_total: float) -> dict | None:
    """Estimated fees at this cart value from learned rules; None when the shop's fees aren't known yet."""
    if not f or "handling" not in f:
        return None
    free_at = f.get("free_at")
    delivery = 0.0 if (free_at is not None and items_total >= free_at) else f.get("delivery", 0.0)
    sc = 0.0
    if f.get("small_cart"):   # charged at/below the biggest cart we saw it on; not at/above the smallest without it;
        seen, ok = f.get("small_cart_seen_at", 0), f.get("no_small_cart_at")   # in between: count it (over- not under-state)
        sure = items_total <= seen
        unsure = not sure and (ok is None or items_total < ok)
        # in the unsure zone count it only below the free-delivery line: a cart big enough for free delivery isn't "small"
        sc = f["small_cart"] if sure or (unsure and (free_at is None or items_total < free_at)) else 0.0
    return {"delivery": delivery, "handling": f["handling"], "small_cart": sc,
            "fees": delivery + f["handling"] + sc,
            "to_free": max(0.0, free_at - items_total) if free_at and delivery else 0.0,
            "delivery_saving": f.get("delivery", 0.0) if free_at and delivery else 0.0}


def load_fees() -> dict:
    try:
        return json.loads(FEES_FILE.read_text())
    except (OSError, ValueError):
        return {}


def _wait_all(jobs: "Jobs", submitted: dict, seconds: float) -> dict:
    end = time.time() + seconds
    return {k: (jobs.wait(j["id"], max(1.0, end - time.time())) or {"status": "timeout"}) for k, j in submitted.items()}


def read_cart(jobs: "Jobs", app: str, timeout: float = 45) -> dict | None:
    """The shop's current cart bill (and learn its fee rules from it). None: empty cart or no bill on the page."""
    url, click = CARTS[app]
    j = jobs.submit_page(url, click)
    r = jobs.wait(j["id"], timeout) or {}
    bill = parse_bill(r.get("text", "")) if r.get("status") == "page" else None
    if bill:
        learn_fees(app, bill)
    return bill


def food(jobs: "Jobs", app: str, items: list[dict], dry: bool = False) -> dict:
    """Dishes from ONE restaurant (a food cart can't mix restaurants): read every dish, keep restaurants that have all
    of them (or the one the owner named), pick the lowest total, add the cheapest matching dish of each there."""
    reads = {i: jobs.submit(app, it["query"], None, None, dry=True, restaurant=it.get("restaurant")) for i, it in enumerate(items)}
    found = _wait_all(jobs, reads, 45 + 30 * max(1, -(-len(items) // 4)))
    by_rest: dict[str, dict] = {}
    for i, r in found.items():
        for o in r.get("offers", []):
            cur = by_rest.setdefault(o["restaurant"], {}).get(i)
            if cur is None or o["price"] < cur["price"]:
                by_rest[o["restaurant"]][i] = o
    full = {k: v for k, v in by_rest.items() if len(v) == len(items)}
    if not full:
        return {"status": "nomatch", "app": app, "items": items, "found": found, "restaurants": len(by_rest)}
    rest = min(full, key=lambda k: sum(o["price"] * items[i].get("count", 1) for i, o in full[k].items()))
    picked = full[rest]
    if dry:
        return {"status": "dry", "app": app, "items": items, "restaurant": rest, "picked": picked, "choices": len(full)}
    return food_add(jobs, app, items, rest, picked, len(full))


def food_add(jobs: "Jobs", app: str, items: list[dict], rest: str, picked: dict, choices: int = 1) -> dict:
    """Add dishes a dry food() run already chose: picked {i: {name, price}} at restaurant rest; then read the bill."""
    adds = {i: jobs.submit(app, items[i]["query"], None, None, restaurant=rest, count=items[i].get("count", 1)) for i in picked}
    added = _wait_all(jobs, adds, 45 + 30 * max(1, -(-len(adds) // 4)))
    n_ok = sum(r.get("status") in ("added", "already") for r in added.values())
    final = read_cart(jobs, app) if n_ok and app in CARTS else None
    return {"status": "added" if n_ok else "error", "app": app, "items": items, "restaurant": rest, "picked": picked,
            "added": added, "choices": choices, "final": final}


def food_cost(out: dict) -> float | None:
    """The food total of a dry food() result (dish prices × counts), None when it found nothing."""
    if out.get("status") != "dry" or not out.get("picked"):
        return None
    return sum(o["price"] * out["items"][i].get("count", 1) for i, o in out["picked"].items())


def note_food_bill(out: dict, path: Path = None) -> None:
    """After dishes were added and the bill read: remember that app's fees (bill − food) for later comparisons."""
    f, picked = out.get("final"), out.get("picked")
    if out.get("status") != "added" or not f or not f.get("total") or not picked:
        return
    food = sum(o["price"] * out["items"][i].get("count", 1) for i, o in picked.items())
    fee = round(f["total"] - food, 2)
    if not 0 <= fee <= max(150.0, food):   # a misread bill (or another restaurant's dishes in the cart)
        return
    path = path or FEES_FILE
    try:
        all_ = json.loads(path.read_text())
    except (OSError, ValueError):
        all_ = {}
    k = "food:" + out["app"]
    all_[k] = {"fees": (all_.get(k, {}).get("fees", []) + [fee])[-5:], "learned": time.strftime("%Y-%m-%d")}
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(all_, indent=1))


def food_fee(app: str, fees: dict | None = None) -> float | None:
    """Typical fees on a food app (median of its last bills); None until one bill was seen."""
    v = sorted(((fees if fees is not None else load_fees()).get("food:" + app) or {}).get("fees", []))
    return v[len(v) // 2] if v else None


def food_best(reads: dict, dry: bool, add, fees: dict | None = None) -> dict:
    """Swiggy against Zomato. reads: {app: dry food() result}; add(app, out) adds a winner's picked dishes.
    The lower food total wins; when both apps' fees are known from earlier bills, food + typical fees is compared."""
    costs = {a: c for a, c in ((a, food_cost(o)) for a, o in reads.items()) if c is not None}
    fee = {a: food_fee(a, fees) for a in costs}
    with_fees = len(costs) > 1 and all(v is not None for v in fee.values())
    if with_fees:
        costs = {a: round(c + fee[a], 2) for a, c in costs.items()}
    if not costs:
        first = next(iter(reads.values()))
        return {"status": first.get("status", "nomatch"), "app": "food", "reads": reads, "costs": {}, "winner": None, "out": first}
    win = min(costs, key=lambda a: (costs[a], a != "swiggy"))   # a tie goes to Swiggy (faster to add)
    out = reads[win] if dry else add(win, reads[win])
    return {"status": out["status"], "app": "food", "reads": reads, "costs": costs, "winner": win, "out": out,
            "with_fees": with_fees}


def as_price_answer(text: str, compare) -> str:
    """A price question was asked (nothing is added): "[test] would add from X on Swiggy: …" → "Cheapest is from X …"."""
    if not compare:
        return text
    return text.replace("[test] would add from ", "Cheapest: from ").replace(" — I added nothing", "")


def say_food_best(r: dict) -> str:
    if not r["winner"]:
        reads = list(r["reads"].values())
        if all(o.get("status") == "nomatch" for o in reads):
            what = " and ".join(it["query"] for it in reads[0].get("items", []))
            return f"Neither Swiggy nor Zomato has an open restaurant with {what} — I added nothing."
        return " ".join(say_food({"picked": {}, **o}) for o in reads if o.get("status") != "nomatch")
    cmp = " vs ".join(f"{APPS[a][0]} {_rs(c)} ({r['reads'][a]['restaurant']})" for a, c in sorted(r["costs"].items(), key=lambda x: x[1]))
    head = f"{'About, with usual fees' if r.get('with_fees') else 'Food only'}: {cmp}. " if len(r["costs"]) > 1 else f"Only {APPS[r['winner']][0]} had it. "
    return head + say_food(r["out"])


def say_food(out: dict) -> str:
    name = APPS[out["app"]][0]
    items = out["items"]
    if out["status"] == "error" and not out.get("picked"):
        why = "; ".join(r.get("reason") or "" for r in out.get("added", {}).values()) or "it didn't respond"
        return f"I couldn't use {name} on the laptop: {why}. Nothing was added."
    if out["status"] == "nomatch":
        what = " and ".join(it["query"] + (f" from {it['restaurant']}" if it.get("restaurant") else "") for it in items)
        return f"No open restaurant on {name} has {what} — I added nothing."
    cnt = {i: items[i].get("count", 1) for i in out["picked"]}
    lines = [(f"{cnt[i]} × " if cnt[i] > 1 else "") + f"{o['name']} ₹{o['price']:g}" for i, o in out["picked"].items()]
    total = sum(o["price"] * cnt[i] for i, o in out["picked"].items())
    head = "[test] would add" if out["status"] == "dry" else "Added"
    text = f"{head} from {out['restaurant']} on {name}: " + "; ".join(lines) + f" — ₹{total:g} for the food"
    if out["choices"] > 1:
        text += f" (cheapest of {out['choices']} restaurants that have it)"
    text += "."
    if out["status"] == "added":
        bad = [r.get("reason") for r in out["added"].values() if r.get("status") not in ("added", "already")]
        if bad:
            text += " Some dishes weren't added: " + "; ".join(x for x in bad if x) + "."
        f = out.get("final")
        if f:
            text += f" Bill {_rs(f['total'])} with fees" + (f" (food {_rs(f['items'])})." if f.get("items") else ".")
        text += f" Open {name} on your phone and pay."
    elif out["status"] == "error":
        text = f"I couldn't add the food on {name}: " + "; ".join(r.get("reason") or r.get("status", "") for r in out["added"].values()) + ". Nothing was paid."
    return text


def basket(jobs: "Jobs", items: list[dict], apps=None, dry: bool = False, phone_apps=()) -> dict:
    """Several items, one shop. With several apps: read every (shop, item) and every shop's cart bill first, then pick
    the shop with the most items found, then the lowest cost for the list INCLUDING that shop's delivery, handling and
    small-cart fees at the resulting cart value (fee rules learned from its cart bills), and add every item there.
    Afterwards the winner's real bill is read back. items: [{query, size, brand}].
    phone_apps: shops whose app cart isn't their website's (Zepto): when one wins, nothing is added here — the result
    is status "phone" and the phone's own app runner adds the items."""
    apps = apps or list(GROCERY)
    rounds = max(1, -(-(len(apps) * (len(items) + 1)) // 4))          # the extension runs 4 tabs at once
    carts = {}
    if len(apps) == 1 and not dry:   # one shop: no comparing, just add each item
        win = apps[0]
        found = {}
    else:
        reads = {(a, i): jobs.submit(a, it["query"], it.get("size"), it.get("brand"), dry=True)
                 for a in apps for i, it in enumerate(items)}
        cart_jobs = {a: jobs.submit_page(*CARTS[a]) for a in apps}
        found = _wait_all(jobs, reads, 45 + 30 * rounds)
        got_carts = _wait_all(jobs, cart_jobs, 30)
        fees_known = load_fees()
        for a in apps:
            r = got_carts[a]
            bill = parse_bill(r.get("text", "")) if r.get("status") == "page" else None
            if bill:
                fees_known[a] = learn_fees(a, bill)
            carts[a] = {"existing": bill["items"] if bill else 0.0}
        score = {}
        for a in apps:
            ok = [found[(a, i)] for i in range(len(items)) if found[(a, i)].get("status") == "dry" and found[(a, i)].get("best")]
            list_total = sum(found[(a, i)]["best"]["price"] * items[i].get("count", 1) for i in range(len(items))
                             if found[(a, i)].get("status") == "dry" and found[(a, i)].get("best"))
            fee = fees_for(fees_known.get(a), carts[a]["existing"] + list_total) if ok else None
            carts[a].update(list_total=list_total, fee=fee, n=len(ok))
        known = [c["fee"]["fees"] for c in carts.values() if c["fee"]]
        worst = max(known) if known else 0.0            # a shop whose fees we haven't learned yet: assume the worst seen
        for a in apps:
            c = carts[a]
            c["cost"] = c["list_total"] + (c["fee"]["fees"] if c["fee"] else worst)
            score[a] = (-c["n"], c["cost"])
        win = min(apps, key=lambda a: score[a])
        if score[win][0] == 0:
            return {"status": "nomatch", "items": items, "apps": apps, "found": found, "carts": carts}
    want = [i for i in range(len(items)) if len(apps) == 1 or found[(win, i)].get("status") == "dry"]
    if dry:
        return {"status": "dry", "winner": win, "items": items, "apps": apps, "found": found, "carts": carts,
                "added": {i: found[(win, i)] for i in want}}
    if win in phone_apps:
        return {"status": "phone", "winner": win, "items": items, "apps": apps, "found": found, "carts": carts,
                "added": {i: found.get((win, i), {}) for i in want}, "want": want}
    adds = {i: jobs.submit(win, items[i]["query"], items[i].get("size"), items[i].get("brand"), count=items[i].get("count", 1)) for i in want}
    added = _wait_all(jobs, adds, 45 + 30 * max(1, -(-len(adds) // 4)))
    n_ok = sum(r.get("status") in ("added", "already") for r in added.values())
    final = read_cart(jobs, win) if n_ok else None
    return {"status": "added" if n_ok else "error", "winner": win, "items": items, "apps": apps, "found": found,
            "carts": carts, "added": added, "final": final}


def _lim(it: dict) -> str:
    x = ", ".join(v for v in [fmt_qty(tuple(it["size"])) if it.get("size") else "", f"{it['brand']} only" if it.get("brand") else ""] if v)
    return f" ({x})" if x else ""


def _rs(x: float) -> str:
    return f"₹{x:,.0f}" if abs(x - round(x)) < 0.01 else f"₹{x:,.2f}"


def _fee_words(fee: dict | None) -> str:
    if not fee:
        return "fees not known yet"
    parts = [f"delivery {_rs(fee['delivery'])}" if fee["delivery"] else "free delivery", f"handling {_rs(fee['handling'])}"]
    if fee.get("small_cart"):
        parts.append(f"small-cart {_rs(fee['small_cart'])}")
    return ", ".join(parts)


def say_basket(out: dict) -> str:
    items, apps, found, carts = out["items"], out["apps"], out.get("found", {}), out.get("carts", {})

    def shop_line(a):
        c = carts.get(a)
        rs = [found.get((a, i), {}) for i in range(len(items))]
        if any(r.get("status") == "login" for r in rs):
            return f"{APPS[a][0]}: not logged in"
        if not c or not c.get("n"):
            return f"{APPS[a][0]}: none found"
        miss = [items[i]["query"] for i, r in enumerate(rs) if not (r.get("status") == "dry" and r.get("best"))]
        line = f"{APPS[a][0]} {_rs(c['cost'])}" + ("" if c.get("fee") else " (fees unknown)")
        if c.get("fee") and c["fee"]["to_free"]:
            line += f", free delivery with {_rs(c['fee']['to_free'])} more"
        return line + (f" (no {', '.join(miss)})" if miss else "")

    others = "; ".join(shop_line(a) for a in apps if a != out.get("winner")) if len(apps) > 1 else ""
    if out["status"] == "nomatch":
        return ("None of the shops had " + ", ".join(it["query"] + _lim(it) for it in items) + " — I added nothing."
                + (f" ({others})" if others else ""))
    win, added = out["winner"], out["added"]
    lines, tot, n = [], 0.0, 0
    for i, it in enumerate(items):
        r = added.get(i)
        if not r:
            lines.append(f"{it['query']}: not on {APPS[win][0]}")
            continue
        b = r.get("best")
        if r.get("status") in ("added", "already", "dry") and b:
            n += 1
            c = it.get("count", 1)
            tot += b["price"] * c
            lines.append((f"{c} × " if c > 1 else "") + f"{b['name']} {fmt_qty(b['qty'])} {_rs(b['price'])}"
                         + (" (was already in the cart)" if r.get("status") == "already" else ""))
        else:
            lines.append(f"{it['query']}{_lim(it)}: " + {"nomatch": "nothing fits", "login": "not logged in",
                                                       "blocked": "blocked", "timeout": "too slow"}.get(r.get("status"), "couldn't add"))
    dry = out["status"] == "dry"
    phone = out["status"] == "phone"
    where = f"Cheapest with fees: {APPS[win][0]}" if len(apps) > 1 else APPS[win][0]
    verb = "would add" if dry else ("adding" if phone else "added")
    on_phone = f" in your phone's {APPS[win][0]} app" if phone else ""
    text = ("[test] " if dry else "") + f"{where} — {verb} {n} of {len(items)}{on_phone}: " + "; ".join(lines) + "."
    final = out.get("final")
    c = carts.get(win, {})
    if final:   # the real bill after adding
        fee = {"delivery": final.get("delivery", 0.0), "handling": final.get("handling", 0.0), "small_cart": final.get("small_cart", 0.0)}
        text += f" Final bill {_rs(final['total'])} (items {_rs(final['items'])}, {_fee_words(fee)})"
        if final.get("free_at") and final.get("delivery"):
            text += f" — add {_rs(max(0.0, final['free_at'] - final['items']))} more for free delivery (saves {_rs(final['delivery'])})"
        text += "."
        if final["items"] - tot > 1:
            text += f" That includes {_rs(final['items'] - tot)} of things already in your cart."
    elif c.get("list_total"):
        text += f" Items {_rs(tot)} + {_fee_words(c.get('fee'))} ≈ {_rs(c.get('cost', tot))}"
        if c.get("fee") and c["fee"]["to_free"]:
            text += f"; add {_rs(c['fee']['to_free'])} more for free delivery (saves {_rs(c['fee']['delivery_saving'])})"
        text += "."
        if c.get("existing"):
            text += f" (Your {APPS[win][0]} cart already has {_rs(c['existing'])} of items; fees are for the whole cart.)"
    else:
        text += f" Items {_rs(tot)} (fees not read)."
    if others:
        text += f" Others with fees: {others}."
    if not dry and not phone and n:
        text += f" Open {APPS[win][0]} on your phone and pay."
    return text


def ensure_extension(jobs: "Jobs", wait_s: float = 60) -> bool:
    """Chrome closed (or another profile open): start Chrome's Default profile minimized — the PAA Shopper extension
    lives there — and wait for it to connect. True when it's connected."""
    if jobs.extension_alive():
        return True
    import shutil
    import subprocess
    chrome = next((c for c in (r"C:\Program Files\Google\Chrome\Application\chrome.exe",
                                r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
                                shutil.which("chrome")) if c and Path(c).exists()), None)
    if not chrome:
        return False
    subprocess.Popen([chrome, "--profile-directory=Default", "--start-minimized"], close_fds=True)
    end = time.time() + wait_s
    while time.time() < end:
        if jobs.extension_alive():
            return True
        time.sleep(1)
    return False


# ── jobs ─────────────────────────────────────────────────────────────────────────────────────────────────────────
class Jobs:
    def __init__(self):
        self._cv = threading.Condition()
        self._queue: list[dict] = []
        self._jobs: dict[str, dict] = {}
        self.ext_seen = 0.0   # last time the extension asked for work
        self.dump = False     # --shop-dump: the extension also saves what it read (while mapping a new shop)

    def extension_alive(self) -> bool:
        return time.time() - self.ext_seen < 90

    def submit(self, app: str, query: str, size, brand, dry: bool = False, restaurant: str | None = None, count: int = 1) -> dict:
        job = {"id": uuid.uuid4().hex[:12], "app": app, "query": query, "size": size, "brand": brand, "dump": self.dump, "dry": dry,
               "restaurant": restaurant, "count": count,
               "url": APPS[app][1].format(q=re.sub(r"\s+", "%20", query.strip())) + "#paa-shop", "at": time.time()}
        with self._cv:
            self._jobs[job["id"]] = {"job": job, "result": None, "best": None, "matching": 0}
            self._queue.append(job)
            self._cv.notify_all()
        return job

    def next(self, timeout: float) -> dict | None:
        end = time.time() + timeout
        with self._cv:
            self.ext_seen = time.time()
            while not self._queue:
                left = end - time.time()
                if left <= 0:
                    return None
                self._cv.wait(left)
            job = self._queue.pop(0)
            if time.time() - job["at"] > 150:   # the phone gave up long ago
                return None
            return job

    def offers(self, job_id: str, raw: list[dict]) -> dict:
        with self._cv:
            rec = self._jobs.get(job_id)
            if not rec:
                return {"error": "unknown job"}
            j = rec["job"]
            offers = normalize(raw)
            w = Wants(j["query"], tuple(j["size"]) if j.get("size") else None, j.get("brand"), j.get("restaurant"))
            best, n = pick(offers, w)
            rec["best"], rec["matching"] = best, n
            rec["offers"] = [o for o in offers if fits(o, w)]
            return {"pick": best["key"] if best else None, "options": bool(best and best.get("options")),
                    "qtyText": fmt_qty(best["qty"]) if best else None}

    def submit_page(self, url: str, click: str = "", html: bool = False, probe: bool = False, setloc: dict | None = None,
                    steps: list | None = None, order: bool = False) -> dict:
        job = {"id": uuid.uuid4().hex[:12], "kind": "page", "app": "page", "url": url + "#paa-shop", "click": click,
               "html": html, "probe": probe, "setloc": setloc, "steps": steps, "order": order, "at": time.time()}
        with self._cv:
            self._jobs[job["id"]] = {"job": job, "result": None, "best": None, "matching": 0}
            self._queue.append(job)
            self._cv.notify_all()
        return job

    def finish(self, job_id: str, status: str, reason: str = "", text: str = "") -> None:
        with self._cv:
            rec = self._jobs.get(job_id)
            if rec:
                rec["result"] = {"status": status, "reason": reason[:120], "best": rec["best"], "matching": rec["matching"],
                                 "offers": rec.get("offers", []),
                                 "text": text[:400000]}
                self._cv.notify_all()

    def wait(self, job_id: str, timeout: float) -> dict | None:
        end = time.time() + timeout
        with self._cv:
            while True:
                rec = self._jobs.get(job_id)
                if rec and rec["result"]:
                    self._jobs.pop(job_id, None)
                    return rec["result"]
                left = end - time.time()
                if left <= 0:
                    return None
                self._cv.wait(left)


_ver = {"ok": None, "seen": None}


def ext_version() -> str:
    """Changes whenever a file in extension/ changes: the extension reloads itself (unpacked, so no owner clicks).
    A new version is announced only if every .js file passes `node --check` — a broken file would kill the extension
    until the owner reloads it by hand."""
    d = Path(__file__).resolve().parent.parent / "extension"
    v = str(int(sum(f.stat().st_mtime for f in d.glob("*") if f.is_file())))
    if v != _ver["seen"]:
        _ver["seen"] = v
        import shutil
        import subprocess
        node = shutil.which("node")
        ok = node is None or all(subprocess.run([node, "--check", str(f)], capture_output=True).returncode == 0
                                 for f in d.glob("*.js"))
        if ok or _ver["ok"] is None:
            _ver["ok"] = v
        else:
            sys.stderr.write("extension: syntax error in a .js file — not reloading the extension" + chr(10))
    return _ver["ok"]


EXT_ORIGIN = "chrome-extension://ilobghiknenfenpiagjachakmglnnfji"


def make_ext_handler(jobs: Jobs, port: int = 8766, wa_feed=None):
    """127.0.0.1-only API for the PAA Chrome extension."""
    class H(BaseHTTPRequestHandler):
        def _send(self, code: int, body: dict | None):
            data = json.dumps(body).encode() if body is not None else b""
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def _ok(self) -> bool:
            # Only the PAA extension (pinned id via its manifest key) on this machine: web pages can't send this Origin,
            # and the Host check stops DNS-rebinding pages from reaching 127.0.0.1.
            if self.headers.get("Origin") != EXT_ORIGIN or self.headers.get("Host") not in (f"127.0.0.1:{port}", f"localhost:{port}"):
                n = int(self.headers.get("Content-Length") or 0)
                if 0 < n <= 2_000_000:
                    self.rfile.read(n)   # drain it, or Windows resets the connection before the 401 arrives
                self._send(401, {"error": "unauthorized"})
                return False
            return True

        def _body(self) -> dict:
            n = int(self.headers.get("Content-Length") or 0)
            return json.loads(self.rfile.read(n)) if 0 < n <= 2_000_000 else {}

        def do_GET(self):
            if not self._ok():
                return
            if self.path == "/ext/next":
                job = jobs.next(25)
                return self._send(200, {"job": job})
            self._send(404, {"error": "not found"})

        def do_POST(self):
            if not self._ok():
                return
            try:
                b = self._body()
            except ValueError:
                return self._send(400, {"error": "bad json"})
            if self.path == "/ext/next":
                return self._send(200, {"job": jobs.next(25), "ver": ext_version()})
            if self.path == "/ext/wa":   # WhatsApp Web chat list (read only) → the hub's WhatsApp reader
                if wa_feed is not None:
                    wa_feed.update(b)
                return self._send(200, {"ok": True})
            if self.path == "/ext/offers":
                return self._send(200, jobs.offers(str(b.get("id")), list(b.get("offers") or [])))
            if self.path == "/ext/result":
                jobs.finish(str(b.get("id")), str(b.get("status") or "error"), str(b.get("reason") or ""), str(b.get("text") or ""))
                return self._send(200, {"ok": True})
            if self.path == "/ext/dump":   # mapping aid while building site support: saved locally, never logged
                d = Path.home() / ".paa-hub" / "ext-dumps"
                d.mkdir(parents=True, exist_ok=True)
                (d / f"{int(time.time())}-{str(b.get('site'))[:20]}.json").write_text(json.dumps(b, ensure_ascii=False)[:2_000_000], encoding="utf-8")
                return self._send(200, {"ok": True})
            self._send(404, {"error": "not found"})

        def log_message(self, format, *args):  # noqa: A002
            code = args[1] if len(args) > 1 else ""
            sys.stderr.write(f"ext {self.command} {self.path} {code} origin={(self.headers.get('Origin') or '-')[:60]}\n")
            sys.stderr.flush()

    return H


def start_ext_server(jobs: Jobs, port: int = 8766, wa_feed=None) -> ThreadingHTTPServer:
    ThreadingHTTPServer.allow_reuse_address = False   # Windows: never share the port with an old hub
    srv = ThreadingHTTPServer(("127.0.0.1", port), make_ext_handler(jobs, port, wa_feed))
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv
