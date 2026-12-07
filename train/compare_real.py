"""Compare eval_real.py results case by case, without printing any message text (the real set is private).

    python train/compare_real.py ../PAA-private/eval-real/train-12b-v22.json ../PAA-private/eval-real/lora-12b-v35.json

The first file is the baseline (the live adapter). Prints passed / false tasks / owner-named titles per file, then every
case that is failed by at least one file with its id, category and found/expected/extra counts, and the cases the
candidate newly fails or newly passes against the baseline. Rows' "output" (model text) is never read.
"""
import argparse
import json
from pathlib import Path

FIELDS = ("ok", "found", "expected", "extra", "cat")


def load(path: str) -> tuple[str, dict, dict]:
    d = json.loads(Path(path).read_text(encoding="utf-8"))
    rows = {r["id"]: {k: r.get(k) for k in FIELDS} for r in d.get("rows", [])}
    return Path(path).stem, d.get("summary", {}), rows


def compare(runs: list[tuple[str, dict, dict]]) -> list[str]:
    out = []
    for name, s, _ in runs:
        out.append(f"{name}: passed {s.get('passed')}/{s.get('cases')}, false tasks {s.get('false_tasks')}, "
                   f"owner-named titles {s.get('owner_named_titles')}")
    ids = sorted({i for _, _, rows in runs for i, r in rows.items() if not r["ok"]})
    if ids:
        out.append("failed somewhere (found/expected/extra, '.' = passed):")
    for i in ids:
        cat = next((rows[i]["cat"] for _, _, rows in runs if i in rows), "?")
        cells = []
        for _, _, rows in runs:
            r = rows.get(i)
            cells.append("-" if r is None else "." if r["ok"] else f"{r['found']}/{r['expected']}/{r['extra']}")
        out.append(f"  {i:<12} {str(cat)[:24]:<24} " + "  ".join(f"{c:>7}" for c in cells))
    if len(runs) >= 2:
        base = runs[0][2]
        for name, _, rows in runs[1:]:
            worse = [i for i in rows if i in base and base[i]["ok"] and not rows[i]["ok"]]
            better = [i for i in rows if i in base and not base[i]["ok"] and rows[i]["ok"]]
            out.append(f"{name} vs {runs[0][0]}: newly failed {len(worse)} {worse}, newly passed {len(better)} {better}")
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("files", nargs="+", help="eval_real.py output JSON files; the first is the baseline")
    a = ap.parse_args()
    print("\n".join(compare([load(f) for f in a.files])))


if __name__ == "__main__":
    main()
