package terrain.client;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.BitSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.client.renderer.culling.ClippingHelper;
import net.minecraft.client.renderer.culling.Frustum;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import terrain.launch.TerrainTransformer;

/** Run against the jar, not an exploded directory on the build class path. */
public final class ModTest {
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void reject(Runnable r) {
        try {
            r.run();
            throw new AssertionError("invalid input accepted");
        } catch (IllegalArgumentException expected) {}
    }

    private static void geometry(boolean useNative) {
        Random random = new Random(0xb10c5);
        for (int count : new int[] {1, 7, 1024, 8193, 16384}) {
            int length = count * Geometry.QUAD_BYTES;
            ByteBuffer input = Geometry.direct(length + 17);
            for (int i = 0; i < length; i += 28) {
                input.putFloat(random.nextFloat() * 18 - 1).putFloat(16).putFloat(-0.25f);
                input.putInt(i % 56 == 0 ? 0xff800001 : random.nextInt());
                input.putInt(random.nextInt()).putInt(random.nextInt()).putInt(random.nextInt());
            }
            input.flip();
            ByteBuffer before = Geometry.direct(length);
            before.put(input.duplicate()).flip();
            ByteBuffer result = Geometry.direct(length + 19);
            result.put(length, (byte) 42);
            Geometry.rebase(input, result, 112, 48, 0, useNative, 0);
            require(input.position() == 0 && before.equals(input), "input changed");
            require(result.position() == 0 && result.limit() == length, "wrong upload range");
            for (int i = 0; i < length; i += 28) {
                for (int j = 0; j < 3; j++) {
                    int p = i + 4 * j;
                    float expected = (input.getFloat(p) * 1.000001f + (8 * 1.000001f - 8))
                            + (j == 0 ? 112 : j == 1 ? 48 : 0);
                    require(result.getFloat(p) == expected, "incorrect position");
                }
                for (int j = i + 12; j < i + 28; j++)
                    require(input.get(j) == result.get(j), "color, UV or lightmap changed");
            }
            if (useNative) {
                ByteBuffer java = Geometry.direct(length);
                Geometry.rebase(input, java, 112, 48, 0, false, 0);
                require(java.equals(result), "SSE and Java disagree");
            }
            result.clear();
            require(result.get(length) == 42, "write past end");
        }
        ByteBuffer quad = Geometry.direct(112);
        reject(() -> Geometry.rebase(quad, quad, 0, 0, 0, useNative, 0));
        reject(() -> Geometry.rebase(quad, Geometry.direct(111), 0, 0, 0, useNative, 0));
        reject(() -> Geometry.rebase(quad, ByteBuffer.allocate(112), 0, 0, 0, useNative, 0));
        require(!Geometry.supported(Geometry.direct(111)), "partial quad");
        require(!Geometry.supported(Geometry.direct(0)), "empty buffer");
        require(!Geometry.supported(Geometry.direct(16385 * 112)), "index overflow");
        quad.position(1);
        require(!Geometry.supported(quad), "sliced upload");
        if (useNative) {
            reject(() -> NativeBridge.rebase(quad, Geometry.direct(100), 112, 0, 0, 0, 0));
            reject(() -> NativeBridge.rebase(quad, Geometry.direct(112), -112, 0, 0, 0, 0));
            reject(() -> NativeBridge.rebase(ByteBuffer.allocate(112), quad, 112, 0, 0, 0, 0));
            reject(() -> NativeBridge.draw(new int[2], 1025, 16384));
        }
    }

