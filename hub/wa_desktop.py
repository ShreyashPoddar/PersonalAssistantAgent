"""WhatsApp Desktop (new app) by screen reading: Windows' built-in offline OCR of the WhatsApp window (wa_desktop_ocr.ps1).

The new WhatsApp app shows nothing to accessibility tools, so the hub reads the window like a person would:
  - the open chat's name (top of the right pane), its messages (left-aligned = from them, right-aligned = from the owner),
    and whether the owner's typing box is empty ("Type a message" placeholder);
  - new messages from them go to the phone like every laptop WhatsApp message (Inbox → phone polls /messages);
  - a new "PA …" message is answered by the PHONE (owner's choice), from its WhatsApp notification. If no reply shows
    up in the chat within REPLY_WAIT s, the laptop types PAA's reply itself — owner-approved 2026-12-01, only for "PA"
    messages, only into the chat that's already open, only when the typing box is empty, then gives the keyboard back.
Nothing is saved; screenshots are deleted right after OCR.
"""
from __future__ import annotations

import json
import re
import subprocess
import threading
import time
from pathlib import Path

PS1 = Path(__file__).with_name("wa_desktop_ocr.ps1")
TYPE_PS1 = Path(__file__).with_name("wa_desktop_type.ps1")
EVERY = 3.0
REPLY_WAIT = 25.0
TIME = re.compile(r"\s*\d{1,2}[:.]\d{2}\s*(?:[ap]\.?\s?m\.?)?\s*[✓✔√/]*\s*$", re.I)
PA = re.compile(r"^\s*(?:@|oye+ |oyee |hey )?paa?\b[\s,:!.-]*", re.I)
PLACEHOLDER = re.compile(r"^\s*type a message", re.I)
NOISE = re.compile(r"^(?:today|yesterday|\d{1,2}/\d{1,2}/\d{2,4}|online|typing…?|typing\.\.\.|last seen.*|click here.*)$", re.I)


