#!/usr/bin/env bash
# PAA GPU queue poller on the DGX: the ONLY way PAA jobs start, and the off-campus control channel.
# Same design as LocalAI's scripts/cloud/dgx/queue_poll.sh, as a separate lane (~/paa, tmux "paa-queue"):
# the DGX has no inbound access, so everything goes through GitHub, outbound only.
#   - reads queue.yaml (branch gpu-queue) every PAA_QUEUE_INTERVAL s
#   - `jobs:`    starts each new job id once (whitelisted steps only, code pinned to a commit on main)
#   - `control:` status: <any new value> -> status post · logs: [id] -> log tail · stop: [id] -> stop it
#   - ONE GPU budget for both projects (paa_policy.py, rules = LocalAI's queue.yaml `limits:`): PAA launches only
#     into what LocalAI leaves free and pauses its own jobs when the total goes over (they resume automatically)
#   - posts launches, finishes, crash tails, eval results, budget changes and a 6-hourly heartbeat to the issue
#   - backs up artifacts + queue state to a private Hugging Face dataset, restores them when missing
#   - self-updates: merged changes to scripts/dgx on main are picked up automatically (syntax-checked first;
#     the watchdog rolls back to the last commit that completed a loop if new code crash-loops)
#
# Env (optional): PAA_HOME (~/paa)  PAA_CONTROL_SLUG  PAA_CODE_SLUG  PAA_QUEUE_REF (gpu-queue)  PAA_QUEUE_INTERVAL (180)
#   PAA_ISSUE (empty = don't post)  PAA_HEARTBEAT (21600)  PAA_MAX_GPU_JOBS (2, PAA's own extra cap)  PAA_HF_REPO
#   PAA_BACKUP_EVERY (1800)
set -uo pipefail
shopt -s nullglob   # empty jobs/ or artifacts/ must loop zero times, not over a literal "*"
ROOT="${PAA_HOME:-$HOME/paa}"
[ -f "$ROOT/secrets.env" ] && { set -a; . "$ROOT/secrets.env"; set +a; }
HERE="$(cd "$(dirname "$0")" && pwd)"
TOOLS="$(cd "$HERE/../.." && pwd)"
CSLUG="${PAA_CONTROL_SLUG:-ShreyashPoddar/PersonalAssistantAgent}"
CODE="${PAA_CODE_SLUG:-ShreyashPoddar/PersonalAssistantAgent}"
QREF="${PAA_QUEUE_REF:-gpu-queue}"
INTERVAL="${PAA_QUEUE_INTERVAL:-180}"
ISSUE="${PAA_ISSUE-}"
HEARTBEAT="${PAA_HEARTBEAT:-21600}"
MAXGPU="${PAA_MAX_GPU_JOBS:-4}"   # PAA's own cap (owner 2026-11-26: full limits); the shared budget (paa_policy.py) is applied on top
ART="$ROOT/artifacts"; mkdir -p "$ART" "$ROOT/jobs"
STATE="$ROOT/queue_state"; touch "$STATE"      # job ids already launched (or rejected)
POSTED="$ROOT/queue_posted"; touch "$POSTED"   # job ids whose finish was announced
PAUSED="$ROOT/paused"; touch "$PAUSED"         # job ids paused by the budget, resumed first (oldest first)
SEEN="$ROOT/control_seen.json"
MIRROR="$ROOT/PAA.git"
[ -x "$ROOT/venv/bin/python" ] && . "$ROOT/venv/bin/activate"
export HF_HOME="$ROOT/hf_cache"
: "${GITHUB_TOKEN:=}"
TOOLS_SHA=$(git -C "$TOOLS" rev-parse --short HEAD 2>/dev/null || echo "?")
MODE="?"; ALLOW=0

api() { curl -sS -m 30 -H "Authorization: Bearer $GITHUB_TOKEN" -H "Accept: application/vnd.github+json" "$@"; }

