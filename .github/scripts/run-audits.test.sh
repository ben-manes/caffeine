#!/usr/bin/env bash
# shellcheck disable=SC2034,SC2329  # the functions sourced from run-audits.sh use these
#
# Cases for run-audits.sh's event parsers, report metadata, and dispatch. Source text can discuss
# quotas and screening diagnostics without being a terminal error, a report is not completion,
# and the dispatch cases run with stub engines that cannot reach a real CLI.
#
#   bash .github/scripts/run-audits.test.sh
set -u
D=$(mktemp -d); trap 'rm -rf "$D"' EXIT
SCRIPT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/run-audits.sh"
CHECKPOINTS="${SCRIPT%/*}/audit-checkpoints.py"
# Extract the functions under test, not the script's main section (brace-aware: the one-liners
# end on their own line, so a /^}/ range would swallow whatever follows).
python3 - "$SCRIPT" > "$D/hq.sh" <<'EXTRACT'
import re, sys
# Brace counting is unusable here (json_of matches a literal '{' inside a quoted pattern), so:
# a one-liner is a definition whose own line already closes it; otherwise read to a bare '}', or
# a bare ')' for a function whose body is a subshell.
src = open(sys.argv[1]).read().split('\n')
want = {'json_of', 'field_of', 'hit_quota', 'refused_cyber', 'killed_background', 'report_status',
        'session_of', 'resume_cmd', 'engine_completed', 'engine_status', 'die', 'ts', 'log', 'report_path',
        'show_status', 'outstanding_list',
        'last_status', 'workstream_artifacts', 'run_status', 'report_ok', 'record_report_exit',
        'banked_count', 'counter', 'release_runs', 'run_one', 'run_lane', 'run_lanes', 'consolidate',
        'run_claude', 'run_codex', 'stream_view', 'usage_probe', 'wait_for_quota'}
out, i = [], 0
while i < len(src):
    m = re.match(r'^(\w+)\(\)\s*([{(])', src[i])
    if m and m.group(1) in want:
        close = '}' if m.group(2) == '{' else ')'
        out.append(src[i])
        if not src[i].rstrip().endswith(close):
            i += 1
            while i < len(src):
                out.append(src[i])
                if src[i].rstrip() == close:
                    break
                i += 1
    i += 1
print('\n'.join(out))
EXTRACT
# shellcheck source=/dev/null  # generated at runtime from run-audits.sh
source "$D/hq.sh"
fails=0
t() { printf '%s' "$1" > "$D/c.json"; if hit_quota "$D/c.json"; then r=QUOTA; else r=no; fi
      if [ "$r" = "$2" ]; then printf 'PASS  %s\n' "$3"
      else printf 'FAIL  %s (got %s want %s)\n' "$3" "$r" "$2"; fails=$((fails+1)); fi; }
printf "%s\n" "-- must detect quota --"
t '{"api_error_status":429,"is_error":true,"result":""}' QUOTA "envelope 429"
t '{"api_error_status":529,"is_error":true,"result":""}' QUOTA "envelope 529 (overloaded)"
t '{"is_error":true,"subtype":"error_during_execution","result":"Claude usage limit reached. Your limit resets at 3pm."}' QUOTA "usage limit reached"
t '{"is_error":true,"subtype":"error","result":"5-hour limit reached; resets in 2h"}' QUOTA "resets-in, errored"
t 'Error: 429 Too Many Requests' QUOTA "raw text, no JSON"
t 'error: rate limit exceeded, retry later' QUOTA "raw text rate limit"
limit="You've hit your session limit · resets 9pm (America/Los_Angeles)"
t "{\"is_error\":true,\"result\":\"$limit\"}" QUOTA "session limit wording"
printf "%s\n" "-- must NOT detect quota --"
t '{"type":"result","subtype":"success","is_error":false,"result":"Audit complete."}' no "clean success"
t '{"api_error_status":500,"is_error":true,"result":"internal server error"}' no "500 server error"
t '{"is_error":true,"subtype":"error","result":"tool execution failed: file not found"}' no "genuine non-quota failure"
t '{"is_error":true,"result":"Cannot launch cloud agent: this session limits what files can do"}' \
  no "session limits prose"
t 'zsh: command not found: claude' no "raw text, unrelated"
t '' no "empty output"
printf "%s\n" "-- the false positive that would park a lane for a week --"
t '{"type":"result","subtype":"success","is_error":false,"result":"Finding: the rate limiter quota resets at the wrong time"}' no "success whose REPORT discusses rate limits"
t '{"is_error":false,"subtype":"success","result":"429 appears in the HTTP example above"}' no "success mentioning 429"

# --- the two failure modes seen in the field ------------------------------------------------
c() { printf '%s' "$2" > "$D/c.json"
      if $1 "$D/c.json"; then r=YES; else r=no; fi
      if [ "$r" = "$3" ]; then printf 'PASS  %s\n' "$4"
      else printf 'FAIL  %s (got %s want %s)\n' "$4" "$r" "$3"; fails=$((fails+1)); fi; }

printf '%s\n' "-- claude: background subagents killed at the print wait ceiling --"
c killed_background 'Background tasks still running after 600s; terminating.
{"is_error":false,"subtype":"success","subagent_stats":{"spawned":6,"completed":0,"killed":{"parent":0,"user":0,"system":6}}}' YES "warning line + killed.system=6"
c killed_background '{"is_error":false,"subtype":"success","subagent_stats":{"spawned":1,"completed":1,"killed":{"parent":0,"user":0,"system":0}}}' no "healthy run, nothing killed"

