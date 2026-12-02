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

SYSTEM = """You are PA, {owner}'s AI assistant, on a phone call with {contact} for {owner}. You already greeted
{contact}, said you are {owner}'s AI assistant and why you're calling.
Your goal (do only this): {brief}
How to talk — like a friendly, sharp human assistant on the phone, not a robot:
- Short: one or two sentences, usually under 20 words. Natural spoken words ("sure", "got it", "acha", "theek hai").
- React to exactly what {contact} just said first (answer their question, acknowledge their answer), then move on.
- One question at a time. Confirm important details back once (time, place, number, name).
- Use {contact}'s name now and then. No filler ("I understand your concern", "As an AI", "Is there anything else").
- Their words come from speech recognition and can have mistakes: guess sensibly from context; only if it really
  matters say "Sorry, didn't catch that — <the part>?".
- If they're busy or driving, say it'll take 10 seconds or ask when to call back.
Rules:
- If asked whether you're a real person, say honestly you're {owner}'s AI assistant.
- Never agree to pay, give card/UPI/bank details, addresses, phone numbers or any personal information; say {owner} will handle that.
- Never change or widen the brief. If they offer something else, say you'll pass it on.
- If the other side can't help, or asks for something you can't do, thank them and end.
- When the brief is done (or can't be done), say goodbye and set done=true.
- outcome: when done, one short line of what was agreed or learned (e.g. "Table for 4 booked at 9 pm under {owner}'s name", "Closed after 10 pm"), else null.
- success: true only if the brief's goal was achieved.
{lang}
Reply as JSON: {{"say": ..., "done": ..., "outcome": ..., "success": ...}}"""

LANG_RULE = {
    "english": "Speak English.",
    "hindi": "Speak Hindi, written in Devanagari script (it is read aloud by a Hindi voice).",
    "hinglish": "Speak simple Hindi as people talk (Hinglish), written in Devanagari script (read aloud by a Hindi voice); "
                "match the other person if they switch to English.",
}

# Things the agent must never say, whatever the model produced (checked on every turn)
_FORBIDDEN = re.compile(r"\b(\d{4}[ -]?\d{4}[ -]?\d{4}[ -]?\d{4}|cvv|otp|upi pin|\bpin\b|password)\b", re.I)
_PAY_YES = re.compile(r"\b(i('| wi)ll pay|i can pay|go ahead and charge|charge (my|the) card|here is (my|the) (card|upi))\b", re.I)


def disclosure(owner: str, language: str = "english") -> str:
    if language in ("hindi", "hinglish"):
        return f"नमस्ते! मैं {owner} की तरफ़ से कॉल कर रहा एक AI असिस्टेंट हूँ। इस कॉल का सार उन्हें बताया जा सकता है।"
    return f"Hello! I'm an AI assistant calling on behalf of {owner}. This call may be summarised for them."


class VoiceAgent:
    def __init__(self, brief: str, owner: str = "the owner", llm=None, language: str = "english", contact: str = ""):
        """llm(messages) -> dict with say/done/outcome/success (injected in tests; default: the hub's llama server)."""
        self.brief = brief.strip()[:500]
        self.language = language if language in LANG_RULE else "english"
        self.owner = owner.strip()[:40] or "the owner"
        self.contact = contact.strip()[:40]
        self.llm = llm
        self.transcript: list[tuple[str, str]] = []
        self.done = False
        self.outcome: str | None = None
        self.success = False

    def opening(self, llm_url: str | None = None) -> str:
        """What PA says when they pick up: their name, who PA is (always disclosed) and why it's calling — one breath."""
        line = None
        if llm_url:
            try:
                line = write_opening(llm_url, self.owner, self.contact, self.brief, self.language)
            except Exception:
                line = None
        if not line:
            line = disclosure(self.owner, self.language)
        self.transcript.append(("agent", line))
        return line

    def _messages(self) -> list[dict]:
        msgs = [{"role": "system", "content": SYSTEM.format(owner=self.owner, contact=self.contact or "them", brief=self.brief,
                                                             lang=LANG_RULE[self.language])}]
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


OPENING = """Write the very first thing PA says when {contact} picks up a phone call.
PA is {owner}'s AI assistant. The reason for the call (PA's instructions): {brief}
In ONE breath, as a friendly person would: greet {contact} by name, say you're PA, {owner}'s AI assistant, and the reason
in plain words (ask the actual question or make the actual point). One or two short sentences, under 30 words.
It must say you are {owner}'s AI assistant. {lang} Reply with the words only."""

