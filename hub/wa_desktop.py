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
# "PA" anywhere in the message (the laptop's AI then decides whether it's really meant for PA)
MENTION = re.compile(r"(?:^|[^\w@])@?(?:pa|paa)(?!\w)", re.I)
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


SELF_CHAT = re.compile(r"\(\s*you\s*\)\s*$|^you$", re.I)   # "<Name> (You)" = Message yourself
CLOCK = re.compile(r"^\s*(?:\d{1,2}[:.]\d{2}\s*(?:[ap]\.?\s?m\.?)?|yesterday|today|monday|tuesday|wednesday|thursday|friday|saturday|sunday|\d{1,2}/\d{1,2}/\d{2,4})\s*$", re.I)


def pane_left(d: dict) -> int:
    """Where the chat pane begins: just right of the chat list's time column (12:46 / Yesterday …), else ~35%."""
    W = d["w"]
    ends = [l["x"] + l["w"] for l in d.get("lines") or [] if l["x"] < 0.45 * W and CLOCK.match(l.get("t", ""))]
    if len(ends) >= 2:
        return int(max(ends) + 0.012 * W)
    return int(0.35 * W)


def layout(d: dict) -> dict | None:
    """Open chat → {chat, empty_box, msgs: [(text, mine)]} (top to bottom), or None when no chat is open."""
    W, H = d["w"], d["h"]
    lines = [l for l in d.get("lines") or [] if l.get("t", "").strip()]
    left = pane_left(d)
    pane = [l for l in lines if l["x"] >= left]
    if not pane:
        return None
    box = [l for l in pane if PLACEHOLDER.match(l["t"]) and l["y"] > 0.8 * H]
    bottom = [l for l in pane if l["y"] > 0.88 * H]       # typing area: placeholder or the owner's draft
    header = sorted([l for l in pane if l["y"] < 0.12 * H and not CLOCK.match(l["t"])], key=lambda l: (l["y"], l["x"]))
    if not header or not (box or bottom):
        return None                                        # no chat open
    chat = TIME.sub("", header[0]["t"]).strip()
    top = header[0]["y"] + header[0]["h"] + 0.03 * H
    floor = min(l["y"] for l in (box or bottom)) - 0.005 * H
    width = W - left
    msgs = []
    for l in sorted([l for l in pane if top < l["y"] < floor], key=lambda l: (l["y"], l["x"])):
        text = TIME.sub("", l["t"]).strip()
        if not text or NOISE.match(text) or CLOCK.match(text):
            continue
        start, end = (l["x"] - left) / width, (l["x"] + l["w"] - left) / width
        mine = end > 0.80 and start > 0.30                 # right-aligned bubble
        theirs = start < 0.30 and end < 0.80               # left-aligned bubble
        if mine or theirs:
            msgs.append((text, mine))
    return {"chat": chat, "empty_box": bool(box), "msgs": msgs}


def same_chat(a: str, b: str) -> bool:
    """OCR reads a name slightly differently from one look to the next ("Ahana ECE" / "Ahana ECF")."""
    import difflib
    na, nb = re.sub(r"[^a-z0-9]", "", a.lower()), re.sub(r"[^a-z0-9]", "", b.lower())
    return na == nb or (len(na) >= 3 and difflib.SequenceMatcher(None, na, nb).ratio() >= 0.8)


def same_text(a: str, b: str) -> bool:
    import difflib
    na, nb = re.sub(r"\s+", " ", a.lower()).strip(), re.sub(r"\s+", " ", b.lower()).strip()
    return na == nb or (len(na) > 6 and difflib.SequenceMatcher(None, na, nb).ratio() >= 0.9)


