"""Laptop WhatsApp reader (read-only): polls WhatsApp Desktop's chat list through wa_desktop.ps1 and turns preview
changes into new-message events for the phone. Owner's choice (2026-11-28): previews only, never open a chat (opening
marks it read). Messages are kept in memory only (never written to disk) and only until the phone collects them.

Row text looks like  "<chat> <time|Yesterday|date> [Muted chat] [You | <sender> :] <preview>"  (WhatsApp Desktop,
WebView2). A preview that differs from the last one seen for that chat is a new message; the first snapshot only seeds.
"""
import json
import re
import subprocess
import threading
import time
from collections import deque
from pathlib import Path

PS1 = Path(__file__).with_name("wa_desktop.ps1")
TIME = re.compile(r"\s(\d{1,2}:\d{2}(?:\s?[aApP]\.?[mM]\.?)?|Yesterday|Today|\d{1,2}([/.-])\d{1,2}\2\d{2,4}|"
                  r"Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday)(?=\s|$)")
# Row labels WhatsApp puts around the preview; only a run of them at the start/end is a label, the same words
# inside a message ("send the Draft", "50 unread messages lol") are the message
_LABEL = r"(?:Muted chat|Pinned chat|\d+ unread messages?|unread messages?|Draft)"
UI_NOISE = re.compile(rf"^(?:\s*{_LABEL}(?=\s|$))+|(?:(?<=\s){_LABEL}\s*)+$")
OWN = re.compile(r"^You\s*:\s*")
SENDER = re.compile(r"^(~?[^:]{1,40}?)\s:\s+(.*)$", re.S)
# Shown in place of the preview for a few seconds; the old preview comes back after. Never a message, never stored.
TRANSIENT = re.compile(r"^(?:.{0,40}\s)?(?:is\s)?(?:typing|recording audio|recording video)(?:…|\.\.\.)?$", re.I)
# Placeholders that replace a real preview: remembered (so the next real one is compared to them), never an event.
# An icon in front (📞, 🚫) and group/admin variants are the same placeholders.
PLACEHOLDER = re.compile(r"^(?:[^\w\s]+\s*)?(This message was deleted(?: by (?:an )?admin.*)?|You deleted this message|"
                         r"Waiting for this message.*|(?:Missed |Incoming |Outgoing |Ongoing )?(?:group )?"
                         r"(?:voice|video) call|Silenced (?:unknown caller|(?:voice |video )?call))$", re.I)
# WhatsApp's own notices shown as the preview (joins, group changes, encryption/security lines): not anyone's message.
# Only phrasings no person would type as a whole message; "She added me" / "He left" stay messages.
SYSTEM = re.compile(r"^(?:[^\w\s]+\s*)?(?:~?\s?(?!I\s).{1,40}\s(?:joined using (?:this group's invite link|a group link)|"
                    r"joined from the community|added you|removed you|requested to join|"
                    r"changed the settings so (?:only admins|all (?:members|participants)) can\s.*|"
                    r"turned (?:on|off) admin approval to join this group.*|(?:deleted|removed) this group's icon|"
                    r"changed (?:the group name|the group settings|the subject|the group description|this group's (?:icon|settings)|"
                    r"the group icon|their phone number).*|changed to \+?\d[\d ()\-]{6,}|created (?:group\s.*|this group)|"
                    r"turned (?:on|off) disappearing messages.*|started a (?:voice |video )?call|"
                    r"pinned a message|reacted\s[^\w\s]{1,12}\sto\b.*)|~\s?.{1,40}\s(?:left|added ~?\s?\S.{0,60})|"
                    r"You joined using this group's invite link|You were (?:added|removed)|You left|You (?:added|removed) ~?\s?\S.{0,60}|You're (?:now|no longer) an admin|"
                    r"Your security code with .{1,40} changed.*|You (?:blocked|unblocked) this (?:contact|business).*|"
                    r"(?:Messages|Calls)(?: and calls)?(?: to this group| you send to this (?:chat|group))?(?: and calls)?(?: are| is)?"
                    r"(?: now)? (?:secured with )?end-to-end encrypt.*|"
                    r"Disappearing messages were turned (?:on|off).*|This (?:chat|business) is with a business account.*)$",
                    re.I)
TOP_ROWS = 3        # a chat first seen after seeding only counts if it is near the top (new messages move it up)
HISTORY = 4         # previews remembered per chat: one that comes back (after typing…, an edit) is not new again


SELF_CHAT = re.compile(r"\(\s*you\s*\)\s*$", re.I)   # WhatsApp's "Message yourself" chat: "<Name> (You)"


