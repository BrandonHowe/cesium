# Configuration

Cesium is configured entirely through JVM arguments set before launch.

## Reducing pauses on Java 8

For stalls while moving through dense terrain, first check the render distance and leave terrain batching enabled. The current Vulkan build [sizes its terrain cache for the GPU](../BENCHMARKS.md#terrain-cache-at-24-chunks) on startup. On the tested RTX 2060 it grows on demand up to 1,024 MiB in Minecraft vertex units. Remove any smaller `-Dcesium.cacheMiB` override to use that default. On the older hub build, `-Dcesium.cacheMiB=1024` reproduced the larger limit on that GPU. This setting is independent of the Java heap.

Try the automatic cache with your existing Java settings first. In the 24-chunk flight, G1 reduced the number of long pauses further but increased the number of frames over 6.95 ms. For the [tested G1 setup](../BENCHMARKS.md#java-8-collector-comparison), set the instance's minimum memory to **2,048 MiB** and maximum to **4,096 MiB** in Prism Launcher. Keep the Cesium arguments from the [installation steps](../README.md#installation). If the profile already specifies a collector, select only one. Add these JVM arguments to the test instance and restart.

```text
-XX:+UseG1GC -XX:MaxGCPauseMillis=12 -XX:+ExplicitGCInvokesConcurrent -Dcesium.g1WorldLoads=true
```

The first three arguments select and tune G1. The 12 ms pause target is a goal the JVM can exceed. The last argument lets G1 choose when to collect on entry into a world while at least one third of the heap and at least 512 MiB are free. It can keep more old worlds in memory temporarily. Disconnects and integrated server startup follow the usual burst rule. The mod leaves the launcher's settings alone.

For a comparison with G1 alone, remove the last argument. To restore Minecraft's collection requests as well, add `-Dcesium.keepWorldGc=true`. The [offline results](../BENCHMARKS.md#java-8-collector-comparison) include a long frame with the revised mod on the default Parallel collector. Check frame times on your own system before keeping a change.


## Spike profiler

Type `/cesiumspikes` in chat to record slow frames with a breakdown by phase. The breakdown covers entities and block entities, flush reasons and packets. Use `/cesiumspikes on [seconds]`, `off`, `toggle` or `status`. Results go to `logs/cesium-spikes.log`.

## Diagnostic switches

Change JVM arguments before launch. Each switch is independent unless noted. Keep the defaults for the primary comparison.

| JVM argument | Effect |
| --- | --- |
| `-Dcesium.vulkan=false` | Stay on OpenGL. Vulkan is on by default in the Vulkan jar on supported platforms. |
| `-Dcesium.optifine=false` | Leave OptiFine M5 on its own renderer. Compatibility mode is on by default when M5 is detected. |
| `-Dcesium.keepVboSetting=true` | Don't turn on Use VBOs automatically. |
| `-Dcesium.timings=true` | Add GPU timestamps and CPU wait statistics to Vulkan diagnostics. Queries add work. |
| `-Dcesium.noOcclusion=true` | Skip fine terrain clipping and occlusion on the command worker. |
| `-Dcesium.noStateHints=true` | Read the model texture, light coordinates and white color back from OpenGL even immediately after setting them. Audit mode checks known values against OpenGL. |
| `-Dcesium.noStateCache=true` | Read the OpenGL state again on each draw. |
| `-Dcesium.noItems=true` | Disable held-item mesh caching. |
| `-Dcesium.coarseFaces=true` | Cull section faces without finer plane ranges. |
| `-Dcesium.serial=true` | Record and submit Vulkan commands on the render thread. |
| `-Dcesium.asyncSubmit=false` | Keep the recording thread, submit on the client thread. |
| `-Dcesium.offscreen=true` | Render to an intermediate image before copying to the swapchain. |
| `-Dcesium.hostDraws=false` | Disable the optional host multi-draw extension. |
| `-Dcesium.perPage=true` | Submit terrain one page at a time while retaining the shared allocation. |
| `-Dcesium.compact=false` | Use 28-byte terrain vertices throughout. |
| `-Dcesium.noGather=true` | Build visible terrain ranges in Java. |
| `-Dcesium.earlySky=true` | Draw the sky in the original order. |
| `-Dcesium.noTerrainReuse=true` | Redraw the opaque and cutout layers even when all inputs match. |
| `-Dcesium.noStreamTuning=true` | Use the original upload buffer for every frame. |
| `-Dcesium.noVertices=true` | Restore individual vertex setters for stock particles and shadows. |
| `-Dcesium.noUpload=true` | Use the generic array path for those quads. |
| `-Dcesium.noMaterials=true` | Start a new model batch at each texture change. |
| `-Dcesium.noFilters=true` | Set and invalidate texture filters individually. |
| `-Dcesium.noNameCache=true` | Format remote player and stock entity names through the game on every draw. |
| `-Dcesium.noModelMeshes=true` | Draw brightness models such as item frame borders one quad at a time. |
| `-Dcesium.noDirectCalls=true` | With OptiFine, keep its reflective calls of Forge's per-object render hooks and always build the living-entity render events. |
| `-Dcesium.noEventSkip=true` | With OptiFine, build the living-entity render events even when no listener is registered. |
| `-Dcesium.noUnpackedCalls=true` | With OptiFine, keep the argument array and boxed numbers at each redirected Forge hook call, and OptiFine's reflective armor texture call. |
| `-Dcesium.noLightPath=true` | Use the neighbor light query for every block entity and entity. |
| `-Dcesium.noNeighborLight=true` | Use the game's own neighbor query, which creates five positions per light type, for signs, heads, banners, chests and other blocks that let light through. |
| `-Dcesium.keepWorldGc=true` | Pass every world-load collection request through to the JVM, including rapid repeats. |
| `-Dcesium.g1WorldLoads=true` | Let G1 handle collection on world entry with ample heap space. Disabled by default. The keepWorldGc switch takes precedence. |
| `-Dcesium.traceCaches=true` | Log model mesh, sprite report and direct call counts when the caches are cleared and at exit. |
| `-Dcesium.separateLabels=true` | Draw the background and dim text separately. |
| `-Dcesium.noPlayerFlags=true` | Query crouching and visible skin parts through the original methods. |
| `-Dcesium.noCenters=true` | Revisit all chunk coordinates around every player, including duplicates. |
| `-Dcesium.noPlayerLight=true` | Use the normal player brightness query throughout. |
| `-Dcesium.noEntityLight=true` | Build a new block position for the eye light query of every stock entity other than a remote player. |
| `-Dcesium.noTintSkip=true` | Ask every living entity other than a remote player for its brightness on each model and layer pass, even when the renderer's color multiplier ignores it. |
| `-Dcesium.noPlayerEventSkip=true` | Build the two player render events for every player even when no listener is registered. |
| `-Dcesium.noFrameHolder=true` | Build a new item entity around the stack of every item frame in every frame. |
| `-Dcesium.directArmorCache=true` | Give each leather armor stack one place in the dye cache instead of four, as before. For comparison runs. |
| `-Dcesium.noItemViews=true` | Recompute item perspective transforms through Forge. |
| `-Dcesium.noPrefix=true` | Start each native visibility walk from its root. |
| `-Dcesium.freshLists=true` | Use the original Java list allocation during terrain setup. |
| `-Dcesium.eagerSections=true` | Build every Java section record as soon as it is selected. |
| `-Dcesium.noRebuildCache=true` | Scan all selected sections for pending rebuilds on every pass. |
| `-Dcesium.noRefresh=true` | Fall back to Java layer selection when section membership changes during a frame. |
| `-Dcesium.noPositionCache=true` | Reposition the section grid on each request. |
| `-Dcesium.noTemperature=true` | Recalculate biome temperatures for every sky color sample. |
| `-Dcesium.noPoses=true` | Use the original OpenGL matrix stack for model parts. |
| `-Dcesium.cacheMiB=64` | Override the automatic terrain cache limit in logical MiB from 0 to 1024. Zero disables terrain caching. Small limits can cause severe stalls when Vulkan reads back uncached VBOs. |
| `-Dcesium.javaOnly=true` | Skip native loading. |
| `-Dcesium.noCull=true` | Draw all faces of selected meshes. |
| `-Dcesium.noTranslucent=true` | Keep transparent terrain on the ordinary VBO path. |
| `-Dcesium.noM5Walk=true` | Keep M5's original queue and terrain list handling. |
| `-Dcesium.verifyWalk=true` | Check every eligible native walk against the Java search. On M5 the original queue supplies the render lists in this diagnostic mode. |
| `-Dcesium.noSearch=true` | Keep the game's section traversal. |
| `-Dcesium.noVisibility=true` | Skip cached layer, entity and block-entity filtering. |
| `-Dcesium.noCameraCache=true` | Always recompute visibility from the eye block. |
| `-Dcesium.disable=true` | Disable the transformer's hooks and acceleration at startup. |

