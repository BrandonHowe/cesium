# Native Terrain

An experiment in improving frame times in Minecraft Java Edition 1.8.9 on Linux.
The target is a client-side Forge 11.15.1.2318 mod using Java 8, JNI and C++.
Minecraft keeps control of gameplay, networking, input, resource loading and the UI.

## Run the first test

Choose **Test Java 8 and C++ bridge** in T3 Code or run `./test.sh`.
The script uses a C++17 compiler and resolves JDK 8 through Nix when
`JAVA_HOME` is unset. On other Linux systems, set `JAVA_HOME` to a JDK 8
installation. Generated headers, classes and the shared library go under `build/`.

The Java test passes a synthetic 16 × 16 × 16 section to C++ in one call.
The native function counts exposed faces, treating cells outside the section
as empty. Seven tests cover shared faces, boundaries, a cavity and invalid input.
This checks the bridge only. It draws no frames and requires no game files.

## First rendering experiment

1. Record baseline frame times using a repeatable route through a copy of a local world.
   Track median and 99th percentile frame time separately for still and moving views.
2. Add neighboring section data and generate geometry for opaque cubes.
   Compare the output with a Java reference, including time spent copying data.
3. Draw the geometry with OpenGL in a separate development instance. Keep the
   original renderer available for comparison. Test with OptiFine separately.

Keep game jars, packs, worlds and account data outside this repository.
