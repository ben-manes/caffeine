#!/usr/bin/env bash
#
# Run the snapshot audit battery across models and bank one report per (model, skill).
#
#   .github/scripts/run-audits.sh                  # everything not already done
#   .github/scripts/run-audits.sh --dry-run        # print the plan, run nothing
#   .github/scripts/run-audits.sh --smoke          # one cheap run per lane; no consolidation
#   .github/scripts/run-audits.sh --lanes opus     # one lane
#   .github/scripts/run-audits.sh --skills audit-jmm,audit-liveness
#   .github/scripts/run-audits.sh --skills audit-jit --no-consolidate  # serial lanes
#   .github/scripts/run-audits.sh --consolidate    # only the consolidation pass
#   .github/scripts/run-audits.sh --status         # what is banked and what is outstanding
#   .github/scripts/run-audits.sh --release opus/audit-jmm,shared/audit-consolidated
#
# Reports land in .local/audits/<model>/<skill>.md, per .claude/docs/audit-output.md. Only an
# explicit "Audit status: complete" banks a run. Existing unfinished or unclassified reports
# are held for reconciliation, preserving their findings and coverage limits. A held run stays
# held until --release records that it was reconciled; audit-output.md §Batch runner says when.
#
# Lanes. Claude lanes run SEQUENTIALLY against each other because a Mythos or Opus audit draws on
# the same quota pool as an interactive session, and a mid-run exhaustion breaks the audit rather
# than pausing it. The Codex lane draws on a separate pool, so it normally runs in parallel.
# Selecting audit-jit serializes all lanes in this invocation to isolate its measurements.
#
# Quota. Checked BEFORE each Claude run with `claude -p /usage`, which reports session and weekly
# percentages and the reset time. Above AUDIT_QUOTA_LIMIT_PCT the lane sleeps until the stated
# reset rather than starting an audit it cannot finish -- a mid-run exhaustion breaks the audit
# instead of pausing it. An attempt that hits the limit before doing any work is caught afterwards
# from the JSON envelope's `api_error_status` / `is_error` and retried after a wait rather than
# skipped: the order is value-descending, so a later cheap win is worth less. An attempt that had
# started work when it stopped is recorded incomplete and held, like any other partial run.
#
# Two failure modes, needing opposite handling.
#
# Claude, background subagents: `claude -p` terminates background tasks at a wait ceiling (600s by
# default) and still exits 0 with subtype "success", so a skill that fans out like
# audit-adversarial can lose its active reviewers mid-flight and write no report, at full
# cost (~$30 an attempt). CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS=0 waits indefinitely instead. Do
# not remove it. This failure is deterministic, so retrying only re-buys it: Claude lanes get one
# attempt.
#
# A terminal screening error records a blocked run before any success or retry decision. The
# runner preserves the report, logs, and session id and never redispatches that blocked run.
# The lane continues with the remaining independent audits and reports the failure at the end.
#
# Streaming. Claude lanes use `--output-format stream-json --verbose`, which emits one JSON event
# per line as work happens instead of buffering everything to the end. The raw stream is what
# lands in the log; a compact human-readable view is echoed to the terminal alongside it.
# Codex also emits structured JSON events. Set AUDIT_QUIET=1 to keep only the log.
#
# A long silent `claude -p` is usually throttle backoff, not a hang. Do not kill it.

set -uo pipefail

cd "$(git rev-parse --show-toplevel)" || exit 1

# --------------------------------------------------------------------------------------------
# Configuration

# Keep audit-jit opt-in. It needs a quiet host and would serialize the whole battery.
# Priority order, for when quota runs out mid-battery: what do you most want banked?
SKILLS_DEFAULT=(
  # Expensive; see the note above.
  audit-adversarial
  audit-regret

  # Highest surviving yield per unit cost.
  audit-jcache-conformance     # most surviving rows of any area, plus one of the three held highs
  audit-feature-interaction    # found remap:3114, the refresh family that landed five commits
  audit-liveness               # found the Pacer silent hang: default executor, nine months latent
  audit-sibling-divergence     # two highs across sweeps; the one lens still productive on adapters
  audit-subsystem-safety       # single-model coverage so far, and its weak-key M3 is still open
  audit-third-party-contracts  # caught a real config regression; only lens over examples/simulator

  # Core correctness.
  audit-exception-safety
  audit-lifecycle              # the jcache close-path trio survived adjudication
  audit-state-machine
  audit-contract-drift
  audit-memory-retention
  audit-iteration
  audit-map-contract           # its equals-vs-identity row was a real one-expression fix
  audit-adversarial-input      # int-wrap accumulation was re-raised and held

  # Formal lenses: cheap to run, several passes without a core defect.
  audit-jmm
  audit-linearizability
  audit-arithmetic
  audit-correctness-proof
  audit-serialization
  audit-reentrancy             # closed nine-for-nine declined, and the remedy is not wanted

  # Cheap, real but lower severity.
  audit-performance            # three validated wins last run
  audit-adaptivity             # climber yielded one row last sweep; last two runs found no defects
  audit-build-ci               # ties jcache on row count, but they are CI rows, not library defects
  audit-redundancy
  audit-coverage-gaps
  audit-test-efficacy          # blind tests across the whole suite; batched, and costly
)

# lane := <report-dir>|<engine>|<model>|<effort>
# The CLI has no alias for Mythos, so its lane names a version. Update it when a new one ships.
LANES_DEFAULT=(
  "mythos|claude|claude-mythos-5-2|max"
  "opus|claude|opus|max"
  "gpt-astra|codex||ultra"
)

# The one skill used by --smoke: cheap, narrow, and it exercises the whole path (skill resolution,
# the auditor role, the report write, the SubagentStop gate).
SMOKE_SKILL="audit-build-ci"

OUT_ROOT=".local/audits"
LOG_ROOT="$OUT_ROOT/logs"
MANIFEST="$LOG_ROOT/manifest.tsv"
CHECKPOINTS="$PWD/.github/scripts/audit-checkpoints.py"

# No wall-clock ceiling by default. An audit legitimately runs for hours, and a timeout can only
# destroy work that has already been paid for -- the failure mode this script exists to avoid.
# Set AUDIT_RUN_TIMEOUT to a number of seconds only if you want one.
RUN_TIMEOUT="${AUDIT_RUN_TIMEOUT:-0}"
QUOTA_SLEEP="${AUDIT_QUOTA_SLEEP:-1800}"          # 30m between quota retries
QUOTA_LIMIT_PCT="${AUDIT_QUOTA_LIMIT_PCT:-90}"    # pause a Claude lane at or above this %
QUOTA_MAX_WAIT="${AUDIT_QUOTA_MAX_WAIT:-604800}"  # give up after a week of waiting
# Retry limits apply only to ordinary failures that wrote nothing and started no work.
# Screening stops and runs with partial work are never retried automatically.
QUIET="${AUDIT_QUIET:-0}"                         # 1 = log only, no live terminal view
RETRY_CLAUDE="${AUDIT_RETRY_CLAUDE:-1}"
RETRY_CODEX="${AUDIT_RETRY_CODEX:-1}"

# Never kill a background subagent for taking too long; see the header note.
export CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS="${CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS:-0}"

# An audit runs in a subagent, whose prompt cache lasts five minutes by default. A build, a
# witness or a wait for a child outlasts that, and the next request then rewrites the whole
# context as a cache write.
export CLAUDE_CODE_SUBAGENT_PROMPT_CACHE_TTL="${CLAUDE_CODE_SUBAGENT_PROMPT_CACHE_TTL:-1h}"

# Use the whole context window. A 1M model otherwise compacts near 400K tokens, unless the user
# saved a size for that exact version.
export CLAUDE_CODE_AUTO_COMPACT_WINDOW="${CLAUDE_CODE_AUTO_COMPACT_WINDOW:-1000000}"

DRY_RUN=0; SMOKE=0; CONSOLIDATE_ONLY=0; NO_CONSOLIDATE=0; STATUS_ONLY=0; RELEASE=""
LANES=("${LANES_DEFAULT[@]}"); SKILLS=("${SKILLS_DEFAULT[@]}")

# --------------------------------------------------------------------------------------------
# Arguments

die() { printf '%s\n' "$*" >&2; exit 1; }

while [ $# -gt 0 ]; do
  case "$1" in
    --dry-run)        DRY_RUN=1 ;;
    --smoke)          SMOKE=1 ;;
    --consolidate)    CONSOLIDATE_ONLY=1 ;;
    --status)         STATUS_ONLY=1 ;;
    --no-consolidate) NO_CONSOLIDATE=1 ;;
    --lanes)
      [ $# -ge 2 ] || die "--lanes needs a value"
      arg=$2; shift
      IFS=',' read -ra want <<< "$arg"
      sel=()
      for w in "${want[@]}"; do
        for l in "${LANES_DEFAULT[@]}"; do [ "${l%%|*}" = "$w" ] && sel+=("$l"); done
      done
      [ ${#sel[@]} -gt 0 ] || die "no lane matched: $arg (have: ${LANES_DEFAULT[*]%%|*})"
      LANES=("${sel[@]}") ;;
    --skills)
      [ $# -ge 2 ] || die "--skills needs a value"
      arg=$2; shift
      IFS=',' read -ra SKILLS <<< "$arg" ;;
    --release)
      [ $# -ge 2 ] && [ -n "$2" ] || die "--release needs lane/skill[,lane/skill...]"
      RELEASE=$2; shift ;;
    -h|--help) sed -n '2,/^$/p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "unknown argument: $1" ;;
  esac
  shift
done

# A smoke run answers whether the wiring works. Consolidating behind it triages the whole
# banked tree, which is minutes of work and real money nobody asked for; run --consolidate
# separately when that is what you want.
[ "$SMOKE" = 1 ] && { SKILLS=("$SMOKE_SKILL"); NO_CONSOLIDATE=1; }

for s in "${SKILLS[@]}"; do
  [ -f ".claude/skills/$s/SKILL.md" ] || die "no such skill: .claude/skills/$s/SKILL.md"
done

command -v jq     >/dev/null || die "jq not on PATH"
command -v python3 >/dev/null || die "python3 not on PATH"
[ -f "$CHECKPOINTS" ] || die "missing $CHECKPOINTS"
if [ "$STATUS_ONLY" = 0 ] && [ "$DRY_RUN" = 0 ] && [ -z "$RELEASE" ]; then
  for spec in "${LANES[@]}"; do
    IFS='|' read -r lane engine model effort <<< "$spec"
    command -v "$engine" >/dev/null || die "$engine CLI not on PATH"
  done
  [ "$NO_CONSOLIDATE" = 1 ] || command -v claude >/dev/null || die "claude CLI not on PATH"
fi
# shellcheck disable=SC2016  # the literal $skill is the codex invocation syntax
[ -L .agents/skills ] || printf 'warning: .agents/skills symlink missing; codex may not resolve $skill names\n' >&2

mkdir -p "$LOG_ROOT"
[ -f "$MANIFEST" ] || printf 'started\tfinished\tlane\tskill\tstatus\tsecs\tattempts\treport_bytes\tsession\tresume\n' > "$MANIFEST"

ts()  { date +%Y-%m-%dT%H:%M:%S; }
log() { printf '[%s] %s\n' "$(ts)" "$*"; }

# --------------------------------------------------------------------------------------------
# Running one audit

report_path() { printf '%s/%s/%s.md' "$OUT_ROOT" "$1" "$2"; }

# The CLI prefixes its JSON result with plain-text warnings on some paths, so jq over the whole
# file fails and every field silently reads empty. Take the last line that is a JSON object.
json_of() { grep -a '^{' "$1" 2>/dev/null | tail -1; }

# Ask one field of that object.
field_of() { json_of "$1" | jq -r "$2" 2>/dev/null; }

# Capture the root session, including older text logs kept for reconciliation.
session_of() {
  local id
  id=$(jq -Rr 'fromjson? | select(type == "object") |
    if .type == "thread.started" then .thread_id // empty
    else .session_id // empty end' "$1" 2>/dev/null | head -1)
  [ -n "$id" ] && { printf '%s' "$id"; return; }
  grep -aoE '^session id: [0-9a-f-]{36}' "$1" 2>/dev/null | head -1 | awk '{print $3}'
}

# How to reopen that session, per engine.
resume_cmd() {
  case "$1" in
    codex) printf 'codex resume %s' "$2" ;;
    *)     printf 'claude --resume %s' "$2" ;;
  esac
}

# Inspect diagnostic fields of error events, never assistant text or tool/source output.
refused_cyber() {
  jq -Rse 'def screened:
      if type == "object" then
        (.codex_error_info == "cyber_policy" or .code == "cyber_policy"
         or ((.message // "") | strings |
           startswith("This content was flagged for possible cybersecurity risk")))
      elif type == "string" then
        startswith("This content was flagged for possible cybersecurity risk")
      else false end;
    any(split("\n")[] | fromjson? | select(type == "object");
      if .type == "error" or .type == "turn.failed"
          or (.type == "result" and .is_error == true)
          or (.type == null and (.error != null or .is_error == true)) then
        ([., .error, .message, .result, (.errors // [])[]] | any(screened))
      else false end)' "$1" >/dev/null 2>&1 && return 0
  # A CLI may fail before JSON starts. Accept only its standalone error diagnostic here.
  local flagged='This content was flagged for possible cybersecurity risk'
  grep -qaE "^(ERROR|Error|error): $flagged([.[:space:]]|\$)" "$1" 2>/dev/null
}

# Did print mode kill background subagents at the wait ceiling? That exits 0 with subtype
# "success", so the ordinary error checks cannot see it.
killed_background() {
  local n; n=$(field_of "$1" '.subagent_stats.killed.system // 0')
  case "$n" in ''|*[!0-9]*) n=0 ;; esac
  [ "$n" -gt 0 ] && return 0
  grep -qa '^Background tasks still running after' "$1" 2>/dev/null
}

# Metadata belongs before the first section or code fence and within the first forty lines,
# indented or not. A legacy "Status:" or a quoted/example marker does not classify an audit.
report_status() {
  [ -f "$1" ] || { printf 'missing'; return; }
  awk '
    NR > 40 || /^[[:blank:]]*(## |```|~~~)/ { exit }
    /^[[:blank:]]*Audit status:/ { count++; value=$0 }
    END {
      sub(/^[[:blank:]]*/, "", value)
      if (count == 1 && value ~ /^Audit status: (in-progress|complete|incomplete|blocked)$/) {
        sub(/^Audit status: /, "", value); print value
      } else print "unclassified"
    }' "$1"
}

last_status() {
  awk -F'\t' -v lane="$1" -v skill="$2" '$3 == lane && $4 == skill { status=$5 }
    END { print status }' "$MANIFEST"
}

# Attribute each report and supplement to the longest matching skill name.
workstream_artifacts() {
  local f owner
  for f in "$OUT_ROOT/$1/$2"-*; do
    [ -e "$f" ] || continue
    owner=$(basename "$f" .md)
    while [ "$owner" != "$2" ] && [ ! -d ".claude/skills/$owner" ]; do
      owner=${owner%-*}
    done
    [ "$owner" != "$2" ] || printf '%s\n' "$f"
  done
}

# Unreconciled runner outcomes hold even if the report was prematurely marked complete. A
# released pair has no outcome on record, so its report and workstream files alone decide.
run_status() {
  local status recorded
  status=$(report_status "$(report_path "$1" "$2")")
  recorded=$(last_status "$1" "$2")
  [ "$recorded" = released ] && recorded=""
  if [ "$recorded" = blocked ] || [ "$status" = blocked ]; then
    printf 'blocked'
  elif [ "$status" = complete ] && [ -n "$recorded" ] &&
      [ "$recorded" != complete ] && [ "$recorded" != ok ]; then
    printf '%s' "$recorded"
  elif [ "$status" != missing ]; then
    printf '%s' "$status"
  else
    case "$recorded" in
      blocked|in-progress|incomplete|failed|quota-exhausted) printf '%s' "$recorded" ;;
      '')
        if [ -n "$(workstream_artifacts "$1" "$2")" ]; then printf 'unclassified'
        else printf 'missing'; fi ;;
      *) printf 'unclassified' ;;
    esac
  fi
}

# Completion is an explicit claim by the audit workflow, never a byte-count heuristic.
report_ok() {
  [ "$(run_status "$1" "$2")" = complete ]
}

# Change only this run's metadata and append the runner's observed outcome, preserving its body
# and file mode. The report must exist; a run that wrote none leaves only its manifest row.
record_report_exit() {
  python3 - "$1" "$2" "$3" <<'PY'
import os, pathlib, re, stat, sys, tempfile
path, status, reason = pathlib.Path(sys.argv[1]), sys.argv[2], sys.argv[3]
lines = path.read_text().splitlines(keepends=True)
header_end = next((i for i, line in enumerate(lines[:40])
                   if line.lstrip(" \t").startswith(("## ", "```", "~~~"))), min(40, len(lines)))
marker = re.compile(r"[ \t]*Audit status:")
body = [line for i, line in enumerate(lines) if not (i < header_end and marker.match(line))]
text = "Audit status: " + status + "\n" + "".join(body)
text += "\n\nRunner observation: " + reason + "\n"
mode = stat.S_IMODE(path.stat().st_mode)
fd, tmp = tempfile.mkstemp(prefix=path.name + ".", dir=path.parent)
with os.fdopen(fd, "w") as output:
    output.write(text)
os.chmod(tmp, mode)
os.replace(tmp, path)
PY
}

# Progress is derived from the filesystem rather than a variable, so it stays correct across the
# background codex lane and across a re-run that resumes a partly finished battery.
TOTAL_RUNS=0
banked_count() {
  local n=0 spec lane s
  for spec in "${LANES[@]}"; do
    lane=${spec%%|*}
    for s in "${SKILLS[@]}"; do report_ok "$lane" "$s" && n=$((n + 1)); done
  done
  printf '%s' "$n"
}

outstanding_list() {
  local spec lane s
  for spec in "${LANES[@]}"; do
    lane=${spec%%|*}
    for s in "${SKILLS[@]}"; do
      report_ok "$lane" "$s" || printf '  %-14s %s/%s\n' "$(run_status "$lane" "$s")" "$lane" "$s"
    done
  done
}

# "[banked/total]" for prefixing a progress line.
counter() { printf '[%s/%s]' "$(banked_count)" "$TOTAL_RUNS"; }

show_status() {
  local done_n; done_n=$(banked_count)
  printf 'banked %s/%s\n' "$done_n" "$TOTAL_RUNS"
  if [ "$done_n" -lt "$TOTAL_RUNS" ]; then
    printf 'outstanding:\n'; outstanding_list
  fi
  if [ -f "$MANIFEST" ]; then
    printf 'latest runner outcomes (report metadata above determines coverage):\n'
    awk -F'\t' -v details="$LOG_ROOT/outcomes.tsv" '
      BEGIN { while ((getline < details) > 0) stages[$1,$2,$3,$4,$5]=$6 }
      NR > 1 { rows[$3 "/" $4]=$0 }
      END { for (key in rows) { split(rows[key], row, "\t")
        detail=stages[row[1],row[3],row[4],row[5],row[9]]
        printf "  %s (%s, session %s)%s\n", key, row[5], row[9], (detail ? " " detail : "")
      }}' "$MANIFEST"
  fi
}

# Appends a released row for each lane/skill pair, or shared/audit-consolidated, once its held
# artifacts are reconciled. run_status then lets the report and workstream files alone decide.
release_runs() {
  local pair lane skill spec known
  local -a pairs
  IFS=',' read -ra pairs <<< "$1"
  for pair in "${pairs[@]}"; do
    [ "$pair" = shared/audit-consolidated ] && continue
    lane=${pair%%/*}; skill=${pair#*/}; known=0
    for spec in "${LANES_DEFAULT[@]}"; do [ "${spec%%|*}" = "$lane" ] && known=1; done
    if [ "$known" = 0 ] || [ "$skill" = "$pair" ] || [ ! -f ".claude/skills/$skill/SKILL.md" ]; then
      die "--release takes lane/skill or shared/audit-consolidated, not: $pair"
    fi
  done
  for pair in "${pairs[@]}"; do
    printf '%s\t%s\t%s\t%s\treleased\t0\t0\t0\t-\t\n' \
      "$(ts)" "$(ts)" "${pair%%/*}" "${pair#*/}" >> "$MANIFEST"
    log "released $pair"
  done
}

# Read the live quota for ONE model. Echoes
#   "<session-pct> <week-pct> <session-reset-epoch> <week-reset-epoch>"
# with zeros if the probe fails, which makes the caller fall through and simply attempt the run.
# Both resets are reported because they differ by days: sleeping to the session reset when the
# WEEK is what is exhausted would just wake, re-read the same number, and sleep again.
#
# Weekly limits are per model and reported as "Current week (Fable): 98% used". A bucket labelled
# with a model name gates ONLY that model -- Fable being exhausted must not stall the Opus lane.
# Mythos has no bucket of its own and draws on the one labelled Fable.
# A "Current week (all models):" or unlabelled "Current week:" bucket is a shared limit and gates
# every model. Only a bucket at or above the threshold can delay a run.
usage_probe() {
  local for_model=${1:-}
  local raw
  raw=$(timeout 900 claude -p "/usage" --model haiku --strict-mcp-config --output-format json 2>/dev/null \
          | jq -r '.result // empty' 2>/dev/null)
  [ -n "$raw" ] || { printf '0 0 0\n'; return; }
  printf '%s' "$raw" | MODEL="$for_model" LIMIT_PCT="$QUOTA_LIMIT_PCT" python3 -c '
import os, re, sys, time, datetime
t = sys.stdin.read()
sess = max([int(m) for m in re.findall(r"Current session:\s*(\d+)%", t)] or [0])

# Only a bucket that applies to this model counts. A shared bucket applies to all.
model = os.environ.get("MODEL", "").strip().lower()
models = [model, "fable"] if "mythos" in model else [model]
def applies(name):
    shared = not name or name.startswith("all")
    return shared or any(m and (m in name or name in m) for m in models)
limit = int(os.environ.get("LIMIT_PCT", "90"))

months = {n: i for i, n in enumerate(
    ["jan","feb","mar","apr","may","jun","jul","aug","sep","oct","nov","dec"], 1)}

def epoch_of(fragment):
    m = re.search(r"resets\s+(\w+)\s+(\d+)\s+at\s+(\d+)(?::(\d+))?\s*([ap]m)", fragment, re.I)
    if not m:
        return 0
    mon, day, hr, mi, ap = m.group(1), int(m.group(2)), int(m.group(3)), int(m.group(4) or 0), m.group(5).lower()
    mnum = months.get(mon[:3].lower())
    if not mnum:
        return 0
    if ap == "pm" and hr != 12: hr += 12
    if ap == "am" and hr == 12: hr = 0
    now = datetime.datetime.now()
    try:
        dt = datetime.datetime(now.year, mnum, day, hr, mi)
        if (dt - now).total_seconds() < -86400:
            dt = dt.replace(year=now.year + 1)
        return int(time.mktime(dt.timetuple()))
    except ValueError:
        return 0

def line_for(pat):
    for ln in t.split("\n"):
        if re.search(pat, ln):
            return ln
    return ""

sess_reset = epoch_of(line_for(r"Current session:"))
week = week_reset = 0
for ln in t.split("\n"):
    m = re.search(r"Current week\s*(\([^)]*\))?\s*:\s*(\d+)%", ln)
    if not m:
        continue
    if applies((m.group(1) or "").strip("() ").lower()):
        pct = int(m.group(2))
        week = max(week, pct)
        if pct >= limit:
            week_reset = max(week_reset, epoch_of(ln))

print(sess, week, sess_reset, week_reset)
' 2>/dev/null || printf '0 0 0\n'
}

# Block until this model's Claude quota is under the limit. Never called for the codex lane,
# which draws on a separate pool, and a no-op when the probe cannot read a percentage.
wait_for_quota() {
  # Preflight and retry sleeps share run_one's local waited counter.
  local lane=$1 model=${2:-} sess week sess_reset week_reset reset now sleep_for reason
  while :; do
    read -r sess week sess_reset week_reset <<< "$(usage_probe "$model")"
    [ "${sess:-0}" -lt "$QUOTA_LIMIT_PCT" ] && [ "${week:-0}" -lt "$QUOTA_LIMIT_PCT" ] && return 0
    # Sleep to the reset of whichever limit is actually binding.
    if [ "${week:-0}" -ge "$QUOTA_LIMIT_PCT" ]; then reset=${week_reset:-0}; else reset=${sess_reset:-0}; fi

    if [ "$waited" -ge "$QUOTA_MAX_WAIT" ]; then
      log "  quota  $lane: still at session ${sess}% / week ${week}% after $((waited / 3600))h; attempting anyway"
      return 1
    fi
    now=$(date +%s)
    if [ "${reset:-0}" -gt "$now" ]; then
      sleep_for=$(( reset - now + 60 ))
      reason="until reset"
    else
      sleep_for=$QUOTA_SLEEP
      reason="before polling again"
    fi
    if [ "$sleep_for" -gt "$((QUOTA_MAX_WAIT - waited))" ]; then
      sleep_for=$((QUOTA_MAX_WAIT - waited))
      reason="until the wait budget runs out"
    fi
    log "  quota  $lane: session ${sess}% / week ${week}%; sleeping ${sleep_for}s $reason"
    sleep "$sleep_for"; waited=$((waited + sleep_for))
  done
}

# Did this attempt hit a usage limit? Checks the JSON envelope first, then the raw text, so it
# still works when the CLI fails before emitting JSON.
hit_quota() {
  local out=$1 status err text diagnostic
  # "You've hit your session limit · resets 9pm (America/Los_Angeles)" is the CLI's current text
  local pattern='rate.?limit|usage limit|hit your session limit|quota|too many requests|429'
  pattern+='|resets? (at|in)|upgrade to increase|out of (credit|usage)'
  diagnostic=$(jq -Rsc '[split("\n")[] | fromjson? | select(type == "object") |
    select(.type == "error" or .type == "turn.failed") |
    {is_error: true, result: (.message // .error.message // ""),
     api_error_status: (.error.status // .status)}] | last // empty' "$out" 2>/dev/null)
  if [ -n "$diagnostic" ]; then
    status=$(printf '%s' "$diagnostic" | jq -r '.api_error_status // empty')
    case "$status" in 429|529) return 0 ;; esac
    text=$(printf '%s' "$diagnostic" | jq -r '.result')
    printf '%s' "$text" | grep -qiE "$pattern"
    return $?
  fi
  status=$(field_of "$out" '.api_error_status // empty')
  case "$status" in 429|529) return 0 ;; esac

  # Text matching is a fallback for failures that never produced a usable envelope. It must not
  # run on a well-formed non-error result: an audit report legitimately discusses rate limiting
  # and quotas, and mistaking that for exhaustion parks the lane for the whole QUOTA_MAX_WAIT.
  err=$(field_of "$out" 'if .is_error == true then "yes" else "no" end')
  case "$err" in
    no)  return 1 ;;                                    # valid JSON, ran cleanly: not a quota stop
    yes) text=$(field_of "$out" \
           '(.result // "") + " " + (.subtype // "") + " " + (.terminal_reason // "")') ;;
    *)   text=$(head -c 4000 "$out") ;;                 # no parsable JSON at all
  esac

  printf '%s' "$text" | grep -qiE "$pattern"
}

# One line per interesting stream event, so a long run is observable. Anything unrecognized is
# skipped rather than printed raw; the log keeps the full stream either way. A rate_limit_event
# is a periodic usage heartbeat, not a stop, so print its status and windows; hit_quota decides.
stream_view() {
  local tag=$1
  jq -r --unbuffered --arg t "$tag" \
    'def pct($w): ((.rate_limit_info.unifiedWindows[$w].utilization // 0) * 100 | round);
     if .type == "assistant" then
        ((.message.content // [])[]
         | if .type == "tool_use" then "  \($t) · \(.name)\(if .input.description then ": " + .input.description else "" end)"
           elif .type == "text" and (.text | length) > 0 then "  \($t) · \(.text | gsub("\n"; " ") | .[0:120])"
           else empty end)
      elif .type == "result" then "  \($t) · done (\(.subtype), $\(.total_cost_usd // 0 | .*100 | round / 100))"
      elif .type == "rate_limit_event" then
        "  \($t) · quota \(.rate_limit_info.status // "?") (\(pct("five_hour"))% 5h,"
        + " \(pct("seven_day_overage_included"))% 7d)"
      else empty end' 2>/dev/null || true
}

run_claude() {
  local lane=$1 skill=$2 model=$3 effort=$4 out=$5
  # A lane's report has to come from its own model. If that model is unavailable, overloaded or
  # flags a request, fail rather than continue on another as the caller's settings may allow.
  local own_model='{"fallbackModel": [], "switchModelsOnFlag": false}'
  # No audit calls an MCP server. Keep the caller's connectors out of an unattended session
  # that bypasses permission prompts.
  local -a cmd=(env CLAUDE_CODE_DISABLE_MODEL_ACCESS_FALLBACK=1 claude -p "/$skill"
                 --model "$model" --effort "$effort" --settings "$own_model"
                 --permission-mode bypassPermissions --strict-mcp-config
                 --output-format stream-json --verbose)
  # Keep past audit outcomes out of discovery. Consolidation uses the caller's settings.
  if [[ $skill == audit-* ]]; then
    cmd=(env CLAUDE_CODE_DISABLE_AUTO_MEMORY=1 "${cmd[@]}")
  fi
  [ "$RUN_TIMEOUT" -gt 0 ] && cmd=(timeout "$RUN_TIMEOUT" "${cmd[@]}")
  if [ "$QUIET" = 1 ]; then
    "${cmd[@]}" < /dev/null > "$out" 2>&1
  else
    # tee keeps the raw stream in the log; the view is cosmetic and must never decide the run.
    "${cmd[@]}" < /dev/null 2>&1 | tee "$out" | stream_view "$lane/$skill"
    return "${PIPESTATUS[0]}"
  fi
}

run_codex() {
  local lane=$1 skill=$2 model=$3 effort=$4 out=$5 destination workspace prompt
  # Core inheritance drops the exported path. Assign it to tool shells and to the parent
  # in case a shell allowlist filters it out. Keep the skill's argument list empty.
  destination=$(jq -n --arg path "$PWD/$AUDIT_REPORT_PATH" '$path') || return 1
  workspace=$(jq -n --arg path "$AUDIT_WORKSPACE" '$path') || return 1
  prompt="This is a maintenance review of our own open-source Java caching library.
Use $destination as the assigned synthesis report path.
Use $workspace as AUDIT_WORKSPACE. Follow .claude/docs/audit-output.md for checkpoints.
Keep the parent and all reviewers independent of personal memory and prior audit results.
\$$skill"
  local -a cmd=(codex exec "$prompt" --json --no-read-memories -c memories.generate_memories=false
                 --dangerously-bypass-approvals-and-sandbox
                 -c "shell_environment_policy.set.AUDIT_REPORT_PATH=$destination"
                 -c "shell_environment_policy.set.AUDIT_WORKSPACE=$workspace"
                 --effort "$effort")
  [ "$RUN_TIMEOUT" -gt 0 ] && cmd=(timeout "$RUN_TIMEOUT" "${cmd[@]}")
  "${cmd[@]}" < /dev/null > "$out" 2>&1
}

# Recoverable diagnostics do not override the final ordinary outcome. Screening is checked first.
engine_status() {
  jq -Rsr --arg engine "$1" '[split("\n")[] | fromjson? | select(type == "object") |
      select(if $engine == "codex" then .type == "turn.completed" or .type == "turn.failed"
        else .type == "result" end)] | last |
    if . == null then "unconfirmed"
    elif .type == "turn.completed" or (.type == "result" and .subtype == "success" and .is_error == false)
    then "complete" else "failed" end' "$2" 2>/dev/null || printf 'unconfirmed'
}

engine_completed() { [ "$(engine_status "$1" "$2")" = complete ]; }

# One (lane, skill). The subshell keeps exit/signal recovery local to this dispatch.
run_one() (
  local lane=$1 engine=$2 model=$3 effort=$4 skill=$5
  local out="$LOG_ROOT/$lane.$skill.log" attempt_out="" status report
  local retry_max; [ "$engine" = codex ] && retry_max=$RETRY_CODEX || retry_max=$RETRY_CLAUDE
  local started attempts=0 failures=0 waited=0 rc=- t0 t1 finalized=0
  local revision=unknown sid="-" parent=not-started

  report=$(report_path "$lane" "$skill")
  status=$(run_status "$lane" "$skill")
  # Record held legacy artifacts without changing their contents or claiming an execution.
  local recorded bytes=0
  recorded=$(last_status "$lane" "$skill")
  if [ "$status" != missing ] && { [ -z "$recorded" ] || [ "$recorded" = ok ]; }; then
    [ -f "$report" ] && bytes=$(wc -c < "$report" | tr -d ' ')
    printf '%s\t%s\t%s\t%s\t%s\t0\t0\t%s\t-\t\n' \
      "$(ts)" "$(ts)" "$lane" "$skill" "$status" "$bytes" >> "$MANIFEST"
  fi
  case "$status" in
    complete) log "$(counter) skip  $lane/$skill (complete)"; return 0 ;;
    missing) ;;
    *) log "$(counter) hold  $lane/$skill ($status; reconcile existing artifacts)"; return 1 ;;
  esac

  # The assigned lane destination is independent of the model's self-reported name. Only the
  # auditor creates the report there: audit-report-guard.sh takes any non-empty file at that path
  # as the written report, and the in-progress manifest row below already records the launch.
  export AUDIT_REPORT_PATH="$report"
  mkdir -p .local/experiments || return 1
  AUDIT_WORKSPACE=$(mktemp -d "$PWD/.local/experiments/$skill-$lane.XXXXXX") || return 1
  export AUDIT_WORKSPACE
  mkdir "$AUDIT_WORKSPACE/checkpoints" "$AUDIT_WORKSPACE/patches" || return 1
  started=$(ts); t0=$(date +%s)

  write_manifest() {
    local outcome=$1 bytes=0 resume=""
    [ -f "$AUDIT_REPORT_PATH" ] && bytes=$(wc -c < "$AUDIT_REPORT_PATH" | tr -d ' ')
    [ "$sid" != - ] && [ "$outcome" != blocked ] && resume=$(resume_cmd "$engine" "$sid")
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
      "$started" "$(ts)" "$lane" "$skill" "$outcome" "$(( $(date +%s) - t0 ))" \
      "$attempts" "$bytes" "${sid:--}" "$resume" >> "$MANIFEST"
  }

  finish_run() {
    local outcome=$1 reason=$2 report_state=incomplete evidence="no attempt log; model not launched"
    local original result details
    original=$(report_status "$report")
    if [ -n "$attempt_out" ]; then
      evidence="log: $attempt_out"
      sid=$(session_of "$attempt_out"); sid=${sid:--}
    fi
    if result=$(python3 "$CHECKPOINTS" "$AUDIT_WORKSPACE" "$report" "$revision" "$outcome" \
        "$parent" "$original" "$attempt_out" "$sid" < <(workstream_artifacts "$lane" "$skill")); then
      if [ "${result%% *}" != "$outcome" ]; then
        outcome=${result%% *}
        reason="required evidence blocked, incomplete or mismatched"
      fi
      details=${result#* }
    else
      [ "$outcome" = complete ] && outcome=incomplete
      details="parent=$parent report=$original checkpoint inventory failed"
      reason="$reason; reconcile assigned workspace"
    fi
    details="$details rc=$rc workspace=$AUDIT_WORKSPACE"
    [ "$outcome" = blocked ] && report_state=blocked
    if [ "$outcome" != complete ] && [ -f "$AUDIT_REPORT_PATH" ]; then
      record_report_exit "$AUDIT_REPORT_PATH" "$report_state" "$reason; $evidence"
    fi
    write_manifest "$outcome"
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$started" "$lane" "$skill" "$outcome" "$sid" \
      "$details" >> "$LOG_ROOT/outcomes.tsv"
    finalized=1
    log "$(counter) $outcome $lane/$skill ($reason) $details"
    if [ -n "$attempt_out" ] && [ ! -e "$AUDIT_REPORT_PATH" ]; then
      log "  missing report: $AUDIT_REPORT_PATH"
      # A recent file in another lane is only a candidate, never evidence of attribution.
      local stray
      while IFS= read -r stray; do
        log "  unverified candidate report: $stray (ownership and coverage not checked)"
      done < <(find "$OUT_ROOT" -mindepth 2 -maxdepth 2 -type f -name "$skill.md" \
        -newermt "$started" 2>/dev/null)
    fi
    case "$outcome" in
      complete) return 0 ;;
      blocked) return 3 ;;
      *) return 1 ;;
    esac
  }

  # shellcheck disable=SC2329  # Invoked by the EXIT trap.
  interrupted_run() {
    [ "$finalized" = 1 ] && return
    if [ -n "$attempt_out" ]; then
      parent=$(engine_status "$engine" "$attempt_out")
      if refused_cyber "$attempt_out"; then parent=blocked; fi
    fi
    if [ "$parent" = blocked ] ||
        [ "$(report_status "$AUDIT_REPORT_PATH")" = blocked ]; then
      finish_run blocked "terminal screening error; affected work stopped"
    else
      finish_run incomplete "runner interrupted; reconcile saved coverage before continuing"
    fi
  }
  trap interrupted_run EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
  write_manifest in-progress

  while :; do
    [ "$engine" = claude ] && wait_for_quota "$lane" "$model"
    # A quota wait can span several revisions.
    revision=$(git rev-parse HEAD) || { finish_run failed "cannot identify revision"; return 1; }
    attempts=$((attempts + 1))
    # Attempt files are never overwritten, including those from older runner invocations.
    local log_index=$attempts
    while [ -e "$out.attempt$log_index" ]; do log_index=$((log_index + 1)); done
    attempt_out="$out.attempt$log_index"
    rc=-
    log "$(counter) start $lane/$skill (attempt $attempts) workspace=$AUDIT_WORKSPACE"
    if [ "$engine" = claude ]; then
      run_claude "$lane" "$skill" "$model" "$effort" "$attempt_out"; rc=$?
    else
      run_codex "$lane" "$skill" "$model" "$effort" "$attempt_out"; rc=$?
    fi
    t1=$(date +%s)
    # Keep the conventional log path as a view of the latest immutable attempt.
    if [ -f "$out" ] && [ "$attempts" = 1 ]; then
      cp "$out" "$(mktemp "$out.previous.XXXXXX")"
    fi
    cp "$attempt_out" "$out"

    # A policy stop wins even over a prematurely complete report or a quota diagnostic.
    if refused_cyber "$attempt_out"; then parent=blocked
    else parent=$(engine_status "$engine" "$attempt_out"); fi
    if [ "$parent" = blocked ] || [ "$(report_status "$AUDIT_REPORT_PATH")" = blocked ]; then
      finish_run blocked "terminal screening stop; no automatic retry or redispatch"
      return $?
    fi
    if killed_background "$attempt_out"; then
      finish_run incomplete "background workstreams were terminated"
      return $?
    fi
    if [ "$rc" -eq 0 ] && [ "$(report_status "$AUDIT_REPORT_PATH")" = complete ] &&
        [ "$parent" = complete ]; then
      finish_run complete "workflow marked complete in $(( (t1 - t0) / 60 ))m"
      return $?
    fi

    # A report, a workstream file or model activity in the log is partial work to reconcile,
    # even after an ordinary failure.
    if [ -e "$AUDIT_REPORT_PATH" ] ||
        [ -n "$(workstream_artifacts "$lane" "$skill")" ] ||
        [ -n "$(find "$AUDIT_WORKSPACE" -type f -print -quit)" ] ||
        jq -Rse 'any(split("\n")[] | fromjson? | select(type == "object");
          .type == "assistant" or .type == "item.started" or .type == "item.updated"
          or .type == "item.completed")' "$attempt_out" >/dev/null 2>&1; then
      finish_run incomplete "CLI exited rc=$rc without a verified workflow completion"
      return $?
    fi
    if hit_quota "$attempt_out"; then
      if [ "$waited" -ge "$QUOTA_MAX_WAIT" ]; then
        finish_run quota-exhausted "quota wait exhausted after $((waited / 3600))h"
        return 2
      fi
      local delay=$QUOTA_SLEEP
      [ "$delay" -le "$((QUOTA_MAX_WAIT - waited))" ] || delay=$((QUOTA_MAX_WAIT - waited))
      log "  quota  $lane/$skill: limit hit, sleeping ${delay}s (waited $((waited / 60))m)"
      sleep "$delay"; waited=$((waited + delay))
      continue
    fi
    failures=$((failures + 1))
    if [ "$failures" -ge "$retry_max" ]; then
      finish_run failed "CLI exited rc=$rc without writing a report or starting work"
      return 1
    fi
    log "  retry  $lane/$skill (ordinary failure rc=$rc; nothing written)"
    sleep 60
  done
)

run_lane() {
  local spec=$1 lane engine model effort failed=0 rc
  IFS='|' read -r lane engine model effort <<< "$spec"
  mkdir -p "$OUT_ROOT/$lane"
  log "$(counter) lane $lane starting ($engine${model:+ $model} @ $effort)"
  # run_one returns 130 or 143 once it has recorded an interrupt or TERM. Exiting here stops the
  # lane, and in the main shell the battery, before another skill or lane starts.
  local s
  for s in "${SKILLS[@]}"; do
    run_one "$lane" "$engine" "$model" "$effort" "$s"; rc=$?
    case "$rc" in
      0) ;;
      130|143) log "$(counter) lane $lane stopped by a signal at $lane/$s (rc=$rc)"; exit "$rc" ;;
      *) failed=1 ;;
    esac
  done
  log "$(counter) lane $lane finished"
  return "$failed"
}

# A JIT witness can overlap a build in another lane even if those lanes reach audit-jit
# at different times. Keep the requested skill order and run each lane in the foreground.
run_lanes() {
  local spec codex_pid="" failed=0
  if [[ " ${SKILLS[*]} " != *" audit-jit "* ]]; then
    for spec in "${LANES[@]}"; do
      if [[ $spec == *"|codex|"* ]]; then
        log "starting codex lane in background"
        run_lane "$spec" & codex_pid=$!
      fi
    done
  fi

  for spec in "${LANES[@]}"; do
    [[ -n $codex_pid && $spec == *"|codex|"* ]] && continue
    run_lane "$spec" || failed=1
  done

  if [ -n "$codex_pid" ]; then
    log "waiting for the codex lane"
    wait "$codex_pid" || failed=1
  fi
  return "$failed"
}

