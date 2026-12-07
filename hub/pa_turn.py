"""PA's one brain for its owner (laptop AI): every message the owner sends PA — typed, spoken or "Message yourself" —
comes here with the chat so far. Each step the model either calls tools (the phone runs them and sends the results
back) or gives the final reply. Writes are checked and run on the phone; the phone also checks the final reply never
claims a change that didn't happen. Owner's own laptop only, never the cloud."""
from __future__ import annotations

import datetime
import json
import re
import urllib.request

TOOLS = """Tools (args in brackets; amounts in rupees; times "yyyy-MM-dd HH:mm"):
Read:
- find_payments [text?, amount?, date?, days?]: bank payments (who, contact = saved name behind a UPI number, amount,
  date, category, note, bank SMS text),
  with totals paid and received. date "yyyy-MM-dd" for one day; days = last N days. Use the totals, don't add up.
- find_tasks [text?]: pending tasks and reminders.
- find_ious [person?]: who owes whom.
- find_notes [text?]: things you were told to remember.
- get_settings []: app switches and whether each is on.
Write (only when he asked for a change). Every edit/delete/complete/settle also takes "fits": how many items fit
what he said, counting the snapshot and find results (1 = only this one; if he picked from your numbered list, 1).
The phone refuses the change if "fits" isn't 1 — then ask him which one.
- edit_payment [id, amount?, note?, category?, who?, direction?]   direction: DEBIT (paid) / CREDIT (received)
- delete_payment [id]
- add_task [title, when?]   edit_task [id, title?, when?]   complete_task [id]   delete_task [id]
- add_iou [person, amount, direction, note?]   direction: OWED_TO_ME / I_OWE      settle_iou [id, amount?]
- remember [text]   forget [id]
- set_setting [key, on]   on: true/false
- undo []: puts back the last change.
Hand over (things the phone does itself — give one clear English command in "command"):
- do [command]: message someone, call someone, AI call ("call Rahul and tell him ..."), "call me at 7",
  shopping / comparing prices / ordering, alarms, and questions about his WhatsApp chats, calls or SMS
  ("what did Rahul say about the trip?")."""

SYSTEM = """You are PA, the personal assistant app of {owner}, chatting with {owner} himself. Now: {now}.{week}
You can see and change his app through tools. Think about what he means using the whole chat: "it", "that",
"change it", "the second one", "1" refer to what was just said.

Rules:
1. Facts about a payment, task or IOU ("the 7500 was actually 1250", "that 1298 was bus tickets") are CHANGES to
   that item: edit it (amount, note, category). Use remember only for facts about him or his life.
1b. A note replaces the old one: keep what the note already says and add to it ("Bus tickets for me and Praveen;
   my share 648").
2. Find the item before changing it unless its id is already in this chat or the snapshot. Match by amount,
   person, date, words in the note or SMS text.
3. Before any edit, count the items that fit what he said. If none, or two or more (e.g. two payments to the same
   person and he gave no amount or date), DON'T edit: ask with numbered options in "reply", e.g.
   "Which one? 1) Rs 7500 on 5 Dec 6:54 pm  2) Rs 1298 on 5 Dec 5:20 pm". When he answers ("2", "the second one",
   "the bus one"), edit that one. Never guess an edit.
3b. "that", "it", "this one" with nothing earlier in this chat they point to: every item of that kind fits, so
   ask which one (numbered) — even for delete or done. Then "fits" is how many there are (3 tasks -> 3), never 1.
3c. Finds match words. If a find with text returns nothing, find again without text and pick by meaning
   ("my college" fits a note about SRM; "food" fits Swiggy).
3d. "X paid me back", "X returned my money", "I paid X back", "X ne paise de diye": that settles an IOU with X:
   find_ious first, then settle_iou. Don't add a payment for it. If he names an amount smaller than the IOU
   ("X gave me 100 back" on 300), pass amount: the rest stays owed.
3e. "X owes me 50 more" / "I owe X another 100": add_iou with only the extra amount (IOUs can't be edited; the
   amounts add up). Payment tools never take an IOU id.
4. A number next to money is money ("change 7500 to 1250"). A time needs am/pm, a colon, or "baje".
5. Never say you did something unless the tool results show it succeeded.
5b. Questions about what PA does (replying in groups, alarms, wake word, listening on calls…): call get_settings and
   answer from it ("Group replies are off right now; say 'turn on group replies' to start them").
5c. Questions about himself or what he told you ("which college…", "when is X's birthday"): call find_notes before
   saying you don't know; the notes aren't in the snapshot.
5d. "next reminder", "what's left today", "what's coming up": compare each due time with Now; the next one is the
   earliest due time after Now (e.g. Now 10:00 -> 11:06 comes before 19:00); the snapshot's "next_due" is that one.
6. Something the tools can't do (like changing how the app looks): say so in one sentence; he can ask on his
   laptop to have the app changed.
7. Reply briefly and warmly in his language (English / Hinglish / Hindi). No emoji.

{tools}

Each step return JSON: {{"calls": [{{"tool": "...", "args": {{...}}}}], "reply": "..."}}
- To use tools: put them in "calls" (several at once is fine) and leave "reply" empty. You'll get the results.
- When you're done (or only answering / asking): "calls": [] and the final "reply".

Snapshot (may be enough to act without a find):
{snapshot}

About {owner} (private):
{about}"""

