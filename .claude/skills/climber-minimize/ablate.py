#!/usr/bin/env python3
"""Price each algorithmic step of the window climber by removing it.

  python3 .claude/skills/climber-minimize/ablate.py <traces-dir> [arms] [cells] [seeds] [out.csv]

Set CAF_TREE to the absolute path of the wired worktree. Select `all` or a list of arms,
and `quick`, `standard`, `full` or a list of cell labels. Lists are comma-separated.
Each (cell, seed) row contains paired hit rates and the baseline's firing counts.
Resume with the same ordered columns, trace inputs, harness and settings.
"""
import csv, os, sys
from pathlib import Path

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "../climber-gate"))
import run as R
import gate as G
import real as REAL

# The mechanism comparisons in SKILL.md, wired in harness.py's FLAGS block.
# `cornerprobe` restores the upper-corner starvation probe deleted 2026-08-21.
ARMS = ["cornerprobe", "nostarve", "noladder", "noscale", "nocommit", "norepeat",
        "nowedge", "nofollow", "noshield", "noveto", "noretest", "noreturncover",
        "nowidecover", "nostridecover", "nofreeze", "noaudit"]

# The firing counter each arm's step reports under ship. An arm absent here has no counter, so
# its verdict rests on the deltas alone: `cornerprobe` restores a deleted step, whose site cannot
# fire in the tree being measured, `nowidecover` has no dedicated counter, and
# `noreturncover` and `noaudit` remove more than one site.
STEP_OF = {"nostarve": "starve", "noladder": "ladder", "noscale": "scale", "nocommit": "commit",
           "norepeat": "repeat", "nowedge": "wedge", "nofollow": "follow", "noshield": "shield",
           "noveto": "veto", "noretest": "retest", "nostridecover": "stride",
           "nofreeze": "freeze"}
COUNTERS = ["corner", *STEP_OF.values()]

# Cell presets. `quick` is a smoke pass over the families most mechanisms touch; `standard`
# adds selected constructed families and the real corpus. `full` is the entire battery.
QUICK = ["demoflood", "moat_h4000", "whisper", "norank_rep_r6", "mixture_d050",
         "straywall2", "crestpast", "hazefloor", "absolve", "scarburst"]
STANDARD = QUICK + ["moat_h3000", "moat_h5000", "moat_h7800", "whisper_mod_p6",
                    "whisper_mod_a12", "crashnoise_a12", "bandtrap2", "balloonflip",
                    "shieldtrap_s11", "norank_flood_j100", "absolve_p8", "ghostclaim",
                    "mixture_d010_long", "phases_d050", "blindlock_blind", "slowswap_ramp",
                    "regimeramp", "posjam_d0", "longreturn"] + [c[0] for c in REAL.CELLS]


def cell_table(traces):
    table = {}
    for label, name, size, _runs in G.CELLS:
        table[label] = (os.path.join(traces, name), "lirs", size)
    for label, path, fmt, size in REAL.CELLS:
        table[label] = (path, fmt, size)
    if len(table) != len(G.CELLS) + len(REAL.CELLS):
        raise ValueError("duplicate gate or real cell label")
    return table


def rate(value):
    result = float(value)
    if not 0 <= result <= 100:
        raise ValueError(f"invalid hit rate {value!r}")
    return result


def count(value):
    if not value.isdecimal():
        raise ValueError(f"invalid firing count {value!r}")
    return int(value)


def firings(stderr):
    """The harness reports every counter, including zeros, once at shutdown."""
    lines = [line for line in stderr.splitlines() if line.startswith("STEPFIRE")]
    if len(lines) != 1:
        raise ValueError(f"expected one STEPFIRE record, got {len(lines)}")
    marker, *fields = lines[0].split()
    counts = {}
    for field in fields:
        name, _, value = field.partition("=")
        if name in counts:
            raise ValueError(f"duplicate STEPFIRE counter {name}")
        counts[name] = count(value)
    if marker != "STEPFIRE" or counts.keys() != set(COUNTERS):
        raise ValueError(f"unexpected STEPFIRE fields: {lines[0]}")
    return {f"fires_{k}": v for k, v in counts.items()}


def measure(path, size, fmt, seed, variants, offset):
    """Rotate execution within a pair while preserving column identity by name."""
    row = {}
    for arm in variants[offset:] + variants[:offset]:
        args = ["-Dcaffeine.simulator.policies.0=product.Caffeine",
                f"-Dcaffeine.climber.variant={arm}", f"-Dcaffeine.climber.seed={seed}"]
        if arm == "hybrid":
            args.append("-Dcaffeine.climber.counts=true")
        result = R.gradle(size, path, args, fmt)
        # Even a failed process can print rates and run the counter shutdown hook.
        if result.returncode:
            raise ValueError(f"{arm} exited {result.returncode}: {result.stderr[-2000:]}")
        rates = [line.split(",")[1] for line in result.stdout.splitlines()
                 if line.startswith("product.Caffeine,")]
        if len(rates) != 1:
            raise ValueError(f"{arm}: expected one product.Caffeine rate, got {len(rates)}")
        row[arm] = rate(rates[0])
        if arm == "hybrid":
            row.update(firings(result.stderr))
    return row


