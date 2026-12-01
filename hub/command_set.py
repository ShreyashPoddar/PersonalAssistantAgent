"""Command-understanding test set (made-up commands, no personal data) + scorer for hub/command.py.

    cd hub && python command_set.py [--llm http://127.0.0.1:8081]

Each case: (command, expected) where expected holds the intent and any fields that must match:
scope/app exactly, "q" = a word that must be in the first item's query, "count", "day" = the date part of `when`
(relative to NOW), "has" = fields that must be non-empty.
"""
from __future__ import annotations

import argparse
import json
import sys
import time

NOW = "Monday 2026-11-30 18:00"
TOM = "2026-12-01"

CASES = [
    # ── tasks: bulk ──
    ("remove all tasks", {"intent": "tasks_delete_all", "scope": "all"}),
    ("delete all my tasks", {"intent": "tasks_delete_all", "scope": "all"}),
    ("clear my to-do list", {"intent": "tasks_delete_all"}),
    ("saare tasks hata do", {"intent": "tasks_delete_all", "scope": "all"}),
    ("sab tasks delete kar do", {"intent": "tasks_delete_all"}),
    ("whatsapp wale saare tasks hata do", {"intent": "tasks_delete_all", "scope": "chat"}),
    ("remove all the tasks that came from chats", {"intent": "tasks_delete_all", "scope": "chat"}),
    ("सारे टास्क हटा दो", {"intent": "tasks_delete_all"}),
    ("mark everything as done", {"intent": "tasks_complete_all"}),
    ("sab kaam ho gaye", {"intent": "tasks_complete_all"}),
    ("all tasks completed", {"intent": "tasks_complete_all"}),
    # ── tasks: one ──
    ("remind me to call mom at 8 pm", {"intent": "task_add", "has": ["title", "when"], "day": "2026-11-30"}),
    ("kal subah 7 baje gym jaana hai yaad dila dena", {"intent": "task_add", "day": TOM}),
    ("add buy milk to my tasks", {"intent": "task_add", "has": ["title"]}),
    ("tomorrow submit the assignment", {"intent": "task_add", "day": TOM}),
    ("parso project report bhejni hai", {"intent": "task_add", "day": "2026-12-02"}),
    ("कल शाम 6 बजे मीटिंग है याद दिलाना", {"intent": "task_add", "day": TOM}),
    ("note that I have to pay the electricity bill on friday", {"intent": "task_add", "day": "2026-12-04"}),
    ("I need to renew my passport next week", {"intent": "task_add", "has": ["title"]}),
    ("remind me in 30 minutes to take the clothes out", {"intent": "task_add", "has": ["when"]}),
    ("doodh wala kaam ho gaya", {"intent": "task_complete", "has": ["title"]}),
    ("mark the report task as done", {"intent": "task_complete", "has": ["title"]}),
    ("I finished the assignment", {"intent": "task_complete"}),
    ("dentist wala task hata do", {"intent": "task_delete", "has": ["title"]}),
    ("delete the reminder about the gym", {"intent": "task_delete", "has": ["title"]}),
    ("cancel my call mom reminder", {"intent": "task_delete"}),
    ("what do I have today", {"intent": "tasks_list"}),
    ("aaj kya kya karna hai", {"intent": "tasks_list"}),
    ("show my pending tasks", {"intent": "tasks_list"}),
    ("kal ka schedule batao", {"intent": "tasks_list", "day": TOM}),
    ("आज के काम बताओ", {"intent": "tasks_list"}),
    ("anything due tomorrow?", {"intent": "tasks_list", "day": TOM}),
    # ── shopping: buy ──
    ("get red chilli powder 100g on blinkit", {"intent": "shop_buy", "app": "blinkit", "q": "chilli"}),
    ("order aashirvaad atta 5 kg from zepto", {"intent": "shop_buy", "app": "zepto", "q": "atta"}),
    ("zepto se aadha kilo safed matar mangwa do", {"intent": "shop_buy", "app": "zepto", "q": "peas"}),
    ("blinkit pe 2 amul doodh aadha litre mangao", {"intent": "shop_buy", "app": "blinkit", "q": "milk", "count": 2}),
    ("instamart se 6 ande aur ek pav paneer mangao", {"intent": "shop_buy", "app": "instamart", "q": "egg"}),
    ("buy onions 1 kg on flipkart minutes", {"intent": "shop_buy", "app": "minutes", "q": "onion"}),
    ("teen packet maggi le aao", {"intent": "shop_buy", "q": "maggi", "count": 3}),
    ("get me 2 kg sugar wherever it is cheapest", {"intent": "shop_buy", "app": "all", "q": "sugar"}),
    ("sab jagah se sasta wala 1 litre sarson ka tel mangao", {"intent": "shop_buy", "app": "all", "q": "oil"}),
    ("ज़ेप्टो से एक किलो चीनी मंगाओ", {"intent": "shop_buy", "app": "zepto", "q": "sugar"}),
    ("swiggy pe behrouz se chicken biryani mangao", {"intent": "shop_buy", "app": "swiggy", "q": "biryani"}),
    ("order paneer butter masala and 2 butter naan on swiggy", {"intent": "shop_buy", "app": "swiggy", "q": "paneer"}),
    ("zomato se paneer butter masala mangao", {"intent": "shop_buy", "app": "zomato", "q": "paneer"}),
    ("order 2 veg fried rice from zomato", {"intent": "shop_buy", "app": "zomato", "q": "fried rice"}),
    ("ज़ोमैटो से एक मसाला डोसा मंगा दो", {"intent": "shop_buy", "app": "zomato", "q": "dosa"}),
    ("zomato pe biryani kitne ki hai", {"intent": "shop_compare", "app": "zomato", "q": "biryani"}),
    ("swiggy ya zomato jo sasta ho wahan se chicken biryani mangao", {"intent": "shop_buy", "app": "food", "q": "biryani"}),
    ("order a masala dosa from whichever of swiggy or zomato is cheaper", {"intent": "shop_buy", "app": "food", "q": "dosa"}),
    ("ek paneer butter masala aur do butter naan mangwa do", {"intent": "shop_buy", "app": "food", "q": "paneer"}),
    ("स्विगी या ज़ोमैटो से एक वेज बिरयानी मंगाओ", {"intent": "shop_buy", "app": "food", "q": "biryani"}),
    ("add amul butter 100g to my blinkit cart", {"intent": "shop_buy", "app": "blinkit", "q": "butter"}),
    ("I need bread and eggs from instamart", {"intent": "shop_buy", "app": "instamart"}),
    ("put tata salt 1kg in zepto cart", {"intent": "shop_buy", "app": "zepto", "q": "salt"}),
    ("what did rahul say about the trip", {"intent": "ask_phone"}),
    ("kal maine kisko paise bheje the", {"intent": "ask_phone"}),
    ("who messaged me about the project deadline", {"intent": "ask_phone"}),
    ("मम्मी ने आज क्या कहा था", {"intent": "ask_phone"}),
    ("did anyone call me yesterday", {"intent": "ask_phone"}),
    ("hackstreet boys group mein kal kya plan bana", {"intent": "ask_phone"}),
    # ── shopping: compare ──
    ("compare white peas 500 grams on all apps", {"intent": "shop_compare", "app": "all", "q": "peas"}),
    ("find kabuli chana 500 grams on all apps wherever you find cheapest", {"intent": "shop_compare", "app": "all", "q": "chana"}),
    ("what is the price of aashirvaad atta 5 kg", {"intent": "shop_compare", "app": "all", "q": "atta"}),
    ("how much is amul butter 100g on blinkit", {"intent": "shop_compare", "app": "blinkit", "q": "butter"}),
    ("sabse sasta haldi powder kahan milega", {"intent": "shop_compare", "app": "all", "q": "turmeric"}),
    ("1 kg chini kitne ki hai sab apps pe", {"intent": "shop_compare", "app": "all", "q": "sugar"}),
    ("लाल मिर्च पाउडर 100 ग्राम सब जगह कितने का है", {"intent": "shop_compare", "app": "all", "q": "chilli"}),
    ("which app has the cheapest toor dal 1 kg", {"intent": "shop_compare", "app": "all", "q": "dal"}),
    ("check milk prices", {"intent": "shop_compare", "q": "milk"}),
    ("zepto pe maggi ka rate kya hai", {"intent": "shop_compare", "app": "zepto", "q": "maggi"}),
    # ── shopping: follow-ups ──
    ("add it", {"intent": "shop_add_compared"}),
    ("haan add kar do", {"intent": "shop_add_compared"}),
    ("cart me daal do", {"intent": "shop_add_compared"}),
    ("order it cash on delivery", {"intent": "shop_order_cod"}),
    ("COD se order kar do", {"intent": "shop_order_cod"}),
    ("place my blinkit order with cash on delivery", {"intent": "shop_order_cod", "app": "blinkit"}),
    ("cash on delivery pe order karo", {"intent": "shop_order_cod"}),
    # ── alarms ──
    ("wake me up at 6 am", {"intent": "alarm", "has": ["when"]}),
    ("subah 6 baje utha dena", {"intent": "alarm", "day": TOM}),
    ("set an alarm for 7:30 tomorrow", {"intent": "alarm", "day": TOM}),
    ("10 minute ka timer laga do", {"intent": "alarm"}),
    ("सुबह 5 बजे का अलार्म लगा दो", {"intent": "alarm"}),
    # ── messages / calls / email ──
    ("Rahul ko bolo main 10 minute late hoon", {"intent": "message", "has": ["contact", "body"]}),
    ("message mom that I reached home", {"intent": "message", "has": ["contact", "body"]}),
    ("send a whatsapp to Priya saying happy birthday", {"intent": "message", "has": ["contact", "body"]}),
    ("tell Aman the meeting is at 5", {"intent": "message", "has": ["contact", "body"]}),
    ("call papa", {"intent": "call", "has": ["contact"]}),
    ("Rohan ko call karo", {"intent": "call", "has": ["contact"]}),
    ("मम्मी को फोन लगाओ", {"intent": "call", "has": ["contact"]}),
    ("email hr@example.com that I will be on leave tomorrow", {"intent": "email", "has": ["contact", "body"]}),
    # ── web questions ──
    ("aaj mausam kaisa hai", {"intent": "web_question"}),
    ("who won the match yesterday", {"intent": "web_question"}),
    ("what is the capital of australia", {"intent": "web_question"}),
    ("explain how a credit score works", {"intent": "web_question"}),
    ("petrol ka rate kya hai aaj", {"intent": "web_question"}),
    ("नया आईफोन कब लॉन्च होगा", {"intent": "web_question"}),
    # ── other ──
    ("open settings", {"intent": "other"}),
    ("thank you", {"intent": "other"}),
    ("hello how are you", {"intent": "other"}),
]


