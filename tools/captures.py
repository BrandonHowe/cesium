#!/usr/bin/env python3
"""Read local Frame Meter files and compare two runs with the same video settings."""

import argparse
import json
from pathlib import Path

OPTIONS = {"width", "height", "fullscreen", "vsync", "limit", "vbo", "chunks", "fancy",
           "fov", "gui", "particles", "clouds", "mipmaps", "ao"}


def read(path):
    data = json.loads(path.read_text(encoding="utf-8"))
    if (not isinstance(data, dict) or data.get("format") != 1 or
            data.get("end") not in ("timer", "manual", "capacity", "world", "menu", "resize", "settings")):
        raise ValueError(f"{path} is not a Frame Meter v1 recording")
    frames = data.get("frame_ns")
    if not isinstance(frames, list) or not 0 < len(frames) <= 524288 or any(
            type(value) is not int or value <= 0 for value in frames):
        raise ValueError(f"{path} has invalid frame intervals")
    count, elapsed = len(frames), sum(frames)
    if count != data["frames"] or elapsed != data["duration_ns"]:
        raise ValueError(f"{path} has incomplete measurements")
    if data["end"] == "timer" and not elapsed - frames[-1] < 30_000_000_000 <= elapsed:
        raise ValueError(f"{path} has the wrong capture length")
    settings = data["settings"]
    if not isinstance(settings, dict) or set(settings) != OPTIONS or any(
            type(value) not in (int, float, bool) for value in settings.values()):
        raise ValueError(f"{path} has unexpected video options")
    ordered = sorted(frames)
    stats = dict(fps=count * 1e9 / elapsed, p50_ms=ordered[(count - 1) // 2] / 1e6,
                 p99_ms=ordered[(99 * count - 1) // 100] / 1e6)
    for key, value in stats.items():
        if not abs(value - data[key]) <= (0.000051 if key == "fps" else 0.0000051):
            raise ValueError(f"{path} has an inconsistent {key}")
    data.update(stats)
    return data


def show(path, run):
    options = run["settings"]
    print(f"{path.name}  {run['frames']} frames in {run['duration_ns']/1e9:.2f}s  "
          f"{options['width']}x{options['height']}  {options['chunks']} chunks  {run['end']}")
    print(f"  {run['fps']:.2f} FPS  p50 {run['p50_ms']:.3f} ms  p99 {run['p99_ms']:.3f} ms")
    if run["end"] != "timer":
        print("  Partial recording. Repeat the full route for a clean comparison.")
    if options["vsync"] or options["limit"] != 260:
        print("  VSync or an FPS cap may limit the result.")


def compare(first, second):
    if first["frame_ns"] == second["frame_ns"]:
        raise ValueError("The two recordings contain identical frames")
    if any(r["end"] not in ("timer", "manual") for r in [first, second]):
        raise ValueError("One recording was interrupted")
    differences = [key for key in sorted(OPTIONS) if first["settings"][key] != second["settings"][key]]
    if differences:
        raise ValueError("Different video settings for " + ", ".join(differences))
    return second["fps"] / first["fps"]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("candidate", type=Path, nargs="?")
    args = parser.parse_args()
    try:
        baseline = read(args.baseline)
        show(args.baseline, baseline)
        if args.candidate:
            candidate = read(args.candidate)
            show(args.candidate, candidate)
            print(f"Second run / first run   {compare(baseline, candidate):.3f}x FPS")
            print("Live runs can differ in camera motion, crowds and world activity.")
    except (OSError, ValueError, KeyError, TypeError) as error:
        parser.error(str(error))
