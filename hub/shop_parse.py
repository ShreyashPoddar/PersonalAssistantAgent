"""Understand a shopping request in any phrasing — English, Hinglish or Hindi (Devanagari) — with the laptop's model.

"zepto se aadha kilo safed matar mangwa do" / "सबसे सस्ता लाल मिर्च पाउडर कहाँ मिलेगा" / "blinkit pe 2 amul doodh aur
ek packet maggi daal do" → {app, compare, items: [{query (English shop words), amount, unit, brand, count}], restaurant}.
The text never leaves the owner's devices (phone → this laptop → its local model). The chat-task LoRA is switched off
for this call: it was trained for a different job.
"""
from __future__ import annotations

import json
import re
import urllib.request

APPS = ["zepto", "blinkit", "instamart", "minutes", "swiggy", "zomato", "food", "all", "none"]

SCHEMA = {
    "type": "object",
    "properties": {
        "shopping": {"type": "boolean"},
        "compare": {"type": "boolean"},
        "app": {"type": "string", "enum": APPS},
        "restaurant": {"type": ["string", "null"]},
        "items": {"type": "array", "maxItems": 8, "items": {
            "type": "object",
            "properties": {
                "query": {"type": "string"},
                "amount": {"type": ["number", "null"]},
                "unit": {"type": ["string", "null"], "enum": ["g", "ml", "pc", None]},
                "brand": {"type": ["string", "null"]},
                "count": {"type": "integer"},
            },
            "required": ["query", "amount", "unit", "brand", "count"],
        }},
    },
    "required": ["shopping", "compare", "app", "restaurant", "items"],
}

SYSTEM = """You turn the owner's shopping request (English, Hinglish or Hindi in Devanagari) into JSON for a shopping assistant.
- shopping: false if this is not about buying groceries/food or checking their prices.
- compare: true if they only ask prices / which is cheapest / how much (kitne ka, kitna, daam, rate, sasta kahan, कितने का, दाम, सबसे सस्ता); false if they want it bought or put in the cart (mangao, mangwa do, le aao, kharid lo, order karo, daal do, add karo, chahiye, मंगाओ, खरीदो).
- app: zepto, blinkit, instamart (Swiggy Instamart), minutes (Flipkart Minutes), swiggy (Swiggy FOOD, restaurant dishes), zomato (Zomato, restaurant dishes), food (a restaurant dish — biryani, dosa, paneer butter masala, pizza — with no app named, or "swiggy ya zomato": whichever of the two is cheaper), all (every grocery app, or "sab jagah", or no app named while comparing prices), none (buying with no app named).
- items: each thing to buy. query = the product as an Indian grocery app would name it IN ENGLISH (doodh -> milk, chini/shakkar -> sugar, namak -> salt, lal mirch -> red chilli powder when it is a powder, haldi -> turmeric powder, dhaniya powder -> coriander powder, jeera -> cumin, atta -> atta, chawal -> rice, dal stays dal with its kind (toor dal, moong dal), tel -> oil (sarson ka tel -> mustard oil), makhan -> butter, dahi -> curd, anda -> eggs, pyaz/pyaaz -> onion, aloo -> potato, tamatar -> tomato, safed matar -> white peas, kala chana -> black chana, sabun -> soap). Keep brand words out of query.
- amount + unit: pack size in g / ml / pc. Always convert: 1 kg = ek kilo = 1000 g, 2 kg = 2000 g, 5 kg = 5000 g,
  aadha kilo = 500 g, pav/paav kilo = 250 g, 1 litre = 1000 ml, aadha litre = 500 ml, 6 ande = 6 pc; null if not said.
- brand: only if the owner named one (amul, aashirvaad, tata...), else null.
- count: how many packs (do = 2, teen = 3, char = 4, ek/one = 1); default 1.
- restaurant: for swiggy, zomato or food only, the restaurant named, else null.
Reply with the JSON only."""

EXAMPLES = [
    ("zepto se aadha kilo safed matar mangwa do",
     {"shopping": True, "compare": False, "app": "zepto", "restaurant": None,
      "items": [{"query": "white peas", "amount": 500, "unit": "g", "brand": None, "count": 1}]}),
    ("सबसे सस्ता लाल मिर्च पाउडर कहाँ मिलेगा 100 ग्राम",
     {"shopping": True, "compare": True, "app": "all", "restaurant": None,
      "items": [{"query": "red chilli powder", "amount": 100, "unit": "g", "brand": None, "count": 1}]}),
    ("blinkit pe 2 amul doodh aadha litre aur ek kilo chini daal do",
     {"shopping": True, "compare": False, "app": "blinkit", "restaurant": None,
      "items": [{"query": "milk", "amount": 500, "unit": "ml", "brand": "amul", "count": 2},
                {"query": "sugar", "amount": 1000, "unit": "g", "brand": None, "count": 1}]}),
    ("kal meeting hai yaad dila dena",
     {"shopping": False, "compare": False, "app": "none", "restaurant": None, "items": []}),
]


