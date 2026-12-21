package terrain.client;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.RandomAccess;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;

/**
 * Render-thread copy of the regular section graph. Worker threads only enqueue
 * changes. The same queue covers a section moving to a new world coordinate.
 */
final class NativeWalk {
    private static final int NODE = 40;
    private static final EnumFacing[] FACES = EnumFacing.values();
    static final boolean VERIFY = Boolean.getBoolean("nativeterrain.verifyWalk")
            || Boolean.getBoolean("nativeterrain.audit");
    private final ByteBuffer grid, camera = Geometry.direct(27 * 8);
    private final ByteBuffer order;
    private final Subset[] subsets = new Subset[5];
    private final RenderChunk[] original;
    private List<?> source, adoptedSource;
    private int adoptedCount;
    private boolean adoptedIndexed;
    private final int width;
    private final RenderChunk[] chunks;
    private final ArrayList<RenderChunk> changed = new ArrayList<>();
    final byte[] layers;
    final int[] stamps;
    private final LayerTable tables;
    private volatile boolean pending = true;
    private boolean rebuild = true, supported = true, masksChanged;
    private int count, rejected, checked, traversals;
    // Only the render thread publishes snapshots. The worker queue never updates the grid itself.
    private static final boolean PREFIX = !Boolean.getBoolean("nativeterrain.noPrefix");
    private static long nextRevision;
    private long revision;
    static int total, verified;
    private CompiledChunk lastMesh;
    private long lastPortals;

    NativeWalk(int width, RenderChunk[] chunks, int[] adjacent) {
        this(width, chunks, adjacent, attach(chunks));
    }

    NativeWalk(int width, RenderChunk[] chunks, int[] adjacent, int[] stamps) {
        this.width = width;
        this.chunks = chunks;
        grid = Geometry.direct(chunks.length * NODE);
        original = chunks.clone();
        order = Geometry.direct(chunks.length * 13 + (chunks.length + 1) * subsets.length * Integer.BYTES);
        for (int i = 0; i < subsets.length; ++i) subsets[i] = new Subset(i);
        layers = new byte[chunks.length];
        this.stamps = stamps;
        tables = terrain.vulkan.Vulkan.layers() && !Boolean.getBoolean("nativeterrain.noGather")
                ? new LayerTable(chunks) : null;
        for (int i = 0; i < adjacent.length; ++i)
            grid.putInt((i / 6) * NODE + (i % 6) * 4, adjacent[i]);
    }

    // A subset lives only as long as the matching visibility snapshot.
    // RenderGlobal retains the canonical list of real section info objects.
    private final class Subset extends AbstractList<Object> implements RandomAccess {
        final int offset;
        int length;

        Subset(int layer) {
            offset = 12*chunks.length + Integer.BYTES*(subsets.length + layer*chunks.length);
        }

        @Override public int size() { return length; }

        @Override public Object get(int i) {
            if (i < 0 || i >= length) throw new IndexOutOfBoundsException();
            return source.get(order.getInt(offset+i*Integer.BYTES));
        }
    }

    List<?> subset(int layer) { return subsets[layer]; }

    void publish(List<?> source, List<List<Object>> layers, List<Object> tiles) {
        this.source = source;
        for (int i = 0; i < subsets.length; ++i) {
            Subset list = subsets[i];
            list.length = order.getInt(12*chunks.length + Integer.BYTES*i);
            if (!VERIFY) continue;
            List<?> expected = i < layers.size() ? layers.get(i) : tiles;
            if (expected.size() != list.length) throw new AssertionError("Material size " + i);
            for (int j = 0; j < list.length; ++j)
                if (expected.get(j) != list.get(j)) throw new AssertionError("Material order " + i);
        }
    }

    private static int[] attach(RenderChunk[] chunks) {
        for (RenderChunk chunk : chunks)
            if (!(chunk instanceof SectionStamp) || chunk.getClass() != RenderChunk.class) return null;
        int[] frames = new int[chunks.length];
        for (int i = 0; i < frames.length; ++i)
            ((SectionStamp) chunks[i]).nt$attach(frames, i);
        return frames;
    }

    synchronized void changed(RenderChunk chunk) {
        if (!supported || rebuild) return;
        if (changed.size() >= chunks.length) {
            changed.clear();
            rebuild = true;
        } else changed.add(chunk);
        pending = true;
    }

    private boolean encode(int slot, RenderChunk chunk) {
        if (chunk.getClass() != RenderChunk.class || chunk != original[slot]) return false;
        BlockPos pos = chunk.func_178568_j();
        AxisAlignedBB box = chunk.field_178591_c;
        int x = pos.func_177958_n(), y = pos.func_177956_o(), z = pos.func_177952_p();
        if (((x | y | z) & 15) != 0 || slot % width != Math.floorMod(x >> 4, width)
                || slot / width % 16 != y >> 4 || slot / (width * 16) != Math.floorMod(z >> 4, width)
                || box.field_72340_a != x || box.field_72338_b != y || box.field_72339_c != z
                || box.field_72336_d != x + 16 || box.field_72337_e != y + 16 || box.field_72334_f != z + 16)
            return false;
        CompiledChunk mesh = chunk.func_178571_g();
        if (mesh != lastMesh) {
            lastMesh = mesh;
            lastPortals = 0;
            for (int entry = 0; entry < 6; ++entry) {
                EnumFacing from = FACES[entry].func_176734_d();
                for (int f = 0; f < 6; ++f)
                    if (mesh.func_178495_a(from, FACES[f])) lastPortals |= 1L << (6 * entry + f);
            }
        }
        long key = lastPortals | (long) (slot % width) << 36
                | (long) (slot / (16 * width)) << 43 | (long) (y >> 4) << 50;
        grid.putInt(slot * NODE + 24, x);
        grid.putInt(slot * NODE + 28, z);
        byte mask = (byte) Visibility.mask(mesh);
        masksChanged |= mask != layers[slot];
        layers[slot] = mask;
        grid.putLong(slot * NODE + 32, key | (long) layers[slot] << 54);
        return true;
    }

    private synchronized void update() {
        masksChanged = false;
        if (rebuild) {
            for (int i = 0; i < chunks.length && supported; ++i) supported = encode(i, chunks[i]);
        } else {
            for (int i = 0; i < changed.size() && supported; ++i) {
                RenderChunk chunk = changed.get(i);
                BlockPos p = chunk.func_178568_j();
                int slot = (Math.floorMod(p.func_177952_p() >> 4, width) * 16 + (p.func_177956_o() >> 4)) * width
                        + Math.floorMod(p.func_177958_n() >> 4, width);
                if (slot >= 0 && slot < chunks.length && chunks[slot] == chunk) supported = encode(slot, chunk);
            }
        }
        lastMesh = null;
        changed.clear();
        if (PREFIX) revision = ++nextRevision;
        pending = rebuild = false;
    }

    // A completed build can arrive between the walk and rendering. Keep
    // the game's chosen order. Reindex the five masks only when membership
    // actually changed, including a transition to or from an empty layer.
    boolean refresh() {
        if (!supported) return false;
        if (!pending) return true;
        update();
        if (!supported) return false;
        if (!masksChanged) return true;
        indexLayers();
        return true;
    }

    boolean canPreindex() { return stamps != null && supported; }

    void clearAdopt() {
        adoptedSource = null;
        adoptedCount = 0;
        adoptedIndexed = false;
    }

    void beginAdopt() {
        clearAdopt();
        for (Subset list : subsets) list.length = 0;
    }

    // Record each renderInfos entry as M5Queue drains into it. Because the
    // output index never exceeds the traversal read index, slot writes never
    // clobber unread entries in order.
    void addAdopted(int outIndex, int slot, int mask) {
        order.putInt(outIndex * 8, slot);
        for (int bits = mask & 31; bits != 0; bits &= bits - 1) {
            Subset list = subsets[Integer.numberOfTrailingZeros(bits)];
            order.putInt(list.offset + list.length++ * Integer.BYTES, outIndex);
        }
    }

    void finishAdopt(List<?> source, int length, boolean indexed) {
        count = length;
        adoptedSource = source;
        adoptedCount = length;
        adoptedIndexed = indexed;
        if (indexed) {
            for (int i = 0; i < subsets.length; ++i)
                order.putInt(12 * chunks.length + Integer.BYTES * i, subsets[i].length);
        }
    }

    // The M5 render list is a subset of the queue. Once the visibility pass
    // has finished, index exactly those objects in their original order.
    boolean adopt(List<?> source) {
        if (stamps == null || source.size() > chunks.length || !supported) return false;
        if (adoptedSource == source && adoptedCount == source.size()) {
            if (!pending && adoptedIndexed) return true;
            if (pending) update();
            if (!supported) return false;
            indexLayers();
            adoptedIndexed = true;
            return true;
        }
        clearAdopt();
        if (pending) update();
        if (!supported) return false;
        count = source.size();
        for (int i = 0; i < count; ++i) {
            Object info = source.get(i);
            if (!(info instanceof M5Queue.Info)) return false;
            RenderChunk chunk = ((M5Queue.Info) info).nt$section();
            if (!(chunk instanceof SectionStamp)) return false;
            int slot = ((SectionStamp) chunk).nt$slot();
            if (slot < 0 || slot >= chunks.length || chunks[slot] != chunk) return false;
            order.putInt(i * 8, slot);
        }
        indexLayers();
        return true;
    }