    private static void faces(boolean useNative) {
        require(Geometry.hiddenMask(-8, 24, 0) == 0, "guard band");
        require(Geometry.hiddenMask(-9, 25, -9) == (1 | 8 | 16), "negative planes");
        require(Geometry.hiddenMask(25, -9, 25) == (2 | 4 | 32), "positive planes");
        if (!useNative) return;
        // Six face directions followed by a bent, concave, out-of-section and
        // degenerate quad. The color word identifies each quad after partition.
        int count = 10;
        ByteBuffer input = Geometry.direct(count * Geometry.QUAD_BYTES);
        ByteBuffer output = Geometry.direct(input.capacity());
        for (int i = 0; i < count; i++) {
            int axis = i < 6 ? i / 2 : 0;
            for (int v = 0; v < 4; v++) {
                int corner = (i & 1) == 0 ? v : (4 - v) % 4;
                float[] xyz = new float[3];
                xyz[axis] = i == 8 ? 17 : (i == 6 && v == 3 ? 2 : 1);
                xyz[(axis + 1) % 3] = corner == 1 || corner == 2 ? 1 : 0;
                xyz[(axis + 2) % 3] = corner >= 2 ? 1 : 0;
                if (i == 7 && v == 2) xyz[1] = xyz[2] = 0.25f;
                if (i == 9) xyz[1] = 0;
                for (float value : xyz) input.putFloat(value);
                input.putInt(i).putInt(v).putInt(i).putInt(v);
            }
        }
        input.flip();
        for (int mask = 0; mask < 64; mask++) {
            long split = Geometry.rebase(input, output, -128, 112, 0, true, mask);
            require((split >>> 32) == mask, "face orientation");
            require((int) split == count - Integer.bitCount(mask), "face count");
            int index = 0;
            for (int hidden = 0; hidden <= 1; hidden++) {
                for (int i = 0; i < count; i++) {
                    if (((mask >> i) & 1) != hidden) continue;
                    for (int v = 0; v < 4; v++) {
                        int p = index++ * Geometry.STRIDE;
                        require(output.getInt(p + 12) == i && output.getInt(p + 16) == v,
                                "face order or winding changed");
                    }
                }
            }
            int[] layout = new int[7], ranges = new int[8];
            require(Geometry.rebase(input, output, -128, 112, 0, true, mask, layout) == split, "partition");
            for (int now = 0; now < 64; ++now) {
                if ((now & (now >> 1) & 0x15) != 0) continue;
                int end = Geometry.select(layout, 17, now, ranges, 0);
                int seen = 0;
                for (int r = 0; r < end; r += 2) {
                    require(ranges[r + 1] > 0, "empty range");
                    for (int i = 0; i < ranges[r + 1]; i++) {
                        int id = output.getInt((ranges[r] - 17 + i) * Geometry.QUAD_BYTES + 12);
                        require((seen & (1 << id)) == 0, "overlapping ranges");
                        seen |= 1 << id;
                    }
                }
                require(seen == ((1 << count) - 1) - now, "wrong dynamic selection");
            }
        }
        reject(() -> NativeBridge.partition(input, output, input.limit(), 0, 0, 0, 1, new int[6]));
    }

    private static void planes() {
        int count = 6 * 17 * 2;
        ByteBuffer src = Geometry.direct(count * Geometry.QUAD_BYTES);
        ByteBuffer dst = Geometry.direct(src.capacity());
        int[] layout = new int[Geometry.PLANE_LAYOUT], ranges = new int[14];
        for (int id = 0; id < count; ++id) {
            int face = id % 6, axis = face / 2;
            int plane = id / 6 % 17;
            for (int v = 0; v < 4; ++v) {
                int k = (face & 1) == 0 ? v : (4-v)%4;
                int offset = id*Geometry.QUAD_BYTES + v*Geometry.STRIDE;
                src.putFloat(offset + axis*4, plane);
                src.putFloat(offset + (axis+1)%3*4, k == 1 || k == 2 ? 1 : 0);
                src.putFloat(offset + (axis+2)%3*4, k >= 2 ? 1 : 0);
                src.putInt(offset+12, id);
                src.putInt(offset+16, v);
            }
        }
        double[] eye = new double[3];
        boolean[] seen = new boolean[count];
        for (int mask = 0; mask < 64; ++mask) {
            Geometry.rebase(src, dst, 112, 0, -32, true, mask, layout);
            for (int pos = -9; pos < 75; ++pos) {
                eye[0] = pos*.25;
                eye[1] = 15.875 - eye[0];
                eye[2] = (pos*7)%23 + .125;
                int n = Geometry.selectPlanes(layout, 17, eye[0], eye[1], eye[2], .125, ranges, 0);
                Arrays.fill(seen, false);
                for (int j = 0; j < n; j += 2) {
                    require(ranges[j+1] > 0, "empty plane run");
                    for (int q = 0; q < ranges[j+1]; ++q) {
                        int offset = (ranges[j]-17+q)*Geometry.QUAD_BYTES;
                        int id = dst.getInt(offset+12);
                        require(!seen[id], "duplicate plane");
                        for (int v = 0; v < 4; ++v)
                            require(dst.getInt(offset+v*Geometry.STRIDE+16) == v, "plane winding");
                        if (id >= count/2) require(seen[id-count/2], "unstable coplanar faces");
                        seen[id] = true;
                    }
                }
                for (int id = 0; id < count; ++id) {
                    double delta = eye[id%6/2] - id/6%17;
                    require(seen[id] == ((id & 1) == 0 ? delta >= -.125 : delta <= .125), "plane omitted");
                }
            }
        }
    }

