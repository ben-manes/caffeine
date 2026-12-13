#!/usr/bin/env python3
"""
Verification pass for the temporal walker.

Reads the walker's state file, takes the open issues at or above a confidence
threshold, and asks Claude per issue whether the bug witness still applies to
current HEAD code. The report separates surviving findings from witnesses
that need more evidence.

Resumable: skips issues already verified in the verified.json file.
"""

import argparse
import json
import os
import re
import string
import subprocess
import sys
import time
from pathlib import Path

import audit_cli
import audit_paths

DEFAULT_SCOPE = "caffeine/src/main/java/com/github/benmanes/caffeine/cache/"
SCOPE = os.environ.get("WALKER_SCOPE", DEFAULT_SCOPE)
SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parents[2]


_MODULE = audit_paths.derive_module(SCOPE)
REPORTS_DIR = audit_paths.reports_dir(REPO_ROOT, _MODULE)
DEFAULT_STATE = REPORTS_DIR / "state.json"
DEFAULT_VERIFIED = REPORTS_DIR / "verified.json"
DEFAULT_FINDINGS_MD = REPORTS_DIR / "findings.md"
DEFAULT_PROMPT = SCRIPT_DIR / "verify.txt"
DEFAULT_LOG_DIR = REPORTS_DIR / "verify-log"
DEFAULT_DESIGN_DECISIONS = REPO_ROOT / ".claude" / "docs" / "design-decisions.md"
RULINGS = DEFAULT_DESIGN_DECISIONS.with_name("ruled-out.md")
MAX_FILE_CHARS = 300_000
MAX_DESIGN_CHARS = 30_000
MAX_RULING_CHARS = 20_000
MAX_FPS_CHARS = 20_000
MAX_EXTRA_FILES = 3
MAX_GREP_SYMBOLS = 25

CONFIDENCE_RANK = {"high": 3, "med": 2, "low": 1}
VERDICTS = {"still_exists", "implicitly_resolved", "false_positive", "uncertain"}
VERDICT_FIELDS = ("verdict", "explanation", "finding_markdown")
VERDICT_SCHEMA = {
    "type": "object", "additionalProperties": False, "required": list(VERDICT_FIELDS),
    "properties": {
        "verdict": {"enum": sorted(VERDICTS)},
        "explanation": {"type": "string", "minLength": 1},
        "finding_markdown": {"type": "string"},
    },
}
FINDING_SECTIONS = ("Summary", "Code with bug", "Explanation", "Recommended fix")

# Symbols too generic to be useful keywords for relocating moved code.
COMMON_JAVA_SYMBOLS = frozenset({
    "True", "False", "None", "Object", "String", "Override", "Nullable",
    "boolean", "double", "long", "void", "List", "Map", "Set",
})


# --------------------------------------------------------------------------
# Issue selection
# --------------------------------------------------------------------------

def select_open(state: dict, min_conf: str) -> list[dict]:
    """Return open issues at or above the confidence threshold, sorted by
    (confidence desc, times_touched desc, first_seen_date asc)."""
    threshold = CONFIDENCE_RANK[min_conf]
    out = [
        issue for issue in state["issues"].values()
        if issue["status"] == "open"
        and CONFIDENCE_RANK.get(issue.get("confidence", "med"), 2) >= threshold
    ]
    out.sort(key=lambda i: (
        -CONFIDENCE_RANK.get(i.get("confidence", "med"), 2),
        -(i.get("times_touched") or 0),
        i.get("first_seen_date", ""),
    ))
    return out


# --------------------------------------------------------------------------
# Prompt rendering
# --------------------------------------------------------------------------

def read_file_bounded(path: Path) -> str:
    try:
        text = path.read_text()
    except FileNotFoundError:
        return ""
    return truncate_to(text, MAX_FILE_CHARS, "source")


def render_history(issue: dict) -> str:
    lines = []
    for h in issue.get("history", []):
        sha = h.get("commit", "")[:8]
        action = h.get("action", "")
        note = h.get("note", "")
        lines.append(f"- {sha} {action}: {note}" if note else f"- {sha} {action}")
    return "\n".join(lines)


def introducing_commit_message(sha: str) -> str:
    """Fetch the full commit body for the introducing SHA so the verifier
    can read intent (e.g., "passes the X.Y TCK", "fixes #NNN") that the
    walker saw but didn't preserve in history notes. Returns "" on failure
    so verification proceeds without it rather than aborting."""
    if not sha:
        return ""
    try:
        out = subprocess.run(
            ["git", "show", "-s", "--format=%B", sha],
            cwd=str(REPO_ROOT), capture_output=True, text=True, timeout=10,
        )
        return out.stdout.rstrip() if out.returncode == 0 else ""
    except subprocess.SubprocessError:
        return ""