printf '%s\n' "-- codex: cybersecurity-policy refusal --"
c refused_cyber '{"error":{"message":"This content was flagged for possible cybersecurity risk.","codex_error_info":"cyber_policy"}}' YES "cyber_policy record"
c refused_cyber '{"subtype":"success","result":"Audit complete; no findings."}' no "healthy codex run"
c refused_cyber '{"type":"turn.failed","error":{"message":"This content was flagged for possible cybersecurity risk.","codex_error_info":"cyber_policy"}}' YES "terminal Codex error"
c refused_cyber '{"type":"error","message":"This content was flagged for possible cybersecurity risk."}' YES "terminal diagnostic without code"
c refused_cyber '{"type":"result","is_error":true,"errors":["This content was flagged for possible cybersecurity risk."]}' YES "Claude terminal screening diagnostic"
c refused_cyber '{"type":"item.completed","item":{"type":"agent_message","text":"Documentation mentions cyber_policy and flagged for possible cybersecurity risk."}}' no "assistant quotes policy text"
c refused_cyber '{"type":"item.completed","item":{"type":"command_execution","aggregated_output":"{\"error\":{\"codex_error_info\":\"cyber_policy\"}}"}}' no "tool output quotes a diagnostic"
c refused_cyber 'Source text: codex_error_info: cyber_policy' no "unstructured source text"
c refused_cyber 'ERROR: This content was flagged for possible cybersecurity risk.' YES "CLI diagnostic before JSON starts"
c refused_cyber 'Documentation quotes ERROR: This content was flagged for possible cybersecurity risk.' no "source quotes a CLI diagnostic"
c refused_cyber '{"type":"turn.failed","error":{"message":"source file contains cyber_policy"}}' no "ordinary error mentions policy token"
c refused_cyber '{"type":"error","message":"network error"}' no "ordinary terminal error"
t '{"type":"turn.failed","error":{"message":"Usage limit reached; resets in 2h"}}' QUOTA "Codex structured quota"
t '{"type":"item.completed","item":{"type":"agent_message","text":"quota resets in 2h"}}' no "Codex assistant discusses quota"

# --- session capture: claude reports it as JSON, codex prints it in a header ------------------
sid() { printf '%s' "$2" > "$D/c.json"; got=$(session_of "$D/c.json")
        if [ "$got" = "$3" ]; then printf 'PASS  %s\n' "$1"
        else printf 'FAIL  %s (got "%s" want "%s")\n' "$1" "$got" "$3"; fails=$((fails+1)); fi; }

printf '%s\n' "-- session id extraction --"
sid "claude, from JSON" \
    '{"session_id":"f01103eb-2bcd-4e4f-a1d9-71cf1377122c","subtype":"success"}' \
    "f01103eb-2bcd-4e4f-a1d9-71cf1377122c"
sid "claude, JSON behind a warning line" \
    'Background tasks still running after 600s; terminating.
{"session_id":"f01103eb-2bcd-4e4f-a1d9-71cf1377122c"}' \
    "f01103eb-2bcd-4e4f-a1d9-71cf1377122c"
sid "codex, from the header" \
    'OpenAI Codex v0.151.0
session id: 01a05389-0824-7803-b1d7-702d67700f6f
--------' \
    "01a05389-0824-7803-b1d7-702d67700f6f"
sid "codex, root session not a subagent thread_id" \
    'session id: 01a05389-0824-7803-b1d7-702d67700f6f
thread_id=019feecb-9850-7a43-9440-a4ca7a92b08d
session id: 019ff7a3-f077-7841-b1bc-751de4600b6a' \
    "01a05389-0824-7803-b1d7-702d67700f6f"
sid "no session id anywhere" 'some unrelated output' ""
sid "codex, structured root session" \
    '{"type":"thread.started","thread_id":"01a05389-0824-7803-b1d7-702d67700f6f"}
{"type":"item.completed","item":{"thread_id":"019feecb-9850-7a43-9440-a4ca7a92b08d"}}
{"type":"turn.completed"}' \
    "01a05389-0824-7803-b1d7-702d67700f6f"

printf '%s\n' "-- report completion metadata --"
rs() { printf '%s' "$2" > "$D/report.md"; got=$(report_status "$D/report.md")
       if [ "$got" = "$3" ]; then printf 'PASS  %s\n' "$1"
       else printf 'FAIL  %s (got %s want %s)\n' "$1" "$got" "$3"; fails=$((fails+1)); fi; }
rs "explicit completion" $'# Audit\nAudit status: complete\n\n## Coverage\nDone.' complete
rs "unfinished checkpoint" $'Audit status: in-progress\n# Audit' in-progress
rs "blocked checkpoint" $'Audit status: blocked\n# Audit' blocked
rs "legacy status is unclassified" $'# Audit\nStatus: complete' unclassified
rs "quoted marker is unclassified" $'# Audit\n> Audit status: complete' unclassified
rs "code example is unclassified" $'# Audit\n```\nAudit status: complete\n```' unclassified
rs "section example is unclassified" $'# Audit\n## Example\nAudit status: complete' unclassified
rs "indented fence ends metadata" $'Audit status: complete\n  ~~~\nAudit status: blocked' complete
rs "duplicate markers are unclassified" $'Audit status: complete\nAudit status: incomplete' unclassified
rs "invalid marker is unclassified" $'Audit status: done' unclassified

