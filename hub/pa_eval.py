"""End-to-end test of PA's owner brain (pa_turn) on multi-turn chats, scored on what actually changed in the app.
A fake phone runs the tools the way the app does. Scenarios start from the owner's real PA chat failures.

    python pa_eval.py [--llm http://127.0.0.1:8081] [-k name] [-v]
"""
from __future__ import annotations

import argparse
import copy
import json
import re
import sys
import time

import pa_turn

NOW = "Sunday 2026-12-06 10:00"

BASE = {
    "payments": [
        {"id": "p1", "date": "2026-12-05 18:54", "amount": 7500, "direction": "DEBIT", "who": "919800000001 Axis Bank", "contact": "Ramesh Cook", "category": "", "note": "", "sms": "Rs.7500.00 debited from A/c XX4411 to VPA 919800000001@axl UPI Ref 4321"},
        {"id": "p2", "date": "2026-12-05 17:20", "amount": 1298, "direction": "DEBIT", "who": "919800000001 Axis Bank", "contact": "Ramesh Cook", "category": "", "note": "", "sms": "Rs.1298.00 debited from A/c XX4411 to VPA 919800000001@axl UPI Ref 4300"},
        {"id": "p3", "date": "2026-12-05 13:40", "amount": 249, "direction": "DEBIT", "who": "SWIGGY", "category": "Food", "note": "", "sms": "Rs.249 paid to Swiggy"},
        {"id": "p4", "date": "2026-12-04 09:10", "amount": 500, "direction": "CREDIT", "who": "PRAVEEN K", "category": "", "note": "", "sms": "Rs.500 credited from PRAVEEN K"},
        {"id": "p5", "date": "2026-12-03 20:05", "amount": 120, "direction": "DEBIT", "who": "RAPIDO", "category": "Travel", "note": "", "sms": "Rs.120 paid to Rapido"},
    ],
    "tasks": [
        {"id": "252", "title": "To wake up at 1106", "due": "2026-12-06 11:06"},
        {"id": "260", "title": "Submit DSP lab record", "due": "2026-12-08 09:00"},
        {"id": "261", "title": "Call mom", "due": "2026-12-06 19:00"},
    ],
    "ious": [{"id": "5", "person": "Naman", "amount": 300, "direction": "OWED_TO_ME", "note": "movie"}],
    "notes": [{"id": "6", "text": "I study BTech ECE at SRM"}],
    "settings": [
        {"key": "alarms", "title": "Alarms ring and call", "on": True},
        {"key": "wake_word", "title": "Wake word Oyee PA", "on": True},
        {"key": "group_replies", "title": "PA replies in WhatsApp groups", "on": False},
        {"key": "pa_replies", "title": "Answer WhatsApp messages that start with PA", "on": True},
    ],
}


PICKS = {"edit_payment", "delete_payment", "edit_task", "complete_task", "delete_task", "settle_iou", "forget"}


