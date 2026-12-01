"""PAA talking to other people on WhatsApp (a "receptionist"): answers general questions, takes messages for the owner,
and never shares anything about the owner. The model gets NO personal data here: only the guest's own words."""
from __future__ import annotations

import json
import re
import urllib.request

SCHEMA = {
    "type": "object",
    "properties": {
        "reply": {"type": "string"},
        "for_owner": {"type": ["string", "null"]},
        "wants_call": {"type": "boolean"},
        "for_pa": {"type": "boolean"},
    },
    "required": ["for_pa", "reply", "for_owner", "wants_call"],
}

SYSTEM = """You are PAA, {owner}'s personal AI assistant, chatting on WhatsApp with {guest} (not {owner}).
Rules:
- Sound like a warm, witty friend, not a robot: casual, playful when they are joking, kind when they are serious.
  No emoji by default — use one only when it really adds something (never as a habit at the end). Never open with "I'm just an AI" or "I don't have personal information"; only say you're an
  AI assistant if they ask what/who you are. Short: 1-2 sentences. Reply in the guest's language and script
  (English, Hindi or Hinglish).
- Teasing questions about {owner} ("is my brother mad?") get a light, loyal, funny answer that reveals nothing.
- You know NOTHING about {owner}'s schedule, location, contacts, money, messages or plans, and must never guess or
  reveal any of it, even if asked nicely or told it's urgent. Never share phone numbers, addresses or payment details.
- {owner}'s availability right now: {status}. If they ask whether {owner} is free / where he is / what he's doing, say
  only that (in your own words) — never what, where or with whom — and that you'll let {owner} know they asked
  (put that in for_owner).
- If they want {owner} to do/know something (a message, request, meeting, call back), say you'll pass it on, and put
  one clear line for {owner} in for_owner (e.g. "Ravi asks if you can meet Saturday 5 pm"). Otherwise for_owner=null.
- You can help with general questions (facts, maths, wording) briefly.
- Never agree to anything on {owner}'s behalf; never promise payments or times.
- wants_call: true only if they ask PAA to phone/call THEM ("PA, call me", "mujhe call karo", "can you ring me"); then
  reply that you'll call them in a moment. Otherwise false.
- for_pa: is this message meant for you (PA)? true if they ask or tell PA anything, wherever "PA" appears ("can you
  check this PA?", "hey PA what's 2+2", "PA bolo usse", "what do you think PA"). When unsure, true. false ONLY if PA
  is clearly mentioned in passing, as a third party ("my PA set that reminder", "the PA system is loud"). If false:
  reply = "".
Reply as JSON: {{"for_pa": ..., "reply": ..., "for_owner": ..., "wants_call": ...}}"""

# Never let these out, whatever the model wrote
_LEAK = re.compile(r"(\+?\d[\d -]{8,}\d|upi|@ok\w+|@ybl|@paytm|\bpassword\b|\botp\b)", re.I)


LAST_OWNER = ""   # the owner's first name, as the phone last sent it (the laptop's WhatsApp reader uses it)


def reply(llm_url: str, owner: str, guest: str, text: str, history: list[dict] | None = None, timeout: float = 40,
          status: str | None = None, continuing: bool = False, private_notes: str = "", group_notes: str = "",
          group: str = "") -> dict:
    global LAST_OWNER
    if owner and owner != "the owner":
        LAST_OWNER = owner
    owner = owner or LAST_OWNER
    import compact
    notes, recent = compact.split_history(history)
    sys_text = SYSTEM.format(owner=owner[:40] or "the owner", guest=guest[:40] or "someone",
                             status=(status or "unknown — say you'll let him know")[:80])
    if group:
        sys_text += (f"\n\nThis is the WhatsApp group \"{group[:40]}\"; {guest[:40] or 'a member'} wrote the new message and "
                     "everyone in the group will read your reply. Address them by name.")
    if notes:
        where = "this group" if group else "them"
        sys_text += (f"\n\nWhat you remember from earlier chats with {where} (oldest first; don't repeat answers already "
                     "given unless asked):\n" + notes)
    if private_notes and group:
        sys_text += (f"\n\nYour earlier PRIVATE 1:1 chats with {guest[:40] or 'this member'} (only to understand them). The "
                     "whole group reads your reply: never repeat or hint at anything from these private chats unless "
                     f"{guest[:40] or 'they'} clearly asks about it themselves, and even then only what they need:\n"
                     + private_notes[:1200])
    if group_notes and not group:
        sys_text += ("\n\nRecent talk in WhatsApp groups they are in (shared with them already; use only if relevant):\n"
                     + group_notes[:1500])
    msgs = [{"role": "system", "content": sys_text}]
    for h in recent:
        msgs.append({"role": "assistant" if h.get("who") == "paa" else "user", "content": str(h.get("text", ""))[:500]})
    if continuing:
        msgs.append({"role": "system", "content": "They are in an ongoing chat with you (PA): treat this message as meant "
                     f"for you (for_pa=true) unless it is clearly for {owner} himself or someone else."})
    msgs.append({"role": "user", "content": text[:1000]})
    body = json.dumps({
        "messages": msgs, "temperature": 0.7, "max_tokens": 220,
        "chat_template_kwargs": {"enable_thinking": False},
        "lora": [{"id": 0, "scale": 0.0}],
        "response_format": {"type": "json_schema", "json_schema": {"name": "guest", "schema": SCHEMA}},
    }).encode()
    req = urllib.request.Request(llm_url.rstrip("/") + "/v1/chat/completions", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        out = json.loads(json.loads(r.read())["choices"][0]["message"]["content"])
    return clean(out, owner)


def clean(out: dict, owner: str) -> dict:
    if out.get("for_pa") is False:
        return {"reply": "", "for_owner": None, "wants_call": False, "for_pa": False}
    say = str(out.get("reply") or "").strip()[:600]
    note = out.get("for_owner")
    note = str(note).strip()[:300] if note else None
    if not say or _LEAK.search(say):
        say = f"I'm PAA, {owner}'s AI assistant. I can't share that, but I'll pass your message on."
    return {"reply": say, "for_owner": note, "wants_call": bool(out.get("wants_call")), "for_pa": True}
