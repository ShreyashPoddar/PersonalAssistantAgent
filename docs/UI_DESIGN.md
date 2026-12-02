# PAA UI design (v2: "day rail + live card")

The screens are drawn on the design canvas (private artifact, "Design: rail + live card" page). This file is the build spec. The names in the examples are made up.

## 1. Idea

- **Today is a timeline, not a dashboard.** One vertical rail per day:
  - What PA did sits above an orange **now** line, small and dimmed.
  - What's still ahead sits below the line as cards placed at their times.
  - Things that need you, such as an unanswered message, are pinned just above the line.
- **PA is shown as a live presence.** When PA is busy (on a call, replying, booking), a live card sits at the top of Today. It shows:
  - the job;
  - the last line said;
  - a voice line driven by the real audio level;
  - **Listen in** and **Take over the call**.

  When PA is idle, the card is not shown.
- **Voice from anywhere.** "Oyee PA", the floating button, a quick tile, the widget or the mic button all open the same **listener plate** over the current app.

## 2. Tech stack

| Need | Choice |
|---|---|
| UI | Jetpack Compose (already in the app), Material 3 with **our own** colour scheme (never the default purple) |
| Motion | M3 Expressive `MotionScheme` (spring-based), `AnimatedContent`, `animateItem()` in lists |
| Navigation | Navigation Compose + `SharedTransitionLayout`: a rail card grows into Task detail, and the live card grows into the In-call screen |
| Blur behind the listener | Compose `Modifier.blur` progressive blur (1.13+); fallback: Haze 1.7.x |
| Voice line | Custom `Canvas` path from the mic or call RMS level (an AGSL shader is optional). No Lottie or Rive orb |
| Haptics | `HapticFeedbackConstants` (CONFIRM, REJECT, CLOCK_TICK) and `VibrationEffect.Composition` primitives only. No long buzzes |
| Fonts | Anek Latin + Anek Devanagari, bundled (OFL). The width axis gives the condensed numerals |
| Widget | Glance: "Next up" + mic |
| System | Quick Settings `TileService` ×2, ongoing call notification as a live update, overlay floating button |

## 3. Tokens

- **Three-colour rule:** emerald darks dominate, cream is the neutral, orange is the single pop. Orange is the complement of emerald on the colour wheel.
- **Dominant (emerald darks):**
  - background `#020D09`, deepest `#000604`;
  - surface `#041A12`, plate `#03150F`, raised `#072A1E`, raised 2 `#0B3D2B`;
  - chip border `#0F5038`, switch off `#14603F`, line `#0A2A1E`.
- **Neutral (cream):** text `#F3EBDD`, text2 `#C4BCAE`, text3 `#8F8A80`. Primary buttons are cream with `#020D09` text.
- **Pop (orange `#FF6A1F`):**
  - used only for "now", the mic, PA's live work and the one key number on a screen;
  - text and icons on it are `#020D09`;
  - deep orange `#C2410C` is for rare secondary emphasis.
- **Status:** missed items use orange with a "Missed" label, and danger is `#C9473A` (text `#E58A7B`). There are no extra hues beyond these.
- **Type:** Anek at 13 / 15 / 17 / 21 / 28 / 40, with 96–132 for hero times.
  - Times and money use `wdth 75` (condensed) and tabular figures.
- **Spacing:** 4-pt grid. Screen padding is 20, and card padding is 12–14.
- **Radius:** 10 (chips), 12–14 (cards and buttons), 18 (live card), 24 (sheets and the listener plate).
- **Touch targets:** at least 44 px. Primary buttons are 48–56.
- **Icons:** 24 px line icons with 1.75 stroke, from one set. No emoji anywhere in the UI.
- **Anti-slop rules:**
  - no gradients on text, no glow, no purple, and no neon green glow (the palette stays flat);
  - no rows of stat boxes, and no all-caps micro labels;
  - one filled primary button per screen;
  - the orange accent is used only for "now", for what PA is doing, and for the main voice action.

## 4. Motion rules

- The listener opens with a clip-path reveal from wherever it was opened (FAB, tile or widget). It is a spring and should feel settled within 300 ms.
- Swiping down closes it at any time, and every animation can be interrupted.
- PA must respond within 400 ms. Show "Thinking · on your laptop" if the answer isn't ready by then.
- Rail cards animate in only once per day. Elements you tap a lot (tabs, chips) get no motion beyond the press state.
- Completing a task: the card shrinks into a past dot on the rail, with a CONFIRM haptic (the "peak-end" tick).
- PA didn't understand: the plate shakes slightly, with a REJECT haptic.
- **Press feedback:**
  - buttons and chips squeeze to 0.94–0.96 and spring back, with a light tick;
  - the main button gives a firmer tick;
  - list rows dim slightly while pressed.
