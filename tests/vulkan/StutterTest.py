"""Frame pacing, change medians and optional return flight in isolated recordings."""
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tools"))
import stutter


class StutterTest(unittest.TestCase):
    def test_rates(self):
        # Adjacent nanosecond values straddle each threshold. World changes
        # and the post-switch flight have separate reports.
        sample = {"frames": {"travel": [6_944_444, 6_944_445], "hub": [16_700_000, 16_700_001],
                             "concourse": [50_000_000, 50_000_001],
                             "switch": [500_000_000], "return": [300_000_000]}}
        data = stutter.gameplay([sample, sample])
        self.assertAlmostEqual(data["seconds"], 2 * 0.147288891)
        scale = 60 / data["seconds"]
        for key, count in (("over_budget", 5), ("over_two", 4), ("over_16_7", 3), ("over_50", 1)):
            self.assertAlmostEqual(data[key], scale * 2 * count)
        self.assertAlmostEqual(data["worst_ms"], 50.000001)
        excess = 147.288891 - 6.944444 - 5 * 1000 / 144
        self.assertAlmostEqual(data["excess_ms"], 2 * scale * excess)

    def test_return_flight_and_median(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "stutter.log"
            lines = ["NT_TEST PASS", "NT_TEST terrain budget_mib=384",
                     "NT_TEST terrain path=travel cache_peak_mib=383.99 fallback_frames=1 max_fallback_sections=3"]
            for name in (*stutter.SCENES, "return"):
                lines.append(f"NT_TEST stutter modded scene={name} frames=1 seconds=0.01 young=0 young_ms=0 "
                             "full=0 full_ms=0 explicit=0 alloc_kb_frame=0 alloc_mb_s=0 peak_heap_mb=0")
                lines.append(f"NT_TEST samples stutter={name} part=0 ns=10000000")
            for ms in (75, 175):
                lines.append(f"NT_TEST world change modded loads=1 worst_ms={ms} over50_total_ms={ms} "
                             "gc_ms=1 full=0 explicit=0 requested=1 skipped=1 automatic=1")
            path.write_text("\n".join(lines))
            report = stutter.summarize([path])
            self.assertIn("\nreturn\n", report)
            self.assertIn("fallback frames 1, peak fallback sections per frame 3", report)
            self.assertIn("single 2 125.0 175.0", " ".join(report.split()))
            path.write_text("\n".join(lines).replace("budget_mib=384", "budget_mib=382"))
            with self.assertRaises(SystemExit):
                stutter.read(path)
            path.write_text("\n".join(line for line in lines if "stutter=return" not in line))
            with self.assertRaises(SystemExit):
                stutter.read(path)
            # An incomplete run must never be mistaken for flight-only mode.
            path.write_text("\n".join(lines[:5]))
            with self.assertRaises(SystemExit):
                stutter.read(path)
            path.write_text(path.read_text() + "\nNT_TEST stutterFlightOnly\n")
            report = stutter.summarize([path])
            self.assertIn("\ntravel\n", report)
            self.assertNotIn("world changes", report)
            self.assertIn("Frame times in ms", report)
            # Pool flight intervals without counting a short recording as a
            # second transfer sequence or an extra workload with crowds.
            full = Path(directory) / "full.log"
            full.write_text("\n".join(lines))
            mixed = " ".join(stutter.summarize([("both", [path, full])]).split())
            self.assertIn("both 2 2 0.0 100.0", mixed)
            self.assertIn("both single 2 125.0 175.0", mixed)


if __name__ == "__main__":
    unittest.main()
