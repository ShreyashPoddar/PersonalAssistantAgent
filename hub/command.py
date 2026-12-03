"""The command brain: what the owner means, from any phrasing (English, Hinglish, Hindi in either script).

The phone sends every typed/spoken command here first (laptop reachable); the laptop's model returns ONE action as
JSON. The phone runs it with its existing handlers; "other" (and anything it can't run) falls back to the phone's own
rules and then the web assistant. Text stays on the owner's devices (phone -> this laptop -> its local model); the
chat-task LoRA is switched off for this call.
"""
from __future__ import annotations

import json
import re
import urllib.request

INTENTS = ["task_add", "task_complete", "task_delete", "tasks_delete_all", "tasks_complete_all", "tasks_list",
           "shop_buy", "shop_compare", "shop_add_compared", "shop_order_cod", "alarm", "message", "call", "email",
           "web_question", "ask_phone", "ai_call", "ring_me", "remember", "forget", "recall", "ai_calls_allow", "other"]
APPS = ["zepto", "blinkit", "instamart", "minutes", "swiggy", "zomato", "food", "all", "none"]

SCHEMA = {
    "type": "object",
    "properties": {
        "intent": {"type": "string", "enum": INTENTS},
        "title": {"type": ["string", "null"]},          # task title (English, short) / alarm label
        "when": {"type": ["string", "null"]},           # "YYYY-MM-DD HH:MM" (24 h) or "YYYY-MM-DD", resolved from Now
        "scope": {"type": ["string", "null"], "enum": ["all", "chat", "today", None]},
        "app": {"type": "string", "enum": APPS},
        "restaurant": {"type": ["string", "null"]},
        "items": {"type": "array", "maxItems": 8, "items": {
            "type": "object",
            "properties": {"query": {"type": "string"}, "amount": {"type": ["number", "null"]},
                           "unit": {"type": ["string", "null"], "enum": ["g", "ml", "pc", None]},
                           "brand": {"type": ["string", "null"]}, "count": {"type": "integer"}},
            "required": ["query", "amount", "unit", "brand", "count"]}},
        "contact": {"type": ["string", "null"]},
        "body": {"type": ["string", "null"]},
    },
    # only intent is required: the model leaves out fields that don't apply (all-null JSON was ~70 output tokens,
    # most of /command's time); _full() fills the defaults back in.
    "required": ["intent"],
}

