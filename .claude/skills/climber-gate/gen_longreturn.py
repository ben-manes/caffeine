#!/usr/bin/env python3
"""A guard-rail return longer than one stride, set off by a hot-key burst after the window parks.

Mechanism under test: a veto returns the window to the anchor in strides capped at 30% of the
maximum and retests the anchor's claim on arrival. A return that needs several strides regains
most of the shortfall on its first one, and that rise is the return's own doing, so it must wait
for the retest rather than be read as a workload shift. If the rise stands the return down, the
window stays short of the anchor, density slides it off again, and the rail re-vetoes every 12 to
24 samples for as long as the trace runs.

Trace shape (max M, sample = 4*M requests), visitor traffic on which the window parks high:
  popular  40%: a page drawn from a Zipf(1) over 5,000 pages (keys 0..4999)
  returner 27.5%: a new page that comes back 4,500 requests later
  churn    32.5%: a new page, reloaded on the next request 40% of the time
The returners are caught only by a large window, so at the default 5,000 the static response is
a shelf near 36% up to a 50% window and a cliff to about 53% at 70%; the audits climb the window
to the cap and park it. After --setup samples, --mode decides what the measured --after samples
carry on top of the visitors:
  burst   --burst requests on the --hot most popular pages, all before the first measured
          visitor. The burst is a real shift: its sample discards the park's anchor, the anchor
          planted next claims a rate the burst inflated, density slides the window off the cliff,
          and the rail vetoes it back from about 40% of the maximum, a return of two strides.
  steady  the dose-matched control: the same extra volume spread one request per 266 visitors,
          which moves nothing, so the window stays parked.
"""
import argparse
import bisect
import collections
import random
from traceio import TraceWriter

POPULAR_PAGES = 5_000
REQUESTS_UNTIL_BACK = 4_500
NEW_PAGE_BASE = 1_000_000
STEADY_PERIOD = 266


class Visitors:
    """The visitor stream: popular pages, returners and churn, from one seeded generator."""

    def __init__(self, seed):
        self.rnd = random.Random(seed)
        total, self.cumulative = 0.0, []
        for rank in range(POPULAR_PAGES):
            total += 1.0 / (rank + 1)
            self.cumulative.append(total)
        self.cumulative = [c / total for c in self.cumulative]
        self.coming_back = collections.deque()
        self.requests = 0
        self.new_page = NEW_PAGE_BASE
        self.reload = -1

    def next_page(self):
        self.requests += 1
        if self.reload >= 0:
            page, self.reload = self.reload, -1
            return page
        if self.coming_back and (self.coming_back[0][1] <= self.requests):
            return self.coming_back.popleft()[0]
        choice = self.rnd.random()
        if choice < 0.4:
            rank = bisect.bisect_left(self.cumulative, self.rnd.random())
            return min(rank, POPULAR_PAGES - 1)
        page = self.new_page
        self.new_page += 1
        if choice < 0.675:
            self.coming_back.append((page, self.requests + REQUESTS_UNTIL_BACK))
        elif self.rnd.random() < 0.4:
            self.reload = page
        return page


def build(path, max_size, setup, after, mode, burst, hot, seed, client_seed):
    sample = 4 * max_size
    visitors, client = Visitors(seed), random.Random(client_seed)
    with TraceWriter(path) as out:
        for _ in range(setup * sample):
            out.append(visitors.next_page())
        for i in range(after * sample):
            if mode == "burst":
                extra = burst if (i == 0) else 0
            else:
                extra = 1 if ((i % STEADY_PERIOD) == 0) else 0
            for _ in range(extra):
                out.append(client.randrange(hot))
            out.append(visitors.next_page())
        return len(out)


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--max", type=int, default=5_000)
    ap.add_argument("--setup", type=int, default=240, help="samples before the measured phase")
    ap.add_argument("--after", type=int, default=100, help="measured samples")
    ap.add_argument("--mode", choices=["burst", "steady"], default="burst")
    ap.add_argument("--burst", type=int, default=7_500)
    ap.add_argument("--hot", type=int, default=500)
    ap.add_argument("--seed", type=int, default=1)
    ap.add_argument("--client-seed", type=int, default=2)
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    n = build(a.out, a.max, a.setup, a.after, a.mode, a.burst, a.hot, a.seed, a.client_seed)
    print(f"{a.out}: {n} requests ({a.setup}+{a.after} samples of {4 * a.max} at max={a.max}, "
          f"mode={a.mode})")


if __name__ == "__main__":
    main()
