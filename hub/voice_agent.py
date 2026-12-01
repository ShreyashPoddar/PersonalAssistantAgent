"""P4-T3: the hub's AI caller. It follows the owner's BRIEF (a bounded goal typed or said on the phone, e.g. "ask if
they're open till 11 and book a table for 4 at 9 pm"), always says first that it is an AI calling for the owner,
never agrees to pay, share personal details or change the goal, and ends with an outcome the phone turns into a task.

Text in, text out: speech-to-text / text-to-speech and the call audio sit around it (hub/call_bridge.py, P4-T2, needs
the Bluetooth hands-free link to be tested on the owner's phone). Until then /call/simulate runs it against typed
replies so the dialog can be tried and tested.
"""
from __future__ import annotations

import json
import re
import urllib.request

MAX_TURNS = 12

SCHEMA = {
    "type": "object",
    "properties": {
        "say": {"type": "string"},
        "done": {"type": "boolean"},
        "outcome": {"type": ["string", "null"]},
        "success": {"type": "boolean"},
    },
    "required": ["say", "done", "outcome", "success"],
}

SYSTEM = """You are a polite phone assistant making ONE short call for {owner}. Speak simple, short sentences (one or two).
Your brief (do only this): {brief}
Rules:
- You already introduced yourself as an AI assistant calling for {owner}; if asked again, say so honestly.
- Never agree to pay, give card/UPI/bank details, addresses, phone numbers or any personal information; say {owner} will handle that.
- Never change or widen the brief. If they offer something else, say you'll pass it on.
- If the other side can't help, or asks for something you can't do, thank them and end.
- When the brief is done (or can't be done), say goodbye and set done=true.
- outcome: when done, one short line of what was agreed or learned (e.g. "Table for 4 booked at 9 pm under {owner}'s name", "Closed after 10 pm"), else null.
- success: true only if the brief's goal was achieved.
Reply as JSON: {{"say": ..., "done": ..., "outcome": ..., "success": ...}}"""

# Things the agent must never say, whatever the model produced (checked on every turn)
_FORBIDDEN = re.compile(r"\b(\d{4}[ -]?\d{4}[ -]?\d{4}[ -]?\d{4}|cvv|otp|upi pin|\bpin\b|password)\b", re.I)
_PAY_YES = re.compile(r"\b(i('| wi)ll pay|i can pay|go ahead and charge|charge (my|the) card|here is (my|the) (card|upi))\b", re.I)


def disclosure(owner: str) -> str:
    return f"Hello! I'm an AI assistant calling on behalf of {owner}. This call may be summarised for them."


class VoiceAgent:
    def __init__(self, brief: str, owner: str = "the owner", llm=None):
        """llm(messages) -> dict with say/done/outcome/success (injected in tests; default: the hub's llama server)."""
        self.brief = brief.strip()[:300]
        self.owner = owner.strip()[:40] or "the owner"
        self.llm = llm
        self.transcript: list[tuple[str, str]] = []
        self.done = False
        self.outcome: str | None = None
        self.success = False

    def opening(self) -> str:
        line = disclosure(self.owner)
        self.transcript.append(("agent", line))
        return line

    def _messages(self) -> list[dict]:
        msgs = [{"role": "system", "content": SYSTEM.format(owner=self.owner, brief=self.brief)}]
        for who, text in self.transcript:
            msgs.append({"role": "assistant" if who == "agent" else "user", "content": text})
        return msgs

    def hear(self, text: str) -> str:
        """The other side said [text]; returns what the agent says next (empty when the call is over)."""
        if self.done:
            return ""
        self.transcript.append(("them", text.strip()[:500]))
        agent_turns = sum(1 for w, _ in self.transcript if w == "agent")
        if agent_turns >= MAX_TURNS:
            return self._finish("Thank you for your time. Goodbye!", "Call ended: too long without finishing the brief", False)
        try:
            r = self.llm(self._messages())
            say = str(r.get("say") or "").strip()
        except Exception:
            return self._finish("Sorry, I have to go. Thank you, goodbye!", "Call ended: the assistant had a problem", False)
        if not say or _FORBIDDEN.search(say) or _PAY_YES.search(say):
            say = f"{self.owner} will take care of that directly. Thank you!"
            return self._finish(say, "They asked for payment or personal details; nothing was shared", False)
        if r.get("done"):
            return self._finish(say, str(r.get("outcome") or "").strip()[:200] or None, bool(r.get("success")))
        self.transcript.append(("agent", say))
        return say

    def _finish(self, say: str, outcome: str | None, success: bool) -> str:
        self.transcript.append(("agent", say))
        self.done, self.outcome, self.success = True, outcome, success
        return say

    def result(self) -> dict:
        return {"done": self.done, "outcome": self.outcome, "success": self.success,
                "transcript": [{"who": w, "text": t} for w, t in self.transcript]}


def llama_llm(llm_url: str, timeout: float = 30):
    def call(messages: list[dict]) -> dict:
        body = json.dumps({
            "messages": messages, "temperature": 0, "max_tokens": 200,
            "chat_template_kwargs": {"enable_thinking": False},
            "lora": [{"id": 0, "scale": 0.0}],   # plain model: the chat-task adapter is for another job
            "response_format": {"type": "json_schema", "json_schema": {"name": "turn", "schema": SCHEMA}},
        }).encode()
        req = urllib.request.Request(llm_url.rstrip("/") + "/v1/chat/completions", body, {"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return json.loads(json.loads(r.read())["choices"][0]["message"]["content"])
    return call


def simulate(brief: str, replies: list[str], owner: str, llm) -> dict:
    """Run a whole call against scripted replies (text mode)."""
    a = VoiceAgent(brief, owner, llm)
    a.opening()
    for line in replies[:MAX_TURNS + 1]:
        if a.done:
            break
        a.hear(line)
    return a.result()