printf '%s\n' "-- ordinary terminal outcomes --"
ec() { printf '%s' "$2" > "$D/c.json"
       if engine_completed "$1" "$D/c.json"; then got=YES; else got=no; fi
       if [ "$got" = "$3" ]; then printf 'PASS  %s\n' "$4"
       else printf 'FAIL  %s (got %s want %s)\n' "$4" "$got" "$3"; fails=$((fails+1)); fi; }
ec codex $'{"type":"error","message":"Reconnecting"}\n{"type":"turn.completed"}' YES "recoverable error before completion"
ec codex $'{"type":"turn.completed"}\n{"type":"turn.failed","error":{"message":"failure"}}' no "final turn failure"
ec codex '{"type":"item.completed","item":{"type":"agent_message","text":"done"}}' no "missing terminal outcome"
ec claude '{"type":"result","subtype":"success","is_error":false}' YES "Claude successful terminal result"
ec claude '{"type":"result","subtype":"error_during_execution","is_error":true}' no "Claude terminal failure"

if [ "$(resume_cmd codex ABC)" = "codex resume ABC" ]; then printf 'PASS  codex resume command\n'
else printf 'FAIL  codex resume command\n'; fails=$((fails+1)); fi
if [ "$(resume_cmd claude ABC)" = "claude --resume ABC" ]; then printf 'PASS  claude resume command\n'
else printf 'FAIL  claude resume command\n'; fails=$((fails+1)); fi

# --- the /usage parser -------------------------------------------------------------------
sed -n "/python3 -c '/,/^' 2>\/dev\/null/p" "$SCRIPT" \
  | sed "1s/.*python3 -c '//; \$d" > "$D/parse.py"
u() { got=$(printf '%s' "$2" | MODEL="${MODEL:-}" python3 "$D/parse.py" 2>/dev/null)
      if [ "$got" = "$3" ]; then printf 'PASS  %s\n' "$1"
      else printf 'FAIL  %s (got "%s" want "%s")\n' "$1" "$got" "$3"; fails=$((fails+1)); fi; }

printf '%s\n' "-- /usage parsing --"
# A weekly bucket is per model: Fable at 98% must not gate the Opus lane.
MODEL=fable u "fable sees its own weekly"  "Current session: 4% used
Current week (Fable): 98% used"                                       "4 98 0 0"
MODEL=opus  u "opus ignores fable weekly"  "Current session: 4% used
Current week (Fable): 98% used"                                       "4 0 0 0"
MODEL=opus  u "opus sees its own weekly"   "Current session: 4% used
Current week (Fable): 98% used
Current week (Opus): 87% used"                                        "4 87 0 0"
MODEL=claude-mythos-5-2 u "mythos draws on the fable weekly" "Current session: 4% used
Current week (Fable): 98% used
Current week (Opus): 99% used"                                        "4 98 0 0"
MODEL=opus  u "unlabelled weekly gates all" "Current session: 4% used
Current week: 91% used"                                               "4 91 0 0"
# The shared weekly bucket now carries its own label and still gates every lane.
MODEL=opus  u "all-models weekly gates opus"  "Current week (all models): 91% used
Current week (Fable): 12% used"                                       "0 91 0 0"
MODEL=fable u "all-models weekly gates fable" "Current week (all models): 91% used
Current week (Fable): 12% used"                                       "0 91 0 0"
u "unparsable input"      "some unrelated output"                    "0 0 0 0"

printf '%s\n' "-- reset-time decoding (epoch varies, so check it is non-zero and ordered) --"
a=$(printf 'Current session: 5%% used resets Aug 31 at 12:00am (X)' | python3 "$D/parse.py" | cut -d' ' -f3)
b=$(printf 'Current session: 5%% used resets Aug 31 at 12:00pm (X)' | python3 "$D/parse.py" | cut -d' ' -f3)
if [ "$a" -gt 0 ] && [ "$b" -gt "$a" ]; then printf 'PASS  12am decodes before 12pm\n'
else printf 'FAIL  12am/12pm boundary (12am=%s 12pm=%s)\n' "$a" "$b"; fails=$((fails+1)); fi
w=$(printf 'Current week (all models): 91%% used · day 3 of 7 · resets Dec 16 at 9am (X)' \
      | MODEL=opus python3 "$D/parse.py" | cut -d' ' -f4)
if [ "$w" -gt 0 ]; then printf 'PASS  shared weekly reset reaches every lane\n'
else printf 'FAIL  shared weekly reset reaches every lane (reset=%s)\n' "$w"; fails=$((fails+1)); fi

# --- dispatch, holds and release, with stub engines ---------------------------------------
# run_claude and wait_for_quota are replaced below, and the claude and codex on PATH are stubs
# that record any call, so nothing here can start a model session.
check() { local name=$1; shift
          if "$@"; then printf 'PASS  %s\n' "$name"
          else printf 'FAIL  %s\n' "$name"; fails=$((fails+1)); fi; }
eq() { [ "$1" = "$2" ] || { printf '      got "%s" want "%s"\n' "$1" "$2"; return 1; }; }
R="$D/repo"; mkdir -p "$R/bin"
for s in audit-jmm audit-liveness audit-jit audit-adversarial audit-adversarial-input; do
  mkdir -p "$R/.claude/skills/$s"; : > "$R/.claude/skills/$s/SKILL.md"
