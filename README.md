# Native Terrain

Native Terrain is an experimental client-side renderer for **Minecraft Java Edition 1.8.9, Forge 11.15.1.2318 and Java 8**. The Vulkan edition handles world geometry, players, particles, the sky, items, text, the HUD, menus, post-processing and presentation. A smaller OpenGL edition accelerates terrain. The game still runs its usual simulation, input handling, networking, models and resource system. Forge and its mods remain visible to servers.

[Benchmark results and reproduction instructions](BENCHMARKS.md) cover four player workloads and four landscape views at 1920×1080, on a dense forest and a sparse floating-island map. Both the match and lobby have a second route with a moving camera and players crossing block and chunk boundaries. The tests run complete clients. They do not measure a live Hypixel session.

## Install the Vulkan edition

Use a separate **Linux x86-64** Forge instance with a working X11 or Xwayland display, the stock LWJGL 2 client, working OpenGL and a hardware Vulkan 1.3 driver with dynamic rendering and X11 presentation. The native code uses the system Vulkan loader, OpenGL dispatcher, X11 and C++ runtime. Other operating systems and native Wayland windows have no Vulkan backend in this build.

1. Close the test instance. Start with a clean Forge profile. For OptiFine M5, see the optional setup below.
2. Put only `native-terrain-1.8.9-0.1.0-vulkan.jar` from `build/libs` in that instance's `mods` directory. Choose one Native Terrain edition.
3. Add `-Dnativeterrain.vulkan=true` to the instance's **JVM arguments**. Without this flag the Vulkan edition uses its OpenGL path.
4. Set **Options → Video Settings → Use VBOs** to **ON**. Enter a world, press **F3** and look for **Native Terrain - Vulkan**. The log should contain `Vulkan active` with the GPU name and `Vulkan presented first frame`.
5. For a throughput comparison, use the same resolution, FOV, view distance and graphics options in both clients. Set Max Framerate to Unlimited and turn off VSync. Let nearby chunks finish loading. Restore your preferred cap for normal play.

On the tested Mesa Zink setup the Vulkan client performed best with the per-instance environment variable `mesa_glthread=false`. The compatibility context makes frequent state queries. This is an optional Mesa tuning choice. Do not set it system-wide.

**F9** toggles terrain batching and resets the 512-frame timing window. It leaves the active graphics API and terrain uploads in place. To switch to OpenGL, remove the Vulkan JVM argument and restart. For an unmodified Forge comparison, remove the jar too. The debug overlay shows median (p50) and 99th-percentile (p99) frame times. Lower is better. The key can be rebound in Controls.

### Connected textures with OptiFine M5

The experimental compatibility mode uses **your local OptiFine 1.8.9 HD U M5 jar** alongside the Vulkan jar. Install both jars in the same test instance and set both JVM arguments.

```text
-Dnativeterrain.vulkan=true -Dnativeterrain.optifine=true
```

Keep Use VBOs on. Start with antialiasing, anisotropic filtering and shader packs off. Turn on Connected Textures in OptiFine. Look for both `OptiFine M5 compatibility, connected textures=true` and `Vulkan active` in the log. OptiFine selects connected textures, renders its sky and decides which sections to use for terrain, entities and block entities. Native Terrain accelerates the search and draws those lists. Vulkan uses section-relative vertices, so the renderer bypasses OptiFine region buffers without changing the saved Render Regions option. Fast Render can stay on. Turn it off to use Minecraft's built-in framebuffer effects.

The player model optimization respects M5's display-list resets. Parts that M5 scales, retextures or animates use M5's own model transforms. The tests cover those branches and custom connected tiles. They cannot establish compatibility with every resource pack or other mod.

**OptiFine shader packs require OpenGL.** If M5 loads a shader pack at startup, Native Terrain leaves rendering to OptiFine. To change packs, restart without the Vulkan argument and open the normal shader menu. The shader menu explains this if opened during a Vulkan session. Antialiasing and anisotropic filtering also require the M5 OpenGL path. The mod leaves their settings untouched and explains how to switch renderers if you select them during a Vulkan session. The OpenGL fallback does not provide Vulkan acceleration. This mode has been tested with default connected glass, a custom resource pack with a horizontal tile rule, and a simple custom shader fallback. Other M5 features and third-party shader packs may behave differently.