post() {  # $1 = markdown; no-op (stdout) without issue/token
  [ -n "$ISSUE" ] && [ -n "$GITHUB_TOKEN" ] || { echo "[local] $1"; return; }
  api -X POST "https://api.github.com/repos/$CSLUG/issues/$ISSUE/comments" \
      -d "$(python3 -c 'import json,sys; print(json.dumps({"body": sys.argv[1][:60000]}))' "$1")" >/dev/null || echo "post failed"
}

log_tail() {  # $1 = job id -> last 30 meaningful lines, token-like strings redacted
  grep -vE 'it/s\]|%\|' "$ROOT/jobs/$1/run.log" 2>/dev/null | tail -30 | sed -E 's/(hf_|ghp_|github_pat_)[A-Za-z0-9_]+/***/g'
}

running_ids() {
  local d
  for d in "$ROOT"/jobs/*/; do
    [ -f "$d/run.sh" ] && ! grep -qs '^exit=' "$d/run.log" && basename "$d"
  done
}

nap() {  # sleep INTERVAL, but wake as soon as one of our GPU jobs ends: its card then goes straight to the next PAA job
  # (or a reserve) instead of sitting idle for up to 3 min, which is how both PAA cards were lost to others on 2026-12-03
  local end=$(( $(date +%s) + INTERVAL )) id gpu_ids=""
  for id in $(running_ids); do
    grep -q 'CUDA_VISIBLE_DEVICES=[0-9]' "$ROOT/jobs/$id/run.sh" && gpu_ids="$gpu_ids $id"
  done
  while [ "$(date +%s)" -lt "$end" ]; do
    sleep "${PAA_NAP_STEP:-10}"
    for id in $gpu_ids; do grep -qs '^exit=' "$ROOT/jobs/$id/run.log" && return 0; done
  done
}

budget_line() {
  python3 -c 'import json,sys; s=json.load(open(sys.argv[1])); r=s.get("rule",{}); print("%s: cap %s cards for both projects, keep %s idle, min %s · both projects use %s (PAA %s) · idle %s · PAA may take %s more · rules from %s" % (s["mode"], r.get("cap"), r.get("keep_free"), r.get("floor"), s["ours"], s["paa"], s["idle"], s["allow"], s["rules_from"]))' \
    "$ROOT/sched.json" 2>/dev/null || echo "unknown"
}

status_snapshot() {
  local gpus run="" q id
  gpus=$(nvidia-smi --query-gpu=index,memory.used,utilization.gpu --format=csv,noheader 2>/dev/null \
         | awk -F', ' '{printf "gpu%s %s %s · ", $1, $2, $3}')
  for id in $(running_ids); do
    run="$run- \`$id\` $(grep -E '^(chunk|\{.loss|train |eval |holding|PAUSED)' "$ROOT/jobs/$id/run.log" 2>/dev/null | tail -1 | cut -c1-160)"$'\n'
  done
  q=$(cut -d$'\x1f' -f1 "$ROOT/queue.parsed" 2>/dev/null | grep -vxF -f "$STATE" | tr '\n' ' ')
  post "[PAA DGX] **status** (tools \`$TOOLS_SHA\`, $(date '+%F %H:%M'))"$'\n'"GPUs: $gpus"$'\n'"Budget: $(budget_line)"$'\n\n'"Running:"$'\n'"${run:-none}"$'\n'"Paused (resume first): $(tr '\n' ' ' < "$PAUSED")"$'\n'"Queued/waiting: ${q:-none}"$'\n'"Artifacts: $(ls "$ART" 2>/dev/null | tr '\n' ' ')"$'\n'"Last backup: $(grep -E 'backed up' "$ROOT/backup.log" 2>/dev/null | tail -1)"
}

stop_job() {
  # not `running_ids | grep -q`: grep -q exits at the match, running_ids then dies of SIGPIPE and pipefail made the
  # test fail -> "no running job" for a job that was running (2026-10-17/18, chain-270m-v3/-v4 holds never stopped)
  if [ -f "$ROOT/jobs/$1/run.sh" ] && ! grep -qs '^exit=' "$ROOT/jobs/$1/run.log"; then
    tmux kill-session -t "paa-$1" 2>/dev/null
    echo "exit=stopped" >> "$ROOT/jobs/$1/run.log"
    post "[PAA DGX] stopped \`$1\` (control.stop)."
  elif [ ! -f "$ROOT/jobs/$1/run.sh" ] && ! grep -qxF "$1" "$STATE" &&
       [ "$(cut -d$'\x1f' -f1 "$ROOT/queue.parsed" 2>/dev/null | grep -cxF "$1")" -gt 0 ]; then   # -c, not -q: see above
    # Still queued: never launch it (before, the stop was "seen" here and the job launched later anyway —
    # chain-270m-v5 held a card all night on 2026-10-18)
    echo "$1" >> "$STATE"; touch "$ROOT/state_dirty"
    post "[PAA DGX] cancelled queued \`$1\` (control.stop) — it won't launch."
  else post "[PAA DGX] control.stop: no running job \`$1\`."; fi
}

purge_job() {  # control.purge (owner): delete a FINISHED side job's files from this box. mslesseg jobs only:
  # PAA artifacts are never deleted by this. Its results/checkpoints were uploaded to HF by the job itself first.
  local id=$1 out d others=0 size
  if [ "$(job_step "$id")" != mslesseg ]; then post "[PAA DGX] control.purge: \`$id\` is not a finished mslesseg job; nothing deleted."; return; fi
  if ! grep -qs '^exit=' "$ROOT/jobs/$id/run.log"; then post "[PAA DGX] control.purge: \`$id\` is still running; nothing deleted."; return; fi
  out=$(cut -d$'\x1f' -f3 "$ROOT/jobs/$id/job.line")
  case "$out" in mslesseg*) : ;; *) post "[PAA DGX] control.purge: \`$id\` out \`$out\` is not a mslesseg dir; nothing deleted."; return ;; esac
  size=$(du -sch "$ART/$out" "$ROOT/jobs/$id" 2>/dev/null | tail -1 | cut -f1)
  rm -rf "${ART:?}/$out" "${ROOT:?}/jobs/$id"
  for d in "$ROOT"/jobs/*/; do [ "$(job_step "$(basename "$d")")" = mslesseg ] && others=1; done
  [ "$others" = 0 ] && { size="$size + venv $(du -sh "$ROOT/venv-mslesseg" 2>/dev/null | cut -f1)"; rm -rf "${ROOT:?}/venv-mslesseg"; }
  post "[PAA DGX] purged \`$id\` (control.purge): deleted artifacts/$out, jobs/$id$([ "$others" = 0 ] && echo ', venv-mslesseg') ($size)."
}

