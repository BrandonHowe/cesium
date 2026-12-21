package terrain.client;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.renderer.vertex.VertexBuffer;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumWorldBlockLayer;
import org.lwjgl.opengl.GL11;
import terrain.vulkan.Vulkan;

/** Retain the original VBO as an immediate fallback, even when a region is full. */
public final class TerrainBuffer extends VertexBuffer {
    private static int nextFallback;
    private final RenderChunk owner;
    private final VertexFormat format;
    private RegionCache.Page page;
    private BlockPos position;
    int first, quads;
    private int visible, required;
    private int[] directions;
    private LayerTable table;
    private int slot;
    private int fallbackId;

    private static int nextFallbackId() {
        int id = ++nextFallback;
        return id == 0 ? ++nextFallback : id;
    }

    int fallbackId() { return fallbackId; }

    void connect(LayerTable table, int slot) {
        this.table = table;
        this.slot = slot;
        table.store(slot, currentPage(), first, quads, visible, initialMask, directions);
    }

    private static final boolean PLANES = !Boolean.getBoolean("nativeterrain.coarseFaces");
    private int initialMask;

    int[] directions(int mask) {
        initialMask = mask;
        if (directions == null) directions = new int[PLANES ? Geometry.PLANE_LAYOUT : 7];
        return directions;
    }

    public TerrainBuffer(VertexFormat format, RenderChunk owner) {
        super(format);
        this.format = format;
        this.owner = owner;
        NativeTerrain.buffersInstalled = true;
    }

    @Override public void func_181722_a(ByteBuffer data) { // bufferData
        release();
        super.func_181722_a(data);
        boolean ordered = owner.func_178565_b(EnumWorldBlockLayer.TRANSLUCENT.ordinal()) == this;
        boolean blockFormat = format == DefaultVertexFormats.field_176600_a
                && format.func_177338_f() == Geometry.STRIDE && format.func_177345_h() == 4
                && format.func_181720_d(0) == 0 && format.func_181720_d(1) == 12
                && format.func_181720_d(2) == 16 && format.func_181720_d(3) == 24;
        if (!blockFormat) return;
        boolean stored = false;
        if (NativeTerrain.available && Geometry.supported(data) && (!ordered || NativeTerrain.ordered)) {
            stored = RegionCache.upload(this, owner.func_178568_j(), data, ordered,
                    owner.func_178565_b(EnumWorldBlockLayer.SOLID.ordinal()) == this);
        }
        if (!stored && Vulkan.active() && data.isDirect() && data.order() == ByteOrder.nativeOrder()
                && data.position() == 0 && data.limit() > 0 && (data.limit() % Geometry.QUAD_BYTES) == 0) {
            int id = nextFallbackId();
            if (Vulkan.uploadFallbackBuffer(id, data, data.limit())) fallbackId = id;
        }
    }

    @Override public void func_177358_a(int mode) { // drawArrays
        if (fallbackId != 0 && mode == GL11.GL_QUADS && Vulkan.active()
                && Vulkan.drawFallbackBuffer(fallbackId)) return;
        super.func_177358_a(mode);
    }

    void store(RegionCache.Page page, int first, int quads, BlockPos position, long split) {
        this.page = page;
        this.first = first;
        this.quads = quads;
        this.position = position;
        this.visible = (int) split;
        this.required = (int) (split >>> 32);
        if (table != null) table.store(slot, currentPage(), first, quads, visible, initialMask, directions);
    }

    RegionCache.Page currentPage() {
        return page != null && page.id != 0 && position.equals(owner.func_178568_j()) ? page : null;
    }

    boolean queue(List<RegionCache.Page> batches, boolean cull, double x, double y, double z, double guard) {
        if (currentPage() == null || page.count >= Geometry.MAX_BATCH) return false;
        int draw = quads;
        if (cull && (required != 0 || directions != null)) {
            x -= position.func_177958_n();
            y -= position.func_177956_o();
            z -= position.func_177952_p();
            int mask = Geometry.hiddenMask(x, y, z, guard);
            boolean trim = PLANES && guard < 1 && Integer.bitCount(mask) != 3;
            if (directions != null && (trim || mask != initialMask)) {
                if (!trim && mask == 0) draw = quads;
                else {
                    if (page.count + (trim ? 7 : 4) > Geometry.MAX_BATCH) return false;
                    int offset = page.count * 2;
                    int end = trim ? Geometry.selectPlanes(directions, first, x, y, z, guard, page.ranges, offset)
                            : Geometry.select(directions, first, mask, page.ranges, offset);
                    NativeTerrain.meshQuads += quads;
                    NativeTerrain.skippedQuads += quads;
                    for (int i = offset + 1; i < end; i += 2) NativeTerrain.skippedQuads -= page.ranges[i];
                    if (end != offset && page.count == 0) batches.add(page);
                    page.count = end / 2;
                    return true;
                }
            } else if ((mask & required) == required) draw = visible;
        }
        NativeTerrain.meshQuads += quads;
        NativeTerrain.skippedQuads += quads - draw;
        if (draw == 0) return true;
        if (page.count == 0) batches.add(page);
        int i = 2 * page.count++;
        page.ranges[i] = first;
        page.ranges[i + 1] = draw;
        return true;
    }

    private void release() {
        if (table != null) table.remove(slot);
        if (page != null) page.release(first, quads);
        if (fallbackId != 0) {
            if (Vulkan.active()) Vulkan.discardFallbackBuffer(fallbackId);
            fallbackId = 0;
        }
        page = null;
        position = null;
        directions = null;
    }

    @Override public void func_177362_c() { // deleteGlBuffers
        release();
        super.func_177362_c();
    }

    public static void onMove(RenderChunk owner) {
        if (owner.func_178568_j() == null) return;
        SectionSearch.moved();
        Visibility.chunksChanged();
        for (int i = 0; i < 4; i++) {
            VertexBuffer buffer = owner.func_178565_b(i);
            if (buffer instanceof TerrainBuffer) ((TerrainBuffer) buffer).release();
        }
    }
}
