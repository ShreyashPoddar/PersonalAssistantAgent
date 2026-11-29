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
}

# ── quantities and the pick ──────────────────────────────────────────────────────────────────────────────────────
_ONE = re.compile(r"(\d+(?:\.\d+)?)\s*(kg|kgs|kilo|g|gm|gms|gram|grams|gr|ml|l|ltr|litre|litres|liter|pc|pcs|piece|pieces)\b")
_TIMES = re.compile(r"(\d+)\s*[x×]\s*(\d+(?:\.\d+)?)\s*(kg|g|gm|ml|l|ltr)\b")
_UNITS = {"kg": (1000, "g"), "kgs": (1000, "g"), "kilo": (1000, "g"), "g": (1, "g"), "gm": (1, "g"), "gms": (1, "g"),
          "gram": (1, "g"), "grams": (1, "g"), "gr": (1, "g"), "ml": (1, "ml"), "l": (1000, "ml"), "ltr": (1000, "ml"),
          "litre": (1000, "ml"), "litres": (1000, "ml"), "liter": (1000, "ml"), "pc": (1, "pc"), "pcs": (1, "pc"),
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
          "potatoes": "potato", "dahi": "curd"}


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


def fits(o: dict, w: Wants) -> bool:
    if not relevant(o.get("name", ""), w.query):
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
                    "qty": qty(str(r.get("qtyText") or "")) or qty(name), "options": bool(r.get("options"))})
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
        return f"You're not logged in to {label} in Chrome on the laptop. Log in there once, then ask again."
    return f"I stopped shopping on {label}: {res.get('reason') or 'something went wrong'}. Nothing was added or paid."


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

    def submit(self, app: str, query: str, size, brand, dry: bool = False) -> dict:
        job = {"id": uuid.uuid4().hex[:12], "app": app, "query": query, "size": size, "brand": brand, "dump": self.dump, "dry": dry,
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
            best, n = pick(normalize(raw), Wants(j["query"], tuple(j["size"]) if j.get("size") else None, j.get("brand")))
            rec["best"], rec["matching"] = best, n
            return {"pick": best["key"] if best else None, "options": bool(best and best.get("options")),
                    "qtyText": fmt_qty(best["qty"]) if best else None}

    def finish(self, job_id: str, status: str, reason: str = "") -> None:
        with self._cv:
            rec = self._jobs.get(job_id)
            if rec:
                rec["result"] = {"status": status, "reason": reason[:120], "best": rec["best"], "matching": rec["matching"]}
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


def ext_version() -> str:
    """Changes whenever a file in extension/ changes: the extension reloads itself (unpacked, so no owner clicks)."""
    d = Path(__file__).resolve().parent.parent / "extension"
    return str(int(sum(f.stat().st_mtime for f in d.glob("*") if f.is_file())))


EXT_ORIGIN = "chrome-extension://ilobghiknenfenpiagjachakmglnnfji"


def make_ext_handler(jobs: Jobs, port: int = 8766):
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
            if self.path == "/ext/offers":
                return self._send(200, jobs.offers(str(b.get("id")), list(b.get("offers") or [])))
            if self.path == "/ext/result":
                jobs.finish(str(b.get("id")), str(b.get("status") or "error"), str(b.get("reason") or ""))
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

    return H


def start_ext_server(jobs: Jobs, port: int = 8766) -> ThreadingHTTPServer:
    srv = ThreadingHTTPServer(("127.0.0.1", port), make_ext_handler(jobs, port))
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv
