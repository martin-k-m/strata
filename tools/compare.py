#!/usr/bin/env python3
"""Measure the store before and after the read path and table move change.

Builds two copies of the library, the one at BASE and the one in this checkout,
compiles the same harness (bench/java/.../LsmBench.java) against each, and runs
them in turn. Needs a JDK 21 on PATH and a git checkout that has BASE.

    python3 tools/compare.py                 # the numbers in the README
    python3 tools/compare.py --quick --check # the small run CI does

Counts (bytes, block reads) repeat exactly; the script fails if they do not.
Latencies are the median over --rounds runs and depend on the machine.
"""

import argparse
import io
import pathlib
import platform
import statistics
import subprocess
import sys
import tarfile
import tempfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
BASE = "66e3ee0"  # main before this change
HARNESS = [
    ROOT / "bench/java/dev/martinkm/strata/Probe.java",
    ROOT / "bench/java/dev/martinkm/strata/bench/LsmBench.java",
]


def build(sources, out):
    out.mkdir(parents=True)
    files = [str(p) for p in sorted(sources.rglob("*.java"))] + [str(p) for p in HARNESS]
    subprocess.run(["javac", "-d", str(out), *files], check=True)
    return out


def base_sources(rev, into):
    archive = subprocess.run(
        ["git", "-C", str(ROOT), "archive", rev, "src/main/java"],
        check=True, capture_output=True).stdout
    with tarfile.open(fileobj=io.BytesIO(archive)) as tar:
        tar.extractall(into, filter="data")
    return into / "src/main/java"


def measure(classes, args, data):
    out = subprocess.run(
        ["java", "-Xmx1g", "-cp", str(classes), "dev.martinkm.strata.bench.LsmBench",
         str(args.keys), str(args.memtable), str(args.probes), str(data)],
        check=True, capture_output=True, text=True).stdout
    result = {}
    for line in out.split():
        workload, metric, value = line.split(",")
        result[workload, metric] = float(value)
    return result


def median_of(runs, name):
    merged = {}
    for key in runs[0]:
        values = [r[key] for r in runs]
        if not key[1].endswith("_us") and len(set(values)) != 1:
            sys.exit(f"{name}: the count {key} did not repeat: {values}")
        merged[key] = statistics.median(values)
    return merged


# What a small run must still show. Counts only, so a slow machine cannot fail it.
def check(before, after):
    failures = []

    def at_most(workload, metric, factor):
        b, a = before[workload, metric], after[workload, metric]
        ok = a <= factor * b
        print(f"{'ok  ' if ok else 'FAIL'} {workload} {metric}: {a:.4g} <= {factor} x {b:.4g}")
        if not ok:
            failures.append(metric)

    for workload in ("sequential", "random"):
        at_most(workload, "missing_block_reads_per_get", 0.25)
        at_most(workload, "present_block_reads_per_get", 0.7)
    at_most("sequential", "compaction_bytes", 0.6)
    at_most("random", "compaction_bytes", 1.02)
    at_most("sequential", "table_bytes_on_disk", 1.02)
    at_most("random", "table_bytes_on_disk", 1.02)
    if failures:
        sys.exit(f"{len(failures)} check(s) failed")


