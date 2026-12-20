# Native Terrain benchmarks

The primary test compares two separately launched **Minecraft 1.8.9 clients** at **1920×1080 fullscreen, 16 chunks and Fancy graphics**. These are offline rendering measurements on one computer. No server was contacted. The 12-player and 72-player scenes approximate a match and a crowded lobby. They do not reproduce a particular map, scoreboard, server, packet stream or modpack.

## Current build with OptiFine M5

Both clients used the same tuned OptiFine M5 jar with connected textures enabled and shader packs off. The second client also loaded Native Terrain with Vulkan enabled. The island test used 12 logical processors, a 95° field of view and the default resource pack.

| Offline island scene | M5 FPS | M5 + Vulkan FPS | Speedup | M5 p99 | M5 + Vulkan p99 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 12 players, turning | 601.2 | 2,136.3 | **3.55×** | 2.30 ms | 0.80 ms |
| 12 players, moving | 559.4 | 1,920.3 | **3.43×** | 2.97 ms | 1.14 ms |
| 72 players, turning | 263.2 | 1,078.8 | **4.10×** | 6.45 ms | 1.67 ms |
| 72 players, moving | 270.7 | 1,024.4 | **3.78×** | 5.92 ms | 1.86 ms |

Each result uses 2,304 measured frame intervals per client in one paired trial, alternating the first client over six laps. A second starting order was not run for this build. The early landscape measurements overlapped the end of a separate validation run. The table includes only the player scenes, all scored after validation exited. These numbers measure local frame throughput and do not predict live Hypixel FPS.

[All scene data](benchmarks/m5-islands.csv) · [Frame intervals](benchmarks/m5-islands.frames.csv.gz) · [Settings and trial metadata](benchmarks/m5-islands.runs.json)

Tested Vulkan jar SHA-256 `e1d95ae975d924c068142f9f3aa235fd9443a6dbd823ae960e159638339cf54e`.

The same build passed 45 general image comparisons and 26 comparisons on each of the forest and island maps. The tests exercise custom connected tiles and OptiFine model resets, scaling, texture changes and animation hooks. The image checks compare OpenGL and Vulkan within a single client using tolerances. They do not prove exact visual identity with a separate OptiFine session.

## Earlier build without M5 in the Vulkan client

These historical results use a different jar and the older forest workloads. The OptiFine baseline ran in a separate process.

<!-- start measured -->
Tested Vulkan jar SHA-256 `d4260ab0d917b76ebcada920da67321cc32012fe6a662ea45eb06ef6e9a74eab`.

### Tuned OptiFine with 12 logical processors

| Scene | OptiFine FPS | Vulkan FPS | Speedup | OptiFine p99 | Vulkan p99 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 12-player match | 540.9 | 1,346.3 | **2.49×** | 3.52 ms | 1.92 ms |
| 72-player lobby | 274.1 | 640.3 | **2.34×** | 6.17 ms | 3.49 ms |
| Still | 578.8 | 1,399.5 | **2.42×** | 3.08 ms | 1.88 ms |
| Turning | 575.4 | 1,358.1 | **2.36×** | 3.90 ms | 2.01 ms |
| Ground | 686.5 | 1,466.6 | **2.14×** | 3.59 ms | 1.88 ms |
| Flight | 575.1 | 1,218.1 | **2.12×** | 3.39 ms | 2.49 ms |

[Table](benchmarks/optifine.csv) · [Frame intervals](benchmarks/optifine.frames.csv.gz) · [Settings and trial metadata](benchmarks/optifine.runs.json)

### Plain Forge with 12 logical processors

| Scene | Forge FPS | Vulkan FPS | Speedup | Forge p99 | Vulkan p99 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 12-player match | 246.4 | 1,338.2 | **5.43×** | 5.49 ms | 2.06 ms |
| 72-player lobby | 167.6 | 619.5 | **3.70×** | 9.16 ms | 3.69 ms |
| Still | 413.6 | 1,399.1 | **3.38×** | 4.44 ms | 1.93 ms |
| Turning | 338.6 | 1,365.1 | **4.03×** | 4.14 ms | 1.99 ms |
| Ground | 330.0 | 1,459.7 | **4.42×** | 4.16 ms | 2.06 ms |
| Flight | 312.9 | 1,237.1 | **3.95×** | 4.96 ms | 2.56 ms |

[Table](benchmarks/forge.csv) · [Frame intervals](benchmarks/forge.frames.csv.gz) · [Settings and trial metadata](benchmarks/forge.runs.json)

### Two processors visible to each JVM