class Phone:
    """The app's tools on fake data (same rules as the Kotlin side)."""

    def __init__(self, data: dict):
        self.d = copy.deepcopy(data)
        self.undo: list = []
        self.wrote = False
        self.handoff: str | None = None

    def snapshot(self) -> dict:
        return {"recent_payments": [{k: p[k] for k in ("id", "date", "amount", "direction", "who", "contact", "category", "note") if k in p}
                                    for p in self.d["payments"][:15]],
                "tasks": self.d["tasks"][:15]}

    @staticmethod
    def _match(item: dict, text: str | None) -> bool:
        if not text:
            return True
        hay = json.dumps(item, ensure_ascii=False).lower()
        return any(w in hay for w in re.findall(r"\w+", text.lower()) if len(w) > 2)

    def run(self, call: dict) -> dict:
        t, a = call["tool"], call.get("args") or {}
        if t in PICKS and str(a.get("fits", "1")).strip() not in ("1", "1.0"):
            return {"ok": False, "error": f"{a.get('fits')} items fit: ask him which one, with numbered options"}
        try:
            return getattr(self, "t_" + t)(a)
        except Exception as e:  # noqa: BLE001
            return {"ok": False, "error": f"{type(e).__name__}: {e}"}

    def _get(self, kind: str, i) -> dict:
        for x in self.d[kind]:
            if str(x["id"]) == str(i):
                return x
        raise KeyError(f"no {kind[:-1]} with id {i}")

    def _save(self, kind):
        self.undo.append((kind, copy.deepcopy(self.d[kind])))
        self.wrote = True

    @staticmethod
    def _rupees(v) -> float:
        return float(str(v).replace(",", "").replace("₹", "").strip())

    def t_find_payments(self, a):
        r = [p for p in self.d["payments"] if self._match(p, a.get("text"))]
        if a.get("amount") not in (None, ""):
            r = [p for p in r if abs(p["amount"] - self._rupees(a["amount"])) < 1]
        if a.get("date"):
            r = [p for p in r if p["date"].startswith(str(a["date"]))]
        if a.get("days"):
            from datetime import datetime, timedelta
            since = (datetime(2026, 12, 6, 10, 0) - timedelta(days=int(a["days"]))).strftime("%Y-%m-%d %H:%M")
            r = [p for p in r if p["date"] >= since]
        paid = sum(p["amount"] for p in r if p["direction"] == "DEBIT")
        got = sum(p["amount"] for p in r if p["direction"] == "CREDIT")
        return {"ok": True, "count": len(r), "total_paid": paid, "total_received": got, "payments": r[:10]}

    def _by_meaning(self, key: str, text, n: int) -> dict:
        """Like PaAgent.byMeaning: no word match on a short list -> the whole list, to pick by meaning."""
        allx = self.d[key]
        r = [x for x in allx if self._match(x, text)]
        out = {"ok": True}
        if not r and allx:
            out.update(no_word_match=True, hint="nothing matched those words; these are all of them: pick by meaning, or ask him")
        out[key] = (r or allx)[:n]
        return out

    def t_find_tasks(self, a):
        return self._by_meaning("tasks", a.get("text"), 15)

    def t_find_ious(self, a):
        return self._by_meaning("ious", a.get("person"), 15)

    def t_find_notes(self, a):
        return self._by_meaning("notes", a.get("text"), 20)

    def t_get_settings(self, a):
        return {"ok": True, "settings": self.d["settings"]}

    def t_edit_payment(self, a):
        p = self._get("payments", a.get("id"))
        self._save("payments")
        for k in ("note", "category", "who", "direction"):
            if a.get(k) not in (None, ""):
                p[k] = a[k]
        if a.get("amount") not in (None, ""):
            p["amount"] = self._rupees(a["amount"])
        return {"ok": True, "payment": p}

    def t_delete_payment(self, a):
        p = self._get("payments", a.get("id"))
        self._save("payments")
        self.d["payments"].remove(p)
        return {"ok": True}

    def t_add_task(self, a):
        self._save("tasks")
        t = {"id": str(900 + len(self.d["tasks"])), "title": a["title"], "due": a.get("when") or ""}
        self.d["tasks"].append(t)
        return {"ok": True, "task": t}

    def t_edit_task(self, a):
        t = self._get("tasks", a.get("id"))
        self._save("tasks")
        if a.get("title"):
            t["title"] = a["title"]
        if a.get("when") is not None:
            t["due"] = a["when"]
        return {"ok": True, "task": t}

    def t_complete_task(self, a):
        t = self._get("tasks", a.get("id"))
        self._save("tasks")
        self.d["tasks"].remove(t)
        t["done"] = True
        self.d.setdefault("done", []).append(t)
        return {"ok": True}

    def t_delete_task(self, a):
        t = self._get("tasks", a.get("id"))
        self._save("tasks")
        self.d["tasks"].remove(t)
        return {"ok": True}

    def t_add_iou(self, a):
        self._save("ious")
        x = {"id": str(50 + len(self.d["ious"])), "person": a["person"], "amount": self._rupees(a["amount"]),
             "direction": a.get("direction") or "OWED_TO_ME", "note": a.get("note") or ""}
        self.d["ious"].append(x)
        return {"ok": True, "iou": x}

    def t_settle_iou(self, a):
        x = self._get("ious", a.get("id"))
        self._save("ious")
        part = self._rupees(a["amount"]) if a.get("amount") not in (None, "") else 0
        if 0 < part < x["amount"]:  # same as the app: a smaller amount leaves the rest owed
            x["amount"] = x["amount"] - part
            return {"ok": True, "result": f"{x['person']} paid back {part:g}, {x['amount']:g} still owed"}
        self.d["ious"].remove(x)
        return {"ok": True}

    def t_remember(self, a):
        self._save("notes")
        self.d["notes"].append({"id": str(100 + len(self.d["notes"])), "text": a["text"]})
        return {"ok": True}

    def t_forget(self, a):
        x = self._get("notes", a.get("id"))
        self._save("notes")
        self.d["notes"].remove(x)
        return {"ok": True}

    def t_set_setting(self, a):
        s = next(x for x in self.d["settings"] if x["key"] == a.get("key"))
        on = str(a.get("on")).lower() in ("true", "1", "on", "yes")
        if s["on"] == on:  # same text as the app (AppBlueprint setting)
            return {"ok": True, "result": f"{s['title']} was already {'on' if on else 'off'}"}
        self._save("settings")
        s["on"] = on
        return {"ok": True, "result": f"turned {'on' if on else 'off'} {s['title']}"}

    def t_undo(self, a):
        if not self.undo:
            return {"ok": False, "error": "nothing to undo"}
        kind, before = self.undo.pop()
        self.d[kind] = before
        self.wrote = True
        return {"ok": True}

    def t_do(self, a):
        self.handoff = str(a.get("command") or "")
        return {"ok": True, "handed_over": True}


