import app_do


def test_clean_drops_bad_ops():
    o = app_do.clean({"ops": [{"op": "set", "kind": "txn", "id": "a"}, {"kind": "txn"}, "x"], "reply": " ok "})
    assert o == {"ops": [{"op": "set", "kind": "txn", "id": "a"}], "reply": "ok"}


def test_prompt_has_blueprint_and_screens():
    p = app_do.prompt("Shreyash", "Friday 2026-12-05 19:53",
                      {"screens": "Today, Money", "transactions": [{"id": "t1", "amount": "7500"}]}, "")
    assert "Today, Money" in p and '"id":"t1"' in p and "money, not a time" in p
