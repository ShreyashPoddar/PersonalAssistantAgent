"""Offline tests for the pure helpers in gen_data.py (no DGX, no model, no network).

    python -m pytest -q train/test_gen_data.py
"""
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
import gen_data as g  # noqa: E402


def test_no_task_category_detects_not_a_task_labels():
    assert g.no_task_category("someone promises the owner (not a task)")
    assert g.no_task_category("a hackathon post - not the owner's task")
    # a category that also allows a task is not a no-task category
    assert not g.no_task_category("a job post (not a task) OR a task for the owner")
    assert not g.no_task_category("a reminder for the owner - a task")


def test_no_task_category_covers_unmarked_no_task_categories():
    for p in g.NO_TASK_PREFIXES:
        cats = [c[0] for c in g.CATEGORIES if c[0].startswith(p)]
        assert len(cats) == 1, p          # each prefix still names exactly one live category
        assert g.no_task_category(cats[0])
    # task categories stay task categories
    for c in g.CATEGORIES:
        if "- a task" in c[0] or "a task for the owner" in c[0]:
            assert not g.no_task_category(c[0]), c[0][:60]


def test_first_json_skips_think_blocks_and_prose():
    text = '<think>{"tasks": []}</think> here: {"message": "hi", "n": {"a": 1}} done'
    assert g.first_json(text) == {"message": "hi", "n": {"a": 1}}


def test_first_json_returns_none_when_no_json():
    assert g.first_json("no braces at all") is None


def test_agree_requires_same_titles_and_timing():
    a = {"tasks": [{"title": "Submit lab record", "when": "2026-11-30"}], "done": [], "update": []}
    b = {"tasks": [{"title": "submit the lab record", "when": "2026-11-30"}], "done": [], "update": []}
    c = {"tasks": [{"title": "Submit lab record", "when": None}], "done": [], "update": []}
    assert g.agree(a, b)
    assert not g.agree(a, c)                       # same title, different timing
    assert not g.agree(a, {"tasks": [], "done": [], "update": []})
    assert not g.agree(a, dict(a, done=[1]))       # done lists must match


def test_sane_rejects_owner_name_in_title():
    prompt = "Owner: Riya, batch 2027\nChat: Mom\nMessage: Riya kal bazaar jaana"
    label = {"tasks": [{"title": "Riya go to bazaar", "when": None}], "done": [], "update": []}
    assert g.sane(label, prompt, 0) == "owner name in title"


def test_sane_rejects_invented_name():
    prompt = "Owner: Riya, batch 2027\nMessage: bhai bill bhar dena"
    label = {"tasks": [{"title": "Pay bill to Rahul", "when": None}], "done": [], "update": []}
    assert g.sane(label, prompt, 0).startswith("invented name Rahul")


def test_sane_accepts_clean_label_and_checks_open_task_numbers():
    prompt = "Owner: Riya, batch 2027\nMessage: bhai bill bhar dena"
    ok = {"tasks": [{"title": "Pay the electricity bill", "when": None}], "done": [], "update": []}
    assert g.sane(ok, prompt, 0) == ""
    bad = {"tasks": [], "done": [3], "update": []}
    assert g.sane(bad, prompt, 2) == "bad open-task number"


def test_to_record_builds_ctx_and_rejects_empty_message():
    p = g.plan(7, seed=1)
    rec = g.to_record(p, {"message": "  bhej dena  ", "chat_name": "Mom", "sender": "Mom", "earlier": ["a"]})
    assert rec["message"] == "bhej dena"
    assert rec["id"] == "syn-7"
    assert rec["ctx"]["outgoing"] is (p["kind"] == "sent")
    assert g.to_record(p, {"message": "   "}) is None
    assert g.to_record(p, "not a dict") is None


def test_agree_accepts_dict_and_null_done_or_update_entries():
    # regression: data-v17-r7 crashed (TypeError sorting dict/None entries)
    a = {"tasks": [], "done": [{"n": 1}, None], "update": [{"n": 2}, None]}
    b = {"tasks": [], "done": [None, {"n": 1}], "update": [None, {"n": 2}]}
    assert g.agree(a, b)
    assert not g.agree(a, dict(b, done=[None]))