pause_job() {  # $1 = job id: SIGUSR1 to its python processes -> save a checkpoint, exit 75 (resumed later, nothing lost)
  local d="$ROOT/jobs/$1" real pid n=0
  if grep -q "holding the card for PAA" "$d/run.log" 2>/dev/null; then   # work done, only holds: free it right away
    tmux kill-session -t "paa-$1" 2>/dev/null
    printf 'released the card (shared GPU budget); all work for this job is done\nexit=0\n' >> "$d/run.log"
    return                                 # announced as "finished exit=0 ... released the card"
  fi
  # already asked: wait, but ask again if it hasn't exited in 10 min (the paa_policy counts it as using its card again)
  [ -f "$d/.preempting" ] && [ -z "$(find "$d/.preempting" -mmin +10 2>/dev/null)" ] && return
  real=$(readlink -f "$d")                 # /proc/<pid>/cwd is the resolved path: compare with the resolved job dir
  for pid in $(pgrep -u "$(id -u)" -f python); do
    case "$(readlink /proc/$pid/cwd 2>/dev/null)" in "$real"/*|"$real"|"$d"/*|"$d") kill -USR1 "$pid" 2>/dev/null && n=$((n + 1)) ;; esac
  done
  touch "$d/.preempting"
  post "[PAA DGX] giving a card back: pausing \`$1\` ($MODE budget for both projects; it saves and resumes automatically)."
}

sync_mirror() {
  [ -d "$MIRROR" ] || git init -q --bare "$MIRROR"
  [ -n "$GITHUB_TOKEN" ] || return 1
  # time limit: on 2026-10-13 a network drop left this fetch hanging for 3 days with the poller frozen behind it
  timeout 300 git --git-dir="$MIRROR" -c credential.helper= fetch -q \
      "https://x-access-token:${GITHUB_TOKEN}@github.com/$CODE.git" "+refs/heads/main:refs/heads/main" 2>/dev/null
}
on_main() { git --git-dir="$MIRROR" merge-base --is-ancestor "$1" refs/heads/main 2>/dev/null; }

tools_valid() {  # every DGX script parses (bash -n / py_compile); prints the first failure
  local f
  for f in "$HERE"/*.sh; do bash -n "$f" 2>/dev/null || { echo "bash -n $(basename "$f")"; return 1; }; done
  for f in "$HERE"/*.py; do python3 -m py_compile "$f" 2>/dev/null || { echo "py_compile $(basename "$f")"; return 1; }; done
}

self_update() {  # fast-forward the tools checkout to merged main when scripts/dgx changed, then restart into it
  local new old why
  new=$(git --git-dir="$MIRROR" rev-parse refs/heads/main 2>/dev/null) || return 0
  old=$(git -C "$TOOLS" rev-parse HEAD 2>/dev/null) || return 0
  [ "$new" = "$old" ] && return 0
  git --git-dir="$MIRROR" diff --quiet "$old" "$new" -- scripts/dgx 2>/dev/null && return 0   # tools unchanged
  grep -qxF "$new" "$ROOT/tools.bad" 2>/dev/null && return 0                                  # known bad
  if timeout 120 git -C "$TOOLS" fetch -q "$MIRROR" main 2>/dev/null && git -C "$TOOLS" merge -q --ff-only FETCH_HEAD 2>/dev/null; then
    if ! why=$(tools_valid); then   # never restart into code that doesn't parse: roll back, remember the bad commit
      git -C "$TOOLS" reset -q --hard "$old"; echo "$new" >> "$ROOT/tools.bad"
      post "[PAA DGX] ⚠ tools \`${new:0:7}\` failed the syntax check ($why); stayed on \`${old:0:7}\`. Push a fix; it is picked up automatically."
      return 0
    fi
    post "[PAA DGX] tools updated \`${old:0:7}\` -> \`${new:0:7}\`; restarting the poller."
    exec bash "$HERE/poll.sh"
  fi
  echo "$new" >> "$ROOT/tools.bad"
  post "[PAA DGX] ⚠ tools update to \`${new:0:7}\` failed (checkout can't fast-forward); still on \`${old:0:7}\`."
}

job_step() { cut -d$'\x1f' -f1 "$ROOT/jobs/$1/job.line" 2>/dev/null; }

hold_pause() {  # control.hold (owner): pause every running PAA job losslessly; only mslesseg jobs keep running
  local id
  for id in $(running_ids); do
    case "$(job_step "$id")" in mslesseg|reserve) continue ;; esac   # reserves keep holding PAA's cards for it
    pause_job "$id"
  done
  [ -f "$ROOT/hold.on" ] || { touch "$ROOT/hold.on"; post "[PAA DGX] **hold** on (control.hold): PAA jobs pause with a checkpoint and wait; only \`mslesseg\` jobs launch. Lift with \`python tools/gpu.py unhold\`."; }
}

gpu_wanting() {  # PAA GPU jobs ready to start now: paused ones + queued GPU jobs whose input is done
  # $1 (optional): skip queued jobs asking for more cards than this (they can't start yet)
  local n id step ref out after gpus resume args cap=${1:-99}
  if [ "$HOLD" = 1 ]; then n=0; else n=$(grep -c . "$PAUSED" 2>/dev/null || true); n=${n:-0}; fi
  while IFS=$'\x1f' read -r id step ref out after gpus resume args; do
    [ -n "$id" ] || continue
    [ "$HOLD" = 1 ] && [ "$step" != mslesseg ] && continue
    grep -qxF "$id" "$STATE" && continue
    [ "$step" = export ] || [ "$gpus" = 0 ] && continue
    [ -z "$after" ] || [ -f "$ART/$after/.done" ] || continue
    [ "$step" = gen_data ] && [ "${gpus:-1}" -gt "$cap" ] && [ "$cap" -ge 1 ] && gpus=$cap   # starts on fewer cards
    [ "${gpus:-1}" -gt "$cap" ] && continue
    n=$((n + ${gpus:-1}))
  done < "$ROOT/queue.parsed"
  echo "$n"
}

budget() {  # shared GPU budget for both projects -> MODE, ALLOW; pauses PAA jobs when the total is over
  local pol last
  pol=$(PAA_WANTING=$(gpu_wanting) timeout 60 python "$HERE/paa_policy.py" "$ROOT" 2>"$ROOT/sched.err") || pol="MODE error"$'\n'"ALLOW 0"
  MODE=$(printf '%s\n' "$pol" | sed -n 's/^MODE //p'); ALLOW=$(printf '%s\n' "$pol" | sed -n 's/^ALLOW //p'); ALLOW=${ALLOW:-0}
  PAA_CARDS=$(printf '%s\n' "$pol" | sed -n 's/^PAA //p'); PAA_CARDS=${PAA_CARDS:-0}
  for j in $(printf '%s\n' "$pol" | sed -n 's/^PREEMPT //p'); do pause_job "$j"; ALLOW=0; done
  last=$(cat "$ROOT/last_mode" 2>/dev/null)
  if [ "${MODE%% *}" != "${last%% *}" ]; then   # day <-> night (or an error): say so once
    echo "$MODE" > "$ROOT/last_mode"
    post "[PAA DGX] GPU budget now **${MODE%% *}** — $(budget_line)"
  fi
}

launch_one() {  # $@ = id step ref out after gpus resume args -> launch.sh rc; records the job line for resuming
  local id=$1 step=$2 ref=$3 out=$4 after=$5 gpus=$6 resume=$7 args=$8 largs extra
  largs=(--id "$id" --step "$step" --ref "$ref" --out "$out")
  [ -n "$after" ] && largs+=(--after "$after")
  [ -n "$gpus" ] && largs+=(--gpus "$gpus")
  [ "$resume" = 1 ] && largs+=(--resume)
  read -ra extra <<< "$args"
  # the budget (paa_policy.py) already decided how many cards we may take; launch.sh only picks an idle one
  OUT_TXT=$(PAA_LEAVE_FREE=0 timeout 300 bash "$HERE/launch.sh" "${largs[@]}" -- "${extra[@]}" 2>&1); local rc=$?
  [ "$rc" = 0 ] && printf '%s\x1f%s\x1f%s\x1f%s\x1f%s\x1f%s\x1f%s\n' "$step" "$ref" "$out" "$after" "$gpus" "1" "$args" > "$ROOT/jobs/$id/job.line"
  return $rc
}

keep_reserve() {  # owner 2026-11-28: always hold PAA's 2 cards; a reserve job only holds one (train/reserve.py)
  local want=${PAA_KEEP_CARDS:-2} have id
  have=$((PAA_CARDS + LAUNCHED_GPU))
  # real PAA work that can start (fits in the budget + the reserves' own cards): every reserve gives its card to it
  # (a 2-card job would wait forever behind one). A 2-card job when only 1 more is allowed can't start: keep holding
  # (2026-12-05: data-v28 --gpus 2 with ALLOW 1 left PAA on 1 card and no reserve).
  local fit=$((ALLOW + $(running_ids | grep -c '^reserve-')))
  if [ "$(gpu_wanting "$fit")" -gt 0 ]; then
    for id in $(running_ids | grep '^reserve-'); do pause_job "$id"; done
    return
  fi
  while [ "$have" -lt "$want" ] && [ "$ALLOW" -gt 0 ]; do
    id="reserve-$(date +%m%d%H%M%S)"
    launch_one "$id" reserve "$(git -C "$TOOLS" rev-parse HEAD)" reserve "" 1 "" "" || break
    echo "$id" >> "$STATE"; touch "$ROOT/state_dirty"
    have=$((have + 1)); ALLOW=$((ALLOW - 1))
    post "[PAA DGX] holding a card for PAA: \`$id\` — $(printf '%s' "$OUT_TXT" | grep -m1 '^gpu') (keeps our $want; freed when PAA's next job needs it)."
    sleep 5
  done
}

resume_paused() {  # relaunch budget-paused jobs first, oldest first, while the budget allows
  local id base n new step ref out after gpus resume args
  [ "$HOLD" = 1 ] && return   # held: paused PAA jobs wait until the hold is lifted
  while [ "$ALLOW" -gt 0 ] && [ -s "$PAUSED" ]; do
    id=$(head -1 "$PAUSED")
    [ -f "$ROOT/jobs/$id/job.line" ] || { sed -i '1d' "$PAUSED"; continue; }
    IFS=$'\x1f' read -r step ref out after gpus resume args < "$ROOT/jobs/$id/job.line"
    base=${id%-r[0-9]*}; n=1; while [ -e "$ROOT/jobs/$base-r$n" ]; do n=$((n + 1)); done; new="$base-r$n"
    if launch_one "$new" "$step" "$ref" "$out" "$after" "$gpus" 1 "$args"; then
      sed -i '1d' "$PAUSED"; echo "$new" >> "$STATE"; touch "$ROOT/state_dirty"; ALLOW=$((ALLOW - 1))
      post "[PAA DGX] resumed paused \`$id\` as \`$new\` — $(printf '%s' "$OUT_TXT" | grep -m1 '^gpu') ($MODE)."
      sleep 5
    else
      break   # no card right now; try again next cycle
    fi
  done
}

BKPID="$ROOT/backup.pid"; BKEVERY="${PAA_BACKUP_EVERY:-1800}"
backup_busy() { [ -f "$BKPID" ] && kill -0 "$(cat "$BKPID")" 2>/dev/null; }
bg_backup() { ( timeout 3600 python "$HERE/hf_backup.py" "$@" >> "$ROOT/backup.log" 2>&1 ) & echo $! > "$BKPID"; }

backups() {  # one upload at a time: finished outputs first, then state, then small files of long-running jobs
  backup_busy && return
  local d n now; now=$(date +%s)
  for d in "$ART"/*/; do
    n=$(basename "$d")
    [ -f "$d/.no_backup" ] && continue   # the job uploads what matters itself (e.g. mslesseg --rerun-test: GBs of his data)
    [ -f "$d/.done" ] && [ ! -f "$d/.backed_up" ] && { bg_backup done "$ART" "$n"; return; }
  done
  if [ -f "$ROOT/state_dirty" ]; then rm -f "$ROOT/state_dirty"; bg_backup state "$ROOT"; return; fi
  for d in "$ART"/*/; do
    [ -f "$d/.done" ] || [ -f "$d/.no_backup" ] && continue
    [ $(( now - $(cat "$d/.backup_at" 2>/dev/null || stat -c %Y "$d" 2>/dev/null || echo "$now") )) -ge "$BKEVERY" ] || continue
    date +%s > "$d/.backup_at"; bg_backup partial "$ART" "$(basename "$d")"; return
  done
}

token_days() {
  local e
  e=$(api -I "https://api.github.com/repos/$CSLUG" 2>/dev/null | tr -d '\r' | sed -n 's/^github-authentication-token-expiration: //Ip' | head -1)
  [ -n "$e" ] && echo $(( ( $(date -d "$e" +%s) - $(date +%s) ) / 86400 ))
}
check_token() {
  local today days; today=$(date +%F)
  [ "$(cat "$ROOT/token_checked" 2>/dev/null)" = "$today" ] && return
  echo "$today" > "$ROOT/token_checked"
  days=$(token_days)
  [ -n "$days" ] && [ "$days" -le 14 ] && post "[PAA DGX] ⚠ **GitHub token expires in $days days.** Replacing it needs a campus visit (~/paa/secrets.env)."
}

echo "paa poller up: tools $TOOLS_SHA, $CSLUG@$QREF every ${INTERVAL}s, code $CODE, issue=${ISSUE:-none}"
# announce a start at most every 6 h (a crash loop restarted by cron must not flood the issue)
if [ $(( $(date +%s) - $(cat "$ROOT/last_start_post" 2>/dev/null || echo 0) )) -ge 21600 ]; then
  date +%s > "$ROOT/last_start_post"
  post "[PAA DGX] poller started (tools \`$TOOLS_SHA\`, polling \`$QREF/queue.yaml\` every ${INTERVAL}s)."
fi
last_hb=$(date +%s)
HOLD=0

while true; do
  date +%s > "$ROOT/poller.alive"   # the watchdog restarts a poller that stops looping (hung) for 30 min
  q=$([ -n "$GITHUB_TOKEN" ] && api -H "Accept: application/vnd.github.raw" "https://api.github.com/repos/$CSLUG/contents/queue.yaml?ref=$QREF")
  if [ -n "$q" ] && printf '%s' "$q" | grep -q '^jobs:'; then
    printf '%s' "$q" > "$ROOT/queue.current.yaml"
    python "$HERE/parse_queue.py" "$ROOT/queue.current.yaml" "$SEEN" "$ROOT/queue.parsed" > "$ROOT/queue.actions" 2> "$ROOT/queue.parse_errors" || true
    HOLD=0; grep -q '^HOLD' "$ROOT/queue.actions" && HOLD=1
    if [ "$HOLD" = 1 ]; then hold_pause
    elif [ -f "$ROOT/hold.on" ]; then rm -f "$ROOT/hold.on"; post "[PAA DGX] hold lifted: paused PAA jobs resume as the budget allows."; fi
    while IFS=$'\t' read -r act arg; do
      case "$act" in
        STATUS) budget; status_snapshot ;;
        LOGS)   if [ -f "$ROOT/jobs/$arg/run.log" ]; then post "[PAA DGX] log tail \`$arg\`:"$'\n```\n'"$(log_tail "$arg")"$'\n```'
                else post "[PAA DGX] control.logs: no job \`$arg\`."; fi ;;
        STOP)   stop_job "$arg" ;;
        PURGE)  purge_job "$arg" ;;
        BAD)    grep -qxF "bad:$arg" "$STATE" || { echo "bad:$arg" >> "$STATE"; post "[PAA DGX] ignored a queue entry: $arg"; } ;;
      esac
    done < "$ROOT/queue.actions"

    sync_mirror || echo "$(date +%T) mirror sync failed"
    self_update
    budget
    resume_paused
    LAUNCHED_GPU=0
    gpu_jobs=$(running_ids | while read -r i; do grep -q 'CUDA_VISIBLE_DEVICES=[0-9]' "$ROOT/jobs/$i/run.sh" && echo "$i"; done | grep -c . || true)
    while IFS=$'\x1f' read -r id step ref out after gpus resume args; do
      [ -n "$id" ] || continue
      [ "$HOLD" = 1 ] && [ "$step" != mslesseg ] && continue   # held: only the side job launches
      grep -qxF "$id" "$STATE" && continue
      if ! on_main "$ref"; then
        echo "$id" >> "$STATE"; touch "$ROOT/state_dirty"
        post "[PAA DGX] rejected \`$id\`: ref \`$ref\` is not a commit on main of $CODE. Re-queue with a new id and a main SHA."
        continue
      fi
      # inputs missing here but backed up (box wiped, or produced elsewhere)? fetch them first
      # only when the folder is absent here: restoring over a job that is still writing it would roll its output back
      if [ -n "$after" ] && [ ! -d "$ART/$after" ]; then
        timeout 900 python "$HERE/hf_backup.py" restore "$ART" "$after" >> "$ROOT/backup.log" 2>&1 \
          && [ -f "$ART/$after/.done" ] && post "[PAA DGX] restored \`$after\` from Hugging Face for \`$id\`."
      fi
      if [ "$resume" = 1 ] && [ ! -d "$ART/$out" ]; then
        timeout 900 python "$HERE/hf_backup.py" restore "$ART" "$out" >> "$ROOT/backup.log" 2>&1 || true
      fi
      want=$gpus; [ -z "$want" ] && { [ "$step" = export ] && want=0 || want=1; }
      if [ "$want" -gt 0 ]; then
        [ "$gpu_jobs" -ge "$MAXGPU" ] && continue          # PAA's own cap
        # gen_data splits into chunks: start it on the cards allowed now instead of waiting for 2
        # (2026-12-05/06: data-v28 and data-v30 --gpus 2 sat queued for hours with 1 card allowed)
        if [ "$step" = gen_data ] && [ "$want" -gt "$ALLOW" ] && [ "$ALLOW" -ge 1 ]; then want=$ALLOW; gpus=$ALLOW; fi
        [ "$want" -gt "$ALLOW" ] && continue               # the shared budget says wait
      fi
      launch_one "$id" "$step" "$ref" "$out" "$after" "$gpus" "$resume" "$args"; rc=$?
      case "$rc" in
        0) echo "$id" >> "$STATE"; touch "$ROOT/state_dirty"
           [ "$want" -gt 0 ] && { gpu_jobs=$((gpu_jobs + want)); ALLOW=$((ALLOW - want)); LAUNCHED_GPU=$((LAUNCHED_GPU + want)); }
           post "[PAA DGX] launched \`$id\` ($step${args:+ $args}) — $(printf '%s' "$OUT_TXT" | grep -m1 '^gpu') (${MODE%% (*})."
           sleep 5 ;;
        3|4) : ;;   # waiting for its input / for a free card: retry next cycle
        *) echo "$id" >> "$STATE"; touch "$ROOT/state_dirty"
           post "[PAA DGX] could not launch \`$id\`:"$'\n```\n'"$OUT_TXT"$'\n```' ;;
      esac
    done < "$ROOT/queue.parsed"
    keep_reserve   # held too: reserves keep PAA's 2 cards until the mslesseg job wants them (gpu_wanting is hold-aware)
  else
    echo "$(date +%T) queue fetch failed (token/branch?)"
  fi

  # finished jobs: announce once (crash -> log tail; eval/export -> result line; 75 -> paused by the budget)
  for d in "$ROOT"/jobs/*/; do
    id=$(basename "$d")
    grep -qs '^exit=' "$d/run.log" || continue
    grep -qxF "$id" "$POSTED" && continue
    code=$(sed -n 's/^exit=//p' "$d/run.log" | tail -1)
    msg="[PAA DGX] \`$id\` finished exit=$code."
    case "$code" in
      0) res=$(grep -E '^(stats|summary|eval|bundle|released) ' "$d/run.log" | tail -1 | cut -c1-3000)
         [ -n "$res" ] && msg="$msg"$'\n```\n'"$res"$'\n```' ;;
      75) grep -qxF "$id" "$PAUSED" || echo "$id" >> "$PAUSED"
          msg="[PAA DGX] \`$id\` paused for the shared GPU budget ($(grep -oE 'PAUSED .*' "$d/run.log" | tail -1)); it resumes automatically when a card is allowed." ;;
      stopped) ;;
      *) msg="$msg **Crashed**, last log lines:"$'\n```\n'"$(log_tail "$id")"$'\n```' ;;
    esac
    post "$msg"; echo "$id" >> "$POSTED"; touch "$ROOT/state_dirty"
  done

  backups
  check_token
  if [ $(( $(date +%s) - last_hb )) -ge "$HEARTBEAT" ]; then budget; status_snapshot; last_hb=$(date +%s); fi
  git -C "$TOOLS" rev-parse HEAD > "$ROOT/tools.good" 2>/dev/null   # this commit completed a loop
  nap
done