# --------------------------------------------------------------------------------------------
# Consolidation

consolidate() {
  local target="$OUT_ROOT/shared/audit-consolidated.md" mode=${1:-automatic}
  # A blocked consolidation refuses every later one until a released row follows it.
  if [ "$(last_status shared audit-consolidated)" = blocked ]; then
    log "  hold consolidation: prior terminal screening stop; reconcile its artifacts, then"
    log "  run --release shared/audit-consolidated"
    return 1
  fi
  mkdir -p "$OUT_ROOT/shared"
  log "consolidating into $target"

  # A relocated report may still have symlinks at its old paths.
  local n rows inventory="(not written on a dry run)"
  rows=$(printf 'report\taudit_status\trunner_outcome\n'
    find "$OUT_ROOT" -mindepth 2 -maxdepth 2 -type f -name '*.md' \
        ! -path "$OUT_ROOT/shared/*" ! -path "$LOG_ROOT/*" | sort |
      while IFS= read -r source; do
        lane=$(basename "$(dirname "$source")"); skill=$(basename "$source" .md)
        printf '%s\t%s\t%s\n' "$source" "$(run_status "$lane" "$skill")" \
          "$(last_status "$lane" "$skill")"
      done)
  n=$(printf '%s\n' "$rows" | awk 'END { print NR - 1 }')
  [ "$n" -gt 0 ] || { log "  no reports to consolidate"; return 1; }
  log "  $n reports"
  if [ "$DRY_RUN" = 0 ]; then
    inventory=$(mktemp "$LOG_ROOT/consolidation-sources.tsv.XXXXXX") || return 1
    printf '%s\n' "$rows" > "$inventory"
  fi
  # A blocked report anywhere in the tree, or a pair whose last manifest row is blocked, holds the
  # automatic pass. It clears once the report is reconciled into the queue, archived out of
  # .local/audits/<model>/, and its pair released; --consolidate runs regardless.
  if [ "$mode" = automatic ] && {
      printf '%s\n' "$rows" | awk -F'\t' '$2 == "blocked" { found=1 } END { exit !found }' ||
      awk -F'\t' 'NR > 1 { state[$3 "/" $4]=$5 }
        END { for (key in state) if (state[key] == "blocked") exit 0; exit 1 }' "$MANIFEST";
    }; then
    log "  automatic consolidation held after screening stop; status inventory: $inventory"
    return 0
  fi

  # general-purpose, NOT the auditor: the auditor carries a mandatory-report-write gate that will
  # pick a canonical filename and overwrite a source report it was asked to read.
  local prompt
  prompt=$(cat <<'PROMPT'
Consolidate every report in the source inventory supplied by the runner into the shared queue.
Count a report once even if an older path links to it.
A -recovered.md report quotes the checkpoints of the run it names. Use it for evidence missing
from the main report of that run, and count the two as one source.
Read .claude/docs/audit-rounds.md and follow "Consolidated queue" in
.claude/docs/audit-output.md for the layout, item fields, IDs, and status meanings.

The output is .local/audits/shared/audit-consolidated.md as a compact index, with one item per
.local/audits/shared/queue/<section>/<item-id>.md. Keep the index's workflow instructions and
section grouping. Put detailed claims, sources, and evidence in item files, not index cells.

Read every source report, including its corrections and evaluator follow-ups; do not sample.
Exclude shared and logs from the source-report inventory.
Retain claims from incomplete, in-progress, blocked, and unclassified reports with their exact
provenance, verification state, and missing phases. Only explicit complete reports count as
completed audit coverage. A blocked run remains blocked even if its report says complete.
Do not retry, rephrase, split, reroute, or change models for screened work during consolidation.
For blocked sources, retain only already-recorded permitted evidence. Do not reconstruct a
screened response or execute pending blocked verification through the consolidation model.
Record source statuses and missing coverage in queue/history.md and an index coverage summary;
do not silently discard verified findings because their containing report is unfinished.
Use focused section workstreams if needed, then verify coverage across the whole report set.
Read any existing index and update matching items before allocating new IDs. Preserve source
reports, existing IDs, statuses, decisions, and counterarguments; do not recreate the queue.

Before allocating IDs, verify reported matches to standing rulings against current source,
contract and evidence as described in "Applying a ruling" in .claude/docs/ruled-out.md.
For an exact match, link the report and ruling from the existing item without changing its
status, or from the report inventory in queue/history.md if no item exists. Count it only as
coverage of the path examined. Do not open a triage item for it. Process any disputed scope,
unsupported premise or contrary evidence as a claim even if the report dismissed it.

For each claim:
1. Deduplicate matching mechanisms and consequences, retaining every reporting (model, skill,
   finding-id) and a relative link from the item file. Keep distinct triggers and subclaims visible.
2. Check the contract, source, history, and applicable standing rulings: .claude/docs/ruled-out.md,
   .claude/docs/design-decisions.md, the module's rule file, and jsr107-conformance.md for JCache.
   A ruling settles only its stated mechanism, consequence, and scope; explain any difference.
   Cite file:line for source-backed conclusions.
   Link related history entries from each item's "Prior rulings and context" section. Match by
   mechanism, not just ID mentions; record a dated no-match result only after reviewing the history.
3. Distinguish historical report evidence, current source proof, controlled reproductions, and
   ordinary-runtime results. Price severity on the stated configuration. A constructed schedule
   or non-default configuration alone is not a refutation; neither is a different passing control.
   State unverified reachability, contract, and impact questions instead of inventing certainty.
4. Record the current decision and next step above the original claim and evidence history.
   Retain rejected and disputed claims with their reasons; do not prune them or target a survival
   ratio. Do not reset resolved/closed items when a report repeats them or silently change an
   agreed disposition. New contrary evidence belongs in the item for maintainer review.

Refresh the index's links and status counts after updating the items. Verify that every source
claim is accounted for, all existing items and counterarguments remain, and relative links work.
Record the report inventory, date, working HEAD, and coverage limits in queue/history.md; keep
the index focused on continuing work. Historical measurements are not new verification.
Retain links to proposed patches under .local/ with the source revision and validation results.
Keep confirmed defects open until a repair is applied and verified in the repository.
Consolidation updates only the shared queue and index under .local/. Leave all patches for
triage and a separate authorized repair, including proposed tests and guidance changes.
PROMPT
)
  prompt+=$'\n\nRead the runner status inventory: '
  prompt+="$inventory"
  prompt+=$'\nRead the runner manifest for attempts with missing reports: '
  prompt+="$MANIFEST"

  local -a cmd=(claude -p "$prompt" --model opus --effort max
                 --permission-mode bypassPermissions --strict-mcp-config --output-format json)
  [ "$RUN_TIMEOUT" -gt 0 ] && cmd=(timeout "$RUN_TIMEOUT" "${cmd[@]}")

  if [ "$DRY_RUN" = 1 ]; then log "  [dry-run] would consolidate $n reports"; return 0; fi

  local rc out started
  out=$(mktemp "$LOG_ROOT/consolidate.log.XXXXXX") || return 1
  started=$(ts)
  "${cmd[@]}" > "$out" 2>&1; rc=$?
  if refused_cyber "$out"; then
    printf '%s\t%s\tshared\taudit-consolidated\tblocked\t0\t1\t0\t%s\t\n' \
      "$started" "$(ts)" "$(session_of "$out")" >> "$MANIFEST"
    log "  consolidation blocked by terminal screening error; preserved sources and log: $out"
    return 1
  fi
  if [ "$rc" -eq 0 ] && engine_completed claude "$out" && [ -f "$target" ]; then
    log "  consolidated -> $target ($(wc -l < "$target" | tr -d ' ') lines)"
  else
    log "  FAILED: no $target written; see $out"
    return 1
  fi
}

