"""Summarise the BENCH lines printed by RecordBenchmarkTest into a markdown table.

Usage: summarize_record_benchmark.py base=<log> [base=<log> ...] head=<log> [head=<log> ...]

Every log holds one line per scenario and repeat. For each scenario and revision the table gives the number of
repeats pooled, the median of the per-repeat medians, the median of the per-repeat 95th percentiles, and, for the
head, the ratio of its median to the base median on the same runner.
"""
import collections
import re
import statistics
import sys

LINE = re.compile(
    r"BENCH scenario=(\S+) repeat=(\d+) saves=(\d+) median_us=(\d+) p95_us=(\d+) mean_us=(\d+) max_us=(\d+)"
)


def main(arguments):
    pooled = collections.defaultdict(lambda: collections.defaultdict(list))
    calls = {}
    for argument in arguments:
        arm, _, path = argument.partition("=")
        with open(path, encoding="utf-8", errors="replace") as handle:
            for line in handle:
                match = LINE.search(line)
                if match:
                    scenario, _repeat, saves, median, p95, mean, _maximum = match.groups()
                    pooled[scenario][arm].append((int(median), int(p95), int(mean)))
                    calls[scenario] = int(saves)
    if not pooled:
        print("no BENCH lines found", file=sys.stderr)
        return 1
    print("| scenario | revision | repeats | calls per repeat | median (us) | p95 (us) | head / base median |")
    print("| --- | --- | ---: | ---: | ---: | ---: | ---: |")
    for scenario in sorted(pooled):
        base_median = None
        for arm in ("base", "head"):
            rows = pooled[scenario].get(arm)
            if not rows:
                print(f"| {scenario} | {arm} | 0 | - | n/a | n/a | n/a |")
                continue
            median = statistics.median(r[0] for r in rows)
            p95 = statistics.median(r[1] for r in rows)
            if arm == "base":
                base_median = median
            ratio = f"{median / base_median:.2f}x" if arm == "head" and base_median else ""
            print(f"| {scenario} | {arm} | {len(rows)} | {calls[scenario]} | {median:.0f} | {p95:.0f} | {ratio} |")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
