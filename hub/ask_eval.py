"""Ask-my-phone answer check on MADE-UP records (no real data): does a model answer from the records, in the
question's language, and admit when the answer isn't there?
    python hub/ask_eval.py --llm http://127.0.0.1:8081 [--timeout 120]
"""
from __future__ import annotations

import argparse
import re
import sys
import time

import ask

NOW = "Tuesday 2026-12-01 18:00"
RECORDS = [
    {"src": "chats", "when": "Sun 29 Nov 8:10 PM", "title": "Rahul", "text": "Rahul: bhai goa trip ke tickets book kar liye, 12 Dec ko subah 6 baje ki train hai"},
    {"src": "chats", "when": "Mon 30 Nov 9:02 PM", "title": "Hackstreet Boys", "text": "Amit: kal 5 baje lab mein meeting hai, laptop le aana"},
    {"src": "chats", "when": "Tue 1 Dec 10:15 AM", "title": "मम्मी", "text": "मम्मी: शाम को आते समय दूध और ब्रेड ले आना"},
    {"src": "money", "when": "Mon 30 Nov 1:20 PM", "title": "RAHUL K", "text": "paid ₹1500.0 via UPI (Travel)"},
    {"src": "money", "when": "Tue 1 Dec 12:00 PM", "title": "Priya", "text": "Priya owes you ₹300"},
    {"src": "calls", "when": "Mon 30 Nov 7:45 PM", "title": "Papa", "text": "missed call, 0 min 0 s"},
    {"src": "calls", "when": "Mon 30 Nov 8:05 PM", "title": "Papa", "text": "outgoing call, 4 min 12 s"},
    {"src": "tasks", "when": "Mon 30 Nov 9:03 PM", "title": "task from WhatsApp", "text": "Lab meeting (due Tue 1 Dec 5:00 PM), pending"},
    {"src": "sms", "when": "Tue 1 Dec 9:30 AM", "title": "from AX-SWIGGY", "text": "Your order from Behrouz Biryani is out for delivery"},
    {"src": "memory", "when": "Tue 1 Dec 6:00 PM", "title": "General", "text": "My bike is parked in slot B4"},
]

# (question, words that must all be in the answer (any of the alternatives), language)
CASES = [
    ("When is my goa train?", [["12 dec", "12 december", "december 12"], ["6"]], "english"),
    ("Rahul ne trip ke baare mein kya bola?", [["goa"], ["12"]], "hinglish"),
    ("kal maine kisko paise bheje the?", [["rahul"], ["1500", "1,500"]], "hinglish"),
    ("मम्मी ने क्या लाने को कहा?", [["दूध"], ["ब्रेड"]], "hindi"),
    ("Did papa call me yesterday?", [["missed"], ["4 min", "called him back", "you called", "outgoing"]], "english"),
    ("lab meeting kitne baje hai?", [["5"]], "hinglish"),
    ("Who owes me money?", [["priya"], ["300"]], "english"),
    ("where is my bike parked", [["b4"]], "english"),
    ("Which restaurant is my swiggy order from?", [["behrouz"]], "english"),
    ("Did Neha send me the notes?", [["no ", "not ", "couldn't", "don't", "nothing", "no record", "isn't"]], "english"),
    ("क्या अमित ने मीटिंग के बारे में कुछ कहा?", [["5"], ["लैब", "lab"]], "hindi"),
    ("meeting mein kya le jaana hai?", [["laptop"]], "hinglish"),
]

_DEV = re.compile(r"[ऀ-ॿ]")


def lang_ok(answer: str, want: str) -> bool:
    dev = len(_DEV.findall(answer)) > 0.3 * max(1, len(re.findall(r"\w", answer)))
    return dev if want == "hindi" else not dev


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--llm", default="http://127.0.0.1:8081")
    ap.add_argument("--timeout", type=float, default=60)
    a = ap.parse_args()
    sys.stdout.reconfigure(encoding="utf-8")
    facts = langs = 0
    t0 = time.time()
    for q, need, lang in CASES:
        try:
            ans = ask.answer(a.llm, q, NOW, RECORDS, timeout=a.timeout)
        except Exception as e:
            ans = f"(error {type(e).__name__})"
        low = ans.lower()
        f = all(any(alt in low for alt in group) for group in need)
        lg = lang_ok(ans, lang)
        facts += f
        langs += lg
        print(f"{'OK ' if f else 'BAD'} {'lang' if lg else 'LANG'}  {q}  ->  {ans[:160]!r}")
    n = len(CASES)
    print(f"facts {facts}/{n}, language {langs}/{n}, {round((time.time() - t0) / n, 1)} s each")


if __name__ == "__main__":
    main()