- **Toggles** are custom: the thumb slides on a spring, stretches while held, and the track turns cream in 150 ms.
- **Tab bar:** a pill slides behind the chosen tab, and its icon bumps.
- **Page transitions:**
  - sub-pages slide in a tenth of the screen width while fading;
  - tabs cross-fade.
- **Other motion:**
  - the Money total counts up in about 300 ms;
  - list items animate in and out (a finished task folds away);
  - the live card expands in and out.
- **Logo:** a true infinity (lemniscate) in one stroke width. The cream strand runs from a woman's silhouette (profile with a hair bun, facing PA) at the bottom of the left loop, through the centre, up to PA's head (rounded, two eyes, centred antenna with an orange ball) on the right loop. The orange strand passes behind with a clean gap at the crossing. Emerald `#041A12` background; vector adaptive icon with a monochrome layer.
- With **Less motion** on, there are no springs, only fades, and the voice line becomes a static level bar.

## 5. Screens

### Today (tab)
- **Header:**
  - the date (13), plus "Evening, 3 left" in 44 condensed, where the part after the comma is in text3;
  - on the right, the PA status: "PA is working", "PA is free" or "PA is paused".
- **Live card** (only while PA is working):
  - a label in the accent, such as "On a call for you", with a timer;
  - the job, at 21;
  - the last spoken line;
  - the voice line;
  - the buttons **Listen in** and **Take over the call**.
  - Tapping the card opens In-call.
- **Rail:**
  - "Earlier: N things PA did" (expandable), then past rows;
  - "Needs you" cards, such as a message with **Reply / Let PA reply / Done**;
  - the **now** line with the time;
  - future task cards with **Done / Later**;
  - untimed items at the bottom under **Any**, with a dashed border.
- **FAB:** a 60 px mic in the accent, which opens the listener. Long-press opens New task.

### Task detail
- The time in 96 condensed, in the accent; the title at 28.
- A **Where it came from** card: the person, the chat, the time, the original quote, and **Open the chat**.
- **How PA reminds you:**
  - Notification at T−30;
  - **Ring me if I miss it**;
  - Repeat.
- Buttons: **Mark done** (primary), **Move to…**, and **Delete task** (danger text).