| Scene | OptiFine FPS | Vulkan FPS | Speedup | OptiFine p99 | Vulkan p99 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 12-player match | 538.0 | 1,251.8 | **2.33×** | 3.31 ms | 2.10 ms |
| 72-player lobby | 281.6 | 664.0 | **2.36×** | 5.81 ms | 3.44 ms |
| Still | 571.1 | 1,414.9 | **2.48×** | 3.87 ms | 1.88 ms |
| Turning | 576.1 | 1,348.8 | **2.34×** | 3.51 ms | 1.98 ms |
| Ground | 690.4 | 1,452.2 | **2.10×** | 2.54 ms | 2.04 ms |
| Flight | 577.4 | 1,230.9 | **2.13×** | 3.19 ms | 2.27 ms |

[Table](benchmarks/optifine-2.csv) · [Frame intervals](benchmarks/optifine-2.frames.csv.gz) · [Settings and trial metadata](benchmarks/optifine-2.runs.json)

| Scene | Forge FPS | Vulkan FPS | Speedup | Forge p99 | Vulkan p99 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 12-player match | 254.5 | 1,355.4 | **5.33×** | 5.36 ms | 1.87 ms |
| 72-player lobby | 166.8 | 648.7 | **3.89×** | 10.90 ms | 3.41 ms |
| Still | 421.4 | 1,399.4 | **3.32×** | 3.70 ms | 1.82 ms |
| Turning | 348.7 | 1,364.9 | **3.91×** | 4.56 ms | 1.94 ms |
| Ground | 346.6 | 1,458.7 | **4.21×** | 4.29 ms | 1.87 ms |
| Flight | 335.7 | 1,288.0 | **3.84×** | 4.77 ms | 2.25 ms |

[Table](benchmarks/forge-2.csv) · [Frame intervals](benchmarks/forge-2.frames.csv.gz) · [Settings and trial metadata](benchmarks/forge-2.runs.json)

The very slowest frames can behave differently. With two processors visible to Java, p99.9 in the match was 8.53 ms for OptiFine and 17.03 ms for Vulkan. In the lobby it was 9.60 ms and 10.80 ms respectively. The p99.9 figure is determined by the fifth slowest of 4,608 intervals. Inspect longer recordings when investigating rare stalls.
<!-- end measured -->

In the historical tables each client ran 4,608 scored frames per scene across two trials. The ratio uses total elapsed time, so pauses lower the average. The median is the middle frame interval and p99 is the nearest-rank 99th percentile. A shorter p99 means fewer long frames at that threshold. The CSVs include p99.9 and the minimum and maximum ratio of the two trials. Two trials cannot establish an FPS guarantee or a confidence interval for live play.

The computer renders frames faster than the monitor can refresh. A 144 Hz screen has a 6.94 ms refresh interval. The numbers here measure uncapped frame throughput including driver waits. They cannot tell you how many unique images reached the panel or how long an input took to display. A Vulkan frame can be in flight when the client starts its next one.

### Why the lobby matters

The lobby draws six times as many animated players as the match at the same resolution. It includes visible names, a health score, armor, held items and effects. The client still calculates poses and issues layer and equipment draws for each player. Terrain-heavy scenes put more load on GPU geometry and alpha-tested leaves. Speedups against ordinary Forge and tuned OptiFine answer different questions. A large gain against one baseline does not imply the same gain against another.

## Method

