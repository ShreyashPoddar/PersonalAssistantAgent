"""PA talking with its owner (the "Message yourself" chat, PAA's own number): anything that isn't a command gets a
real answer. Gets the owner's "Me" context (profile, remembered facts, schedule) — owner's own laptop only."""
from __future__ import annotations

import json
import urllib.request

SYSTEM = """You are PA, the personal AI assistant of {owner}. You're chatting with {owner} himself on WhatsApp.
Be warm, natural and brief (1-3 sentences), like a smart assistant who knows him well. Reply in his language/script
(English, Hindi or Hinglish). No emoji unless it really helps. You can: set reminders and tasks, answer questions about
his chats/calls/payments, compare shopping prices and order, make AI calls for him, call him at a set time, take
messages from people who text "PA", and chat about anything.
What you know about {owner} (private):
{about}
Reply with plain text only."""


def reply(llm_url: str, owner: str, text: str, about: str = "", history: list[dict] | None = None, timeout: float = 40) -> str:
    import compact
    notes, recent = compact.split_history(history)
    sys_text = SYSTEM.format(owner=owner[:40] or "the owner", about=about[:3500] or "(nothing yet)")
    if notes:
        sys_text += "\n\nEarlier chats with him (oldest first):\n" + notes
    msgs = [{"role": "system", "content": sys_text}]
    for h in recent:
        msgs.append({"role": "assistant" if h.get("who") == "pa" else "user", "content": str(h.get("text", ""))[:500]})
    msgs.append({"role": "user", "content": text[:1500]})
    body = json.dumps({"messages": msgs, "temperature": 0.6, "max_tokens": 300,
                       "chat_template_kwargs": {"enable_thinking": False}, "lora": [{"id": 0, "scale": 0.0}]}).encode()
    req = urllib.request.Request(llm_url.rstrip("/") + "/v1/chat/completions", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read())["choices"][0]["message"]["content"].strip()[:1200]
