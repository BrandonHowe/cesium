"""Launch a disposable Forge world on an isolated software or hardware display."""
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import zipfile

from build import BUILD, CACHE, JAVA, JDK, ROOT, classpath, compile_java, dependencies, digest


def ctm_fixture(game):
    """Four diagnostic tiles for M5's one-dimensional connected texture rule."""
    import struct
    import zlib

    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    base = game / "resourcepacks" / "Connections"
    tiles = base / "assets/minecraft/mcpatcher/ctm/connections"
    tiles.mkdir(parents=True)
    (base / "pack.mcmeta").write_text('{"pack":{"pack_format":1,"description":"Connected tile test"}}')
    (tiles / "wool.properties").write_text("matchTiles=wool_colored_white\nmethod=horizontal\n"
                                            "tiles=0-3\nconnect=block\nfaces=sides\n")
    header = chunk(b"IHDR", struct.pack(">IIBBBBB", 16, 16, 8, 2, 0, 0, 0))
    for tile, rgb in enumerate(((255, 0, 0), (0, 255, 0), (0, 0, 255), (255, 0, 255))):
        scanlines = (b"\0" + bytes(rgb) * 16) * 16
        (tiles / f"{tile}.png").write_bytes(b"\x89PNG\r\n\x1a\n" + header +
                                           chunk(b"IDAT", zlib.compress(scanlines)) + chunk(b"IEND", b""))
    with (game / "options.txt").open("a") as settings:
        settings.write('resourcePacks:["Connections"]\n')


def software_libraries():
    paths = [JDK / "jre/lib/amd64", JDK / "jre/lib/amd64/server"]
    store = Path("/nix/store")
    if store.is_dir():
        for name in ["libx11", "libxext", "libxcursor", "libxrandr", "libxxf86vm",
                     "libxi", "libxinerama", "libglvnd", "libxtst", "libxrender", "vulkan-loader"]:
            paths.extend(sorted(p for p in store.glob("*-" + name + "-[0-9]*/lib")
                                if not p.parent.name.endswith("-dev") and
                                any(p.glob("*.so.*"))))
        paths.append(Path("/run/opengl-driver/lib"))
    return classpath(paths)


def paired(cp, options, output):
    """Each client has its own display, network namespace, JVM, options and world."""
    from concurrent.futures import ThreadPoolExecutor
    with tempfile.TemporaryDirectory(prefix="pair-", dir=CACHE) as directory:
        path = Path(directory)
        (path / "trial").write_text(os.urandom(16).hex())

        def run(jar):
            try:
                return smoke(cp, options, jar, path)
            except BaseException:
                (path / "abort").touch()
                raise

        with ThreadPoolExecutor(max_workers=2) as pool:
            runs = [pool.submit(run, jar) for jar in (None, output)]
            baseline, modded = (result.result() for result in runs)
            return modded, baseline


def report(cp, options, output):
    """Use the same packaged jar for both pairs. Archive only public benchmark measurements."""
    from copy import copy
    from results import compare
    with tempfile.TemporaryDirectory(prefix="first-pair-", dir=BUILD) as temp:
        first = tuple(shutil.copy2(log, temp) for log in paired(cp, options, output))
        reverse = copy(options)
        reverse.reverse = True
        second = paired(cp, reverse, output)
        compare([first, second], options.report)


