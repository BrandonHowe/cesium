package terrain.client;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.util.BlockPos;
import org.lwjgl.opengl.GL15;
import terrain.vulkan.Vulkan;

/** All access, including uploads and disposal, is confined to the client render thread. */
final class RegionCache {
    private static final long MIB = 1L << 20;
    static final int MAX_MIB = 4096;
    private static final Integer OVERRIDE = Integer.getInteger("nativeterrain.cacheMiB");
    private static final int DEFAULT_MIB = Boolean.getBoolean("nativeterrain.vulkan") ? 384 : 128;
    private static final boolean DIRECTIONS = !Boolean.getBoolean("nativeterrain.noDirections");
    private static final int INDEX_BYTES = Geometry.MAX_QUADS * Geometry.INDEX_BYTES;

    private static final Map<Long, List<Page>> regions = new HashMap<>();
    private static ByteBuffer staging;
    private static long allocated;
    static int indexBuffer;

    private RegionCache() {}

    // Center each 256-block region around its origin. Subtracting it before
    // converting to floats avoids jitter near the world's coordinate limits.
    static long key(int x, int y, int z) {
        return ((long) ((x + 128) >> 8) & 0x3ffffffL) << 38
             | ((long) ((z + 128) >> 8) & 0x3ffffffL) << 12 | ((y >> 8) & 0xfff);
    }

    static long bytes() { return allocated; }
    static long budgetBytes(int mib) {
        return (long) Math.max(0, Math.min(MAX_MIB, mib)) * MIB;
    }
    static long budget() {
        // Forge can load this class before Vulkan has selected the GPU.
        int mib = OVERRIDE != null ? OVERRIDE : Vulkan.direct() ? Vulkan.terrainCacheMiB() : DEFAULT_MIB;
        return budgetBytes(mib);
    }

    static final class Page {
        final long key;
        final int x, y, z, bytes;
        final QuadAllocator slots;
        final int[] ranges = new int[Geometry.MAX_BATCH * 2];
        int id, count;

