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
    private final IntBuffer orderInts;
    private final Subset[] subsets = new Subset[5];
    private final RenderChunk[] original;
    private List<?> source, adoptedSource;
    private int adoptedCount;
    private boolean adoptedIndexed;
    private int[] stepBuf, m5StepBuf;
    int[] subBuf0, subBuf1, subBuf2, subBuf3, subBuf4;
    private final int width;
    private final RenderChunk[] chunks;
    private final ArrayList<RenderChunk> changed = new ArrayList<>();
    final byte[] layers;
    private final byte[] colNonEmpty;
    private int nonEmptyCols;
    private int nonEmptyVersion = 1;
    final int[] stamps;
    private final LayerTable tables;
    private volatile boolean pending = true;
    private boolean rebuild = true, supported = true, masksChanged;
    private int count, rejected, checked, traversals;
    // Only the render thread publishes snapshots. The worker queue never updates the grid itself.
    private static final boolean PREFIX = !Boolean.getBoolean("nativeterrain.noPrefix");
    private static final boolean M5_CACHE = !Boolean.getBoolean("nativeterrain.noM5Cache");
    private static long nextRevision;
    private long revision, graphVersion = 1;
    private final long[] m5CameraBits = new long[27];
    private long m5GraphVersion;
    private int m5OriginX, m5OriginZ, m5Root, m5DistanceSq, m5MaxY;
    private int m5MinBlockX, m5MaxBlockX, m5MinBlockZ, m5MaxBlockZ;
    private boolean m5Smart;
    private boolean m5Cached, m5OrderIntact, m5StepBufValid, m5FromCache;
    private int m5Count, m5Rejected;
    int m5CacheHits;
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
        orderInts = order.asIntBuffer();
        for (int i = 0; i < subsets.length; ++i) subsets[i] = new Subset(i);
        layers = new byte[chunks.length];
        colNonEmpty = new byte[width * width];
        this.stamps = stamps;
        tables = terrain.vulkan.Vulkan.layers() && !Boolean.getBoolean("nativeterrain.noGather")
                ? new LayerTable(chunks) : null;
        for (int i = 0; i < adjacent.length; ++i)
            grid.putInt((i / 6) * NODE + (i % 6) * 4, adjacent[i]);
    }

    // A subset lives only as long as the matching visibility snapshot.
    // RenderGlobal retains the canonical list of real section info objects.
    private final class Subset extends AbstractList<Object> implements RandomAccess {
        final int intOffset;
        int length;

        Subset(int layer) {
            intOffset = 3 * chunks.length + subsets.length + layer * chunks.length;
        }

        @Override public int size() { return length; }

        @Override public Object get(int i) {
            if (i < 0 || i >= length) throw new IndexOutOfBoundsException();
            return source.get(orderInts.get(intOffset + i));
        }
    }

    List<?> subset(int layer) { return subsets[layer]; }

    void publish(List<?> source, List<List<Object>> layers, List<Object> tiles) {
        this.source = source;
        int countBase = 3 * chunks.length;
        for (int i = 0; i < subsets.length; ++i) {
            Subset list = subsets[i];
            list.length = orderInts.get(countBase + i);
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
        int oldX = grid.getInt(slot * NODE + 24);
        int oldZ = grid.getInt(slot * NODE + 28);
        grid.putInt(slot * NODE + 24, x);
        grid.putInt(slot * NODE + 28, z);
        byte oldMask = layers[slot];
        byte mask = (byte) Visibility.mask(mesh);
        masksChanged |= mask != oldMask;
        layers[slot] = mask;
        boolean wasNonEmpty = oldMask != 0;
        boolean isNonEmpty = mask != 0;
        if (wasNonEmpty != isNonEmpty) {
            int col = (slot / (16 * width)) * width + (slot % width);
            int c = colNonEmpty[col] + (isNonEmpty ? 1 : -1);
            colNonEmpty[col] = (byte) c;
            if (c == 0) {
                --nonEmptyCols;
                ++nonEmptyVersion;
            } else if (c == 1 && isNonEmpty) {
                ++nonEmptyCols;
                ++nonEmptyVersion;
            }
        } else if (isNonEmpty && (oldX != x || oldZ != z)) {
            ++nonEmptyVersion;
        }
        grid.putLong(slot * NODE + 32, key | (long) mask << 54);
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
        ++graphVersion;
        if (PREFIX) revision = ++nextRevision;
        pending = rebuild = false;
    }

    boolean sync() {
        if (!supported) return false;
        if (pending) update();
        return supported;
    }

    int nonEmptyVersion() { return nonEmptyVersion; }

    /**
     * Expand bounds[0..3] = {minBlockX, maxBlockX, minBlockZ, maxBlockZ}
     * with every column that currently has at least one non-empty CompiledChunk
     * (block geometry or tile entities). Caller must call sync() first.
     */
    boolean expandNonEmptyBounds(int[] bounds) {
        if (nonEmptyCols <= 0) return false;
        int minX = bounds[0], maxX = bounds[1], minZ = bounds[2], maxZ = bounds[3];
        boolean any = false;
        int stride = width * 16;
        for (int iz = 0; iz < width; ++iz) {
            int row = iz * width;
            int rowZ = grid.getInt(iz * stride * NODE + 28);
            for (int ix = 0; ix < width; ++ix) {
                if (colNonEmpty[row + ix] == 0) continue;
                int colX = grid.getInt(ix * NODE + 24);
                if (colX < minX) minX = colX;
                if (colX > maxX) maxX = colX;
                if (rowZ < minZ) minZ = rowZ;
                if (rowZ > maxZ) maxZ = rowZ;
                any = true;
            }
        }
        bounds[0] = minX;
        bounds[1] = maxX;
        bounds[2] = minZ;
        bounds[3] = maxZ;
        return any;
    }

    void invalidateM5Cache() {
        m5Cached = false;
        m5OrderIntact = false;
        m5StepBufValid = false;
        m5FromCache = false;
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

    private int[] stepBuffer() {
        int[] buf = stepBuf;
        if (buf == null) buf = stepBuf = new int[chunks.length << 1];
        return buf;
    }

    int[] adoptStepBuffer() { return stepBuffer(); }

    boolean hasAdopted(List<?> source) {
        return adoptedSource == source && adoptedCount == source.size() && stepBuf != null;
    }

    int adoptedSlot(int i) { return stepBuf[i << 1]; }

    int[] readM5Steps(int total) {
        int[] buf = m5StepBuf;
        if (buf == null) buf = m5StepBuf = new int[chunks.length << 1];
        if (m5FromCache && m5StepBufValid) return buf;
        if (total > 0) {
            orderInts.position(0);
            orderInts.get(buf, 0, total << 1);
            if (m5Cached && m5OrderIntact && total == m5Count) m5StepBufValid = true;
        }
        return buf;
    }

    int[] readSteps(int total) {
        int[] buf = stepBuffer();
        if (total > 0) {
            orderInts.position(0);
            orderInts.get(buf, 0, total << 1);
        }
        return buf;
    }

    void prepareSubsetBuffers(int maxLen) {
        if (maxLen <= 0) return;
        int cap = Math.min(chunks.length, maxLen);
        if (subBuf0 == null || subBuf0.length < cap) {
            int next = subBuf0 == null
                    ? Math.min(chunks.length, Math.max(256, Integer.highestOneBit(cap - 1) << 1))
                    : Math.min(chunks.length, Math.max(cap, subBuf0.length << 1));
            subBuf0 = new int[next];
            subBuf1 = new int[next];
            subBuf2 = new int[next];
            subBuf3 = new int[next];
            subBuf4 = new int[next];
        }
    }

    private void writeSubsets(int n0, int n1, int n2, int n3, int n4) {
        int countBase = 3 * chunks.length;
        orderInts.put(countBase, n0);
        orderInts.put(countBase + 1, n1);
        orderInts.put(countBase + 2, n2);
        orderInts.put(countBase + 3, n3);
        orderInts.put(countBase + 4, n4);
        subsets[0].length = n0;
        subsets[1].length = n1;
        subsets[2].length = n2;
        subsets[3].length = n3;
        subsets[4].length = n4;
        if (n0 > 0) { orderInts.position(subsets[0].intOffset); orderInts.put(subBuf0, 0, n0); }
        if (n1 > 0) { orderInts.position(subsets[1].intOffset); orderInts.put(subBuf1, 0, n1); }
        if (n2 > 0) { orderInts.position(subsets[2].intOffset); orderInts.put(subBuf2, 0, n2); }
        if (n3 > 0) { orderInts.position(subsets[3].intOffset); orderInts.put(subBuf3, 0, n3); }
        if (n4 > 0) { orderInts.position(subsets[4].intOffset); orderInts.put(subBuf4, 0, n4); }
    }

    // Flush the compacted renderInfos slots and five layer index arrays into
    // the direct order buffer in bulk via IntBuffer.put(int[], off, len).
    void finishAdopt(List<?> source, int length, boolean indexed,
                     int n0, int n1, int n2, int n3, int n4) {
        count = length;
        adoptedSource = source;
        adoptedCount = length;
        adoptedIndexed = indexed;
        m5OrderIntact = false;
        if (length > 0) {
            orderInts.position(0);
            orderInts.put(stepBuf, 0, length << 1);
        }
        if (indexed) writeSubsets(n0, n1, n2, n3, n4);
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
        int n = source.size();
        if (n == 0) {
            count = 0;
            writeSubsets(0, 0, 0, 0, 0);
            return true;
        }
        int[] steps = stepBuffer();
        prepareSubsetBuffers(n);
        int[] s0 = subBuf0, s1 = subBuf1, s2 = subBuf2, s3 = subBuf3, s4 = subBuf4;
        byte[] layerMasks = layers;
        RenderChunk[] chunkArr = chunks;
        int n0 = 0, n1 = 0, n2 = 0, n3 = 0, n4 = 0;
        for (int i = 0; i < n; ++i) {
            Object info = source.get(i);
            if (!(info instanceof M5Queue.Info)) return false;
            RenderChunk chunk = ((M5Queue.Info) info).nt$section();
            if (!(chunk instanceof SectionStamp)) return false;
            int slot = ((SectionStamp) chunk).nt$slot();
            if (slot < 0 || slot >= chunkArr.length || chunkArr[slot] != chunk) return false;
            steps[i << 1] = slot;
            int mask = layerMasks[slot] & 31;
            if (mask != 0) {
                if ((mask & 1) != 0) s0[n0++] = i;
                if ((mask & 2) != 0) s1[n1++] = i;
                if ((mask & 4) != 0) s2[n2++] = i;
                if ((mask & 8) != 0) s3[n3++] = i;
                if ((mask & 16) != 0) s4[n4++] = i;
            }
        }
        count = n;
        m5OrderIntact = false;
        orderInts.position(0);
        orderInts.put(steps, 0, n << 1);
        writeSubsets(n0, n1, n2, n3, n4);
        return true;
    }

    private void indexLayers() {
        int n = count;
        if (n <= 0) {
            writeSubsets(0, 0, 0, 0, 0);
            return;
        }
        int[] steps = readSteps(n);
        prepareSubsetBuffers(n);
        int[] s0 = subBuf0, s1 = subBuf1, s2 = subBuf2, s3 = subBuf3, s4 = subBuf4;
        byte[] layerMasks = layers;
        int n0 = 0, n1 = 0, n2 = 0, n3 = 0, n4 = 0;
        for (int i = 0; i < n; ++i) {
            int mask = layerMasks[steps[i << 1]] & 31;
            if (mask == 0) continue;
            if ((mask & 1) != 0) s0[n0++] = i;
            if ((mask & 2) != 0) s1[n1++] = i;
            if ((mask & 4) != 0) s2[n2++] = i;
            if ((mask & 8) != 0) s3[n3++] = i;
            if ((mask & 16) != 0) s4[n4++] = i;
        }
        writeSubsets(n0, n1, n2, n3, n4);
    }

    boolean search(ICamera view, BlockPos origin, int root, boolean smart) {
        if (!supported || !SectionClip.capture(view, camera)) return false;
        if (pending) update();
        if (!supported) return false;
        invalidateM5Cache();
        long length = NativeBridge.traverse(grid, order, camera, width, origin.func_177958_n(),
                origin.func_177952_p(), root, smart, revision);
        return accept(length);
    }

    boolean searchM5(ICamera view, BlockPos origin, int root, boolean smart, int distanceSq, int maxY) {
        return searchM5(view, origin, root, smart, distanceSq, maxY, 1, 0, 1, 0);
    }

    boolean searchM5(ICamera view, BlockPos origin, int root, boolean smart, int distanceSq, int maxY,
                     int minBlockX, int maxBlockX, int minBlockZ, int maxBlockZ) {
        if (!supported || !SectionClip.capture(view, camera, true)) return false;
        if (!sync()) return false;
        return searchM5Captured(origin.func_177958_n(), origin.func_177952_p(), root, smart, distanceSq, maxY,
                minBlockX, maxBlockX, minBlockZ, maxBlockZ);
    }

    boolean searchM5Captured(int ox, int oz, int root, boolean smart, int distanceSq, int maxY,
                             int minBlockX, int maxBlockX, int minBlockZ, int maxBlockZ) {
        if (M5_CACHE && m5Cached && (m5OrderIntact || m5StepBufValid)
                && m5GraphVersion == graphVersion
                && m5OriginX == ox && m5OriginZ == oz && m5Root == root && m5Smart == smart
                && m5DistanceSq == distanceSq && m5MaxY == maxY
                && m5MinBlockX == minBlockX && m5MaxBlockX == maxBlockX
                && m5MinBlockZ == minBlockZ && m5MaxBlockZ == maxBlockZ
                && sameM5Camera()) {
            count = m5Count;
            rejected = m5Rejected;
            m5FromCache = true;
            ++m5CacheHits;
            if (count > 0) {
                traversals++;
                ++total;
            }
            return count > 0;
        }
        invalidateM5Cache();
        long length = NativeBridge.traverseM5(grid, order, camera, width, ox, oz, root, smart, distanceSq, maxY,
                minBlockX, maxBlockX, minBlockZ, maxBlockZ);
        if (!accept(length)) return false;
        if (M5_CACHE) {
            for (int i = 0; i < 27; ++i) m5CameraBits[i] = camera.getLong(i << 3);
            m5GraphVersion = graphVersion;
            m5OriginX = ox;
            m5OriginZ = oz;
            m5Root = root;
            m5Smart = smart;
            m5DistanceSq = distanceSq;
            m5MaxY = maxY;
            m5MinBlockX = minBlockX;
            m5MaxBlockX = maxBlockX;
            m5MinBlockZ = minBlockZ;
            m5MaxBlockZ = maxBlockZ;
            m5Count = count;
            m5Rejected = rejected;
            m5OrderIntact = true;
            m5Cached = true;
        }
        return true;
    }

    private boolean sameM5Camera() {
        for (int i = 0; i < 27; ++i) {
            if (m5CameraBits[i] != camera.getLong(i << 3)) return false;
        }
        return true;
    }

    long verifyBoundedM5(int ox, int oz, int root, boolean smart, int distanceSq, int maxY,
                         int minBlockX, int maxBlockX, int minBlockZ, int maxBlockZ) {
        invalidateM5Cache();
        return NativeBridge.traverseM5(grid, order, camera, width, ox, oz, root, smart, distanceSq, maxY,
                minBlockX, maxBlockX, minBlockZ, maxBlockZ);
    }

    int orderSlot(int i) { return orderInts.get(i << 1); }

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
    int slot(int i) { return m5FromCache && m5StepBufValid ? m5StepBuf[i << 1] : orderInts.get(i << 1); }
    int route(int i) { return m5FromCache && m5StepBufValid ? m5StepBuf[(i << 1) + 1] : orderInts.get((i << 1) + 1); }

    void setTraversalForTest(int total, int[] slots, int[] routes) {
        invalidateM5Cache();
        count = total;
        rejected = 0;
        pending = false;
        rebuild = false;
        supported = true;
        for (int i = 0; i < total; ++i) {
            orderInts.put(i << 1, slots[i]);
            orderInts.put((i << 1) + 1, routes[i]);
        }
    }

    void setRejectedForTest(int[] rejectedSlots) {
        invalidateM5Cache();
        rejected = rejectedSlots.length;
        if (rejected > 0) {
            orderInts.position(chunks.length << 1);
            orderInts.put(rejectedSlots, 0, rejected);
        }
    }

    void setLayerForTest(int slot, byte mask) {
        byte old = layers[slot];
        layers[slot] = mask;
        boolean wasNonEmpty = old != 0;
        boolean isNonEmpty = mask != 0;
        if (wasNonEmpty != isNonEmpty) {
            int col = (slot / (16 * width)) * width + (slot % width);
            int c = colNonEmpty[col] + (isNonEmpty ? 1 : -1);
            colNonEmpty[col] = (byte) c;
            if (c == 0) {
                --nonEmptyCols;
                ++nonEmptyVersion;
            } else if (c == 1 && isNonEmpty) {
                ++nonEmptyCols;
                ++nonEmptyVersion;
            }
        }
    }

    void setNodeForTest(int slot, int x, int y, int z, long portals, byte mask) {
        int ix = slot % width;
        int iz = slot / (16 * width);
        int oldX = grid.getInt(slot * NODE + 24);
        int oldZ = grid.getInt(slot * NODE + 28);
        grid.putInt(slot * NODE + 24, x);
        grid.putInt(slot * NODE + 28, z);
        setLayerForTest(slot, mask);
        if (mask != 0 && (oldX != x || oldZ != z)) ++nonEmptyVersion;
        long key = (portals & ((1L << 36) - 1)) | (long) ix << 36 | (long) iz << 43
                | (long) (y >> 4) << 50 | (long) (mask & 31) << 54;
        grid.putLong(slot * NODE + 32, key);
        pending = false;
        rebuild = false;
        supported = true;
    }

    void bumpGraphVersionForTest() { ++graphVersion; }

    ByteBuffer cameraForTest() { return camera; }

    int subsetCountForTest(int layer) { return orderInts.get(3 * chunks.length + layer); }

    int subsetEntryForTest(int layer, int index) {
        return orderInts.get(subsets[layer].intOffset + index);
    }

    boolean gather(IntBuffer out, int layer, int expected, double x, double y, double z, double guard,
                   double cameraX, double cameraY, double cameraZ) {
        return tables != null && tables.gather(grid, order, count, out, layer, expected,
                x, y, z, guard, cameraX, cameraY, cameraZ);
    }

    void markRejected(int frame) {
        int n = rejected;
        if (n <= 0) return;
        int[] buf = stepBuffer();
        orderInts.position(chunks.length << 1);
        orderInts.get(buf, 0, n);
        int[] st = stamps;
        if (st != null) {
            for (int i = 0; i < n; ++i) st[buf[i]] = frame;
        } else {
            RenderChunk[] chunkArr = chunks;
            for (int i = 0; i < n; ++i) chunkArr[buf[i]].func_178577_a(frame);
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
            int base = chunks.length << 1;
            for (int i = 0; i < rejected; ++i)
                if (stamps[orderInts.get(base + i)] != frame)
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