SYSTEM = """You are the command understanding of the owner's phone assistant (PAA). The owner speaks English, Hinglish or Hindi.
Return ONE action as JSON. Leave out fields that don't apply.

intents:
- task_add: remember / remind / add a to-do ("kal 5 baje doctor appointment yaad dilana", "add buy milk to my tasks"). title = short English task; when = date/time if said.
- task_complete: one task is done ("doodh wala kaam ho gaya", "mark the report as done"). title = which task.
- task_delete: remove/cancel ONE task or reminder ("delete the dentist task", "cancel my call mom reminder" — a reminder
  ABOUT calling is a task, not a call).
- tasks_delete_all: remove/clear ALL tasks ("remove all tasks", "saare tasks hata do", "clear my list"). scope = "chat" if only the ones from chats/WhatsApp, "today" if only today's, else "all".
- tasks_complete_all: mark all done ("sab kaam ho gaye").
- tasks_list: what's pending / today's agenda ("aaj kya kya karna hai", "show my tasks"). when = the day asked about, if any.
- ask_phone: a question about the owner's OWN data on the phone: messages/chats/WhatsApp/SMS (what did X say, who
  messaged, kisne bola), calls, payments and spending details, who owes whom, saved notes, plans agreed in chats
  ("Rahul ne trip ke baare mein kya bola?", "when is the project deadline someone told me", "maine kal kisko paise bheje").
  Not for general knowledge (that's web_question) and not for listing tasks (tasks_list).
- shop_buy: buy groceries / food, put in cart (mangao, mangwa do, le aao, order karo, get, buy). app as named (zepto, blinkit, instamart = Swiggy Instamart, minutes = Flipkart Minutes, swiggy = Swiggy FOOD from restaurants, zomato = Zomato food from restaurants, food = a restaurant dish (biryani, dosa, pizza...) with no app named, or "swiggy ya zomato", all = every grocery app / sab jagah / cheapest anywhere, none = no app named).
- shop_compare: only asking prices / where it's cheapest / how much (kitne ka, daam, sasta kahan, price of, compare). app all unless one is named.
- shop_add_compared: "add it", "haan add karo", "cart me daal do" right after a price comparison.
- shop_order_cod: place the order with cash on delivery ("order it cash on delivery", "COD se order kar do"). app if named.
- alarm: alarm / timer / wake me up ("subah 6 baje utha dena"). when = the time; title = label.
- message: send a WhatsApp/SMS ("Rahul ko bolo main late hoon"). contact; body = the exact message to send, written as the
  owner would write it TO that person, in the owner's language/script: keep the owner's own words when they dictated
  them; turn instructions into the message itself ("wish him happy birthday" → "Happy birthday Rahul! 🎉", "ask if
  she's coming tonight" → "Are you coming tonight?", "usse pucho kal free hai kya" → "Kal free ho kya?"; "tell her I'll call her later" → "I'll call you later").
  Address the person directly (him/her/use → you/aap/tum). Never add facts.
- call: a normal phone call that the OWNER will talk on himself ("call Rahul", "papa ko phone lagao"). contact.
- ai_call: PAA (an AI) should phone someone and talk FOR the owner — the command says what to tell/ask/do on the call
  ("call Rahul and tell him I'm late", "call the shop and ask if they're open", "Stuti di ko call karke bolo main aa
  raha hoon", "call di and introduce yourself"). contact = who; body = what PAA should say/ask/do, in the owner's words.
- ring_me: PAA should call/ring the OWNER himself at a time ("call me at 7 and remind me to study", "wake me up at 6
  by calling", "mujhe 9 baje call karke yaad dilana", "mujhe kal subah 6 baje call karke uthana"). when = the time;
  title = what to remind him of (or "Wake up").
- remember: store a personal fact about the owner, not a to-do ("remember that my wifi password is …", "yaad rakhna
  mera roll number 42 hai", "remember my bike number is …"). body = the fact, as told.
- forget: delete a stored fact ("forget my wifi password"). body = which fact.
- recall: what PAA remembers about something the owner told it ("what do you remember about my bike", "mera roll
  number kya hai?"). body = the topic.
- ai_calls_allow: allow/stop AI calls to someone or everyone ("allow AI calls to Rahul", "stop AI calls to everyone").
  contact = name or "everyone"; body = "allow" or "stop".
- email: write an email. contact (address or name), body.
- web_question: general knowledge, news, weather, facts, explanations.
- other: anything else (app settings, chit-chat with PAA, unclear).
Shopping items: query = product as an Indian grocery app names it, in English (doodh -> milk, chini -> sugar, lal mirch powder -> red chilli powder, haldi -> turmeric powder, pyaz -> onion, aloo -> potato, anda -> eggs, dahi -> curd, makhan -> butter, safed matar -> white peas, kabuli chana -> kabuli chana); leave out words like "wherever it's cheapest". amount+unit = pack size in g / ml / pc, always converted (1 kg = ek kilo = 1000 g, 2 kg = 2000 g, aadha kilo = 500 g, pav kilo = 250 g, 1 litre = 1000 ml, 6 ande = 6 pc); brand only if named; count = number of packs (do = 2).
Times: resolve against Now (given) into "YYYY-MM-DD HH:MM" (24 h); "kal" = tomorrow unless clearly past; "subah" morning, "shaam" evening, "raat" night."""