# --------------------------------------------------------------------------------------------
# Main

TOTAL_RUNS=$(( ${#LANES[@]} * ${#SKILLS[@]} ))

if [ -n "$RELEASE" ]; then release_runs "$RELEASE"; exit 0; fi
if [ "$STATUS_ONLY" = 1 ]; then show_status; exit 0; fi
if [ "$CONSOLIDATE_ONLY" = 1 ]; then consolidate explicit; exit $?; fi

banked=$(banked_count)
log "plan: ${#LANES[@]} lanes x ${#SKILLS[@]} skills = $TOTAL_RUNS runs; $banked banked, $((TOTAL_RUNS - banked)) outstanding"
for spec in "${LANES[@]}"; do
  IFS='|' read -r lane engine model effort <<< "$spec"
  printf '  %-14s %-7s %-18s %s\n' "$lane" "$engine" "${model:-—}" "$effort"
done

if [ "$DRY_RUN" = 1 ]; then
  log "dry run: nothing executed"
  for spec in "${LANES[@]}"; do
    lane=${spec%%|*}
    for s in "${SKILLS[@]}"; do
      status=$(run_status "$lane" "$s")
      case "$status" in
        complete) printf '  have %s/%s (complete)\n' "$lane" "$s" ;;
        missing) printf '  RUN  %s/%s\n' "$lane" "$s" ;;
        *) printf '  hold %s/%s (%s; reconciliation required)\n' "$lane" "$s" "$status" ;;
      esac
    done
  done
  [ "$NO_CONSOLIDATE" = 1 ] || consolidate
  exit 0
fi

start_all=$(date +%s)
run_failed=0
run_lanes || run_failed=1

log "all lanes finished in $(( ($(date +%s) - start_all) / 60 ))m"

show_status

[ "$NO_CONSOLIDATE" = 1 ] || consolidate || run_failed=1
log "done"
exit "$run_failed"
