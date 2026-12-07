import json

import pa_turn


def test_clean_keeps_known_calls():
    o = pa_turn.clean({"calls": [{"tool": "find_payments", "args": {"q": "swiggy"}}, {"tool": "Undo"}], "reply": " ok "})
    assert o == {"calls": [{"tool": "find_payments", "args": {"q": "swiggy"}}, {"tool": "undo", "args": {}}], "reply": "ok"}


def test_clean_drops_bad_calls_keeps_unknown_for_phone_error():
    o = pa_turn.clean({"calls": [{"tool": "wipe_all"}, "x", {"args": {}}, {"tool": 3}, {"tool": " "}], "reply": "hi"})
    assert o == {"calls": [{"tool": "wipe_all", "args": {}}], "reply": "hi"}


def test_clean_odd_shapes():
    assert pa_turn.clean(["x"]) == {"calls": [], "reply": ""}
    assert pa_turn.clean("only text") == {"calls": [], "reply": "only text"}
    assert pa_turn.clean(None) == {"calls": [], "reply": ""}
    assert pa_turn.clean({"calls": {"tool": "find_tasks", "args": []}, "reply": None}) == \
        {"calls": [{"tool": "find_tasks", "args": {}}], "reply": ""}
    assert len(pa_turn.clean({"calls": [{"tool": "undo"}] * 20})["calls"]) == 8


def test_writes_are_tools():
    assert pa_turn.WRITES <= pa_turn.TOOL_NAMES


def test_messages_order_and_roles():
    hist = [{"who": "pa", "text": "Which one?"}, {"who": "me", "text": "x" * 2000}]
    steps = [{"calls": [{"tool": "find_tasks", "args": {}}], "results": [{"ok": True}]}]
    m = pa_turn.messages("Owner", "Sun 2026-12-06 03:30", "the first one", {"tasks": []}, "", hist, steps)
    assert [x["role"] for x in m] == ["system", "assistant", "user", "user", "assistant", "user"]
    assert len(m[2]["content"]) == 600 and m[3]["content"] == "the first one"
    assert json.loads(m[4]["content"])["calls"][0]["tool"] == "find_tasks"
    assert m[5]["content"].startswith("Tool results: ")
    assert "Sun 2026-12-06 03:30" in m[0]["content"] and "(nothing yet)" in m[0]["content"]


def test_step_parses_model_reply(monkeypatch):
    sent = {}

    class R:
        def __init__(self, content):
            self.content = content

        def read(self):
            return json.dumps({"choices": [{"message": {"content": self.content}}]}).encode()

        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

    def fake(req, timeout=0):
        sent["url"] = req.full_url
        sent["body"] = json.loads(req.data)
        return R(json.dumps({"calls": [{"tool": "find_ious", "args": {}}, {"tool": "rm_rf"}], "reply": ""}))

    monkeypatch.setattr(pa_turn.urllib.request, "urlopen", fake)
    o = pa_turn.step("http://127.0.0.1:8081/", "Owner", "now", "who owes me?")
    assert sent["url"] == "http://127.0.0.1:8081/v1/chat/completions"
    assert sent["body"]["lora"] == [{"id": 0, "scale": 0.0}]
    assert sent["body"]["response_format"]["json_schema"]["schema"] is not None
    assert o == {"calls": [{"tool": "find_ious", "args": {}}, {"tool": "rm_rf", "args": {}}], "reply": ""}

def test_week_lists_next_seven_days():
    w = pa_turn.week("Sunday 2026-12-06 10:00")
    assert "Wednesday 2026-12-09" in w and "Sunday 2026-12-13" in w and "2026-12-06" not in w
    assert pa_turn.week("now") == "" and pa_turn.week("2026-13-40") == ""
    assert "Coming days" in pa_turn.system("O", "Sunday 2026-12-06 10:00", {}, "")


def test_vague_text_without_history_blocks_single_fit_edits():
    out = {"calls": [{"tool": "find_tasks", "args": {}}, {"tool": "delete_task", "args": {"id": "1", "fits": 1}}],
           "reply": ""}
    g = pa_turn.guard_vague(out, "delete that task", None)
    assert g["calls"][1]["args"] == {"id": "1", "fits": "all"}
    assert g["calls"][0]["args"] == {}


def test_vague_guard_leaves_named_items_and_chats_with_history():
    def call():
        return {"calls": [{"tool": "delete_task", "args": {"id": "1", "fits": 1}}], "reply": ""}
    assert pa_turn.guard_vague(call(), "delete the DSP task", None)["calls"][0]["args"]["fits"] == 1
    assert pa_turn.guard_vague(call(), "delete task 2", None)["calls"][0]["args"]["fits"] == 1
    assert pa_turn.guard_vague(call(), "delete it", [{"who": "pa", "text": "Added: DSP lab"}])["calls"][0]["args"]["fits"] == 1
    assert pa_turn.vague("isko hata do") and pa_turn.vague("Delete that task!") and not pa_turn.vague("")


def test_order_tasks_sorts_by_due_and_names_next():
    snap = {"tasks": [{"id": "1", "title": "B", "due": "2026-12-06 19:00"}, {"id": "2", "title": "N", "due": ""},
                      {"id": "3", "title": "A", "due": "2026-12-06 11:06"}, {"id": "4", "title": "Old", "due": "2026-12-06 08:00"}]}
    o = pa_turn.order_tasks(snap, "Sunday 2026-12-06 10:00")
    assert [t["id"] for t in o["tasks"]] == ["4", "3", "1", "2"]
    assert o["next_due"] == {"id": "3", "title": "A", "due": "2026-12-06 11:06"}
    assert [t["id"] for t in snap["tasks"]] == ["1", "2", "3", "4"]
    assert "next_due" not in pa_turn.order_tasks(snap, "now")
    assert pa_turn.order_tasks(None, "x") == {} and pa_turn.order_tasks({"tasks": ["x"]}, "x") == {"tasks": ["x"]}
    assert '"next_due"' in pa_turn.system("O", "Sunday 2026-12-06 10:00", snap, "")
