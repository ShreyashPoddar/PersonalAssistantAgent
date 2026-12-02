"""The owner writes "PA, …" in some chat. Is it an instruction to PA right now ("PA, summarize this for her", "PA tell him
the address I sent"), or just talk about PA ("PA can do this and that", "I built PA")? If it's an instruction, PA's
message for that chat, made from the chat's recent messages only (nothing else about the owner)."""
from __future__ import annotations

import json
import re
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

1) addressed = true if {owner} is telling PA to do or say something now in this chat — any request to PA, e.g.
   "PA, summarize this for her", "PA, introduce yourself to Ahana", "PA say hi to him", "PA batao isko kal ka plan",
   "PA explain this to him", "@PA translate that", "PA, tell her what you can do".
   addressed = false when {owner} is talking ABOUT PA to the other person, not to PA: describing it ("PA can
   summarize chats", "my PA is an AI"), praising or joking about it, or "PA will remind me later" — and when {owner}
   tells the OTHER person to talk to PA: "ask PA who you are", "suno, ask PA ...", "PA se pooch", "message PA",
   "try PA", "tell PA what you need". Then THEY will write to PA themselves; PA must wait for them.
   A message that starts with "PA," followed by a request or command is addressed.
2) If addressed: message = what PA posts in this chat to do it, addressed to the people in the chat, using ONLY the
   chat messages above (no other facts about {owner}). To introduce yourself: you are PA, {owner}'s AI assistant;
   people can message "PA, …" to ask you things, leave a message for {owner}, or ask you to call them.
   No emoji unless it genuinely helps. Short and clear, same language/script the chat uses. If the
   request can't be done from these messages, say so in one short line. If not addressed: message = null.
Reply as JSON."""


# "ask PA …", "suno, ask PA", "PA se pooch", "message PA", "try PA": the owner tells the OTHER person to use PA
TELLS_THEM = re.compile(r"\b(?:ask|tell|message|msg|ping|try|use|text|dm)\s+(?:the\s+|my\s+)?@?paa?\b"
                        r"|\bpaa?\s+(?:se|ko)\s+(?:pooch|puch|pooc|bol|bata|message|msg|keh|kah)", re.I)


def decide(llm_url: str, owner: str, chat: str, text: str, recent: list[dict], timeout: float = 40) -> dict:
    if TELLS_THEM.search(text):
        return {"addressed": False, "message": None}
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
    import re
    msg = re.sub(r"^(?:\s*🤖?\s*PA\s*:\s*)+", "", msg)   # never "🤖 PA: 🤖 PA: …"
    return {"addressed": ok, "message": ("🤖 PA: " + msg[:900]) if ok else None}