def render_issue_block(issue: dict) -> str:
    return json.dumps({
        "id": issue["id"],
        "description": issue["description"],
        "files": issue["files"],
        "first_seen_commit": issue["first_seen_commit"],
        "first_seen_date": issue["first_seen_date"],
        "confidence": issue["confidence"],
        "pattern_match": issue.get("pattern_match"),
        "bug_witness": issue["bug_witness"],
        "times_touched": issue.get("times_touched", 0),
    }, indent=2)


def issue_symbols(issue: dict) -> set[str]:
    """Distinctive Java symbols in the description and witness."""
    text = issue.get("description", "") + " " + issue.get("bug_witness", "")
    symbols: set[str] = set()
    for m in re.finditer(r"[A-Za-z_][A-Za-z0-9_]{4,}", text):
        sym = m.group(0)
        if sym in COMMON_JAVA_SYMBOLS:
            continue
        # Distinctive: starts uppercase (class/Type), contains underscore
        # (CONSTANT), or has a non-leading uppercase (camelCase method).
        if sym[0].isupper() or "_" in sym or any(c.isupper() for c in sym[1:]):
            symbols.add(sym)
    return symbols


def grep_keywords(issue: dict) -> list[str]:
    """Rank possible locations of moved code by the number of matching symbols."""
    symbols = issue_symbols(issue)
    if not symbols:
        return []

    scope = REPO_ROOT / SCOPE
    if not scope.exists():
        return []

    file_scores: dict[str, int] = {}
    for sym in list(symbols)[:MAX_GREP_SYMBOLS]:
        try:
            result = subprocess.run(
                ["grep", "-l", "-w", sym, "-r", str(scope)],
                capture_output=True, text=True, timeout=15,
            )
        except subprocess.SubprocessError:
            continue
        for line in set(result.stdout.strip().split("\n")):
            if line.endswith(".java"):
                file_scores[line] = file_scores.get(line, 0) + 1

    return [path for path, _ in sorted(
        file_scores.items(), key=lambda kv: (-kv[1], kv[0])
    )]


def render_code_block(issue: dict) -> str:
    """Build the CURRENT CODE block: the issue's tracked files plus up to
    MAX_EXTRA_FILES additional files that match the issue's keywords (in case
    the affected code has been moved/renamed)."""
    listed: dict[Path, str] = {}
    for f in issue["files"]:
        # Walker paths are scope-relative, including nested packages. Older
        # reports may still give a repository-relative path.
        path = REPO_ROOT / SCOPE / f
        if "/" in f and not path.exists():
            path = REPO_ROOT / f
        listed[path] = "issue's tracked file"

    extras = [path for path in map(Path, grep_keywords(issue)) if path not in listed]
    for path in extras[:MAX_EXTRA_FILES]:
        listed[path] = "keyword match, check for relocated code"

    chunks = []
    has_source = False
    for path, label in listed.items():
        source = read_file_bounded(path)
        if source.strip():
            has_source = True
        else:
            source = "[FILE MISSING OR EMPTY]"
        chunks.append(f"=== {path.relative_to(REPO_ROOT)} ({label}) ===\n{source}")
    return "\n\n".join(chunks) if has_source else ""


def ruling_excerpt(text: str, issue: dict) -> str:
    """Include standing principles and matching entries from this module's bullet lists."""
    module = SCOPE.split("/", 1)[0]
    headings = {
        "caffeine": ("Core", "Async", "Performance", "Code generation", "Serialization"),
        "guava": ("guava adapter",),
    }.get(module, (module,))
    parts = re.split(r"(?m)^## (.+)$", text)
    sections = dict(zip(parts[1::2], parts[2::2]))
    principles = sections.get("Standing principles", "").strip()
    excerpt = truncate_to(principles, MAX_RULING_CHARS, "Standing principles")
    symbols = issue_symbols(issue) | {Path(f).stem for f in issue["files"]}
    matches = []
    for heading in headings:
        for entry in re.split(r"(?m)^- ", sections.get(heading, ""))[1:]:
            # A subheading at the end introduces the next list.
            entry = entry.split("\n\n**", 1)[0].strip()
            score = len(symbols.intersection(re.findall(r"\w+", entry)))
            if score:
                matches.append((score, f"\n\n[{heading}] {entry}"))
    for _, entry in sorted(matches, key=lambda m: -m[0]):
        if len(excerpt) + len(entry) <= MAX_RULING_CHARS:
            excerpt += entry
    return excerpt


