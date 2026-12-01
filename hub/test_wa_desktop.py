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


if __name__ == "__main__":
    unittest.main()