def test_keep_by_category_counts_kept_and_attempted_and_skips_uncategorised():
    rows = [{"category": "a request in pieces", "keep": True}, {"category": "a request in pieces", "keep": False},
            {"category": "x" * 60, "keep": False}, {"idx": 3, "keep": False, "why": "bad scenario"}]
    out = g.keep_by_category(rows)
    assert out["a request in pieces"] == [1, 2]
    assert out["x" * 40] == [0, 1]
    assert len(out) == 2


def test_finish_writes_by_category_stats(tmp_path):
    import json
    rows = [{"idx": 0, "id": "syn-0", "category": "c1", "keep": True, "target": {"tasks": [1]}},
            {"idx": 1, "id": "syn-1", "category": "c1", "keep": False, "why": "teacher disagrees"}]
    (tmp_path / "labeled.jsonl").write_text("".join(json.dumps(r) + "\n" for r in rows), encoding="utf-8")
    g.finish(tmp_path)
    st = json.loads((tmp_path / "stats.json").read_text())
    assert st["by_category"] == {"c1": [1, 2]} and st["kept"] == 1


def test_task_category_rows_without_tasks_are_dropped_at_split_and_from_resplits(tmp_path, monkeypatch):
    import json
    ask = "a friend asks the owner for a favour (send notes)"
    assert g.task_category(ask) and not g.task_category("a reply showing one of the owner's OPEN tasks is now finished")
    assert not g.task_category(None)
    src = tmp_path / "data-v1"; src.mkdir()
    rows = [{"idx": 0, "id": "syn-0", "category": ask, "keep": True, "target": {"tasks": [{"title": "Send notes"}]}},
            {"idx": 1, "id": "syn-1", "category": ask, "keep": True, "target": {"tasks": []}},
            {"idx": 2, "id": "syn-2", "category": "casual chat, jokes", "keep": True, "target": {"tasks": []}}]
    (src / "labeled-s0.jsonl").write_text("".join(json.dumps(r) + "\n" for r in rows), encoding="utf-8")
    monkeypatch.setattr(sys, "argv", ["gen_data.py", "--out", str(tmp_path / "data-v1f"), "--from", "data-v1"])
    g.main()
    st = json.loads((tmp_path / "data-v1f" / "stats.json").read_text())
    assert st["kept"] == 2 and st["rejected"] == {"category says task": 1}
    assert (src / "labeled-s0.jsonl").read_text(encoding="utf-8").count("\n") == 3   # the source round is untouched


def test_long_one_to_one_request_in_pieces_is_never_a_group_burst():
    cat = next(c for c in g.CATEGORIES if c[0].startswith("a LONG request in pieces in a 1:1 chat"))
    assert cat[1] == "burst"
    plans = [p for p in (g.plan(i, 25) for i in range(20000)) if p["category"] == cat[0]]
    assert plans and not any(p["group"] for p in plans)


def test_plan_covers_long_earlier_context_like_the_app():
    # the app sends up to 8 earlier chat lines; real misses are short asks after 3-8 lines
    plans = [g.plan(i, 7) for i in range(3000)]
    chats = [p["n_earlier"] for p in plans if p["kind"] != "call"]
    assert max(chats) == 8 and any(n == 6 for n in chats)
    assert all(p["n_earlier"] == 0 for p in plans if p["kind"] == "call")


def test_safe_chat_isolates_bad_conversation_and_keeps_batches():
    calls = []

    def call(cs):
        calls.append(len(cs))
        if any(c[0]["content"] == "bad" for c in cs):
            raise TypeError("TextEncodeInput must be Union[...]")
        return [c[0]["content"].upper() for c in cs]

    convs = [[{"role": "user", "content": x}] for x in ["a", "b", "c", "bad", "e", "f", "g", "h"]]
    assert g.safe_chat(call, convs) == ["A", "B", "C", None, "E", "F", "G", "H"]
    assert len(calls) < 8                # good halves ran batched, not one by one
    assert g.safe_chat(call, []) == []


def test_safe_chat_forces_str_contents():
    seen = []
    g.safe_chat(lambda cs: seen.extend(cs) or [1], [[{"role": "user", "content": 5}]])
    assert seen[0][0]["content"] == "5"