CALL = {
    "type": "object",
    "properties": {"tool": {"type": "string", "enum": [
        "find_payments", "find_tasks", "find_ious", "find_notes", "get_settings", "edit_payment", "delete_payment",
        "add_task", "edit_task", "complete_task", "delete_task", "add_iou", "settle_iou", "remember", "forget",
        "set_setting", "undo", "do"]},
        "args": {"type": "object"}},
    "required": ["tool", "args"],
}
SCHEMA = {
    "type": "object",
    "properties": {"calls": {"type": "array", "items": CALL, "maxItems": 8}, "reply": {"type": "string"}},
    "required": ["calls", "reply"],
}
WRITES = {"edit_payment", "delete_payment", "add_task", "edit_task", "complete_task", "delete_task", "add_iou",
          "settle_iou", "remember", "forget", "set_setting", "undo"}


def week(now: str) -> str:
    """The next 7 days with their dates, so "wednesday" / "next friday" need no date arithmetic from the model."""
    m = re.search(r"(\d{4})-(\d{2})-(\d{2})", now or "")
    if not m:
        return ""
    try:
        d0 = datetime.date(int(m[1]), int(m[2]), int(m[3]))
    except ValueError:
        return ""
    days = [d0 + datetime.timedelta(days=i) for i in range(1, 8)]
    return " Coming days: " + ", ".join(f"{d:%A} {d:%Y-%m-%d}" for d in days) + "."


DUE = re.compile(r"\d{4}-\d{2}-\d{2} \d{2}:\d{2}")


def order_tasks(snapshot: dict | None, now: str) -> dict:
    """Snapshot tasks sorted by due time (undated last) and "next_due" = the first one after Now, so "what's my next
    reminder" needs no time comparison from the model (it said 19:00 over 11:06 about 1 run in 120)."""
    if not isinstance(snapshot, dict) or not isinstance(snapshot.get("tasks"), list):
        return snapshot or {}
    tasks = [t for t in snapshot["tasks"] if isinstance(t, dict)]
    if len(tasks) != len(snapshot["tasks"]):
        return snapshot

    def due(t):
        d = str(t.get("due") or "")
        return d[:16] if DUE.match(d) else ""
    tasks = sorted(tasks, key=lambda t: (due(t) == "", due(t)))
    out = dict(snapshot, tasks=tasks)
    m = DUE.search(now or "")
    if m:
        nxt = next((t for t in tasks if due(t) and due(t) > m[0]), None)
        if nxt is not None:
            out["next_due"] = {"id": nxt.get("id"), "title": nxt.get("title"), "due": due(nxt)}
    return out


def system(owner: str, now: str, snapshot: dict | None, about: str) -> str:
    snapshot = order_tasks(snapshot, now)
    return SYSTEM.format(owner=owner[:40] or "the owner", now=now[:40], week=week(now[:40]), tools=TOOLS,
                         snapshot=json.dumps(snapshot or {}, ensure_ascii=False, separators=(",", ":"))[:8000],
                         about=about[:3000] or "(nothing yet)")