class DesktopReader:
    """Every few seconds: read the open chat; new messages → phone; PA messages → phone, laptop types as fallback."""

    def __init__(self, inbox, llm_url: str | None, owner: str = ""):
        self.inbox, self.llm, self.owner = inbox, llm_url, owner
        self.seen: dict[str, list[str]] = {}               # chat → messages already seen (this run only)
        self.pending: list[dict] = []                      # PA messages waiting for the phone's reply

    def step(self):
        d = snapshot()
        v = layout(d) if d else None
        status({"window": bool(d), "chat_open": bool(v), "msgs": len(v["msgs"]) if v else 0,
                "mine": sum(m for _, m in v["msgs"]) if v else 0, "empty_box": bool(v and v["empty_box"]),
                "pending_pa": len(self.pending)})
        if not v:
            return
        chat, msgs = v["chat"], v["msgs"]
        chat = next((k for k in self.seen if same_chat(k, chat)), chat)   # same chat despite OCR wobble
        v["chat"] = chat
        before = self.seen.get(chat)
        texts = [t for t, _ in msgs]
        if before is None:                                 # first look at this chat: history, not new
            self.seen[chat] = texts[-40:]
            return
        new = [(t, mine) for t, mine in msgs[-8:] if not any(same_text(t, b) for b in before)]
        self.seen[chat] = (before + [t for t, _ in new])[-60:]
        self_chat = bool(SELF_CHAT.search(chat))
        for t, mine in new:
            if self_chat:   # "Message yourself" = PAA's inbox: the phone runs it, then the laptop types PAA's answer here
                if mine and not t.lstrip().startswith("🤖"):
                    self.inbox.add({"chat": chat, "sender": None, "text": t, "outgoing": False, "group": False, "self": True,
                                    "src": "desktop"})
                continue
            if mine and not t.lstrip().startswith("🤖"):   # the owner wrote here: tell the phone (PA steps back)
                self.inbox.add({"chat": chat, "sender": None, "text": t, "outgoing": True, "group": False, "self": False,
                                "src": "desktop"})
            if mine:
                if MENTION.search(t):   # the owner mentioned PA; wrote "PA, …" here: PA acts in this chat if it was really asked to
                    self._owner_pa(chat, t, msgs)
                continue
            self.inbox.add({"chat": chat, "sender": None, "text": t, "outgoing": False, "group": False, "self": False,
                            "src": "desktop"})
            if MENTION.search(t):
                self.pending.append({"chat": chat, "text": t, "at": time.time()})
        self._fallback(v)

    def _fallback(self, v: dict):
        """A PA message nobody answered (phone had no notification): the laptop types PAA's reply into the open chat."""
        now = time.time()
        for p in list(self.pending):
            if now - p["at"] > 180:
                self.pending.remove(p); continue
            if now - p["at"] < REPLY_WAIT or not same_chat(p["chat"], v["chat"]):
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
        # an edited version of a message PA just handled is not a new request
        now = time.time()
        self._owner_seen = [(c, w, at) for c, w, at in getattr(self, "_owner_seen", []) if now - at < 180]
        words = set(re.findall(r"\w+", text.lower()))
        for c, w, at in self._owner_seen:
            if same_chat(c, chat) and words and len(words & w) / len(words | w) >= 0.6:
                return
        self._owner_seen.append((chat, words, now))
        import guest, owner_pa
        try:
            r = owner_pa.decide(self.llm, self.owner or guest.LAST_OWNER, chat, text,
                                [{"me": mine, "text": t} for t, mine in msgs[-25:]])
        except Exception:
            return
        if r.get("addressed") and r.get("message"):
            time.sleep(4.0)   # the phone usually answers first: give it time
            d2 = snapshot()
            v = layout(d2) if d2 else None
            if v and same_chat(v["chat"], chat) and v["empty_box"]:   # still that chat, nothing half-typed
                later = v["msgs"]
                idx = max((i for i, (t, mine) in enumerate(later) if mine and t == text), default=-1)
                if any(mine and t.lstrip().startswith("🤖") for t, mine in later[idx + 1:]):
                    return                                            # PA already answered from the phone
                type_reply(chat, r["message"])

    def run_forever(self):
        while True:
            try:
                self.step()
            except Exception:
                pass
            time.sleep(EVERY)


STATUS = Path.home() / ".paa-hub" / "wa_desktop_status.json"


def status(d: dict):
    """What the reader last saw — counts only, never text (for debugging 'sometimes it works')."""
    try:
        STATUS.write_text(json.dumps({"at": time.strftime("%H:%M:%S")} | d))
    except Exception:
        pass


def self_reply(text: str) -> bool:
    """PAA's answer to something the owner sent in "Message yourself", typed there if that chat is still open."""
    d = snapshot()
    v = layout(d) if d else None
    if not v or not SELF_CHAT.search(v["chat"]) or not v["empty_box"]:
        return False
    return type_reply(v["chat"], text)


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