        Page(long key, int x, int y, int z, int capacity) {
            this.key = key;
            this.x = x;
            this.y = y;
            this.z = z;
            bytes = capacity * Geometry.QUAD_BYTES;
            slots = new QuadAllocator(capacity);
            id = GL15.glGenBuffers();
            // The handle also names the Vulkan allocation. Only the reference
            // comparison needs a duplicate of the page in OpenGL memory.
            if (Vulkan.direct()) {
                allocated += bytes;
                return;
            }
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, id);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, (long) bytes, GL15.GL_DYNAMIC_DRAW);
            if (GL15.glGetBufferParameteri(GL15.GL_ARRAY_BUFFER, GL15.GL_BUFFER_SIZE) != bytes) {
                delete();
                return;
            }
            allocated += bytes;
        }

        void release(int first, int quads) {
            if (id == 0) return; // client world already unloaded
            slots.release(first, quads);
            if (!slots.empty()) return;
            delete();
            allocated -= bytes;
            List<Page> pages = regions.get(key);
            pages.remove(this);
            if (pages.isEmpty()) regions.remove(key);
        }

        void delete() {
            if (Vulkan.active()) Vulkan.discard(id);
            GL15.glDeleteBuffers(id);
            id = 0;
            count = 0;
        }
    }

    private static boolean ensureIndices() {
        if (indexBuffer != 0) return true;
        if (budget() < INDEX_BYTES) return false;
        // Storage is independent of the binding target. Use ARRAY_BUFFER here
        // so uploads never disturb the game's element array binding.
        int id = GL15.glGenBuffers();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, id);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, Geometry.indices(), GL15.GL_STATIC_DRAW);
        if (GL15.glGetBufferParameteri(GL15.GL_ARRAY_BUFFER, GL15.GL_BUFFER_SIZE) != INDEX_BYTES) {
            GL15.glDeleteBuffers(id);
            return false;
        }
        indexBuffer = id;
        allocated += INDEX_BYTES;
        return true;
    }

    private static boolean near(int section, int origin) {
        return section >= origin - 256 && section <= origin + 240;
    }

    static int streamOrigin(int section, double camera) {
        int anchor = ((int) Math.floor(camera + 8)) & -16;
        return near(section, anchor) ? anchor : section;
    }

    static boolean upload(TerrainBuffer target, BlockPos pos, ByteBuffer source, boolean ordered, boolean solid) {
        long budget = budget();
        int x = pos.func_177958_n(), y = pos.func_177956_o(), z = pos.func_177952_p();
        int quads = source.limit() / Geometry.QUAD_BYTES;
        // Transparent sections can alternate between spatial regions in the
        // sorted list. Center a separate stream on the view at allocation time
        // to keep adjacent draws together without sorting them ourselves.
        Entity camera = Minecraft.func_71410_x().func_175606_aa();
        long region = ordered ? 1L : key(x, y, z) << 1;
        List<Page> pages = regions.get(region);
        Page page = null;
        int first = -1;
        boolean stored = false;
        try {
            if (!NativeTerrain.quads && !Vulkan.direct() && !ensureIndices()) return false;
            if (pages != null) {
                for (int i = 0; i < pages.size(); i++) {
                    Page candidate = pages.get(i);
                    if (ordered && (!near(x, candidate.x) || !near(z, candidate.z)
                            || candidate.y != (y & -256) + 128)) continue;
                    first = candidate.slots.reserve(quads);
                    if (first >= 0) {
                        page = candidate;
                        break;
                    }
                }
            }
            if (page == null) {
                // A shared 16-bit index pattern is reused per section. baseVertex
                // lets the page grow beyond the 65536-vertex index limit.
                int capacity = NativeTerrain.multiDraw || NativeTerrain.quads ? Geometry.PAGE_QUADS : Geometry.MAX_QUADS;
                if (pages == null) capacity = Math.min(capacity, 16384);
                if (ordered) capacity = 32768;
                while (capacity > 2048 && allocated + (long) capacity * Geometry.QUAD_BYTES > budget)
                    capacity /= 2;
                if (capacity < quads || allocated + (long) capacity * Geometry.QUAD_BYTES > budget) return false;
                int px = (x + 128) & -256, pz = (z + 128) & -256;
                if (ordered && camera != null) {
                    px = streamOrigin(x, camera.field_70165_t);
                    pz = streamOrigin(z, camera.field_70161_v);
                }
                page = new Page(region, px, (y & -256) + 128, pz, capacity);
                if (page.id == 0) return false;
                if (pages == null) {
                    pages = new ArrayList<>();
                    regions.put(region, pages);
                }
                pages.add(page);
                first = page.slots.reserve(quads);
            }
            if (staging == null) staging = Geometry.direct(Geometry.MAX_QUADS * Geometry.QUAD_BYTES);
            boolean directional = DIRECTIONS && NativeTerrain.nativeCopy && !ordered && NativeTerrain.cull
                    && Vulkan.active();
            // Directional meshes can always select another set of faces at
            // draw time. Arrange the most likely eye position as one range.
            int mask = ordered || !NativeTerrain.cull || camera == null ? 0 : Geometry.hiddenMask(
                    camera.field_70165_t - x, camera.field_70163_u - y + (directional ? camera.func_70047_e() : 0),
                    camera.field_70161_v - z, directional ? 0.125 : 8);
            long split = Geometry.rebase(source, staging, x - page.x, y - page.y, z - page.z,
                    NativeTerrain.nativeCopy, mask, directional ? target.directions(mask) : null);
            if (!Vulkan.direct()) {
                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, page.id);
                GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, (long) first * Geometry.QUAD_BYTES, staging);
            }
            if (Vulkan.active() && !Vulkan.upload(page.id, page.bytes, first * Geometry.QUAD_BYTES,
                    staging, staging.limit(), budget, ordered ? 0 : solid ? 2 : 1)) return false;
            target.store(page, first, quads, pos, split);
            stored = true;
            return true;
        } finally {
            if (!stored && page != null && first >= 0) page.release(first, quads);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
        }
    }

    static void clear() {
        for (List<Page> pages : regions.values())
            for (Page page : pages) page.delete();
        regions.clear();
        if (indexBuffer != 0) GL15.glDeleteBuffers(indexBuffer);
        indexBuffer = 0;
        allocated = 0;
    }
}
