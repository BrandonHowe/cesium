"""Build directly against pinned Forge 1.8.9 production (SRG) names with JDK 8."""
import argparse
import hashlib
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parent.parent
BUILD = ROOT / "build"
CACHE = Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")).resolve() / "cesium"
JDK = Path(os.environ["JAVA_HOME"]).resolve()
JAVA = str(JDK / "bin/java")
JAVAC = str(JDK / "bin/javac")
VERSION = "0.1.0"


def artifact(native, vulkan=False):
    classifier = "-vulkan" if vulkan else "" if native else "-java"
    return BUILD / "libs" / ("cesium-1.8.9-" + VERSION + classifier + ".jar")


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def dependencies(lock):
    directory = CACHE / "deps"
    directory.mkdir(parents=True, exist_ok=True)
    files = {}
    for line in (ROOT / "tools" / lock).read_text().splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        checksum, name, url = line.split()
        path = directory / name
        if not path.exists() or digest(path) != checksum:
            print("Fetching", name, flush=True)
            with tempfile.NamedTemporaryFile(dir=directory, delete=False) as stream:
                tmp = Path(stream.name)
            try:
                subprocess.run(["curl", "-fsSL", "--proto", "=https", "--retry", "3",
                                "--connect-timeout", "15", "--max-time", "180",
                                "-o", str(tmp), url], check=True)
                if digest(tmp) != checksum:
                    raise SystemExit("Checksum mismatch for " + name)
                tmp.replace(path)
            finally:
                if tmp.exists():
                    tmp.unlink()
        files[name] = path
    return files


def classpath(files):
    return os.pathsep.join(map(str, files))


def prepare():
    files = dependencies("deps.lock")
    mapper = files.pop("SpecialSource-1.8.5-shaded.jar")
    mappings = files.pop("mcp-1.8.9-srg.zip")
    # All game files, including derived compile-time jars, stay outside the repo.
    mapped = CACHE / ("srg-" + digest(ROOT / "tools/deps.lock")[:12])
    mapped.mkdir(parents=True, exist_ok=True)
    for key in ["minecraft-1.8.9.jar", "forge-1.8.9-11.15.1.2318-1.8.9-universal.jar"]:
        target = mapped / key
        if not target.is_file() or not zipfile.is_zipfile(target):
            print("Mapping", key, flush=True)
            with tempfile.TemporaryDirectory(dir=mapped) as work:
                srg = Path(work) / "joined.srg"
                with zipfile.ZipFile(mappings) as archive:
                    srg.write_bytes(archive.read("joined.srg"))
                out = Path(work) / key
                subprocess.run([JAVA, "-Xmx512m", "-jar", str(mapper),
                                "--in-jar", str(files[key]), "--out-jar", str(out),
                                "--srg-in", str(srg)], stdout=subprocess.DEVNULL, check=True)
                out.replace(target)
        files[key] = target
    return classpath(files.values())


def compile_java(sources, cp, output, *options):
    output.mkdir(parents=True, exist_ok=True)
    subprocess.run([JAVAC, "-encoding", "UTF-8", "-proc:none", "-g:source,lines",
                    "-Xlint:all,-path,-options", "-cp", cp, "-d", str(output),
                    *options, *map(str, sorted(sources))], check=True)


