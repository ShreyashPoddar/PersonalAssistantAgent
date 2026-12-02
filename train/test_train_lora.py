"""Offline tests for train_lora.py helpers (no GPU, no model).

    python -m pytest -q train/test_train_lora.py
"""
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).parent))
import train_lora as t  # noqa: E402


def rows(*cats):
    return [{"category": c, "target": {"tasks": []}} for c in cats]


def test_upsample_repeats_matching_categories():
    out = t.upsample(rows("a request that arrives in pieces: x", "casual chat", "a request with no name"),
                     "in.pieces:3,request.with.no.name:2")
    cats = [r["category"] for r in out]
    assert cats.count("a request that arrives in pieces: x") == 3
    assert cats.count("a request with no name") == 2
    assert cats.count("casual chat") == 1


def test_upsample_first_rule_wins_and_is_case_insensitive():
    out = t.upsample(rows("A Request That Arrives In Pieces"), "in pieces:4;request:2")
    assert len(out) == 4


def test_upsample_empty_spec_and_missing_category():
    assert len(t.upsample(rows("x") + [{"target": {}}], "")) == 2
    assert len(t.upsample([{"target": {}}], "x:3")) == 1


@pytest.mark.parametrize("bad", ["pieces", "pieces:0", ":3", "pieces:x"])
def test_upsample_rejects_bad_rules(bad):
    with pytest.raises(SystemExit):
        t.upsample(rows("pieces"), bad)


def test_owner_in_title():
    r = {"owner_names": ["Asha"], "target": {"tasks": [{"title": "Send Asha's notes"}]}}
    assert t.owner_in_title(r)
    r["target"]["tasks"][0]["title"] = "Send notes to Ravi"
    assert not t.owner_in_title(r)