def parse_row(row: str):
    """-> {chat, sender, text, outgoing, group} or None (no time anchor / empty preview)."""
    m = TIME.search(row)
    if not m:
        return None
    if not m.group(1)[0].isdigit():
        # a day word inside the chat name ("Sunday Football 10:15 pm Rahul : hi"): a later clock/date anchor that is
        # followed by "You :" / "<sender> :" (with no " :" before it) is the real time column
        for m2 in TIME.finditer(row, m.end()):
            after = UI_NOISE.sub(" ", row[m2.end():].strip()).strip()
            if (m2.group(1)[0].isdigit() and " :" not in row[m.end():m2.start()]
                    and (OWN.match(after) or SENDER.match(after))):
                m = m2
                break
    chat = row[:m.start()].strip()
    rest = UI_NOISE.sub(" ", row[m.end():].strip()).strip().lstrip("|").strip()
    if not chat or not rest:
        return None
    outgoing, sender = False, None
    own = OWN.match(rest)   # only "You : ...": "Youtube link", "You coming?" are the other person's words
    if own:
        outgoing, rest = True, rest[own.end():]
    else:
        s = SENDER.match(rest)
        if s:
            sender, rest = s.group(1).lstrip("~").strip(), s.group(2).strip()
    if not rest:
        return None
    return {"chat": chat, "sender": sender, "text": rest, "outgoing": outgoing, "group": sender is not None,
            "self": bool(SELF_CHAT.search(chat))}


class Inbox:
    """New-message events for the phone, in memory, oldest dropped (max 300, max 1 h old)."""

    def __init__(self, cap=300, ttl=3600):
        self.items, self.seq, self.ttl, self.lock = deque(maxlen=cap), 0, ttl, threading.Lock()

    def add(self, item: dict):
        with self.lock:
            self.seq += 1
            self.items.append({**item, "seq": self.seq, "at": int(time.time())})

    def after(self, seq: int) -> dict:
        now = time.time()
        with self.lock:
            fresh = [i for i in self.items if i["seq"] > seq and now - i["at"] < self.ttl]
            return {"items": fresh, "last": self.seq}


WEB_STATE = "none"   # last state WhatsApp Web reported (ok / login / other_window / loading) — for /health


class Feed:
    """The latest chat list from WhatsApp Web in the owner's Chrome (PAA Shopper extension posts it to 127.0.0.1).
    In memory only. A list older than [stale] seconds counts as no window (the reader keeps its state)."""

    def __init__(self, stale=120):
        self.stale, self.lock = stale, threading.Lock()
        self.data = {"rows": None, "archived": None, "at": 0.0, "arch_at": 0.0, "state": "none"}

    def update(self, body: dict):
        global WEB_STATE
        with self.lock:
            self.data["state"] = WEB_STATE = str(body.get("state") or "")[:20]
            if body.get("state") != "ok":
                return
            now = time.time()
            self.data["rows"], self.data["at"] = [str(r)[:600] for r in (body.get("rows") or [])][:200], now
            if isinstance(body.get("archived"), list):
                self.data["archived"], self.data["arch_at"] = [str(r)[:600] for r in body["archived"]][:200], now
            WEB_STATE = f"ok: {len(self.data['rows'])} chats, {len(self.data['archived'] or [])} archived"

    def main(self):
        with self.lock:
            return list(self.data["rows"]) if self.data["rows"] is not None and time.time() - self.data["at"] < self.stale else None

    def archived(self):
        with self.lock:
            fresh = self.data["archived"] is not None and time.time() - self.data["arch_at"] < 4 * self.stale
            return list(self.data["archived"]) if fresh else None

    def status(self) -> str:
        with self.lock:
            return self.data["state"]


class Reader:
    def __init__(self, inbox: Inbox, every: float = 20, snapshot=None):
        self.inbox, self.every = inbox, every
        self.snapshot = snapshot or self._ps_snapshot
        self.last: dict = {}   # chat -> recent previews seen (newest last), in memory only
        self.seeded = False

    @staticmethod
    def _ps_snapshot() -> list | None:
        r = subprocess.run(["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(PS1)],
                           capture_output=True, timeout=60)
        out = json.loads(r.stdout.decode("utf-8", "replace") or "{}")
        return (out.get("rows") or []) if out.get("window") else None

    def step(self) -> int:
        rows = self.snapshot()
        if rows is None:          # WhatsApp window closed: keep the old state, try again later
            return 0
        new, parsed = 0, 0
        for i, row in enumerate(rows):
            p = parse_row(row)
            if not p:
                continue
            parsed += 1
            if TRANSIENT.match(p["text"]):
                continue
            seen = self.last.get(p["chat"])
            if seen is not None and p["text"] in seen:
                continue
            fresh_chat = seen is None
            if seen is None:
                seen = self.last[p["chat"]] = deque(maxlen=HISTORY)
            seen.append(p["text"])
            # the owner's own "Message yourself" chat is PAA's inbox: their messages there are for PAA
            if (self.seeded and (not p["outgoing"] or p["self"]) and not PLACEHOLDER.match(p["text"])
                    and not SYSTEM.match(p["text"])
                    and (not fresh_chat or i < TOP_ROWS)):   # a chat scrolled into view is old, not new
                self.inbox.add(p)
                new += 1
        # an empty / still-loading list must not seed: with nothing remembered, the next full list would announce
        # the top chats' old previews as new messages
        self.seeded = self.seeded or parsed > 0
        return new

    def run_forever(self):
        while True:
            try:
                self.step()
            except Exception as e:   # never take the hub down; no message text in the log
                print(f"wa reader: {type(e).__name__}", flush=True)
            time.sleep(self.every)