* Ryzen 5 5600X, GeForce RTX 2060 (TU106), Linux x86-64, Mesa NVK, OpenGL through Zink, Java 8, Forge 11.15.1.2318, stock resources and a 1 GiB Java heap per client. The test display is a private Weston compositor and Xwayland. The two clients share the physical GPU.
* The main comparison exposes all 12 logical processors to both JVMs. The additional run sets `-XX:ActiveProcessorCount=2 -XX:ParallelGCThreads=1` for both. Those options change JVM scheduling and garbage collection. They do not pin the program or graphics driver to two physical cores.
* Render distance 16, 1,089 loaded chunks, VBOs on, FOV 95°, GUI scale 2, maximum ambient occlusion, all particles, mipmap level 4, clouds off, VSync off and unlimited framerate. Each client sees the same camera path and generated world. Both render at native resolution. Vulkan can reuse opaque and cutout color and depth only when the camera and draw inputs match exactly. Every frame still draws dynamic content and goes to presentation. All moving views bypass that cache.
* OptiFine 1.8.9 HD U M5 has Render Regions, Fast Render, Fast Math, Smart Animations and Smooth World on, Smooth FPS off. It uses its normal framebuffer behavior with Fast Render and the default Mesa GL threading. The standalone Vulkan client has its main framebuffer enabled. In the M5 compatibility run, both clients keep the Fast Render settings. Vulkan bypasses region buffers so the vertex coordinates stay relative to each section. Each Vulkan client uses `mesa_glthread=false` for its compatibility context. The benchmark harness is common to both processes. Other gameplay mods are excluded. Plain Forge means Forge plus the harness.
* The harness loads seed `4567123` separately per client, centers the player and freezes the daylight cycle at noon. Before warmup it checks the loaded chunk count, stable visible geometry, empty dispatcher queues and zero pending rebuilds in the world renderer. The first four scenes hold the camera still, turn over the landscape, fly a closed loop and turn at ground level. The other four use a 27×31 arena above the forest. The islands comparison uses a second, sparse world with a central arena, bridges, satellite islands and eight outer towers. The two maps exercise different amounts of visible geometry with the same player counts and viewing distance. The subjects are client-side remote-player entities with synthetic skins, four teams, a sidebar, animated poses, equipment including enchanted and dyed items and two flame particles each. The integrated server does not spawn competing mobs.
* For each group size, one route turns the camera in place while the players animate. The second route moves the camera around a loop and drives the players through individual lateral, forward and jumping motions. These routes also update their bounding boxes and section membership. The recorded scene keys are `match` and `rush` for 12 players, then `lobby` and `plaza` for 72. The animation is indexed by frame so both renderers see the same poses regardless of throughput.
* Each scene gets 768 warmup frames. Six laps alternate which client runs first. Each lap has 64 settling frames and 384 measured intervals. Both clients drain graphics work before handing control to the other. The full two-trial report adds a second pair starting with the opposite client. Both JVMs are alive during the test. The waiting client stops submitting frames while the other measures. Java compilation, GC and other system activity can still cause outliers.
* The timer records monotonic wall time between consecutive end-of-render events. This includes the previous frame’s presentation and intervening ticks. It excludes setup and explicit between-lap drains. Raw intervals remain intact. The reported FPS is total frames divided by total time. Each baseline is paired with its own Vulkan trials, so the Vulkan numbers can differ slightly across columns.

### Checks on what was drawn

Before scoring, the harness compares two poses per scene, checks the expected player count, reads depth coverage and counts OpenGL primitives. A direct Vulkan run must emit zero OpenGL primitives in each sample while the control emits more than 10,000. OptiFine has its own frustum and fog behavior. Covered pixel counts must agree within 5% and depth sums within 10%. These checks catch empty frames, skipped subjects and major geometry changes. Depth alone cannot establish pixel equivalence.

Separate validation runs draw the same game frame through both the Vulkan and OpenGL paths in one process. They compare final images and check the native visibility walk and draw ranges against Java results. The usual image limits are a mean absolute RGB error of 0.25 on the 0–255 scale and at most 0.2% of pixels differing by more than 12 in any channel. Palette effects allow 1 in 64 pixels. The Notch effect has a dedicated check because this machine’s Zink path attenuates the checkerboard dither that Vulkan retains. The audit checks the residual against the actual dither texture. With M5, OptiFine builds its own visibility lists. The compatibility tests check its terrain, actor and tile lists, then inspect the final color of four custom connected tiles. A separate OpenGL fallback test checks for a shader-induced color swap. These expensive comparisons and Vulkan validation are disabled for the FPS runs.

## Reproduce

