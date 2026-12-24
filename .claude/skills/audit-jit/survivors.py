#!/usr/bin/env python3
"""
Lists calls, allocations and selected atomic and ordered accesses in the last C2 body of each method
in a HotSpot code dump, with the bytecode that each came from and its inline chain, innermost first.

Reads the output of -XX:+DebugNonSafepoints -XX:CompileCommand=print,<method> from JDK 21 or later.
Without hsdis the dump holds raw words, whose ordered accesses are recognized on AArch64. HotSpot
labels the end of a run of instructions, so an access without its own label is credited to the next.

With the samples that Samples.java took in the same run, lists each compiled method's share of them
instead, and under it the share of each source line, including what is inlined there.
"""

import argparse
import platform
import re
import sys
from collections import Counter

BODY = re.compile(r"Compiled method \((c[12])\)\s+\d+\s+(\d+) ")
NAME = re.compile(r"(\S+::\S+)( @ \d+)? (\(\d+ bytes\))")
DESCRIPTOR = re.compile(r"\s*# \{method\} .*?'(\([^']+)' in '")
RAW_LINE = re.compile(r"\s+0x[0-9a-f]+: [0-9a-f]")
WORDS = re.compile(r"\s+0x([0-9a-f]+): ((?:[0-9a-f]{4} [0-9a-f]{4}[ |]*)+)$")
DECODED = re.compile(r"\s+0x([0-9a-f]+):\s+([a-z]\w*)")
BYTECODE = re.compile(r";\*(.*?) \{")
FRAME = re.compile(r"; - (\S+)@(-?\d+)(?: \(line (\d+)\))?")
CALL = re.compile(r"\{(?:optimized virtual|virtual|static)_call\}|\{runtime_call _?(new)_")
ORDERED = re.compile(r"ldar|ldapr|ldaxr|stlr|stlxr|dmb|cas|ldadd|swp|lock|mfence|xchg")
# The mask ignores the registers and the operand size
WORD_KINDS = [(0x3FFFFC00, 0x08DFFC00, "ldar"), (0x3FFFFC00, 0x089FFC00, "stlr"),
              (0x3FFFFC00, 0x085FFC00, "ldaxr"), (0x3FFFFC00, 0x38BFC000, "ldapr"),
              (0x3FE0FC00, 0x0800FC00, "stlxr"), (0x3FA07C00, 0x08A07C00, "cas"),
              (0x3F20FC00, 0x38200000, "ldadd"), (0x3F20FC00, 0x38208000, "swp"),
              (0xFFFFF0FF, 0xD50330BF, "dmb")]


def kinds(words):
    """Returns the kind of each ordered access among the instruction words."""
    values = [int.from_bytes(bytes.fromhex(word), "little") for word in words]
    return [kind for value in values for mask, bits, kind in WORD_KINDS if value & mask == bits]


def simple(method):
    """Returns the method without its package or a lambda's address."""
    return re.sub(r"/0x\w+", "", method.rsplit(".", 1)[-1])


