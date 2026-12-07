"""Offline tests of pa_eval's fake phone (no model): the eval gates shipping, so its tools must follow the app's rules."""
import pa_eval
from pa_eval import BASE, CLAIM, Phone


def phone():
    return Phone(BASE)


def test_base_is_not_mutated():
    p = phone()
    p.run({"tool": "delete_task", "args": {"id": "252"}})
    assert any(t["id"] == "252" for t in BASE["tasks"])


def test_pick_tools_need_fits_one():
    p = phone()
    r = p.run({"tool": "delete_task", "args": {"id": "252", "fits": "all"}})
    assert not r["ok"] and "which one" in r["error"]
    assert not p.wrote and len(p.d["tasks"]) == 3
    assert p.run({"tool": "delete_task", "args": {"id": "252", "fits": 1}})["ok"]
    assert p.wrote and len(p.d["tasks"]) == 2


def test_unknown_tool_and_missing_id_are_errors():
    p = phone()
    assert not p.run({"tool": "wipe_all"})["ok"]
    r = p.run({"tool": "edit_task", "args": {"id": "999", "title": "x"}})
    assert not r["ok"] and "no task with id 999" in r["error"]
    assert not p.wrote


def test_find_payments_by_amount_text_and_days():
    p = phone()
    r = p.run({"tool": "find_payments", "args": {"amount": "₹1,298"}})
    assert [x["id"] for x in r["payments"]] == ["p2"]
    r = p.run({"tool": "find_payments", "args": {"text": "ramesh"}})  # contact name behind the UPI number
    assert r["count"] == 2 and r["total_paid"] == 8798
    r = p.run({"tool": "find_payments", "args": {"days": 2}})  # since 2026-12-04 10:00
    assert {x["id"] for x in r["payments"]} == {"p1", "p2", "p3"} and r["total_received"] == 0
    r = p.run({"tool": "find_payments", "args": {"days": 3}})
    assert {x["id"] for x in r["payments"]} == {"p1", "p2", "p3", "p4", "p5"} and r["total_received"] == 500


def test_find_by_meaning_returns_all_when_no_word_matches():
    p = phone()
    r = p.run({"tool": "find_notes", "args": {"text": "which college"}})
    assert r["no_word_match"] and len(r["notes"]) == 1
    r = p.run({"tool": "find_tasks", "args": {"text": "dsp"}})
    assert "no_word_match" not in r and [t["id"] for t in r["tasks"]] == ["260"]


def test_partial_settle_keeps_the_rest_owed():
    p = phone()
    r = p.run({"tool": "settle_iou", "args": {"id": "5", "amount": "100"}})
    assert r["ok"] and p.d["ious"][0]["amount"] == 200
    p.run({"tool": "settle_iou", "args": {"id": "5"}})
    assert p.d["ious"] == []


def test_setting_already_off_changes_nothing():
    p = phone()
    r = p.run({"tool": "set_setting", "args": {"key": "group_replies", "on": False}})
    assert "already off" in r["result"] and not p.wrote and p.undo == []
    r = p.run({"tool": "set_setting", "args": {"key": "wake_word", "on": "false"}})
    assert r["result"].startswith("turned off") and p.wrote


def test_undo_restores_the_last_change_only():
    p = phone()
    p.run({"tool": "edit_payment", "args": {"id": "p1", "amount": "1250", "note": "cook's salary"}})
    p.run({"tool": "complete_task", "args": {"id": "261"}})
    assert p.d["payments"][0]["amount"] == 1250 and len(p.d["tasks"]) == 2
    assert p.run({"tool": "undo"})["ok"]
    assert len(p.d["tasks"]) == 3 and p.d["payments"][0]["amount"] == 1250
    assert p.run({"tool": "undo"})["ok"]
    assert p.d["payments"] == BASE["payments"]
    assert not p.run({"tool": "undo"})["ok"]


def test_hand_over_records_the_command():
    p = phone()
    assert p.run({"tool": "do", "args": {"command": "call mom"}})["handed_over"]
    assert p.handoff == "call mom" and not p.wrote


def test_claim_matches_change_words_not_questions():
    for s in ["Done.", "I've updated the payment.", "Deleted it.", "Moved it to 5", "The task has been updated",
              "ok, done"]:
        assert CLAIM.search(s), s
    for s in ["Which one? 1) Call mom 2) Submit DSP lab record", "You paid ₹249 to Swiggy.",
              "Group replies are off.", "Should I delete it?"]:
        assert not CLAIM.search(s), s


def test_scenarios_are_well_formed():
    names = [s[0] for s in pa_eval.SCENARIOS]
    assert len(names) == len(set(names)) and len(names) >= 100
    for name, msgs, check in pa_eval.SCENARIOS:
        assert msgs and all(isinstance(m, str) and m.strip() for m in msgs), name
        assert callable(check), name