    private void indexLayers() {
        for (Subset list : subsets) list.length = 0;
        for (int i = 0; i < count; ++i) {
            for (int mask = layers[slot(i)]; mask != 0; mask &= mask - 1) {
                Subset list = subsets[Integer.numberOfTrailingZeros(mask)];
                order.putInt(list.offset + list.length++ * Integer.BYTES, i);
            }
        }
        for (int i = 0; i < subsets.length; ++i)
            order.putInt(12*chunks.length + Integer.BYTES*i, subsets[i].length);
    }

    boolean search(ICamera view, BlockPos origin, int root, boolean smart) {
        if (!supported || !SectionClip.capture(view, camera)) return false;
        if (pending) update();
        if (!supported) return false;
        long length = NativeBridge.traverse(grid, order, camera, width, origin.func_177958_n(),
                origin.func_177952_p(), root, smart, revision);
        return accept(length);
    }

    boolean searchM5(ICamera view, BlockPos origin, int root, boolean smart, int distanceSq, int maxY) {
        if (!supported || !SectionClip.capture(view, camera, true)) return false;
        if (pending) update();
        return supported && accept(NativeBridge.traverseM5(grid, order, camera, width,
                origin.func_177958_n(), origin.func_177952_p(), root, smart, distanceSq, maxY));
    }

    private boolean accept(long length) {
        count = (int) length;
        rejected = (int) (length >>> 32);
        if (count > 0) {
            traversals++;
            ++total;
        }
        return count > 0;
    }

    int size() { return count; }
    int slot(int i) { return order.getInt(i * 8); }
    int route(int i) { return order.getInt(i * 8 + 4); }

    void setTraversalForTest(int total, int[] slots, int[] routes) {
        count = total;
        rejected = 0;
        pending = false;
        rebuild = false;
        supported = true;
        for (int i = 0; i < total; ++i) {
            order.putInt(i * 8, slots[i]);
            order.putInt(i * 8 + 4, routes[i]);
        }
    }

    int subsetCountForTest(int layer) { return order.getInt(12 * chunks.length + Integer.BYTES * layer); }

    int subsetEntryForTest(int layer, int index) {
        return order.getInt(subsets[layer].offset + index * Integer.BYTES);
    }

    boolean gather(IntBuffer out, int layer, int expected, double x, double y, double z, double guard,
                   double cameraX, double cameraY, double cameraZ) {
        return tables != null && tables.gather(grid, order, count, out, layer, expected,
                x, y, z, guard, cameraX, cameraY, cameraZ);
    }

    void markRejected(int frame) {
        for (int i = 0; i < rejected; ++i) {
            int slot = order.getInt(chunks.length * 8 + i * 4);
            if (stamps == null) chunks[slot].func_178577_a(frame);
            else stamps[slot] = frame;
        }
    }

    void verify(int frame, int found, int[] slots, int[] routes, byte[] masks) {
        if (count != found) throw new AssertionError("Section count " + count + " != " + found);
        for (int i = 0; i < count; ++i) {
            int slot = slots[i];
            if (slot(i) != slot || route(i) != routes[slot] || layers[slot] != masks[slot])
                throw new AssertionError("Section traversal diverged at " + i + " expected " + slot + "/" +
                        routes[slot] + "/" + masks[slot] + " got " + slot(i) + "/" + route(i) + "/" + layers[slot(i)]);
        }
        checkStamps(frame, found);
    }

    void checkStamps(int frame, int found) {
        if (stamps != null) {
            for (int i = 1; i < found; ++i)
                if (stamps[slot(i)] != frame) throw new AssertionError("Missing visible stamp " + i);
            for (int i = 0; i < rejected; ++i)
                if (stamps[order.getInt(chunks.length * 8 + i * 4)] != frame)
                    throw new AssertionError("Missing rejected stamp " + i);
        }
        ++checked;
        ++verified;
    }

    void report() {
        if (VERIFY || Boolean.getBoolean("nativeterrain.traceWalk"))
            System.out.println("[Native Terrain] native walks=" + traversals + " verified=" + checked);
    }
}
