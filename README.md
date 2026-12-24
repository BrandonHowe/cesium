<h1 align="center">Cesium</h1>

<p align="center">
  <b>Up to 4× the FPS in Minecraft 1.8.9.</b><br>
  Drop-in Forge mod · no setup · built for PvP
</p>

<p align="center">
  <a href="https://github.com/BrandonHowe/cesium/releases/latest/download/cesium-1.8.9-0.1.0-vulkan.jar"><img alt="Install on Windows" src="https://img.shields.io/badge/Install%20on%20Windows-0078D4?style=for-the-badge" height="48"></a>
  &nbsp;&nbsp;
  <a href="https://github.com/BrandonHowe/cesium/releases/latest/download/cesium-1.8.9-0.1.0-vulkan.jar"><img alt="Install on Linux" src="https://img.shields.io/badge/Install%20on%20Linux-E95420?style=for-the-badge" height="48"></a>
</p>

<p align="center">
  <sub>One jar for both. Drop it into the <code>mods</code> folder of a Forge 1.8.9 instance and launch.</sub>
</p>

<p align="center">
  <img alt="Minecraft 1.8.9" src="https://img.shields.io/badge/Minecraft-1.8.9-3c8527">
  <img alt="Forge 11.15.1.2318" src="https://img.shields.io/badge/Forge-11.15.1.2318-1e2a3a">
  <img alt="Vulkan 1.3" src="https://img.shields.io/badge/Vulkan-1.3-ac162c">
  <img alt="Windows and Linux" src="https://img.shields.io/badge/platform-Windows%20%7C%20Linux-informational">
  <img alt="Status: experimental" src="https://img.shields.io/badge/status-experimental-orange">
  <img alt="License: MIT" src="https://img.shields.io/badge/license-MIT-blue">
</p>

---

Cesium replaces 1.8.9's OpenGL renderer with a Vulkan one, resulting in a 3-4x performance improvement and significantly reduced lagspikes. Cesium is specifically built for PvP servers, including Hypixel, though the performance improvements are similar for singleplayer and other servers. It works as a drop-in in Forge and requires no special setup. Cesium is compatible and works together with OptiFine to produce the highest performance improvements.

## Performance

<img alt="Bar chart of average FPS on Forge 1.8.9 without and with Cesium. Singleplayer world: 339 vs 1,365 FPS (4.0×). Hypixel Bedwars lobby: 168 vs 620 FPS (3.7×). Hypixel Bedwars match: 246 vs 1,338 FPS (5.4×)." src="docs/images/benchmark.svg" width="100%">

## Installation

