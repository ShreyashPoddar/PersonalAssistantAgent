"""PAA joining the owner's own phone call ("Oyee PA, …"): the recent transcript of both sides (made on the phone, sent
only to the owner's laptop) + the owner's request → a short spoken reply, and optionally a task/reminder."""
from __future__ import annotations

import json
import urllib.request

SCHEMA = {
    "type": "object",
    "properties": {
        "say": {"type": "string"},
        "task": {"type": ["object", "null"], "properties": {"title": {"type": "string"}, "when": {"type": ["string", "null"]}},
                 "required": ["title", "when"]},
    },
    "required": ["say", "task"],
}

SYSTEM = """You are PAA, {owner}'s AI assistant, listening in on {owner}'s phone call because {owner} called you in
("Oyee PA"). Both people on the call will hear your answer, so be brief (1-2 short sentences), natural and polite.
Now: {now}.
Recent call transcript (speech-to-text, may have mistakes; "Owner" = {owner}, "Other" = the other person):
{transcript}

{asker_rule}
Do what is asked, using the transcript: answer questions about what was said, summarise, confirm details, or
note/remind something. If {owner} wants something remembered, reminded or done later, also return task =
{{"title": short task in {owner}'s words, "when": "YYYY-MM-DD HH:MM" if a time was said or agreed, else null}};
otherwise task = null. Never invent details that aren't in the transcript; if unsure, say so briefly.
Reply in the language {owner} used (English / Hindi / Hinglish; Hindi in Devanagari). Reply as JSON."""


ASK_OWNER = "{owner} is the one asking you now.
{about}"
ASK_OTHER = ("The OTHER person on the call is asking you now, not {owner}. Help them politely, but never share anything about "
             "{owner} beyond what was said on this call (no plans, location, contacts, money); about {owner}'s availability "
             "you may only say: {status}. If they want {owner} to "
             "do or know something, say you'll note it for {owner} and return it as task (title written for {owner}, "
             "e.g. \"Call Ravi back about the file\").")


def assist(llm_url: str, owner: str, command: str, transcript: list[dict], now: str, timeout: float = 40,
           asker: str = "owner", about: str = "", status: str | None = None) -> dict:
    lines = "\n".join(f"{'Owner' if t.get('who') == 'owner' else 'Other'}: {str(t.get('text', ''))[:300]}"
                      for t in transcript[-40:]) or "(nothing yet)"
    body = json.dumps({
        "messages": [{"role": "system", "content": SYSTEM.format(
            owner=owner[:40] or "the owner", now=now[:40], transcript=lines,
            asker_rule=(ASK_OTHER if asker == "other" else ASK_OWNER).format(
                owner=owner[:40] or "the owner", status=(status or "that you'll let him know")[:80],
                about=("What you know about " + (owner[:40] or "the owner") + " (private, for helping him only):
" + about[:3500]) if about else ""))},
                     {"role": "user", "content": command[:400]}],
        "temperature": 0.2, "max_tokens": 220, "chat_template_kwargs": {"enable_thinking": False},
        "lora": [{"id": 0, "scale": 0.0}],
        "response_format": {"type": "json_schema", "json_schema": {"name": "assist", "schema": SCHEMA}},
    }).encode()
    req = urllib.request.Request(llm_url.rstrip("/") + "/v1/chat/completions", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        out = json.loads(json.loads(r.read())["choices"][0]["message"]["content"])
    task = out.get("task") if isinstance(out.get("task"), dict) and str(out["task"].get("title") or "").strip() else None
    return {"say": str(out.get("say") or "").strip()[:400], "task": task}
