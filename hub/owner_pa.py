"""The owner writes "PA, …" in some chat. Is it an instruction to PA right now ("PA, summarize this for her", "PA tell him
the address I sent"), or just talk about PA ("PA can do this and that", "I built PA")? If it's an instruction, PA's
message for that chat, made from the chat's recent messages only (nothing else about the owner)."""
from __future__ import annotations

import json
import urllib.request

SCHEMA = {
    "type": "object",
    "properties": {"addressed": {"type": "boolean"}, "message": {"type": ["string", "null"]}},
    "required": ["addressed", "message"],
}

SYSTEM = """You are PA, {owner}'s AI assistant. {owner} just wrote a message in a WhatsApp chat with {chat}.
Recent messages in this chat (oldest first; "Me" = {owner}):
{recent}

{owner}'s new message: "{text}"

1) addressed = true ONLY if {owner} is directly asking/telling PA to do something right now in this chat
   (e.g. "PA, summarize this for her", "PA batao isko kal ka plan", "PA explain this to him", "@PA translate that").
   addressed = false if {owner} is talking ABOUT PA to the other person (what PA can do, that PA exists, praising or
   joking about PA, "PA will remind me"), or the message isn't really for PA.
2) If addressed: message = what PA posts in this chat to do it, addressed to the people in the chat, using ONLY the
   chat messages above (no other facts about {owner}). Short and clear, same language/script the chat uses. If the
   request can't be done from these messages, say so in one short line. If not addressed: message = null.
Reply as JSON."""


def decide(llm_url: str, owner: str, chat: str, text: str, recent: list[dict], timeout: float = 40) -> dict:
    lines = "\n".join(f"{'Me' if r.get('me') else (str(r.get('who') or chat))[:30]}: {str(r.get('text', ''))[:400]}"
                      for r in recent[-25:]) or "(none visible)"
    body = json.dumps({
        "messages": [{"role": "system", "content": SYSTEM.format(owner=owner[:40] or "the owner", chat=chat[:40] or "someone",
                                                                 recent=lines, text=text[:500].replace('"', "'"))},
                     {"role": "user", "content": "Decide and write."}],
        "temperature": 0.2, "max_tokens": 350, "chat_template_kwargs": {"enable_thinking": False},
        "lora": [{"id": 0, "scale": 0.0}],
        "response_format": {"type": "json_schema", "json_schema": {"name": "owner_pa", "schema": SCHEMA}},
    }).encode()
    req = urllib.request.Request(llm_url.rstrip("/") + "/v1/chat/completions", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        out = json.loads(json.loads(r.read())["choices"][0]["message"]["content"])
    msg = str(out.get("message") or "").strip()
    ok = bool(out.get("addressed")) and bool(msg)
    return {"addressed": ok, "message": ("🤖 PA: " + msg[:900]) if ok else None}