def render_prompt(template: string.Template, issue: dict,
                  design_excerpt: str, fps_excerpt: str, rulings: str) -> str | None:
    code = render_code_block(issue)
    if not code:
        return None
    return template.substitute(
        issue_block=render_issue_block(issue),
        history_block=render_history(issue),
        introducing_commit_message=(
            introducing_commit_message(issue.get("first_seen_commit", ""))
            or "[introducing commit message unavailable]"
        ),
        code_block=code,
        design_decisions=design_excerpt,
        rulings=ruling_excerpt(rulings, issue),
        known_fps=fps_excerpt,
    )


# --------------------------------------------------------------------------
# Claude CLI
# --------------------------------------------------------------------------

def call_claude(prompt: str, model: str | None, effort: str | None,
                log_dir: Path, iid: str) -> dict:
    log_dir.mkdir(parents=True, exist_ok=True)
    cmd = ["claude", "-p", "--safe-mode"]
    if model is not None:
        cmd += ["--model", model]
    if effort is not None:
        cmd += ["--effort", effort]
    cmd += [
        "--no-session-persistence",
        "--tools", "",
        "--disable-slash-commands",
        "--output-format", "json",
        "--json-schema", json.dumps(VERDICT_SCHEMA),
    ]
    proc = subprocess.run(
        cmd, input=prompt, capture_output=True, text=True, timeout=1800,
    )
    result = audit_cli.structured_output(proc, log_dir / f"{iid}.raw.json")
    validate_verdict(result)
    return result


def validate_verdict(result: dict) -> None:
    """Check the verdict and report body before the result can be cached."""
    # Reject unpaired surrogates before caching text that the report cannot write.
    json.dumps(result, ensure_ascii=False).encode("utf-8")
    if result.keys() != set(VERDICT_FIELDS):
        raise ValueError(f"Expected exactly {', '.join(VERDICT_FIELDS)}")
    if not isinstance(result["verdict"], str) or result["verdict"] not in VERDICTS:
        raise ValueError(f"Unknown verifier verdict: {result['verdict']!r}")
    explanation = result["explanation"]
    if not isinstance(explanation, str) or not explanation.strip():
        raise ValueError("Missing verdict explanation")
    body = result["finding_markdown"]
    if not isinstance(body, str):
        raise ValueError("finding_markdown must be a string")
    if result["verdict"] != "still_exists":
        if body:
            raise ValueError("Only still_exists can include finding_markdown")
        return
    # The report supplies its own title and file grouping. A model-supplied
    # title must not become another finding or a top-level report heading.
    body = body.strip()
    title, _, rest = body.partition("\n")
    if title.strip() != "### Summary" and rest.lstrip().startswith("### Summary"):
        if re.sub(r"^#{1,6}\s+", "", title).strip() in FINDING_SECTIONS:
            raise ValueError("Unexpected finding section before Summary")
        body = rest.lstrip()
    sections = re.split(r"(?m)^### (.+)$", body)
    if (sections[0] or tuple(s.strip() for s in sections[1::2]) != FINDING_SECTIONS
            or any(not s.strip() for s in sections[2::2])):
        raise ValueError("Expected all four nonempty finding sections in order")
    result["finding_markdown"] = body


# --------------------------------------------------------------------------
# Output
# --------------------------------------------------------------------------

def save_verified(verified: dict, path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".json.tmp")
    tmp.write_text(json.dumps(verified, indent=2))
    tmp.replace(path)


