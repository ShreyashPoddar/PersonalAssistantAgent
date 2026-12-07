"""WhatsApp Desktop chat-list parsing and new-message detection (made-up rows).

    cd hub && python test_wa_reader.py
"""
import unittest

from wa_reader import Inbox, Reader, parse_row


class ParseTest(unittest.TestCase):
    def test_person(self):
        p = parse_row("Riya Sharma 2:11 am kal tak notes bhej dena")
        self.assertEqual(("Riya Sharma", None, "kal tak notes bhej dena", False, False),
                         (p["chat"], p["sender"], p["text"], p["outgoing"], p["group"]))

    def test_dotted_and_narrow_space_am_pm(self):
        # locales that write "10:15 a.m." / "10:15 PM": the marker belongs to the time, not the message
        for row in ("Riya Sharma 10:15 a.m. notes bhej dena", "Riya Sharma 10:15 P.M. notes bhej dena",
                    "Riya Sharma 10:15 pm notes bhej dena", "Riya Sharma 22:15 notes bhej dena"):
            p = parse_row(row)
            self.assertEqual(("Riya Sharma", "notes bhej dena"), (p["chat"], p["text"]), row)
        self.assertEqual("am I late?", parse_row("Riya Sharma 10:15 pm am I late?")["text"])

    def test_group_sender_and_muted(self):
        p = parse_row("CSE Batch 28 1:03 am Muted chat ~Arjun :  @Sam register kar lena")
        self.assertEqual(("CSE Batch 28", "Arjun", "@Sam register kar lena", True),
                         (p["chat"], p["sender"], p["text"], p["group"]))

    def test_own_message_and_yesterday(self):
        p = parse_row("Mummy Yesterday You : haan kar dunga")
        self.assertEqual(("Mummy", True, "haan kar dunga"), (p["chat"], p["outgoing"], p["text"]))

    def test_unread_count_dropped(self):
        p = parse_row("Dev 9:41 pm 2 unread messages ppt bhej")
        self.assertEqual("ppt bhej", p["text"])

    def test_day_word_in_chat_name(self):
        p = parse_row("Sunday Football Gang 10:15 pm You : main aa raha")
        self.assertEqual(("Sunday Football Gang", True, "main aa raha"), (p["chat"], p["outgoing"], p["text"]))
        p = parse_row("Team Sunday Cricket 7:02 am Muted chat ~Kabir : ground booked")
        self.assertEqual(("Team Sunday Cricket", "Kabir", "ground booked"), (p["chat"], p["sender"], p["text"]))
        p = parse_row("Team Sunday Cricket 12/11/2026 You : done")
        self.assertEqual(("Team Sunday Cricket", True), (p["chat"], p["outgoing"]))

    def test_dash_and_dot_dates(self):   # Windows short-date formats other than d/m/y (e.g. en-IN dd-mm-yyyy)
        p = parse_row("Riya 04-11-2026 see you there")
        self.assertEqual(("Riya", "see you there"), (p["chat"], p["text"]))
        p = parse_row("Team Sunday Cricket 4.11.26 ~Kabir : ground booked")
        self.assertEqual(("Team Sunday Cricket", "Kabir"), (p["chat"], p["sender"]))
        self.assertIsNone(parse_row("Riya 04-11/2026"))   # mixed separators are not a date

    def test_day_anchor_kept_when_preview_has_a_time(self):
        p = parse_row("Mummy Yesterday You : 5:30 pm Papa : bolna")   # the later time is inside the preview
        self.assertEqual(("Mummy", True), (p["chat"], p["outgoing"]))
        p = parse_row("Riya Monday meet at 5:30 pm ok?")
        self.assertEqual(("Riya", "meet at 5:30 pm ok?"), (p["chat"], p["text"]))

    def test_no_time_is_skipped(self):
        self.assertIsNone(parse_row("Archived"))

    def test_incoming_text_starting_with_you_is_not_own(self):
        for row, text in [("Dev 9:41 pm Youtube link bhej", "Youtube link bhej"),
                          ("Riya 1:00 pm You coming tonight?", "You coming tonight?")]:
            p = parse_row(row)
            self.assertEqual((False, text), (p["outgoing"], p["text"]))

    def test_own_message_without_space_before_colon(self):
        p = parse_row("Mummy 1:00 pm You: haan")
        self.assertEqual((True, "haan"), (p["outgoing"], p["text"]))

    def test_you_deleted_placeholder_is_not_an_event(self):
        r = Reader(Inbox(), snapshot=iter([["Dev 1:00 pm ok"], ["Dev 1:01 pm You deleted this message"]]).__next__)
        r.step()
        self.assertEqual(0, r.step())