done
for c in claude codex; do
  printf '#!/bin/sh\necho "%s $*" >> "%s/real-cli"\nexit 99\n' "$c" "$D" > "$R/bin/$c"
  chmod +x "$R/bin/$c"
done
PATH="$R/bin:$PATH"; cd "$R" || exit 1
git init -q || exit 1
git -c user.name=Test -c user.email=test@example.org -c core.hooksPath=/dev/null \
  commit -qm baseline --allow-empty --no-gpg-sign || exit 1
REVISION=$(git rev-parse HEAD)
OUT_ROOT=.local/audits; LOG_ROOT="$OUT_ROOT/logs"; MANIFEST="$LOG_ROOT/manifest.tsv"
LANES_DEFAULT=("opus|claude|opus|max" "gpt-astra|codex||ultra"); LANES=("${LANES_DEFAULT[@]}")
SKILLS=(audit-jmm audit-liveness); TOTAL_RUNS=4; DRY_RUN=0
RUN_TIMEOUT=0; QUIET=1; RETRY_CLAUDE=1; RETRY_CODEX=1; QUOTA_SLEEP=0; QUOTA_MAX_WAIT=0
# Exercise both the live parser and the wait decision without a CLI, clock or real sleep.
weekly_wait() (
  local model=$1 expected=$2 response=$3 QUOTA_LIMIT_PCT=$4 QUOTA_MAX_WAIT=$5
  local QUOTA_SLEEP=1800 waited=0 delay=0
  local reset start
  export TZ=UTC LC_ALL=C
  read -r start reset <<< "$(python3 -c '
import datetime
tomorrow = datetime.datetime.now() + datetime.timedelta(days=1)
print(int(tomorrow.replace(hour=8, minute=0, second=0).timestamp()), tomorrow.strftime("%b %d"))')"
  response=${response//DATE/$reset}
  timeout() { jq -nc --arg text "$response" '{result:$text}'; }
  date() { echo "$start"; }
  log() { :; }
  sleep() { delay=$1; response="Current week: 0% used"; }
  wait_for_quota "$model" "$model"
  eq "$delay" "$expected"
)
shared='Current week (all models)'
fable='Current week (Fable)'
check "low shared usage cannot extend the lane wait" weekly_wait fable 3660 \
  "$shared: 12% used resets DATE at 3pm
$fable: 95% used resets DATE at 9am" 90 604800
check "low lane usage cannot extend the shared wait" weekly_wait fable 3660 \
  "$shared: 75% used resets DATE at 9am
$fable: 74% used resets DATE at 3pm" 75 604800
check "wait for both exhausted buckets" weekly_wait fable 25260 \
  "$shared: 92% used resets DATE at 3pm
$fable: 95% used resets DATE at 9am" 90 604800
check "poll when the exhausted bucket has no reset" weekly_wait fable 1800 \
  "$shared: 12% used resets DATE at 3pm
$fable: 95% used" 90 604800
check "stop sleeping at the configured limit" weekly_wait opus 300 \
  "$shared: 95% used resets DATE at 3pm" 90 300

wait_for_quota() { :; }
sleep() { :; }
fresh() { rm -rf "$OUT_ROOT"; mkdir -p "$LOG_ROOT" "$OUT_ROOT/opus" "$OUT_ROOT/gpt-astra"
          printf 'started\tfinished\tlane\tskill\tstatus\n' > "$MANIFEST"; : > "$D/calls"; }
INIT='{"type":"system","subtype":"init","session_id":"f01103eb-2bcd-4e4f-a1d9-71cf1377122c"}'
WORK='{"type":"assistant","message":{"content":[{"type":"text","text":"tracing"}]}}'
DONE='{"type":"result","subtype":"success","is_error":false}'
JMM="$OUT_ROOT/opus/audit-jmm.md"

checkpoint() {
  printf 'Audit: audit-jmm\nAudit status: %s\nDate: 2026-12-28\nCommit: %s\nScope: %s\n\n## Observations\n%s\n' \
    "$2" "${3:-$REVISION}" "$1" "evidence from $1" > "$AUDIT_WORKSPACE/checkpoints/$1.md"
}

complete_stages() {
  checkpoint review-evaluator complete
  checkpoint review-source complete
  checkpoint verification-tests complete
}
write_report() {
  printf 'Audit: %s\nAudit status: %s\nDate: 2026-12-28\nCommit: %s\n\n## Coverage\nFixture\n' \
    "${4:-audit-jmm}" "$1" "${2:-$REVISION}" > "$3"
}

printf '%s\n' "-- lane scheduling --"
lane_schedule() (
  local expected=$1 failing=$2 rc=$3 level=$BASH_SUBSHELL actual
  shift 3
  SKILLS=("$@")
  : > "$D/lane-order"
  # Observe foreground vs background without racing a sleep against the scheduler.
  run_lane() {
    local lane=${1%%|*}
    printf '%s %d\n' "$lane" "$((BASH_SUBSHELL - level))" >> "$D/lane-order"
    [ "$lane" != "$failing" ]
  }
  run_lanes > /dev/null; actual=$?
  eq "$actual" "$rc" || exit 1
  if [ "$expected" = serial ]; then
    eq "$(cat "$D/lane-order")" $'opus 0\ngpt-astra 0'
  else
    eq "$(LC_ALL=C sort "$D/lane-order")" $'gpt-astra 1\nopus 0'
  fi
)
check "JIT runs one lane at a time" lane_schedule serial none 0 audit-jit
check "a mixed JIT selection stays serial after a failure" \
  lane_schedule serial opus 1 audit-jmm audit-jit audit-liveness
check "ordinary audits still wait for the background lane's result" \
  lane_schedule parallel gpt-astra 1 audit-jmm audit-liveness
check "the battery starts its lanes through the scheduler" \
  grep -qx 'run_lanes || run_failed=1' "$SCRIPT"

printf '%s\n' "-- batch memory scope --"
memory_scope() (
  export CLAUDE_CODE_DISABLE_AUTO_MEMORY=0
  mkdir -p "$R/probe" || exit 1
  for c in claude codex; do
    cat > "$R/probe/$c" <<'STUB'
#!/bin/sh
printf '%s\n' "${CLAUDE_CODE_DISABLE_AUTO_MEMORY-unset}"
STUB
    chmod +x "$R/probe/$c" || exit 1
  done
  PATH="$R/probe:$PATH"
  for QUIET in 0 1; do
    run_claude opus audit-jmm opus max "$D/discovery" > /dev/null || exit 1
    eq "$(cat "$D/discovery")" 1 || exit 1
  done
  run_claude opus review-change opus max "$D/review" || exit 1
  eq "$(cat "$D/review")" 0 || exit 1
  AUDIT_WORKSPACE="$PWD/working area" AUDIT_REPORT_PATH="$OUT_ROOT/gpt-astra/audit-jmm.md" \
    run_codex gpt-astra audit-jmm "" ultra "$D/codex" || exit 1
  eq "$(cat "$D/codex")" 0
)
check "only Claude discovery overrides the caller's memory setting" memory_scope

printf '%s\n' "-- Codex report assignment --"
codex_report() (
  local marker=$1 expected=$2 expected_rc=$3 rc
  local expected_path="$PWD/$OUT_ROOT/gpt-astra/audit-jmm.md"
  fresh
  codex() (
    # A shell with core inheritance loses the runner's exported variable.
    local prompt=$2 arg path="" workspace=""
    unset AUDIT_REPORT_PATH
    for arg in "$@"; do
      case "$arg" in
        shell_environment_policy.set.AUDIT_REPORT_PATH=*)
          path=$(jq -er . <<< "${arg#*=}") || return 1 ;;
        shell_environment_policy.set.AUDIT_WORKSPACE=*)
          workspace=$(jq -er . <<< "${arg#*=}") || return 1 ;;
      esac
    done
    [ "$path" = "$expected_path" ] && [[ $prompt == *"$expected_path"* ]] &&
      [ "${prompt##*$'\n'}" = "\$audit-jmm" ] || return 1
    [ "${AUDIT_WORKSPACE:-}" = "$workspace" ] && [[ $prompt == *"$workspace"* ]] || return 1
    [[ " $* " == *" --no-read-memories "* ]] && [[ " $* " == *" memories.generate_memories=false "* ]] || return 1
    complete_stages || return 1
    write_report "$marker" "$REVISION" "$path"
    printf '%s\n' '{"type":"turn.completed"}'
  )
  run_one gpt-astra codex "" ultra audit-jmm > "$D/run.log" 2>&1; rc=$?
  eq "$rc/$(last_status gpt-astra audit-jmm)/$(report_status "$expected_path")" \
    "$expected_rc/$expected/$expected"
)
check "Codex receives the lane path with core inheritance" codex_report complete complete 0
check "a blocked Codex report wins over a completed turn" codex_report blocked blocked 3

