import unittest
from unittest import mock

import wa_desktop as wd

W, H = 1700, 1000


def L(t, x, y, w=120, h=18):
    return {"t": t, "x": int(x * W), "y": int(y * H), "w": int(w), "h": h}


def screen(*msgs, box="Type a message"):
    # real layout (measured): chat list with a time column ending ~24%, chat pane to the right
    lines = [L("Chats", 0.05, 0.03), L("Asha", 0.09, 0.2), L("12:46", 0.21, 0.2, 60), L("Ravi", 0.09, 0.3),
             L("Yesterday", 0.21, 0.3, 70),
             L("Ravi Kumar", 0.28, 0.04), L("online", 0.28, 0.08)]                     # header
    lines += list(msgs)
    if box:
        lines.append(L(box, 0.30, 0.93, 200))
    return {"ok": True, "w": W, "h": H, "lines": lines}


class LayoutTest(unittest.TestCase):
    def test_reads_open_chat(self):
        v = wd.layout(screen(L("PA, are you free? 9:41 pm", 0.27, 0.5, 250), L("yes 9:42 pm", 0.9, 0.6, 120)))
        self.assertEqual(v["chat"], "Ravi Kumar")
        self.assertTrue(v["empty_box"])
        self.assertEqual(v["msgs"], [("PA, are you free?", False), ("yes", True)])

    def test_draft_means_box_not_empty(self):
        v = wd.layout(screen(L("hello", 0.27, 0.5), box=None) | {})
        self.assertIsNone(v)   # no typing area found → treat as no chat
        s = screen(L("hello", 0.27, 0.5), box=None)
        s["lines"].append(L("my unfinished draft", 0.30, 0.93, 200))
        v = wd.layout(s)
        self.assertFalse(v["empty_box"])

    def test_no_chat_open(self):
        self.assertIsNone(wd.layout({"ok": True, "w": W, "h": H, "lines": [L("Chats", 0.05, 0.03)]}))


class FuzzyTest(unittest.TestCase):
    def test_ocr_wobble(self):
        self.assertTrue(wd.same_chat("Ahana ECE", "Ahana ECF"))
        self.assertFalse(wd.same_chat("Ahana", "Rahul"))


class ReaderTest(unittest.TestCase):
    def test_new_pa_message_goes_to_phone_and_falls_back(self):
        added = []
        inbox = mock.Mock(add=lambda item: added.append(item))
        r = wd.DesktopReader(inbox, "http://llm", "Asha")
        snaps = [screen(L("hi 9:00 pm", 0.27, 0.4)),
                 screen(L("hi 9:00 pm", 0.27, 0.4), L("PA, call me later? 9:05 pm", 0.27, 0.5, 250))]
        with mock.patch.object(wd, "snapshot", side_effect=snaps + [snaps[1]] * 3), \
                mock.patch.object(wd, "type_reply", return_value=True) as typed, \
                mock.patch("guest.reply", return_value={"reply": "Sure!", "for_owner": None, "wants_call": False}):
            r.step(); r.step()                    # first look = history; then the PA message is new
            self.assertEqual([a["text"] for a in added], ["PA, call me later?"])
            r.pending[0]["at"] -= 60              # nobody replied for a while
            r.step()
            typed.assert_called_once_with("Ravi Kumar", "Sure!")


class FallbackSafetyTest(unittest.TestCase):
    """The laptop only types when nobody answered, the box is empty and the PA message is old enough."""

    def run_steps(self, snaps, age=60, reply=None):
        added = []
        r = wd.DesktopReader(mock.Mock(add=added.append), "http://llm", "Asha")
        with mock.patch.object(wd, "snapshot", side_effect=snaps), mock.patch.object(wd, "status"), \
                mock.patch.object(wd, "type_reply", return_value=True) as typed, \
                mock.patch("guest.reply", return_value=reply or {"reply": "Sure!"}) as gr:
            r.step(); r.step()
            for p in r.pending:
                p["at"] -= age
            r.step()
        return r, added, typed, gr

    def test_draft_in_box_blocks_typing(self):
        pa = L("PA, free now? 9:05 pm", 0.27, 0.5, 250)
        draft = screen(pa, box=None)
        draft["lines"].append(L("half written", 0.30, 0.93, 200))
        r, _, typed, gr = self.run_steps([screen(), screen(pa), draft])
        typed.assert_not_called(); gr.assert_not_called()
        self.assertEqual(len(r.pending), 1)                # still waiting, not dropped

    def test_phone_answered_first(self):
        pa = L("PA, free now? 9:05 pm", 0.27, 0.5, 250)
        answered = screen(pa, L("🤖 He is in class 9:06 pm", 0.85, 0.6, 230))
        r, _, typed, gr = self.run_steps([screen(), screen(pa), answered])
        typed.assert_not_called(); gr.assert_not_called()
        self.assertEqual(r.pending, [])

    def test_too_soon(self):
        pa = L("PA, free now? 9:05 pm", 0.27, 0.5, 250)
        r, _, typed, _ = self.run_steps([screen(), screen(pa), screen(pa)], age=0)
        typed.assert_not_called()
        self.assertEqual(len(r.pending), 1)

    def test_old_request_expires(self):
        pa = L("PA, free now? 9:05 pm", 0.27, 0.5, 250)
        r, _, typed, _ = self.run_steps([screen(), screen(pa), screen(pa)], age=500)
        typed.assert_not_called()
        self.assertEqual(r.pending, [])

    def test_model_error_keeps_waiting(self):
        pa = L("PA, free now? 9:05 pm", 0.27, 0.5, 250)
        r = wd.DesktopReader(mock.Mock(), "http://llm", "Asha")
        with mock.patch.object(wd, "snapshot", side_effect=[screen(), screen(pa), screen(pa)]), \
                mock.patch.object(wd, "status"), mock.patch.object(wd, "type_reply") as typed, \
                mock.patch("guest.reply", side_effect=RuntimeError("down")):
            r.step(); r.step(); r.pending[0]["at"] -= 60; r.step()
        typed.assert_not_called()
        self.assertEqual(len(r.pending), 1)

    def test_no_llm_never_types(self):
        pa = L("PA, free now? 9:05 pm", 0.27, 0.5, 250)
        r = wd.DesktopReader(mock.Mock(), None)
        with mock.patch.object(wd, "snapshot", side_effect=[screen(), screen(pa), screen(pa)]), \
                mock.patch.object(wd, "status"), mock.patch.object(wd, "type_reply") as typed:
            r.step(); r.step(); r.pending[0]["at"] -= 60; r.step()
        typed.assert_not_called()


