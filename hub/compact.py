"""Shrinks one finished WhatsApp conversation with PA into a short note — that person's context window lives on the
phone (ChatMemory.kt); the laptop only writes the note and keeps nothing."""
from __future__ import annotations

import json
import urllib.request

SYSTEM = """You keep the memory of PA, an AI assistant that chats on WhatsApp for its owner{owner}.
{what}
Write ONE short note (at most 60 words, plain text, English) that PA will read before its next chat with {who}:
what they asked or told PA, what PA answered or promised, anything still pending (a call, a message passed to the
owner, a question PA couldn't answer), their language if not English, and how they like to be addressed.
"He"/"him" in their messages usually means the owner, not PA. Leave out anything that didn't come up (no "no
pending items", no "language is English"). Skip greetings and small talk. Never invent anything. If nothing worth keeping happened, write "Small talk only."
Reply with the note only."""


def _lines(turns: list[dict], who: str) -> str:
    def name(w: str) -> str:
        return "PA" if w in ("paa", "pa") else ("Owner" if w == "owner" else ("Member" if who.startswith("the group") else who))
    return "\n".join(f"{name(str(t.get('who') or ''))}: {str(t.get('text') or '')[:500]}" for t in turns[-40:])


def compact(llm_url: str, kind: str, name: str, notes: list[str], turns: list[dict], owner: str = "",
            timeout: float = 40) -> str:
    who = ("the owner" if kind == "owner" else f"the group \"{name[:40]}\"" if kind == "group"
           else (name[:40] or "this person"))
    parts = []
    if notes:
        parts.append("Earlier notes (oldest first):\n" + "\n".join(f"- {str(n)[:700]}" for n in notes[:6]))
    if turns:
        parts.append("Conversation (oldest first):\n" + _lines(turns, who))
    what = ("Merge everything below into one note." if notes and not turns else
            "Summarise the conversation below.") + (
        " It is a group chat: messages read \"Name: text\"; keep who said or asked what." if kind == "group" else "") + "\n\n" + "\n\n".join(parts)
    body = json.dumps({
        "messages": [{"role": "system", "content": SYSTEM.format(owner=f" {owner[:40]}" if owner else "", what=what, who=who)},
                     {"role": "user", "content": "Write the note."}],
        "temperature": 0.2, "max_tokens": 160, "chat_template_kwargs": {"enable_thinking": False},
        "lora": [{"id": 0, "scale": 0.0}],
    }).encode()
    req = urllib.request.Request(llm_url.rstrip("/") + "/v1/chat/completions", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read())["choices"][0]["message"]["content"].strip()[:600]


def split_history(history: list[dict] | None, last: int = 12) -> tuple[str, list[dict]]:
    """A phone context window → (the notes as one text block, the recent messages)."""
    h = [x for x in (history or []) if isinstance(x, dict)]
    notes = "\n".join("- " + str(x.get("text") or "")[:700] for x in h if x.get("who") == "summary")[:2500]
    return notes, [x for x in h if x.get("who") != "summary"][-last:]