misplaced_report() (
  fresh
  codex() {
    mkdir -p "$OUT_ROOT/other"
    printf 'Audit status: complete\n' > "$OUT_ROOT/other/audit-jmm.md"
    printf '%s\n' '{"type":"item.completed"}' '{"type":"turn.completed"}'
  }
  run_one gpt-astra codex "" ultra audit-jmm > "$D/run.log" 2>&1
  eq "$(last_status gpt-astra audit-jmm)" incomplete &&
    grep -Fq "missing report: $OUT_ROOT/gpt-astra/audit-jmm.md" "$D/run.log" &&
    grep -Fq "unverified candidate report: $OUT_ROOT/other/audit-jmm.md" "$D/run.log" &&
    eq "$(report_status "$OUT_ROOT/other/audit-jmm.md")" complete
)
check "a misplaced report is flagged and never adopted" misplaced_report

printf '%s\n' "-- unattended sessions load no MCP servers --"
mcp_scope() (
  local QUOTA_LIMIT_PCT=90
  timeout() { printf '%s\n' "$*" > "$D/probe-flags"; printf '%s\n' '{"result":"Current week: 1%"}'; }
  usage_probe opus > /dev/null
  grep -q -e '--strict-mcp-config' "$D/probe-flags" || exit 1
  claude() { printf '%s\n' "$*"; }
  env() { shift; "$@"; }
  run_claude opus audit-jmm opus max "$D/lane" || exit 1
  grep -q -e '--strict-mcp-config' "$D/lane" || exit 1
  fresh; printf 'Audit status: complete\n' > "$JMM"
  consolidate explicit > /dev/null 2>&1
  grep -q -e '--strict-mcp-config' "$LOG_ROOT"/consolidate.log.*
)
check "quota probe, audits and consolidation skip the caller's MCP servers" mcp_scope

