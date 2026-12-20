"""Small synthetic logs exercise the paired benchmark verifier without running the game."""
import contextlib
import csv
import gzip
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tools"))
import results


def fixture(client, run):
    vk = client == "modded"
    sha = ("c" if vk else "d") * 64
    first = vk ^ bool(run)
    millis = (1 if vk else 3) + run
    rows = ["PASS", "renderer=GPU", f"pair={str(run) * 32} mod_sha256={sha}",
            f"settings client={client} vbo=true chunks=16 fancy=true fov=95.0 gui=2 particles=0 clouds=0 "
            "mipmaps=4 ao=2 limit=260 fullscreen=true vsync=false processors=12",
            "ready C: 835 loaded=1089 rebuilds=0 time=6000 resolution=1920x1080"]
    if vk:
        rows.append("Vulkan active")
    else:
        rows.append("options ofRenderRegions=true ofFastRender=true ofFastMath=true ofSmartAnimations=true "
                    "ofSmoothFps=false ofSmoothWorld=true")
    for scene in results.SCENES:
        for phase in (384, 480):
            where = f"path={scene} phase={phase}"
            rows.append(f"workload {where} xyz=1,2,3 primitives={0 if vk else 123456} depth=1200000 sum=500000")
            if scene in results.PLAYERS:
                n = results.PLAYERS[scene]
                rows.append(f"subjects {where} E: {n}/{n+1}, B: 0")
        for index in range(results.LAPS):
            elapsed = millis * 1000000
            rows.append(f"lap {client} path={scene} index={index} first={str(first ^ bool(index % 2)).lower()} "
                        f"ns={elapsed * results.LENGTH}")
            samples = ",".join([str(elapsed)] * results.LENGTH)
            rows.append(f"samples path={scene} lap={index} ns={samples}")
        rows.append(f"{client} scene={scene} frames={results.LAPS * results.LENGTH} "
                    f"avg_fps={1000 / millis:.2f} p50_ms={millis} p99_ms={millis}")
    return "".join(f"NT_TEST {line}\n" for line in rows)


class ResultsTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.out = Path(tmp.name) / "comparison"
        self.pairs = []
        for index in (0, 1):
            pair = []
            for name in ("modded", "optifine-tuned"):
                path = Path(tmp.name) / (name + str(index))
                path.write_text(fixture(name, index))
                pair.append(path)
            self.pairs.append(pair)

    def test_pooled(self):
        with contextlib.redirect_stdout(io.StringIO()):
            results.compare(self.pairs, self.out)
            results.verify(self.out)
        with self.out.with_suffix(".csv").open() as data:
            rows = list(csv.reader(data))
            self.assertEqual(len(rows), 1 + len(results.SCENES))
            self.assertEqual(rows[-1][3:6], ["285.71", "666.67", "2.3333"])
        with gzip.open(self.out.with_suffix(".frames.csv.gz"), "rt") as frames:
            self.assertEqual(sum(1 for _ in frames), 1 + 4 * len(results.SCENES) * results.LAPS * results.LENGTH)
        record = json.loads(self.out.with_suffix(".runs.json").read_text())
        self.assertEqual([r["first"] for r in record["trials"]], ["modded", "optifine-tuned"])
        self.assertEqual(results.percentile(range(1, 1001), 99.9), 999 / 1e6)

    def test_archive(self):
        with contextlib.redirect_stdout(io.StringIO()):
            results.compare(self.pairs, self.out)
            path = self.out.with_suffix(".csv")
            path.write_text(path.read_text().replace("2.3333", "9.9999"))
            with self.assertRaisesRegex(ValueError, "Summary differs"):
                results.verify(self.out)
            with gzip.open(self.out.with_suffix(".frames.csv.gz"), "wt") as frames:
                frames.write("trial,client,scene,lap,first,frame,ns\n")
            with self.assertRaisesRegex(ValueError, "Invalid or missing"):
                results.verify(self.out)

    def test_reject(self):
        for side, before, after in [
            (0, "c" * 64, "d" * 64), (1, "0" * 32, "1" * 32), (0, "first=true", "first=false"),
            (0, "rebuilds=0", "rebuilds=20"), (0, "time=6000", "time=1"),
            (1, "vbo=true", "vbo=true map=islands"), (0, "vbo=true", "vbo=true map=missing"),
            (1, "ofFastMath=true", "ofFastMath=false"), (1, "E: 72/73", "E: 0/73"),
            (0, "xyz=1", "xyz=9"), (0, "95.0", "70.0"), (0, "1200000", "900000"),
            (0, "Vulkan active", "Vulkan active (audit)"), (1, "NT_TEST PASS", "SYNC-HAZARD-WRITE"),
            (1, "3000000,3000000", "3000000,1"), (0, "p99_ms=1", "p99_ms=3"),
        ]:
            with self.subTest(field=before):
                path = self.pairs[0][side]
                content = path.read_text()
                self.assertIn(before, content)
                path.write_text(content.replace(before, after, 1))
                with self.assertRaises(ValueError):
                    results.compare(self.pairs, self.out)
                path.write_text(content)
        with self.assertRaises(ValueError):
            results.compare([self.pairs[0]] * 2, self.out)


if __name__ == "__main__":
    unittest.main()