def snapshot() -> dict | None:
    r = subprocess.run(["powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", str(PS1)],
                       capture_output=True, timeout=60, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    try:
        d = json.loads(r.stdout.decode("utf-8", "replace") or "{}")
    except ValueError:
        return None
    return d if d.get("ok") else None


def layout(d: dict) -> dict | None:
    """Open chat → {chat, empty_box, msgs: [(text, mine)]} (top to bottom), or None when no chat is open."""
    W, H = d["w"], d["h"]
    lines = [l for l in d.get("lines") or [] if l.get("t", "").strip()]
    pane = [l for l in lines if l["x"] > 0.27 * W]
    if not pane:
        return None
    left = min(l["x"] for l in pane)                       # where the chat pane begins
    box = [l for l in pane if PLACEHOLDER.match(l["t"]) and l["y"] > 0.75 * H]
    bottom = [l for l in pane if l["y"] > 0.86 * H]       # typing area: placeholder or the owner's draft
    header = sorted([l for l in pane if l["y"] < 0.14 * H], key=lambda l: (l["y"], l["x"]))
    if not header or not bottom:
        return None                                        # no chat open (no typing area)
    chat = TIME.sub("", header[0]["t"]).strip()
    top = header[0]["y"] + header[0]["h"] + 0.02 * H
    floor = min(l["y"] for l in bottom)
    msgs = []
    for l in sorted([l for l in pane if top < l["y"] < floor], key=lambda l: (l["y"], l["x"])):
        text = TIME.sub("", l["t"]).strip()
        if not text or NOISE.match(text):
            continue
        mine = l["x"] + l["w"] > W - 0.12 * (W - left) and l["x"] - left > 0.25 * (W - left)
        theirs = l["x"] - left < 0.12 * (W - left)
        if mine or theirs:
            msgs.append((text, mine))
    return {"chat": chat, "empty_box": bool(box), "msgs": msgs}


class DesktopReader:
    """Every few seconds: read the open chat; new messages → phone; PA messages → phone, laptop types as fallback."""

    def __init__(self, inbox, llm_url: str | None, owner: str = ""):
        self.inbox, self.llm, self.owner = inbox, llm_url, owner
        self.seen: dict[str, list[str]] = {}               # chat → messages already seen (this run only)
        self.pending: list[dict] = []                      # PA messages waiting for the phone's reply

    def step(self):
        d = snapshot()
        v = layout(d) if d else None
        if not v:
            return
        chat, msgs = v["chat"], v["msgs"]
        before = self.seen.get(chat)
        texts = [t for t, _ in msgs]
        if before is None:                                 # first look at this chat: history, not new
            self.seen[chat] = texts[-40:]
            return
        new = [(t, mine) for t, mine in msgs[-8:] if t not in before]
        self.seen[chat] = (before + [t for t, _ in new])[-60:]
        for t, mine in new:
            if mine:
                if PA.match(t):   # the owner wrote "PA, …" here: PA acts in this chat if it was really asked to
                    self._owner_pa(chat, t, msgs)
                continue
            self.inbox.add({"chat": chat, "sender": None, "text": t, "outgoing": False, "group": False, "self": False,
                            "src": "desktop"})
            if PA.match(t):
                self.pending.append({"chat": chat, "text": t, "at": time.time()})
        self._fallback(v)

    def _fallback(self, v: dict):
        """A PA message nobody answered (phone had no notification): the laptop types PAA's reply into the open chat."""
        now = time.time()
        for p in list(self.pending):
            if now - p["at"] > 180:
                self.pending.remove(p); continue
            if now - p["at"] < REPLY_WAIT or p["chat"] != v["chat"]:
                continue
            msgs = v["msgs"]
            idx = max((i for i, (t, mine) in enumerate(msgs) if t == p["text"] and not mine), default=-1)
            if idx >= 0 and any(mine for _, mine in msgs[idx + 1:]):
                self.pending.remove(p); continue           # answered (by the phone)
            if not v["empty_box"] or not self.llm:
                continue                                   # never touch the owner's draft
            import guest
            try:
                r = guest.reply(self.llm, self.owner or guest.LAST_OWNER, v["chat"], PA.sub("", p["text"]).strip() or p["text"])
            except Exception:
                continue
            self.pending.remove(p)
            type_reply(v["chat"], r["reply"])

    def _owner_pa(self, chat: str, text: str, msgs: list):
        if not self.llm:
            return
        import guest, owner_pa
        try:
            r = owner_pa.decide(self.llm, self.owner or guest.LAST_OWNER, chat, text,
                                [{"me": mine, "text": t} for t, mine in msgs[-25:]])
        except Exception:
            return
        if r.get("addressed") and r.get("message"):
            time.sleep(1.0)
            d2 = snapshot()
            v = layout(d2) if d2 else None
            if v and v["chat"] == chat and v["empty_box"]:   # still that chat, nothing half-typed
                type_reply(chat, r["message"])

    def run_forever(self):
        while True:
            try:
                self.step()
            except Exception:
                pass
            time.sleep(EVERY)


def type_reply(chat: str, text: str) -> bool:
    """Paste [text] into WhatsApp's open chat and send; restores the owner's clipboard and window. Checks the chat first."""
    if not text.lstrip().startswith("🤖"):   # owner's rule: every automatic reply starts with 🤖
        text = "🤖 " + text.strip()
    r = subprocess.run(["powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", str(TYPE_PS1)],
                       input=json.dumps({"text": text}).encode("utf-8"), capture_output=True, timeout=30,
                       creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    return b"sent" in r.stdout


def start(inbox, llm_url: str | None, owner: str = "") -> threading.Thread:
    t = threading.Thread(target=DesktopReader(inbox, llm_url, owner).run_forever, daemon=True, name="wa-desktop-ocr")
    t.start()
    return t