def stutter(cp, options, output):
    """One long recording of one client. Keep the log under a name the caller chose."""
    from stutter import read, require, summarize
    folder = BUILD / "stutter"
    folder.mkdir(parents=True, exist_ok=True)
    saved = folder / (options.stutter + ".log")
    shutil.copyfile(smoke(cp, options, output), saved)
    # The optional G1 path counts its decisions separately. On the default
    # path every burst still has to issue the first request.
    flags = getattr(options, "jvm_arg", None) or []
    keep = "-Dcesium.keepWorldGc=true" in flags
    automatic_loads = "-Dcesium.g1WorldLoads=true" in flags
    left_to_g1 = 0
    data = read(saved)
    if options.flight_only:
        require(set(data["scenes"]) == {"travel"}, f"{saved}: expected only a flight")
        print(summarize([saved]), end="")
        print("Saved", saved)
        return
    require("switch" in data["scenes"] and data["changes"], f"{saved}: missing dimension changes")
    if "-Dterrain.stutterReturn=true" in flags:
        require("return" in data["scenes"], f"{saved}: missing flight after dimension changes")
    for change in data["changes"]:
        asked, skipped = int(change.get("requested", -1)), int(change.get("skipped", -1))
        automatic = int(change.get("automatic", 0))
        require(not automatic or (automatic_loads and not keep), f"{saved}: unexpected G1 load")
        if asked < 0:
            continue
        if keep:
            require(asked == 0 and skipped == 0, f"{saved}: a kept collection was rerouted")
        elif automatic:
            require(asked == int(change["loads"]) and 0 < automatic <= skipped <= asked,
                    f"{saved}: invalid G1 load counters")
            left_to_g1 += automatic
        elif change["loads"] == "1":
            require(asked == 1 and skipped == 0, f"{saved}: a single world change must collect")
        else:
            require(asked == 3 and 1 <= skipped <= 2, f"{saved}: a triple change skipped {skipped} of {asked}")
    if automatic_loads and not keep and "-XX:+UseG1GC" in flags:
        require(left_to_g1 > 0, f"{saved}: the optional G1 load path was never exercised")
    print(summarize([saved]), end="")
    print("Saved", saved)


def compare_screenshots(cp, options, output):
    """Render independent game sessions. No recording or scoring occurs in a timed trial."""
    from results import SCENES
    jars = [None, output]
    if options.reverse:
        jars.reverse()
    paths = {jar: smoke(cp, options, jar, return_capture=True) for jar in jars}
    left, right = paths[None], paths[output]
    table = right.parent / f"{left.name}-vs-{right.name}.csv"
    with tempfile.TemporaryDirectory(prefix="compare-", dir=BUILD) as temp:
        compile_java([ROOT / "tests/images/CompareFrames.java"], temp, Path(temp))
        data = subprocess.check_output([JAVA, "-Djava.awt.headless=true", "-Xmx320m", "-cp", temp,
                                        "CompareFrames", str(left), str(right), *SCENES], text=True)
    table.write_text(data)
    print(data, end="")
    print("RGB comparisons saved in", table)