    private static void indices() {
        ShortBuffer buffer = Geometry.indices();
        int[] offsets = {0, 1, 3, 1, 2, 3};
        for (int i = 0; i < 65536; i += 4) {
            for (int j : offsets)
                require((buffer.get() & 0xffff) == i + j, "bad triangle winding or index");
        }
        require(!buffer.hasRemaining(), "trailing indices");
    }

    private static void allocator() {
        int capacity = 8192;
        QuadAllocator allocator = new QuadAllocator(capacity);
        int[] slots = new int[capacity];
        BitSet occupied = new BitSet(capacity);
        Random random = new Random(71);
        for (int i = 0; i < 30000; i++) {
            int n = 1 + random.nextInt(330);
            int first = allocator.reserve(n);
            if (first < 0) {
                int expected = 0;
                int span = (n + 15) & -16;
                while (expected + span <= capacity) {
                    int next = occupied.nextSetBit(expected);
                    require(next >= 0 && next < expected + span, "missed free run");
                    expected = occupied.nextClearBit(next);
                }
            } else {
                require(first % 16 == 0 && first + n <= capacity, "allocation bounds");
                int end = first + ((n + 15) & -16);
                int next = occupied.nextSetBit(first);
                require(next == -1 || next >= end, "overlapping allocations");
                occupied.set(first, end);
                slots[first] = n;
            }
            if (first < 0 || random.nextBoolean()) {
                int index = random.nextInt(capacity);
                while (slots[index] == 0) index = (index + 1) % capacity;
                allocator.release(index, slots[index]);
                occupied.clear(index, index + ((slots[index] + 15) & -16));
                slots[index] = 0;
            }
            require(occupied.isEmpty() == allocator.empty(), "allocation count");
        }
        for (int i = 0; i < capacity; i++)
            if (slots[i] > 0) allocator.release(i, slots[i]);
        require(allocator.empty() && allocator.reserve(capacity) == 0, "coalescing free space");
        require(allocator.reserve(0) == -1 && allocator.reserve(1) == -1, "capacity exceeded");
        require(RegionCache.streamOrigin(64, -47.75) == -48, "transparent anchor");
        require(RegionCache.streamOrigin(-448, -47.75) == -448, "distant transparent stream");
        require(RegionCache.streamOrigin(-256, 0) == 0, "left transparent boundary");
        require(RegionCache.streamOrigin(256, 0) == 256, "right transparent boundary");
        require(RegionCache.key(-1, 63, -128) == RegionCache.key(-128, 0, -1), "negative region");
        require(RegionCache.key(-129, 0, 0) != RegionCache.key(-128, 0, 0), "signed region alias");
        require(RegionCache.key(0, 255, 0) != RegionCache.key(0, 256, 0), "vertical boundary");
        require(RegionCache.key(29999999, 0, 0) != RegionCache.key(-29999999, 0, 0), "far alias");
        // Verify 64-bit terrain budget math up to 4096 MiB without signed 32-bit overflow.
        require(RegionCache.budgetBytes(-1) == 0L, "negative budget clamped");
        require(RegionCache.budgetBytes(0) == 0L, "zero budget");
        require(RegionCache.budgetBytes(384) == 384L << 20, "384 MiB budget");
        require(RegionCache.budgetBytes(2048) == 2048L << 20 && RegionCache.budgetBytes(2048) > 0L,
                "2048 MiB budget must not overflow int");
        require(RegionCache.budgetBytes(4096) == 4096L << 20 && RegionCache.budgetBytes(4096) > 0L,
                "4096 MiB budget must not overflow int");
        require(RegionCache.budgetBytes(8192) == 4096L << 20, "budget ceiling clamped at 4096 MiB");
        require(!terrain.vulkan.Vulkan.uploadFallbackBuffer(1, Geometry.direct(112), 112),
                "inactive fallback upload must return false");
        require(!terrain.vulkan.Vulkan.drawFallbackBuffer(1),
                "inactive fallback draw must return false");
        terrain.vulkan.Vulkan.discardFallbackBuffer(1);
    }

