#!/usr/bin/env python3
"""Summarize long frame-time recordings from ./build.sh --stutter and compare builds.

    python3 tools/stutter.py build/stutter/a.log
    python3 tools/stutter.py before=build/stutter/b1.log,build/stutter/b2.log after=build/stutter/c1.log

Runs given under one label are pooled: percentiles and counts come from all
of their frame intervals together, collections and world changes are summed.
"""
import sys
from pathlib import Path
from statistics import median

SCENES = ("travel", "hub", "concourse", "switch")
LIMITS = (6.95, 16.7, 33.4, 50, 100)


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def fields(text):
    return dict(pair.split("=", 1) for pair in text.split() if "=" in pair)


def read(path):
    text = Path(path).read_text(errors="replace")
    require("NT_TEST PASS" in text, f"{path} did not finish")
    run = {"scenes": {}, "changes": [], "collections": [], "terrain": {}, "frames": {}}
    for line in text.splitlines():
        if "NT_TEST " not in line:
            continue
        line = line.split("NT_TEST ", 1)[1]
        if line.startswith("stutter "):
            row = fields(line)
            run["scenes"][row["scene"]] = row
        elif line.startswith("world change "):
            run["changes"].append(fields(line))
        elif line.startswith("collection "):
            run["collections"].append(fields(line))
        elif line.startswith("terrain path="):
            row = fields(line)
            run["terrain"][row["path"]] = row
        elif line.startswith("terrain budget_mib="):
            run["budget_mib"] = int(fields(line)["budget_mib"])
        elif line.startswith("samples stutter="):
            row = fields(line)
            run["frames"].setdefault(row["stutter"], []).extend(map(int, row["ns"].split(",")))
    allowed = ({"travel"},) if "NT_TEST stutterFlightOnly" in text else (set(SCENES), set(SCENES) | {"return"})
    require(set(run["scenes"]) in allowed
            and run["frames"].keys() == run["scenes"].keys(), f"{path} is missing or has an unexpected scene")
    for name, row in run["scenes"].items():
        require(len(run["frames"][name]) == int(row["frames"]) > 0, f"{path} lost frame intervals in {name}")
        if name in run["terrain"]:
            counters = run["terrain"][name]
            require(0 <= int(counters["fallback_frames"]) <= int(row["frames"]),
                    f"{path} has an invalid fallback frame count in {name}")
            require(float(counters["cache_peak_mib"]) <= run["budget_mib"],
                    f"{path} exceeded the terrain budget in {name}")
    return run


def policy(rows, key):
    """Mean per change, or a dash for a build that does not count its requests."""
    values = [int(c.get(key, -1)) for c in rows]
    return "-" if min(values) < 0 else f"{sum(values) / len(values):.1f}"