def figure(before, after, note):
    """Three small bar charts, drawn by hand so the script needs only Python."""
    width, height = 1000, 440
    colours = ("#9a9a9a", "#1f5fbf")
    svg = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {width} {height}" '
           f'width="{width}" height="{height}" font-family="Helvetica, Arial, sans-serif">',
           f'<rect width="{width}" height="{height}" fill="white"/>']

    def text(x, y, s, size=13, anchor="middle", weight="normal", fill="#222"):
        svg.append(f'<text x="{x}" y="{y}" font-size="{size}" text-anchor="{anchor}" '
                   f'font-weight="{weight}" fill="{fill}">{s}</text>')

    def panel(x0, w, title, groups, digits):
        top, bottom = 100, 340
        text(x0 + w / 2, 70, title, 14, weight="bold")
        high = max(max(b, a) for _, b, a in groups) * 1.12
        slot = w / len(groups)
        for i, (label, b, a) in enumerate(groups):
            for j, v in enumerate((b, a)):
                bar = slot * 0.38
                x = x0 + i * slot + slot * 0.12 + j * bar
                h = (bottom - top) * v / high
                svg.append(f'<rect x="{x:.1f}" y="{bottom - h:.1f}" width="{bar - 2:.1f}" '
                           f'height="{h:.1f}" fill="{colours[j]}"/>')
                text(f"{x + bar / 2 - 1:.1f}", f"{bottom - h - 5:.1f}", f"{v:.{digits}f}", 12)
            for k, part in enumerate(label.split("|")):
                text(f"{x0 + i * slot + slot / 2:.1f}", bottom + 18 + 15 * k, part, 12)
        svg.append(f'<line x1="{x0}" y1="{bottom}" x2="{x0 + w}" y2="{bottom}" stroke="#444"/>')

    lookups = [(f"{order}|{kind}", w, kind)
               for order, w in (("in order", "sequential"), ("shuffled", "random"))
               for kind in ("present", "missing")]

    def pairs(metric):
        return [(label, before[w, f"{kind}_{metric}"], after[w, f"{kind}_{metric}"])
                for label, w, kind in lookups]

    panel(20, 370, "Block reads per lookup", pairs("block_reads_per_get"), 2)
    panel(420, 370, "Median lookup, microseconds", pairs("p50_us"), 1)
    panel(820, 160, "Write amplification", [
        ("in order", before["sequential", "write_amplification"],
         after["sequential", "write_amplification"]),
        ("shuffled", before["random", "write_amplification"],
         after["random", "write_amplification"])], 2)

    text(20, 30, "Before and after: one table per level, and moving tables instead of rewriting them",
         17, "start", "bold")
    for i, label in enumerate(("before", "after")):
        x = 780 + i * 100
        svg.append(f'<rect x="{x}" y="20" width="12" height="12" fill="{colours[i]}"/>')
        text(x + 18, 31, label, 13, "start")
    text(20, 415, note, 12, "start", fill="#555")
    svg.append("</svg>")
    return "\n".join(svg) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--base", default=BASE)
    parser.add_argument("--keys", type=int, default=200_000)
    parser.add_argument("--memtable", type=int, default=2_000)
    parser.add_argument("--probes", type=int, default=20_000)
    parser.add_argument("--rounds", type=int, default=5)
    parser.add_argument("--quick", action="store_true", help="40,000 keys, one round")
    parser.add_argument("--check", action="store_true", help="fail if the gains are gone")
    parser.add_argument("--write", action="store_true", help="update docs/results and docs/img")
    args = parser.parse_args()
    if args.quick:
        args.keys, args.memtable, args.probes, args.rounds = 40_000, 500, 5_000, 1

    with tempfile.TemporaryDirectory(prefix="strata-compare-") as tmp:
        tmp = pathlib.Path(tmp)
        builds = {
            "before": build(base_sources(args.base, tmp / "base"), tmp / "before"),
            "after": build(ROOT / "src/main/java", tmp / "after"),
        }
        runs = {name: [] for name in builds}
        # In turn, so that a busy moment on the machine lands on both.
        for round_number in range(args.rounds):
            for name, classes in builds.items():
                print(f"round {round_number + 1}/{args.rounds}: {name}", file=sys.stderr)
                runs[name].append(measure(classes, args, tmp / f"data-{name}"))

    before = median_of(runs["before"], "before")
    after = median_of(runs["after"], "after")
    rows = ["workload,metric,before,after"]
    rows += [f"{w},{m},{before[w, m]:.6g},{after[w, m]:.6g}" for w, m in before]
    print("\n".join(rows))

    if args.write:
        note = (f"{args.keys:,} keys, 100-byte random values, {args.memtable:,}-entry memtable, "
                f"block cache of one block, median of {args.rounds} runs. "
                "python3 tools/compare.py --write")
        (ROOT / "docs/results").mkdir(parents=True, exist_ok=True)
        (ROOT / "docs/results/read-write.csv").write_text("\n".join(rows) + "\n")
        (ROOT / "docs/img/read-write.svg").write_text(figure(before, after, note))
        print(f"wrote docs/results/read-write.csv and docs/img/read-write.svg "
              f"(Python {platform.python_version()})", file=sys.stderr)
    if args.check:
        check(before, after)


if __name__ == "__main__":
    main()