def write_findings_markdown(verified: dict, path: Path, state: dict,
                            blocked_issue: str | None = None) -> None:
    by_file: dict[str, list] = {}
    uncertain = []
    for iid, rec in verified.items():
        if rec.get("verdict") == "uncertain":
            uncertain.append((iid, state["issues"][iid], rec))
            continue
        if rec.get("verdict") != "still_exists":
            continue
        issue = state["issues"][iid]
        files_key = ", ".join(issue["files"]) or "(unknown)"
        by_file.setdefault(files_key, []).append((iid, issue, rec))

    lines = ["# Temporal walker findings (HEAD-verified)\n"]
    total = sum(len(v) for v in by_file.values())
    errored = sum(1 for v in verified.values() if v.get("verdict") == "error")
    if blocked_issue:
        lines.append(f"> **PROVISIONAL — BLOCKED** at issue `{blocked_issue}` after a CLI refusal.\n")
    elif errored:
        lines.append(
            f"> ⚠️ **PROVISIONAL — {errored} issue(s) still unverified** "
            f"(verdict=error). Re-run verify.py to retry these errors.\n"
        )
    lines.append(
        f"**{total}** verified surviving findings across "
        f"**{len(by_file)}** file group(s). **{len(uncertain)}** uncertain. "
        f"Generated from {state['stats']['commits_processed']} walked commits, "
        f"{state['stats']['issues_open']} open at walk completion.\n\n---\n"
    )

    for files_key in sorted(by_file):
        lines.append(f"## {files_key}\n")
        for iid, issue, rec in by_file[files_key]:
            lines.append(f"### [{iid}] {issue['description'][:120]}\n")
            lines.append(f"- **Confidence:** {issue['confidence']}")
            lines.append(f"- **Pattern:** {issue.get('pattern_match') or 'novel'}")
            lines.append(
                f"- **First seen:** `{issue['first_seen_commit'][:8]}` "
                f"({issue['first_seen_date'][:10]})"
            )
            lines.append(
                f"- **Times touched without resolution:** "
                f"{issue.get('times_touched', 0)}\n"
            )
            lines.append(rec.get("finding_markdown", "").strip())
            lines.append("\n#### Lineage")
            lines.append(render_history(issue))
            lines.append("\n---\n")
    if uncertain:
        lines.append("## Uncertain — evidence needed\n")
        for iid, issue, rec in uncertain:
            lines.append(f"### Uncertain [{iid}] {issue['description'][:120]}\n")
            lines.append(f"- **Tracked files:** {', '.join(issue['files']) or '(unknown)'}")
            lines.append(f"- **Witness:** {issue['bug_witness']}")
            lines.append(f"- **Missing evidence:** {rec['explanation']}\n")
            lines.append("#### Lineage")
            lines.append(render_history(issue))
            lines.append("\n---\n")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes("\n".join(lines).encode("utf-8"))


# --------------------------------------------------------------------------
# Main
# --------------------------------------------------------------------------

def truncate_to(text: str, limit: int, label: str) -> str:
    if len(text) > limit:
        return text[:limit] + f"\n[{label} truncated to {limit} characters]"
    return text


