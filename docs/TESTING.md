# Building and testing

## Build

Builds run on Linux. Each jar carries `linux-x86_64` and `windows-x86_64` natives. The Windows DLLs are cross-compiled with MinGW-w64, from nix `pkgsCross.mingw-msvcrt-x86_64` or `MINGW_CXX`, and statically link their C++ runtime. Shaderc for Windows comes from the pinned LWJGL 3.3.6 natives in `tools/windows.lock`. `--windows` fails the build if the Windows libraries can't be built, and `--no-windows` skips them. Every Windows build checks that the DLLs import only system libraries and export the same JNI functions as the Linux libraries.

The isolated smoke tests run on Linux. They have also been run under Wine with a Windows JDK. That needs two harness adjustments: Windows reports the outer window position, and Wine rounds the resize slightly differently.

Use JDK 8, Python 3.8+, curl and a C++17 compiler for native builds. Set `JAVA_HOME` to the JDK 8 directory or use Nix with `<nixpkgs>` configured. Set `CXX` to choose the compiler. The Vulkan build also needs Vulkan, OpenGL and X11 development files, `pkg-config` and `glslangValidator`. With Nix the build resolves the graphics dependencies from nixpkgs.

| Command | Artifact in `build/libs` | Purpose |
| --- | --- | --- |
| `./build.sh --vulkan --test` | `cesium-1.8.9-0.1.0-vulkan.jar` | Optional Vulkan renderer plus both OpenGL paths |
| `./build.sh --test` | `cesium-1.8.9-0.1.0.jar` | OpenGL terrain acceleration with native JNI (Linux and Windows) and a Java fallback |
| `./build.sh --java-only --test` | `cesium-1.8.9-0.1.0-java.jar` | Java OpenGL terrain acceleration without native libraries |
| `./build.sh --meter --test` | `frame-meter-1.8.9-0.1.0.jar` | Optional independent frame recorder for either instance |

For the OpenGL editions follow the same install steps, substituting the chosen jar and omitting the Vulkan flag. On Linux, the accelerated OpenGL 3.2 path reports **JNI multi-draw**. The packaged libraries target SSE2. Hosts with older glibc or C++ runtimes may need a local rebuild.

The build verifies SHA-256 hashes in `tools/deps.lock`, `tools/smoke.lock` and `tools/vulkan.lock`. Dependencies and the compile-time SRG remapping stay under `$XDG_CACHE_HOME/cesium` or `~/.cache/cesium`. Game files, user assets, OptiFine and the test harness stay out of the jar. The Vulkan edition includes the Linux Shaderc library and license notices. The original `./test.sh` runs the independent JNI section experiment.


## Frame Meter

The optional **Frame Meter** is an independent Java-only Forge mod. It can run in a profile with just OptiFine, with Cesium or with neither. Use it only where allowed. No server connection or account is needed to test it in a local world.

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
| `./build.sh --check-shaders --optifine /path/to/OptiFine.jar` | Load a test pack which swaps red and blue. Check OptiFine alone and automatic fallback with Cesium installed. |
| `./build.sh --check-fallback` | Force Vulkan startup to fail and check that the client stays functional on OpenGL. Add `--with-optifine --optifine /path/to/OptiFine.jar` to verify that M5 keeps its own terrain path. |
| `./build.sh --report build/results --single-gl --all-cores` | Run two paired trials with opposite starting orders. Save a summary, settings and raw frame intervals. Add `--optifine /path/to/OptiFine.jar` for the tuned comparison. |
| `./build.sh --meter --smoke --gpu` | Test F10, early stop, cancellation, interruption and file validation. Add either `--vulkan --single-gl` or `--optifine /path/to/OptiFine.jar` for another client. |
| `./build.sh --audit --compare --hub --islands --single-gl --all-cores` | Audit a crowded hub with 438 entities and 541 block entities: 150 players, 200 hologram lines, armor stands, item frames, signs, heads and banners, with names and sign text changing during the run. Add `--with-optifine --optifine <jar>` for M5. Without `--audit` it measures the same scene. |
| `./build.sh --stutter NAME --single-gl --all-cores` | Record frame intervals, allocations and collections during flight, two crowded scenes and six transfer sequences in `build/stutter/NAME.log`. Add `--flight-only` to stop after the initial flight, `--stutter-distance 24` for a longer view, `--jar <built jar>` for an earlier build, `--control` for no renderer, `--with-optifine --optifine <jar>` for M5 or `--jvm-arg=<flag>` for a switch. The [benchmark notes](../BENCHMARKS.md#java-8-collector-comparison) cover repeated transfers, the return flight and pooling multiple runs. |
| `./build.sh --vulkan --paired --lobby --single-gl --all-cores` | Alternate measured laps against a clean Forge client. See [the benchmark notes](../BENCHMARKS.md) for OptiFine and the reverse order. |
| `./build.sh --smoke` | Load the actual Forge client, compare rendered pixels on a flat world and block fixtures, test camera changes, F9, VBO switching, renderer reload and world unload. |
| `./build.sh --vulkan --smoke --single-gl --default-flags` | Launch with no `-Dcesium.*` flags and Use VBOs off to check the zero-config defaults. Add `--with-optifine --optifine <jar>` for M5. |
| `./build.sh --java-only --smoke` | Repeat without JNI. |
| `./build.sh --benchmark --gpu` | Compare a light scene at 640×360 and 8 chunks. |
| `./build.sh --suite` | Compare both paths in one client at 1280×720 and 12 chunks, standing still, turning, flying and turning at ground level. |
| `./build.sh --hills`, `--moving`, `--ground` | Run one of the landscape comparisons. |
| `./build.sh --variants --hills` | Compare original VBOs, JNI indexed batches, experimental OpenGL 4.3 indirect batches and quad batches. |
| `./build.sh --compare` or `./build.sh --reverse` | Launch separate clients with the renderer jar present and absent in the specified order. The same test camera runs in both. |

The older OpenGL `--suite` warms up each view, then alternates paths in an ABBA pattern with 12 settling frames and 96 measured frames per block, 1,152 measured frames per path per scene. It records elapsed time between render ticks. GPU calls are asynchronous, so the submission timer measures time on the client thread. The separate-launch check samples 1,536 frames per scene and uses a longer flight path. Results depend on the scene, drivers, competing workloads and mods.

The correctness checks replay terrain layers in the same frame through both renderers. They compare RGBA values and the coverage mask, reject large changes, compare ordered visibility records including path sets, and check GL state and errors. The tests do not certify pixel identity on every driver or compatibility with every server or modpack.
