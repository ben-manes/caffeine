#!/usr/bin/env python3
"""
Orchestrator for the temporal-walk battery.

Runs a selected set of walk variants SEQUENTIALLY (walk + verify each), then
aggregates every findings-<name>.md into one findings-ALL.md. This is the
"don't-forget" entry point: one resumable command runs the whole battery and
reports on everything, so the variants can't be left un-run.

Each variant is isolated by walker.py's --run-name (disjoint
state-/log-/worktree-<name>), so a re-run resumes cleanly and nothing clobbers
the others. Variants are independent; if one errors mid-walk the orchestrator
records it, skips its verify, and continues. An explicit refusal stops the
battery. Any failed variant makes the combined report provisional and the
battery exit nonzero.

  # Set WALK_MODEL and WALK_EFFORT to the requested values and reuse them on resume.
  walk_flags=(--model "${WALK_MODEL:?}" --effort "${WALK_EFFORT:?}")
  python3 run.py --all "${walk_flags[@]}"
  python3 run.py --variants fix-audit,lens-sibling,invariants "${walk_flags[@]}"
  python3 run.py --variants fix-audit --max-commits 30 "${walk_flags[@]}"

  # Just regenerate findings-ALL.md from existing per-variant findings:
  python3 run.py --all --report-only
"""

import argparse
import json
import os
import subprocess
import sys
from collections import Counter
from pathlib import Path

import audit_cli
import audit_paths

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parents[2]
MAIN_SCOPE = "caffeine/src/main/java/com/github/benmanes/caffeine/cache/"
TEST_SCOPE = "caffeine/src/test/java/com/github/benmanes/caffeine/cache/"
FIX_GREP = "fix|bug|regression|NPE|race|leak|incorrect|wrong|revert"


# name -> (prompt, scope, grep, description). Order is the run order.
VARIANTS: dict[str, tuple[str, str, str | None, str]] = {
    "main":          ("per-commit.txt",       MAIN_SCOPE, None,     "Broad bug hunt (the default walk)"),
    "fix-audit":     ("fix-audit.txt",        MAIN_SCOPE, FIX_GREP, "Fix-commit completeness (incomplete / unfixed sibling / recurrence)"),
    "lens-sibling":  ("lens-sibling.txt",     MAIN_SCOPE, None,     "Sibling parity (change in A not mirrored to B)"),
    "lens-deletion": ("lens-deletion.txt",    MAIN_SCOPE, None,     "Chesterton's Fence (removed guard/branch/precondition)"),
    "lens-intent":   ("lens-intent.txt",      MAIN_SCOPE, None,     "Intent vs effect (message vs actual diff)"),
    "invariants":    ("invariant-ledger.txt", MAIN_SCOPE, None,     "Invariant ledger (distant-commit violations)"),
    "coverage":      ("test-walk.txt",        TEST_SCOPE, None,     "Test coverage regressions (weakened assertions / dropped cases)"),
}
COMBINED_NAME = "findings-ALL.md"


def reports_dir(scope: str) -> Path:
    return audit_paths.reports_dir(REPO_ROOT, audit_paths.derive_module(scope))


def findings_path(name: str, scope: str) -> Path:
    return reports_dir(scope) / f"findings-{name}.md"


def env_for(scope: str) -> dict:
    env = dict(os.environ)
    env["WALKER_SCOPE"] = scope
    return env


def run_step(cmd: list[str], env: dict) -> int:
    print(f"\n$ {' '.join(cmd)}", flush=True)
    return subprocess.run(cmd, env=env, cwd=str(REPO_ROOT)).returncode


def run_variant(name: str, args) -> tuple[str, int]:
    """Return the last step attempted and its exit code."""
    prompt, scope, grep, _ = VARIANTS[name]
    env = env_for(scope)
    prompt_path = str(SCRIPT_DIR / prompt)

    flags = ["--model", args.model, "--effort", args.effort]
    walk = [sys.executable, str(SCRIPT_DIR / "walker.py"),
            "--prompt", prompt_path, "--run-name", name, *flags]
    if grep:
        walk += ["--grep", grep]
    if args.max_commits:
        walk += ["--max-commits", str(args.max_commits)]

    rc = run_step(walk, env)
    if rc != 0:
        return "walk", rc

    verify = [sys.executable, str(SCRIPT_DIR / "verify.py"), "--run-name", name, *flags]
    return "verify", run_step(verify, env)


def status(step: str, rc: int) -> str:
    if step == "skipped":
        return "skipped after a CLI refusal"
    if rc == audit_cli.BLOCKED:
        return f"BLOCKED during {step} — see the refusal checkpoint"
    if step == "walk":
        return f"WALK EXITED rc={rc} (state preserved; re-run to resume) — verify skipped"
    return f"verify exited rc={rc}" if rc else "ok"


def verdict_counts(name: str, scope: str, report: str) -> Counter:
    """Count saved verdicts, with a fallback for archived Markdown-only reports."""
    path = reports_dir(scope) / f"verified-{name}.json"
    if path.exists():
        try:
            verified = json.loads(path.read_text())
        except (OSError, ValueError) as e:
            print(f"Cannot read {path}, using report counts: {e}", file=sys.stderr)
        else:
            return Counter(rec.get("verdict") for rec in verified.values()
                           if isinstance(rec, dict))
    if not report:
        return Counter()
    findings, _, uncertain = report.partition("\n## Uncertain — evidence needed\n")
    counts = Counter(still_exists=sum(s.startswith("### [") for s in findings.splitlines()),
                     uncertain=sum(s.startswith("### Uncertain [") for s in uncertain.splitlines()))
    for line in findings.splitlines():
        if line.startswith("> ⚠️ **PROVISIONAL — "):
            number = line.removeprefix("> ⚠️ **PROVISIONAL — ").split(" ", 1)[0]
            if number.isdigit():
                counts["error"] = int(number)
    return counts