### Reducing pauses on Java 8

For stalls while moving through dense terrain, first check the render distance and leave terrain batching enabled. The current Vulkan build [sizes its terrain cache for the GPU](BENCHMARKS.md#terrain-cache-at-24-chunks) on startup. On the tested RTX 2060 it grows on demand up to 1,024 MiB in Minecraft vertex units. Remove any smaller `-Dnativeterrain.cacheMiB` override to use that default. On the older hub build, `-Dnativeterrain.cacheMiB=1024` reproduced the larger limit on that GPU. This setting is independent of the Java heap.

Try the automatic cache with your existing Java settings first. In the 24-chunk flight, G1 reduced the number of long pauses further but increased the number of frames over 6.95 ms. For the [tested G1 setup](BENCHMARKS.md#java-8-collector-comparison), set the instance's minimum memory to **2,048 MiB** and maximum to **4,096 MiB** in Prism Launcher. Keep the renderer arguments above. If the profile already specifies a collector, select only one. Add these JVM arguments to the test instance and restart.

```text
-XX:+UseG1GC -XX:MaxGCPauseMillis=12 -XX:+ExplicitGCInvokesConcurrent -Dnativeterrain.g1WorldLoads=true
```

The first three arguments select and tune G1. The 12 ms pause target is a goal the JVM can exceed. The last argument lets G1 choose when to collect on entry into a world while at least one third of the heap and at least 512 MiB are free. It can keep more old worlds in memory temporarily. Disconnects and integrated server startup follow the usual burst rule. The mod leaves the launcher's settings alone.

For a comparison with G1 alone, remove the last argument. To restore Minecraft's collection requests as well, add `-Dnativeterrain.keepWorldGc=true`. The [offline results](BENCHMARKS.md#java-8-collector-comparison) include a long frame with the revised mod on the default Parallel collector. Check frame times on your own system before keeping a change.

### Compatibility and recovery

* The Vulkan path keeps a live OpenGL compatibility context for LWJGL, matrices, fixed-function state, importing textures and fallback geometry. It submits the intercepted game's draws and presents through Vulkan. It does not require a separate game executable.
* If native loading or Vulkan setup fails, check the log for the reason and the F3 line for the active renderer. The startup fallback keeps OpenGL available. After activation, driver failures, device loss and incompatible shaders can still end a session. Restart with the JVM argument removed if rendering breaks.
* The transformer targets this specific release. It skips its renderer hooks when it detects OptiFine unless you request the M5 mode above and the version matches. Unmodified third-party OpenGL calls can bypass the Vulkan renderer. Custom resource packs, other coremods, embedded displays and all driver combinations have not been verified. Start with a disposable world and stock resources.
* By default the mod keeps the first collection request in a burst of world changes. It can skip a repeat within one second when the heap has room and the old generation has grown little. The out-of-memory handler and shutdown always keep their own requests. With OptiFine installed and M5 mode off, the transformer leaves collection requests alone.
* The mod does not change the login, protocol, server tick rate, ping, movement or hit detection. It makes no promise of server invisibility or permission to play on a particular server.

## Measure your own game

The optional **Frame Meter** is an independent Java-only Forge mod. It can run in a profile with just OptiFine, with Native Terrain or with neither. Use it only where allowed. No server connection or account is needed to test it in a local world.

1. Put `frame-meter-1.8.9-0.1.0.jar` in each test instance's `mods` directory. Keep the two renderer mods in separate instances. Match the screen size, quality, FOV, FPS cap, resource pack, view distance and other mods.
2. Wait for the world and nearby players to load. Close menus and F3. Press **F10** in-game for four seconds of warmup and 30 seconds of recording. Repeat the same route in the other instance. The key can be changed under Controls.
3. Read the local action bar or the game log for FPS and frame time. A second F10 cancels during warmup or saves the measured part early. A menu, world change or resize interrupts a recording. Complete uninterrupted runs are best for comparisons.
4. Find the JSON in the instance's `logs/frame-meter` directory. It contains only video options, elapsed time, the stop reason, summary statistics and frame intervals. There are no addresses, coordinates, names or chat in the recording. The local filename includes the save time. Nothing is uploaded.

Print one recording or compare two with Python 3.

```sh
python3 tools/captures.py /path/to/first.json
python3 tools/captures.py /path/to/optifine.json /path/to/vulkan.json
```

The command recomputes results from the frame intervals, checks for differences in recorded video settings and warns about caps. It cannot match camera motion, resource packs, driver settings, lobby population or server activity. For live tests, collect several comparable runs and reverse the order. The meter measures client render intervals, including waits and stalls. It does not measure input latency or count physical monitor refreshes.

## Build

Use JDK 8, Python 3.8+, curl and a C++17 compiler for native builds. Set `JAVA_HOME` to the JDK 8 directory or use Nix with `<nixpkgs>` configured. Set `CXX` to choose the compiler. The Vulkan build also needs Vulkan, OpenGL and X11 development files, `pkg-config` and `glslangValidator`. With Nix the build resolves the graphics dependencies from nixpkgs.

| Command | Artifact in `build/libs` | Purpose |
| --- | --- | --- |
| `./build.sh --vulkan --test` | `native-terrain-1.8.9-0.1.0-vulkan.jar` | Optional Vulkan renderer plus both OpenGL paths |
| `./build.sh --test` | `native-terrain-1.8.9-0.1.0.jar` | OpenGL terrain acceleration with Linux x86-64 JNI and a Java fallback |
| `./build.sh --java-only --test` | `native-terrain-1.8.9-0.1.0-java.jar` | Java OpenGL terrain acceleration without native libraries |
| `./build.sh --meter --test` | `frame-meter-1.8.9-0.1.0.jar` | Optional independent frame recorder for either instance |

For the OpenGL editions follow the same install steps, substituting the chosen jar and omitting the Vulkan flag. On Linux, the accelerated OpenGL 3.2 path reports **JNI multi-draw**. The packaged libraries target SSE2. Hosts with older glibc or C++ runtimes may need a local rebuild.

The build verifies SHA-256 hashes in `tools/deps.lock`, `tools/smoke.lock` and `tools/vulkan.lock`. Dependencies and the compile-time SRG remapping stay under `$XDG_CACHE_HOME/native-terrain` or `~/.cache/native-terrain`. Game files, user assets, OptiFine and the test harness stay out of the jar. The Vulkan edition includes the Linux Shaderc library and license notices. The original `./test.sh` runs the independent JNI section experiment.

## How it works

* **Visibility.** Minecraft selects visibility roots and builds the section meshes. A native breadth-first search walks the circular section grid using portal and frustum tests. It emits ordered lists for four terrain layers and block entities. An unchanged start of the traversal can be reused if the grid, section versions, portal tests and camera planes still support the same decisions. When chunk builds finish between selection and drawing, the renderer updates layer membership in the selected order. It creates Java section records on demand. A rebuild request or grid change invalidates the relevant caches. The client tracks sections containing entities and retains the Java traversal for unsupported cases and comparison.
* **OptiFine M5.** A separate search respects M5's fog radius, height limit, float clipping planes and parent boxes. It returns the same section objects to M5 in breadth-first order. M5 tests terrain, entity and tile eligibility. The renderer indexes the resulting terrain list for native drawing, leaving translucent sorting to the game. Unrecognized grids, multiple roots and disabled clipping use M5's original search.
* **Terrain.** The client rebases 28-byte vertices about nearby region origins. It groups opaque faces by direction and plane at upload time. The renderer uses the eye derived from the current model-view transform to reject back faces conservatively. Transparency keeps the game's ordering, merging only consecutive compatible ranges.
* **Vulkan storage and draws.** A device-local buffer grows on demand. The compact path preserves position, color, UV and light bits in a 16-byte vertex with a lookup table that stays valid until the last dependent allocation retires. Unsupported data and table exhaustion use ordinary VBO geometry. C++ collects the visible ranges. `VK_EXT_multi_draw` is used where available, with indexed indirect and per-page alternatives.
* **Terrain clipping.** When the driver supports host multi-draw, the command worker tests opaque and cutout geometry in groups against the frustum and up to eight occluding rectangles. Only complete opaque tile coverage with depth writes can supply a rectangle. Gaps, angled faces, transparent blocks, nonstandard projections and exhausted work buffers fall back to drawing more geometry. This also keeps translucent draw order intact.
* **Stationary terrain.** When the camera stays still, the renderer can save the color and depth of opaque and cutout terrain. A hit requires the same matrices, draw ranges, mesh revisions, textures, samplers, fog and other draw state. The sky, transparent geometry, entities, particles, hand and UI still render every frame. Movement bypasses the cache.
* **Players and GUI.** Immutable model geometry, item meshes and formatted labels are reused while poses, light, color, text and equipment can change. Compatible model parts share indexed draws and use per-part transforms. With descriptor indexing, one draw can span multiple skins and armor textures. The renderer keeps draw order and uses individual bindings when the device lacks the required features or the frame fills its 512-entry texture table. A stock remote player can read both light channels from the same chunk. When several players share a chunk, the client inserts that square of active chunks once per scan. The set keeps the same entries and first-insertion order. The renderer checks player data updates and falls back for unusual names, models or lighting. Common nameplates combine their background and dim text, then draw bright text with depth testing. Resource reloads invalidate cached objects.
* **Uploads.** Stock particle and shadow quads can go directly from the game’s vertex buffer to the current frame. Other formats keep the generic path. On discrete GPUs the renderer measures upload size and time waiting on fences to choose between host memory types.
* **Frames.** The command worker records depth clears in draw order before the hand and overlays. The renderer imports GL resources, batches texture patches and translates the game's post-processing programs to SPIR-V. A worker records groups of Vulkan commands. With VSync off it can also submit and present while the client prepares subsequent work. The main pass can render into the acquired swapchain image. Intermediate targets remain available for effects, screenshots and incompatible surfaces.
* **World changes.** Minecraft calls `System.gc()` each time it loads a world. Server transfers can trigger several requests within a few ticks. By default the mod lets the first request run. It skips a repeat only within one second of the previous request returning, with at least one eighth of the maximum heap free. The [optional G1 mode](#reducing-pauses-on-java-8) can also skip the first request on entry with ample headroom. If the JVM exposes old-generation memory use, 16 MiB or more of growth also forces a new collection. The mod compares live usage with a reading taken immediately after the last request. This works on Java 8 G1 even when the JVM's reported usage after collection stays at zero. Out-of-memory recovery and shutdown keep their original calls.
* **Memory use during rendering.** Signs, heads, banners and chests can reuse one position for ten lighting queries. The OptiFine M5 path avoids creating temporary arrays and boxing numbers for common Forge calls. These changes reduce temporary allocations. [The frame consistency tests](BENCHMARKS.md#frame-consistency) explain when that helps and where long pauses remained.
* **Memory.** The original section VBOs remain available for cache misses, unusual formats and F9. On discrete Vulkan GPUs the terrain cache grows on demand. The default limit targets one eighth of the largest device-local heap at the chosen vertex stride. It is clamped to 384–1,024 MiB in units of the original 28-byte vertices. With 16-byte packing, 1,024 MiB of logical terrain fits in about 585 MiB of Vulkan vertex storage. Integrated GPUs and the audit path keep the 384 MiB Vulkan limit. The OpenGL edition uses 128 MiB. If the driver rejects an expansion for lack of device memory, existing pages stay valid and excess sections use their original VBOs. The [24-chunk flight](BENCHMARKS.md#terrain-cache-at-24-chunks) shows the cost of that fallback. Device memory also holds textures, targets, streams, the model cache and temporary old allocations until fences signal. At 1920×1080 a stationary snapshot takes about 16 MiB. The optional label buffer takes 8 MiB and the alternate upload streams can use 64 MiB of host memory. The terrain budget is not a total memory limit.

[Metal189's architecture](https://github.com/bomberfish/metal189/blob/main/docs/ARCHITECTURE.md) informed the visibility and batching experiments. This project targets Forge on Linux and uses its own native code and shaders.

## Diagnostics

Change JVM arguments before launch. Each switch is independent unless noted. Keep the defaults for the primary comparison.

| JVM argument | Effect |
| --- | --- |
| `-Dnativeterrain.timings=true` | Add GPU timestamps and CPU wait statistics to Vulkan diagnostics. Queries add work. |
| `-Dnativeterrain.noOcclusion=true` | Skip fine terrain clipping and occlusion on the command worker. |
| `-Dnativeterrain.noStateHints=true` | Read the model texture, light coordinates and white color back from OpenGL even immediately after setting them. Audit mode checks known values against OpenGL. |
| `-Dnativeterrain.noStateCache=true` | Read the OpenGL state again on each draw. |
| `-Dnativeterrain.noItems=true` | Disable held-item mesh caching. |
| `-Dnativeterrain.coarseFaces=true` | Cull section faces without finer plane ranges. |
| `-Dnativeterrain.serial=true` | Record and submit Vulkan commands on the render thread. |
| `-Dnativeterrain.asyncSubmit=false` | Keep the recording thread, submit on the client thread. |
| `-Dnativeterrain.offscreen=true` | Render to an intermediate image before copying to the swapchain. |
| `-Dnativeterrain.hostDraws=false` | Disable the optional host multi-draw extension. |
| `-Dnativeterrain.perPage=true` | Submit terrain one page at a time while retaining the shared allocation. |
| `-Dnativeterrain.compact=false` | Use 28-byte terrain vertices throughout. |
| `-Dnativeterrain.noGather=true` | Build visible terrain ranges in Java. |
| `-Dnativeterrain.earlySky=true` | Draw the sky in the original order. |
| `-Dnativeterrain.noTerrainReuse=true` | Redraw the opaque and cutout layers even when all inputs match. |
| `-Dnativeterrain.noStreamTuning=true` | Use the original upload buffer for every frame. |
| `-Dnativeterrain.noVertices=true` | Restore individual vertex setters for stock particles and shadows. |
| `-Dnativeterrain.noUpload=true` | Use the generic array path for those quads. |
| `-Dnativeterrain.noMaterials=true` | Start a new model batch at each texture change. |
| `-Dnativeterrain.noFilters=true` | Set and invalidate texture filters individually. |
| `-Dnativeterrain.noNameCache=true` | Format remote player and stock entity names through the game on every draw. |
| `-Dnativeterrain.noModelMeshes=true` | Draw brightness models such as item frame borders one quad at a time. |
| `-Dnativeterrain.noDirectCalls=true` | With OptiFine, keep its reflective calls of Forge's per-object render hooks and always build the living-entity render events. |
| `-Dnativeterrain.noEventSkip=true` | With OptiFine, build the living-entity render events even when no listener is registered. |
| `-Dnativeterrain.noUnpackedCalls=true` | With OptiFine, keep the argument array and boxed numbers at each redirected Forge hook call, and OptiFine's reflective armor texture call. |
| `-Dnativeterrain.noLightPath=true` | Use the neighbor light query for every block entity and entity. |
| `-Dnativeterrain.noNeighborLight=true` | Use the game's own neighbor query, which creates five positions per light type, for signs, heads, banners, chests and other blocks that let light through. |
| `-Dnativeterrain.keepWorldGc=true` | Pass every world-load collection request through to the JVM, including rapid repeats. |
| `-Dnativeterrain.g1WorldLoads=true` | Let G1 handle collection on world entry with ample heap space. Disabled by default. The keepWorldGc switch takes precedence. |
| `-Dnativeterrain.traceCaches=true` | Log model mesh, sprite report and direct call counts when the caches are cleared and at exit. |
| `-Dnativeterrain.separateLabels=true` | Draw the background and dim text separately. |
| `-Dnativeterrain.noPlayerFlags=true` | Query crouching and visible skin parts through the original methods. |
| `-Dnativeterrain.noCenters=true` | Revisit all chunk coordinates around every player, including duplicates. |
| `-Dnativeterrain.noPlayerLight=true` | Use the normal player brightness query throughout. |
| `-Dnativeterrain.noEntityLight=true` | Build a new block position for the eye light query of every stock entity other than a remote player. |
| `-Dnativeterrain.noTintSkip=true` | Ask every living entity other than a remote player for its brightness on each model and layer pass, even when the renderer's color multiplier ignores it. |
| `-Dnativeterrain.noPlayerEventSkip=true` | Build the two player render events for every player even when no listener is registered. |
| `-Dnativeterrain.noFrameHolder=true` | Build a new item entity around the stack of every item frame in every frame. |
| `-Dnativeterrain.directArmorCache=true` | Give each leather armor stack one place in the dye cache instead of four, as before. For comparison runs. |
| `-Dnativeterrain.noItemViews=true` | Recompute item perspective transforms through Forge. |
| `-Dnativeterrain.noPrefix=true` | Start each native visibility walk from its root. |
| `-Dnativeterrain.freshLists=true` | Use the original Java list allocation during terrain setup. |
| `-Dnativeterrain.eagerSections=true` | Build every Java section record as soon as it is selected. |
| `-Dnativeterrain.noRebuildCache=true` | Scan all selected sections for pending rebuilds on every pass. |
| `-Dnativeterrain.noRefresh=true` | Fall back to Java layer selection when section membership changes during a frame. |
| `-Dnativeterrain.noPositionCache=true` | Reposition the section grid on each request. |
| `-Dnativeterrain.noTemperature=true` | Recalculate biome temperatures for every sky color sample. |
| `-Dnativeterrain.noPoses=true` | Use the original OpenGL matrix stack for model parts. |
| `-Dnativeterrain.cacheMiB=64` | Override the automatic terrain cache limit in logical MiB from 0 to 1024. Zero disables terrain caching. Small limits can cause severe stalls when Vulkan reads back uncached VBOs. |
| `-Dnativeterrain.javaOnly=true` | Skip native loading. |
| `-Dnativeterrain.noCull=true` | Draw all faces of selected meshes. |
| `-Dnativeterrain.noTranslucent=true` | Keep transparent terrain on the ordinary VBO path. |
| `-Dnativeterrain.noM5Walk=true` | Keep M5's original queue and terrain list handling. |
| `-Dnativeterrain.verifyWalk=true` | Check every eligible native walk against the Java search. On M5 the original queue supplies the render lists in this diagnostic mode. |
| `-Dnativeterrain.noSearch=true` | Keep the game's section traversal. |
| `-Dnativeterrain.noVisibility=true` | Skip cached layer, entity and block-entity filtering. |
| `-Dnativeterrain.noCameraCache=true` | Always recompute visibility from the eye block. |
| `-Dnativeterrain.disable=true` | Disable the transformer's hooks and acceleration at startup. |

## Isolated tests

The Linux test driver uses private user, mount and network namespaces with loopback, a disposable game directory, local test identity, muted audio and a separate headless display. It generates a local world from seed `4567123`. It does not use launcher profiles, account files, existing worlds or the desktop display. Extra test dependencies are pinned in `tools/smoke.lock`. Offline skin and sound warnings are expected. Reports go to `build/*.log`.

Software checks require Xvfb, Mesa llvmpipe, `unshare`, `ip`, `mount` and `timeout`. Hardware checks use headless Weston, Xwayland and Mesa Zink over Vulkan. The audit requires the Khronos validation layer. With Nix, the driver can locate it automatically. Otherwise configure `VK_LAYER_PATH` if the loader cannot find it. All GPU tests share physical GPU resources with other applications. Run serious performance comparisons when the computer is idle.

| Command | What it checks |
| --- | --- |
| `./build.sh --vulkan --smoke --single-gl` | Exercise direct Vulkan presentation, input, screenshots, VSync, resizes, fullscreen changes, reload, post-effects and shutdown. |
| `./build.sh --audit --smoke --single-gl --timings` | Run Vulkan validation and compare 45 captures with simultaneous OpenGL output. |
| `./build.sh --audit --compare --lobby --single-gl --all-cores` | Compare 26 gameplay images at 1920×1080, including motion, equipment, labels, the HUD and stationary terrain changes. Verify visibility, draw lists, lighting, vertex formats and samplers. Replace `--lobby` with `--islands` for the floating-island map. |
| `./build.sh --screenshots --islands --optifine /path/to/OptiFine.jar` | Save 16 untimed full frames per client in `build/screenshots/islands`. Omit `--islands` for the forest. Add `--with-optifine` to test M5 and Vulkan together. |
| `./build.sh --with-optifine --optifine /path/to/OptiFine.jar --audit --smoke --single-gl` | Check M5 settings, four custom connected tiles in the rendered frame, visibility lists, shader menu, startup, reload, built-in effects and presentation. |
| `./build.sh --with-optifine --optifine /path/to/OptiFine.jar --audit --compare --islands --single-gl --all-cores` | Alternate M5's original queue with native traversal. Check order, paths and frame markers against M5 and compare the resulting draws with OpenGL. |
| `./build.sh --check-shaders --optifine /path/to/OptiFine.jar` | Load a test pack which swaps red and blue. Check OptiFine alone and automatic fallback with Native Terrain installed. |
| `./build.sh --check-fallback` | Force Vulkan startup to fail and check that the client stays functional on OpenGL. Add `--with-optifine --optifine /path/to/OptiFine.jar` to verify that M5 keeps its own terrain path. |
| `./build.sh --report build/results --single-gl --all-cores` | Run two paired trials with opposite starting orders. Save a summary, settings and raw frame intervals. Add `--optifine /path/to/OptiFine.jar` for the tuned comparison. |
| `./build.sh --meter --smoke --gpu` | Test F10, early stop, cancellation, interruption and file validation. Add either `--vulkan --single-gl` or `--optifine /path/to/OptiFine.jar` for another client. |
| `./build.sh --audit --compare --hub --islands --single-gl --all-cores` | Audit a crowded hub with 438 entities and 541 block entities: 150 players, 200 hologram lines, armor stands, item frames, signs, heads and banners, with names and sign text changing during the run. Add `--with-optifine --optifine <jar>` for M5. Without `--audit` it measures the same scene. |
| `./build.sh --stutter NAME --single-gl --all-cores` | Record frame intervals, allocations and collections during flight, two crowded scenes and six transfer sequences in `build/stutter/NAME.log`. Add `--flight-only` to stop after the initial flight, `--stutter-distance 24` for a longer view, `--jar <built jar>` for an earlier build, `--control` for no renderer, `--with-optifine --optifine <jar>` for M5 or `--jvm-arg=<flag>` for a switch. The [benchmark notes](BENCHMARKS.md#java-8-collector-comparison) cover repeated transfers, the return flight and pooling multiple runs. |
| `./build.sh --vulkan --paired --lobby --single-gl --all-cores` | Alternate measured laps against a clean Forge client. See [the benchmark notes](BENCHMARKS.md) for OptiFine and the reverse order. |
| `./build.sh --smoke` | Load the actual Forge client, compare rendered pixels on a flat world and block fixtures, test camera changes, F9, VBO switching, renderer reload and world unload. |
| `./build.sh --java-only --smoke` | Repeat without JNI. |
| `./build.sh --benchmark --gpu` | Compare a light scene at 640×360 and 8 chunks. |
| `./build.sh --suite` | Compare both paths in one client at 1280×720 and 12 chunks, standing still, turning, flying and turning at ground level. |
| `./build.sh --hills`, `--moving`, `--ground` | Run one of the landscape comparisons. |
| `./build.sh --variants --hills` | Compare original VBOs, JNI indexed batches, experimental OpenGL 4.3 indirect batches and quad batches. |
| `./build.sh --compare` or `./build.sh --reverse` | Launch separate clients with the renderer jar present and absent in the specified order. The same test camera runs in both. |

The older OpenGL `--suite` warms up each view, then alternates paths in an ABBA pattern with 12 settling frames and 96 measured frames per block, 1,152 measured frames per path per scene. It records elapsed time between render ticks. GPU calls are asynchronous, so the submission timer measures time on the client thread. The separate-launch check samples 1,536 frames per scene and uses a longer flight path. Results depend on the scene, drivers, competing workloads and mods.

The correctness checks replay terrain layers in the same frame through both renderers. They compare RGBA values and the coverage mask, reject large changes, compare ordered visibility records including path sets, and check GL state and errors. The tests do not certify pixel identity on every driver or compatibility with every server or modpack.