See [build and GPU requirements](README.md#build). Use your own local copy of OptiFine. The test runs in disposable directories. The following commands keep each pair on the exact same packaged renderer. They take several minutes each.

```sh
OF=/path/to/OptiFine_1.8.9_HD_U_M5.jar
./build.sh --report build/results/optifine --test --single-gl --all-cores --optifine "$OF"
./build.sh --report build/results/islands --test --single-gl --all-cores --islands --optifine "$OF"
./build.sh --report build/results/m5-forest --test --single-gl --all-cores --with-optifine --optifine "$OF"
./build.sh --report build/results/m5-islands --test --single-gl --all-cores --with-optifine --optifine "$OF" --islands
./build.sh --report build/results/forge --test --single-gl --all-cores
./build.sh --report build/results/optifine-2 --single-gl --optifine "$OF"
./build.sh --report build/results/forge-2 --single-gl
```

Each report contains a summary CSV, `.frames.csv.gz` with the measured nanoseconds, and `.runs.json` with settings, mod hashes, starting order, sampled camera poses and depth coverage. The standalone verifier below needs only Python 3. It checks sample order and counts, recalculates the statistics from the saved intervals and compares the resulting CSV. It checks arithmetic and completeness. It cannot independently attest to the machine or what appeared on screen.

```sh
for run in optifine islands forge optifine-2 forge-2 m5-forest m5-islands
do
    python3 tools/results.py --verify "benchmarks/$run"
done
```

To check new full client logs, use `python3 tools/results.py --pair first-vulkan.log first-baseline.log --pair second-vulkan.log second-baseline.log --out build/results/check`. Each pair must share a trial ID. Save the first two logs before starting the second pair because the individual log names are reused. The `--report` command handles this automatically.

For measurements from a specific world or a permitted online session, see [Frame Meter](README.md#measure-your-own-game). Measure both profiles on the same route and report the resolution, active mods, cap, camera motion and approximate crowd size.

## Crowded hub

`--hub` replaces the lobby scenes with a synthetic hub sized after one observed live lobby: 438 entities and 541 block entities in view (150 players, 200 hologram lines on invisible armor stands, 40 dressed armor stands, 24 item frames, dropped items, villagers, 220 signs, 200 heads and skulls, banners, chests and enchanting tables). It is an offline scene on a flat platform. It does not reproduce a server, a map, a resource pack or other mods.

The figures below compare two builds of this mod, not the mod against OptiFine. They were taken on 2026-12-17 on the RTX 2060 test machine at 1920×1080 with the isolated Zink client, while an unrelated application was also using the GPU, so individual runs vary by about 10%. Each row is the mean of alternating runs, 1,536 frames each, camera turning in place.

| Configuration | Runs | Before, median frame | After, median frame | Before, average | After, average |
| --- | --- | --- | --- | --- | --- |
| Vulkan with OptiFine M5 | 3 + 3 | 4.77 ms | 3.31 ms | 181.9 FPS | 267.1 FPS |
| Vulkan with Forge alone | 2 + 2 | 5.31 ms | 4.57 ms | 175.9 FPS | 206.7 FPS |

The change comes from four things: one retained mesh per item frame border in place of a draw per quad, entity names formatted without their hover event, direct calls in place of OptiFine's reflective Forge hooks, and a single-chunk light lookup. The regular 72-player lobby and landscape scenes measured the same before and after within run-to-run noise. A live lobby with other mods, different entity types or a different view will not show the same ratio.

## Frame consistency

`--stutter` records frame intervals and Java memory use across four scenes at 1920×1080 with OptiFine M5 and 16 chunks. The first comparison used Java 8's Parallel collector and a 512 MiB to 4 GiB heap. The [follow-up](#java-8-collector-comparison) compares Parallel and G1. See the [24-chunk flights](#terrain-cache-at-24-chunks) for the effect of the terrain cache on repeated stalls while moving.

* **travel**: 45 s of flight around a 96-block circle at 20 blocks per second, so terrain loads and unloads throughout. Paced by time.
* **hub** and **concourse**: the [crowded hub](#crowded-hub), first with the camera turning, then with players and camera moving and text changing. 16,384 frames each, paced by frame, so both builds do the same work.
* **switch**: three single dimension changes, each followed by three changes sent back to back. A proxy that moves a player between servers produces the second pattern.

Each frame records its interval, the bytes the client thread allocated and whether a collection ran. Each collection is logged with its collector, cause and duration. The harness also tracks every client world with a weak reference, to see which collection actually frees it.

### First comparison under load

`before` is the hub build described above (SHA-256 prefix `b30ae5ce`). The first stutter build, `after` (`43ba4d2c`), adds three changes.

1. Signs, heads, banners and chests read the brightest neighbor light through one reused position. The game creates ten positions per block entity per frame for this.
2. OptiFine's redirected Forge hook calls pass their values directly. Before, each living entity's render events, each armor texture and each render-pass test built an array and boxed its numbers even when the call was already direct.
3. A world-change collection request is skipped when the previous one ended less than a second ago, the old generation has gained less than 16 MiB since its last collection and at least an eighth of the heap is free.

The first series ran on 2026-12-17 on the RTX 2060 test machine with a load average of 9 to 14 and other applications using the GPU. Recordings made one after another differed from each other by more than the builds did. The same scene ran at 155 to 260 FPS across runs of one build. So three alternating recordings per build were followed by three pairs recorded at the same time, where both clients meet the same outside load and also slow each other down. Read the frame times below as a comparison under equal conditions, not as the speed of either build on a quiet machine.

### Allocation and young collections

Allocation per frame was more stable than frame time under load. Each row is the mean of six recordings, with the range across them.

| Scene | Build | Client thread allocation per frame | Young collections per 16,384 frames | Time in those collections |
| --- | --- | --- | --- | --- |
| hub | before | 590 KB (573 to 604) | 12.5 (12 to 13) | 248 ms |
| hub | after | 258 KB (242 to 268) | 7.3 (6 to 8) | 182 ms |
| concourse | before | 617 KB (600 to 630) | 14.8 (12 to 19) | 114 ms |
| concourse | after | 285 KB (267 to 305) | 7.8 (6 to 10) | 94 ms |

Allocation per frame falls by 56% and 54% and young collections by 41% and 47%. Each remaining collection is longer on average, 20 → 25 ms in the hub and 8 → 12 ms in the concourse, so the time spent in them falls by less: 27% and 18%. With `-Dnativeterrain.noUnpackedCalls=true -Dnativeterrain.noNeighborLight=true` the new build allocates 580 and 609 KB per frame again, so those two changes account for the whole difference. The travel scene has few entities and allocates the same in both builds.

### Frame times under equal load

Three pairs recorded at the same time, pooled. Milliseconds.

| Scene | Build | Frames | p50 | p95 | p99 | p99.9 | Worst | >16.7 ms | >33.4 ms | >50 ms | >100 ms |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| travel | before | 27,396 | 3.68 | 10.66 | 14.76 | 53.29 | 207.3 | 226 | 76 | 36 | 4 |
| travel | after | 27,929 | 3.43 | 10.65 | 14.17 | 44.62 | 235.9 | 203 | 70 | 21 | 5 |
| hub | before | 49,152 | 5.58 | 10.03 | 16.68 | 30.26 | 176.9 | 491 | 29 | 12 | 4 |
| hub | after | 49,152 | 5.58 | 10.04 | 16.54 | 31.14 | 143.6 | 479 | 34 | 16 | 4 |
| concourse | before | 49,152 | 5.57 | 12.95 | 19.35 | 28.10 | 59.3 | 1,088 | 20 | 2 | 0 |
| concourse | after | 49,152 | 5.67 | 12.85 | 19.10 | 26.86 | 231.1 | 1,056 | 27 | 3 | 3 |

There is no measurable change in the frame time percentiles. Most long frames in these recordings come from the outside load, which both clients share, and the difference in young collections is five to seven per 16,384 frames. The three concourse frames over 100 ms in the new build are one collection each, explained under [limits](#limits-of-these-figures). The three sequential pairs are in `build/stutter/before-N.log` and `after-N.log` after a run. They show the same allocation and collection counts with frame times that follow the machine's load: for example 12, 305 and 394 hub frames over 16.7 ms in three recordings of the same baseline.

### World changes

Eighteen changes of each kind per build, from all six recordings. Means per change unless noted.

| Change | Build | Requests | Skipped | Full collections from requests | All full collections | Time in collections | Median worst gap | Time in gaps over 50 ms |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| single | before | 1 | 0 | 0.94 | 1.06 | 484 ms | 305 ms | 462 ms |
| single | after | 1 | 0 | 0.72 | 0.83 | 560 ms | 399 ms | 580 ms |
| triple | before | 3 | 0 | 2.78 | 2.94 | 818 ms | 499 ms | 960 ms |
| triple | after | 3 | 1.94 | 0.89 | 1.11 | 559 ms | 398 ms | 718 ms |

A back-to-back triple spends 32% less time in collections and 25% less time in gaps over 50 ms. The single change that follows spends more, because the one collection it still runs has more to do. Over a single and a triple together, time in collections falls from 1,302 to 1,119 ms and time in gaps over 50 ms from 1,422 to 1,298 ms. Over a whole recording the client runs 6.5 full collections in place of 12.0 and spends 1.9 s in them in place of 2.8 s. The JVM does not run every requested collection in either build: it drops a request that races with a collection another thread started, which is why the baseline averages 2.78 and not 3.

The weak references show why the repeats are safe to skip. In a traced baseline run, the worlds a triple had left were all still reachable after each of its three collections: none of the three freed any of them. They went at the next full collection. The baseline's collector log says the same from the other side. Old generation use across four back-to-back repeats changed by +0.7, +0.1, +52 and −8 MB, and a rise means survivors were moved in, not that anything was freed.

### Limits of these figures

* **A collection is as long as before.** These changes remove collections. They do not shorten one. The single collection of an ordinary world change stays, about 130 to 580 ms in this harness, and so does every young collection that still happens.
* **More full collections occurred during play.** In this harness the old generation sits within 30 to 80 MB of its capacity through the hub scenes. Five of nine recordings with the reduced allocation had one such collection (149 to 204 ms) during the concourse scene. One of ten recordings with the original allocation had one, during the hub scene. In the six paired recordings the JVM started 1.7 full collections of its own per recording in place of 0.8, which the totals above include. The cause remains unclear. Two recordings with only the allocation changes and two with only the world-change policy had one such collection in each pair. See the follow-up for the impact of changing the collector and initial heap size together.
* **The integrated server shares the heap.** The test world's server allocates and promotes in the same JVM, which lengthens young collections (20 to 50 ms in the travel scene) and fills the old generation faster than a multiplayer client would. It also causes most of the dropped requests.
* **Forge without OptiFine gains little.** The same hub allocates 2.7 MB per frame there and the new build 2.6 MB. Only the light change applies. The remaining source was not profiled.
* **Not a live session.** No server, resource pack or other mod is involved. The 62 and 94 ms gaps seen in one live session were not reproduced or explained by this harness.

Reproduce with local copies of OptiFine and both builds. `--jar` records a previously built jar with the current harness.

```sh
OF=/path/to/OptiFine_1.8.9_HD_U_M5.jar
./build.sh --stutter after-1 --jar /path/to/first-stutter-vulkan.jar --single-gl --all-cores --with-optifine --optifine "$OF"
./build.sh --stutter before-1 --jar /path/to/earlier-vulkan.jar --single-gl --all-cores --with-optifine --optifine "$OF"
python3 tools/stutter.py before=build/stutter/before-1.log after=build/stutter/after-1.log
```

With the default burst rule, a run fails if a build that counts its world-change requests skips the collection of a single change, skips none or all three of a triple, or reroutes any request while `-Dnativeterrain.keepWorldGc=true` is set. The optional G1 mode tracks entries left to the JVM separately. Add `--jvm-arg=-Dterrain.stutterWorlds=true` to print which worlds are still reachable after each full collection.

## Java 8 collector comparison

A second series ran one offline client at a time under lighter load on the same RTX 2060. Every setup used Minecraft 1.8.9, Forge, OptiFine M5, Vulkan, 1920×1080, Fancy graphics and a 4 GiB maximum heap. Three runs per setup at 16 chunks give 98,304 crowd frames and 135 seconds of travel per row. All five setups in these tables used the original 384 MiB cache. The [per-run data](benchmarks/stutter-m5.csv) include jar hashes and each transfer's longest frame. Blank terrain counters denote recordings that predate the instrumentation. Run-to-run differences in background load still matter.

* **Installed** is the hub build (`b30ae5ce`). **Revised** uses the allocation changes and a correction for concurrent G1 (`21a899f6`). After a concurrent collection, Java 8 G1 sometimes reported zero bytes for old-generation usage at the last collection. The burst check now compares live usage with a sample taken just after the last world-change request returned.
* **Parallel** uses the launcher's 512 MiB initial heap and default collector. **G1** starts at 2,048 MiB and uses the three G1 arguments below. These measurements compare the entire settings change. They cannot isolate the effect of any single flag.
* **Automatic loads** enable an additional opt-in hook (`30279bf5`). Only the two world-memory classes changed from the preceding revision. On entry with a non-null world, G1 can manage collection without an explicit request if the free space below the heap limit is at least 512 MiB and at least a third of the limit. Otherwise the burst rule applies. Null worlds, integrated server startup, out-of-memory recovery and shutdown never use this extra shortcut.

### During play at 16 chunks

The first three columns count frames per minute, pooling travel, hub and concourse. A cycle is 1000/144 ms. Excess time sums the amount that each interval exceeds one cycle, normalized per minute. These are client frame intervals. The test does not measure monitor scanout or network stalls. Crowd FPS uses only the two crowd scenes.

| Setup | >1 cycle/min | >2 cycles/min | >16.7 ms/min | Excess/min | Worst frame | Crowd FPS |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Installed · Parallel | 24.5 | 11.8 | 11.38 | 221 ms | 125.4 ms | 313.8 |
| Revised · Parallel | 18.5 | 11.6 | 11.24 | 231 ms | 145.5 ms | 298.3 |
| Installed · G1 | 27.6 | 5.1 | 0.39 | 116 ms | 20.8 ms | 300.3 |
| Revised · G1 | 34.3 | 4.8 | 1.26 | 129 ms | 26.7 ms | 288.1 |
| Revised · G1 with automatic loads | 99.5 | 14.8 | 4.54 | 362 ms | 23.2 ms | 288.6 |

Most of the reduction in long gameplay frames came from the G1 settings. On Parallel, the installed build had one 125 ms crowd frame and the revised one had 137 and 146 ms frames. Each coincided with a JVM-initiated full collection. The allocation changes alone did not reliably improve pacing. With ordinary load handling, G1 recorded more intervals beyond one 144 Hz cycle, fewer beyond two and slightly lower crowd throughput. The 12 ms target is a goal the JVM can exceed.

The last row includes a burst of short hitches in one hub recording. In that one scene, 32 frames exceeded 16.7 ms, compared with none in the other two hub recordings in that row. Of the 24 slowest frames, 21 had no collection. The terrain fallback counter also stayed at zero. The burst is unexplained. These crowd scenes run before the measured transfers, so the table cannot attribute those hitches to how world entry is handled.

### World changes at 16 chunks

For each of nine single changes and nine bursts of three changes per setup, take the longest frame in the transfer window. The first two columns give the medians of those maxima. The third gives the mean total duration of frames longer than 50 ms per burst. The final column is the largest sampled heap use during transfers across the three runs.

| Setup | Single | Burst of three | Time in long frames per burst | Peak heap |
| --- | ---: | ---: | ---: | ---: |
| Installed · Parallel | 249.4 ms | 388.5 ms | 678.2 ms | 1696 MiB |
| Revised · Parallel | 216.2 ms | 306.7 ms | 378.4 ms | 1763 MiB |
| Installed · G1 | 193.6 ms | 383.6 ms | 614.2 ms | 1808 MiB |
| Revised · G1 | 189.0 ms | 210.6 ms | 375.9 ms | 1792 MiB |
| Revised · G1 with automatic loads | 59.6 ms | 108.7 ms | 149.2 ms | 2166 MiB |

The optional path left all 36 entry requests to G1 in this series. More old worlds can remain in memory until the JVM collects them. In a separate run with 12 singles and 12 bursts (48 entries), the median longest frames were 48.0 and 76.0 ms. The following 45-second flight recorded 41,542 frames, two over 16.7 ms, a maximum of 19.24 ms and no full collection. At the end, weak references to all tracked previous worlds had cleared, excluding the initial world held by the test camera.

**Final jar at 16 chunks.** An additional run of the new cache and the optional G1 settings (`verify-adaptive-1`) recorded 76,689 frames across travel and both crowd scenes. Of these, 37 exceeded 16.7 ms, none exceeded 50 ms and the longest took 44.04 ms. No frame used the terrain fallback in those three scenes. The peak cache use was 376.25 MiB, within the earlier limit. During transfers four frames used the fallback for a single section each. The median worst frame was 95.7 ms for singles and 89.4 ms for bursts. This spot check is separate from the three-run comparisons.

### Terrain cache at 24 chunks

The 24-chunk test flies the player at 20 blocks per second around a circle of radius 96 in dense forest. A fresh offline client starts with 2,401 loaded columns, empty renderer queues and a five-second warmup. Travel lasts 45 seconds. The fixed route controls camera speed, although the integrated server can deliver different numbers of sections at different frame rates. Minecraft uses Fancy graphics at 1920×1080 with an uncapped frame rate, Vulkan, OptiFine M5, terrain batching and the same RTX 2060. This deliberately stresses chunk streaming. A live multiplayer server may send far fewer chunks.

The [eight completed flight recordings](benchmarks/stutter-flight-24.csv) have [individual frame intervals in nanoseconds](benchmarks/stutter-flight-24.frames.csv.gz). We tested the installed build, the new jar with G1, the new jar with the existing Java settings and the new jar with the old cap. We then repeated the tests in reverse order. Each row pools two flights, about 90 seconds. Counts are totals. The 99th percentile uses all the frame intervals for that setup. The cache peak is the maximum observed in either flight. These runs used the default Parallel collector except for the last row, which used the G1 settings above and automatic world loads.

| Setup | Frames | FPS | p99 | >16.7 ms | >50 ms | >100 ms | Frames with fallback | Peak logical cache |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Installed, 384 MiB | 7,121 | 79.0 | 89.32 ms | 1,969 | 254 | 56 | 3,440 | 383.91 MiB |
| New jar, forced 384 MiB | 6,614 | 73.4 | 132.55 ms | 1,577 | 423 | 131 | 3,114 | 383.91 MiB |
| New jar, automatic cache | 58,081 | 645.3 | 4.56 ms | 74 | 12 | 0 | 0 | 735.00 MiB |
| New jar, automatic cache and G1 | 57,412 | 637.9 | 6.27 ms | 61 | 3 | 0 | 0 | 649.25 MiB |

With the **same jar** (`d8ea014f`) and the **same JVM settings**, changing only the cache limit from 384 MiB to automatic took the count of frames over 50 ms from 423 to 12. With the smaller cap as many as 527 sections in one frame used the original rendering path. That path can read vertex data back through OpenGL before submitting it to Vulkan. The counter records any use of the original path, including formats that cannot be batched. It does not time the readback itself. The automatic budget allowed 1,024 MiB of original vertex data on this card, allocated as needed. Vertices pack from 28 to 16 bytes. At the limit the Vulkan vertex buffer holds about 585 MiB. Other GPU resources and temporary buffers used while growing are additional.

The harness records whether the JVM's collection count changed during each of the 24 slowest frames per flight. With the automatic cache and Parallel GC, all 48 of those frames included a collection. With the G1 settings, 34 did. G1 reduced the number of frames over 50 ms from 12 to 3, while the count over 6.95 ms rose from 114 to 460 and p99 rose from 4.56 to 6.27 ms. Overlap alone cannot show how much of the frame a collection occupied.

**Sensitivity to other GPU work.** The host load changed during testing. In an earlier 24-chunk run the new jar and G1 delivered 652 FPS. In another with a game and editor active they delivered only 52 FPS and 142 frames over 50 ms, even though the fallback count stayed at zero. Those exploratory runs and the installed jar with a manual 1,024 MiB limit appear separately in the [full-workload data](benchmarks/stutter-m5.csv), under `dist24-`. Some used shorter crowd and transfer phases. Two investigations that ended after travel, before the full workload finished, are excluded. The tests isolate a cause of stalls at long render distances. They cannot establish the cause of a specific live Hypixel hitch or predict an FPS multiplier for a lobby.

**Checks on the final jar.** Java-only, OpenGL and Vulkan unit tests passed. The Vulkan audit passed in the OptiFine M5 hub and the plain Forge lobby. M5 checked 5,843,142 world light lookups, including 2,531,481 neighbor lookups, and 921,600 entity names. Startup fallback tests passed with and without M5. The audit mode uses the original cache limit for comparison with OpenGL. The flight tests exercise growth beyond 384 MiB on the RTX 2060. They do not simulate driver allocation failure or establish the appropriate limit for every GPU.

### Repeating the measurements

Use a local OptiFine 1.8.9 HD U M5 jar and Java 8. The offline harness uses `-Xms512m -Xmx4096m` for this workload. Later JVM arguments override the initial size. These Bash examples use the current Vulkan build. Replace `"$JAR"` with the earlier renderer jar for the stored baseline. Use a new name per recording to preserve previous results.

```bash
OF=/path/to/OptiFine_1.8.9_HD_U_M5.jar
./build.sh --test --vulkan
JAR=build/libs/native-terrain-1.8.9-0.1.0-vulkan.jar
common=(--jar "$JAR" --with-optifine --optifine "$OF" --single-gl --all-cores)
flight=(--flight-only --stutter-distance 24)
g1=(--jvm-arg=-Xms2048m --jvm-arg=-XX:+UseG1GC --jvm-arg=-XX:MaxGCPauseMillis=12
    --jvm-arg=-XX:+ExplicitGCInvokesConcurrent --jvm-arg=-Dnativeterrain.g1WorldLoads=true)

./build.sh --stutter fixed-24 "${common[@]}" "${flight[@]}" --jvm-arg=-Dnativeterrain.cacheMiB=384
./build.sh --stutter auto-24 "${common[@]}" "${flight[@]}"
./build.sh --stutter tuned-24 "${common[@]}" "${flight[@]}" "${g1[@]}"
python3 tools/stutter.py fixed=build/stutter/fixed-24.log auto=build/stutter/auto-24.log tuned=build/stutter/tuned-24.log

./build.sh --stutter full-16 "${common[@]}" "${g1[@]}"
./build.sh --stutter repeat-16 "${common[@]}" "${g1[@]}" \
    --jvm-arg=-Dterrain.stutterCycles=12 --jvm-arg=-Dterrain.stutterReturn=true
```

Use `--jvm-arg=-Dnativeterrain.cacheMiB=1024` to test only the larger logical limit on the installed build. For G1 with ordinary world loads omit the last G1 argument. To pool repeated recordings pass comma-separated paths after each label, for example `python3 tools/stutter.py auto=build/stutter/auto-24.log,build/stutter/auto-24b.log`. Flight-only recordings contribute to travel figures. Rates spanning all three gameplay scenes and world-change medians use only full recordings.