def smoke(cp, options, output, pair=None, meter=None, return_capture=False):
    java_only, benchmark, gpu, variants = options.java_only, options.benchmark, options.gpu, options.variants
    fallback = bool(output and getattr(options, "check_fallback", False))
    vulkan = bool(output and options.vulkan and not fallback)
    fixed = getattr(options, "fixed_entities", False)
    lobby = getattr(options, "lobby", False)
    islands = getattr(options, "islands", False)
    hub = getattr(options, "hub", False)
    long_run = getattr(options, "stutter", None) is not None
    scenes = 4 if long_run else 2 if hub else 8 if lobby else 5 if fixed else 4
    flight_only = long_run and options.flight_only
    if flight_only:
        scenes = 1
    elif long_run and "-Dterrain.stutterReturn=true" in (getattr(options, "jvm_arg", None) or []):
        scenes += 1
    combined = bool((vulkan or fallback) and getattr(options, "with_optifine", False))
    shader_test = getattr(options, "check_shaders", False)
    if shader_test:
        vulkan = False  # Still request Vulkan at launch, but expect the shader pack to keep OpenGL.
    optifine = options.optifine if not output or combined else None
    label = "modded" if output else "forge"
    if optifine and not output:
        label = "optifine-default" if options.optifine_defaults else "optifine-tuned"
    screenshots = getattr(options, "screenshots", False)
    capture = ""
    if screenshots:
        folder = "islands" if islands else "forest"
        folder_name = "vulkan-m5" if combined else "vulkan" if vulkan else label
        if shader_test:
            folder_name = "shader-fallback" if combined else "shader-control"
        elif combined and fallback:
            folder_name = "m5-fallback"
        capture = str(BUILD / "screenshots" / folder / folder_name)
        print("Saving untimed frames in", capture)
    elif vulkan and options.audit:
        capture = str(BUILD / "vulkan-audit")
    files = dependencies("deps.lock")
    files.update(dependencies("smoke.lock"))
    libraries = [jar for name, jar in files.items() if not name.endswith(".zip")
                 and "SpecialSource" not in name and "natives-linux" not in name]
    with tempfile.TemporaryDirectory(prefix="smoke-", dir=CACHE) as temp:
        home = Path(temp)
        game = home / "game"
        mods = game / "mods"
        assets = home / "assets"
        natives = home / "natives"
        for path in [mods, assets / "indexes", natives, home / "tmp"]:
            path.mkdir(parents=True)
        (assets / "indexes/1.8.json").write_text('{"objects":{}}')
        distance, fps = (8, 260) if benchmark else (3, 35)
        if options.hills:
            distance = 16 if lobby else 12
        if long_run and getattr(options, "stutter_distance", None):
            distance = options.stutter_distance
        width, height = (1280, 720) if options.hills else (640, 360)
        if lobby:
            width, height = 1920, 1080
        if getattr(options, "resolution", None):
            width, height = options.resolution
        (game / "options.txt").write_text(f"useVbo:{str(not getattr(options, 'default_flags', False)).lower()}\nrenderDistance:{distance}\nenableVsync:false\n"
                                         f"maxFps:{fps}\nfullscreen:{str(lobby).lower()}\nfancyGraphics:{str(lobby).lower()}\n"
                                         f"fboEnable:{str(not options.direct).lower()}\n"
                                         "pauseOnLostFocus:false\nsnooperEnabled:false\n")
        if lobby:
            with (game / "options.txt").open("a") as settings:
                settings.write("guiScale:2\nfov:0.625\nparticles:0\nrenderClouds:false\n"
                               "ao:2\nmipmapLevels:4\nentityShadows:true\n")
        (game / "config").mkdir()
        (game / "config/splash.properties").write_text("enabled=false\n")
        for name, jar in files.items():
            if "natives-linux" in name:
                with zipfile.ZipFile(jar) as z:
                    for member in z.namelist():
                        if member.endswith("64.so"):
                            (natives / Path(member).name).write_bytes(z.read(member))
        if output:
            shutil.copyfile(output, mods / output.name)
        if optifine:
            # This jar stays local to the user's computer and is never packaged.
            shutil.copyfile(optifine, mods / "OptiFine_1.8.9_HD_U_M5.jar")
            if not options.optifine_defaults:
                # The lifecycle suite exercises the built-in framebuffer effects.
                # M5's Fast Render setting disables those effects in the game.
                fast_render = not shader_test and (not combined or options.compare)
                (game / "optionsof.txt").write_text(
                    f"ofRenderRegions:true\nofFastRender:{str(fast_render).lower()}\nofFastMath:true\n"
                    "ofSmartAnimations:true\nofSmoothFps:false\n"
                    f"ofSmoothWorld:{str(lobby).lower()}\n"
                    + ("ofClouds:3\nofFogType:2\nofFogStart:0.8\n" if lobby else ""))
        if combined and not options.hills:
            ctm_fixture(game)
        if shader_test:
            (game / "optionsshaders.txt").write_text("shaderPack=TestColors\n")
            shutil.copytree(ROOT / "tests/shaders", game / "shaderpacks/TestColors/shaders")
        compat = home / "compat"
        compile_java((ROOT / "tests/forgecompat").glob("*.java"), classpath(libraries), compat)
        libraries.insert(0, compat)
        classes = home / "test-classes"
        if meter:
            shutil.copyfile(meter, mods / meter.name)
            compile_java([ROOT / "tests/meter/MeterSmoke.java"], cp, classes)
        elif options.compare:
            compile_java([ROOT / "tests/control/Control.java", ROOT / "tests/control/Lobby.java",
                          ROOT / "tests/control/Islands.java", ROOT / "tests/control/Hub.java",
                          ROOT / "tests/control/Stutter.java",
                          ROOT / "tests/smoke/Scene.java",
                          ROOT / "tests/smoke/FrameAudit.java"], classpath([cp, files["authlib-1.5.21.jar"]]), classes)
        else:
            compile_java((ROOT / "tests/smoke").glob("*.java"), classpath([output, cp]), classes)
        with zipfile.ZipFile(mods / "test-harness.jar", "w") as z:
            for f in classes.rglob("*.class"):
                z.write(f, f.relative_to(classes).as_posix())
        env = dict(PATH=os.environ["PATH"], HOME=str(home), TMPDIR=str(home / "tmp"),
                   LD_LIBRARY_PATH=software_libraries(), ALSOFT_DRIVERS="null",
                   LIBGL_ALWAYS_SOFTWARE="1", GALLIUM_DRIVER="llvmpipe", LP_NUM_THREADS="1",
                   LANG="C.UTF-8", LC_ALL="C.UTF-8")
        limits = [] if getattr(options, "all_cores", False) else [
            "-XX:ActiveProcessorCount=2", "-XX:ParallelGCThreads=1"]
        # The long recording uses a launcher-sized heap, since collection
        # behavior is one of the things it measures.
        heap = ["-Xms512m", "-Xmx4096m"] if long_run else ["-Xmx1024m"]
        args = [JAVA, *heap, *limits, *getattr(options, "jvm_arg", []),
                "-Djava.library.path=" + str(natives), "-Duser.home=" + str(home),
                "-Djava.io.tmpdir=" + str(home / "tmp"), "-Djava.net.preferIPv4Stack=true",
                "-Dfml.disableVersionCheck=true", "-Dterrain.isolatedTest=true",
                "-Dterrain.suite=" + str(options.suite).lower(),
                "-Dterrain.client=" + label,
                "-Dterrain.fixedEntities=" + str(fixed).lower(),
                "-Dterrain.lobby=" + str(lobby).lower(),
                "-Dterrain.islands=" + str(islands).lower(),
                "-Dterrain.hub=" + str(hub).lower(),
                "-Dterrain.stutter=" + str(long_run).lower(),
                "-Dterrain.stutterFlightOnly=" + str(flight_only).lower(),
                f"-Dterrain.width={width}", f"-Dterrain.height={height}", f"-Dterrain.distance={distance}",
                "-Dterrain.defaultFlags=" + str(getattr(options, "default_flags", False)).lower(),
                *([] if getattr(options, "default_flags", False) else [
                    "-Dcesium.vulkan=" + str(vulkan or fallback or combined).lower(),
                    "-Dcesium.optifine=" + str(combined).lower()]),
                "-Dcesium.timings=" + str(vulkan and getattr(options, "timings", False)).lower(),
                "-Dterrain.expectFallback=" + str(fallback or shader_test).lower(),
                "-Dterrain.expectShader=" + str(shader_test).lower(),
                "-Dcesium.audit=" + str(vulkan and options.audit).lower(),
                "-Dterrain.capture=" + capture,
                "-Dterrain.screenshots=" + str(screenshots).lower(),
                "-Dterrain.direct=" + str(options.direct).lower(),
                "-Dterrain.pair=" + (str(pair) if pair else ""),
                "-Dterrain.first=" + str(bool(output) == options.reverse).lower(),
                "-Dterrain.variants=" + str(variants).lower(),
                "-Dterrain.ground=" + str(options.ground).lower(),
                "-Dterrain.moving=" + str(options.moving).lower(),
                "-Dterrain.hills=" + str(options.hills).lower(),
                "-Dterrain.gpu=" + str(gpu).lower(),
                "-Dterrain.benchmark=" + str(benchmark).lower(),
                "-Dcesium.javaOnly=" + str(java_only).lower(),
                "-cp", classpath(libraries), "net.minecraft.launchwrapper.Launch",
                "--version", "1.8.9", "--username", "TerrainTest", "--accessToken", "0",
                "--userProperties", "{}", "--gameDir", str(game), "--assetsDir", str(assets),
                "--assetIndex", "1.8", "--width", str(width), "--height", str(height),
                "--tweakClass", "net.minecraftforge.fml.common.launcher.FMLTweaker"]
        if gpu:
            runtime = home / "run"
            runtime.mkdir(mode=0o700)
            weston = shutil.which("weston")
            if not weston and shutil.which("nix-build"):
                weston = subprocess.check_output(
                    ["nix-build", "<nixpkgs>", "-A", "weston", "--no-out-link"], text=True
                ).strip() + "/bin/weston"
            if not weston or not shutil.which("Xwayland"):
                raise SystemExit("GPU testing requires Weston and Xwayland.")
            del env["LIBGL_ALWAYS_SOFTWARE"]
            # Fullscreen uses the desktop mode even when the requested window
            # is smaller. Windowed smoke tests still need space for F11.
            env["NT_WIDTH"] = str(width if lobby else max(1280, width))
            env["NT_HEIGHT"] = str(height if lobby else max(720, height))
            if vulkan and getattr(options, "single_gl", False):
                env["NT_SINGLE_GL"] = "1"
            env.update(NT_WESTON=weston, XDG_RUNTIME_DIR=str(runtime), GALLIUM_DRIVER="zink",
                       MESA_LOADER_DRIVER_OVERRIDE="zink", vblank_mode="0")
        # Only private displays and loopback are reachable from the test client.
        prefix = "variants-" if variants else "benchmark-" if benchmark else "smoke-"
        if options.hills:
            prefix += "ground-" if options.ground else "moving-" if options.moving else "hills-"
        if options.suite:
            prefix = "suite-"
        if options.compare:
            prefix = ("paired-" if pair else "comparison-") + label + "-"
            if lobby:
                prefix += ("hub-" if hub else "") + ("islands-" if islands else "lobby-")
            elif fixed:
                prefix += "fixed-"
            if lobby or getattr(options, "resolution", None):
                prefix += f"{width}x{height}-"
            if options.direct:
                prefix += "direct-"
        if meter:
            prefix = "meter-" + label + "-"
        if fallback:
            # Ask the native loader for validation with an empty search path.
            # Zink and the game can still use the system Vulkan driver.
            prefix = "fallback-" + prefix
            env["VK_LAYER_PATH"] = str(home / "tmp")
            env["CESIUM_VK_VALIDATION"] = "1"
        if vulkan:
            if combined:
                prefix = "m5-" + prefix
            prefix = ("audit-" if options.audit else "vulkan-") + prefix
            if options.audit:
                validation = os.environ.get("VK_LAYER_PATH")
                if not validation and shutil.which("nix-build"):
                    path = subprocess.check_output(["nix-build", "<nixpkgs>", "-A",
                            "vulkan-validation-layers", "--no-out-link"], text=True).strip()
                    validation = path + "/share/vulkan/explicit_layer.d"
                if validation:
                    env["VK_LAYER_PATH"] = validation
                env["CESIUM_VK_VALIDATION"] = "1"
                env["VK_LAYER_VALIDATE_SYNC"] = "1"
        if pair:
            env["NT_TIMEOUT"] = "600"
        if long_run:
            # Named after the recording so two of them can run side by side.
            prefix = "stutter-" + options.stutter + "-" + prefix
            env["NT_TIMEOUT"] = "1200"
        if screenshots:
            prefix = ("shaders-" if shader_test else "screenshots-") + prefix
        log = BUILD / (prefix + ("gpu-" if gpu else "") + ("java.log" if java_only else "native.log"))
        print("Starting isolated Forge client, log at", log, flush=True)
        with log.open("w") as out:
            if pair:
                trial = (pair / "trial").read_text()
                # Identify the exact mod tested, without disclosing any local path.
                mod = output or optifine
                print(f"NT_TEST pair={trial} mod_sha256={digest(mod) if mod else 'none'}", file=out, flush=True)
                if combined:
                    print(f"NT_TEST compatibility_sha256={digest(optifine)}", file=out, flush=True)
            result = subprocess.run(["unshare", "-Urnm", "--propagation", "private", "bash", str(ROOT / "tools/display.sh"), *args],
                                    cwd=game, env=env, stdout=out, stderr=subprocess.STDOUT)
        text = log.read_text(errors="replace")
        for line in text.splitlines():
            if ("NT_TEST" in line and "NT_TEST samples" not in line) or "[Cesium]" in line:
                print(line)
        if optifine:
            if "OptiFine_1.8.9_HD_U_M5" not in text and "OptiFine 1.8.9_HD_U_M5" not in text:
                raise SystemExit("The OptiFine release was not detected. See " + str(log))
            if shader_test:
                if ("[Shaders] Loaded shaderpack: TestColors" not in text or "[Shaders] Program loaded: final" not in text
                        or "NT_TEST shader color swap passed" not in text or "Vulkan active" in text
                        or (combined and "OptiFine shader pack uses OpenGL" not in text)):
                    raise SystemExit("The shader pack did not take the OpenGL path. See " + str(log))
            elif combined:
                if "OptiFine M5 compatibility, connected textures=true" not in text:
                    raise SystemExit("OptiFine connected textures were disabled. See " + str(log))
                # A selected pack can replace glass, which suppresses M5's default rule.
                packs = game / "resourcepacks"
                custom = packs.is_dir() and any(p.name != "Connections" for p in packs.iterdir())
                if not custom and "ConnectedTextures: mcpatcher/ctm/default/glass.properties" not in text:
                    raise SystemExit("OptiFine default connected glass was not active. See " + str(log))
            settings = game / "optionsof.txt"
            if not settings.exists():
                raise SystemExit("OptiFine did not save video settings. See " + str(log))
            values = dict(line.split(":", 1) for line in settings.read_text().splitlines() if ":" in line)
            keys = ["ofRenderRegions", "ofFastRender", "ofFastMath", "ofSmartAnimations",
                    "ofSmoothFps", "ofSmoothWorld"]
            line = "NT_TEST options " + " ".join(k + "=" + values.get(k, "?") for k in keys)
            print(line)
            with log.open("a") as out:
                print(line, file=out)
            if not options.optifine_defaults:
                for k in keys[:4]:
                    expected = str(fast_render).lower() if k == "ofFastRender" else "true"
                    if values.get(k) != expected:
                        raise SystemExit(f"Unexpected OptiFine setting {k}. See {log}")
        if fallback and ("Vulkan startup failed, keeping OpenGL" not in text or "Vulkan active" in text):
            raise SystemExit("Vulkan fallback was not exercised. See " + str(log))
        if vulkan and ("[Cesium] Vulkan active" not in text or "Vulkan failure" in text
                       or "Validation Error" in text or "VUID-" in text or "SYNC-HAZARD-" in text):
            raise SystemExit("Vulkan startup or validation failed. See " + str(log))
        if vulkan and options.audit:
            if "Khronos validation requested" not in text:
                raise SystemExit("Vulkan validation layer did not run. See " + str(log))
            expected = 2 * scenes + (10 if lobby and not hub else 0) if options.compare else 4 if options.hills else 45
            if lobby and not hub:
                # M5 has its own queue, terrain eligibility and update logic.
                checks = ["sky temperatures"]
                if not combined:
                    checks.extend(("material list refresh", "view grid alignment",
                                   "clean section scan", "moving eye visibility"))
                for hook in checks:
                    if hook + " verified" not in text:
                        raise SystemExit(f"Missing {hook} comparison. See {log}")
                if "NT_TEST wall depth=" not in text:
                    raise SystemExit("Missing wall update checks. See " + str(log))
                if "NT_TEST image capture=still-reused " not in text:
                    raise SystemExit("Missing stationary hit comparison. See " + str(log))
                uploads = re.search(r"direct quad uploads=(\d+) lit=(\d+)", text)
                if not uploads or min(map(int, uploads.groups())) < 1:
                    raise SystemExit("Missing direct particle or shadow upload. See " + str(log))
                labels = re.search(r"label hits=(\d+) builds=(\d+) releases=(\d+)", text)
                if (not labels or int(labels[1]) < 1 or int(labels[2]) <= 512 or labels[2] != labels[3]):
                    raise SystemExit("Label slot reuse and retirement were not verified. See " + str(log))
                if "terrain clipping enabled" in text:
                    cull = re.search(r"occlusion builds=(\d+) panels=(\d+) tested=(\d+) skipped=(\d+) total=(\d+)", text)
                    if not cull or min(map(int, cull.groups())) < 1 or int(cull[4]) >= int(cull[5]):
                        raise SystemExit("Terrain occlusion and clipping did not run. See " + str(log))
                if not re.search(r"sampler checks=[1-9]", text):
                    raise SystemExit("Missing sampler comparisons. See " + str(log))
                if ("indexed model textures enabled" in text and
                        not re.search(r"texture joins=[1-9]", text)):
                    raise SystemExit("Missing draw across player textures. See " + str(log))
                if not re.search(r"duplicate region checks=[1-9]", text):
                    raise SystemExit("Missing client chunk membership comparisons. See " + str(log))
                if not re.search(r"player light checks=[1-9]", text):
                    raise SystemExit("Missing player light comparisons. See " + str(log))
            if lobby and not hub and "NT_TEST 1024 vertex comparisons passed" not in text:
                raise SystemExit("Particle and shadow vertices were not compared. See " + str(log))
            if lobby and not hub and "NT_TEST player flag updates passed" not in text:
                raise SystemExit("Missing player flag checks. See " + str(log))
            if lobby and not hub and "NT_TEST name updates passed" not in text:
                raise SystemExit("Missing name update checks. See " + str(log))
            if text.count("NT_TEST image capture=") < expected:
                raise SystemExit("Incomplete Vulkan image comparison. See " + str(log))
        if meter:
            from captures import read
            captures = [read(f) for f in (game / "logs/frame-meter").glob("*.json")]
            if (sorted(r["end"] for r in captures) != ["manual", "menu", "timer"] or
                    "NT_TEST PASS F10 timer, manual, warmup cancel and pause menu" not in text):
                raise SystemExit("Missing frame meter recordings. See " + str(log))
            print("PASS three verified Frame Meter captures", label)
        if vulkan and not options.hills and not meter:
            if combined and ("NT_TEST M5 settings and shader menu passed" not in text or
                             "NT_TEST custom connected tiles passed" not in text or
                             "NT_TEST M5 terrain, actor and tile lists passed" not in text):
                raise SystemExit("Missing OptiFine compatibility coverage. See " + str(log))
            checks = ("NT_TEST F2 key captured", "NT_TEST F2 matches Vulkan", "NT_TEST X11 mismatch=0",
                      "NT_TEST depth clears and readback passed",
                      "NT_TEST keyboard press/release passed", "NT_TEST post effects=25",
                      "NT_TEST enchanted item, third person, anaglyph and fullscreen passed",
                      "NT_TEST tile entities and End portal passed")
            if any(check not in text for check in checks):
                raise SystemExit("Missing presentation, input or screen effect checks. See " + str(log))
        if any(s in text for s in ("/FATAL]", "Exception in thread", "java.lang.AssertionError",
                                   "Exception caught during firing event")):
            raise SystemExit("Unhandled error in the isolated client. See " + str(log))
        if options.suite and text.count("NT_TEST regions frames=") != 4:
            raise SystemExit("Incomplete scene suite. See " + str(log))
        if screenshots:
            if text.count("NT_TEST screenshot=") != 2 * scenes:
                raise SystemExit("Missing camera captures. See " + str(log))
        elif options.compare and text.count(" scene=") != scenes:
            raise SystemExit("Independent comparison incomplete. See " + str(log))
        if benchmark and not options.compare and "NT_TEST vanilla frames=" not in text:
            raise SystemExit("Benchmark produced no frame timings. See " + str(log))
        if result.returncode or "NT_TEST PASS" not in text:
            raise SystemExit("Forge smoke test failed. See " + str(log))
        return Path(capture) if return_capture else log