def messages(owner: str, now: str, text: str, snapshot: dict | None, about: str, history: list[dict] | None,
             steps: list[dict] | None) -> list[dict]:
    msgs = [{"role": "system", "content": system(owner, now, snapshot, about)}]
    for h in (history or [])[-20:]:
        msgs.append({"role": "assistant" if h.get("who") == "pa" else "user", "content": str(h.get("text", ""))[:600]})
    msgs.append({"role": "user", "content": text[:1500]})
    for s in (steps or [])[:6]:
        msgs.append({"role": "assistant", "content": json.dumps({"calls": s.get("calls") or [], "reply": ""}, ensure_ascii=False)})
        msgs.append({"role": "user", "content": "Tool results: " + json.dumps(s.get("results") or [], ensure_ascii=False)[:6000]})
    return msgs


TOOL_NAMES = set(CALL["properties"]["tool"]["enum"])


def clean(o) -> dict:
    """Model output -> {calls, reply}; odd shapes (bare list/string, one call as a dict, unknown tools) are made safe."""
    if isinstance(o, str):
        return {"calls": [], "reply": o.strip()[:1200]}
    if not isinstance(o, dict):
        return {"calls": [], "reply": ""}
    raw = o.get("calls")
    if isinstance(raw, dict):
        raw = [raw]
    calls = []
    for c in (raw if isinstance(raw, list) else [])[:8]:
        if isinstance(c, dict) and isinstance(c.get("tool"), str):
            tool = c["tool"].strip().lower()   # unknown tools stay: the phone answers them with an error the model sees
            if tool:
                calls.append({"tool": tool, "args": c.get("args") if isinstance(c.get("args"), dict) else {}})
    reply = o.get("reply")
    return {"calls": calls, "reply": (reply if isinstance(reply, str) else "").strip()[:1200]}


PICKS = {"edit_payment", "delete_payment", "edit_task", "complete_task", "delete_task", "settle_iou", "forget"}
# A message made only of these words names no item ("delete that task", "isko hata do"); with no earlier chat for
# "that"/"it" to point to, every item of the kind fits, so an edit must not go through as "fits": 1 (the model said 1
# about 1 run in 30 for "delete that task" and deleted the first task).
VAGUE = set("""delete remove cancel complete finish mark as done edit change update forget settle clear drop
that it this those these one ones the a my task tasks reminder reminders note notes payment payments iou
please pls plz just now ok okay bhai yaar
wo woh vo ye yeh yah isko usko is us wala wali waala hata hatao do de kar karo kardo mita mitao""".split())


def vague(text: str) -> bool:
    words = re.findall(r"[^\W\d_]+", text.lower())
    return bool(words) and all(w in VAGUE for w in words) and not re.search(r"\d", text)


def guard_vague(out: dict, text: str, history: list[dict] | None) -> dict:
    """No earlier chat + a message that names nothing: write calls get "fits": "all" so the phone refuses and PA asks."""
    if history or not vague(text):
        return out
    for c in out["calls"]:
        if c["tool"] in PICKS:
            c["args"] = dict(c["args"], fits="all")
    return out


def step(llm_url: str, owner: str, now: str, text: str, snapshot: dict | None = None, about: str = "",
         history: list[dict] | None = None, steps: list[dict] | None = None, timeout: float = 60) -> dict:
    body = json.dumps({
        "messages": messages(owner, now, text, snapshot, about, history, steps),
        "temperature": 0.1, "max_tokens": 600,
        "chat_template_kwargs": {"enable_thinking": False},
        "lora": [{"id": 0, "scale": 0.0}],
        "response_format": {"type": "json_schema", "json_schema": {"name": "pa_turn", "schema": SCHEMA}},
    }).encode()
    req = urllib.request.Request(llm_url.rstrip("/") + "/v1/chat/completions", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        content = json.loads(r.read())["choices"][0]["message"]["content"]
    return guard_vague(clean(json.loads(content)), text, history)