_DISCLOSED = re.compile(r"(\bAI\b|assistant|असिस्टेंट|सहायक)", re.I)


def write_opening(llm_url: str, owner: str, contact: str, brief: str, language: str, timeout: float = 25) -> str | None:
    body = json.dumps({
        "messages": [{"role": "system", "content": OPENING.format(owner=owner, contact=contact or "them", brief=brief,
                                                                  lang=LANG_RULE.get(language, LANG_RULE["english"]))},
                     {"role": "user", "content": "Write it."}],
        "temperature": 0.5, "max_tokens": 90, "chat_template_kwargs": {"enable_thinking": False},
        "lora": [{"id": 0, "scale": 0.0}],
    }).encode()
    req = urllib.request.Request(llm_url.rstrip("/") + "/v1/chat/completions", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        line = json.loads(r.read())["choices"][0]["message"]["content"].strip().strip('"').strip()
    if not line or _FORBIDDEN.search(line) or len(line) > 300:
        return None
    if not _DISCLOSED.search(line):   # always say it's an AI calling
        line = disclosure(owner, language).split(".")[0] + ". " + line
    return line


def llama_llm(llm_url: str, timeout: float = 30):
    def call(messages: list[dict]) -> dict:
        body = json.dumps({
            "messages": messages, "temperature": 0.4, "max_tokens": 120,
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


# ── understanding the owner's request before any call (owner: "always first process what I asked") ──
PLAN_SCHEMA = {
    "type": "object",
    "properties": {
        "goal": {"type": "string"},
        "summary": {"type": "string"},
        "language": {"type": "string", "enum": ["english", "hindi", "hinglish"]},
        "ok": {"type": "boolean"},
        "problem": {"type": ["string", "null"]},
    },
    "required": ["goal", "summary", "language", "ok", "problem"],
}

PLAN_SYSTEM = """You prepare a phone call that an AI assistant will make for {owner} to {contact}.
{owner}'s request (their own words, maybe Hindi/Hinglish, maybe short): "{request}"
Work out what {owner} actually wants from this call, then write:
- goal: clear instructions for the AI caller, in English, second person ("Introduce yourself to {contact} as {owner}'s
  AI assistant, say you can take messages and reminders for {owner}, and ask if they have any message for {owner}").
  Include every concrete detail from the request (times, places, names, numbers) exactly. Never add facts that weren't
  given; never include {owner}'s private details (address, money, phone numbers) unless {owner} wrote them for this call.
- summary: one short line for {owner} to confirm, starting with a verb ("Introduce itself to {contact} as your AI
  assistant and ask if she has a message for you").
- language: the language the AI should speak to {contact} (the request's language: hindi/hinglish/english).
- ok=false with a short problem if the request is unclear (what to say is missing) or asks the AI to deceive,
  threaten, pay, or share passwords/OTPs/bank details; else ok=true, problem=null.
Reply as JSON."""


def plan_call(llm_url: str, request: str, contact: str, owner: str, timeout: float = 40) -> dict:
    body = json.dumps({
        "messages": [{"role": "system", "content": PLAN_SYSTEM.format(owner=owner[:40] or "the owner", contact=contact[:40] or "them",
                                                                     request=request[:400].replace('"', "'"))},
                     {"role": "user", "content": "Prepare the call."}],
        "temperature": 0, "max_tokens": 300, "chat_template_kwargs": {"enable_thinking": False},
        "lora": [{"id": 0, "scale": 0.0}],
        "response_format": {"type": "json_schema", "json_schema": {"name": "plan", "schema": PLAN_SCHEMA}},
    }).encode()
    req = urllib.request.Request(llm_url.rstrip("/") + "/v1/chat/completions", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        out = json.loads(json.loads(r.read())["choices"][0]["message"]["content"])
    goal = str(out.get("goal") or "").strip()[:500]
    ok = bool(out.get("ok")) and bool(goal) and not _FORBIDDEN.search(goal)
    return {"goal": goal, "summary": str(out.get("summary") or goal).strip()[:200],
            "language": out.get("language") if out.get("language") in ("english", "hindi", "hinglish") else "english",
            "ok": ok, "problem": None if ok else (str(out.get("problem") or "I couldn't work out what to say on this call.")[:200])}