    private static void frustum() {
        Random rng = new Random(3851);
        SectionClip clip = new SectionClip(25);
        ClippingHelper planes = new ClippingHelper();
        Frustum camera = new Frustum(planes);
        for (int trial = 0; trial < 240; trial++) {
            int x = (rng.nextInt(3710000) - 1855000) * 16;
            int z = (rng.nextInt(3710000) - 1855000) * 16;
            double dx = trial % 4 == 0 ? 0 : rng.nextDouble() * 16;
            camera.func_78547_a(x + dx, 128.0, z + dx);
            for (float[] p : planes.field_78557_a) {
                for (int i = 0; i < 3; i++) p[i] = rng.nextFloat() * 2 - 1;
                p[3] = rng.nextFloat() * 240;
            }
            if (trial % 4 == 0) planes.field_78557_a[0] = new float[]{1, 0, 0, 0};
            require(clip.prepare(camera, x, z), "vanilla frustum unavailable");
            for (int i = 0; i < 400; i++) {
                int bx = x + (rng.nextInt(25) - 12) * 16, by = rng.nextInt(16) * 16;
                int bz = z + (rng.nextInt(25) - 12) * 16;
                AxisAlignedBB box = new AxisAlignedBB(bx, by, bz, bx+16, by+16, bz+16);
                boolean expected = camera.func_78546_a(box);
                require(expected == clip.visible(0, camera, box), "grid frustum mismatch");
                require(expected == clip.visible(0, camera, box), "cached frustum mismatch");
            }
            AxisAlignedBB other = new AxisAlignedBB(x+0.25, -1, z, x+47, 33, z+24);
            require(camera.func_78546_a(other) == clip.visible(0, camera, other), "nonstandard box mismatch");
        }
        require(!clip.prepare(new Frustum(planes) {}, 0, 0), "custom camera bypassed");
        require(!clip.prepare(new Frustum(new ClippingHelper() {}), 0, 0), "custom helper bypassed");
    }

    private static void frames() {
        FrameTimes frames = new FrameTimes();
        long now = 1;
        frames.start(now);
        for (int i = 1; i <= 100; i++) frames.start(now += i * 1000000L);
        require(frames.describe(now).contains("p50 50.00 / p99 99.00"), "percentiles");
        for (int i = 0; i < 512; i++) frames.start(now += 2000000);
        require(frames.describe(now).contains("(512) p50 2.00 / p99 2.00"), "ring wraparound");
        frames.reset();
        require(frames.describe(now).startsWith("Sampling"), "stats reset");
    }

