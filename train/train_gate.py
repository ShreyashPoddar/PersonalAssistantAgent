"""P5-T2: the "could this message hold a task?" gate. A hashed word/char n-gram logistic regression trained on the
synthetic chat data (label: the model would add, complete or update a task). Its threshold is set on the validation
set for high recall, so real tasks are not skipped; the app only uses it when the owner turns the gate on.

    python train/train_gate.py --data C:/Users/shrey/paa-llm/data/data-v16 --out app/src/main/assets/task_gate.json

The feature hashing here and in core/brain/TaskGate.kt must stay identical (FNV-1a 32-bit of UTF-8, same n-grams).
"""
from __future__ import annotations

import argparse
import base64
import json
import re
import struct
from pathlib import Path

import numpy as np
from scipy.sparse import csr_matrix
from sklearn.linear_model import LogisticRegression

BITS = 15                      # 32768 buckets × float16 = 64 KB asset
WORD = re.compile(r"[a-z0-9\u0900-\u097f']+")


def fnv1a(s: str) -> int:
    h = 0x811C9DC5
    for b in s.encode("utf-8"):
        h ^= b
        h = (h * 0x01000193) & 0xFFFFFFFF
    return h


def text_of(message: str, recent: list[str]) -> str:
    """What the gate reads: the message plus the last two lines before it (a follow-up needs its context)."""
    return (" \n ".join((recent or [])[-2:] + [message or ""])).lower()


def features(text: str) -> list[int]:
    words = WORD.findall(text)
    feats = ["w:" + w for w in words] + ["b:" + a + " " + b for a, b in zip(words, words[1:])]
    t = " " + " ".join(words) + " "
    feats += ["c:" + t[i:i + 3] for i in range(len(t) - 2)]
    feats.append("len:" + str(min(len(words), 30) // 3))
    return [fnv1a(f) & ((1 << BITS) - 1) for f in feats]


def load(path: Path):
    xs, ys = [], []
    for line in path.read_text(encoding="utf-8").splitlines():
        r = json.loads(line)
        t = r["target"]
        xs.append(text_of(r["message"], r["ctx"].get("recent", [])))
        ys.append(int(bool(t.get("tasks") or t.get("done") or t.get("update"))))
    return xs, np.array(ys)


def matrix(texts: list[str]) -> csr_matrix:
    rows, cols, vals = [], [], []
    for i, t in enumerate(texts):
        f = features(t)
        for c in f:
            rows.append(i); cols.append(c); vals.append(1.0 / max(1, len(f)) ** 0.5)
    m = csr_matrix((vals, (rows, cols)), shape=(len(texts), 1 << BITS))
    m.sum_duplicates()
    return m


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--recall", type=float, default=0.98)
    a = ap.parse_args()
    d = Path(a.data)
    xtr, ytr = load(d / "train.jsonl")
    xva, yva = load(d / "val.jsonl")
    xte, yte = load(d / "test.jsonl")
    clf = LogisticRegression(C=4.0, max_iter=2000, class_weight={0: 1.0, 1: 2.0})
    clf.fit(matrix(xtr), ytr)
    w = clf.coef_[0].astype(np.float16)
    b = float(clf.intercept_[0])

    def scores(texts):   # the same arithmetic the app does: float16 weights, float32 sum
        m = matrix(texts)
        return 1 / (1 + np.exp(-(m @ w.astype(np.float32) + b)))

    sv = scores(xva)
    pos = np.sort(sv[yva == 1])
    thr = float(pos[int((1 - a.recall) * len(pos))])          # keep at least `recall` of task messages
    st = scores(xte)
    rec = float((st[yte == 1] >= thr).mean())
    skip = float((st[yte == 0] < thr).mean())
    print(f"threshold {thr:.4f}  test recall {rec:.3f}  non-task messages skipped {skip:.3f}  (n={len(yte)})")
    out = {"bits": BITS, "bias": b, "threshold": thr, "recall_test": round(rec, 4), "skip_test": round(skip, 4),
           "data": d.name, "weights_f16_b64": base64.b64encode(w.tobytes()).decode()}
    Path(a.out).write_text(json.dumps(out))
    print("wrote", a.out, Path(a.out).stat().st_size // 1024, "KB")
    # the app's own test checks these exact scores (TaskGateTest)
    probe = ["ok", "kal 5 baje tak notes bhej dena", "Your OTP is 123456", "bhai assignment submit kar dena kal tak"]
    print(json.dumps({p: round(float(s), 4) for p, s in zip(probe, scores([text_of(p, []) for p in probe]))}))


if __name__ == "__main__":
    main()