def rank(ordered, fraction):
    """Nearest rank, the same rule as the harness."""
    return ordered[max(0, -(-int(fraction * 1000) * len(ordered) // 1000) - 1)] / 1e6


def pool(runs, name):
    frames = sorted(ns for run in runs for ns in run["frames"][name])
    rows = [run["scenes"][name] for run in runs]
    total = sum(frames)

    def add(key):
        return sum(float(row[key]) for row in rows)

    seconds = total / 1e9
    return {
        "frames": len(frames), "seconds": seconds, "fps": len(frames) / seconds,
        "p50": rank(frames, .5), "p95": rank(frames, .95), "p99": rank(frames, .99), "p999": rank(frames, .999),
        "max": frames[-1] / 1e6, "over": [sum(ns > limit * 1e6 for ns in frames) for limit in LIMITS],
        "young": add("young"), "young_ms": add("young_ms"), "full": add("full"), "full_ms": add("full_ms"),
        "explicit": add("explicit"),
        "kb_frame": sum(float(r["alloc_kb_frame"]) * int(r["frames"]) for r in rows) / len(frames),
        "mb_s": sum(float(r["alloc_mb_s"]) * float(r["seconds"]) for r in rows) / seconds,
        "heap": max(int(r["peak_heap_mb"]) for r in rows),
    }


def gameplay(runs, hz=144):
    """Pool the travel and crowd intervals, excluding dimension changes."""
    frames = [ns for run in runs for name in ("travel", "hub", "concourse") for ns in run["frames"][name]]
    total = sum(frames)
    require(total > 0, "No gameplay time recorded")
    budget = 1e9 / hz
    # Measure rates per minute because travel is timed but crowd scenes
    # have a fixed frame count. These intervals do not measure scanout.
    per_minute = 60e9 / total
    return {
        "seconds": total / 1e9,
        "over_budget": sum(ns > budget for ns in frames) * per_minute,
        "over_two": sum(ns > 2 * budget for ns in frames) * per_minute,
        "over_16_7": sum(ns > 16_700_000 for ns in frames) * per_minute,
        "over_50": sum(ns > 50_000_000 for ns in frames) * per_minute,
        "excess_ms": sum(ns - budget for ns in frames if ns > budget) * per_minute / 1e6,
        "worst_ms": max(frames) / 1e6,
    }


def summarize(groups):
    """groups: a list of paths, or (label, [paths]) pairs."""
    if groups and not isinstance(groups[0], tuple):
        groups = [(Path(path).stem, [path]) for path in groups]
    loaded = [(label, [read(path) for path in paths]) for label, paths in groups]
    out = []
    for name in (*SCENES, "return"):
        present = [(label, [r for r in runs if name in r["scenes"]]) for label, runs in loaded]
        if not any(runs for _, runs in present):
            continue
        out.append(f"\n{name}\n")
        out.append(f"{'build':<14}{'runs':>5}{'frames':>9}{'sec':>7}{'FPS':>8}{'p50':>7}{'p95':>7}{'p99':>7}"
                   f"{'p99.9':>8}{'max':>8}" + "".join(f"{'>' + format(limit, 'g'):>7}" for limit in LIMITS)
                   + f"{'young':>7}{'ms':>6}{'full':>6}{'ms':>6}{'gc()':>6}{'KB/fr':>8}{'MB/s':>7}{'heap':>6}\n")
        for label, runs in present:
            if not runs:
                continue
            s = pool(runs, name)
            out.append(f"{label:<14}{len(runs):>5}{s['frames']:>9}{s['seconds']:>7.1f}{s['fps']:>8.1f}"
                       f"{s['p50']:>7.2f}{s['p95']:>7.2f}{s['p99']:>7.2f}{s['p999']:>8.2f}{s['max']:>8.1f}"
                       + "".join(f"{count:>7}" for count in s["over"])
                       + f"{s['young']:>7.0f}{s['young_ms']:>6.0f}{s['full']:>6.0f}{s['full_ms']:>6.0f}"
                       f"{s['explicit']:>6.0f}{s['kb_frame']:>8.1f}{s['mb_s']:>7.1f}{s['heap']:>6}\n")
            if all(name in r["terrain"] for r in runs):
                cache = [r["terrain"][name] for r in runs]
                peak = max(float(c["cache_peak_mib"]) for c in cache)
                fallback = sum(int(c["fallback_frames"]) for c in cache)
                sections = max(int(c["max_fallback_sections"]) for c in cache)
                out.append(f"  {label} terrain peak {peak:.2f} MiB, fallback frames {fallback}, "
                           f"peak fallback sections per frame {sections}\n")
    loaded = [(label, [r for r in runs if "switch" in r["scenes"]]) for label, runs in loaded]
    loaded = [(label, runs) for label, runs in loaded if runs]
    if not loaded:
        out.append("\nFrame times in ms. >N counts frames longer than N ms.\n")
        return "".join(out)
    out.append("\ngameplay (travel, hub and concourse, rates per minute at 144 Hz)\n")
    out.append(f"{'build':<14}{'sec':>8}{'>1 cycle':>11}{'>2 cycles':>11}{'>16.7 ms':>11}{'>50 ms':>10}"
               f"{'excess ms':>12}{'worst ms':>11}\n")
    for label, runs in loaded:
        p = gameplay(runs)
        out.append(f"{label:<14}{p['seconds']:>8.1f}{p['over_budget']:>11.2f}{p['over_two']:>11.2f}"
                   f"{p['over_16_7']:>11.2f}{p['over_50']:>10.2f}{p['excess_ms']:>12.1f}{p['worst_ms']:>11.1f}\n")
    out.append("One cycle is 1000/144 ms. Excess sums time beyond one cycle per frame, in ms per minute. "
               "Worst is the longest frame across the recorded scenes.\n")
    out.append("\nworld changes (worst frame gap per change, milliseconds)\n")
    out.append(f"{'build':<14}{'kind':>7}{'count':>6}{'median':>8}{'worst':>8}{'late ms':>9}{'gc ms':>7}"
               f"{'full':>6}{'gc()':>6}{'asked':>7}{'skipped':>8}{'auto':>7}\n")
    for label, runs in loaded:
        for loads in ("1", "3"):
            rows = [c for run in runs for c in run["changes"] if c["loads"] == loads]
            if not rows:
                continue
            worst = sorted(float(c["worst_ms"]) for c in rows)
            out.append(f"{label:<14}{'single' if loads == '1' else 'triple':>7}{len(rows):>6}"
                       f"{median(worst):>8.1f}{worst[-1]:>8.1f}"
                       f"{sum(float(c['over50_total_ms']) for c in rows) / len(rows):>9.1f}"
                       f"{sum(int(c['gc_ms']) for c in rows) / len(rows):>7.1f}"
                       f"{sum(int(c['full']) for c in rows) / len(rows):>6.1f}"
                       f"{sum(int(c['explicit']) for c in rows) / len(rows):>6.1f}"
                       f"{policy(rows, 'requested'):>7}{policy(rows, 'skipped'):>8}{policy(rows, 'automatic'):>7}\n")
    out.append("\nFrame times in ms. >N counts frames longer than N ms. late ms, gc ms, full, gc(), asked and "
               "skipped are means per change. gc() counts full collections that System.gc() caused. asked and "
               "skipped count the collections a world change requested and the ones the mod left out. "
               "Auto counts the subset left to G1 on world entry.\n")
    return "".join(out)


def main():
    require(len(sys.argv) > 1, __doc__)
    groups = []
    for argument in sys.argv[1:]:
        if "=" in argument:
            label, paths = argument.split("=", 1)
            groups.append((label, paths.split(",")))
        else:
            groups.append((Path(argument).stem, [argument]))
    print(summarize(groups), end="")


if __name__ == "__main__":
    main()
