"""Side job (owner, 2026-12-03): runs a friend's MSLesSeg experiment (U-Net attention-gate study) on the DGX.

    python train/mslesseg.py --out <dir> [--per-gpu 2]     # launched by the DGX poller (step: mslesseg)

Inputs come from the private HF dataset (PAA_HF_REPO, folder mslesseg-input/): code/ (the friend's scripts),
work/ (his Colab MSLesSeg_work: manifest, splits, pre-processed cache, finished runs) and data/MSLesSeg Dataset.zip.
Nothing of his is in this repo. Steps, each skipped when already done (so a paused/restarted job resumes):
  1. download + unzip, rewrite his Colab paths to this box
  2. venv-mslesseg (system-site-packages over the PAA venv: reuses its CUDA torch) + his extra packages
  3. the 25 training runs of his notebook section 9 (finished ones skipped, an interrupted one resumes), several
     at a time on every visible card
  4. section 10: infer, evaluate, evaluate --raters, stats, make_figures
  5. results + run summaries -> <repo>/mslesseg-results/ ; big files (data, cache, checkpoints) deleted locally
"""
import argparse
import os
import shutil
import signal
import subprocess
import sys
import time
import zipfile
from pathlib import Path

COLAB_DATA = "/content/drive/MyDrive/MSLesSeg/extracted"
COLAB_WORK = "/content/drive/MyDrive/MSLesSeg_work"
JOBS = [(a, s, "hybrid") for s in range(5) for a in ("unet", "att", "res", "resatt")] + [("unet", s, "dice") for s in range(5)]
CHILDREN: list[subprocess.Popen] = []


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


def stop_children(*_):
    for p in CHILDREN:
        if p.poll() is None:
            p.terminate()
    for p in CHILDREN:
        try:
            p.wait(60)
        except subprocess.TimeoutExpired:
            p.kill()
    sys.exit(75)   # poller: paused, resume later (train.py resumes from last.pt)


def fetch(out: Path, repo: str):
    src = out / "src"
    if not (src / ".downloaded").exists():
        from huggingface_hub import snapshot_download
        log("downloading inputs from", repo)
        snapshot_download(repo, repo_type="dataset", allow_patterns=["mslesseg-input/**"], local_dir=str(out / "dl"),
                          token=os.environ.get("HF_TOKEN"))
        if src.exists():
            shutil.rmtree(src)
        (out / "dl" / "mslesseg-input").rename(src)
        shutil.rmtree(out / "dl", ignore_errors=True)
        (src / ".downloaded").touch()
    data = out / "data"
    if not (data / ".done").exists():
        log("unzipping the dataset")
        with zipfile.ZipFile(src / "data" / "MSLesSeg Dataset.zip") as z:
            z.extractall(data)
        (data / ".done").touch()
    work = src / "work"
    # his Colab paths -> this box (manifest, cache geometry json, config)
    files = [work / "manifest.csv", work / "config.json", *(work / "preproc").glob("*.json")]
    for f in files:
        t = f.read_text(encoding="utf-8")
        n = t.replace(COLAB_DATA, data.as_posix()).replace(COLAB_WORK, work.as_posix())
        if n != t:
            f.write_text(n, encoding="utf-8")
    return src / "code", work


def venv(out: Path) -> str:
    home = Path(os.environ.get("PAA_HOME", Path.home() / "paa"))
    v = home / "venv-mslesseg"
    py = v / "bin" / "python"
    if not (v / ".ok").exists():
        log("building", v)
        import sysconfig
        shutil.rmtree(v, ignore_errors=True)
        subprocess.run([sys.executable, "-m", "venv", str(v)], check=True)
        # a venv made from inside a venv only sees the base Python: link the PAA venv's packages (its CUDA torch) via
        # a .pth file; they come after the new venv's own site-packages, and pip counts them as installed
        site = subprocess.run([str(py), "-c", "import sysconfig; print(sysconfig.get_paths()['purelib'])"],
                              capture_output=True, text=True, check=True).stdout.strip()
        Path(site, "paa_venv.pth").write_text(sysconfig.get_paths()["purelib"] + "\n")
        subprocess.run([str(py), "-m", "pip", "install", "-q", "SimpleITK>=2.3", "statsmodels>=0.14", "scikit-learn>=1.3",
                        "matplotlib>=3.7", "scipy>=1.10", "pandas>=2.0"], check=True)
        subprocess.run([str(py), "-c", "import torch, SimpleITK, statsmodels; print('torch', torch.__version__, torch.cuda.is_available())"], check=True)
        (v / ".ok").touch()
    return str(py)