def build(cp, native, vulkan=False):
    output = artifact(native, vulkan)
    with tempfile.TemporaryDirectory(dir=BUILD) as temp:
        work = Path(temp)
        classes = work / "classes"
        headers = work / "headers"
        headers.mkdir()
        source = ROOT / "java/terrain"
        compile_java([*source.glob("client/*.java"), *source.glob("launch/*.java"), *source.glob("vulkan/*.java")],
                     cp, classes, "-h", str(headers))
        if native:
            if platform.system() != "Linux" or platform.machine() != "x86_64":
                raise SystemExit("Native builds require Linux x86_64. Use ./build.sh --java-only.")
            lib = classes / "natives/linux-x86_64/libcesium.so"
            lib.parent.mkdir(parents=True)
            subprocess.run([os.environ.get("CXX", "g++"), "-std=c++17", "-O3",
                            "-fPIC", "-fvisibility=hidden", "-fno-exceptions", "-fno-rtti",
                            "-Wall", "-Wextra", "-shared", "-I" + str(headers),
                            "-I" + str(JDK / "include"), "-I" + str(JDK / "include/linux"),
                            str(ROOT / "native/terrain.cpp"), str(ROOT / "native/walk.cpp"), "-Wl,--as-needed", "-ldl",
                            "-o", str(lib)], check=True)
            # Nix's compiler wrapper embeds local library directories. glibc is
            # the only runtime dependency, so no private runpath is needed.
            if Path("/nix/store").is_dir():
                patch = shutil.which("patchelf") or next(
                    Path("/nix/store").glob("*-patchelf-*/bin/patchelf"), None)
                if patch:
                    subprocess.run([str(patch), "--remove-rpath", str(lib)], check=True)
            if vulkan:
                from vulkan import compile_backend, shader_compiler
                shader_compiler(dependencies("vulkan.lock"), headers, classes)
                compile_backend(ROOT, headers, JDK, lib.with_name("libcesiumvk.so"))
            chain = windows_toolchain()
            if chain:
                from windows import build_terrain, build_vulkan
                dlls = classes / "natives/windows-x86_64"
                build_terrain(chain, ROOT, headers, JDK, dlls / "cesium.dll")
                if vulkan:
                    build_vulkan(chain, ROOT, headers, JDK, dlls / "cesiumvk.dll", dependencies("windows.lock"))
        shutil.copytree(ROOT / "resources", classes, dirs_exist_ok=True)
        shutil.copy(ROOT / "LICENSE", classes / "LICENSE")
        manifest = ("Manifest-Version: 1.0\r\n"
                    "FMLCorePlugin: terrain.launch.TerrainPlugin\r\n"
                    "FMLCorePluginContainsFMLMod: true\r\n\r\n")
        return package(work, classes, output, manifest)


WINDOWS = {"mode": "auto"}


def windows_toolchain():
    """The MinGW-w64 cross compiler, found once. Missing is fatal only with --windows."""
    if "chain" not in WINDOWS:
        from windows import toolchain
        mode = WINDOWS["mode"]
        WINDOWS["chain"] = None if mode == "off" else toolchain(mode == "required")
        if WINDOWS["chain"] is None and mode == "required":
            raise SystemExit("--windows needs x86_64-w64-mingw32-g++ (MINGW_CXX) or nix pkgsCross.")
        if WINDOWS["chain"] is None and mode == "auto":
            print("Warning: no MinGW-w64 toolchain, packaging Linux natives only. "
                  "Use --windows to require Windows natives.", flush=True)
    return WINDOWS["chain"]


def package(work, classes, output, manifest):
    output.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(work / output.name, "w") as jar:
        def add(name, data):
            entry = zipfile.ZipInfo(name, date_time=(2020, 1, 1, 0, 0, 0))
            jar.writestr(entry, data, compress_type=zipfile.ZIP_DEFLATED)
        add("META-INF/MANIFEST.MF", manifest.encode("ascii"))
        for path in sorted(classes.rglob("*")):
            if path.is_file():
                add(path.relative_to(classes).as_posix(), path.read_bytes())
    (work / output.name).replace(output)
    print("Built", output, flush=True)
    return output


def build_meter(cp, test):
    """Independent Java-only measurement mod usable in both clients."""
    output = BUILD / "libs" / ("frame-meter-1.8.9-" + VERSION + ".jar")
    with tempfile.TemporaryDirectory(dir=BUILD) as temp:
        work = Path(temp)
        classes = work / "classes"
        compile_java((ROOT / "java/terrain/meter").glob("*.java"), cp, classes)
        shutil.copy(ROOT / "LICENSE", classes / "LICENSE")
        package(work, classes, output, "Manifest-Version: 1.0\r\n\r\n")
        if test:
            tests = work / "tests"
            compile_java([ROOT / "tests/meter/CaptureTest.java"], classpath([cp, output]), tests)
            subprocess.run([JAVA, "-ea", "-cp", classpath([tests, output]), "terrain.meter.CaptureTest",
                            str(work / "samples")], check=True)
            subprocess.run([sys.executable, str(ROOT / "tests/meter/CaptureFilesTest.py"),
                            str(work / "samples")], check=True)
    return output