def bodies(lines, arch, samples, names):
    """Yields the compile id and name of each C2 body, its survivors and its samples by line."""
    found = pending = label = None
    raw = False
    aarch64 = arch.lower() in ("aarch64", "arm64")
    warned = False

    def credit():
        nonlocal matched
        if label:
            found.update((kind, " < ".join(label)) for kind in pending)
            count = sum(taken)
            matched += count
            for site in set(sites) or {"unlabelled"}:
                spent[site] += count
            for run in (pending, label, sites, taken):
                run.clear()

    for line in lines:
        if (body := BODY.match(line)) or "[Stub Code]" in line or "[Exception Handler]" in line:
            if found is not None:
                credit()
                found.update((kind, "unlabelled") for kind in pending)
                tail = sum(taken)
                spent["unlabelled"] += tail
                yield ident, name, found, spent, matched + tail
            found = None
            if body and body.group(1) == "c2":
                found, pending, label, raw = Counter(), [], [], False
                spent, sites, taken, ident = Counter(), [], [], int(body.group(2))
                matched = 0
                method, loop, size = NAME.search(line).groups("")
                expected = method.replace("::", ".").replace("/", ".")
                if ident in names and names[ident].partition("(")[0] != expected:
                    sys.exit(f"Method mismatch for compile id {ident}. Use the same run.")
                name = f"{method}{loop} {size}"
            continue
        if found is None:
            continue
        if match := DESCRIPTOR.match(line):
            # Overloads can have the same bytecode length, as the async map's two replaces do
            if ident in names and not names[ident].endswith(match.group(1)):
                sys.exit(f"Descriptor mismatch for compile id {ident}. Use the same run.")
            name += f" {match.group(1)}"
        raw |= "[MachCode]" in line
        if raw and not aarch64 and not warned:
            print(f"Raw {arch} dump: use hsdis to inspect memory accesses", file=sys.stderr)
            warned = True
        if raw and aarch64 and (match := WORDS.match(line)):
            # A raw dump prints the label before the instruction that ends its run
            first, *rest = re.split(r" *\| *", match.group(2).strip(" |"))
            address = int(match.group(1), 16)
            pending += kinds([first])
            taken.append(samples[ident, address])
            credit()
            pending += kinds(rest)
            taken += [samples[ident, address + (4 * i)] for i in range(1, len(rest) + 1)]
        elif raw and RAW_LINE.match(line):
            credit()
        elif not raw and (match := DECODED.match(line)):
            credit()
            taken.append(samples[ident, int(match.group(1), 16)])
            if kind := ORDERED.match(match.group(2)):
                pending.append(kind.group())
        if match := BYTECODE.search(line):
            label.append(match.group(1))
        if match := FRAME.search(line):
            label.append(f"{simple(match.group(1))}@{match.group(2)}")
            sites.append(f"{simple(match.group(1))}:{match.group(3) or '?'}")
        if match := CALL.search(line):
            pending.append("new" if match.group(1) else "call")


def read_samples(path):
    """Returns the samples by compile id and address, and the name of each compiled method."""
    samples, names = Counter(), {}
    with open(path) as lines:
        for number, line in enumerate(lines, 1):
            try:
                method, ident, address, count = line.rstrip("\n").split("\t")
                ident, address, count = int(ident), int(address), int(count)
            except ValueError:
                sys.exit(f"{path}:{number}: invalid sample row")
            if ident <= 0:
                sys.exit(f"{path}:{number}: unknown compile id {ident}")
            if not method or address <= 0 or count <= 0:
                sys.exit(f"{path}:{number}: invalid sample")
            if names.setdefault(ident, method) != method:
                sys.exit(f"{path}:{number}: conflicting methods for compile id {ident}")
            samples[ident, address] += count
    if not samples:
        sys.exit(f"{path}: no compiled instruction samples")
    return samples, names


def report_shares(compiled, samples, names):
    """Prints the methods and lines that have at least one percent of the samples."""
    total = sum(samples.values())
    methods = Counter()
    for (ident, _), count in samples.items():
        methods[ident] += count
    lines = {}
    matched = unlabelled = 0
    for ident, name, _, spent, hits in compiled:
        if ident in lines:
            sys.exit(f"Duplicate C2 body for compile id {ident}. Use a single run.")
        lines[ident] = name, spent
        matched += hits
        unlabelled += spent["unlabelled"]
    if not matched:
        sys.exit(f"None of {total} samples matched a printed C2 instruction. Check the dump.")
    print(f"{total} samples exported, {matched} matched printed C2 instructions "
          f"({unlabelled} unlabelled)")
    for ident, count in methods.most_common():
        name, spent = lines.get(ident, (f"{names[ident]} (no C2 body)", Counter()))
        if count * 100 >= total:
            print(f"{count / total:6.1%} {name}")
        for site, taken in spent.most_common():
            if taken * 100 >= total:
                print(f"    {taken / total:6.1%} {site}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("dump", help="the output of -XX:CompileCommand=print")
    parser.add_argument("arch", nargs="?", default=platform.machine(), help="the dump's platform")
    parser.add_argument("--samples", help="the output of Samples.java in the same run")
    args = parser.parse_args()
    samples, names = read_samples(args.samples) if args.samples else (Counter(), {})
    with open(args.dump, errors="replace") as dump:
        compiled = list(bodies(dump, args.arch, samples, names))
    if not compiled:
        sys.exit("No complete C2 bodies found. Check the compilation tier and print pattern.")
    if args.samples:
        report_shares(compiled, samples, names)
        return
    for name, found in {name: found for _, name, found, _, _ in compiled}.items():
        print(name)
        for (kind, chain), count in sorted(found.items()):
            print(f"  {count}x {kind:5} {chain}")


if __name__ == "__main__":
    main()