def train_all(py, code, cfg, work, logs, gpus, per_gpu):
    todo = [j for j in JOBS if not (work / "runs" / j[2] / j[0] / f"seed{j[1]}" / "run.json").exists()]
    log(f"{len(JOBS) - len(todo)}/{len(JOBS)} runs already done; {len(todo)} to go on GPUs {gpus} x{per_gpu}")
    slots = [g for g in gpus for _ in range(per_gpu)]
    running = {}   # slot index -> (proc, job)
    failed = []
    while todo or running:
        for i in range(len(slots)):
            if i not in running and todo:
                arch, seed, loss = todo.pop(0)
                env = dict(os.environ, CUDA_VISIBLE_DEVICES=slots[i])
                f = open(logs / f"train_{loss}_{arch}_seed{seed}.log", "a")
                p = subprocess.Popen([py, "train.py", "--config", str(cfg), "--arch", arch, "--seed", str(seed), "--loss", loss],
                                     cwd=code, env=env, stdout=f, stderr=subprocess.STDOUT)
                CHILDREN.append(p)
                running[i] = (p, (arch, seed, loss), time.time())
                log(f"start {loss} {arch} seed{seed} on gpu {slots[i]}")
        time.sleep(15)
        for i, (p, j, t0) in list(running.items()):
            if p.poll() is not None:
                del running[i]
                ok = p.returncode == 0
                log(f"{'done' if ok else 'FAILED rc=%d' % p.returncode} {j[2]} {j[0]} seed{j[1]} in {(time.time() - t0) / 60:.1f} min")
                if not ok:
                    failed.append(j)
    if failed:
        sys.exit(f"failed runs: {failed} (see logs/)")


def upload(out: Path, work: Path, logs: Path, repo: str):
    from huggingface_hub import HfApi
    res = out / "results"
    if res.exists():
        shutil.rmtree(res)
    shutil.copytree(work / "results", res)
    shutil.copytree(logs, res / "logs", dirs_exist_ok=True)
    for f in [*(work / "runs").glob("*/*/seed*/run.json"), *(work / "runs").glob("*/*/seed*/history.csv"), work / "splits.json"]:
        d = res / "runs" / f.relative_to(work / "runs") if "runs" in f.parts else res / f.name
        d.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(f, d)
    api = HfApi(token=os.environ["HF_TOKEN"])
    api.upload_folder(folder_path=str(res), path_in_repo="mslesseg-results/results", repo_id=repo, repo_type="dataset",
                      commit_message="mslesseg results")
    api.upload_folder(folder_path=str(work / "runs"), path_in_repo="mslesseg-results/runs", repo_id=repo, repo_type="dataset",
                      allow_patterns=["**/best.pt"], commit_message="mslesseg checkpoints")
    log("uploaded results ->", repo, "mslesseg-results/")


