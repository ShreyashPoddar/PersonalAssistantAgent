# Making PA reliable (2026-12-05)

## What happened today (the owner's PA chat, from the phone's own records)

| He said | What ran | Result |
|---|---|---|
| "the 7500 transaction was actually 1250 … cook's salary" | `/command` picked intent `remember` | Saved as a note (fact 11). The payment was not touched. "Okay, I'll remember that." |
| "change it" | `/command` → `other` → `/owner_chat` (no access to data) | "What would you like me to change?" |
| "change 7500 to 1250 obviously" | `/command` → `other` → phone regex rules | Read "1250" as 12:50 and moved "To wake up at 1106" to 00:50, 6 Dec. **Still wrong now.** |
| "no, red it again" | `/app_do` (new) | Correct: ₹7500 → ₹1250 |
| "only 648 for bus tickets …" | `remember` | Saved as a note (fact 12), no edit |
| "change bus expense to 648" | `/app_do` | The payment is listed as "919800000001 Axis Bank", with no "bus" in it. The model made no edit but **replied "I've updated…"**, and the phone passed that through. |
| "bus transaction was 1298 that I spent" / "change it to 648" | `remember`, then `/app_do` | Another note, then another false "updated". |

The 12B model is not the main problem. When it got the data and the conversation (`/app_do`), it got the 7500 edit right. The failures come from how a message is routed and checked.

## Why it fails

1. **Seven deciders in a row, and the first one to claim a message wins.** The order is: shop follow-ups → call rules → memory rules → `/command` → BrainExtras → regex rules (tasks, money, bulk, shop) → `/app_do` or `/owner_chat` → Gemini → the on-device model. Most of them see one message with no conversation. A weak early guess ("remember", "reschedule") beats a good later one.
2. **A fixed menu of 23 intents.** Anything not on the menu is forced into the closest one, usually `remember`, or into `other`, which hands it to the regex rules.
3. **The model's words are trusted.** "I'll remember", "I've updated" and "Done" are shown even when no action ran.
4. **One shot, no look-up.** The model has to pick the right item from a dump in one pass. It can't search ("bus" → the SMS text, nearby payments) or ask "this ₹1298 on 5 Dec, 17:20?".
5. **Thin data.** Payments are phone numbers marked "Uncategorised". What he tells PA goes into a free-text notes list that nothing reads back into the payments or tasks.
6. **25 hub endpoints with 25 prompts.** Persona, knowledge and fixes differ from path to path, so fixing one path doesn't fix the others.
7. **No end-to-end test on real conversations.** Each module passes its own tests (command set 99/100) while the whole chat fails.

## The design: one brain, real tools, checked results

### 1. One owner agent (`/pa/turn`) replaces the command step, BrainExtras, `/app_do` and `/owner_chat` for the owner
- **Input:** the PA chat so far (last 20 turns), any question PA is still waiting on, the current time, and a short summary of his state.
- **Output:** either tool calls or a final reply. The phone runs the tools and sends the results back. At most 4 steps per message, about 0.5 s each with MTP.
- **Typed tools, about 20.** Each takes typed arguments the phone checks before running it:
  - Payments: `find_payments` (text, amount, dates), `edit_payment`, `label_payment`.
  - Tasks: `find_tasks`, `add_task`, `edit_task`, `complete_task`, `delete_task`.
  - Money owed: `add_iou`, `settle_iou`.
  - Settings: `get_settings`, `set_setting`.
  - Notes: `remember`, `forget`.
  - Phone search: `search_messages`, which is the current ask_phone.
  - Actions: `message`, `call`, `ai_call`, `ring_me`, `shop_compare`, `shop_order`, `alarm`.
- **Same brain everywhere:** the PA chat, voice, and "Message yourself" all use it. Voice only gets the write tools when it's the owner's voice (voice lock).

### 2. Replies only state what actually happened
- The final reply is written **after** the tool results come back.
- The phone checks it. If it says done, updated, saved, changed, moved or deleted, a write tool must have succeeded; otherwise the phone replaces it with what really happened or a question.
- After every change, the reply says "Say undo to put it back".

### 3. Ask instead of guess
- **Ambiguous:** if more than one item fits, or none does, PA asks with numbered choices, for example "1) ₹1298 to 919800000001 on 5 Dec, 17:20  2) …".
- **Answers to a question:** PA keeps the open question, so "1", "the first one" or "yes" all resolve it.
- **Numbers:** a number next to money is money. Times need am/pm, a colon, or a word like "baje".

### 4. Data PA can understand
- When he says what a payment was ("bus tickets", "cook's salary"), PA puts that on the **payment** as a note and category, not in the notes list. It's then found by "bus" next time.
- UPI phone numbers are matched to contact names.
- Payments keep the bank SMS text so it can be searched.
- The 3 wrong notes from today become labels on the right payments.

### 5. Rules only when the laptop is away
- Offline rules may only add a task, set an alarm, or list or answer.
- Offline they **never** move, edit or delete an existing item. That is how the 12:50 bug happened.

### 6. A test suite built from his real chats
- **About 120 multi-turn scenarios**, today's 7 failures first. Each one is scored on the tools called and the final state of the data, not just the wording.
- **When it runs:** on every change and in the hourly job. Target: 95% or better before shipping.

### 7. Model, after the design is fixed
- Turn on Gemma 4's thinking for messages that need several steps, and measure what it does to speed.
- Train the LoRA on tool-use examples from the suite on the DGX.
- If the 12B still misses, try a larger model on the DGX for owner turns only. Guest replies stay on the laptop.

## Order of work
1. Today's damage: move the wake-up task back to 11:06, turn the 3 notes into labels on the payments, and set the bus payment to ₹648 if he confirms.
2. `/pa/turn` with tools, the reply check, numbered questions and offline-only rules (1–2 sessions). Then remove the old owner paths.
3. Test suite plus real-chat replay. Gate shipping on it.
4. Payment labels and contact names.
5. Thinking mode and the tool LoRA. Bigger model only if the suite says it's needed.