def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--vulkan", action="store_true", help="build the Vulkan edition and enable it in hardware tests")
    parser.add_argument("--check-fallback", action="store_true", help="test startup with a missing Vulkan layer")
    parser.add_argument("--check-shaders", action="store_true",
                        help="test the OpenGL fallback with a local M5 jar and a small test shader pack")
    parser.add_argument("--audit", action="store_true", help="compare the Vulkan frame with simultaneous OpenGL output")
    parser.add_argument("--screenshots", action="store_true",
                        help="save matching, untimed 1080p views from separate stock or OptiFine and Vulkan clients")
    parser.add_argument("--java-only", action="store_true", help="omit the native libraries")
    parser.add_argument("--windows", action="store_true",
                        help="require the Windows x86-64 natives (otherwise added when MinGW-w64 is available)")
    parser.add_argument("--no-windows", action="store_true", help="package only the Linux natives")
    parser.add_argument("--meter", action="store_true",
                        help="build the independent Java frame-time recorder, optionally test with --smoke")
    parser.add_argument("--test", action="store_true", help="test the packaged mod")
    parser.add_argument("--smoke", action="store_true", help="run a private offline Forge test on Xvfb")
    parser.add_argument("--benchmark", action="store_true", help="compare full frame times in the isolated software client")
    parser.add_argument("--gpu", action="store_true", help="use hardware Mesa Zink for the isolated client")
    parser.add_argument("--variants", action="store_true", help="compare four submission paths on the GPU")
    parser.add_argument("--hills", action="store_true", help="GPU benchmark in a generated landscape at 1280x720")
    parser.add_argument("--moving", action="store_true", help="repeat the same camera sweep in each landscape sample")
    parser.add_argument("--ground", action="store_true", help="repeat the moving benchmark at ground level")
    parser.add_argument("--compare", action="store_true", help="measure separate GPU launches with and without the mod")
    parser.add_argument("--paired", action="store_true", help="alternate short camera passes between two warmed clients")
    parser.add_argument("--report", type=Path, metavar="STEM",
                        help="measure --vulkan --paired --lobby in both starting orders and save verified frame data")
    parser.add_argument("--islands", action="store_true",
                        help="run the --lobby workloads over sparse floating islands in an empty world")
    parser.add_argument("--lobby", action="store_true",
                        help="compare eight views with 16 chunks, Fancy graphics and simulated players at 1080p")
    parser.add_argument("--hub", action="store_true",
                        help="replace the --lobby scenes with a crowded hub of 438 entities and 541 block entities")
    parser.add_argument("--stutter", metavar="NAME",
                        help="record long frame-time tails, collections and allocation in chunk travel, the crowded "
                             "hub and world changes, then save build/stutter/NAME.log")
    parser.add_argument("--stutter-distance", type=int, choices=(16, 24, 32),
                        help="render distance for --stutter, in chunks (default 16)")
    parser.add_argument("--flight-only", action="store_true",
                        help="with --stutter, stop after recording the initial flight")
    parser.add_argument("--jar", type=Path, metavar="JAR",
                        help="with --stutter, test this already built renderer jar instead of the current sources")
    parser.add_argument("--control", action="store_true",
                        help="with --stutter, run the client without Cesium")
    parser.add_argument("--jvm-arg", action="append", default=[], metavar="ARG",
                        help="extra JVM argument for the isolated test client, repeatable")
    parser.add_argument("--resolution", metavar="WIDTHxHEIGHT", help="override resolution in a comparison run")
    parser.add_argument("--timings", action="store_true", help="enable optional Vulkan GPU timestamp queries in tests")
    parser.add_argument("--all-cores", action="store_true", help="let the test JVM use the host CPU count and GC defaults")
    parser.add_argument("--default-flags", action="store_true",
                        help="launch without -Dcesium.vulkan/-Dcesium.optifine to test zero-config defaults")
    parser.add_argument("--single-gl", action="store_true", help="disable Mesa GL threading in the Vulkan test client")
    parser.add_argument("--fixed-entities", action="store_true",
                        help="control mob spawning and add a 100-mob shot to comparison runs")
    parser.add_argument("--direct", action="store_true", help="disable offscreen framebuffers in both comparison worlds")
    parser.add_argument("--reverse", action="store_true",
                        help="reverse client order in --compare or the starting lap in --paired")
    parser.add_argument("--suite", action="store_true", help="alternate the two renderers in four GPU scenes")
    parser.add_argument("--optifine", type=Path, metavar="JAR", help="compare against a local 1.8.9 HD U M5 jar")
    parser.add_argument("--with-optifine", action="store_true",
                        help="also load that M5 jar in the Vulkan comparison client for connected textures")
    parser.add_argument("--optifine-defaults", action="store_true", help="use default OptiFine performance options")
    args = parser.parse_args()
    if args.windows and (args.no_windows or args.java_only):
        parser.error("--windows adds natives and excludes --no-windows and --java-only")
    WINDOWS["mode"] = "required" if args.windows else "off" if args.no_windows else "auto"
    if args.check_shaders:
        args.with_optifine = args.islands = args.screenshots = True
    if args.with_optifine:
        if not args.optifine or args.meter or args.optifine_defaults:
            parser.error("--with-optifine requires --optifine JAR and the tuned renderer comparison")
        args.vulkan = True
    if args.screenshots:
        if args.meter or args.audit or args.report or args.paired or args.timings or args.check_fallback:
            parser.error("--screenshots runs two standalone clients without profiling or simultaneous rendering")
        args.vulkan = args.lobby = True
    if args.stutter is not None:
        if (args.audit or args.report is not None or args.screenshots or args.meter or args.paired or args.hub
                or args.check_fallback or args.reverse or args.java_only or not args.stutter
                or Path(args.stutter).name != args.stutter):
            parser.error("--stutter NAME is its own workload and NAME is a plain file stem")
        if args.jar and (args.control or not args.jar.is_file()):
            parser.error("--jar expects an existing renderer jar and excludes --control")
        args.vulkan = args.lobby = True
    elif args.jar or args.control or args.stutter_distance or args.flight_only:
        parser.error("--jar, --control, --flight-only and --stutter-distance belong to --stutter")
    if args.hub:
        if args.report is not None or args.screenshots or args.meter:
            parser.error("--hub is a --compare, --paired or --audit workload")
        args.lobby = True
    if args.islands:
        args.lobby = True
    if args.meter:
        if args.paired or args.compare or args.lobby or args.audit or args.check_fallback or args.hills or args.report \
                or args.variants or args.suite or args.moving or args.ground or args.reverse or args.fixed_entities \
                or args.benchmark:
            parser.error("--meter runs its own --smoke check independently of renderer benchmarks")
        if args.vulkan and args.optifine:
            parser.error("Use separate --meter --smoke clients for Vulkan and OptiFine")
        if (args.vulkan or args.optifine) and not args.smoke:
            parser.error("--meter needs --smoke to run an extra renderer")
    if args.report is not None:
        if args.audit or args.timings or args.reverse or args.optifine_defaults:
            parser.error("--report already runs both orders and excludes --audit, --timings and --optifine-defaults")
        if not args.report.name or args.report.is_dir() or args.report.suffix:
            parser.error("--report expects an output file stem without an extension")
        args.vulkan = args.lobby = args.paired = True
    if args.lobby:
        args.fixed_entities = True
    if args.check_fallback:
        if args.compare or args.paired or args.audit or args.benchmark or args.hills or args.fixed_entities \
                or (args.optifine and not args.with_optifine):
            parser.error("--check-fallback is a standalone smoke test")
        if args.with_optifine:
            args.islands = args.lobby = args.fixed_entities = args.screenshots = True
        args.vulkan = args.smoke = True
    if args.audit:
        args.vulkan = True
    if args.vulkan and (args.java_only or args.variants or args.suite):
        parser.error("Vulkan requires a native build and its own comparison runs")
    if args.vulkan and (args.smoke or args.benchmark):
        args.gpu = True
    if args.optifine_defaults and not args.optifine:
        parser.error("--optifine-defaults requires --optifine JAR")
    if args.optifine:
        args.optifine = args.optifine.expanduser().resolve()
        if not args.optifine.is_file() or not zipfile.is_zipfile(args.optifine):
            parser.error("expected a local OptiFine 1.8.9 HD U M5 jar")
        with zipfile.ZipFile(args.optifine) as archive:
            if ("optifine/OptiFineForgeTweaker.class" not in archive.namelist() or
                    "changelog.txt" not in archive.namelist() or
                    not archive.read("changelog.txt").startswith(b"OptiFine 1.8.9_HD_U_M5")):
                parser.error("expected the release version of OptiFine 1.8.9 HD U M5")
        # A combined lifecycle test uses M5 with framebuffers enabled.
        # Paired comparisons still keep both clients' tuned settings.
        if not (args.with_optifine and args.smoke):
            args.compare = not args.meter
    if args.paired or args.fixed_entities:
        args.compare = True
    if args.suite:
        if args.variants or args.moving or args.ground or args.reverse or args.compare:
            parser.error("--suite supplies its own scenes and comparison order")
        args.hills = True
    if args.reverse:
        args.compare = True
    if args.timings and (not args.vulkan or args.check_fallback):
        parser.error("--timings requires a Vulkan test")
    if args.single_gl and (not args.vulkan or args.check_fallback):
        parser.error("--single-gl is specific to Vulkan runs")
    if args.resolution:
        if not args.compare:
            parser.error("--resolution requires a comparison")
        dims = args.resolution.lower().split("x")
        if len(dims) != 2 or not all(v.isdecimal() and 320 <= int(v) <= 8192 for v in dims):
            parser.error("--resolution requires WIDTHxHEIGHT between 320 and 8192 per axis")
        args.resolution = tuple(map(int, dims))
    if args.direct and not args.compare:
        parser.error("--direct requires --compare, --paired or --optifine")
    if args.compare:
        if args.ground or args.moving or args.variants:
            parser.error("--compare supplies its own camera paths")
        args.hills = True
    if args.ground:
        args.moving = True
    if args.moving:
        args.hills = True
    if args.variants and args.java_only:
        parser.error("--variants requires the native build")
    if args.variants or args.hills:
        args.benchmark = args.gpu = True
    if args.gpu and not (args.smoke or args.benchmark):
        parser.error("--gpu requires --smoke or --benchmark")
    if b"javac 1.8." not in subprocess.check_output([JAVAC, "-version"], stderr=subprocess.STDOUT):
        raise SystemExit("Point JAVA_HOME at JDK 8.")
    BUILD.mkdir(exist_ok=True)
    cp = prepare()
    if args.meter:
        meter = build_meter(cp, args.test)
        if args.smoke:
            from smoke import smoke
            renderer = build(cp, True, True) if args.vulkan else None
            smoke(cp, args, renderer, meter=meter)
        return
    if args.stutter is not None and (args.jar or args.control):
        from smoke import stutter
        stutter(cp, args, None if args.control else args.jar.resolve())
        return
    output = build(cp, not args.java_only, args.vulkan)
    if args.test:
        test_cp = classpath([output, cp])
        with tempfile.TemporaryDirectory(dir=BUILD) as tmp:
            compile_java((ROOT / "tests/terrain").rglob("*.java"), test_cp, Path(tmp))
            subprocess.run([JAVA, "-Xcheck:jni", "-ea", "-cp", classpath([tmp, test_cp]),
                            "terrain.client.ModTest", "java" if args.java_only else "native"], check=True)
            subprocess.run([JAVA, "-Xms256m", "-Xmx256m", "-XX:+UseG1GC", "-XX:+ExplicitGCInvokesConcurrent",
                            "-cp", classpath([tmp, test_cp]), "terrain.client.WorldMemoryTest"],
                           check=True, timeout=30)
            for mode in ("g1", "parallel", "keep", "small"):
                collector = "-XX:+UseParallelGC" if mode == "parallel" else "-XX:+UseG1GC"
                heap = "-Xmx256m" if mode == "small" else "-Xmx1536m"
                subprocess.run([JAVA, "-Xms64m", heap, collector, "-Dcesium.g1WorldLoads=true",
                                "-Dcesium.keepWorldGc=" + str(mode == "keep").lower(),
                                "-cp", classpath([tmp, test_cp]), "terrain.client.WorldMemoryTest", mode],
                               check=True, timeout=30)
            if args.vulkan:
                from vulkan import packages
                subprocess.run([sys.executable, ROOT / "tests/vulkan/ResultsTest.py"], check=True)
                subprocess.run([sys.executable, ROOT / "tests/vulkan/StutterTest.py"], check=True)
                for case in ("PackingTest", "SlabTest", "StreamTest", "RingTest"):
                    check = Path(tmp) / case
                    subprocess.run([os.environ.get("CXX", "g++"), "-std=c++17", "-O2", "-Wall", "-Wextra",
                                    "-I" + str(ROOT / "native/vulkan"), ROOT / "tests/vulkan" / (case + ".cpp"),
                                    "-o", check], check=True)
                    subprocess.run([check], check=True)
                subprocess.run([JAVA, "-Dcesium.vulkan=true", "-cp", classpath([tmp, test_cp]),
                                "terrain.vulkan.HookTest"], check=True)
                subprocess.run([JAVA, "-Dcesium.vulkan=true", "-cp", classpath([tmp, test_cp]),
                                "terrain.vulkan.TileCacheTest"], check=True)
                subprocess.run([JAVA, "-Dcesium.vulkan=true", "-cp", classpath([tmp, test_cp]),
                                "terrain.vulkan.ShadowTest"], check=True)
                subprocess.run([JAVA, "-Dcesium.vulkan=true", "-cp", classpath([tmp, test_cp]),
                                "terrain.vulkan.CommandRingTest"], check=True)
                compiler, flags = packages()
                occlusion = Path(tmp) / "OcclusionTest"
                subprocess.run([os.environ.get("CXX", "g++"), "-std=c++17", "-O2", "-Wall", "-Wextra",
                                "-Wno-missing-field-initializers", "-I" + str(ROOT / "native/vulkan"),
                                ROOT / "tests/vulkan/OcclusionTest.cpp", *flags, "-o", occlusion], check=True)
                subprocess.run([occlusion], check=True, timeout=30)
                recorder = Path(tmp) / "RecorderTest"
                subprocess.run([os.environ.get("CXX", "g++"), "-std=c++17", "-O2", "-pthread", "-Wall", "-Wextra",
                                "-Wno-missing-field-initializers", "-I" + str(ROOT / "native/vulkan"),
                                ROOT / "tests/vulkan/RecorderTest.cpp", ROOT / "native/vulkan/recorder.cpp",
                                *flags, "-o", recorder], check=True)
                subprocess.run([recorder], check=True, timeout=30)
                subprocess.run([JAVA, "-cp", classpath([tmp, test_cp]), "terrain.vulkan.EffectTest",
                                CACHE / "deps/minecraft-1.8.9.jar", compiler, tmp], check=True)

    if args.smoke or args.benchmark:
        from smoke import smoke
        if args.report is not None:
            from smoke import report
            report(cp, args, output)
            return
        if args.stutter is not None:
            from smoke import stutter
            stutter(cp, args, output)
            return
        if args.paired:
            from smoke import paired
            paired(cp, args, output)
            return
        if args.screenshots:
            from smoke import compare_screenshots
            compare_screenshots(cp, args, output)
            return
        if args.compare and not args.reverse:
            smoke(cp, args, None)
        smoke(cp, args, output)
        if args.reverse:
            smoke(cp, args, None)


if __name__ == "__main__":
    main()
