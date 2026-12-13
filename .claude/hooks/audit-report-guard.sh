#!/usr/bin/env bash
#
# SubagentStop guard for the `auditor` agent.
#
# Phase 4 requires a report file. Auditors have returned findings inline after
# treating a remembered instruction as permission to skip the file. Operational
# notes in agent memory cannot waive that requirement.
#
# Mechanism: when an `auditor` subagent stops, inspect its own transcript for a
# Write/Edit to any .local/audits/**/*.md. If none, block the stop once with a
# corrective message; the auditor then writes the file and the next stop passes.
# Fails OPEN on any tooling/parse problem so it can never wedge a stop.
#
# stdin: SubagentStop hook JSON (agent_type, transcript_path, ...).
set -u

input=$(cat)

# Fail open if jq is unavailable.
command -v jq >/dev/null 2>&1 || exit 0

agent_type=$(printf '%s' "$input" | jq -r '.agent_type // ""' 2>/dev/null)
# Only the auditor is held to the report contract. The SubagentStop matcher
# should already scope this, but re-check so a broader match never blocks
# other agents (Explore, Plan, workflow subagents, ...).
[ "$agent_type" = "auditor" ] || exit 0

# Prefer a subagent-specific transcript field if the runtime provides one.
transcript=$(printf '%s' "$input" | jq -r '.agent_transcript_path // .transcript_path // ""' 2>/dev/null)
{ [ -n "$transcript" ] && [ -f "$transcript" ]; } || exit 0

guard="${TMPDIR:-/tmp}/claude-audit-report-guard.$(basename "$transcript" .jsonl)"

# When a shell orchestrator assigned a destination, that file existing is the whole
# contract, however it was written; this also passes a report written by a heredoc
# rather than the Write tool.
if [ -n "${AUDIT_REPORT_PATH:-}" ] && [ -s "$AUDIT_REPORT_PATH" ]; then
  rm -f "$guard"
  exit 0
fi

# Did the auditor Write/Edit any report file under .local/audits/ this run? Parse each line on
# its own (-R, fromjson?): a strict stream parse stops at the first unparseable line and would
# miss every later Write.
if jq -Rrc 'fromjson? | select(.type=="assistant")
             | (.message.content // empty)
             | (if type=="array" then .[] else empty end)
             | select(.type=="tool_use"
                      and (.name=="Write" or .name=="Edit" or .name=="MultiEdit"))
             | (.input.file_path // empty)' "$transcript" 2>/dev/null \
     | grep -Eq '/\.local/audits/.+\.md$'; then
  rm -f "$guard"
  exit 0
fi

# No report written. Nudge at most once per subagent (keyed on its transcript
# file) so a stubborn/erroring run can't loop forever.
if [ -f "$guard" ]; then
  rm -f "$guard"
  exit 0
fi
: > "$guard"

reason='[audit-report-guard] No audit report write was detected. Phase 4 of auditor.md requires
the full report on disk before you stop. An inline reply or an operational memory note cannot
replace the report or waive that requirement. Use the Write tool to save the report now.

Run printenv AUDIT_REPORT_PATH. If non-empty, use that path even if the directory differs from
your model id. Otherwise use the path assigned by your orchestrator or skill, including any
group, domain or verification suffix. If neither assigned a path, use
.local/audits/<model>/<skill-name>.md per .claude/docs/audit-output.md.
Never overwrite a report you were asked to verify, consolidate or read. If in doubt, add a
-verification or -<group> suffix. Then stop.'

jq -nc --arg r "$reason" '{decision:"block", reason:$r}'
exit 0