RERUN = r"""
set -eo pipefail
W={W}
CODE={CODE}
CFG=$W/config.json
# 0. keep a copy of the original results (3 December)
[ -e $W/results_3dec_original ] || cp -r $W/results $W/results_3dec_original
# 1. check that everything is in place (runs/pilot is his pilot run: infer/evaluate/stats skip it)
echo "best.pt:  $(ls $W/runs/*/*/seed*/best.pt | wc -l) ($(ls $W/runs/*/*/seed*/best.pt | grep -vc /pilot/) without runs/pilot)"
echo "run.json: $(ls $W/runs/*/*/seed*/run.json | wc -l)"
echo "test npz: $(ls $W/preproc/test_*.npz | wc -l)"
[ "$(ls $W/runs/*/*/seed*/best.pt | grep -vc /pilot/)" = 25 ] && [ "$(ls $W/runs/*/*/seed*/run.json | wc -l)" = 25 ] \
  || {{ echo "checkpoints/run.json missing: stopping"; exit 3; }}
[ "$(ls $W/preproc/test_*.npz | wc -l)" = 22 ] || {{ echo "preproc test files missing: stopping (report back)"; exit 3; }}
# 2. run the test step
cd $CODE
python infer.py    --config $CFG 2>&1 | tee $W/rerun_infer.log
python evaluate.py --config $CFG 2>&1 | tee $W/rerun_evaluate.log
python stats.py    --config $CFG 2>&1 | tee $W/rerun_stats.log
# 3. pack
cd $W
find runs \( -name metrics.csv -o -name lesions.csv -o -name attention.json \) | tar czf ~/MSLesSeg_perpatient.tar.gz -T -
echo "files in MSLesSeg_perpatient.tar.gz: $(tar tzf ~/MSLesSeg_perpatient.tar.gz | wc -l)"
tar czf ~/MSLesSeg_results_rerun.tar.gz results rerun_*.log
"""


def rerun_test(py: str, code: Path, work: Path, repo: str):
    """Sir's RERUN_TEST_STEP.md (2026-12-05), command for command: test step only, no training, nothing deleted."""
    import shlex
    env = dict(os.environ, PATH=str(Path(py).parent) + os.pathsep + os.environ["PATH"])
    script = RERUN.format(W=shlex.quote(work.as_posix()), CODE=shlex.quote(code.as_posix()))
    r = subprocess.run(["bash", "-c", script], env=env)
    if r.returncode:
        sys.exit(f"rerun stopped rc={r.returncode}")
    from huggingface_hub import HfApi
    api = HfApi(token=os.environ["HF_TOKEN"])
    for f in ("MSLesSeg_perpatient.tar.gz", "MSLesSeg_results_rerun.tar.gz"):
        api.upload_file(path_or_fileobj=str(Path.home() / f), path_in_repo=f"mslesseg-results/rerun/{f}", repo_id=repo,
                        repo_type="dataset", commit_message=f"mslesseg rerun: {f}")
    log("uploaded both tarballs ->", repo, "mslesseg-results/rerun/ (nothing deleted on this box)")


EXTERNAL = r"""
cd {OUT}
echo "== 1. unzip into a new folder (training code src/code and src/work/runs untouched)"
if [ -e mslesseg_code_external ]; then echo "mslesseg_code_external already exists: not overwritten"
else unzip -q {ZIP} && echo "created $(pwd)/mslesseg_code_external ($(find mslesseg_code_external -type f | wc -l) files)"; fi
echo "== 2. FSL"
echo '$ which flirt'; which flirt || true
echo '$ echo $FSLDIR'; echo "$FSLDIR"
echo '(same two in a login shell:)'; bash -lc 'which flirt; echo "FSLDIR=$FSLDIR"' 2>&1 || true
echo "module command: $(type -t module || echo none); conda: $(command -v conda || echo none)"
echo "free space in $(pwd): $(df -h . | awk 'NR==2 {{print $4}}')"
echo "== 3. smoke test (python = {PY})"
cd mslesseg_code_external
set -o pipefail
CUDA_VISIBLE_DEVICES= {PY} tests/smoke_external.py > {OUT}/smoke_external.log 2>&1; echo "exit code $?"
echo "--- last 20 lines:"; tail -20 {OUT}/smoke_external.log
echo "== 4. MSLesSeg runs folder: {WORK} ($(ls {WORK}/runs/*/*/seed*/best.pt | grep -vc /pilot/) best.pt without runs/pilot)"
"""


