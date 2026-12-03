# PA reply speed plan (2026-12-03)

Goal: a "PA, …" message gets its reply in **≤ 2 s** for short answers (today 5–9 s), and never waits minutes.

## Where the time goes now (measured 2026-12-03, laptop RTX 12 GB, Gemma 4 12B q4 + LoRA, llama.cpp 4 slots)

| Step | Today | Why |
|---|---|---|
| Phone ↔ laptop network | ~10 ms | Tailscale direct, fine |
| Guest prompt read (`/guest`) | **~2.4 s** | ~1,840 tokens re-read every time: the prompt starts with `{guest}`'s name, so no two people share a cached prefix; `{status}` and notes sit mid-prompt |
| Reply writing | **1.5–4.6 s** | JSON with 7 fields (~95 tokens) instead of just the reply; 40 tok/s alone, 15–35 tok/s when other jobs run at once |
| Background jobs on the GPU at the same moment | +1–3 s | `/extract` (task check of the same message), `/compact`, `/owner_pa` run in parallel and slow each other |
| "Message yourself": `/command` then `/owner_chat` | 3.0 s + 5.1 s | two model calls (now in parallel, `3e8723c`) |
| Missed / stepped-back messages | minutes | bugs, fixed `28d2889` (named flag) |

## Design: six changes, biggest win first

### 1. Cache-friendly prompts (−2 s per reply)
- Reorder every hub prompt: **fixed rules first** (identical for everyone), then a short variable tail:
  owner/guest names, status, saved-as, notes, recent chat, message.
- Start llama-server with `--cache-reuse 256` and keep `cache_prompt: true`; pin one slot per kind
  (`id_slot`: 0 = guest, 1 = owner chat/owner_pa, 2 = command, 3 = background).
- Same LoRA setting per slot (guest uses scale 0 today, others the student LoRA): switching per request can
  throw the cache away.
- Expected: prompt read 2.4 s → ~0.3 s (only the ~250-token tail is new).

### 2. Reply first, details after (−1–2 s)
- Ask the model for `{"for_pa": bool, "reply": "..."}` only, with `reply` **first** in the schema.
  `wants_call`, `urgent`, `for_owner` come from a second tiny call *after* the reply is sent (or from rules:
  "call me", "urgent", "asap").
- Cap `max_tokens` to 120 for groups; a "detailed" ask lifts it.

### 3. Reply jobs jump the queue (−1–3 s under load)
- Hub priority gate: while a `/guest`, `/owner_pa`, `/owner_chat` or `/command` is in flight, background
  calls (`/extract`, `/compact`, `/task_same`, `/me/infer`, `/srm/*`) wait (max 20 s) before hitting the model.
- Phone: the task check of a message PA is answering starts 5 s after the reply, not with it.

### 4. One call for "Message yourself" (−1 s, less GPU)
- `/owner_chat` returns `{intent, …, reply}` in one go, so the command check and the answer don't run as two
  separate model calls. The phone keeps the rule paths (reminders, tasks) for when the laptop is away.

### 5. Faster generation (×1.5–2 tokens/s)
- Speculative decoding: llama-server `-md <small same-family Gemma, q4> --draft-max 8` (it must share the 12B's
  tokenizer; ~1 GB). GPU has ~3 GB free today (9.1 of 12.2 GB used); skip if it doesn't fit.
- Try `-fa on` (flash attention) and `--n-gpu-layers 99` already on; measure before/after with the timing log.

### 6. Phone path
- Notification reply (direct) before accessibility typing; it's already first, keep it.
- Never reinstall during the owner's active chat hours without saying so (each install restarts PAA).

## How we'll know
- `~/.paa-hub/timing.log` (per request ms) and the phone's "replied in X s" log lines, added today.
- Bench script `hub/bench_reply.py`: 20 fixed guest/group/self messages → p50/p95 latency; run before and after
  each step. Target p50 ≤ 2 s, p95 ≤ 4 s.

## Order of work
1 → 3 → 2 → 4 (all code, ~1 session, no model retraining) → 5 (needs the draft model download, ~0.8 GB, ask
first) → re-measure. 1–4 don't change what PA says, only how fast; the guest tests (`test_guest.py`) and the
student-model eval must stay green.
