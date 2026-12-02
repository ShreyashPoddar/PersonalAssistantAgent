"""Power-button hold with the phone unlocked: the phone sends the text on screen (read by Android's assist API),
and the laptop's model picks out the owner's task(s) with date, time, urgency and whether an alarm is needed.
Nothing is stored or logged here."""
from __future__ import annotations

import json
import re
import urllib.request

SYSTEM = """You are PA, {owner}'s assistant. {owner} held the power button while looking at their phone screen,
meaning: "find what I need to do here and schedule it". Now: {now} ({tz}). The app on screen: {app}.

Read the screen text and return the task(s) {owner} has to do because of THE ONE ITEM they are looking at
(the open email, message thread, post, page or event): an assignment or form deadline, an exam, a class, a meeting
or call, a bill or fee, a delivery, something someone asked {owner} to do, an event they want to attend.
Usually there is exactly one main task. Add a second or third only if the SAME item clearly asks for more than one
thing (e.g. "submit your resume before the session"). Never take tasks from other emails, list rows, previews,
notifications, ads or "related" items that happen to be on screen; if the screen is a list (inbox, chat list,
feed) with no single item open, return no tasks and say so.

For each task:
- title: short imperative, 2-8 words, in English (e.g. "Submit signals lab record", "Pay mess fee").
- due: local date-time "YYYY-MM-DDTHH:MM" when it must be done or starts. Resolve "tomorrow", "Friday",
  "kal", "parso", "subah", "shaam", "raat" from Now. If only a date is known, use 09:00 for a start-type event
  and 18:00 for a deadline. null if there is no date at all.
- urgency: "high" if due within 24 hours, or marked urgent/important/last date/final, or money/exam/interview;
  "normal" for most dated tasks; "low" for nice-to-do things with no real deadline.
- alarm: true when missing it has a real cost and it has a time: exams, classes, interviews, meetings, calls,
  submissions, payments with a last date, trains/flights. false for vague or low-urgency things and anything
  with no time.
- why: one short line saying what on screen this came from.

Ignore ads, app menus, navigation, timestamps of old messages, other people's tasks that don't involve {owner},
and anything already done. Never invent dates or tasks. If nothing on screen is a task, return no tasks and say why
in none_reason."""

SCHEMA = {
    "type": "object",
    "properties": {
        "tasks": {"type": "array", "maxItems": 3, "items": {
            "type": "object",
            "properties": {
                "title": {"type": "string"},
                "due": {"type": ["string", "null"]},
                "urgency": {"type": "string", "enum": ["low", "normal", "high"]},
                "alarm": {"type": "boolean"},
                "why": {"type": "string"},
            },
            "required": ["title", "due", "urgency", "alarm", "why"],
        }},
        "none_reason": {"type": ["string", "null"]},
    },
    "required": ["tasks", "none_reason"],
}

_DUE = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$")
_SECRET = re.compile(r"\b(otp|password|passcode|cvv|upi pin)\b", re.I)


def clean(out: dict) -> dict:
    tasks = []
    for t in (out.get("tasks") or [])[:3]:
        if not isinstance(t, dict):
            continue
        title = " ".join(str(t.get("title") or "").split())[:80]
        if len(title) < 3 or _SECRET.search(title):
            continue
        due = t.get("due")
        due = due if isinstance(due, str) and _DUE.match(due) else None
        urgency = t.get("urgency") if t.get("urgency") in ("low", "normal", "high") else "normal"
        tasks.append({"title": title, "due": due, "urgency": urgency,
                      "alarm": bool(t.get("alarm")) and due is not None,
                      "why": " ".join(str(t.get("why") or "").split())[:140]})
    reason = out.get("none_reason")
    return {"tasks": tasks, "none_reason": (str(reason)[:160] if reason and not tasks else None)}


def find(llm_url: str, screen: str, app: str, now: str, tz: str = "IST", owner: str = "", timeout: float = 60) -> dict:
    body = json.dumps({
        "messages": [{"role": "system", "content": SYSTEM.format(owner=owner[:40] or "the owner", now=now[:40], tz=tz[:20],
                                                                  app=app[:60] or "unknown")},
                     {"role": "user", "content": "Screen text:\n" + screen[:7000]}],
        "temperature": 0.1, "max_tokens": 500, "chat_template_kwargs": {"enable_thinking": False},
        "lora": [{"id": 0, "scale": 0.0}],
        "response_format": {"type": "json_schema", "json_schema": {"name": "screen_tasks", "schema": SCHEMA}},
    }).encode()
    req = urllib.request.Request(llm_url.rstrip("/") + "/v1/chat/completions", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return clean(json.loads(json.loads(r.read())["choices"][0]["message"]["content"]))
