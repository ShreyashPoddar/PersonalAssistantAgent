"""Score several 12B LoRA candidates against the live adapter with ONE model-server restart, and file them.

    python train/score_candidates.py train-12b-v37 train-12b-v38 train-12b-v39 [--apply]

1. downloads <name>/paa-lora.gguf + train_summary.json from the private HF dataset into paa-llm\\lora-candidates\\
   (outside paa-llm\\lora\\, so the launcher never serves an unscored adapter);
2. restarts hub\\start_laptop.ps1 with -Lora <live> -TestLora <all candidates> (live traffic stays on id 0 at scale 1);
3. runs train/eval_real.py for each candidate (per-request scales: only that candidate at 1);
4. prints passed / false tasks / categories against the live adapter's saved result and a verdict per candidate.
With --apply the best winner (if any) moves to paa-llm\\lora\\ (the launcher serves the newest there), losers to
paa-llm\\lora-rejected\\, and the launcher restarts plain. Prints counts and category names only, never message text.
"""
import argparse
import json
import os
import shutil
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

HOME = Path(os.environ.get("USERPROFILE", str(Path.home())))
LLM = HOME / "paa-llm"
REPO = Path(__file__).resolve().parent.parent
PRIVATE = REPO.parent / "PAA-private"
SERVER = "http://127.0.0.1:8081"


def cat_counts(summary: dict) -> dict[str, tuple[int, int]]:
    out = {}
    for k, v in (summary.get("by_category") or {}).items():
        a, b = str(v).split("/")
        out[k] = (int(a), int(b))
    return out


def verdict(base: dict, cand: dict) -> tuple[bool, str]:
    """Ship rule: more passed, or equal passed with fewer false tasks and no category collapse (a category that
    loses 2+ cases, or drops to 0 from above 0)."""
    bp, cp = base.get("passed", 0), cand.get("passed", 0)
    bf, cf = base.get("false_tasks", 0), cand.get("false_tasks", 0)
    bc, cc = cat_counts(base), cat_counts(cand)
    collapsed = [k for k, (n, _) in bc.items() if k in cc and (n - cc[k][0] >= 2 or (n > 0 and cc[k][0] == 0))]
    if cp > bp:
        return True, f"better: {cp} > {bp} passed"
    if cp == bp and cf < bf and not collapsed:
        return True, f"equal passed, fewer false tasks ({cf} < {bf})"
    why = f"{cp} vs {bp} passed, false {cf} vs {bf}"
    return False, why + (f", collapsed: {', '.join(collapsed)}" if collapsed else "")


def category_diff(base: dict, cand: dict) -> str:
    bc, cc = cat_counts(base), cat_counts(cand)
    parts = [f"{k} {cc[k][0]}/{cc[k][1]} ({cc[k][0] - n:+d})" for k, (n, _) in bc.items() if k in cc and cc[k][0] != n]
    return "; ".join(parts) or "same per category"


def scales_for(i: int, n: int) -> str:
    """--lora-adapters string that turns on candidate i (1-based) of n and everything else off."""
    return ",".join(["0:0"] + [f"{k}:{1 if k == i else 0}" for k in range(1, n + 1)])


def live_adapter() -> Path:
    found = sorted((LLM / "lora").rglob("paa-lora.gguf"), key=lambda p: p.stat().st_mtime, reverse=True)
    if not found:
        sys.exit("no live adapter under paa-llm\\lora")
    return found[0]


def download(names: list[str]) -> None:
    from huggingface_hub import snapshot_download
    pats = [f"{n}/{f}" for n in names for f in ("paa-lora.gguf", "train_summary.json")]
    snapshot_download("ShreyashPoddar/paa-artifacts", repo_type="dataset", allow_patterns=pats,
                      local_dir=str(LLM / "lora-candidates"))