# restaurant dishes: with no shop named these go to the cheaper of Swiggy / Zomato, not the grocery apps
DISH = re.compile(r"\b(biryani|biriyani|butter masala|tikka masala|masala dosa|dosa|idli|vada|uttapam|naan|roti|paratha|kulcha|"
                  r"fried rice|hakka noodles|manchurian|momos?|pizza|burger|shawarma|kathi roll|(?:egg|paneer|chicken|veg) roll|"
                  r"thali|kebab|tandoori|tikka|pav bhaji|chole bhature|dal makhani|korma|chaap|chowmein|french fries)\b|बिरयानी|डोसा|इडली|नान|पिज़्ज़ा|पिज्जा|बर्गर|मोमो|थाली|पाव भाजी")
# …unless it's clearly a grocery pack (biryani masala, dosa batter, frozen naan, pizza base)
# "1 kg", "2 kilo", "1.5 litre", "500 gm": the size the owner actually said. The model's unit list has only g/ml/pc and
# it sometimes writes "1 kg" as 1 g; the words decide.
_SAID_SIZE = re.compile(r"(\d+(?:\.\d+)?)\s*(kilograms?|kilos?|kgs?|grams?|gms?|gm|g|litres?|liters?|ltrs?|l|ml)\b", re.I)


def said_sizes(text: str) -> list:
    out = []
    for n, u in _SAID_SIZE.findall(text or ""):
        v = float(n); u = u.lower()
        if u.startswith(("kilo", "kg")):
            out.append([v * 1000, "g"])
        elif u.startswith(("gram", "gm")) or u == "g":
            out.append([v, "g"])
        elif u.startswith(("litre", "liter", "ltr")) or u == "l":
            out.append([v * 1000, "ml"])
        elif u == "ml":
            out.append([v, "ml"])
    return out


def fix_sizes(items: list, text: str) -> list:
    """An item whose size is a bare number the owner said in kg/litres (1 g for "1 kg") gets the real size."""
    said = said_sizes(text)
    for it in items:
        s = it.get("size")
        if not s or not said:
            continue
        a, u = s
        if [float(a), u] in said:  # the owner really said this size ("2 g saffron" next to "2 kg atta")
            continue
        for sa, su in said:
            if su == u and a * 1000 == sa:
                it["size"] = [sa, su]
                break
    return items


GROCERY_WORDS = re.compile(r"\b(masala powder|biryani masala|batter|mix|frozen|base|sauce|premix|ready to cook|instant|packet|pack|kg|gram|grams|g|ml|litre)\b|\d+\s*(g|kg|ml)\b")


def is_dish(text: str) -> bool:
    t = text.lower()
    return bool(DISH.search(t)) and not GROCERY_WORDS.search(t)


def _messages(text: str) -> list:
    msgs = [{"role": "system", "content": SYSTEM}]
    for q, a in EXAMPLES:
        msgs += [{"role": "user", "content": q}, {"role": "assistant", "content": json.dumps(a, ensure_ascii=False)}]
    return msgs + [{"role": "user", "content": text}]


def clean(raw: dict) -> dict | None:
    """Validate the model's JSON; None when it isn't a usable shopping request."""
    if not isinstance(raw, dict) or not raw.get("shopping"):
        return None
    app = raw.get("app") if raw.get("app") in APPS else "none"
    items = []
    for it in (raw.get("items") or [])[:8]:
        if not isinstance(it, dict):
            continue
        q = re.sub(r"\s+", " ", str(it.get("query") or "")).strip().lower()[:80]
        if not q or not re.search(r"[a-z]", q):
            continue
        size = None
        try:
            amt = float(it.get("amount")) if it.get("amount") is not None else None
        except (TypeError, ValueError):
            amt = None
        if amt and amt > 0 and it.get("unit") in ("g", "ml", "pc"):
            size = [amt, it["unit"]]
        brand = str(it.get("brand")).strip().lower()[:30] if it.get("brand") else None
        try:
            count = max(1, min(20, int(it.get("count") or 1)))
        except (TypeError, ValueError):
            count = 1
        items.append({"query": (brand + " " + q) if brand and brand not in q else q, "size": size, "brand": brand, "count": count})
    if not items:
        return None
    compare = bool(raw.get("compare"))
    if app in ("none", "all") and is_dish(" ".join(i["query"] for i in items)):
        app = "food"
    if app == "none":
        app = "all" if compare else "none"
    rest = str(raw.get("restaurant")).strip().lower()[:60] if raw.get("restaurant") and app in ("swiggy", "zomato", "food") else None
    if rest:
        for i in items:
            i["restaurant"] = rest
            i["size"] = None
    return {"app": app, "compare": compare, "items": items}


def parse(llm_url: str, text: str, timeout: float = 40) -> dict | None:
    body = json.dumps({
        "messages": _messages(text[:400]), "temperature": 0, "max_tokens": 400,
        "chat_template_kwargs": {"enable_thinking": False},
        "lora": [{"id": 0, "scale": 0.0}, {"id": 1, "scale": 0.0}],   # plain model: the chat-task adapter is for another job
        "response_format": {"type": "json_schema", "json_schema": {"name": "shop", "schema": SCHEMA}},
    }).encode()
    req = urllib.request.Request(llm_url.rstrip("/") + "/v1/chat/completions", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        out = json.loads(r.read())["choices"][0]["message"]["content"]
    try:
        res = clean(json.loads(out))
    except ValueError:
        return None
    if res:
        fix_sizes(res.get("items") or [], text)
    return res