    private static void transform(String simpleName, int expected) throws IOException {
        String name = expected < 0 ? simpleName : "net.minecraft.client.renderer." + simpleName;
        String resource = "/" + name.replace('.', '/') + ".class";
        TerrainTransformer transformer = new TerrainTransformer();
        byte[] original;
        try (InputStream stream = ModTest.class.getResourceAsStream(resource)) {
            ClassWriter writer = new ClassWriter(0);
            new ClassReader(stream).accept(writer, 0);
            original = writer.toByteArray();
        }
        byte[] bytes = transformer.transform("ignored", name, original);
        require(!Arrays.equals(bytes, original), "failed to transform " + name);
        require(transformer.transform(name, name, bytes) == bytes, "double transform");
        require(transformer.transform(name, "other.Class", original) == original, "unrelated class modified");
        ClassNode parsed = new ClassNode(Opcodes.ASM5);
        new ClassReader(bytes).accept(parsed, 0);
        List<String> hooks = new ArrayList<>();
        int created = 0, moved = 0, accessors = 0;
        for (Object obj : parsed.methods) {
            MethodNode method = (MethodNode) obj;
            if (method.name.equals("nt$section")) accessors++;
            for (AbstractInsnNode insn : method.instructions.toArray()) {
                if (!(insn instanceof MethodInsnNode)) continue;
                MethodInsnNode call = (MethodInsnNode) insn;
                if (!call.owner.startsWith("terrain/client/")) continue;
                if (call.owner.equals("terrain/client/SpikeProf")) continue;
                if (call.name.equals("<init>")) created++;
                else if (call.name.equals("onMove")) moved++;
                else hooks.add(call.name);
            }
        }
        if (expected < 0) {
            require(hooks.equals(Arrays.asList("valid", "temperature", "remember")), "sky cache hooks " + hooks);
            return;
        }
        require(created == expected && moved == (expected == 1 ? 1 : 0), "incorrect hook count");
        Collections.sort(hooks);
        if (expected == 2) require(hooks.equals(Arrays.asList("begin", "begin", "drained", "draw", "end", "enqueue", "entities", "lookup", "releaseCaches", "remember", "reuse",
                "select", "select", "selected", "tiles")), "visibility hooks " + hooks);
        if (expected == 1) require(hooks.equals(Arrays.asList("changed", "changed")), "mesh invalidations");
        if (expected == 0) require(accessors == 1 && parsed.interfaces.contains("terrain/client/SectionInfo"),
                "section accessor");
    }

    // Compare the cache key to the original circular-grid arithmetic
    // for every render distance, both sides of zero and the world edge.
    private static void centers() {
        int checked = 0;
        for (int width = 3; width <= 65; width += 2) {
            int span = 16 * width;
            for (int start : new int[]{-30000000, -4097, -129, 0, 29999744}) {
                int[] grid = new int[width];
                int last = Integer.MIN_VALUE;
                for (int x = start; x < start + 256; ++x) {
                    int key = SectionSearch.center(x + 0.875);
                    boolean changed = false;
                    for (int i = 0; i < width; ++i) {
                        int offset = 16 * i;
                        int delta = offset - (x - 8) + span / 2;
                        if (delta < 0) delta -= span - 1;
                        int value = offset - delta / span * span;
                        changed |= grid[i] != value;
                        grid[i] = value;
                    }
                    require(changed == (last != key), "View grid key mismatch");
                    last = key;
                    ++checked;
                }
            }
        }
        System.out.println("PASS " + checked + " circular view grid positions");
    }

    private static void camera() {
        java.nio.FloatBuffer view = Geometry.direct(64).asFloatBuffer();
        java.nio.FloatBuffer lens = Geometry.direct(64).asFloatBuffer();
        lens.put(0, 1).put(5, 2).put(11, -1);
        double[] eye = new double[3];
        for (int yaw = -180; yaw < 180; yaw += 7) {
            float a = (float) Math.cos(Math.toRadians(yaw)), b = (float) Math.sin(Math.toRadians(yaw));
            view.put(0, a).put(8, b).put(5, .75f).put(2, -b).put(10, a).put(15, 1);
            view.put(12, 4*a-2*b).put(13, -1.125f).put(14, -4*b-2*a);
            require(Geometry.eye(view, lens, eye) && Math.abs(eye[0]+4) < .00001
                    && Math.abs(eye[1]-1.5) < .00001 && Math.abs(eye[2]-2) < .00001, "view origin");
        }
        view.put(5, -.75f);
        require(!Geometry.eye(view, lens, eye), "reflected view");
        view.put(5, .75f);
        lens.put(15, 1);
        require(!Geometry.eye(view, lens, eye), "orthographic view");
        require(Geometry.hiddenMask(-.125,16.125,4,.125) == 0
                && Geometry.hiddenMask(-.25,16.25,4,.125) == 9, "near-plane guard");
    }

