package terrain.client;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.vertex.VertexBuffer;

/**
 * Mirror of the three opaque/cutout VBO tables for a single ViewFrustum.
 * Only the render thread changes allocations. A moving section clears its
 * entry before releasing its page. Slots are reused after a world scroll.
 */
final class LayerTable {
    private static final int WORDS = 16, CUTS = 6 * Geometry.PLANES;
    private final IntBuffer rows;
    private ShortBuffer cuts = Geometry.direct(512 * CUTS * Short.BYTES).asShortBuffer();
    private int used;
    static long gathered, checked;

    LayerTable(RenderChunk[] grid) {
        rows = Geometry.direct(grid.length * 3 * WORDS * Integer.BYTES).asIntBuffer();
        for (int layer = 0; layer < 3; ++layer) {
            for (int slot = 0; slot < grid.length; ++slot) {
                VertexBuffer vbo = grid[slot].func_178565_b(layer);
                if (vbo instanceof TerrainBuffer)
                    ((TerrainBuffer) vbo).connect(this, (layer * grid.length + slot) * WORDS);
            }
        }
    }

    void remove(int index) { rows.put(index, 0); }

    void store(int index, RegionCache.Page page, int first, int quads, int visible, int mask, int[] layout) {
        if (page == null || layout == null) {
            remove(index);
            return;
        }
        // Keep the common entry to 64 bytes. Reserve plane data only for
        // slots that actually contained geometry, at most once per slot.
        int plane = rows.get(index+14);
        if (layout.length == Geometry.PLANE_LAYOUT) {
            if (plane == 0) {
                if (used + CUTS > cuts.capacity()) {
                    int limit = rows.capacity() / WORDS * CUTS;
                    ShortBuffer larger = Geometry.direct(Math.min(limit, 2 * cuts.capacity()) * Short.BYTES)
                            .asShortBuffer();
                    cuts.clear();
                    larger.put(cuts).clear();
                    cuts = larger;
                }
                plane = used + 1;
                used += CUTS;
                rows.put(index+14, plane);
            }
            for (int i = 0; i < CUTS; ++i) cuts.put(plane-1+i, (short) layout[7+i]);
        }
        rows.position(index);
        rows.put(page.id).put(page.x).put(page.y).put(page.z).put(first).put(quads)
                .put(visible << 6 | mask).put(layout, 0, 7);
        rows.put(index+15, layout.length == Geometry.PLANE_LAYOUT ? 1 : 0);
    }

    boolean gather(ByteBuffer grid, ByteBuffer order, int count, IntBuffer out,
                   int layer, int expected, double x, double y, double z, double guard,
                   double cameraX, double cameraY, double cameraZ) {
        out.clear();
        int size = NativeBridge.gather(grid, order, count, rows, cuts, out, layer, expected,
                x, y, z, guard, cameraX, cameraY, cameraZ);
        if (size <= 0) return false;
        out.position(size);
        ++gathered;
        return true;
    }
}
