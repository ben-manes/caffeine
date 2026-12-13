"""Offline checks for temporal verification, resumption and reporting."""

import contextlib
import io
import importlib.util
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import verify
import walker

# The climber tools also import a module named run in the same test process.
spec = importlib.util.spec_from_file_location("temporal_run", HERE / "run.py")
run = importlib.util.module_from_spec(spec)
spec.loader.exec_module(run)


class VerifyTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.issue = dict(id="one", status="open", confidence="high", files=["Cache.java"],
                          first_seen_date="2026-01-01", first_seen_commit="",
                          description="refreshIfNeeded", bug_witness="stale reload")
        self.state = dict(issues={"one": self.issue},
                          stats=dict(commits_processed=1, issues_open=1))
        self.verified = self.root / "verified.json"
        self.report = self.root / "findings.md"
        self.cli = mock.Mock(return_value=self.reply("false_positive", "Matches the contract"))

    @staticmethod
    def reply(verdict, explanation, body=""):
        result = dict(verdict=verdict, explanation=explanation, finding_markdown=body)
        return subprocess.CompletedProcess([], 0, json.dumps({"structured_output": result}))

    def invoke(self, *args):
        (self.root / "state.json").write_text(json.dumps(self.state))
        argv = ["verify.py", "--state", str(self.root / "state.json"),
                "--verified", str(self.verified), "--findings", str(self.report),
                "--log-dir", str(self.root / "logs"), *args]
        with (mock.patch.object(sys, "argv", argv), mock.patch.object(sys, "stdout"),
              mock.patch.object(verify, "grep_keywords", return_value=[]),
              mock.patch.object(subprocess, "run", self.cli)):
            verify.main()
        if self.cli.called:
            return self.cli.call_args.kwargs["input"]

    def test_inner_session_uses_safe_mode_without_tools(self):
        with mock.patch.object(verify, "render_code_block", return_value="source"):
            self.invoke()
        cmd = self.cli.call_args.args[0]
        self.assertIn("--safe-mode", cmd)
        self.assertEqual(cmd[cmd.index("--tools") + 1], "")
        self.assertEqual(json.loads(cmd[cmd.index("--json-schema") + 1]), verify.VERDICT_SCHEMA)
        self.assertEqual(set(verify.VERDICT_SCHEMA["properties"]["verdict"]["enum"]),
                         verify.VERDICTS)

    def test_battery_requires_model_and_effort_only_for_dispatch(self):
        for flags in ([], ["--model", "fixture"], ["--effort", "high"],
                      ["--model", " ", "--effort", "high"]):
            with (self.subTest(flags=flags),
                  mock.patch.object(sys, "argv", ["run.py", "--all", *flags]),
                  mock.patch.object(sys, "stdout"), mock.patch.object(sys, "stderr"),
                  mock.patch.object(run, "run_variant", return_value=("verify", 0)) as dispatch,
                  mock.patch.object(run, "aggregate") as aggregate):
                with self.assertRaises(SystemExit) as error:
                    run.main()
                self.assertEqual(error.exception.code, 2)
                dispatch.assert_not_called()
                aggregate.assert_not_called()

        for args in (["--list"], ["--variants", "main", "--report-only"]):
            with (mock.patch.object(sys, "argv", ["run.py", *args]),
                  mock.patch.object(sys, "stdout"),
                  mock.patch.object(run, "run_variant") as dispatch,
                  mock.patch.object(run, "aggregate")):
                run.main()
            dispatch.assert_not_called()

    def test_battery_and_drivers_forward_model_and_effort(self):
        options = ["--model", "fixture-model", "--effort", "high"]
        argv = ["run.py", "--variants", "main", *options]
        with (mock.patch.object(sys, "argv", argv), mock.patch.object(sys, "stdout"),
              mock.patch.object(run, "run_step", return_value=0) as step,
              mock.patch.object(run, "aggregate")):
            run.main()
        walk, check = [call.args[0] for call in step.call_args_list]
        self.assertEqual([Path(cmd[1]).name for cmd in (walk, check)], ["walker.py", "verify.py"])

        delta = {"resolved": [], "modified": [], "new": []}
        reply = subprocess.CompletedProcess([], 0, json.dumps({"structured_output": delta}))
        with mock.patch.object(subprocess, "run", return_value=reply) as cli:
            walker.call_claude("diff", "fixture-model", "high", self.root, "first", self.root,
                               walker.SNAPSHOT_TOOLS, walker.response_schema("per-commit.txt"))
        with mock.patch.object(verify, "render_code_block", return_value="source"):
            self.invoke(*options)
        for cmd in (walk, check, cli.call_args.args[0], self.cli.call_args.args[0]):
            for flag, value in (("--model", "fixture-model"), ("--effort", "high")):
                self.assertEqual(cmd.count(flag), 1)
                self.assertEqual(cmd[cmd.index(flag) + 1], value)

    def test_default_ignores_project_memory(self):
        encoded = str(verify.REPO_ROOT).replace("/", "-")
        memory = self.root / ".claude" / "projects" / encoded / "memory"
        memory.mkdir(parents=True)
        (memory / "cross_model_audit_results.md").write_text("deferred issue marker")
        with (mock.patch.object(Path, "home", return_value=self.root),
              mock.patch.object(verify, "render_code_block", return_value="source")):
            prompt = self.invoke()
        self.assertNotIn("deferred issue marker", prompt)

    def test_explicit_notes_supplement_project_references(self):
        notes = self.root / "reviewed notes.md"
        notes.write_text("explicit reason and scope")
        design = self.root / "design.md"
        design.write_text("design decision marker")
        rulings = self.root / "ruled-out.md"
        rulings.write_text("## Standing principles\nshared rule\n"
                           "## Core\n- refreshIfNeeded on a retired node\n")
        with (mock.patch.object(verify, "SCOPE", "caffeine/src/test/java/"),
              mock.patch.object(verify, "render_code_block", return_value="source"),
              mock.patch.object(verify, "RULINGS", rulings)):
            prompt = self.invoke("--known-fps", str(notes), "--design-decisions", str(design))
        self.assertIn("explicit reason and scope", prompt)
        self.assertIn("design decision marker", prompt)
        self.assertIn("shared rule", prompt)
        self.assertIn("refreshIfNeeded on a retired node", prompt)

    def test_missing_explicit_notes_fail_before_verification(self):
        with (mock.patch.object(sys, "stderr"), self.assertRaises(SystemExit) as error):
            self.invoke("--known-fps", str(self.root / "missing.md"))
        self.assertEqual(error.exception.code, 2)
        self.cli.assert_not_called()
        self.assertFalse(self.verified.exists())

    def test_invalid_explanation_is_corrected_before_caching(self):
        self.cli.side_effect = [self.reply("uncertain", "incomplete \ud800"),
                                self.reply("uncertain", "check the loader \U0001f50d")]
        with (mock.patch.object(verify, "render_code_block", return_value="source"),
              mock.patch.object(sys, "stderr")):
            self.invoke()
            self.invoke()
        self.assertEqual(self.cli.call_count, 2)
        self.assertIn("check the loader \U0001f50d", self.report.read_text())

    def test_unencodable_history_preserves_the_previous_report(self):
        self.report.write_text("previous report")
        self.issue["bug_witness"] = "invalid \ud800"
        verdict = dict(verdict="uncertain", explanation="missing context", finding_markdown="")
        with self.assertRaises(UnicodeEncodeError):
            verify.write_findings_markdown({"one": verdict}, self.report, self.state)
        self.assertEqual(self.report.read_text(), "previous report")

    def test_incomplete_finding_retries_before_caching(self):
        body = ("### Summary\nStale value\n\n### Code with bug\nCache.java\n\n"
                "### Explanation\nMissing guard\n\n### Recommended fix\nAdd the guard")
        self.cli.side_effect = [self.reply("still_exists", "Missing guard", body[:-13]),
                                self.reply("still_exists", "Missing guard", body)]
        with (mock.patch.object(verify, "render_code_block", return_value="source"),
              mock.patch.object(sys, "stderr")):
            self.invoke()
        self.assertEqual(self.cli.call_count, 2)
        self.assertEqual(json.loads(self.verified.read_text())["one"]["finding_markdown"], body)

    def test_failed_envelope_cannot_supply_a_verdict(self):
        failed = json.loads(self.cli.return_value.stdout)
        failed.update(is_error=False, subtype="error_during_execution")
        self.cli.return_value = subprocess.CompletedProcess([], 0, json.dumps(failed), "")
        with (mock.patch.object(verify, "render_code_block", return_value="source"),
              mock.patch.object(sys, "stderr"), self.assertRaises(SystemExit) as error):
            self.invoke()
        self.assertEqual(error.exception.code, 3)
        self.assertEqual(self.cli.call_count, 2)
        self.assertEqual(json.loads(self.verified.read_text())["one"]["verdict"], "error")

    def test_refusal_preserves_completed_verdicts_and_stops_resume(self):
        for iid in ("two", "three"):
            self.state["issues"][iid] = dict(self.issue, id=iid)
        self.state["stats"]["issues_open"] = 3
        refusal = json.dumps({"stop_reason": "refusal", "subtype": "success"})
        self.cli.side_effect = [self.reply("uncertain", "Need more context"),
                                subprocess.CompletedProcess([], 0, refusal, "")]
        with (mock.patch.object(verify, "render_code_block", return_value="source"),
              mock.patch.object(sys, "stderr")):
            for _ in range(2):
                with self.assertRaises(SystemExit) as error:
                    self.invoke()
                self.assertEqual(error.exception.code, 4)
                self.assertEqual(self.cli.call_count, 2)
        self.assertEqual(list(json.loads(self.verified.read_text())), ["one"])
        self.assertIn("two.raw.json", (self.root / "state.blocked").read_text())
        self.assertEqual((self.root / "logs/two.raw.json").read_text(), refusal)
        self.assertIn("BLOCKED", self.report.read_text())
        self.assertIn("Need more context", self.report.read_text())

    def test_refusal_stops_even_when_log_or_partial_report_cannot_be_written(self):
        (self.root / "logs/one.raw.json").mkdir(parents=True)
        self.verified.write_text(json.dumps({"stale": {"verdict": "uncertain"}}))
        self.cli.return_value = subprocess.CompletedProcess([], 0, '{"stop_reason":"refusal"}')
        with (mock.patch.object(verify, "render_code_block", return_value="source"),
              mock.patch.object(sys, "stderr"), self.assertRaises(SystemExit) as error):
            self.invoke()
        self.assertEqual(error.exception.code, 4)
        self.cli.assert_called_once()
        self.assertIn("one.raw.json", (self.root / "state.blocked").read_text())

    def test_reply_outside_the_structured_output_is_an_error(self):
        verdict = dict(verdict="false_positive", explanation="Matches the contract",
                       finding_markdown="")
        self.cli.return_value = subprocess.CompletedProcess(
            [], 0, json.dumps({"result": json.dumps(verdict)}))
        with (mock.patch.object(verify, "render_code_block", return_value="source"),
              mock.patch.object(sys, "stderr"), self.assertRaises(SystemExit) as error):
            self.invoke()
        self.assertEqual(error.exception.code, 3)
        self.assertEqual(self.cli.call_count, 2)
        self.assertEqual(json.loads(self.verified.read_text())["one"]["verdict"], "error")

    def test_optional_title_does_not_replace_a_required_section(self):
        body = "### Summary\nA\n\n### Code with bug\nB\n\n### Explanation\nC\n\n### Recommended fix\nD"
        for title in ("A title", "# A title", "## A title", "### A title"):
            with self.subTest(title=title):
                obj = dict(verdict="still_exists", explanation="reason",
                           finding_markdown=title + "\n\n" + body)
                verify.validate_verdict(obj)
                self.assertEqual(obj["finding_markdown"], body)
        for malformed in ("# Title\n" + body[:-1], "### Summary\n" + body,
                          "Extra\nprose\n" + body, "# Title\n" + body.replace("### Explanation", "### Other")):
            with self.subTest(malformed=malformed), self.assertRaises(ValueError):
                verify.validate_verdict(dict(obj, finding_markdown=malformed))

    def test_invalid_verdict_shapes(self):
        record = dict(verdict="uncertain", explanation="Need the caller")
        for result in (record, dict(record, finding_markdown=None),
                       dict(record, finding_markdown="unexpected body"),
                       dict(record, verdict="still_exists", finding_markdown=""),
                       dict(record, verdict="still_exists", finding_markdown="### Summary\nOnly")):
            with self.subTest(result=result), self.assertRaises(ValueError):
                verify.validate_verdict(result)

    def test_ruling_scope_and_budget(self):
        text = ("## Standing principles\nApplies to every module.\n"
                "## Core\n- Cache refreshIfNeeded in core\n"
                "## jcache\n- Cache only\n- Cache and refreshIfNeeded\n  together\n"
                "- unrelated\n")
        expected = "Applies to every module.\n\n[jcache] Cache and refreshIfNeeded\n  together"
        with (mock.patch.object(verify, "SCOPE", "jcache/src/main/java/"),
              mock.patch.object(verify, "MAX_RULING_CHARS", len(expected))):
            excerpt = verify.ruling_excerpt(text, self.issue)
        self.assertEqual(excerpt, expected)

    def test_unlocated_source_is_uncertain_without_a_model_call(self):
        (self.root / "Empty.java").write_text("  \n")
        for files in ([], ["Missing.java"], ["Empty.java"]):
            with (self.subTest(files=files), mock.patch.object(verify, "REPO_ROOT", self.root),
                  mock.patch.object(verify, "SCOPE", "")):
                self.verified.unlink(missing_ok=True)
                self.issue["files"] = files
                self.invoke()
                self.cli.assert_not_called()
                self.assertEqual(json.loads(self.verified.read_text())["one"]["verdict"],
                                 "uncertain")
                report = self.report.read_text()
                self.assertIn("**0** verified surviving findings", report)
                self.assertIn("No current source located", report)
                self.assertNotIn("PROVISIONAL", report)

    def test_relocated_source_still_reaches_verification(self):
        moved = self.root / "Moved.java"
        moved.write_text("class Moved {}")
        with (mock.patch.object(verify, "REPO_ROOT", self.root),
              mock.patch.object(verify, "grep_keywords", return_value=[str(moved)])):
            block = verify.render_code_block(self.issue)
        self.assertIn("FILE MISSING OR EMPTY", block)
        self.assertIn("class Moved {}", block)

    def test_uncertain_is_retained_and_only_errors_retry(self):
        (self.root / "src" / "stats").mkdir(parents=True)
        (self.root / "src" / "stats" / "Cache.java").write_text("class Cache {}")
        self.issue["files"] = ["stats/Cache.java"]
        self.state["issues"]["two"] = dict(self.issue, id="two")
        self.state["stats"]["issues_open"] = 2
        self.cli.side_effect = [self.reply("uncertain", "Need the replacement method"),
                                self.reply("implicitly_resolved", "  "),
                                self.reply("unknown", "Not a valid verdict")]
        with (mock.patch.object(verify, "REPO_ROOT", self.root),
              mock.patch.object(verify, "SCOPE", "src/"),
              mock.patch.object(sys, "stderr")):
            with self.assertRaises(SystemExit) as error:
                self.invoke()
            self.assertEqual(error.exception.code, 3)
            self.assertEqual(self.cli.call_count, 3)
            self.assertIn("PROVISIONAL", self.report.read_text())
            self.cli.reset_mock()
            self.cli.side_effect = [self.reply("implicitly_resolved", "The guard prevents it")]
            self.invoke()
            self.cli.assert_called_once()
            self.assertIn('"id": "two"', self.cli.call_args.kwargs["input"])
        report = self.report.read_text()
        self.assertIn("### Uncertain [one]", report)
        self.assertIn("Need the replacement method", report)
        self.assertNotIn("PROVISIONAL", report)

    def test_combined_report_separates_verdicts_across_scopes(self):
        def directory(scope):
            return self.root / ("test" if scope == run.TEST_SCOPE else "main")

        for name, scope in [("main", run.MAIN_SCOPE), ("coverage", run.TEST_SCOPE)]:
            directory(scope).mkdir()
            verified = {"one": dict(verdict="uncertain", explanation="Need more source")}
            if name == "main":
                self.state["issues"]["two"] = dict(self.issue, id="two")
                verified.update(two=dict(verdict="still_exists", finding_markdown="### [example]"),
                                three=dict(verdict="error"), four=dict(verdict="false_positive"),
                                five=dict(verdict="implicitly_resolved"))
            (directory(scope) / f"verified-{name}.json").write_text(json.dumps(verified))
            verify.write_findings_markdown(verified, directory(scope) / f"findings-{name}.md",
                                           self.state)
        with (mock.patch.object(run, "reports_dir", side_effect=directory),
              contextlib.redirect_stdout(io.StringIO()) as output):
            run.aggregate(["main", "coverage", "invariants"])
        report = (directory(run.MAIN_SCOPE) / run.COMBINED_NAME).read_text()
        self.assertIn("| `main` | 1 | 1 | 1 |", report)
        self.assertIn("| `coverage` | 0 | 1 | 0 |", report)
        self.assertIn("| `invariants` | — | — | — |", report)
        self.assertIn("**2** uncertain across 2 run variant(s)", report)
        self.assertEqual(report.count("Need more source"), 2)
        self.assertIn("PROVISIONAL", report)
        self.assertIn("surviving=1 uncertain=1 errors=1", output.getvalue())

    def test_failed_walk_cannot_contribute_cached_findings(self):
        (self.root / "findings-main.md").write_text("### [old] stale result\n")
        (self.root / "verified-main.json").write_text('{"old":{"verdict":"still_exists"}}')
        (self.root / "findings-coverage.md").write_text("### [fresh] other variant\n")
        args = ["run.py", "--variants", "main,coverage", "--model", "fixture", "--effort", "high"]
        with (mock.patch.object(sys, "argv", args), mock.patch.object(sys, "stdout"),
              mock.patch.object(run, "reports_dir", return_value=self.root),
              mock.patch.object(run, "run_step", side_effect=[2, 0, 0]) as step,
              self.assertRaises(SystemExit) as error):
            run.main()
        self.assertNotEqual(error.exception.code, 0)
        self.assertEqual(step.call_count, 3)
        result = (self.root / run.COMBINED_NAME).read_text()
        self.assertIn("PROVISIONAL", result)
        self.assertIn("verify skipped", result)
        self.assertNotIn("stale result", result)
        self.assertIn("### [fresh] other variant", result)
        self.assertIn("**1** surviving findings", result)
        self.assertTrue((self.root / "findings-main.md").exists())

    def test_battery_stops_on_refusal_and_excludes_unstarted_variants(self):
        for name in ("main", "coverage"):
            (self.root / f"findings-{name}.md").write_text("### [old] stale result\n")
            (self.root / f"verified-{name}.json").write_text('{"old":{"verdict":"still_exists"}}')
        args = ["run.py", "--variants", "main,coverage", "--model", "fixture", "--effort", "high"]
        for statuses in ([4], [0, 4]):
            with (self.subTest(statuses=statuses), mock.patch.object(sys, "argv", args),
                  mock.patch.object(sys, "stdout"),
                  mock.patch.object(run, "reports_dir", return_value=self.root),
                  mock.patch.object(run, "run_step", side_effect=statuses) as step,
                  self.assertRaises(SystemExit) as error):
                run.main()
            self.assertEqual(error.exception.code, 4)
            self.assertEqual(step.call_count, len(statuses))
            report = (self.root / run.COMBINED_NAME).read_text()
            self.assertIn("PROVISIONAL", report)
            self.assertIn("BLOCKED", report)
            self.assertIn("coverage` | — | — | — | skipped", report)
            self.assertNotIn("stale result", report)
            self.assertIn("**0** surviving findings", report)

    def test_partial_verification_keeps_current_results_visible(self):
        (self.root / "findings-main.md").write_text("### [one] confirmed\n")
        (self.root / "verified-main.json").write_text(json.dumps({
            "one": {"verdict": "still_exists"}, "two": {"verdict": "error"},
            "three": {"verdict": "uncertain"}}))
        args = ["run.py", "--variants", "main", "--model", "fixture", "--effort", "high"]
        with (mock.patch.object(sys, "argv", args),
              mock.patch.object(sys, "stdout"),
              mock.patch.object(run, "reports_dir", return_value=self.root),
              mock.patch.object(run, "run_step", side_effect=[0, 3]),
              self.assertRaises(SystemExit) as error):
            run.main()
        self.assertNotEqual(error.exception.code, 0)
        result = (self.root / run.COMBINED_NAME).read_text()
        self.assertIn("PROVISIONAL", result)
        self.assertIn("| `main` | 1 | 1 | 1 |", result)
        self.assertIn("### [one] confirmed", result)

    def test_markdown_only_counts(self):
        legacy = "### [old] surviving\n"
        report = ("> ⚠️ **PROVISIONAL — 2 issue(s) still unverified**\n"
                  "### [one] surviving\n## Uncertain — evidence needed\n"
                  "### Uncertain [two] needs source\n### [example] quoted by a witness\n")
        with mock.patch.object(run, "reports_dir", return_value=self.root):
            self.assertEqual(run.verdict_counts("main", run.MAIN_SCOPE, legacy)["still_exists"], 1)
            counts = run.verdict_counts("main", run.MAIN_SCOPE, report)
        self.assertEqual(counts, {"still_exists": 1, "uncertain": 1, "error": 2})


if __name__ == "__main__":
    unittest.main()