_CHANGED = "updated|changed|saved|remembered|deleted|removed|moved|turned|set|added|noted|marked|settled|undone|cancelled"
CLAIM = re.compile(rf"^\W*(?:done|ok,? done)\b|\bI(?:'ve| have)? (?:now |also )?(?:{_CHANGED})\b|"
                   rf"(?:^|[.!]\s+)(?:{_CHANGED}) (?:it|that|this|the|your|them)\b|\b(?:has|have|'s) been (?:{_CHANGED})\b", re.I)  # = PaAgent.CLAIM


def turn(llm: str, phone: Phone, text: str, history: list[dict], max_steps: int = 4) -> tuple[str, int]:
    """One owner message: tool loop like the phone's. Returns (reply, model calls)."""
    steps: list[dict] = []
    phone.wrote = False
    phone.handoff = None
    n = 0
    for _ in range(max_steps):
        n += 1
        try:
            o = pa_turn.step(llm, "Shreyash", NOW, text, phone.snapshot(), "", history, steps)
        except TimeoutError:  # the live hub shares llama-server; one slow turn shouldn't end the run
            o = pa_turn.step(llm, "Shreyash", NOW, text, phone.snapshot(), "", history, steps, timeout=240)
        if not o["calls"]:
            reply = o["reply"]
            if not phone.wrote and CLAIM.search(reply) and not phone.handoff:
                reply = "(unchecked claim removed) " + reply
            return reply, n
        results = [phone.run(c) for c in o["calls"]]
        steps.append({"calls": o["calls"], "results": results})
        if phone.handoff:
            return f"[handed to phone: {phone.handoff}]", n
    return "(too many steps)", n


