# "Me" — the owner's profile in PAA

PAA keeps one structured profile of its owner, built from what the owner tells it **and** what it can infer from
the owner's own chats and screen. It lives on the phone only (encrypted); inference runs on the owner's own laptop
model. Nothing in it is ever sent to cloud models or shown to other people (they only ever get the busy/free
category, see `OwnerContext.status`).

## 1. Sections (what "Me" can hold)

| # | Section | Examples of fields | Sensitive? |
|---|---------|--------------------|------------|
| 1 | Identity | name(s) & nicknames, pronouns, age / birthday, home town, current city, languages & scripts used | no |
| 2 | People | family members & what he calls them, close friends, classmates, teachers, roommates, who he talks to most, how he addresses each (bhai, di, sir) | partly |
| 3 | Education | school, board, college, degree, branch, year, section, hostel / day scholar, graduation year | no |
| 4 | Academics | current subjects, timetable patterns, exam dates & results, CGPA trend, strong / weak subjects, labs, attendance worries | partly |
| 5 | Skills | programming languages, tools, hardware/electronics skills, certifications, spoken languages, skill gaps he mentions | no |
| 6 | Projects & work | projects, hackathons, teams, internships, clubs, roles, deadlines he owns | no |
| 7 | Goals & plans | short-term (this week / sem), career goals, higher studies, exams being prepared for, trips planned | no |
| 8 | Daily rhythm | wake / sleep times, class hours, gym, meals, commute, when he's usually busy or free, focus hours | no |
| 9 | Places | city-level only: home city, college city, frequent places by type (library, gym, mess) — never live location | partly |
| 10 | Communication style | languages per person, tone (formal / Hinglish / short), reply speed, emoji use, phrases he uses | no |
| 11 | Personality & values | introvert / extrovert signals, how he handles stress, what he cares about, pet peeves | partly |
| 12 | Interests | sports, games, music, shows, YouTube topics, news topics, hobbies, communities | no |
| 13 | Preferences | food (veg / non-veg, favourite orders), shopping habits, brands, apps he prefers, budget style | no |
| 14 | Money habits | spending categories, subscriptions, splitting with friends — summaries only, never numbers or IDs | yes |
| 15 | Health & well-being | sleep, exercise, diet, allergies, stress / mood signals | yes |
| 16 | Digital life | devices, apps he lives in, accounts he manages for others, tech problems he keeps hitting | no |
| 17 | Commitments | recurring obligations (tuition he gives/takes, calls home on Sundays, club meetings) | no |
| 18 | Boundaries | things he doesn't want done or said, people he avoids, topics off-limits | yes |
| 19 | PA preferences | how he wants PA to behave (tone, emoji, when to call, what to auto-reply) | no |

## 2. One fact

```
{ section, field, value,               // "Education", "branch", "Civil"
  source: told | chat | screen | calendar | tasks,
  confidence: 0..1, evidence: n,        // how many separate times it was seen
  sensitive: bool,
  status: inferred | confirmed | rejected,
  firstSeen, updatedAt }
```

* **told / confirmed** facts are always used. **Inferred** facts are used (marked "probably") once confidence ≥ 0.6,
  except sensitive ones, which wait for the owner to confirm them.
* **Rejected** facts are kept (as a "no") so the same wrong guess isn't made again.
* A newer fact replaces an older one for the same field (moved city, new semester).

## 3. Where it learns from

| Source | What is read | Excluded |
|--------|--------------|----------|
| WhatsApp / Telegram | every line PAA has seen (`chat_history`, encrypted), the owner's own lines first | — |
| Screen | text visible in any app, one snapshot per app every few seconds at most, deduplicated, kept ≤ 2 days | gallery / albums, Signal, Snapchat, notes apps, Tor browser, PAA itself, keyboards, lock screen, password fields |
| Calendar & tasks | event / task titles and times (routine, exams) | — |
| Told directly | "remember that …", profile settings | — |

## 4. How it runs

1. Evidence piles up on the phone (encrypted).
2. Every 6 h (when the laptop is reachable) it goes to the laptop's model in chunks, together with the current
   profile: the model returns only new or changed facts, with confidence and a sensitive flag.
3. The phone merges them; the raw screen evidence used is deleted.
4. The owner sees everything in **"🧑 What PAA knows about me"** and can confirm or delete any fact.
5. `OwnerContext.build` (the owner's "Me" context for PA's own replies to him, calls with him, etc.) includes the
   profile; replies to other people never do.

## 5. Not covered yet

* Old WhatsApp history PAA never saw: import via WhatsApp's "Export chat" (without media) → share to PAA.
* Photos, voice notes and documents are not read for the profile.
