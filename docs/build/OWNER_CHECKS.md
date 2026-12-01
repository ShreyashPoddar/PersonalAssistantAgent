# Checks only the owner can do (phone)

Everything below is built, unit-tested and installed; each needs a person (fingerprint, a real SMS, a decision, or
a stopwatch). Tick them in `STATUS.md` when done.

| # | What | How (≈ time) |
|---|---|---|
| 1 | **Screen reading is OFF** right now (only Grammarly's accessibility is on) | If you didn't turn it off on purpose: Quick Settings tile **PAA screen reading** or say "screen reading on". (1 min) |
| 2 | P1-T7 banking: choose a path | Main screen → Screen reading card → "How to keep banking separate". Either a second user profile, or the tile/"banking mode" before banking. (decision) |
| 3 | P1-T8 app launcher speed | Say "Oyee PA, open YouTube"; time from end of speech to YouTube showing. Target < 1.5 s. (1 min) |
| 4 | P1-T9 SOS | SOS card → **Set up**: people to alert, call target, your own number, allow SMS/location/phone. Then **Run a drill** — only your own number gets a "TEST — ignore" SMS with a maps link. Tap "I'm safe" in the notification (fingerprint/PIN). Also set up the phone's own Emergency SOS. (5 min) |
| 5 | P1-T11 WhatsApp reading still works | Have someone send you "kal 5 baje tak notes bhej dena" while the chat is open → a task appears. (2 min) |
| 6 | P1-T12 Lockdown | Safety card → Lockdown on → "message <someone> test" is refused, an alarm still rings; Lockdown off → screen reading / Oyee PA come back as before. (3 min) |
| 7 | Alarms switch | Alarms card → off → nothing rings; on → alarms back for future tasks. (2 min) |
| 8 | P2-T4 money (Test 14) | Money card → **Import bank SMS** (allow SMS). Check that this month's payments look right (amounts, payees). Fix any category by tapping it — it sticks for that payee. If a bank SMS was missed, tell Claude the *format* (not the real numbers). (5 min) |
| 9 | P2 money voice | Say "how much did I spend this month", "Rahul owes me 500", "who owes me money". (2 min) |
| 10 | P2-T2/T3 SMS + email | "sms <contact> that test" → preview → Send → fingerprint first time → SMS arrives. "write an email to <you>@gmail.com saying test" → Gmail opens filled in → you tap Send. (3 min) |
| 11 | P4-T1 hub | On the laptop: `python hub/server.py` (allow it through Windows Firewall when asked), copy the pairing line → phone Hub card → paste → Pair → Check. (3 min) |
| 12 | Developer-options reminder | It reminds at most once a day while Developer options are on; switch it off in the Screen reading card while you're developing. |
| 13 | Voice lock | Enrol "Only my voice" (8 sentences + someone else's 2–3 tries), then "Test a voice" for you and someone else; tell Claude the scores. (10 min) |

### Added 2026-12-01 (built today, installed on the phone)

| # | What | How (≈ time) |
|---|---|---|
| 14 | Swiggy vs Zomato | Say "ek paneer butter masala mangwa do" (no app). PAA compares both on the laptop (4–6 min) and adds on the cheaper one. Check the cart in that app; don't pay unless you want it. (6 min) |
| 15 | Zomato only | "zomato se masala dosa mangao" → added in the laptop's Zomato emulator (2–4 min). Ordering on Zomato isn't built yet (mapped live during a real order). (4 min) |
| 16 | Zepto in-app | Needs **PAA's accessibility service ON** (it is OFF now). Then "zepto se 1 kg chini mangao" → the phone's Zepto app fills the cart. (3 min) |
| 17 | Usual lists | After PAA fills a grocery cart: "save this as my usual groceries"; later "order my usual groceries" refills it at today's prices. (2 min) |
| 18 | Statement import | Share an Axis e-statement PDF to PAA → type its password in PAA's dialog → "Imported N new transactions". It's read on the phone only; the password isn't saved. (2 min) |
| 19 | Memory | "remember that my bike is in slot B4", "what do you remember about bike", "forget about bike"; memory card → Forget all (two taps). Secrets (passwords) never go to the cloud. (2 min) |
| 20 | 📊 Model stats | 🧠 card shows median/p90 time, peak MB and battery per 100 messages after a few AI runs. Tell Claude the numbers. (look) |
| 21 | Decision: task gate (P5-T2) | A small classifier could skip the AI for "ok/meme/ad" messages (saves battery) but may miss short follow-ups like "kar de". Yes/no? |

### Added 2026-12-01 evening

| # | What | How (≈ time) |
|---|---|---|
| 22 | Ask my phone | "Rahul ne trip ke baare mein kya bola?", "who called me yesterday", "मम्मी ने क्या कहा?". Allow **Call log** when asked (Settings → Apps → PAA → Permissions) for call questions. (3 min) |
| 23 | Statements, zero taps | Money card → **Auto-import bank statements** → pick **Download**. First statement: type its password once, keep "Remember" ticked. (2 min) |
| 24 | Statements from Gmail (optional, fully automatic) | Create a Google Cloud OAuth "Desktop app" client with the Gmail API enabled, save the JSON as `%USERPROFILE%\.paa-hub\gmail_client.json`, then run `python hub/gmail_statements.py setup` and allow read-only Gmail. Steps are in the file's header. (10 min) |
| 25 | Stronger voice lock | Voice lock → enrol again (the new WeSpeaker model is used for new enrolments), then "Test a voice" with someone else. (10 min) |
| 26 | WhatsApp inbox | In WhatsApp, send or forward something to your own **Message yourself** chat while WhatsApp Web is open on the laptop. PAA answers as a notification. (2 min) |
| 27 | Live call audio test | Hub card → "Test call audio" (Call audio probe) → call someone, stay silent ~25 s. Tells whether PAA can hear calls live on this phone. (2 min) |
| 28 | Decision: call route for AI calls / joining calls | (a) Bluetooth link laptop↔phone (free; I test with you); (b) a cloud number (Exotel, about ₹0.6/min plus a monthly fee; needs your KYC account; works anywhere, can join an ongoing call by merging); (c) none. Also allow `pip install` of the speech packages (faster-whisper, piper) for the hub. |
| 29 | Decision: WhatsApp for other people | Other people chatting with PAA needs its own WhatsApp number (a spare SIM + WhatsApp Business Cloud API, free tier). Yes/no? |