class RoutingTest(unittest.TestCase):
    def two_looks(self, second, header=None):
        added = []
        r = wd.DesktopReader(mock.Mock(add=added.append), None)
        first = screen()
        if header:
            for s in (first, second):
                s["lines"] = [l for l in s["lines"] if l["t"] != "Ravi Kumar"] + [L(header, 0.28, 0.04)]
        with mock.patch.object(wd, "snapshot", side_effect=[first, second]), mock.patch.object(wd, "status"):
            r.step(); r.step()
        return r, added

    def test_first_look_is_history(self):
        added = []
        r = wd.DesktopReader(mock.Mock(add=added.append), None)
        with mock.patch.object(wd, "snapshot", return_value=screen(L("old one 8:00 pm", 0.27, 0.5))), \
                mock.patch.object(wd, "status"):
            r.step()
        self.assertEqual(added, [])

    def test_owner_message_is_outgoing_and_bot_lines_skipped(self):
        _, added = self.two_looks(screen(L("on my way 9:10 pm", 0.88, 0.5, 150),
                                         L("🤖 He'll call back 9:11 pm", 0.85, 0.6, 230)))
        self.assertEqual([(a["text"], a["outgoing"]) for a in added], [("on my way", True)])

    def test_message_yourself_goes_as_self(self):
        _, added = self.two_looks(screen(L("remind me at 6 9:10 pm", 0.86, 0.5, 200),
                                         L("🤖 Done 9:11 pm", 0.88, 0.6, 150)), header="Asha (You)")
        self.assertEqual([(a["text"], a["self"], a["outgoing"]) for a in added], [("remind me at 6", True, False)])

    def test_ocr_name_wobble_keeps_history(self):
        added = []
        r = wd.DesktopReader(mock.Mock(add=added.append), None)
        a = screen(L("old one 8:00 pm", 0.27, 0.5))
        b = screen(L("old one 8:00 pm", 0.27, 0.5))
        b["lines"] = [l for l in b["lines"] if l["t"] != "Ravi Kumar"] + [L("Ravi Kumer", 0.28, 0.04)]
        with mock.patch.object(wd, "snapshot", side_effect=[a, b]), mock.patch.object(wd, "status"):
            r.step(); r.step()
        self.assertEqual(added, [])                        # same chat, nothing new
        self.assertEqual(list(r.seen), ["Ravi Kumar"])


class TypeReplyTest(unittest.TestCase):
    def test_bot_prefix_added_once(self):
        sent = []
        def fake_run(args, input=None, **kw):
            sent.append(input.decode("utf-8"))
            return mock.Mock(stdout=b"sent")
        with mock.patch.object(wd.subprocess, "run", side_effect=fake_run):
            self.assertTrue(wd.type_reply("Ravi", "  hi"))
            self.assertTrue(wd.type_reply("Ravi", "🤖 hi"))
        import json
        self.assertEqual([json.loads(s)["text"] for s in sent], ["🤖 hi", "🤖 hi"])

    def test_not_sent(self):
        with mock.patch.object(wd.subprocess, "run", return_value=mock.Mock(stdout=b"")):
            self.assertFalse(wd.type_reply("Ravi", "hi"))


class PaneTest(unittest.TestCase):
    def test_pane_falls_back_without_time_column(self):
        self.assertEqual(wd.pane_left({"w": 1000, "lines": [L("Chats", 0.01, 0.03)]}), 350)


if __name__ == "__main__":
    unittest.main()