def restart_launcher(lora: Path | None, test: list[Path]) -> None:
    args = ["-ExecutionPolicy", "Bypass", "-File", str(REPO / "hub" / "start_laptop.ps1")]
    if lora:
        args += ["-Lora", str(lora)]
    env = dict(os.environ, PAA_TEST_LORAS=",".join(str(p) for p in test))
    # the list goes through an env var: Start-Process re-splits arguments with spaces
    ps = ("$a = @(" + ",".join(f"'{a}'" for a in args) + "); if ($env:PAA_TEST_LORAS) { $a += @('-TestLora', $env:PAA_TEST_LORAS) }; "
          "Start-Process powershell -ArgumentList $a -WindowStyle Minimized")
    subprocess.run(["powershell", "-NoProfile", "-Command", ps], env=env, check=True)
    time.sleep(10)   # the new launcher first stops the old llama-server
    for _ in range(120):
        try:
            if b"ok" in urllib.request.urlopen(SERVER + "/health", timeout=5).read():
                break
        except Exception:
            pass
        time.sleep(5)
    else:
        sys.exit("model server did not come back")
    time.sleep(5)   # the launcher sets the adapter scales right after health turns ok
    loaded = json.loads(urllib.request.urlopen(SERVER + "/lora-adapters", timeout=10).read())
    got = [Path(a["path"]).resolve() for a in loaded]
    want = [Path(p).resolve() for p in ([lora] if lora else got[:1]) + test]
    if got != want or (loaded and loaded[0].get("scale") != 1):
        sys.exit(f"unexpected adapters loaded: {[(p.parent.name, a.get('scale')) for p, a in zip(got, loaded)]}")
    print("serving:", ", ".join(f"{p.parent.name}@{a.get('scale')}" for p, a in zip(got, loaded)))


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("names", nargs="+", help="artifact folders, e.g. train-12b-v37")
    ap.add_argument("--set", default=str(PRIVATE / "realset-v1.jsonl"))
    ap.add_argument("--out", default=str(PRIVATE / "eval-real"))
    ap.add_argument("--skip-download", action="store_true")
    ap.add_argument("--skip-eval", action="store_true", help="reuse saved eval-real/lora-12b-<v>.json results")
    ap.add_argument("--apply", action="store_true", help="file winner/losers and restart the launcher plain")
    a = ap.parse_args()

    live = live_adapter()
    base_file = Path(a.out) / f"{live.parent.name}.json"
    base = json.loads(base_file.read_text(encoding="utf-8"))["summary"]
    cands = [LLM / "lora-candidates" / n / "paa-lora.gguf" for n in a.names]
    if not a.skip_download:
        download(a.names)
    missing = [str(p) for p in cands if not p.exists()]
    if missing:
        sys.exit(f"missing: {missing}")
    evname = {n: n.replace("train-", "lora-") for n in a.names}
    if not a.skip_eval:
        restart_launcher(live, cands)
        for i, n in enumerate(a.names, 1):
            subprocess.run([sys.executable, str(REPO / "train" / "eval_real.py"), "--set", a.set, "--server", SERVER,
                            "--name", evname[n], "--prompt", "student", "--lora-adapters", scales_for(i, len(a.names)),
                            "--out", a.out], check=True, stdout=subprocess.DEVNULL)
    print(f"live {live.parent.name}: {base.get('passed')}/{base.get('cases')}, false {base.get('false_tasks')}")
    results = []
    for n in a.names:
        s = json.loads((Path(a.out) / f"{evname[n]}.json").read_text(encoding="utf-8"))["summary"]
        ok, why = verdict(base, s)
        results.append((ok, s.get("passed", 0), -s.get("false_tasks", 0), n))
        print(f"{n}: {s.get('passed')}/{s.get('cases')}, false {s.get('false_tasks')} -> "
              f"{'SHIP' if ok else 'reject'} ({why}); {category_diff(base, s)}")
    if not a.apply:
        return
    winners = sorted(r for r in results if r[0])
    best = winners[-1][3] if winners else None
    for _, _, _, n in results:
        dest = LLM / ("lora" if n == best else "lora-rejected") / n
        if dest.exists():
            sys.exit(f"{dest} already exists; not moving")
        shutil.move(str(LLM / "lora-candidates" / n), str(dest))
        if n == best:   # the launcher serves the newest paa-lora.gguf
            (dest / "paa-lora.gguf").touch()
        print(f"{n} -> {dest.parent.name}")
    restart_launcher(None, [])   # no -Lora: the launcher picks the newest under paa-llm\lora


if __name__ == "__main__":
    main()