1. Install **Forge 1.8.9** (11.15.1.2318). A separate instance in Prism Launcher or MultiMC keeps things tidy.
2. Download `cesium-1.8.9-0.1.0-vulkan.jar` from the [latest release](https://github.com/BrandonHowe/cesium/releases/latest) and drop it into the instance's `mods` folder.
3. Launch the game. That's it.

Cesium turns on Vulkan and **Use VBOs** by itself. To check it's working, join a world and press **F3**. You should see **`Cesium - Vulkan`**. If Vulkan can't start on your system, Cesium logs why and keeps the game running on OpenGL.

### With OptiFine

Put OptiFine **1.8.9 HD U M5** in the same `mods` folder. No extra setup is needed. Connected textures, custom skies and OptiFine's settings keep working, and Cesium takes over the drawing.

**Shader packs, antialiasing and anisotropic filtering need OpenGL.** If a shader pack is loaded at startup, Cesium steps aside and lets OptiFine render. Other OptiFine versions are detected and left alone. More detail is in [docs/OPTIFINE.md](docs/OPTIFINE.md).

### Turning things off

Everything is controlled with optional JVM arguments; you don't need any of them.

| JVM argument | Effect |
| --- | --- |
| `-Dcesium.vulkan=false` | Stay on OpenGL. Terrain batching still applies. |
| `-Dcesium.optifine=false` | Leave OptiFine M5 on its own renderer. |
| `-Dcesium.disable=true` | Turn the whole mod off. |

The [configuration guide](docs/CONFIGURATION.md) covers GC tuning for fewer stutters and the full list of switches.

### Controls

| Key | Action |
| --- | --- |
| **F3** | Shows the active renderer plus p50/p99 frame times over the last 512 frames. |
| **F9** | Toggles terrain batching for quick A/B comparison and resets the timing window. Rebindable as "Toggle Cesium". |

### Tips

- On Mesa (e.g. Zink), `mesa_glthread=false` as a **per-instance** environment variable can help. Don't set it system-wide.
- For stutter in dense terrain, see [Reducing pauses on Java 8](docs/CONFIGURATION.md#reducing-pauses-on-java-8). It has a tested G1 setup.
- When comparing FPS against another setup, match resolution, FOV, render distance and graphics settings, set Max Framerate to Unlimited and turn off VSync.

## Editions

| Jar | What it does |
| --- | --- |
| `cesium-1.8.9-0.1.0-vulkan.jar` | **Recommended.** Full Vulkan renderer, with the OpenGL paths as a fallback |
| `cesium-1.8.9-0.1.0.jar` | OpenGL terrain acceleration only, using native multi-draw |
| `cesium-1.8.9-0.1.0-java.jar` | OpenGL terrain acceleration in pure Java, for other platforms (untested on macOS) |
| `frame-meter-1.8.9-0.1.0.jar` | Standalone frame-time recorder (F10) for fair comparisons; works with or without Cesium |

Each jar runs on both Windows and Linux. Install only one Cesium jar per instance. On Windows, native libraries are extracted once to `%TEMP%\cesium-<hash>\`; deleting that folder is safe.

## Features

- **Vulkan everywhere it counts.** Terrain, entities, block entities, particles, text, GUI and post-processing effects are recorded on a worker thread and submitted through Vulkan 1.3 dynamic rendering. Commands use multi-draw where the driver supports it.
- **Native visibility.** Chunk-section culling runs in C++: a breadth-first portal and frustum walk that reuses work between frames. Occlusion rectangles skip hidden geometry.
- **Compact terrain storage.** Vertices pack from 28 to 16 bytes in a device-local cache that grows on demand and sizes itself to your GPU.
- **Cheap crowds.** Player models, armor, nameplates, holograms, signs, skulls and item frames are cached and batched. A lobby full of players stops being a draw-call storm.
- **Stationary frame reuse.** When the camera is still, opaque terrain is reused from the last frame. Entities, particles and UI still render every frame.
- **Fewer world-change stalls.** Redundant `System.gc()` calls on server transfers are skipped when the heap has room. An optional G1 mode is also available.
- **OptiFine M5 compatible.** Connected textures, custom sky and OptiFine's model hooks keep working. Shader packs fall back to OpenGL automatically.
- **Safe fallback.** If Vulkan can't start, the game keeps running on OpenGL. Every optimization has its own kill switch.

## Requirements

- **Windows 10/11 or Linux**, 64-bit. Linux needs X11 or Xwayland.
- **Minecraft 1.8.9** with **Forge 11.15.1.2318** on 64-bit **Java 8**.
- A GPU driver with **Vulkan 1.3**. Most NVIDIA, AMD and Intel GPUs support it with up-to-date drivers. Without it, Cesium still speeds up terrain on OpenGL.
- Optional: **OptiFine 1.8.9 HD U M5**.

> **Windows support is new.** It builds from the same code and passes the full test suite under Wine, but hasn't yet been tested on real Windows hardware. Please [open an issue](../../issues) with your GPU and log if anything looks wrong.

## Compatibility and safety

- Cesium is a **client-side** coremod. It doesn't touch login, protocol, movement, hit detection, ping or tick rate. That doesn't mean any given server allows it, so check their rules.
- The bytecode transformer targets Forge 11.15.1.2318 exactly. Other coremods, mods that make raw OpenGL calls, and unusual resource packs are untested. Start with a throwaway world.
- With an OptiFine version other than M5, Cesium disables its renderer hooks and stays out of OptiFine's way.
- Driver failures or device loss after startup can still end a session. If rendering breaks, add `-Dcesium.vulkan=false` and restart.

## Building from source

The build runs on Linux and cross-compiles the Windows libraries. Requirements: JDK 8, Python 3.8+, curl and a C++17 compiler. The Vulkan build also needs Vulkan, OpenGL and X11 headers, `pkg-config` and `glslangValidator`. Windows libraries need MinGW-w64. With Nix, all of these are resolved automatically. Without MinGW, the build warns and produces Linux-only jars; `--windows` makes the Windows libraries required.

```sh
./build.sh --vulkan --test     # cesium-…-vulkan.jar
./build.sh --test              # cesium-….jar (OpenGL + JNI)
./build.sh --java-only --test  # cesium-…-java.jar
./build.sh --meter --test      # frame-meter-….jar
```

Jars land in `build/libs/`. Dependencies are pinned by SHA-256 in `tools/*.lock` and cached in `~/.cache/cesium`, along with compiled C++ objects whose source has not changed. The full test harness covers image comparisons between OpenGL and Vulkan, Vulkan validation, OptiFine and paired benchmarks, all in isolated namespaces. It's documented in [docs/TESTING.md](docs/TESTING.md).

## Documentation

| | |
| --- | --- |
| [BENCHMARKS.md](BENCHMARKS.md) | All performance results, method and reproduction steps |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | How visibility, terrain storage, batching, frames and memory work |
| [docs/CONFIGURATION.md](docs/CONFIGURATION.md) | GC tuning, the profiler, and every `-Dcesium.*` switch |
| [docs/OPTIFINE.md](docs/OPTIFINE.md) | OptiFine M5 details and limits |
| [docs/TESTING.md](docs/TESTING.md) | Build editions, Frame Meter, and the isolated test and benchmark harness |

## License

Cesium is released under the [MIT License](LICENSE). The Vulkan jar bundles Shaderc, glslang, SPIRV-Tools and LWJGL's Shaderc build under their own permissive licenses, whose notices ship in the jar under `META-INF/licenses`. The Windows libraries statically include the GCC runtime under the GCC Runtime Library Exception.

## Acknowledgements

[Metal189's architecture notes](https://github.com/bomberfish/metal189/blob/main/docs/ARCHITECTURE.md) informed the early visibility and batching experiments. Cesium uses its own native code and shaders.

Not affiliated with Mojang, Microsoft, Hypixel, Minecraft Forge or OptiFine.