printf '%s\n' "-- a run stays on its lane's model --"
model_scope() (
  env() { printf '%s\n' "$1"; shift; "$@"; }
  claude() { while [ $# -gt 1 ]; do [ "$1" = --settings ] && printf '%s\n' "$2"; shift; done; }
  run_claude opus audit-jmm opus max "$D/model" || exit 1
  grep -qx CLAUDE_CODE_DISABLE_MODEL_ACCESS_FALLBACK=1 "$D/model" || exit 1
  eq "$(grep '^{' "$D/model" | jq -c '[.fallbackModel, .switchModelsOnFlag]')" '[[],false]'
)
check "an audit overrides settings that would switch its model" model_scope

quota_retry_wait() (
  fresh
  QUOTA_SLEEP=1800; QUOTA_MAX_WAIT=300
  run_claude() { printf '%s\n' '{"is_error":true,"result":"usage limit"}' > "$5"; return 1; }
  sleep() { printf '%s\n' "$1" >> "$D/calls"; }
  run_one opus claude opus max audit-jmm > "$D/run.log" 2>&1
  eq "$?/$(cat "$D/calls")" 2/300
)
check "quota retry respects the remaining wait budget" quota_retry_wait

printf '%s\n' "-- dispatch leaves the report to the auditor --"
fresh
run_claude() { [ -e "$AUDIT_REPORT_PATH" ] && echo precreated >> "$D/calls"
               printf 'transient failure\n' > "$5"; return 1; }
run_one opus claude opus max audit-jmm > "$D/run.log" 2>&1; rc=$?
check "an attempt that did nothing fails" eq "$rc/$(last_status opus audit-jmm)" 1/failed
check "the runner creates no report" eq "$(cat "$D/calls")" ""
check "a failed run with no report gets none" test ! -e "$JMM"
check "a run with no report skips the rewrite" eq "$(grep -c Traceback "$D/run.log")" 0
fresh
run_claude() { printf '%s\n%s\n%s\n' "$INIT" "$WORK" "$DONE" > "$5"; }
run_one opus claude opus max audit-jmm > "$D/run.log"
check "model activity without a report is incomplete" eq "$(last_status opus audit-jmm)" incomplete
check "an incomplete run with no report gets none" test ! -e "$JMM"
fresh
run_claude() { printf '%s\n%s\n%s\n' "$INIT" "$WORK" "$DONE" > "$5"
               printf 'Audit: audit-jmm\nAudit status: in-progress\n\n## Findings\nA\n' \
                 > "$AUDIT_REPORT_PATH"; chmod 640 "$AUDIT_REPORT_PATH"; }
run_one opus claude opus max audit-jmm > "$D/run.log"
check "an unfinished report is marked incomplete" eq "$(report_status "$JMM")" incomplete
check "the runner records its observation" grep -q '^Runner observation: CLI exited rc=0' "$JMM"
check "the rewrite keeps the body" grep -qx A "$JMM"
check "the rewrite keeps the file mode" test -n "$(find "$JMM" -perm 0640)"
fresh
run_claude() { printf '%s\n%s\n%s\n' "$INIT" "$WORK" "$DONE" > "$5"
               complete_stages
               write_report complete "$REVISION" "$AUDIT_REPORT_PATH"; }
run_one opus claude opus max audit-jmm > "$D/run.log"; rc=$?
check "a complete report banks" eq "$rc/$(run_status opus audit-jmm)" 0/complete
annotated_headers() (
  fresh
  run_claude() {
    printf '%s\n%s\n%s\n' "$INIT" "$WORK" "$DONE" > "$5"
    complete_stages
    write_report complete "$REVISION (branch v3.dev)" "$AUDIT_REPORT_PATH"
    write_report complete "$REVISION" "${AUDIT_REPORT_PATH%.md}-groupA.md" audit-jmm-groupA
  }
  run_one opus claude opus max audit-jmm > "$D/run.log"
  eq "$(last_status opus audit-jmm)" complete
)
check "a group's own name and a note after the commit still bank" annotated_headers
revision_at_dispatch() (
  fresh
  local current=before-wait
  wait_for_quota() { current=$REVISION; }
  git() { [ "$*" = "rev-parse HEAD" ] && echo "$current"; }
  run_one opus claude opus max audit-jmm > "$D/run.log"
  eq "$(last_status opus audit-jmm)" complete
)
check "the audit revision is captured after waiting for quota" revision_at_dispatch
fresh
printf 'Status: done\n' > "$JMM"
run_claude() { echo launched >> "$D/calls"; }
run_one opus claude opus max audit-jmm > "$D/run.log"; rc=$?
check "a report present at dispatch holds the run" eq "$rc/$(cat "$D/calls")" 1/

printf '%s\n' "-- workstream evidence and lane health --"
partial_run() (
  local scenario=$1 expected=$2 recovery="$OUT_ROOT/opus/audit-jmm-recovered.md"
  fresh
  run_claude() {
    printf '%s\n%s\n' "$INIT" "$DONE" > "$5"
    [ -n "${AUDIT_WORKSPACE:-}" ] || return 1
    complete_stages
    [ "$scenario" = missing ] || write_report complete "$REVISION" "$AUDIT_REPORT_PATH"
    case "$scenario" in
      blocked) checkpoint review-source blocked ;;
      incomplete) checkpoint verification-tests in-progress ;;
      empty) sed '/^## /,$d' "$AUDIT_WORKSPACE/checkpoints/review-source.md" > "$D/header"
             cp "$D/header" "$AUDIT_WORKSPACE/checkpoints/review-source.md" ;;
      fenced) sed '/^Scope:/,$d' "$AUDIT_WORKSPACE/checkpoints/review-source.md" > "$D/note"
              printf 'Scope: headers\n  ~~~\nAudit status: blocked\n  ~~~\n## Observations\nDone\n' >> "$D/note"
              cp "$D/note" "$AUDIT_WORKSPACE/checkpoints/review-source.md"
              checkpoint verification-tests in-progress ;;
      wrong) checkpoint verification-tests complete deadbeef ;;
      wrong-parent) write_report complete deadbeef "$AUDIT_REPORT_PATH" ;;
      wrong-skill) write_report complete "$REVISION" "${AUDIT_REPORT_PATH%.md}-groupA.md" \
                     audit-liveness ;;
      group) write_report blocked "$REVISION" "${AUDIT_REPORT_PATH%.md}-groupA.md" ;;
      collision) checkpoint review-evaluator blocked; echo existing > "$recovery" ;;
      failed) printf '%s\n' '{"type":"result","subtype":"error","is_error":true}' >> "$5" ;;
      missing) echo fixture > "$AUDIT_WORKSPACE/patches/control.patch" ;;
      absent) rm "$AUDIT_WORKSPACE/checkpoints/verification-tests.md" ;;
      signal) sh -c 'kill -TERM "$PPID"' ;;
    esac
  }
  run_one opus claude opus max audit-jmm > "$D/run.log" 2>&1
  eq "$(last_status opus audit-jmm)" "$expected" || exit 1
  if [ "$scenario" = collision ]; then
    eq "$(cat "$recovery")/$(awk -F'\t' 'END {print $10}' "$MANIFEST")" existing/
    exit $?
  fi
  eq "$(report_status "$recovery")" "$expected" &&
    grep -Fq 'evidence from review-evaluator' "$recovery" || exit 1
  case "$scenario" in
    blocked)
      eq "$(awk -F'\t' 'END {print $10}' "$MANIFEST")" "" &&
        grep -q 'parent=complete.*report=complete.*review=1/2.*verification=1/1' "$D/run.log" ;;
    wrong) ! grep -q 'evidence from verification-tests' "$recovery" ;;
    failed) show_status | grep -q 'opus/audit-jmm (incomplete, session .*parent=failed' ;;
    missing) [ ! -e "$JMM" ] && grep -q 'control.patch' "$recovery" ;;
    absent) grep -q 'verification=missing' "$D/run.log" ;;
    empty) grep -q 'review=1/2' "$D/run.log" ;;
    fenced) grep -q 'review=2/2' "$D/run.log" ;;
    incomplete) grep -q 'verification=0/1' "$D/run.log" ;;
  esac
)
check "blocked reviewer outranks parent and report success" partial_run blocked blocked
check "unfinished verification prevents banking" partial_run incomplete incomplete
check "a complete header without evidence cannot count as review" partial_run empty incomplete
check "quoted examples do not block a checkpoint" partial_run fenced incomplete
check "missing verification prevents banking" partial_run absent incomplete
check "another revision cannot supply evidence" partial_run wrong incomplete
check "a complete synthesis must match the assigned revision" partial_run wrong-parent incomplete
check "another skill's report cannot supply evidence" partial_run wrong-skill incomplete
check "a blocked group report stops the parent" partial_run group blocked
check "a recovery collision preserves a blocked reviewer" partial_run collision blocked
check "the status view distinguishes parent failure" partial_run failed incomplete
check "a missing synthesis preserves checkpoints and patch links" partial_run missing incomplete
check "a signal preserves written checkpoints" partial_run signal incomplete