def aggregate(selected: list[str], failures: dict[str, tuple[str, int]] | None = None) -> None:
    """Combine reports, excluding stale results when a variant could not finish."""
    out_dir = reports_dir(MAIN_SCOPE)
    out_dir.mkdir(parents=True, exist_ok=True)
    out = out_dir / COMBINED_NAME

    lines = ["# Temporal-walk battery — combined findings\n",
             "| variant | surviving | uncertain | errors | description |",
             "|---|---:|---:|---:|---|"]
    if failures is None:
        lines.insert(1, "> Saved reports only. No checks for freshness were run.\n")
    elif failures:
        lines.insert(1, "> PROVISIONAL — at least one variant did not finish. "
                     "Only current results, including partial verifier reports, count toward totals.\n")
    bodies = []
    totals = Counter()
    nrun = 0
    print("\n" + "=" * 60)
    print("BATTERY SUMMARY")
    for name in selected:
        _, scope, _, desc = VARIANTS[name]
        fp = findings_path(name, scope)
        header = f"# {name} — {desc}\n"
        if failures and name in failures:
            failure = failures[name]
            detail = status(*failure)
            # verify.py writes the current partial report before exiting 3.
            # Other failures may leave files from an earlier run.
            if failure != ("verify", 3):
                lines.append(f"| `{name}` | — | — | — | {detail} |")
                bodies.append(header + "\n" + detail + "\n")
                continue
            desc += f" ({detail}, partial)"
        report = fp.read_text() if fp.exists() else ""
        counts = verdict_counts(name, scope, report)
        totals.update(counts)
        if report:
            bodies.append(header + "\n" + report)
        else:
            bodies.append(header + f"\n_(No findings-{name}.md available.)_\n")
        if not report and not counts:
            lines.append(f"| `{name}` | — | — | — | {desc} |")
            print(f"  {name:14} no report")
            continue
        nrun += 1
        n, uncertain, errors = counts["still_exists"], counts["uncertain"], counts["error"]
        lines.append(f"| `{name}` | {n} | {uncertain} | {errors} | {desc} |")
        print(f"  {name:14} surviving={n} uncertain={uncertain} errors={errors}  {desc}")

    lines.append(f"\n**{totals['still_exists']}** surviving findings and "
                 f"**{totals['uncertain']}** uncertain across {nrun} run variant(s).")
    if totals["error"]:
        lines.append(
            f"\n> ⚠️ **{totals['error']} verification error(s)**. Counts for affected "
            f"variants are PROVISIONAL. Re-run verification to retry errors.")
        print(f"\n⚠️  {totals['error']} verification error(s). Counts are provisional.")
    lines.append("\n---\n")
    lines.append("\n\n---\n\n".join(bodies))
    out.write_text("\n".join(lines))

    print(f"\nCombined report: {out}")


def main() -> None:
    sys.stdout.reconfigure(line_buffering=True)
    p = argparse.ArgumentParser(description="Run the temporal-walk variant battery.")
    g = p.add_mutually_exclusive_group()
    g.add_argument("--all", action="store_true", help="Run every variant.")
    g.add_argument("--variants", help="Comma-separated subset, e.g. "
                   "fix-audit,lens-sibling,invariants.")
    p.add_argument("--model", default=None,
                   help="Model for both stages. Required to start or resume a battery.")
    p.add_argument("--effort", default=None,
                   choices=["low", "medium", "high", "xhigh", "max"],
                   help="Effort for both stages. Required to start or resume a battery.")
    p.add_argument("--max-commits", type=int, default=None,
                   help="Cap commits per variant this run (chunked / QA slices).")
    p.add_argument("--report-only", action="store_true",
                   help="Skip walks; just regenerate the combined report.")
    p.add_argument("--list", action="store_true", help="List variants and exit.")
    args = p.parse_args()

    if args.list:
        for name, (_, scope, grep, desc) in VARIANTS.items():
            tag = "test" if scope == TEST_SCOPE else ("grep" if grep else "main")
            print(f"  {name:14} [{tag:4}] {desc}")
        return

    if not args.all and not args.variants:
        p.error("one of --all / --variants / --list is required")

    selected = list(VARIANTS) if args.all else [
        s.strip() for s in args.variants.split(",") if s.strip()]
    unknown = [s for s in selected if s not in VARIANTS]
    if unknown:
        sys.exit(f"Unknown variant(s): {', '.join(unknown)}. "
                 f"Known: {', '.join(VARIANTS)}")

    if args.report_only:
        aggregate(selected)
        return

    if not (args.model and args.model.strip() and args.effort):
        p.error("running a battery requires --model and --effort")

    results = {}
    for i, name in enumerate(selected, 1):
        print(f"\n{'#' * 60}\n# [{i}/{len(selected)}] variant: {name}\n{'#' * 60}")
        results[name] = run_variant(name, args)
        if results[name][1] == audit_cli.BLOCKED:
            for remaining in selected[i:]:
                results.setdefault(remaining, ("skipped", audit_cli.BLOCKED))
            break
    print("\nPer-variant status:")
    for name, result in results.items():
        print(f"  {name:14} {status(*result)}")

    failures = {name: result for name, result in results.items() if result[1] != 0}
    aggregate(selected, failures)
    if any(rc == audit_cli.BLOCKED for _, rc in failures.values()):
        sys.exit(audit_cli.BLOCKED)
    if failures:
        sys.exit(1)


if __name__ == "__main__":
    main()