    // The policy alone, with every input supplied.
    private static void collections() {
        long mib = 1L << 20, gib = 1L << 30, burst = WorldMemory.BURST_NANOS;
        require(WorldMemory.ampleSpace(gib, 4 * gib), "G1 entry with plenty of space");
        require(WorldMemory.ampleSpace(512 * mib, gib), "G1 minimum reserve is inclusive");
        require(!WorldMemory.ampleSpace(512 * mib + 1, gib), "G1 absolute reserve");
        require(!WorldMemory.ampleSpace(3 * gib, 4 * gib), "G1 proportional reserve");
        require(!WorldMemory.ampleSpace(gib, Long.MAX_VALUE) && !WorldMemory.ampleSpace(gib, 0),
                "G1 entry with no known limit");
        require(!WorldMemory.redundant(gib, 4 * gib, 0, -1), "the first world change must collect");
        require(WorldMemory.redundant(gib, 4 * gib, 0, 1), "repeat straight after a collection");
        require(WorldMemory.redundant(gib, 4 * gib, WorldMemory.REDUNDANT - 1, burst - 1), "end of the burst");
        require(!WorldMemory.redundant(gib, 4 * gib, 0, burst), "a later change collects as the game asks");
        require(!WorldMemory.redundant(gib, 4 * gib, 0, 3600 * burst), "a much later change collects");
        require(!WorldMemory.redundant(gib, 4 * gib, WorldMemory.REDUNDANT, 1), "promoted data is collected");
        require(!WorldMemory.redundant(4 * gib - 400 * mib, 4 * gib, 0, 1), "a nearly full heap always collects");
        require(WorldMemory.redundant(3 * gib, 4 * gib, 0, 1), "room left below the limit");
        require(WorldMemory.redundant(gib, Long.MAX_VALUE, 0, 1), "no heap limit");
        // No old generation to measure: the short window alone bounds the burst.
        require(WorldMemory.redundant(gib, 4 * gib, -1, burst - 1), "burst without a generation");
        require(!WorldMemory.redundant(gib, 4 * gib, -1, burst), "later change without a generation");
        require(!WorldMemory.redundant(gib, 4 * gib, -1, -1), "first change without a generation");
        long[] before = WorldMemory.counts();
        WorldMemory.worldChanged();
        WorldMemory.worldChanged();
        WorldMemory.worldChanged();
        long[] after = WorldMemory.counts();
        // This JVM has a small heap with nothing promoted between the calls.
        require(after[0] - before[0] == 3 && after[1] - before[1] == 1, "three changes in a row collect once, got "
                + (after[1] - before[1]));
        try {
            Thread.sleep(WorldMemory.BURST_NANOS / 1_000_000 + 100);
        } catch (InterruptedException interrupted) {
            throw new AssertionError(interrupted);
        }
        WorldMemory.worldChanged();
        long[] later = WorldMemory.counts();
        require(later[0] - after[0] == 1 && later[1] - after[1] == 1, "a change after the burst collects again");
    }

    private static int requests(byte[] bytes, String method, String owner, String name) {
        ClassNode parsed = new ClassNode(Opcodes.ASM5);
        new ClassReader(bytes).accept(parsed, 0);
        int found = 0;
        for (Object obj : parsed.methods) {
            MethodNode node = (MethodNode) obj;
            if (!node.name.equals(method)) continue;
            for (AbstractInsnNode insn : node.instructions.toArray())
                if (insn instanceof MethodInsnNode && ((MethodInsnNode) insn).owner.equals(owner)
                        && ((MethodInsnNode) insn).name.equals(name)) found++;
        }
        return found;
    }