EXAMPLES = [
    ("Now: Monday 2026-11-30 18:00\nCommand: remove all tasks",
     {"intent": "tasks_delete_all", "scope": "all"}),
    ("Now: Monday 2026-11-30 18:00\nCommand: kal subah 9 baje dentist appointment yaad dilana",
     {"intent": "task_add", "title": "Dentist appointment", "when": "2026-12-01 09:00"}),
    ("Now: Monday 2026-11-30 18:00\nCommand: find kabuli chana 500 grams on all apps wherever it's cheapest",
     {"intent": "shop_compare", "app": "all", "items": [{"query": "kabuli chana", "amount": 500, "unit": "g", "brand": None, "count": 1}]}),
    ("Now: Monday 2026-11-30 18:00\nCommand: blinkit se 2 amul doodh aadha litre mangao",
     {"intent": "shop_buy", "app": "blinkit", "items": [{"query": "milk", "amount": 500, "unit": "ml", "brand": "amul", "count": 2}]}),
    ("Now: Monday 2026-11-30 18:00\nCommand: Rahul ko bolo main 10 minute late hoon",
     {"intent": "message", "contact": "Rahul", "body": "main 10 minute late hoon"}),
    ("Now: Monday 2026-11-30 18:00\nCommand: text Priya and ask if she reached home",
     {"intent": "message", "contact": "Priya", "body": "Did you reach home?"}),
    ("Now: Monday 2026-11-30 18:00\nCommand: aaj mausam kaisa hai",
     {"intent": "web_question"}),
    ("Now: Monday 2026-11-30 18:00\nCommand: Rahul ne trip ke baare mein kya bola tha?",
     {"intent": "ask_phone"}),
    ("Now: Monday 2026-11-30 18:00\nCommand: call Stuti di and ask if she's coming for dinner",
     {"intent": "ai_call", "contact": "Stuti di", "body": "ask if she's coming for dinner"}),
    ("Now: Monday 2026-11-30 18:00\nCommand: call me at 7 and remind me to study",
     {"intent": "ring_me", "title": "Study", "when": "2026-11-30 19:00"}),
    ("Now: Monday 2026-11-30 18:00\nCommand: remember that my locker code is 4412",
     {"intent": "remember", "body": "my locker code is 4412"}),
    ("Now: Monday 2026-11-30 18:00\nCommand: call papa",
     {"intent": "call", "contact": "papa"}),
]


def _full(d: dict) -> dict:
    base = {"intent": "other", "title": None, "when": None, "scope": None, "app": "none", "restaurant": None,
            "items": [], "contact": None, "body": None}
    base.update(d)
    return base


def messages(text: str, now: str) -> list:
    msgs = [{"role": "system", "content": SYSTEM}]
    for q, a in EXAMPLES:
        msgs += [{"role": "user", "content": q}, {"role": "assistant", "content": json.dumps(a, ensure_ascii=False, separators=(",", ":"))}]
    return msgs + [{"role": "user", "content": f"Now: {now}\nCommand: {text}"}]


def clean(raw: dict) -> dict:
    """Validated action; anything odd becomes intent "other" (the phone then uses its own rules)."""
    if not isinstance(raw, dict) or raw.get("intent") not in INTENTS:
        return _full({})
    out = _full({k: raw.get(k) for k in ("intent", "title", "when", "scope", "app", "restaurant", "contact", "body")})
    if out["app"] not in APPS:
        out["app"] = "none"
    for k in ("title", "contact", "body", "restaurant"):
        out[k] = str(out[k]).strip()[:200] if out[k] else None
    if out["when"] and not re.match(r"^\d{4}-\d{2}-\d{2}( \d{2}:\d{2})?$", str(out["when"])):
        out["when"] = None
    items = []
    for it in (raw.get("items") or [])[:8]:
        q = re.sub(r"\s+", " ", str(it.get("query") or "")).strip().lower()[:80]
        if not q:
            continue
        try:
            amt = float(it["amount"]) if it.get("amount") is not None else None
        except (TypeError, ValueError):
            amt = None
        size = [amt, it["unit"]] if amt and amt > 0 and it.get("unit") in ("g", "ml", "pc") else None
        brand = str(it["brand"]).strip().lower()[:30] if it.get("brand") else None
        try:
            count = max(1, min(20, int(it.get("count") or 1)))
        except (TypeError, ValueError):
            count = 1
        items.append({"query": (brand + " " + q) if brand and brand not in q else q, "size": size, "brand": brand, "count": count})
    out["items"] = items
    if out["intent"] in ("shop_buy", "shop_compare") and not items:
        out["intent"] = "other"
    if out["intent"] == "shop_compare" and out["app"] == "none":
        out["app"] = "all"
    if out["intent"] == "shop_buy" and out["app"] == "none":
        out["app"] = "all"   # buying with no shop named: the cheapest of all grocery shops
    return out