class ReaderTest(unittest.TestCase):
    def test_seed_then_changes_only(self):
        snaps = [["Riya 1:00 pm hi", "Dev 1:00 pm ok"], ["Riya 1:05 pm notes bhej", "Dev 1:00 pm ok"],
                 ["Riya 1:06 pm You : bhej diya", "Dev 1:00 pm ok"], None]
        box = Inbox()
        r = Reader(box, snapshot=lambda: snaps.pop(0))
        self.assertEqual(0, r.step())          # first snapshot only seeds
        self.assertEqual(1, r.step())          # Riya's new preview
        self.assertEqual(0, r.step())          # the owner's own message is not an incoming message
        self.assertEqual(0, r.step())          # window closed: nothing, no crash
        got = box.after(0)
        self.assertEqual(["notes bhej"], [i["text"] for i in got["items"]])
        self.assertEqual([], box.after(got["last"])["items"])

    def test_message_yourself_chat_is_paas_inbox(self):
        snaps = [["Owner (You) 1:00 pm old note", "Dev 1:00 pm ok"], ["Owner (You) 1:05 pm You: kal 5 baje dentist yaad dilana", "Dev 1:00 pm ok"]]
        box = Inbox()
        r = Reader(box, snapshot=lambda: snaps.pop(0))
        r.step()
        self.assertEqual(1, r.step())          # the owner's own message, but in their own chat: for PAA
        item = box.after(0)["items"][0]
        self.assertEqual((True, "kal 5 baje dentist yaad dilana"), (item["self"], item["text"]))

    def run_snaps(self, snaps):
        box = Inbox()
        r = Reader(box, snapshot=lambda: snaps.pop(0))
        counts = [r.step() for _ in range(len(snaps))]
        return counts, [i["text"] for i in box.after(0)["items"]]

    def test_empty_or_loading_list_does_not_seed(self):
        top = ["Riya 1:00 pm hi", "Dev 1:00 pm ok"]
        counts, texts = self.run_snaps([[], ["Loading chats"], top, ["Riya 1:05 pm notes bhej", "Dev 1:00 pm ok"]])
        self.assertEqual([0, 0, 0, 1], counts)   # the first real list seeds; old previews are not announced
        self.assertEqual(["notes bhej"], texts)

    def test_typing_then_old_preview_is_not_new(self):
        counts, texts = self.run_snaps([["Riya 1:00 pm hi"], ["Riya 1:00 pm typing…"], ["Riya 1:00 pm hi"],
                                        ["Riya 1:01 pm Arjun is typing..."], ["Riya 1:02 pm notes bhej"]])
        self.assertEqual([0, 0, 0, 0, 1], counts)
        self.assertEqual(["notes bhej"], texts)

    def test_deleted_placeholder_is_not_an_event(self):
        counts, _ = self.run_snaps([["Dev 1:00 pm ok"], ["Dev 1:01 pm This message was deleted"], ["Dev 1:02 pm ppt bhej"]])
        self.assertEqual([0, 0, 1], counts)

    def test_chat_scrolled_into_view_is_old(self):
        top = ["A 1:00 pm a", "B 1:00 pm b", "C 1:00 pm c"]
        counts, texts = self.run_snaps([top, top + ["Old 9:00 am purana"], ["New 1:05 pm naya"] + top])
        self.assertEqual([0, 0, 1], counts)    # first seen far down: old; first seen at the top: new
        self.assertEqual(["naya"], texts)

    def test_call_placeholders_are_not_events(self):
        counts, texts = self.run_snaps([["Ana 1:00 pm hi"], ["Ana 1:01 pm Missed voice call"],
                                        ["Ana 1:02 pm Video call"], ["Ana 1:03 pm kal milte hain"]])
        self.assertEqual([0, 0, 0, 1], counts)
        self.assertEqual(["kal milte hain"], texts)

    def test_group_admin_and_icon_placeholders_are_not_events(self):
        counts, texts = self.run_snaps([["Team 1:00 pm ~Ana : hi"], ["Team 1:01 pm Missed group video call"],
                                        ["Team 1:02 pm ~Ana : This message was deleted by admin Dev"],
                                        ["Team 1:03 pm 📞 Missed voice call"], ["Team 1:04 pm ~Ana : 🚫 This message was deleted"],
                                        ["Team 1:05 pm ~Ana : call me back"]])
        self.assertEqual([0, 0, 0, 0, 0, 1], counts)
        self.assertEqual(["call me back"], texts)

    def test_system_notices_are_not_events(self):
        notices = ["~ Kabir joined using this group's invite link", "Ana added you", "Dev changed the subject to \"Lab 3\"",
                   "Dev changed this group's icon", "Your security code with Ana changed. Tap to learn more.",
                   "Messages and calls are end-to-end encrypted. No one outside of this chat can read them.",
                   "Ana turned on disappearing messages. New messages will disappear after 7 days.",
                   "🔒 Messages and calls are end-to-end encrypted.", "You were added", "Dev pinned a message",
                   "Ana reacted 😂 to \"kal lab hai\"", "You reacted 👍 to: \"ok\"", "~ Dev reacted ❤️ to a photo",
                   "You blocked this contact. Tap to unblock.", "You unblocked this contact.",
                   "Messages to this group are now secured with end-to-end encryption. Tap for more info.",
                   "🔒 Messages you send to this chat and calls are now secured with end-to-end encryption.",
                   "~ Kabir requested to join", "You're no longer an admin",
                   "Dev changed the group settings to allow only admins to send messages",
                   "You added Kabir", "You removed ~ Kabir", "You added Kabir and Dev", "You left",
                   "You were removed", "~ Kabir left", "~ Dev added ~ Kabir", "Dev created this group",
                   "Ana started a call", "Dev started a video call", "Kabir joined from the community",
                   "Ana changed to +91 98000 00000", "Silenced unknown caller", "📞 Silenced voice call",
                   "Dev changed the settings so only admins can edit the group settings",
                   "Ana changed the settings so all members can send messages to this group",
                   "Ana turned on admin approval to join this group", "You turned off admin approval to join this group",
                   "Dev deleted this group's icon", "~ Kabir joined using a group link"]
        snaps = [["Team 1:00 pm ~Ana : hi"]] + [[f"Team 1:{i + 1:02d} pm {n}"] for i, n in enumerate(notices)]
        counts, texts = self.run_snaps(snaps + [["Team 2:00 pm ~Ana : lab kal hai"]])
        self.assertEqual([0] * (len(notices) + 1) + [1], counts)
        self.assertEqual(["lab kal hai"], texts)

    def test_plain_messages_like_notices_stay(self):
        # a person's own words that share a verb with a notice are still messages
        counts, texts = self.run_snaps([["Ana 1:00 pm hi"], ["Ana 1:01 pm She added me"], ["Ana 1:02 pm He left already"],
                                        ["Ana 1:03 pm I changed the plan"], ["Ana 1:04 pm I reacted badly to that"],
                                        ["Ana 1:05 pm I requested to join the club"],
                                        ["Ana 1:06 pm You left?"], ["Ana 1:07 pm You left your charger here"],
                                        ["Ana 1:08 pm I started a call"], ["Ana 1:09 pm I created this group"],
                                        ["Ana 1:10 pm Kabir left"], ["Ana 1:11 pm Dev added Kabir"],
                                        ["Ana 1:12 pm We changed the settings so it works now"],
                                        ["Ana 1:13 pm I deleted this group's icon lol"]])
        self.assertEqual([0] + [1] * 13, counts)

    def test_label_words_inside_the_message_stay(self):
        self.assertEqual("send the Draft by 5", parse_row("Riya 9:41 pm send the Draft by 5")["text"])
        self.assertEqual("I have 50 unread messages lol",
                         parse_row("Riya 9:41 pm 2 unread messages I have 50 unread messages lol")["text"])
        p = parse_row("CSE Batch 9:41 pm Muted chat ~Arjun : Pinned chat rules padh lo Pinned chat")
        self.assertEqual(("Arjun", "Pinned chat rules padh lo"), (p["sender"], p["text"]))

    def test_today_anchor_and_group_without_muted(self):
        p = parse_row("Study Group Today ~Priya :  notes upload ho gaye")
        self.assertEqual(("Study Group", "Priya", "notes upload ho gaye", True),
                         (p["chat"], p["sender"], p["text"], p["group"]))