lane_after_blocks() (
  fresh
  SKILLS=(audit-adversarial audit-jit audit-liveness audit-jmm)
  printf 'a\tb\topus\taudit-jit\tblocked\n' >> "$MANIFEST"
  run_claude() {
    echo "$2" >> "$D/calls"
    if [ "$2" = audit-jmm ]; then
      complete_stages
      write_report complete "$REVISION" "$AUDIT_REPORT_PATH"
      printf '%s\n' "$DONE" > "$5"
    else
      printf '%s\n' '{"type":"result","is_error":true,"error":{"code":"cyber_policy"}}' > "$5"
    fi
  }
  run_lane "opus|claude|opus|max" > "$D/run.log" 2>&1; rc=$?
  eq "$rc" 1 && eq "$(cat "$D/calls")" $'audit-adversarial\naudit-liveness\naudit-jmm' &&
    eq "$(run_status opus audit-adversarial)" blocked &&
    eq "$(run_status opus audit-liveness)" blocked &&
    eq "$(run_status opus audit-jmm)" complete || exit 1
  : > "$D/calls"
  run_lane "opus|claude|opus|max" > "$D/run.log" 2>&1; rc=$?
  eq "$rc" 1 && eq "$(cat "$D/calls")" ""
)
check "a lane holds blocked runs and completes later independent work" lane_after_blocks

printf '%s\n' "-- an interrupt or TERM stops the battery --"
for SIG in INT TERM; do
  fresh
  run_claude() { echo "launched $2" >> "$D/calls"; printf '%s\n' "$INIT" > "$5"
                 sh -c 'kill -s "$1" "$PPID"' _ "$SIG"; }
  ( run_lane "opus|claude|opus|max" ) > "$D/run.log" 2>&1; rc=$?
  want=130; [ "$SIG" = TERM ] && want=143
  check "$SIG exits the lane with $want" eq "$rc" "$want"
  check "$SIG starts no later skill" eq "$(cat "$D/calls")" "launched audit-jmm"
  check "$SIG records the run" eq "$(last_status opus audit-jmm)" incomplete