def external_setup(out: Path, py: str, repo: str):
    """Sir's mail 2026-12-05 (MSSEG-2016 prep): unzip his new code beside the training code, FSL check, CPU smoke test.
    Nothing is trained, nothing in src/ is changed; the report goes to the log and to HF."""
    import shlex
    from huggingface_hub import HfApi, hf_hub_download
    z = hf_hub_download(repo, "mslesseg-input/external/MSSEG_external_validation_code.zip", repo_type="dataset",
                        token=os.environ.get("HF_TOKEN"), local_dir=str(out / "dl"))
    q = lambda p: shlex.quote(Path(p).as_posix())
    script = EXTERNAL.format(OUT=q(out), ZIP=q(z), PY=q(py), WORK=q(out / "src" / "work"))
    rep = subprocess.run(["bash", "-c", script], capture_output=True, text=True)
    text = rep.stdout + rep.stderr
    print(text, flush=True)
    (out / "external_setup.txt").write_text(text)
    api = HfApi(token=os.environ["HF_TOKEN"])
    for f in ("external_setup.txt", "smoke_external.log"):
        if (out / f).exists():
            api.upload_file(path_or_fileobj=str(out / f), path_in_repo=f"mslesseg-results/external/{f}", repo_id=repo,
                            repo_type="dataset", commit_message=f"mslesseg external setup: {f}")
    log("external setup report uploaded")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--per-gpu", type=int, default=2, help="training runs at once on each card")
    ap.add_argument("--rerun-test", action="store_true",
                    help="Sir's RERUN_TEST_STEP.md: infer/evaluate/stats only from the saved checkpoints; keeps everything")
    ap.add_argument("--external-setup", action="store_true",
                    help="Sir's MSSEG prep: unzip mslesseg_code_external, FSL check, CPU smoke test; nothing else")
    a = ap.parse_args()
    for s in (signal.SIGUSR1, signal.SIGTERM, signal.SIGHUP):
        signal.signal(s, stop_children)
    out = Path(a.out).resolve()
    out.mkdir(parents=True, exist_ok=True)
    repo = os.environ.get("PAA_HF_REPO", "ShreyashPoddar/paa-artifacts")
    if a.external_setup:
        external_setup(out, venv(out), repo)
        return
    if a.rerun_test:
        (out / ".no_backup").touch()   # the poller must not copy GBs of his data to HF; the job uploads its 2 tarballs
    code, work = fetch(out, repo)
    py = venv(out)
    if a.rerun_test:
        rerun_test(py, code, work, repo)
        return
    cfg = work / "config.json"
    logs = out / "logs"
    logs.mkdir(exist_ok=True)
    gpus = [g for g in os.environ.get("CUDA_VISIBLE_DEVICES", "0").split(",") if g] or ["0"]
    train_all(py, code, cfg, work, logs, gpus, a.per_gpu)
    env = dict(os.environ, CUDA_VISIBLE_DEVICES=gpus[0])
    for step in (["infer.py"], ["evaluate.py"], ["evaluate.py", "--raters"], ["stats.py"], ["make_figures.py"]):
        log("run", *step)
        with open(logs / f"{'_'.join(s.strip('-').replace('.py', '') for s in step)}.log", "a") as f:
            r = subprocess.run([py, *step, "--config", str(cfg)], cwd=code, env=env, stdout=f, stderr=subprocess.STDOUT)
        if r.returncode and step in (["evaluate.py", "--raters"], ["make_figures.py"]):
            log(f"{step} failed rc={r.returncode}: optional, carrying on")
        elif r.returncode:
            sys.exit(f"{step} failed rc={r.returncode} (see logs/)")
    upload(out, work, logs, repo)
    # keep the box (and the poller's own backup of this out dir) small: results only
    for d in ("src", "data"):
        shutil.rmtree(out / d, ignore_errors=True)
    log("all done:", (out / "results" / "results_summary.md").exists() and "results_summary.md written")


if __name__ == "__main__":
    main()
