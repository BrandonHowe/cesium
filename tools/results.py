#!/usr/bin/env python3
"""Verify paired, isolated 1.8.9 runs and pool frames for the same opponent."""

import argparse
import csv
from dataclasses import dataclass
import gzip
import json
from pathlib import Path
import re

SCENES = ("still", "turn", "flight", "ground", "match", "rush", "lobby", "plaza")
PLAYERS = {"match": 12, "rush": 12, "lobby": 72, "plaza": 72}
LAPS = 6
LENGTH = 384


def require(condition, message):
    if not condition:
        raise ValueError(message)


def percentile(frames, percent):
    return sorted(frames)[(int(percent * 10) * len(frames) - 1) // 1000] / 1e6


def fps(frames):
    return 1e9 * len(frames) / sum(frames)


@dataclass
class Run:
    name: str
    renderer: str
    settings: dict
    first: bool
    poses: list
    samples: dict
    trial: str
    sha256: str
    coverage: list


def read(path):
    content = path.read_text(errors="replace")
    require("NT_TEST PASS" in content and not any(s in content for s in
            ("VUID-", "Validation Error", "SYNC-HAZARD-", "/FATAL]", "AssertionError", "NT_TEST image capture=")),
            f"{path} is incomplete, failed validation or ran in image comparison mode")
    lines = [line.split("NT_TEST ", 1)[1] for line in content.splitlines() if "NT_TEST " in line]

    def one(prefix):
        rows = [line[len(prefix):] for line in lines if line.startswith(prefix)]
        require(len(rows) == 1, f"{path} expected one {prefix} record")
        return rows[0]

    identity = re.fullmatch(r"([0-9a-f]{32}) mod_sha256=([0-9a-f]{64}|none)", one("pair="))
    require(identity is not None, f"{path} missing paired trial or build identity")
    trial, sha256 = identity.groups()
    settings = dict(pair.split("=", 1) for pair in one("settings ").split())
    name = settings.pop("client")
    settings.setdefault("map", "forest")
    require(settings["map"] in ("forest", "islands"), f"{path} unknown map")
    require(name in ("modded", "optifine-tuned", "forge"), f"{path} unexpected client {name}")
    require((sha256 == "none") == (name == "forge"), f"{path} missing mod hash or unexpected mod")
    require(settings["vbo"] == "true" and settings["vsync"] == "false", f"{path} capped or missing VBOs")
    settings["resolution"] = one("ready C: ").split("resolution=")[1]
    require(settings["fullscreen"] == "true" and settings["chunks"] == "16" and settings["fancy"] == "true",
            f"{path} requires --lobby settings")
    expected = {"gui": "2", "particles": "0", "clouds": "0", "mipmaps": "4", "ao": "2", "limit": "260"}
    require(all(settings[k] == v for k, v in expected.items()) and float(settings["fov"]) == 95.0,
            f"{path} unexpected quality settings")
    require("loaded=1089 rebuilds=0 time=6000 " in one("ready C: "), f"{path} incomplete view or changing light")
    settings["time"] = "6000"
    width, height = (int(i) for i in settings["resolution"].split("x"))
    require(width > 0 and height > 0, f"{path} invalid dimensions")
    if name == "modded":
        require("Vulkan active" in content and "Vulkan failure" not in content and " (audit)" not in content,
                f"{path} missing direct Vulkan renderer")
    if name == "modded" and "OptiFine M5 compatibility" in content:
        require("OptiFine M5 compatibility, connected textures=true" in content,
                f"{path} OptiFine connected textures were disabled")
        settings["compatibility"] = "OptiFine HD U M5"
        settings["compatibility_sha256"] = one("compatibility_sha256=")
    if name == "optifine-tuned" or "compatibility" in settings:
        performance = dict(pair.split("=") for pair in one("options ").split())
        for opt in ("ofRenderRegions", "ofFastRender", "ofFastMath", "ofSmartAnimations", "ofSmoothWorld"):
            require(performance.get(opt) == "true", f"{path} missing tuned OptiFine option {opt}")
        require(performance.get("ofSmoothFps") == "false", f"{path} Smooth FPS enabled")
    poses = []
    coverage = []
    samples = {}
    first = None
    for scene in SCENES:
        frames = []
        for phase in (384, 480):
            where = f"path={scene} phase={phase} "
            line = one("workload " + where)
            before, after = line.split(" primitives=")
            poses.append(before)
            workload = re.fullmatch(r"(\d+) depth=(\d+) sum=(\d+)", after)
            require(workload is not None, f"{path} malformed workload at {where}")
            primitives, pixels, checksum = map(int, workload.groups())
            require(primitives == 0 if name == "modded" else primitives > 10000,
                    f"{path} unexpected GL workload at {where}")
            require(width * height // 50 < pixels <= width * height and checksum > 0,
                    f"{path} incomplete geometry at {where}")
            coverage.append((pixels, checksum))
            if scene in PLAYERS:
                people = PLAYERS[scene]
                require(one("subjects " + where).startswith(f"E: {people}/{people + 1},"),
                        f"{path} missing players at {where}")
        for i in range(LAPS):
            lap = one(f"lap {name} path={scene} index={i} ")
            m = re.fullmatch(r"first=(true|false) ns=(\d+)", lap)
            require(m is not None, f"{path} invalid lap record")
            order = m[1] == "true"
            if first is None:
                first = order
            require(order == (first ^ bool(i % 2)), f"{path} wrong handoff in {scene} lap {i}")
            values = [int(n) for n in one(f"samples path={scene} lap={i} ns=").split(",")]
            require(len(values) == LENGTH and min(values) > 0 and sum(values) == int(m[2]),
                    f"{path} inconsistent {scene} lap {i}")
            frames.extend(values)
        summary = dict(pair.split("=") for pair in one(f"{name} scene={scene} ").split())
        require(len(frames) == int(summary["frames"]) and abs(fps(frames) - float(summary["avg_fps"])) < 0.0051,
                f"{path} FPS does not reproduce for {scene}")
        for p in (50, 99):
            require(abs(percentile(frames, p) - float(summary[f"p{p}_ms"])) < 0.00051,
                    f"{path} P{p} does not reproduce for {scene}")
        samples[scene] = frames
    return Run(name, one("renderer="), settings, first, poses, samples, trial, sha256, coverage)


def compare(pairs, destination):
    pairs = [(read(Path(a)), read(Path(b))) for a, b in pairs]
    base = pairs[0][1]
    for vk, other in pairs:
        require(vk.trial == other.trial, "Logs came from different paired runs")
        require(vk.sha256 == pairs[0][0].sha256 and other.sha256 == base.sha256, "Build changed between trials")
        require(vk.name == "modded" and other.name == base.name != "modded", "Use a single baseline, Vulkan first")
        if "compatibility" in vk.settings:
            require(other.name == "optifine-tuned" and vk.settings["compatibility_sha256"] == other.sha256,
                    "Compare the combined renderer with the same OptiFine jar")
        require(vk.first != other.first, "Both clients claim the same lap order")
        require(vk.renderer == other.renderer == base.renderer, "Different render devices")
        require(vk.poses == other.poses == base.poses, "Camera path changed between runs")
        # OptiFine uses different fog and clipping. Check broadly comparable
        # coverage here. Audit mode separately compares the actual images.
        for (a, sa), (b, sb) in zip(vk.coverage, other.coverage):
            require(abs(a - b) <= .05 * max(a, b) and abs(sa - sb) <= .10 * max(sa, sb),
                    "Rendered depth differs substantially between clients")
        for field in ("resolution", "map", "processors", "chunks", "fancy", "vsync", "fullscreen",
                      "gui", "particles", "clouds", "mipmaps", "ao", "limit", "fov"):
            require(vk.settings[field] == other.settings[field] == base.settings[field], f"Different {field}")
        require(vk.settings == pairs[0][0].settings and other.settings == base.settings, "Options changed between trials")
    require(len({vk.trial for vk, _ in pairs}) == len(pairs), "Duplicate trial")
    for side in zip(*pairs):
        for scene in SCENES:
            require(len({tuple(r.samples[scene]) for r in side}) == len(pairs), f"Reused {scene} samples")
    destination.parent.mkdir(parents=True, exist_ok=True)
    record = {
        "renderer": base.renderer,
        "clients": {r.name: {"mod_sha256": r.sha256, "settings": r.settings} for r in pairs[0]},
        "trials": [{"pair": vk.trial, "first": vk.name if vk.first else other.name} for vk, other in pairs],
        "poses": base.poses,
        "depth": [{r.name: r.coverage for r in pair} for pair in pairs],
    }
    destination.with_suffix(".runs.json").write_text(json.dumps(record, indent=2) + "\n")
    with gzip.open(destination.with_suffix(".frames.csv.gz"), "wt", encoding="utf-8", newline="") as output:
        data = csv.writer(output, lineterminator="\n")
        data.writerow(("trial", "client", "scene", "lap", "first", "frame", "ns"))
        for trial, pair in enumerate(pairs, 1):
            for run in pair:
                for scene, values in run.samples.items():
                    for i, value in enumerate(values):
                        lap, frame = divmod(i, LENGTH)
                        data.writerow((trial, run.name, scene, lap, int(run.first ^ bool(lap % 2)), frame, value))
    with destination.with_suffix(".csv").open("w", newline="") as output:
        summarize([(vk.samples, other.samples) for vk, other in pairs], base.name, output)
    print(base.renderer)
    if len({vk.first for vk, _ in pairs}) < 2:
        print("Only one starting order was measured. Include a --reverse pair to check both.")


def summarize(pairs, baseline, output):
    rows = csv.writer(output, lineterminator="\n")
    rows.writerow(("scene", "baseline", "frames_per_client", "baseline_fps", "vulkan_fps", "ratio",
                   "baseline_p50_ms", "vulkan_p50_ms", "baseline_p99_ms", "vulkan_p99_ms",
                   "baseline_p999_ms", "vulkan_p999_ms", "trial_min_ratio", "trial_max_ratio"))
    for scene in SCENES:
        fast, control, ratios = [], [], []
        for vk, other in pairs:
            fast.extend(vk[scene])
            control.extend(other[scene])
            ratios.append(fps(vk[scene]) / fps(other[scene]))
        ratio = fps(fast) / fps(control)
        tails = [f"{percentile(group, p):.4f}" for p in (50, 99, 99.9) for group in (control, fast)]
        rows.writerow((scene, baseline, len(fast), f"{fps(control):.2f}", f"{fps(fast):.2f}", f"{ratio:.4f}",
                       *tails, f"{min(ratios):.4f}", f"{max(ratios):.4f}"))
        print(f"{scene:7} {fps(control):7.2f} -> {fps(fast):7.2f} FPS  {ratio:.3f}x    "
              f"P99 {float(tails[2]):.3f} -> {float(tails[3]):.3f} ms")
    print(f"{len(pairs)} paired trials, {LAPS * LENGTH * len(pairs)} frames per client per scene")


def verify(stem):
    """Reproduce a saved CSV without either game or the original client logs."""
    import io
    info = json.loads(stem.with_suffix(".runs.json").read_text())
    clients = set(info["clients"])
    require(clients in ({"modded", "forge"}, {"modded", "optifine-tuned"}), "Unexpected clients")
    other, = clients - {"modded"}
    settings = info["clients"]["modded"]["settings"]
    if "compatibility" in settings:
        require(other == "optifine-tuned" and settings.get("compatibility_sha256") == info["clients"][other]["mod_sha256"],
                "OptiFine jar mismatch")
    trials = info["trials"]
    require(trials and len({t["pair"] for t in trials}) == len(trials), "Missing or duplicate trial")
    pairs = []
    with gzip.open(stem.with_suffix(".frames.csv.gz"), "rt", encoding="utf-8", newline="") as file:
        data = csv.reader(file)
        require(next(data, []) == ["trial", "client", "scene", "lap", "first", "frame", "ns"],
                "Unexpected frame header")
        for index, trial in enumerate(trials, 1):
            require(trial["first"] in clients, "Missing starting order")
            pair = []
            for name in ("modded", other):
                samples = {}
                for scene in SCENES:
                    frames = []
                    for i in range(LAPS * LENGTH):
                        lap, frame = divmod(i, LENGTH)
                        first = (trial["first"] == name) ^ bool(lap % 2)
                        row = next(data, [])
                        require(len(row) == 7 and row[:6] == [str(index), name, scene, str(lap),
                                str(int(first)), str(frame)] and int(row[-1]) > 0,
                                f"Invalid or missing trial {index} {name} {scene} interval {i}")
                        frames.append(int(row[-1]))
                    samples[scene] = frames
                pair.append(samples)
            pairs.append(pair)
        require(next(data, None) is None, "Unexpected trailing frame data")
    result = io.StringIO()
    summarize(pairs, other, result)
    require(result.getvalue() == stem.with_suffix(".csv").read_text(), "Summary differs from raw intervals")
    print("Verified", stem)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    inputs = parser.add_mutually_exclusive_group(required=True)
    inputs.add_argument("--verify", type=Path, metavar="STEM", help="check an archived report from the raw intervals")
    inputs.add_argument("--pair", nargs=2, action="append", metavar=("VULKAN_LOG", "BASELINE_LOG"))
    parser.add_argument("--out", type=Path, help="file stem for .csv, .frames.csv.gz and .runs.json")
    args = parser.parse_args()
    try:
        if args.verify and not args.out:
            verify(args.verify)
        elif args.pair and args.out:
            compare(args.pair, args.out)
        else:
            parser.error("Use --verify STEM or --pair VULKAN_LOG BASELINE_LOG --out STEM")
    except (ValueError, KeyError, IndexError, OSError, EOFError) as exc:
        parser.error(str(exc))