    // Only the two world-change requests move. Out-of-memory recovery and
    // shutdown keep asking the JVM directly.
    private static void worldChange() throws IOException {
        String name = "net.minecraft.client.Minecraft";
        byte[] original;
        try (InputStream stream = ModTest.class.getResourceAsStream("/net/minecraft/client/Minecraft.class")) {
            ClassWriter writer = new ClassWriter(0);
            new ClassReader(stream).accept(writer, 0);
            original = writer.toByteArray();
        }
        TerrainTransformer transformer = new TerrainTransformer();
        byte[] bytes = transformer.transform(name, name, original);
        require(bytes != original && transformer.transform(name, name, bytes) == bytes, "world change hook");
        String system = "java/lang/System", hook = "terrain/client/WorldMemory";
        for (String method : new String[]{"func_71353_a", "func_71371_a"}) {
            require(requests(original, method, system, "gc") == 1, "stock request in " + method);
            require(requests(bytes, method, system, "gc") == 0 && requests(bytes, method, hook, "worldChanged") == 1,
                    "request not routed in " + method);
        }
        require(requests(bytes, "func_71398_f", system, "gc") == 2 && requests(bytes, "func_71405_e", system, "gc") == 1
                && requests(bytes, "func_99999_d", system, "gc") == 1, "recovery or shutdown request changed");
        require(requests(bytes, "func_71398_f", hook, "worldChanged") == 0, "recovery routed through the check");
        System.setProperty("cesium.g1WorldLoads", "true");
        try {
            ClassNode parsed = new ClassNode(Opcodes.ASM5);
            new ClassReader(new TerrainTransformer().transform(name, name, original)).accept(parsed, 0);
            int loads = 0, launches = 0;
            for (Object obj : parsed.methods) {
                MethodNode method = (MethodNode) obj;
                for (AbstractInsnNode insn : method.instructions.toArray()) {
                    if (!(insn instanceof MethodInsnNode)) continue;
                    MethodInsnNode call = (MethodInsnNode) insn;
                    if (!hook.equals(call.owner)) continue;
                    if ("func_71353_a".equals(method.name)) {
                        require("(Ljava/lang/Object;)V".equals(call.desc)
                                && insn.getPrevious().getOpcode() == Opcodes.ALOAD
                                && ((org.objectweb.asm.tree.VarInsnNode) insn.getPrevious()).var == 1,
                                "loadWorld must pass the incoming world");
                        loads++;
                    } else {
                        require("func_71371_a".equals(method.name) && "()V".equals(call.desc),
                                "only loadWorld passes a world");
                        launches++;
                    }
                }
            }
            require(loads == 1 && launches == 1, "G1 hooks");
        } finally {
            System.clearProperty("cesium.g1WorldLoads");
        }
        System.setProperty("cesium.keepWorldGc", "true");
        try {
            byte[] kept = new TerrainTransformer().transform(name, name, original);
            require(requests(kept, "func_71353_a", system, "gc") == 1
                    && requests(kept, "func_71353_a", hook, "worldChanged") == 0, "opt-out still routed the request");
        } finally {
            System.clearProperty("cesium.keepWorldGc");
        }
    }

    public static void main(String[] args) throws IOException {
        collections();
        worldChange();
        centers();
        camera();
        boolean nativeBuild = args[0].equals("native");
        require(NativeBridge.load() == nativeBuild, "packaged library failed to load");
        geometry(nativeBuild);
        faces(nativeBuild);
        if (nativeBuild) planes();
        indices();
        allocator();
        frames();
        frustum();
        if (nativeBuild) WalkTest.run();
        if (nativeBuild) GatherTest.run();
        TickOptTest.run();
        SpikeProfTest.run();
        NativeBridgeTest.run();
        transform("net.minecraftforge.client.ForgeHooksClient", -1);
        transform("chunk.RenderChunk", 1);
        transform("RenderGlobal", 2);
        transform("RenderGlobal$ContainerLocalRenderInformation", 0);
        System.out.println("PASS " + args[0] + " geometry, faces, indices, allocation, frame times, Forge hooks");
    }
}
