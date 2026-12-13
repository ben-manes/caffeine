#!/usr/bin/env python3
"""Exercise the ablation CLI with synthetic simulator output."""

import contextlib
import csv
import io
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import ablate


class AblationTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.csv = self.root / "data" / "rates.csv"
        self.real = self.root / "real.xz"
        self.real.write_bytes(b"fixture")
        (self.root / "gate.lirs").write_text("1\n")
        self.counts = ("STEPFIRE corner=0 starve=0 ladder=0 scale=1 commit=0 repeat=0 "
                       "wedge=0 follow=0 shield=0 veto=0 freeze=0 retest=0 stride=0\n")

    def gradle(self, size, path, args, fmt):
        options = dict(arg.split("=", 1) for arg in args)
        arm = options["-Dcaffeine.climber.variant"]
        seed = int(options["-Dcaffeine.climber.seed"])
        self.calls.append((fmt, seed, arm))
        rate = {"noscale": 23.45, "nowidecover": 34.56}.get(arm, 12.34)
        counting = options.get("-Dcaffeine.climber.counts") == "true"
        self.assertEqual(counting, arm == "hybrid")
        stderr = self.counts.replace("scale=1", f"scale={seed}") if counting else ""
        return subprocess.CompletedProcess(args, 0, f"product.Caffeine,{rate},other\n", stderr)

    def invoke(self, arms="nostarve,noscale", cells="full", seeds="1,2", gradle=None):
        self.output = io.StringIO()
        self.calls = []
        args = [ablate.__file__, str(self.root), arms, cells, seeds, str(self.csv)]
        with (mock.patch.object(sys, "argv", args),
              mock.patch.object(ablate.G, "CELLS", [("gate", "gate.lirs", 8192, 1)]),
              mock.patch.object(ablate.REAL, "CELLS", [("real", str(self.real), "arc", 16384)]),
              mock.patch.object(ablate.R, "gradle", side_effect=gradle or self.gradle),
              contextlib.redirect_stdout(self.output)):
            ablate.main()
        return self.output.getvalue()

    def rows(self):
        with self.csv.open(newline="") as stream:
            return list(csv.DictReader(stream))

    def test_all_rotates_but_keeps_rates_in_their_columns(self):
        result = self.invoke(arms="all")
        table = (HERE / "SKILL.md").read_text().split("## The arms")[1].split("## ")[0]
        arms = [line.split("`")[1] for line in table.splitlines() if line.startswith("| `")]
        self.assertIn("nowidecover", arms)
        self.assertRegex(result, r"(?m)^noaudit\s+.*INERT")
        for fmt in ("lirs", "arc"):
            orders = [[a for f, s, a in self.calls if (f, s) == (fmt, seed)] for seed in (1, 2)]
            for order in orders:
                self.assertCountEqual(order, ["hybrid", *arms])
            self.assertNotEqual(*orders)
        rows = self.rows()
        self.assertEqual(len(rows), 4)
        for row in rows:
            self.assertEqual(float(row["hybrid"]), 12.34)
            self.assertEqual(float(row["noscale"]), 23.45)
            self.assertEqual(float(row["nowidecover"]), 34.56)
            self.assertEqual(row["fires_scale"], row["seed"])

    def test_narrow_sample_cannot_establish_a_dead_step(self):
        result = self.invoke(cells="gate")
        self.assertIn("PROVISIONAL", result)
        self.assertNotIn("DEAD", result)
        self.assertIn("DEAD", self.invoke())
        self.assertEqual([fmt for fmt, _, _ in self.calls], ["arc"] * 6)
        self.assertEqual(len(self.rows()), 4)
        self.assertIn("DEAD", self.invoke())
        self.assertEqual(self.calls, [])

    def test_restored_step_is_priced_by_its_benefit_over_cost(self):
        def restore(size, path, args, fmt):
            result = self.gradle(size, path, args, fmt)
            if self.calls[-1][2] == "cornerprobe":
                rate = 16.34 if fmt == "arc" else 11.34
                result.stdout = f"product.Caffeine,{rate},other\n"
            return result

        result = self.invoke(arms="cornerprobe", seeds="1", gradle=restore)
        self.assertIn("PRICED 4.0:1, worst real", result)
        self.assertEqual([row["cornerprobe"] for row in self.rows()], ["11.34", "16.34"])

    def test_summary_uses_only_requested_seeds(self):
        self.invoke(seeds="1,2")
        result = self.invoke(seeds="2")
        self.assertEqual(self.calls, [])
        self.assertIn("scale=4 ", result)
        self.assertRegex(result, r"(?m)^noscale\s+0\s+2\s+0\s+\+22\.22")

    def test_missing_trace_blocks_a_full_verdict(self):
        self.real.unlink()
        with self.assertRaisesRegex(SystemExit, "INCOMPLETE"):
            self.invoke()
        self.assertNotIn("DEAD", self.output.getvalue())
        self.assertEqual([row["cell"] for row in self.rows()], ["gate", "gate"])
        self.real.write_bytes(b"fixture")
        self.assertIn("DEAD", self.invoke())
        self.assertEqual(len(self.rows()), 4)

    def test_resume_validates_before_appending(self):
        self.invoke(cells="gate", seeds="1")
        row, = self.rows()
        self.csv.write_bytes(self.csv.read_bytes().rstrip(b"\r\n"))
        self.assert_rejected_unchanged()
        cases = [[row, row], [dict(row, size="4096")], [dict(row, noscale="")],
                 [dict(row, hybrid="nan")], [dict(row, fires_starve="-1")],
                 [dict(row, fires_starve="")]]
        for rows in cases:
            with self.subTest(rows=rows):
                with self.csv.open("w", newline="") as stream:
                    writer = csv.DictWriter(stream, fieldnames=row.keys())
                    writer.writeheader()
                    writer.writerows(rows)
                self.assert_rejected_unchanged()

    def test_incompatible_arms_preserve_previous_measurements(self):
        self.invoke(cells="gate", seeds="1")
        for arms in ("noscale,nostarve", "noscale", "all"):
            with self.subTest(arms=arms):
                self.assert_rejected_unchanged(arms=arms)

    def assert_rejected_unchanged(self, **kwargs):
        before = self.csv.read_bytes()
        with self.assertRaises((SystemExit, ValueError)):
            self.invoke(**kwargs)
        self.assertEqual(self.calls, [])
        self.assertEqual(self.csv.read_bytes(), before)

    def test_failed_process_and_unusable_results_leave_no_measurement(self):
        for arm, changes in [
                ("hybrid", {"returncode": 1}), ("noscale", {"returncode": 1}),
                ("nostarve", {"stdout": ""}), ("noscale", {"stdout": "product.Caffeine,nan\n"}),
                ("hybrid", {"stderr": ""}), ("hybrid", {"stderr": self.counts * 2}),
                ("hybrid", {"stderr": self.counts.replace("starve=0", "")}),
                ("hybrid", {"stderr": self.counts.replace("starve=0", "starve=-1")})]:
            with self.subTest(arm=arm, changes=changes):
                def invalid(*args, **kwargs):
                    result = self.gradle(*args, **kwargs)
                    if self.calls[-1][2] == arm:
                        vars(result).update(changes)
                    return result

                with self.assertRaisesRegex(SystemExit, "INCOMPLETE"):
                    self.invoke(gradle=invalid)
                self.assertNotIn("DEAD", self.output.getvalue())
                if self.csv.exists():
                    self.assertEqual(self.rows(), [])


if __name__ == "__main__":
    unittest.main()
