"""Check the Java output, recomputation and safeguards on live-vs-live comparisons."""

import json
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tools"))
import captures


def rejects(run, **values):
    path = folder / "invalid.json"
    path.write_text(json.dumps(dict(run, **values)))
    try:
        captures.read(path)
    except ValueError:
        return
    raise AssertionError(f"Accepted invalid {values.keys()}")


def mismatch(a, b):
    try:
        captures.compare(a, b)
    except ValueError:
        return
    raise AssertionError("Accepted incompatible recordings")


folder = Path(sys.argv[1])
a, b = sorted([captures.read(file) for file in folder.glob("frames-*.json")], key=lambda r: r["frames"])
assert a["end"] == "manual" and b["end"] == "timer"
assert captures.compare(a, b) == 5.05
rejects(b, frames=2999)
rejects(b, frame_ns=[0] + b["frame_ns"][1:])
rejects(b, p99_ms=9)
rejects(a, end="timer")
rejects(a, duration_ns=5000000000)
rejects(a, settings={"width": 1920})
rejects(a, fps=float("nan"))
mismatch(b, b)
mismatch(a, dict(b, end="resize"))
mismatch(a, dict(b, settings=dict(b["settings"], chunks=8)))
print("PASS verified JSON and rejected invalid, duplicated, resized and mismatched samples")