def main() -> None:
    # Line-buffer stdout so progress is visible live when redirected to a file
    # (block buffering otherwise holds all output until the process exits).
    sys.stdout.reconfigure(line_buffering=True)
    parser = argparse.ArgumentParser(
        description="Verify temporal-walker findings against current HEAD code.")
    parser.add_argument("--state", type=Path, default=DEFAULT_STATE)
    parser.add_argument("--verified", type=Path, default=DEFAULT_VERIFIED)
    parser.add_argument("--findings", type=Path, default=DEFAULT_FINDINGS_MD)
    parser.add_argument("--prompt", type=Path, default=DEFAULT_PROMPT)
    parser.add_argument("--log-dir", type=Path, default=DEFAULT_LOG_DIR)
    parser.add_argument(
        "--run-name", default=None,
        help="Verify a walk variant created with walker.py --run-name <name>: "
             "derives state-<name>.json / verified-<name>.json / "
             "findings-<name>.md / verify-log-<name>/ inside the module "
             "reports dir. Explicit path flags still win.")
    parser.add_argument(
        "--model", default=None,
        help="Claude model alias or full ID. If omitted, the verifier's "
             "CLI resolves its own default. Pass --model and --effort to both stages.")
    parser.add_argument(
        "--effort", default=None,
        choices=["low", "medium", "high", "xhigh", "max"],
        help="Reasoning effort level for the verifier model.")
    parser.add_argument(
        "--min-confidence", choices=["high", "med", "low"], default="low",
        help="Verify survivors at or above this confidence. Defaults to 'low' "
             "(verify every survivor): introduction-time confidence is an "
             "unreliable gate -- real bugs are routinely flagged 'low' while "
             "resolved/false-positive concerns score 'high' -- and the survivor "
             "set is small. Raise it only to triage verification cost.")
    parser.add_argument("--max-issues", type=int, default=None)
    parser.add_argument(
        "--design-decisions", type=Path, default=DEFAULT_DESIGN_DECISIONS,
        help="Path to the design decisions used to check the witness.")
    parser.add_argument(
        "--known-fps", type=Path,
        help="Optional file of reviewed false positives and their reasons. "
             "No file is loaded by default.")
    args = parser.parse_args()

    # Variant isolation: mirror walker.py's --run-name path derivation so a
    # variant's findings don't overwrite the main walk's. Explicit flags win.
    if args.run_name:
        if args.state == DEFAULT_STATE:
            args.state = REPORTS_DIR / f"state-{args.run_name}.json"
        if args.verified == DEFAULT_VERIFIED:
            args.verified = REPORTS_DIR / f"verified-{args.run_name}.json"
        if args.findings == DEFAULT_FINDINGS_MD:
            args.findings = REPORTS_DIR / f"findings-{args.run_name}.md"
        if args.log_dir == DEFAULT_LOG_DIR:
            args.log_dir = REPORTS_DIR / f"verify-log-{args.run_name}"

    if not args.state.exists():
        sys.exit(f"No state file at {args.state}. Run walker.py first.")

    audit_cli.stop_if_blocked(args.state)
    state = json.loads(args.state.read_text())
    issues = select_open(state, args.min_confidence)
    print(f"Open issues at confidence >= {args.min_confidence}: {len(issues)}")

    verified: dict = {}
    if args.verified.exists():
        verified = json.loads(args.verified.read_text())
        print(f"Resuming: {len(verified)} already verified")

    template = string.Template(args.prompt.read_text())
    rulings = RULINGS.read_text()
    design_excerpt = truncate_to(
        args.design_decisions.read_text() if args.design_decisions.exists() else "",
        MAX_DESIGN_CHARS, "design-decisions",
    )
    fps_excerpt = ""
    if args.known_fps is not None:
        try:
            fps_excerpt = truncate_to(args.known_fps.read_text(), MAX_FPS_CHARS, "known-fps")
        except (OSError, UnicodeError) as e:
            parser.error(f"--known-fps: {e}")

    processed = 0
    for issue in issues:
        if args.max_issues and processed >= args.max_issues:
            break
        iid = issue["id"]
        # Skip already-verified issues, but retry ones that previously errored:
        # transient parse/CLI failures are common and usually succeed on retry,
        # so they must not be permanently skipped on resume.
        if (iid in verified) and (verified[iid].get("verdict") != "error"):
            continue

        result = last_error = None
        for attempt in range(2):
            try:
                t0 = time.time()
                prompt = render_prompt(template, issue, design_excerpt, fps_excerpt, rulings)
                if prompt is None:
                    result = {
                        "verdict": "uncertain",
                        "explanation": "No current source located. Find the implementation "
                                       "or the change that removed the failure path.",
                        "finding_markdown": "",
                    }
                else:
                    result = call_claude(prompt, args.model, args.effort, args.log_dir, iid)
                break
            except audit_cli.Refusal as e:
                try:
                    write_findings_markdown(verified, args.findings, state, blocked_issue=iid)
                except Exception as report_error:
                    print(f"Could not write partial report: {report_error}", file=sys.stderr)
                audit_cli.stop_if_blocked(args.state, e)
            except Exception as e:
                last_error = e
                print(f"  [{iid}] attempt {attempt + 1} failed: {e}", file=sys.stderr)

        if result is not None:
            elapsed = time.time() - t0
            verified[iid] = result
            save_verified(verified, args.verified)
            verdict = result.get("verdict", "?")
            desc = issue["description"][:60]
            print(f"  [{iid}] {verdict:<22} ({elapsed:.0f}s) {desc}")
            processed += 1
        else:
            print(f"  [{iid}] ERROR after retry: {last_error}", file=sys.stderr)
            verified[iid] = {
                "verdict": "error", "explanation": str(last_error),
                "finding_markdown": "",
            }
            save_verified(verified, args.verified)

    write_findings_markdown(verified, args.findings, state)
    surviving = sum(1 for v in verified.values()
                    if v.get("verdict") == "still_exists")
    uncertain = sum(1 for v in verified.values() if v.get("verdict") == "uncertain")
    errored = sum(1 for v in verified.values()
                  if v.get("verdict") == "error")
    print(f"\nVerification: surviving={surviving} uncertain={uncertain} errors={errored}")
    if errored:
        print("⚠️  INCOMPLETE VERIFY: counts are PROVISIONAL. "
              "Re-run verify.py to retry the errored issues.")
    print(f"Markdown report: {args.findings}")
    if errored:
        # Exit non-zero so callers (run.py battery, CI) can distinguish a
        # complete verify from an interrupted one rather than trusting the
        # printed count. Errored issues are retried on the next resume.
        sys.exit(3)


if __name__ == "__main__":
    main()