def read_rows(out, fields, variants, table):
    """Validate the entire file before appending or invoking the simulator."""
    rows = {}
    if not out.exists() or out.stat().st_size == 0:
        return rows
    with out.open(newline="") as stream:
        reader = csv.DictReader(stream, strict=True)
        if reader.fieldnames != fields:
            raise ValueError(f"{out}: incompatible CSV header, use a new output path")
        for row in reader:
            if None in row or None in row.values():
                raise ValueError(f"{out}:{reader.line_num}: wrong column count")
            cell = row["cell"]
            seed, = R.parse_seeds(row["seed"])
            key = cell, seed
            if cell not in table or int(row["size"]) != table[cell][2]:
                raise ValueError(f"{out}:{reader.line_num}: unknown cell or wrong size for {cell}")
            if key in rows:
                raise ValueError(f"{out}:{reader.line_num}: duplicate cell and seed {key}")
            for arm in variants:
                row[arm] = rate(row[arm])
            for step in COUNTERS:
                field = f"fires_{step}"
                row[field] = count(row[field])
            rows[key] = row
    # A truncated final count can still parse as an integer.
    with out.open("rb") as stream:
        stream.seek(-1, os.SEEK_END)
        if stream.read(1) not in (b"\r", b"\n"):
            raise ValueError(f"{out}: unterminated CSV row")
    return rows


def summarize(rows, arms, full):
    """Summarize only the validated rows in this invocation's measurement set."""
    fired = {k: sum(row[f"fires_{k}"] for row in rows) for k in COUNTERS}
    print("\nFirings across seeded baselines: "
          + " ".join(f"{k}={v}" for k, v in fired.items()))
    # norepeat never fires on demoflood and buys 18.61pp on absolve_p8.
    provisional = "" if full else " (PROVISIONAL: partial battery)"
    width = max(len(a) for a in arms)
    print(f"\n{'arm':<{width}}  {'same':>5} {'helped':>7} {'hurt':>6} "
          f"{'+total':>8} {'-total':>8} {'worst':>8}  verdict")
    for a in arms:
        # Price the step itself even when the experimental arm restores it.
        absent, present = ("hybrid", a) if a == "cornerprobe" else (a, "hybrid")
        deltas = [(r["cell"], r[absent] - r[present]) for r in rows]
        same = sum(1 for _, d in deltas if abs(d) < 0.005)
        up = [d for _, d in deltas if d >= 0.005]
        down = [(c, d) for c, d in deltas if d <= -0.005]
        gain, cost = sum(up), sum(d for _, d in down)
        worst = min(down, key=lambda x: x[1]) if down else ("", 0.0)
        step = STEP_OF.get(a)
        hits = fired[step] if step else None
        if same == len(deltas):
            if hits == 0 and full:
                verdict = "DEAD on this sample (prove unreachability before removal)"
            elif hits == 0:
                verdict = "UNEXERCISED"
            elif hits:
                verdict = f"INERT (fired {hits}x)"
            else:
                verdict = "INERT on these cells (no dedicated counter)"
        elif not down:
            verdict = "NEGATIVE (removing the step only helps)"
        elif not up:
            verdict = "LOAD-BEARING (costs nothing here)"
        else:
            verdict = f"PRICED {abs(cost / gain):.1f}:1, worst {worst[0]}"
        print(f"{a:<{width}}  {same:>5} {len(up):>7} {len(down):>6} "
              f"{gain:>+8.2f} {cost:>+8.2f} {worst[1]:>+8.2f}  {verdict}{provisional}")
    print("\nDeltas are hit rates without the step minus rates with it, including restored steps.\n"
          "Read +total as the step's cost and the magnitude of -total as its benefit.")


def main():
    if not 2 <= len(sys.argv) <= 6:
        sys.exit(__doc__)
    table = cell_table(sys.argv[1])
    arms = ARMS if len(sys.argv) < 3 or sys.argv[2] == "all" else sys.argv[2].split(",")
    preset = sys.argv[3] if len(sys.argv) > 3 else "quick"
    cells = {"quick": QUICK, "standard": STANDARD, "full": list(table)}.get(
        preset, preset.split(","))
    seeds = R.parse_seeds(sys.argv[4]) if len(sys.argv) > 4 else [1, 2]
    out = Path(sys.argv[5] if len(sys.argv) > 5 else "ablate.csv")
    for name, selected, known in (("arm", arms, ARMS), ("cell", cells, table)):
        unknown = set(selected).difference(known)
        if unknown or len(selected) != len(set(selected)):
            sys.exit(f"Unknown or duplicate {name} in {selected}")

    variants = ["hybrid", *arms]
    fields = ["cell", "size", "seed", *variants, *(f"fires_{k}" for k in COUNTERS)]
    saved = read_rows(out, fields, variants, table)
    out.parent.mkdir(parents=True, exist_ok=True)
    rows = []
    with out.open("a", newline="") as stream:
        writer = csv.DictWriter(stream, fields)
        if stream.tell() == 0:
            writer.writeheader()
            stream.flush()
        for i, cell in enumerate(cells):
            path, fmt, size = table[cell]
            if not os.path.isfile(path):
                print(f"SKIP {cell}: missing {path}", flush=True)
                continue
            for j, seed in enumerate(seeds):
                row = saved.get((cell, seed))
                if row is None:
                    offset = (i * len(seeds) + j) % len(variants)
                    try:
                        values = measure(path, size, fmt, seed, variants, offset)
                    except ValueError as error:
                        sys.exit(f"INCOMPLETE {cell} seed {seed}: {error}")
                    row = dict(cell=cell, size=size, seed=seed, **values)
                    writer.writerow(row)
                    stream.flush()
                    print(cell, size, seed, *(row[arm] for arm in variants), flush=True)
                rows.append(row)

    expected = len(cells) * len(seeds)
    if len(rows) != expected:
        sys.exit(f"INCOMPLETE: {len(rows)}/{expected} cell-seed pairs. Restore missing traces and resume.")
    summarize(rows, arms, full=set(cells) == set(table))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, csv.Error) as error:
        sys.exit(f"INCOMPLETE: {error}")