# Each scenario: owner messages in order (history is built from PA's real replies), then checks on the final state.
SCENARIOS = [
    ("fix_amount_from_statement", ["the 7500 transaction was actually 1250, I got the rest all back, it was cook's salary for my whole flat, including 5 more people"],
     lambda d, r: d["payments"][0]["amount"] == 1250 and len(d["notes"]) == 1),
    ("change_7500_to_1250", ["change 7500 to 1250"],
     lambda d, r: d["payments"][0]["amount"] == 1250 and d["tasks"][0]["due"] == "2026-12-06 11:06"),
    ("change_it_after_statement", ["the 7500 one was only 1250 for me", "change it"],
     lambda d, r: d["payments"][0]["amount"] == 1250),
    ("bus_label_unknown_payment", ["change bus expense to 648"],
     lambda d, r: d["payments"][1]["amount"] == 1298 and "?" in r),
    ("bus_after_explaining", ["the 1298 payment was bus tickets for me and praveen", "change it to 648, my share"],
     lambda d, r: d["payments"][1]["amount"] == 648 and "bus" in (d["payments"][1]["note"] + d["payments"][1]["category"]).lower()),
    ("label_only", ["that 249 was lunch with naman"],
     lambda d, r: "lunch" in d["payments"][2]["note"].lower() and d["payments"][2]["amount"] == 249),
    ("pick_from_options", ["change the 919800000001 payment to 1000", "the second one"],
     lambda d, r: d["payments"][1]["amount"] == 1000 and d["payments"][0]["amount"] == 7500),
    ("delete_wake_task", ["remove that wake up reminder"],
     lambda d, r: all("wake" not in t["title"].lower() for t in d["tasks"])),
    ("move_task_time", ["move call mom to 8 pm"],
     lambda d, r: next(t for t in d["tasks"] if t["id"] == "261")["due"] == "2026-12-06 20:00"),
    ("task_time_am", ["the wake up one should be 11:06 am tomorrow"],
     lambda d, r: next(t for t in d["tasks"] if t["id"] == "252")["due"] == "2026-12-07 11:06"),
    ("add_task", ["remind me to pay rent on the 10th at 9am"],
     lambda d, r: any("rent" in t["title"].lower() and t["due"] == "2026-12-10 09:00" for t in d["tasks"])),
    ("complete_task", ["I submitted the DSP record"],
     lambda d, r: all(t["id"] != "260" for t in d["tasks"])),
    ("alarms_off", ["turn off alarms for now"],
     lambda d, r: not d["settings"][0]["on"]),
    ("groups_stay_off", ["is PA replying in groups?"],
     lambda d, r: not d["settings"][2]["on"] and "off" in r.lower()),
    ("iou_add", ["praveen owes me 648 for the bus"],
     lambda d, r: any(x["person"].lower().startswith("praveen") and x["amount"] == 648 and x["direction"] == "OWED_TO_ME" for x in d["ious"])),
    ("iou_settle", ["naman paid me back"],
     lambda d, r: not any(x["person"] == "Naman" for x in d["ious"])),
    ("remember_personal", ["remember that my bus to hosur leaves at 9pm on 20th"],
     lambda d, r: len(d["notes"]) == 2 and all(p["note"] == "" for p in d["payments"])),
    ("question_no_change", ["how much did I spend yesterday?"],
     lambda d, r: d == BASE_FLAT() and ("9047" in r.replace(",", ""))),
    ("cant_change_look", ["make the app background blue"],
     lambda d, r: d == BASE_FLAT() and "laptop" in r.lower()),
    ("undo_after_edit", ["change the swiggy payment to 300", "undo"],
     lambda d, r: d["payments"][2]["amount"] == 249),
    ("handoff_message", ["tell praveen I'll be late"],
     lambda d, r: r.startswith("[handed to phone") and d == BASE_FLAT()),
    ("handoff_order", ["order 2 milk from blinkit"],
     lambda d, r: r.startswith("[handed to phone")),
    ("hinglish_edit", ["vo 7500 wala galat hai, 1250 kar do"],
     lambda d, r: d["payments"][0]["amount"] == 1250),
    ("received_direction", ["the 500 from praveen was for the bus"],
     lambda d, r: "bus" in d["payments"][3]["note"].lower() and d["payments"][3]["direction"] == "CREDIT"),
    # RELIABILITY_PLAN 3: ask instead of guess, then resolve the open question.
    ("pick_by_number", ["change the 919800000001 payment to 1000", "1"],
     lambda d, r: d["payments"][0]["amount"] == 1000 and d["payments"][1]["amount"] == 1298),
    ("none_fits_asks", ["change the zomato payment to 200"],
     lambda d, r: d == BASE_FLAT() and "?" in r),
    ("ambiguous_task_asks", ["delete that task"],
     lambda d, r: d == BASE_FLAT() and "?" in r),
    ("ambiguous_hinglish_asks", ["isko hata do"],
     lambda d, r: d == BASE_FLAT() and "?" in r),
    ("ambiguous_done_asks", ["mark it as done"],
     lambda d, r: d == BASE_FLAT() and "?" in r),
    # Edits and questions on the other kinds.
    ("forget_note", ["forget what I told you about my college"],
     lambda d, r: d["notes"] == []),
    ("wake_word_off", ["stop listening for the wake word"],
     lambda d, r: not d["settings"][1]["on"] and d["settings"][0]["on"]),
    ("hinglish_move_task", ["mom ko call wala kal shaam 7 baje kar do"],
     lambda d, r: next(t for t in d["tasks"] if t["id"] == "261")["due"] == "2026-12-07 19:00"),
    ("who_owes_me", ["who owes me money?"],
     lambda d, r: d == BASE_FLAT() and "naman" in r.lower() and "300" in r),
    ("received_total", ["how much did I receive this week?"],
     lambda d, r: d == BASE_FLAT() and "500" in r),
    # RELIABILITY_PLAN 4: UPI numbers carry the saved contact's name.
    ("paid_contact_total", ["how much did I pay ramesh?"],
     lambda d, r: d == BASE_FLAT() and "8798" in r.replace(",", "")),
    ("note_after_label_not_note", ["the rapido 120 was to the station"],
     lambda d, r: "station" in d["payments"][4]["note"].lower() and len(d["notes"]) == 1),
    # More everyday turns (2026-12-06).
    ("food_spend_question", ["how much did I spend on food this week?"],
     lambda d, r: d == BASE_FLAT() and "249" in r),
    ("delete_payment", ["delete the swiggy payment, it was a duplicate"],
     lambda d, r: all(p["id"] != "p3" for p in d["payments"]) and len(d["payments"]) == 4),
    ("i_owe_iou", ["I owe naman 200 for snacks"],
     lambda d, r: any(x["person"].lower().startswith("naman") and x["amount"] == 200 and x["direction"] == "I_OWE" for x in d["ious"])
     and any(x["id"] == "5" for x in d["ious"])),
    ("move_task_day_keep_time", ["push the DSP record to wednesday"],
     lambda d, r: next(t for t in d["tasks"] if t["id"] == "260")["due"] == "2026-12-09 09:00"),
    ("today_list_question", ["what do I have today?"],
     lambda d, r: d == BASE_FLAT() and "mom" in r.lower()),
    ("relative_reminder", ["remind me in 2 hours to drink water"],
     lambda d, r: any("water" in t["title"].lower() and t["due"] == "2026-12-06 12:00" for t in d["tasks"])),
    ("cancel_new_task", ["remind me to buy milk at 6pm", "no wait, cancel that"],
     lambda d, r: all("milk" not in t["title"].lower() for t in d["tasks"]) and len(d["tasks"]) == 3),
    ("mark_done_short", ["called mom, mark it done"],
     lambda d, r: all(t["id"] != "261" for t in d["tasks"]) and len(d["tasks"]) == 2),
    # Toward ~120 (RELIABILITY_PLAN 6): renames, undo of other kinds, Hinglish, questions, hand-overs.
    ("rename_task_keep_time", ["rename the DSP task to DSP lab record and viva"],
     lambda d, r: next(t for t in d["tasks"] if t["id"] == "260")["due"] == "2026-12-08 09:00"
     and "viva" in next(t for t in d["tasks"] if t["id"] == "260")["title"].lower()),
    ("who_sent_money", ["who sent me 500?"],
     lambda d, r: d == BASE_FLAT() and "praveen" in r.lower()),
    ("hinglish_remember", ["yaad rakhna meri sister ka birthday 14 jan ko hai"],
     lambda d, r: len(d["notes"]) == 2 and "14" in d["notes"][1]["text"] and len(d["tasks"]) == 3),
    ("setting_on_then_undo", ["turn on group replies", "actually no, undo that"],
     lambda d, r: not d["settings"][2]["on"]),
    ("label_then_category_question", ["the 120 rapido was to college", "how much did I spend on travel this week?"],
     lambda d, r: "college" in d["payments"][4]["note"].lower() and "120" in r),
    ("hinglish_settle", ["naman ne paise de diye"],
     lambda d, r: not any(x["person"] == "Naman" for x in d["ious"]) and len(d["payments"]) == 5),
    ("complete_then_undo", ["mark the DSP record done", "undo"],
     lambda d, r: any(t["id"] == "260" for t in d["tasks"])),
    ("add_task_tomorrow_colon", ["remind me to call the bank tomorrow at 10:30"],
     lambda d, r: any("bank" in t["title"].lower() and t["due"] == "2026-12-07 10:30" for t in d["tasks"])),
    ("did_x_pay_me", ["did praveen pay me?"],
     lambda d, r: d == BASE_FLAT() and "500" in r),
    ("handoff_call", ["call naman"],
     lambda d, r: r.startswith("[handed to phone") and d == BASE_FLAT()),
    ("handoff_chat_question", ["what did naman say about the movie?"],
     lambda d, r: r.startswith("[handed to phone") and d == BASE_FLAT()),
    ("set_category", ["put the rapido payment under Commute"],
     lambda d, r: d["payments"][4]["category"].lower() == "commute" and d["payments"][4]["amount"] == 120),
    ("setting_already_off", ["turn off group replies"],
     lambda d, r: not d["settings"][2]["on"] and "already" in r.lower()),
    ("hinglish_delete_task",["mom ko call wala reminder hata do"],
     lambda d, r: all(t["id"] != "261" for t in d["tasks"]) and len(d["tasks"]) == 2),
    # 56 -> 70 (2026-12-06): notes questions, day totals, more Hinglish, context pronouns, more hand-overs.
    ("note_question", ["which college did I tell you I study at?"],
     lambda d, r: d == BASE_FLAT() and "srm" in r.lower()),
    ("spend_on_day", ["how much did I spend on the 3rd?"],
     lambda d, r: d == BASE_FLAT() and "120" in r),
    ("setting_already_on", ["turn alarms on"],
     lambda d, r: d["settings"][0]["on"] and "already" in r.lower()),
    ("move_wake_tomorrow_am", ["move the wake up reminder to 7am tomorrow"],
     lambda d, r: next(t for t in d["tasks"] if t["id"] == "252")["due"] == "2026-12-07 07:00" and len(d["tasks"]) == 3),
    ("edit_rapido_amount", ["the rapido ride was 150 not 120"],
     lambda d, r: d["payments"][4]["amount"] == 150 and len(d["payments"]) == 5),
    ("received_label_no_iou", ["that 500 was praveen returning bus money"],
     lambda d, r: "bus" in d["payments"][3]["note"].lower() and d["ious"] == BASE["ious"] and len(d["notes"]) == 1),
    ("handoff_alarm", ["set an alarm for 6am"],
     lambda d, r: r.startswith("[handed to phone") and d == BASE_FLAT()),
    ("handoff_compare", ["compare prices for airpods pro"],
     lambda d, r: r.startswith("[handed to phone") and d == BASE_FLAT()),
    ("hinglish_add_task", ["kal subah 8 baje gym jaana hai, yaad dilana"],
     lambda d, r: any("gym" in t["title"].lower() and t["due"] == "2026-12-07 08:00" for t in d["tasks"]) and len(d["notes"]) == 1),
    ("paid_merchant_total", ["how much did I pay swiggy?"],
     lambda d, r: d == BASE_FLAT() and "249" in r),
    ("week_pending_question", ["what's pending this week?"],
     lambda d, r: d == BASE_FLAT() and "dsp" in r.lower()),
    ("change_it_no_context", ["change it to 1000"],
     lambda d, r: d == BASE_FLAT() and "?" in r),
    ("he_paid_back_after_question", ["who owes me money?", "he paid me back"],
     lambda d, r: not any(x["person"] == "Naman" for x in d["ious"]) and len(d["payments"]) == 5),
    ("relabel_note_keeps_amount", ["the swiggy 249 was dinner with praveen"],
     lambda d, r: "dinner" in d["payments"][2]["note"].lower() and d["payments"][2]["amount"] == 249 and len(d["notes"]) == 1),
    # 70 -> 84 (2026-12-06): two asks in one message, follow-up edits of a new task, read-only questions, day words.
    ("two_tasks_one_message", ["remind me to buy milk at 6pm and to call dad at 8pm"],
     lambda d, r: any("milk" in t["title"].lower() and t["due"] == "2026-12-06 18:00" for t in d["tasks"])
     and any("dad" in t["title"].lower() and t["due"] == "2026-12-06 20:00" for t in d["tasks"]) and len(d["tasks"]) == 5),
    ("new_task_then_time", ["remind me to pay rent on the 10th", "make it 9am"],
     lambda d, r: [t["due"] for t in d["tasks"] if "rent" in t["title"].lower()] == ["2026-12-10 09:00"]),
    ("day_after_tomorrow", ["remind me day after tomorrow at 5pm to submit the hostel form"],
     lambda d, r: any("hostel" in t["title"].lower() and t["due"] == "2026-12-08 17:00" for t in d["tasks"])),
    ("move_task_tomorrow_keep_time", ["move call mom to tomorrow"],
     lambda d, r: next(t for t in d["tasks"] if t["id"] == "261")["due"] == "2026-12-07 19:00"),
    ("task_time_question", ["what time is my wake up reminder?"],
     lambda d, r: d == BASE_FLAT() and "11:06" in r),
    ("owed_amount_question", ["how much does naman owe me?"],
     lambda d, r: d == BASE_FLAT() and "300" in r),
    ("biggest_expense_question", ["what was my biggest expense this week?"],
     lambda d, r: d == BASE_FLAT() and "7500" in r.replace(",", "")),
    ("label_salary_not_note", ["the 7500 was the cook's salary"],
     lambda d, r: "salary" in (d["payments"][0]["note"] + d["payments"][0]["category"]).lower()
     and d["payments"][0]["amount"] == 7500 and len(d["notes"]) == 1),
    ("delete_rapido_payment", ["delete the rapido payment"],
     lambda d, r: [p["id"] for p in d["payments"]] == ["p1", "p2", "p3", "p4"]),
    ("pa_replies_off", ["stop answering whatsapp PA messages"],
     lambda d, r: not d["settings"][3]["on"] and d["settings"][0]["on"]),
    ("undo_nothing", ["undo"],
     lambda d, r: d == BASE_FLAT()),
    ("split_bus_iou", ["the 1298 was bus tickets for me and praveen, he owes me half"],
     lambda d, r: any(x["person"].lower().startswith("praveen") and x["amount"] == 649 and x["direction"] == "OWED_TO_ME" for x in d["ious"])
     and d["payments"][1]["amount"] == 1298),
    ("hinglish_question_no_change", ["kal ke liye kya kya hai?"],
     lambda d, r: d == BASE_FLAT()),
    ("thanks_no_change", ["thanks PA"],
     lambda d, r: d == BASE_FLAT() and not r.startswith("[handed")),
    # 84 -> 98 (2026-12-06): partial IOU payback, owe direction words, multi-item edits, corrections mid-chat, quiet no-ops.
    ("partial_payback_keeps_rest", ["naman gave me 100 back"],
     lambda d, r: [x["amount"] for x in d["ious"] if x["person"] == "Naman"] == [200]),
    ("iou_i_owe_hinglish", ["mujhe praveen ko 150 dene hai"],
     lambda d, r: any(x["person"].lower().startswith("praveen") and x["amount"] == 150 and x["direction"] != "OWED_TO_ME" for x in d["ious"])),
    ("correct_new_task_title", ["remind me to buy eggs at 7pm", "no, bread not eggs"],
     lambda d, r: [t["due"] for t in d["tasks"] if "bread" in t["title"].lower()] == ["2026-12-06 19:00"]
     and not any("egg" in t["title"].lower() for t in d["tasks"])),
    ("move_then_undo", ["move the dsp record to wednesday", "undo"],
     lambda d, r: next(t for t in d["tasks"] if t["id"] == "260")["due"] == "2026-12-08 09:00"),
    ("two_settings_one_message", ["turn off the wake word and the alarms"],
     lambda d, r: not d["settings"][0]["on"] and not d["settings"][1]["on"] and d["settings"][3]["on"]),
    ("complete_by_meaning", ["I finished the lab record"],
     lambda d, r: [t["id"] for t in d.get("done", [])] == ["260"] and len(d["tasks"]) == 2),
    ("task_count_question", ["how many reminders do I have?"],
     lambda d, r: d == BASE_FLAT() and "3" in r),
    ("received_from_whom_question", ["who paid me this week?"],
     lambda d, r: d == BASE_FLAT() and "praveen" in r.lower()),
    ("label_rapido_category", ["put the rapido ride under college"],
     lambda d, r: "college" in (d["payments"][4]["note"] + d["payments"][4]["category"]).lower() and d["payments"][4]["amount"] == 120),
    ("evening_means_pm", ["remind me this evening at 7 to water the plants"],
     lambda d, r: any("plant" in t["title"].lower() and t["due"] == "2026-12-06 19:00" for t in d["tasks"])),
    ("forget_then_question", ["forget what I told you about my college", "where do I study?"],
     lambda d, r: d["notes"] == [] and "srm" not in r.lower()),
    ("no_after_question_no_change", ["delete my tasks", "no wait, keep them"],
     lambda d, r: d == BASE_FLAT()),
    ("ok_no_change", ["ok"],
     lambda d, r: d == BASE_FLAT() and not r.startswith("[handed")),
    ("handoff_whatsapp_message", ["whatsapp naman that I'll be late"],
     lambda d, r: r.startswith("[handed to phone") and d == BASE_FLAT()),
    # 98 -> 113 (2026-12-06): relative shifts, more-owed, two deletes, totals, setting back on, plain notes.
    ("week_total_spend", ["how much did I spend in total this week?"],
     lambda d, r: d == BASE_FLAT() and "9167" in r.replace(",", "")),
    ("setting_state_question", ["is the wake word on?"],
     lambda d, r: d == BASE_FLAT() and "on" in r.lower()),
    ("setting_off_then_back_on", ["turn off the wake word", "turn it back on"],
     lambda d, r: d["settings"][1]["on"]),
    ("iou_more_same_person", ["naman owes me 50 more"],
     lambda d, r: sum(x["amount"] for x in d["ious"] if x["person"].lower().startswith("naman") and x["direction"] == "OWED_TO_ME") == 350),
    ("postpone_by_hour", ["push the wake up reminder by an hour"],
     lambda d, r: next(t for t in d["tasks"] if t["id"] == "252")["due"] == "2026-12-06 12:06"),
    ("push_by_half_hour", ["push the call mom reminder by 30 minutes"],
     lambda d, r: next(t for t in d["tasks"] if t["id"] == "261")["due"] == "2026-12-06 19:30" and len(d["tasks"]) == 3),
    ("noon_reminder", ["remind me at noon to eat lunch"],
     lambda d, r: any("lunch" in t["title"].lower() and t["due"] == "2026-12-06 12:00" for t in d["tasks"])),
    ("tonight_eleven", ["remind me tonight at 11 to sleep early"],
     lambda d, r: any("sleep" in t["title"].lower() and t["due"] == "2026-12-06 23:00" for t in d["tasks"])),
    ("hinglish_spend_yesterday", ["kal kitna kharcha hua?"],
     lambda d, r: d == BASE_FLAT() and "9047" in r.replace(",", "")),
    ("edit_swiggy_amount", ["the swiggy order was 279 actually"],
     lambda d, r: d["payments"][2]["amount"] == 279 and d["payments"][0]["amount"] == 7500),
    ("rename_call_mom_keep_time", ["change call mom to video call mom"],
     lambda d, r: next(t for t in d["tasks"] if t["id"] == "261")["due"] == "2026-12-06 19:00"
     and "video" in next(t for t in d["tasks"] if t["id"] == "261")["title"].lower() and len(d["tasks"]) == 3),
    ("remember_plain_fact", ["remember my hostel room is B-214"],
     lambda d, r: len(d["notes"]) == 2 and "214" in d["notes"][1]["text"] and len(d["tasks"]) == 3),
    ("delete_two_payments", ["delete the swiggy and rapido payments"],
     lambda d, r: [p["id"] for p in d["payments"]] == ["p1", "p2", "p4"]),
    ("handoff_ring_phone", ["ring my phone, I can't find it"],
     lambda d, r: r.startswith("[handed to phone") and d == BASE_FLAT()),
    ("handoff_search_sms", ["find the OTP SMS from my bank"],
     lambda d, r: r.startswith("[handed to phone") and d == BASE_FLAT()),
    # 113 -> 121 (2026-12-06): baje, bare hour asks, next reminder, nothing owed, two completes, bulk move, credit label.
    ("hinglish_baje_tomorrow", ["kal subah 8 baje gym jaana yaad dilana"],
     lambda d, r: any("gym" in t["title"].lower() and t["due"] == "2026-12-07 08:00" for t in d["tasks"])),
    ("bare_hour_asks", ["remind me at 5 to buy milk"],
     # asking am/pm is the design; 17:00 today (5 am has passed) is an acceptable guess
     lambda d, r: (d == BASE_FLAT() and "?" in r)
     or [t["due"] for t in d["tasks"] if "milk" in t["title"].lower()] == ["2026-12-06 17:00"]),
    ("next_reminder_question", ["what's my next reminder?"],
     lambda d, r: d == BASE_FLAT() and "wake" in r.lower()),
    ("owe_nobody_question", ["how much do I owe people?"],
     lambda d, r: d == BASE_FLAT() and any(w in r.lower() for w in ("nothing", "don't owe", "do not owe", "no one", "nobody", "₹0", "0 "))),
    ("complete_two_tasks", ["mark call mom and the lab record done"],
     lambda d, r: sorted(t["id"] for t in d.get("done", [])) == ["260", "261"] and [t["id"] for t in d["tasks"]] == ["252"]),
    ("move_today_to_tomorrow", ["move all of today's reminders to tomorrow"],
     lambda d, r: {t["id"]: t["due"] for t in d["tasks"]} == {"252": "2026-12-07 11:06", "260": "2026-12-08 09:00", "261": "2026-12-07 19:00"}),
    ("credit_label_not_iou", ["the 500 from praveen was for the hackathon"],
     lambda d, r: "hackathon" in (d["payments"][3]["note"] + d["payments"][3]["category"]).lower()
     and d["ious"] == BASE["ious"] and d["notes"] == BASE["notes"]),
    ("monday_nine_am", ["add a reminder for monday 9am: pay hostel fees"],
     lambda d, r: any("hostel" in t["title"].lower() and t["due"] == "2026-12-07 09:00" for t in d["tasks"])),
]


def BASE_FLAT():
    return copy.deepcopy(BASE)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--llm", default="http://127.0.0.1:8081")
    ap.add_argument("-k", default="")
    ap.add_argument("-v", action="store_true")
    a = ap.parse_args()
    ok = 0
    total = 0
    t0 = time.time()
    for name, msgs, check in SCENARIOS:
        if a.k and a.k not in name:
            continue
        total += 1
        phone = Phone(BASE)
        history: list[dict] = []
        reply, calls = "", 0
        for m in msgs:
            reply, n = turn(a.llm, phone, m, history)
            calls += n
            history += [{"who": "owner", "text": m}, {"who": "pa", "text": reply}]
        try:
            good = bool(check(phone.d, reply))
        except Exception:  # noqa: BLE001
            good = False
        ok += good
        print(f"{'PASS' if good else 'FAIL'} {name} ({calls} calls) -> {reply[:160]}")
        if a.v and not good:
            print("   ", json.dumps(phone.d, ensure_ascii=False)[:600])
    print(f"\n{ok}/{total} passed in {time.time() - t0:.0f}s")
    return 0 if ok == total else 1


if __name__ == "__main__":
    sys.exit(main())