def understand(llm_url: str, text: str, now: str, timeout: float = 30) -> dict:
    body = json.dumps({
        "messages": messages(text[:400], now), "temperature": 0, "max_tokens": 400,
        "chat_template_kwargs": {"enable_thinking": False},
        "lora": [{"id": 0, "scale": 0.0}],   # plain model: the chat-task adapter is for another job
        "response_format": {"type": "json_schema", "json_schema": {"name": "command", "schema": SCHEMA}},
    }).encode()
    req = urllib.request.Request(llm_url.rstrip("/") + "/v1/chat/completions", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        out = json.loads(r.read())["choices"][0]["message"]["content"]
    try:
        return fix(clean(json.loads(out)), text)
    except ValueError:
        return _full({})


_NAMED = [("instamart", "instamart"), ("इंस्टामार्ट", "instamart"), ("flipkart", "minutes"), ("minutes", "minutes"),
          ("zomato", "zomato"), ("ज़ोमैटो", "zomato"), ("जोमैटो", "zomato"), ("zepto", "zepto"), ("ज़ेप्टो", "zepto"), ("जेप्टो", "zepto"), ("blinkit", "blinkit"), ("ब्लिंकिट", "blinkit")]
_BUY = re.compile(r"\b(get|buy|order|mangao|mangwa|mangwado|le aao|le ao|kharid|khareed|daal do|add)\b|मंगा|मँगा|खरीद|ख़रीद")


def fix(out: dict, text: str) -> dict:
    """Rules where the words are unambiguous: a named shop wins (instamart is never Swiggy food), and a buy verb means
    buy even when it ends in "wherever it's cheapest"."""
    t = text.lower()
    # "call me now" isn't a wake-up call: only say "Wake up" when he asked to be woken
    if out["intent"] == "ring_me" and (out.get("title") or "").strip().lower() == "wake up" and \
            not re.search(r"\b(wake|utha\w*|jaga\w*|uthna)\b", t):
        out["title"] = None
    if out.get("items"):
        import shop_parse
        shop_parse.fix_sizes(out["items"], text)
    if out["intent"] in ("shop_buy", "shop_compare", "shop_order_cod"):
        named = next((app for w, app in _NAMED if w in t), None)
        if not named and out["app"] in ("none", "all") and out["intent"] != "shop_order_cod":
            import shop_parse
            if shop_parse.is_dish(text) and not re.search(r"\b(all apps|sab apps|sab jagah|grocery)\b", t):
                out["app"] = "food"
        if named == "zomato" and ("swiggy" in t or "स्विगी" in t):
            out["app"] = named = "food"   # "swiggy ya zomato": the cheaper of the two
        if named and not (out["app"] == "swiggy" and named != "instamart" and "swiggy" in t):
            out["app"] = named
        if out["intent"] == "shop_compare" and _BUY.search(t) and not re.search(r"\b(price|rate|kitne|kitna|how much|compare|daam)\b|कितने|दाम", t):
            out["intent"] = "shop_buy"
    return out
