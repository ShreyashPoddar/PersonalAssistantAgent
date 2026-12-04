"""Ask-my-phone: questions about the owner's own data (messages, chats, SMS, calls, tasks, money, memory), answered by
the laptop model from snippets the PHONE found in its own stores. Nothing here goes to the cloud; nothing is logged.

Two steps so the phone only sends what's relevant:
  plan(question)            -> search words in every script the data may use (English, Hinglish, Devanagari),
                               which stores to look in, and how far back
  answer(question, snippets) -> a short answer in the owner's language, only from the snippets
"""
from __future__ import annotations

import json
import re
import urllib.request

SOURCES = ["chats", "sms", "calls", "tasks", "money", "memory", "contacts", "calendar"]

PLAN_SCHEMA = {
    "type": "object",
    "properties": {
        "keywords": {"type": "array", "items": {"type": "string"}, "maxItems": 16},
        "people": {"type": "array", "items": {"type": "string"}, "maxItems": 4},
        "sources": {"type": "array", "items": {"type": "string", "enum": SOURCES}},
        "days": {"type": "integer"},
    },
    "required": ["keywords", "people", "sources", "days"],
}

PLAN_SYSTEM = """The owner asks a question about their own phone data. Plan the search; do not answer.
- keywords: the words that would appear IN the messages/records that answer it, in every form they may be written:
  English, Hinglish (Hindi in Latin letters) and Hindi in Devanagari. E.g. "trip kab hai?" -> ["trip", "travel", "ticket",
  "train", "flight", "goa", "ट्रिप", "यात्रा"]; "how much did I pay Rahul" -> ["rahul", "paid", "sent", "upi"]. Lowercase.
  Leave out question words (kya, kab, what, when, mera).
- people: names of people or chats the question is about ("rahul", "mom", "hackstreet boys"), else [].
- sources: where to look: chats (WhatsApp etc.), sms, calls (call log), tasks (reminders/to-dos), money (bank
  payments, who owes whom), memory (facts the owner told PAA), contacts, calendar. Several if unsure.
- days: how far back to look (today=1, yesterday=2, this week=7, this month=31, unspecified=30, "ever"=365)."""

ANSWER_SYSTEM = """You answer the owner's question about their own phone using ONLY the records below (their messages,
SMS, calls, tasks, payments, notes). Today is {now}.
- Answer directly and briefly (1-4 sentences, or a short list). Quote names, times and amounts exactly as in the records.
- If the records don't contain the answer, say so plainly and say what you did find; never invent.
- Reply in the SAME language and script as the question: Devanagari Hindi -> Devanagari Hindi; Hinglish -> Hinglish;
  English -> English.
- Times in records are local. Say "today"/"yesterday" when it fits."""

_DEV = re.compile(r"[ऀ-ॿ]")
_HINGLISH = re.compile(r"\b(kya|kab|kaun|kisne|kitna|kitne|kahan|mera|meri|mere|hai|tha|thi|bola|kaha|bhai|kal|aaj|batao|bata)\b", re.I)


def language(q: str) -> str:
    if _DEV.search(q):
        return "hindi"
    return "hinglish" if len(_HINGLISH.findall(q)) >= 1 else "english"


def _chat(llm_url: str, messages: list, schema: dict | None, max_tokens: int, timeout: float) -> str:
    body = {"messages": messages, "temperature": 0, "max_tokens": max_tokens,
            "chat_template_kwargs": {"enable_thinking": False}, "lora": [{"id": 0, "scale": 0.0}]}
    if schema:
        body["response_format"] = {"type": "json_schema", "json_schema": {"name": "plan", "schema": schema}}
    req = urllib.request.Request(llm_url.rstrip("/") + "/v1/chat/completions", json.dumps(body).encode(),
                                 {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read())["choices"][0]["message"]["content"]


def _str_list(v) -> list:
    """A model field that should be a list of strings: a bare string becomes one item (never a list of letters)."""
    if isinstance(v, str):
        return [v]
    return [x for x in v if isinstance(x, (str, int, float))] if isinstance(v, list) else []


def clean_plan(raw: dict, question: str) -> dict:
    if not isinstance(raw, dict):
        raw = {}
    people = _str_list(raw.get("people"))
    kws = []
    for k in _str_list(raw.get("keywords")) + people:
        k = str(k).strip().lower()[:40]
        if k and k not in kws and len(k) >= 2:
            kws.append(k)
    src = [s for s in _str_list(raw.get("sources")) if s in SOURCES] or ["chats", "sms", "tasks", "money", "memory"]
    try:
        days = max(1, min(400, int(raw.get("days") or 30)))
    except (TypeError, ValueError):
        days = 30
    return {"keywords": kws[:20], "people": [str(p).strip().lower()[:40] for p in people][:4],
            "sources": src, "days": days, "language": language(question)}


def plan(llm_url: str, question: str, now: str, timeout: float = 30) -> dict:
    out = _chat(llm_url, [{"role": "system", "content": PLAN_SYSTEM},
                          {"role": "user", "content": f"Now: {now}\nQuestion: {question[:300]}"}], PLAN_SCHEMA, 250, timeout)
    try:
        return clean_plan(json.loads(out), question)
    except ValueError:
        return clean_plan({}, question)


def format_snippets(snippets: list[dict], budget: int = 9000) -> str:
    lines, used = [], 0
    # the owner's "Me" context (profile, remembered facts, schedule) goes first and whole
    for s in sorted(snippets, key=lambda s: s.get("src") != "me"):
        cap = 3600 if s.get("src") == "me" else 600
        line = f"[{str(s.get('src', ''))[:10]} · {str(s.get('when', ''))[:20]} · {str(s.get('title', ''))[:40]}] {str(s.get('text', ''))[:cap]}"
        if used + len(line) > budget:
            break
        lines.append(line)
        used += len(line)
    return "\n".join(lines) or "(no records found)"


def answer(llm_url: str, question: str, now: str, snippets: list[dict], timeout: float = 60) -> str:
    lang = {"hindi": "Answer in Hindi (Devanagari).", "hinglish": "Answer in Hinglish (Hindi in Latin letters).",
            "english": "Answer in English."}[language(question)]
    msgs = [{"role": "system", "content": ANSWER_SYSTEM.format(now=now)},
            {"role": "user", "content": f"Records:\n{format_snippets(snippets)}\n\nQuestion: {question[:300]}\n{lang}"}]
    return _chat(llm_url, msgs, None, 300, timeout).strip()
