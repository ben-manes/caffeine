#!/usr/bin/env python3
"""
Lists calls, allocations and selected atomic and ordered accesses in the last C2 body of each method
in a HotSpot code dump, with the bytecode that each came from and its inline chain, innermost first.

Reads the output of -XX:+DebugNonSafepoints -XX:CompileCommand=print,<method> from JDK 21 or later.
Without hsdis the dump holds raw words, whose ordered accesses are recognized on AArch64. HotSpot
labels the end of a run of instructions, so an access without its own label is credited to the next.

usage: survivors.py <dump> [target architecture, default local]
"""

import platform
import re
import sys
from collections import Counter

BODY = re.compile(r"Compiled method \((c[12])\) ")
NAME = re.compile(r"(\S+::\S+)( @ \d+)? (\(\d+ bytes\))")
DESCRIPTOR = re.compile(r"\s*# \{method\} .*?'(\([^']+)' in '")
RAW_LINE = re.compile(r"\s+0x[0-9a-f]+: [0-9a-f]")
WORDS = re.compile(r"\s+0x[0-9a-f]+: ((?:[0-9a-f]{4} [0-9a-f]{4}[ |]*)+)$")
DECODED = re.compile(r"\s+0x[0-9a-f]+:\s+([a-z]\w*)")
BYTECODE = re.compile(r";\*(.*?) \{")
FRAME = re.compile(r"; - (\S+)@(-?\d+)")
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


def bodies(lines, arch):
    """Yields the name of each C2 body and its survivors."""
    found = pending = label = None
    raw = False
    aarch64 = arch.lower() in ("aarch64", "arm64")
    warned = False

    def credit():
        if label:
            found.update((kind, " < ".join(label)) for kind in pending)
            pending.clear()
            label.clear()

    for line in lines:
        if (body := BODY.match(line)) or "[Stub Code]" in line or "[Exception Handler]" in line:
            if found is not None:
                credit()
                found.update((kind, "unlabelled") for kind in pending)
                yield name, found
            found = None
            if body and body.group(1) == "c2":
                found, pending, label, raw = Counter(), [], [], False
                method, loop, size = NAME.search(line).groups("")
                name = f"{method}{loop} {size}"
            continue
        if found is None:
            continue
        if match := DESCRIPTOR.match(line):
            # Overloads can have the same bytecode length, as the async map's two replaces do
            name += f" {match.group(1)}"
        raw |= "[MachCode]" in line
        if raw and not aarch64 and not warned:
            print(f"Raw {arch} dump: use hsdis to inspect memory accesses", file=sys.stderr)
            warned = True
        if raw and aarch64 and (match := WORDS.match(line)):
            # A raw dump prints the label before the instruction that ends its run
            first, *rest = re.split(r" *\| *", match.group(1).strip(" |"))
            pending += kinds([first])
            credit()
            pending += kinds(rest)
        elif raw and RAW_LINE.match(line):
            credit()
        elif not raw and (match := DECODED.match(line)):
            credit()
            if kind := ORDERED.match(match.group(1)):
                pending.append(kind.group())
        if match := BYTECODE.search(line):
            label.append(match.group(1))
        if match := FRAME.search(line):
            label.append(f"{simple(match.group(1))}@{match.group(2)}")
        if match := CALL.search(line):
            pending.append("new" if match.group(1) else "call")


def main():
    if len(sys.argv) not in (2, 3):
        sys.exit("usage: survivors.py <dump> [target architecture]")
    arch = sys.argv[2] if len(sys.argv) == 3 else platform.machine()
    with open(sys.argv[1], errors="replace") as dump:
        last = dict(bodies(dump, arch))
    if not last:
        sys.exit("No complete C2 bodies found. Check the compilation tier and print pattern.")
    for name, found in last.items():
        print(name)
        for (kind, chain), count in sorted(found.items()):
            print(f"  {count}x {kind:5} {chain}")


if __name__ == "__main__":
    main()