class InboxTest(unittest.TestCase):
    def test_cap_keeps_newest(self):
        box = Inbox(cap=2)
        for t in ["a", "b", "c"]:
            box.add({"text": t})
        self.assertEqual(["b", "c"], [i["text"] for i in box.after(0)["items"]])

    def test_expired_items_are_dropped(self):
        box = Inbox(ttl=0)
        box.add({"text": "old"})
        got = box.after(0)
        self.assertEqual([], got["items"])
        self.assertEqual(1, got["last"])


class FeedTest(unittest.TestCase):
    def test_web_feed_drives_the_reader(self):
        from wa_reader import Feed, Inbox, Reader
        f, inbox = Feed(), Inbox()
        r = Reader(inbox, snapshot=f.main)
        self.assertEqual(0, r.step())                       # nothing posted yet: like a closed window
        f.update({"state": "ok", "rows": ["Study Group 10:01 Asha : notes by 5 please"], "archived": []})
        r.step()                                            # seeds
        f.update({"state": "ok", "rows": ["Study Group 10:05 Asha : and bring the charger"]})
        self.assertEqual(1, r.step())
        self.assertEqual("and bring the charger", inbox.after(0)["items"][0]["text"])
        self.assertEqual([], f.archived())
        f.update({"state": "login"})                        # logged out: keeps the last list, says so
        self.assertEqual("login", f.status())


if __name__ == "__main__":
    unittest.main()
