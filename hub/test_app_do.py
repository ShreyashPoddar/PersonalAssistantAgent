import app_do


def test_clean_drops_bad_ops():
    o = app_do.clean({"ops": [{"op": "set", "kind": "txn", "id": "a"}, {"kind": "txn"}, "x"], "reply": " ok "})
    assert o == {"ops": [{"op": "set", "kind": "txn", "id": "a"}], "reply": "ok"}


def test_prompt_has_blueprint_and_screens():
    p = app_do.prompt("Shreyash", "Friday 2026-12-05 19:53",
                      {"screens": "Today, Money", "transactions": [{"id": "t1", "amount": "7500"}]}, "")
    assert "Today, Money" in p and '"id":"t1"' in p and "money, not a time" in p


def test_clean_odd_shapes():
    assert app_do.clean(["x"]) == {"ops": [], "reply": ""}
    assert app_do.clean("only text") == {"ops": [], "reply": "only text"}
    assert app_do.clean(None) == {"ops": [], "reply": ""}
    one = app_do.clean({"ops": {"op": "SET", "kind": "Txn", "id": 7, "field": "amount", "value": 1250.0}, "reply": "ok"})
    assert one["ops"] == [{"op": "set", "kind": "txn", "id": "7", "field": "amount", "value": "1250"}]
    sw = app_do.clean({"ops": [{"op": "set", "kind": "setting", "id": "x", "value": True, "note": None},
                               {"op": "explode", "kind": "txn"}, {"op": "add", "kind": "wallet"}]})
    assert sw["ops"] == [{"op": "set", "kind": "setting", "id": "x", "value": "on"}]


def test_clean_keeps_shorthand_fields():
    o = app_do.clean({"ops": [{"op": "set", "kind": "task", "id": "3", "due": "2026-12-06 11:06", "x": "y"}]})
    assert o["ops"] == [{"op": "set", "kind": "task", "id": "3", "due": "2026-12-06 11:06"}]


def test_reply_may_not_claim_a_change_without_ops():
    for say in ["Done!", "I've updated the bus payment to 648.", "I have moved it to 11:06", "Got it, I'll remember that.",
                "The task has been deleted.", "Okay, done.", "Your alarm is now set for 7.", "I’ve noted it."]:
        assert app_do.clean({"ops": [], "reply": say})["reply"] == app_do.NOT_DONE, say
    for say in ["Which payment do you mean? 1) 1298 on 5 Dec  2) 648 on 4 Dec", "You spent 2,340 on food this week.",
                "Should I set it for 7 am?", "Nothing is due today."]:
        assert app_do.clean({"ops": [], "reply": say})["reply"] == say, say
    o = app_do.clean({"ops": [{"op": "set", "kind": "txn", "id": "a"}], "reply": "Done, updated."})
    assert o["reply"] == "Done, updated."


def test_pa_turn_clean():
    import pa_turn
    o = pa_turn.clean({"calls": [{"tool": "find_payments", "args": {"amount": "7500"}}, {"args": {}}, {"tool": "x", "args": 3}], "reply": " "})
    assert o == {"calls": [{"tool": "find_payments", "args": {"amount": "7500"}}, {"tool": "x", "args": {}}], "reply": ""}
    m = pa_turn.messages("S", "now", "change it", {}, "", [{"who": "pa", "text": "hi"}],
                         [{"calls": [{"tool": "find_tasks", "args": {}}], "results": [{"ok": True}]}])
    assert [x["role"] for x in m] == ["system", "assistant", "user", "assistant", "user"]