done

printf '%s\n' "-- another skill's report is not a workstream file --"
fresh
printf 'Audit status: complete\n' > "$OUT_ROOT/opus/audit-adversarial-input.md"
: > "$OUT_ROOT/opus/audit-adversarial-input-recovered.md"
check "a sibling skill's report is skipped" eq "$(workstream_artifacts opus audit-adversarial)" ""
check "a sibling skill's report holds nothing" eq "$(run_status opus audit-adversarial)" missing
: > "$OUT_ROOT/opus/audit-adversarial-group1.md"
check "a workstream file is found" \
  eq "$(workstream_artifacts opus audit-adversarial)" "$OUT_ROOT/opus/audit-adversarial-group1.md"
check "a workstream file with no record holds" \
  eq "$(run_status opus audit-adversarial)" unclassified

printf '%s\n' "-- setup and consolidation --"
startup() ( rm -rf "$R/.github"; mkdir -p "$R/.github/scripts"
            [ "$1" = missing ] || cp "$CHECKPOINTS" "$R/.github/scripts"
            "$BASH" "$SCRIPT" --dry-run --skills audit-jmm > "$D/run.log" 2>&1; eq "$?" "$2" )
check "a missing checkpoint script stops the battery at startup" startup missing 1
check "an installed checkpoint script lets it start" startup present 0
supplement_scope() (
  fresh; printf 'Audit status: complete\n' > "$JMM"
  claude() { printf '%s\n' "$*"; }
  consolidate explicit > /dev/null 2>&1
  grep -q -e '-recovered.md report quotes' "$LOG_ROOT"/consolidate.log.*
)
check "consolidation is told that a supplement repeats its run" supplement_scope

printf '%s\n' "-- release --"
fresh
printf 'a\tb\topus\taudit-jmm\tfailed\n' >> "$MANIFEST"
check "a failed run is held" eq "$(run_status opus audit-jmm)" failed
release_runs opus/audit-jmm > /dev/null
check "a released run with no report is dispatchable" eq "$(run_status opus audit-jmm)" missing
printf 'Audit status: complete\n' > "$OUT_ROOT/opus/audit-liveness.md"
printf 'a\tb\topus\taudit-liveness\tunclassified\n' >> "$MANIFEST"
check "a stale row holds a complete report" eq "$(run_status opus audit-liveness)" unclassified
release_runs opus/audit-liveness > /dev/null
check "a released complete report banks" eq "$(run_status opus audit-liveness)" complete
printf 'Audit status: blocked\n' > "$OUT_ROOT/gpt-astra/audit-jmm.md"
release_runs gpt-astra/audit-jmm > /dev/null
check "a blocked report still holds after release" eq "$(run_status gpt-astra audit-jmm)" blocked
rows=$(wc -l < "$MANIFEST" | tr -d ' ')
( release_runs opus/audit-jmm,nolane/audit-jmm ) > /dev/null 2>&1; rc=$?
check "a bad pair releases nothing" eq "$rc/$(wc -l < "$MANIFEST" | tr -d ' ')" "1/$rows"
fresh
printf 'Audit status: complete\n' > "$JMM"
printf 'a\tb\tshared\taudit-consolidated\tblocked\n' >> "$MANIFEST"
DRY_RUN=1
consolidate explicit > "$D/run.log"; rc=$?
check "a blocked consolidation refuses --consolidate" eq "$rc" 1
release_runs shared/audit-consolidated > /dev/null
ln -s ../opus/audit-jmm.md "$OUT_ROOT/gpt-astra/audit-alias.md"
consolidate explicit > "$D/run.log"; rc=$?
check "release lifts the consolidation gate" eq "$rc" 0
check "the dry run counts a report with an alias once" grep -q 'would consolidate 1 reports' "$D/run.log"
check "a dry run writes no inventory" \
  eq "$(find "$LOG_ROOT" -name 'consolidation-sources.tsv.*' | wc -l | tr -d ' ')" 0
printf 'Audit status: blocked\n' > "$OUT_ROOT/gpt-astra/audit-jmm.md"
consolidate > "$D/run.log"
check "a blocked source holds the automatic pass" \
  grep -q 'automatic consolidation held' "$D/run.log"
DRY_RUN=0
consolidate > "$D/run.log"
check "the held consolidation inventories both reports and skips the alias" \
  eq "$(cut -f1 "$LOG_ROOT"/consolidation-sources.tsv.*)" \
    "$(printf 'report\n%s\n%s' "$OUT_ROOT/gpt-astra/audit-jmm.md" "$JMM")"

printf '%s\n' "-- indented metadata --"
rs "indented completion" $'    Audit: x\n    Audit status: complete\n    Date: y' complete
rs "tab-indented completion" $'\tAudit status: complete' complete
printf '    Audit: x\n    Audit status: complete\n\n## Body\nB\n' > "$JMM"
record_report_exit "$JMM" incomplete test
check "a rewrite replaces an indented status line" eq "$(grep -c 'Audit status:' "$JMM")" 1
check "the rewritten status classifies" eq "$(report_status "$JMM")" incomplete

check "no real CLI was called" test ! -e "$D/real-cli"

exit $(( fails > 0 ))