def score(cases, understand) -> dict:
    ok = 0
    fails = []
    by_intent: dict = {}
    t0 = time.time()
    for text, exp in cases:
        got = understand(text)
        bad = []
        if got["intent"] != exp["intent"]:
            bad.append(f"intent {got['intent']}")
        else:
            for k in ("scope", "app"):
                if k in exp and got.get(k) != exp[k]:
                    bad.append(f"{k} {got.get(k)}")
            if "q" in exp and not (got["items"] and exp["q"] in got["items"][0]["query"]):
                bad.append(f"item {got['items'][0]['query'] if got['items'] else None}")
            if "count" in exp and not (got["items"] and got["items"][0]["count"] == exp["count"]):
                bad.append("count")
            if "day" in exp and not (got.get("when") or "").startswith(exp["day"]):
                bad.append(f"when {got.get('when')}")
            for k in exp.get("has", []):
                if not got.get(k):
                    bad.append(f"no {k}")
        s = by_intent.setdefault(exp["intent"], [0, 0])
        s[1] += 1
        if bad:
            fails.append((text, exp["intent"], bad))
        else:
            ok += 1
            s[0] += 1
    return {"ok": ok, "n": len(cases), "secs_each": round((time.time() - t0) / len(cases), 2), "by_intent": by_intent, "fails": fails}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--llm", default="http://127.0.0.1:8081")
    a = ap.parse_args()
    import command
    r = score(CASES, lambda t: command.understand(a.llm, t, NOW))
    sys.stdout.reconfigure(encoding="utf-8")
    print(f"{r['ok']}/{r['n']} right, {r['secs_each']} s each")
    for k, (g, n) in sorted(r["by_intent"].items()):
        print(f"  {k:20s} {g}/{n}")
    for text, intent, bad in r["fails"]:
        print(f"  MISS [{intent}] {text!r}: {', '.join(bad)}")


if __name__ == "__main__":
    main()
