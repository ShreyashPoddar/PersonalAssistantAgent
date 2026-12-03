"""PA reply speed bench (docs/build/SPEED_PLAN.md): fixed guest / owner / command messages against the local model
server, sequential and in a busy burst → p50 / p95 seconds. Synthetic names and text only.
    python hub/bench_reply.py [--llm http://127.0.0.1:8081] [--rounds 2]"""
from __future__ import annotations

import argparse
import statistics
import threading
import time

import command
import guest
import owner_chat
import owner_pa

OWNER = "Shreyash"
GUESTS = [("Ravi", "PA, is he free right now?"), ("Meera", "PA what's 15% of 640"),
          ("Kabir", "PA tell him to call me after class"), ("Ananya", "hey PA who are you"),
          ("Rohit", "PA, kal ka plan kya hai uska?"), ("Isha", "PA can you remind him about the lab file")]
RECENT = ["Ravi: bro", "You: haan bol", "Ravi: kal aa raha hai?", "You: dekhta hu"]
ABOUT = "Shreyash, 20, BTech ECE 3rd year. Today: classes 9-1, lab 2-4. Pending: lab record, PBL3 report."


def one(kind: str, llm: str, i: int) -> float:
    t = time.monotonic()
    if kind == "guest":
        g, msg = GUESTS[i % len(GUESTS)]
        guest.reply(llm, OWNER, g, msg.split(" ", 1)[1], [], status="busy (in class)", chat_recent=RECENT, named=True)
    elif kind == "owner_chat":
        owner_chat.reply(llm, OWNER, "what should I study tonight?", ABOUT, [])
    elif kind == "command":
        command.understand(llm, "kal 5 baje dentist yaad dilana", "Thu 3 Dec 2026 18:00")
    elif kind == "owner_pa":
        owner_pa.decide(llm, OWNER, "Ravi", "PA, tell him I'll be late", [{"who": "Ravi", "text": "where are you"}])
    return time.monotonic() - t


def stats(name: str, xs: list[float]) -> None:
    xs = sorted(xs)
    p95 = xs[min(len(xs) - 1, int(round(0.95 * (len(xs) - 1))))]
    print(f"{name:<22} n={len(xs):<3} p50={statistics.median(xs):.2f}s p95={p95:.2f}s max={xs[-1]:.2f}s")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--llm", default="http://127.0.0.1:8081")
    ap.add_argument("--rounds", type=int, default=2)
    a = ap.parse_args()
    for kind in ("guest", "owner_chat", "command", "owner_pa"):
        stats(kind, [one(kind, a.llm, i) for i in range(len(GUESTS) * a.rounds if kind == "guest" else 3 * a.rounds)])
    # busy: 3 guest replies arrive together (a group burst)
    burst: list[float] = []
    for r in range(a.rounds):
        ts = [threading.Thread(target=lambda i=i: burst.append(one("guest", a.llm, i + r))) for i in range(3)]
        [t.start() for t in ts]
        [t.join() for t in ts]
    stats("guest x3 at once", burst)


if __name__ == "__main__":
    main()