### Chats (tab)
- The header says "PA answered N people today", above **Chats**.
- Filters: All / Needs you · N / Groups / Calls.
- **Sections:**
  - **Needs you** (accent dot);
  - **PA handled** (the preview shows PA's reply);
  - **Quiet** (shows the mode: Off or Mention).

### Chat detail
- The header shows the person, the relationship and the app, plus **Open in WhatsApp**.
- A segmented control, **How PA treats {name}**: Replies for me / Only if asked / Never.
- A **What PA remembers (last 4 days)** card with **Forget**. This is the per-chat context window.
- The thread. PA's messages are labelled "PA · auto reply".
- Buttons: **Reply myself** and **Ask PA to reply**.

### Money (tab)
- The month's total at 64 condensed, plus a comparison line.
- A 14-day bar strip, with today in the accent.
- **Due** (bills, "X owes you" with **Remind**), then **Recent**, then "See all".

### You (tab)
- Name and course.
- A **PA is on** card with **Pause PA**.
- **About you:**
  - **What PA knows about you** (badge with the count to check);
  - **How PA replies**.
- **Safety:**
  - **Emergency SOS**;
  - **Voice lock** (switch).
- **Devices:**
  - **Laptop link** (status dot);
  - **Permissions and privacy**;
  - **Settings**.

### Oyee PA listener
The plate sits 8 px from the screen edges with radius 24, and the app behind it is blurred.

**States:**
1. **Listening:**
   - "Listening · in {app/chat}", with the EN · हिं language badge;
   - a live transcript at 28, with words it isn't sure of yet shown faint;
   - the voice line;
   - **Or tap one** context suggestions;
   - buttons **Type instead**, **Done talking** and **Close**.
2. **Thinking:** "Thinking · on your laptop", with three dots.
3. **Answer:**
   - your words echoed in text2;
   - the answer at 21, with key facts in the accent;
   - a **PA wants to** confirm card with **Edit**;
   - buttons **Add it / Not now** and a mic for a follow-up.
   - The hint reads "Keep talking to follow up, or swipe down to close".

### Hold power (screen task)
- **Phone locked or screen off:** holding power opens the Oyee PA listener over the lock screen.
- **Phone unlocked:** PA reads the app on screen (Android's assist text; password fields and password apps are skipped, and nothing is stored) and the laptop AI finds the task(s). If the laptop is away, the phone's model is used instead.
- **What gets scheduled:** each task gets a title, a date and time, an urgency (Urgent / normal / low) and whether it needs an alarm. Tasks without an alarm get a notification only.
- **The card:**
  - "Reading your screen · in {app}", then "Added to Today";
  - each task shows its time · urgency · alarm, with **No alarm / Use an alarm** and **Undo**, then **Done**;
  - when nothing is found: the reason, plus **Talk to PA instead**.
- **Settings:** "Hold power to read the screen" (on/off), and "Power button opens PA" (status, plus a link to the digital assistant setting).
- **Banking mode:** if screen reading is off, holding power opens the listener instead.

### PA on a call (In-call)
- The callee in 40 and the goal line with a timer.
- A live transcript: PA, Shop, PA, with the last words PA hasn't finished saying faded.
- A **Whisper to PA** card. Only PA hears it, for example "Oyee PA, ask for hard bind".
- Buttons: **Stop listening**, **Speaker**, **Take over**, **End call**.

### PA calling you
- A full-screen alarm-style call: "PA is calling you", the time at 120 in the accent, and the task at 34.
- The quote it came from, and what PA will say when you pick up.
- Buttons: **Remind in 10 min**, **Done**, **End call**, and **Call {person} now** (when the task is a call).

### New task sheet
- The title field at 28, with an accent underline.
- "PA understood: Fri, 6:00 am", from the Hinglish phrase.
- **When** chips: Tonight / Tomorrow / {parsed} / Pick… / No time.
- Switches: **Notification** and **Ring me**.
- Buttons: a mic and **Add task**.

### What PA knows
- Subtitle: "learned on this phone and laptop, never sent anywhere else".
- Tabs: To check · N / Confirmed · N / Hidden · N.
- Each fact shows:
  - the section and how many times it was seen;
  - the fact itself;
  - buttons **Right / Wrong / Why?**, where Why? shows the evidence.
- Sensitive facts are hidden behind **Show**.
- A **Learning from screen** switch.

### Settings
- **Talking to PA:** Wake word "Oyee PA", Floating button, Language.
- **Replies:**
  - Busy message;
  - Mark auto replies (the robot tag);
  - **Message yourself** ("PA answers only when you mention 'PA'").
- **Calls:** Let PA make calls for me; Ask before every call.
- **Look:** Theme, Less motion, and **Diagnostics** (all test and dev tools live here).

### Laptop link
- A status card (green top edge): Connected, the device, the route.
- Three facts: answer time, model, last check.
- Buttons: **Test connection** and **Disconnect**.
- **When the laptop is off:** use the phone model; ask before using cloud AI (never for chats, bank or calls).
- **On the laptop:** Reply from WhatsApp Desktop; **Connect a new laptop** (QR code).

### Emergency SOS
- How to trigger it: power ×5, or "Oyee PA, help".
- An ordered contact list with what each one gets, plus **Add contact**.
- **What happens:**
  - Share live location for 1 hour;
  - Record audio for 2 minutes (kept on the phone);
  - Call 112 if no one answers.
- The last practice result, and **Practice SOS** (which sends "This is a test").

### Outside the app
- **Reply notification:** "Replied to {name}" plus the text, with **Undo / Reply myself / Mute {name}**.
- **Call live update:** the voice line, "On a call with {x}", and **Listen**.
- **Quick tiles:** Talk to PA, Pause PA.
- **Widget:** "Next · in 38 min", "7:30 Lab record", "then 9:00 …", and a mic.
- **Floating button:** a 48 px tab docked to the screen edge. Drag it down to hide it for 1 hour.

## 6. Rename map

| Old | New |
|---|---|
| 🤖 PAA (title) | PAA (app name); "PA" everywhere in the UI |
| Ask PAA or type a task... | Ask PA or add a task |
| 🖥️ Hub (laptop) | Laptop link |
| Pair / Check / Unpair | Connect / Test connection / Disconnect |
| 🔐 Only my voice | Voice lock |
| Pause PAA | Pause PA |
| Run a drill | Practice SOS |
| ✓ Done / ⏱ 10 min later / Hang up | Done / Remind in 10 min / End call |
| Grant Mic Permission | Allow microphone |
| Or type command... | Type instead |
| What PAA knows | What PA knows about you |
| Sample data / test buttons on main screen | Moved to Settings › Diagnostics |
| Emoji section headers | Removed: plain text plus line icons |

## 7. Sources

- [Material 3 Expressive in Compose (Androidify)](https://android-developers.googleblog.com/2025/05/androidify-building-delightful-ui-with-compose.html)
- [Compose November 2026 release (blur)](https://developer.android.com/blog/posts/jetpack-compose-november-2026-release)
- [Shared elements in Compose](https://developer.android.com/develop/ui/compose/animation/shared-elements)
- [Haze](https://chrisbanes.github.io/haze/latest/)
- [Haptics principles](https://developer.android.com/develop/ui/views/haptics/haptics-principles)
- [Anek multiscript](https://design.google/library/anek-multiscript)
- [Anti-AI-slop ban list](https://github.com/Laith0003/ux-skill/wiki/Anti-AI-slop-ban-list)
- [Stream voice visualizations](https://getstream.io/chat/docs/sdk/android/ai-components/voice-visualizations/)
