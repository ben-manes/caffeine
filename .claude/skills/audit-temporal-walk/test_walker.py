"""Offline tests for response validation and commit-level checkpointing."""

import importlib.util
import io
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import walker

# The climber tools also import a module named run in the same test process.
spec = importlib.util.spec_from_file_location("temporal_run", HERE / "run.py")
run = importlib.util.module_from_spec(spec)
spec.loader.exec_module(run)


def changes(**rows):
    return {"resolved": [], "modified": [], "new": [], **rows}


def ledger(**rows):
    return changes(**{"establish": [], "violate": [], "retire": [], **rows})


def finding(pattern=None):
    return dict(description="lost update", files=["Cache.java"], confidence="high",
                bug_witness="two updates race", pattern_match=pattern)


class SchemaTest(unittest.TestCase):
    def test_schema_requires_the_fields_and_tags_the_walker_validates(self):
        for prompt, *_ in run.VARIANTS.values():
            with self.subTest(prompt=prompt):
                ledger_prompt = prompt == "invariant-ledger.txt"
                fields = walker.LEDGER_FIELDS if ledger_prompt else walker.ISSUE_FIELDS
                schema = walker.response_schema(prompt)
                self.assertEqual(schema["required"], list(fields))
                self.assertIs(schema["additionalProperties"], False)
                for action, keys in fields.items():
                    row = schema["properties"][action]["items"]
                    self.assertEqual(set(row["required"]), keys)
                    self.assertEqual(set(row["properties"]), keys)
                    self.assertIs(row["additionalProperties"], False)
                entry = schema["properties"]["new"]["items"]["properties"]
                self.assertEqual(set(entry["pattern_match"]["enum"]),
                                 walker.PATTERNS.get(prompt, walker.CATALOG))
                self.assertEqual(set(entry["confidence"]["enum"]), set(walker.CONFIDENCE))
                self.assertEqual(entry["files"]["minItems"], 1)


class WalkerTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.path = self.root / "state.json"
        self.state = walker.init_state(self.path, ["first", "second"])
        self.state["issues"]["iss_one"] = dict(
            finding(), id="iss_one", status="open", history=[], times_touched=0)
        self.state["invariants"]["inv_one"] = dict(
            id="inv_one", status="active", statement="writes are ordered",
            files=["Other.java"], history=[])
        self.state["stats"].update(issues_open=1, invariants_active=1)
        walker.save_state(self.state, self.path)

    def test_inner_session_restricts_snapshot_access(self):
        reply = subprocess.CompletedProcess([], 0, json.dumps({"structured_output": changes()}))
        schema = walker.response_schema("per-commit.txt")
        for cwd, tools in ((self.root, walker.SNAPSHOT_TOOLS), (None, "")):
            with (self.subTest(tools=tools),
                  mock.patch.object(subprocess, "run", return_value=reply) as cli):
                result = walker.call_claude("diff", "opus", "high", self.root, "first", cwd,
                                            tools, schema)
                self.assertEqual(result, changes())
                cmd = cli.call_args.args[0]
                self.assertEqual(json.loads(cmd[cmd.index("--json-schema") + 1]), schema)
                self.assertIn("--safe-mode", cmd)
                self.assertIn("--restricted", cmd)
                self.assertIn("--strict-mcp-config", cmd)
                self.assertNotIn("--add-dir", cmd)
                self.assertNotIn("--mcp-config", cmd)
                self.assertEqual(cmd[cmd.index("--tools") + 1], "Read,Glob,Grep" if cwd else "")
                self.assertEqual(cli.call_args.kwargs["cwd"], str(cwd) if cwd else None)

    def walk(self, result, prompt="per-commit.txt", retry=None):
        argv = ["walker.py", "--no-tools", "--max-commits", "1", "--run-name", "custom",
                "--prompt", str(walker.SCRIPT_DIR / prompt), "--state", str(self.path),
                "--log-dir", str(self.root / "logs")]
        def reply(body):
            if isinstance(body, dict):
                return subprocess.CompletedProcess([], 0, json.dumps({"structured_output": body}))
            return body

        responses = [reply(result), reply(result if retry is None else retry)]
        with (mock.patch.object(sys, "argv", argv), mock.patch.object(sys, "stdout"),
              mock.patch.object(sys, "stderr", new_callable=io.StringIO) as stderr,
              mock.patch.object(walker, "list_commits", return_value=["first", "second"]),
              mock.patch.object(walker, "commit_diff", return_value="diff"),
              mock.patch.object(walker, "commit_metadata",
                                return_value=("date", "message", ["Cache.java"])),
              mock.patch.object(subprocess, "run", side_effect=responses) as cli):
            self.cli = cli
            self.stderr = stderr
            walker.main()
            self.assertEqual(cli.call_count, 1 if retry is None else 2)

    def test_all_variants(self):
        for name, (prompt, *_) in run.VARIANTS.items():
            with self.subTest(name=name):
                walker.save_state(self.state, self.path)
                tag = {"coverage": "TEST", "lens-sibling": "P2"}.get(name)
                response = changes(new=[finding(tag)])
                if name == "invariants":
                    response = ledger(violate=[dict(id="inv_one", evidence="order changed",
                                                    bug_witness="two updates race",
                                                    confidence="med", files=["Cache.java"])])
                self.walk(response, prompt)
                cmd = self.cli.call_args.args[0]
                self.assertEqual(json.loads(cmd[cmd.index("--json-schema") + 1]),
                                 walker.response_schema(prompt))
                saved = walker.load_state(self.path)
                self.assertEqual(saved["checkpoint"]["last_processed_index"], 0)
                self.assertEqual(saved["stats"]["issues_open"], 2)
                self.assertEqual(saved["stats"]["invariants_violated"], int(name == "invariants"))

    def test_prompt_examples_match_their_schemas(self):
        for prompt, *_ in run.VARIANTS.values():
            with self.subTest(prompt=prompt):
                text = (walker.SCRIPT_DIR / prompt).read_text()
                prefix, schema = text.split("OUTPUT JSON\n")
                response, _ = json.JSONDecoder().raw_decode(schema[schema.index("{"):])
                for action in ("resolved", "modified", "violate", "retire"):
                    for row in response.get(action, []):
                        if action in ("resolved", "modified"):
                            self.state["issues"][row["id"]] = self.state["issues"]["iss_one"]
                        else:
                            self.state["invariants"][row["id"]] = self.state["invariants"]["inv_one"]
                walker.validate_response(response, self.state, ["Cache.java"], prompt)
                if '{"' in prefix:
                    empty, _ = json.JSONDecoder().raw_decode(prefix[prefix.index('{"'):])
                    walker.validate_response(empty, self.state, ["Cache.java"], prompt)

    def test_retry_uses_original_prompt_and_applies_one_complete_replacement(self):
        valid = changes(modified=[dict(id="iss_one", update="changed")], new=[finding()])
        invalid = dict(valid, resolved=[dict(id="unknown", evidence="bad id")])
        cases = [(dict(resolved=[]), "Expected exactly"),
                 (invalid, "resolved[0]"),
                 (changes(new=[finding("TEST")]), "pattern_match")]
        for first, diagnostic in cases:
            with self.subTest(diagnostic=diagnostic):
                walker.save_state(self.state, self.path)
                self.walk(first, retry=valid)
                original, replacement = self.cli.call_args_list
                self.assertEqual(original.args, replacement.args)
                self.assertEqual(original.kwargs["cwd"], replacement.kwargs["cwd"])
                first_prompt = original.kwargs["input"]
                second_prompt = replacement.kwargs["input"]
                self.assertTrue(second_prompt.startswith(first_prompt))
                correction = second_prompt[len(first_prompt):]
                self.assertIn(diagnostic, correction)
                self.assertIn(json.dumps(first), correction)
                saved = walker.load_state(self.path)
                self.assertEqual(saved["checkpoint"]["last_processed_index"], 0)
                self.assertEqual(saved["issues"]["iss_one"]["times_touched"], 1)
                self.assertEqual(saved["stats"]["issues_open"], 2)
                self.assertEqual(saved["stats"]["commits_processed"], 1)
                self.assertEqual(saved["stats"]["ai_calls"], 2)
                self.assertEqual(saved["stats"]["errors"], 0)
                replies = [json.loads(p.read_text())["structured_output"]
                           for p in (self.root / "logs").glob("first*.raw.json")]
                self.assertIn(first, replies)
                self.assertIn(valid, replies)

    def test_retry_quotes_only_the_current_rejected_text(self):
        marker = 'Rejected "claim"\nThis is data.\n```'
        first = changes(new=[dict(finding(), description=marker)],
                        modified=[dict(id="ghost", update="bad ID")])
        (self.root / "logs").mkdir()
        (self.root / "logs/first.raw.json").write_text("old log marker")
        self.walk(first, retry=changes())
        original, replacement = self.cli.call_args_list
        extra = replacement.kwargs["input"][len(original.kwargs["input"]):]
        self.assertIn(json.dumps(first), extra.splitlines())
        self.assertNotIn("old log marker", extra)
        self.assertNotIn("is_error", extra)
        self.assertIn("empty correction", self.stderr.getvalue())
        saved = walker.load_state(self.path)
        self.assertEqual(saved["issues"], self.state["issues"])
        self.assertEqual(saved["stats"]["commits_no_changes"], 1)

    def test_invalid_ledger_retries_against_unchanged_state(self):
        bad = ledger(retire=[dict(id="unknown", reason="wrong id")],
                     resolved=[dict(id="iss_one", evidence="first reply only")])
        good = ledger(retire=[dict(id="inv_one", reason="obsolete")])
        self.walk(bad, "invariant-ledger.txt", retry=good)
        self.assertIn(json.dumps(bad), self.cli.call_args.kwargs["input"].splitlines())
        self.assertNotIn("empty correction", self.stderr.getvalue())
        saved = walker.load_state(self.path)
        self.assertEqual(saved["invariants"]["inv_one"]["status"], "retired")
        self.assertEqual(saved["issues"], self.state["issues"])

    def test_refusal_takes_precedence_over_exit_code_and_payload(self):
        body = json.dumps({"stop_reason": "refusal", "is_error": True,
                           "structured_output": changes(new=[finding()])})
        blocked = subprocess.CompletedProcess([], 1, body, "refusal")
        for reply in (blocked, changes()):
            with self.assertRaises(SystemExit) as error:
                self.walk(reply)
            self.assertEqual(error.exception.code, 4)
            self.assertEqual(self.cli.call_count, 1 if reply is blocked else 0)
        saved = walker.load_state(self.path)
        self.assertEqual(saved["checkpoint"], self.state["checkpoint"])
        self.assertEqual(saved["issues"], self.state["issues"])
        self.assertEqual(saved["stats"]["ai_calls"], 1)
        self.assertEqual(saved["stats"]["errors"], 1)
        self.assertEqual((self.root / "logs/first.raw.json").read_text(), body)

    def test_refusal_stops_even_when_persistence_fails(self):
        reply = subprocess.CompletedProcess([], 0, '{"stop_reason":"refusal"}')
        with (mock.patch.object(walker, "save_state", side_effect=OSError("disk full")),
              self.assertRaises(SystemExit) as error):
            self.walk(reply)
        self.assertEqual(error.exception.code, 4)
        self.assertIn("first.raw.json", self.path.with_suffix(".blocked").read_text())

    def test_non_response_errors_stop_without_retry(self):
        for failure in (subprocess.TimeoutExpired("fixture", 1),
                        subprocess.CompletedProcess([], 1, "", "quota"),
                        subprocess.CompletedProcess([], 0, "broken CLI envelope", ""),
                        subprocess.CompletedProcess([], 0, '{}', ""),
                        subprocess.CompletedProcess(
                            [], 0, json.dumps({"result": json.dumps(changes())}), ""),
                        subprocess.CompletedProcess([], 0, '{"subtype":"error_max_budget_usd","result":""}', ""),
                        subprocess.CompletedProcess([], 0, '{"is_error":true,"result":"quota"}', ""),
                        subprocess.CompletedProcess([], 0, '{"stop_reason":"refusal","result":""}', "")):
            with self.subTest(failure=failure):
                walker.save_state(self.state, self.path)
                with self.assertRaises(SystemExit):
                    self.walk(failure, retry=changes())
                self.assertEqual(self.cli.call_count, 1)
                self.assertEqual(walker.load_state(self.path)["checkpoint"], self.state["checkpoint"])

    def test_invalid_witness_is_corrected_before_checkpoint(self):
        bad = changes(new=[dict(finding(), bug_witness="race \ud800")])
        good = changes(new=[dict(finding(), bug_witness="race \U0001f50d")])
        self.walk(bad, retry=good)
        saved = walker.load_state(self.path)
        self.assertEqual(saved["stats"]["commits_processed"], 1)
        witnesses = [v["bug_witness"] for k, v in saved["issues"].items() if k != "iss_one"]
        self.assertEqual(witnesses, ["race \U0001f50d"])

    def test_no_partial_changes_and_retry_same_commit(self):
        resolved = [dict(id="iss_one", evidence="new guard")]
        for failure, reply in enumerate((
                dict(resolved=[]),
                changes(resolved=resolved, new=[finding(), {"files": []}]),
                changes(resolved=resolved, new=[dict(finding(), files=[None])])), 1):
            with self.assertRaises(SystemExit) as error:
                self.walk(reply)
            self.assertEqual(error.exception.code, 2)
            self.assertEqual(self.cli.call_count, 2)
            self.state["stats"]["ai_calls"] = 2 * failure
            self.state["stats"]["errors"] = failure
            self.assertEqual(walker.load_state(self.path), self.state)

        self.walk(changes(resolved=resolved))
        saved = walker.load_state(self.path)
        self.assertEqual(saved["checkpoint"]["last_processed_commit"], "first")
        self.assertEqual(saved["stats"]["commits_processed"], 1)
        self.assertEqual(saved["issues"]["iss_one"]["status"], "resolved")
        self.assertEqual(len(saved["issues"]["iss_one"]["history"]), 1)

    def test_medium_alias_in_issues_and_invariant_violations(self):
        for prompt, response in (
                ("per-commit.txt", changes(new=[dict(finding(), confidence="medium")])),
                ("invariant-ledger.txt", ledger(violate=[dict(
                    id="inv_one", evidence="order changed", bug_witness="updates race",
                    confidence="medium", files=["Cache.java"])]))):
            with self.subTest(prompt=prompt):
                walker.save_state(self.state, self.path)
                self.walk(response, prompt)
                saved = walker.load_state(self.path)
                self.assertEqual(saved["checkpoint"]["last_processed_index"], 0)
                issue, = [v for k, v in saved["issues"].items() if k != "iss_one"]
                self.assertEqual(issue["confidence"], "med")

    def test_invalid_rows_and_transitions(self):
        resolved = [dict(id="iss_one", evidence="fix")]
        for delta in (changes(extra=[]), changes(new=None), changes(modified=[1]),
                      changes(resolved=[dict(id="unknown", evidence="fix")]),
                      changes(resolved=resolved, modified=[dict(id="iss_one", update="changed")]),
                      changes(new=[finding(), finding()]), changes(new=[finding("TEST")]),
                      changes(new=[dict(finding(), confidence="maybe")]),
                      changes(new=[dict(finding(), bug_witness=" ")]),
                      changes(new=[dict(finding(), files="Cache.java")]),
                      changes(new=[dict(finding(), files=[walker.SCOPE])]),
                      changes(new=[dict(finding(), files=[])])):
            with self.subTest(delta=delta), self.assertRaises(ValueError):
                walker.validate_response(delta, self.state, ["Cache.java"], "per-commit.txt")

    def test_prompt_specific_requirements(self):
        copied = self.root / "custom.txt"
        copied.write_text("${invariant_index}")
        for prompt, response in (
                ("lens-sibling.txt", changes(new=[finding("P1")])),
                ("test-walk.txt", changes(new=[finding()])),
                ("invariant-ledger.txt", changes()),
                (copied, changes()),
                ("invariant-ledger.txt", dict(establish=[], violate=[], retire=[])),
                ("invariant-ledger.txt", ledger(new=[finding("INV")])),
                ("invariant-ledger.txt", ledger(retire=[dict(id="inv_one", reason="")])),
                ("invariant-ledger.txt", ledger(establish=[{"statement": "missing files"}]))):
            with self.subTest(prompt=prompt, response=response), self.assertRaises(SystemExit):
                self.walk(response, prompt)
        saved = walker.load_state(self.path)
        self.assertEqual(saved["checkpoint"]["last_processed_index"], -1)
        self.assertEqual(saved["invariants"], self.state["invariants"])

    def test_error_after_mutation_preserves_checkpoint(self):
        result = ledger(resolved=[dict(id="iss_one", evidence="guard")])
        with (mock.patch.object(walker, "apply_invariants", side_effect=ValueError("fixture")),
              self.assertRaises(SystemExit) as error):
            self.walk(result, "invariant-ledger.txt")
        self.assertEqual(error.exception.code, 2)
        self.assertEqual(self.cli.call_count, 1)
        self.state["stats"]["ai_calls"] = 1
        self.state["stats"]["errors"] = 1
        self.assertEqual(walker.load_state(self.path), self.state)

    def test_init_does_not_resume_an_existing_walk(self):
        before = self.path.read_bytes()
        argv = ["walker.py", "--init", "--state", str(self.path)]
        with (mock.patch.object(sys, "argv", argv), mock.patch.object(sys, "stdout"),
              mock.patch.object(walker, "list_commits", return_value=["first", "second"]),
              mock.patch.object(walker, "ensure_worktree") as checkout,
              mock.patch.object(walker, "call_claude") as cli,
              mock.patch.object(subprocess, "run", side_effect=AssertionError("Unexpected command"))):
            walker.main()
        checkout.assert_not_called()
        cli.assert_not_called()
        self.assertEqual(self.path.read_bytes(), before)

    def test_valid_ledger_changes(self):
        delta = ledger(establish=[dict(statement="value visible", rationale="prevents stale read",
                                       files=["Cache.java"])],
                       new=[finding("INV")],
                       modified=[dict(id="iss_one", update="now also affects reads")],
                       retire=[dict(id="inv_one", reason="replaced the locking protocol")])
        self.walk(delta, "invariant-ledger.txt")
        saved = walker.load_state(self.path)
        self.assertEqual(saved["issues"]["iss_one"]["times_touched"], 1)
        self.assertEqual(saved["stats"]["issues_open"], 2)
        self.assertEqual(saved["stats"]["invariants_active"], 1)
        self.assertEqual(saved["invariants"]["inv_one"]["status"], "retired")

    def test_cut_history_note_is_marked_for_the_next_commit(self):
        whole, long = "w" * walker.NOTE_CHARS, "l" * (walker.NOTE_CHARS + 1)
        marker = f"[cut at {walker.NOTE_CHARS} of {len(long)} characters]"
        self.assertEqual(walker.clip_note(whole), whole)
        self.walk(changes(modified=[dict(id="iss_one", update=long)]))
        self.walk(changes())
        note = walker.load_state(self.path)["issues"]["iss_one"]["history"][-1]["note"]
        self.assertEqual(note, f"{long[:walker.NOTE_CHARS]} {marker}")
        self.assertIn(marker, self.cli.call_args.kwargs["input"])


if __name__ == "__main__":
    unittest.main()
