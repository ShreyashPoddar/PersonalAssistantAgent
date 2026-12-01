"""The owner's "Me" profile (docs/ME_PROFILE.md): from a chunk of evidence (his chats as PAA saw them, text from his
screen) and the profile so far, the laptop's model returns only NEW or CHANGED facts about the owner. Runs on the
owner's own laptop; nothing is stored here."""
from __future__ import annotations

import json
import urllib.request

SECTIONS = ["Identity", "People", "Education", "Academics", "Skills", "Projects & work", "Goals & plans",
            "Daily rhythm", "Places", "Communication style", "Personality & values", "Interests", "Preferences",
            "Money habits", "Health & well-being", "Digital life", "Commitments", "Boundaries", "PA preferences"]
SENSITIVE = {"Money habits", "Health & well-being", "Boundaries"}

SCHEMA = {
    "type": "object",
    "properties": {"facts": {"type": "array", "maxItems": 12, "items": {
        "type": "object",
        "properties": {
            "section": {"type": "string", "enum": SECTIONS},
            "field": {"type": "string"},
            "value": {"type": "string"},
            "confidence": {"type": "number"},
            "sensitive": {"type": "boolean"},
            "replaces": {"type": ["integer", "null"]},
        },
        "required": ["section", "field", "value", "confidence", "sensitive", "replaces"],
    }}},
    "required": ["facts"],
}

SYSTEM = """You build the private profile of {owner}, the owner of this phone, for his own assistant PA.
Below: what PA knows so far, then new evidence — lines from his chats ("Me:" = {owner}, other names = the people he
talks to, [chat] = the chat they're in) and text that was on his screen ([screen: app]).

Return ONLY facts about {owner} himself (his life, people in his life and how he relates to them, studies, skills,
projects, goals, routine, interests, preferences, style) that are NEW or CHANGED compared to the profile:
- Each fact: a section, a short field name ("branch", "sister", "wake time", "favourite food"), and a short value.
- Only what the evidence supports. Never guess from one vague hint; confidence 0.9+ only if he states it plainly or it
  shows up several times; a habit seen once (one late night) is 0.5-0.6; reasonable inferences 0.5-0.7. Screen text he only read (news, posts, ads, other people's profiles)
  says little about him — use it only for clear interests / habits.
- Facts about other people only as they relate to him ("Riya — elder sister, he calls her di").
- Never copy passwords, OTPs, card / account / phone numbers, addresses or exact amounts.
- sensitive=true for health, money, religion, politics, romance / sexuality, conflicts and boundaries.
- If it updates a profile fact, set replaces = that fact's #id; else null. Skip anything already in the profile or
  marked REJECTED. If nothing new: an empty list.

Profile so far:
{profile}

Reply as JSON."""


def infer(llm_url: str, owner: str, profile: list[dict], evidence: list[dict], timeout: float = 120) -> list[dict]:
    prof = "\n".join(
        f"#{p.get('id')} [{p.get('section')}] {p.get('field')}: {str(p.get('value'))[:160]}"
        + (" (REJECTED)" if p.get("status") == "rejected" else "")
        for p in profile[:250]) or "(empty)"
    ev = []
    for e in evidence[:400]:
        src = str(e.get("src") or "")
        ev.append(f"[{src[:40]}] {str(e.get('text') or '')[:600]}")
    body = json.dumps({
        "messages": [{"role": "system", "content": SYSTEM.format(owner=owner[:40] or "the owner", profile=prof[:9000])},
                     {"role": "user", "content": "New evidence:\n" + "\n".join(ev)[:14000]}],
        "temperature": 0.2, "max_tokens": 1200, "chat_template_kwargs": {"enable_thinking": False},
        "lora": [{"id": 0, "scale": 0.0}],
        "response_format": {"type": "json_schema", "json_schema": {"name": "me_facts", "schema": SCHEMA}},
    }).encode()
    req = urllib.request.Request(llm_url.rstrip("/") + "/v1/chat/completions", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        out = json.loads(json.loads(r.read())["choices"][0]["message"]["content"])
    return clean(out.get("facts") or [])


import re
_SECRET = re.compile(r"(\d[\d -]{7,}\d|@ok\w+|@ybl|@paytm|\bupi\b|\botp\b|\bpassword\b|\bpin\b)", re.I)


def clean(facts: list) -> list[dict]:
    res = []
    for f in facts:
        if not isinstance(f, dict):
            continue
        sec, field, value = str(f.get("section") or ""), str(f.get("field") or "").strip(), str(f.get("value") or "").strip()
        if sec not in SECTIONS or not field or not value or _SECRET.search(value):
            continue
        try:
            conf = max(0.0, min(1.0, float(f.get("confidence") or 0)))
        except (TypeError, ValueError):
            conf = 0.0
        rep = f.get("replaces")
        res.append({"section": sec, "field": field[:60], "value": value[:200], "confidence": round(conf, 2),
                    "sensitive": bool(f.get("sensitive")) or sec in SENSITIVE,
                    "replaces": rep if isinstance(rep, int) else None})
    return res
