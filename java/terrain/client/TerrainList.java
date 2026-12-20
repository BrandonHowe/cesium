package terrain.client;

import java.nio.IntBuffer;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.VboRenderList;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.vertex.VertexBuffer;
import net.minecraft.util.EnumWorldBlockLayer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL40;
import org.lwjgl.opengl.GL43;
import terrain.vulkan.Shadow;
import terrain.vulkan.Vulkan;

/** Consume exactly the visible sections selected by RenderGlobal, one material layer at a time. */
public final class TerrainList extends VboRenderList {
    private final ArrayList<RegionCache.Page> batches = new ArrayList<>();
    private final ArrayList<TerrainBuffer> ordered = new ArrayList<>();
    private final ArrayList<RenderChunk> reference = new ArrayList<>();
    private final ArrayList<RenderChunk> fallback = new ArrayList<>();
    private double cameraX, cameraY, cameraZ;
    private static final boolean EYE = !Boolean.getBoolean("nativeterrain.coarseEye");
    private final FloatBuffer view = Geometry.direct(16 * Float.BYTES).asFloatBuffer();
    private final FloatBuffer lens = Geometry.direct(16 * Float.BYTES).asFloatBuffer();
    private final double[] eye = new double[3];
    private static final boolean BULK = !Boolean.getBoolean("nativeterrain.noBulk");
    private List<?> staged;
    private NativeWalk traversal;
    private IntBuffer referenceRanges;
    private boolean compareRanges;
    static long accepted;

    boolean accept(List<?> sections, NativeWalk order) {
        if (!BULK || !Vulkan.active() || !field_178007_b || !field_178009_a.isEmpty()
                || !NativeTerrain.enabled || !NativeTerrain.available || staged != null) return false;
        staged = sections;
        traversal = order;
        ++accepted;
        return true;
    }
    private final IntBuffer commands = Geometry.direct(Geometry.MAX_BATCH * 20).asIntBuffer();
    // Native side validates and splits at the device's indirect draw limit.
    private final IntBuffer layerData = Geometry.direct(128 * 1024).asIntBuffer();
    private final IntBuffer starts = Geometry.direct(Geometry.MAX_BATCH * 4).asIntBuffer();
    private final IntBuffer lengths = Geometry.direct(Geometry.MAX_BATCH * 4).asIntBuffer();

    public TerrainList() {
        NativeTerrain.listInstalled = true;
    }

    @Override public void func_178004_a(double x, double y, double z) { // initialize
        staged = null;
        traversal = null;
        super.func_178004_a(x, y, z);
        cameraX = x;
        cameraY = y;
        cameraZ = z;
    }

    @Override public void func_178001_a(EnumWorldBlockLayer layer) { // renderChunkLayer
        if (layer == EnumWorldBlockLayer.SOLID) Vulkan.stage(1);
        if (layer == EnumWorldBlockLayer.TRANSLUCENT) Vulkan.stage(5);
        long before = System.nanoTime();
        // Keep the audit image independent of our page layout, reordering and
        // face culling. Replay Forge's original section list in GL and render
        // the optimized list on Vulkan. The production path never replays.
        if (Vulkan.audit() && field_178007_b && NativeTerrain.enabled && NativeTerrain.available) {
            List<RenderChunk> original = field_178009_a;
            if (staged == null) reference.addAll(original);
            else for (int i = 0; i < staged.size(); ++i) {
                RenderChunk section = ((SectionEntry) staged.get(i)).nt$section();
                if (!section.func_178571_g().func_178491_b(layer)) reference.add(section);
            }
            field_178009_a = reference;
            try {
                Vulkan.reference(true);
                super.func_178001_a(layer);
            } finally {
                Vulkan.reference(false);
                field_178009_a = original;
                reference.clear();
            }
            try {
                Vulkan.optimized(true);
                render(layer);
            } finally {
                Vulkan.optimized(false);
            }
        } else render(layer);
        NativeTerrain.submitNanos += System.nanoTime() - before;
        Vulkan.stage(layer == EnumWorldBlockLayer.TRANSLUCENT ? 6 : 2 + layer.ordinal());
    }

    private void render(EnumWorldBlockLayer layer) {
        boolean active = field_178007_b && NativeTerrain.enabled && NativeTerrain.available;
        if (active && layer == EnumWorldBlockLayer.TRANSLUCENT && NativeTerrain.ordered
                && drawOrdered(layer)) return;
        if (!active || layer == EnumWorldBlockLayer.TRANSLUCENT) {
            NativeTerrain.vanilla += field_178009_a.size();
            super.func_178001_a(layer);
            return;
        }

        List<RenderChunk> visible = field_178009_a;
        int count = staged == null ? visible.size() : staged.size();
        boolean firstPerson = Minecraft.func_71410_x().field_71474_y.field_74320_O == 0;
        boolean cull = NativeTerrain.cull && count > 0
                && Shadow.glIsEnabled(GL11.GL_CULL_FACE)
                && Shadow.glGetInteger(GL11.GL_CULL_FACE_MODE) == GL11.GL_BACK
                && Shadow.glGetInteger(GL11.GL_FRONT_FACE) == GL11.GL_CCW;
        double x = cameraX, y = cameraY, z = cameraZ, guard = 8;
        if (cull && EYE && Vulkan.active()) {
            Shadow.glGetFloat(GL11.GL_MODELVIEW_MATRIX, view);
            Shadow.glGetFloat(GL11.GL_PROJECTION_MATRIX, lens);
            cull = Geometry.eye(view, lens, eye);
            if (cull) {
                x += eye[0];
                y += eye[1];
                z += eye[2];
                // Allow more than the section scale bias and region float error.
                guard = 0.125;
            }
        } else cull &= firstPerson;
        try {
            if (cull && staged != null && Vulkan.layers() && Visibility.current(traversal)) {
                if (NativeWalk.VERIFY && referenceRanges == null)
                    referenceRanges = Geometry.direct(layerData.capacity() * Integer.BYTES).asIntBuffer();
                IntBuffer target = NativeWalk.VERIFY ? referenceRanges : layerData;
                if (traversal.gather(target, layer.ordinal(), count, x, y, z, guard, cameraX, cameraY, cameraZ)) {
                    if (!NativeWalk.VERIFY) {
                        NativeTerrain.meshQuads += layerData.get(layerData.capacity()-3);
                        NativeTerrain.skippedQuads += layerData.get(layerData.capacity()-2);
                        NativeTerrain.groups += layerData.get(layerData.capacity()-1);
                        NativeTerrain.batched += count;
                        sendLayer();
                        return;
                    }
                    compareRanges = true;
                }
            }
            for (int i = 0; i < count; i++) {
                RenderChunk section = staged == null ? visible.get(i) : ((SectionEntry) staged.get(i)).nt$section();
                VertexBuffer vbo = section.func_178565_b(layer.ordinal());
                if (!(vbo instanceof TerrainBuffer)
                        || !((TerrainBuffer) vbo).queue(batches, cull, x, y, z, guard))
                    fallback.add(section);
            }
            if (!batches.isEmpty()) drawBatches();
            NativeTerrain.batched += count - fallback.size();
            NativeTerrain.vanilla += fallback.size();
            NativeTerrain.groups += batches.size();
            if (!fallback.isEmpty() || batches.isEmpty()) {
                field_178009_a = fallback;
                super.func_178001_a(layer);
            }
        } finally {
            field_178009_a = visible;
            staged = null;
            traversal = null;
            compareRanges = false;
            visible.clear();
            fallback.clear();
            for (int i = 0; i < batches.size(); i++) batches.get(i).count = 0;
            batches.clear();
        }
    }

    // Water and glass must stay in the game's exact back-to-front order. Check
    // every range before drawing anything, then merge only adjacent page runs.
    private boolean drawOrdered(EnumWorldBlockLayer layer) {
        List<RenderChunk> visible = field_178009_a;
        if (visible.size() < 2) return false;
        boolean drawing = false;
        try {
            for (int i = 0; i < visible.size(); i++) {
                VertexBuffer buffer = visible.get(i).func_178565_b(layer.ordinal());
                if (!(buffer instanceof TerrainBuffer)) return false;
                TerrainBuffer terrain = (TerrainBuffer) buffer;
                if (terrain.currentPage() == null) return false;
                ordered.add(terrain);
            }
            drawing = true;
            boolean layers = Vulkan.layers();
            if (layers) layerData.clear();
            int i = 0;
            while (i < ordered.size()) {
                RegionCache.Page page = ordered.get(i).currentPage();
                starts.clear();
                lengths.clear();
                int count = 0;
                do {
                    TerrainBuffer buffer = ordered.get(i++);
                    if (Vulkan.active()) {
                        page.ranges[2 * count] = buffer.first;
                        page.ranges[2 * count + 1] = buffer.quads;
                        count++;
                    }
                    if (!Vulkan.active()) {
                        starts.put(buffer.first * 4);
                        lengths.put(buffer.quads * 4);
                    }
                    NativeTerrain.meshQuads += buffer.quads;
                } while (i < ordered.size() && count < Geometry.MAX_BATCH && starts.hasRemaining()
                        && ordered.get(i).currentPage() == page);
                if (layers) {
                    queuePage(page, count);
                    NativeTerrain.groups++;
                    continue;
                }
                GlStateManager.func_179094_E();
                try {
                    bind(page);
                    if (Vulkan.active()) Vulkan.draw(page.id, page.ranges, count);
                    if (!Vulkan.active()) drawQuads();
                } finally {
                    GlStateManager.func_179121_F();
                }
                NativeTerrain.groups++;
            }
            if (layers) Vulkan.layer(layerData);
            NativeTerrain.batched += visible.size();
            visible.clear();
            return true;
        } finally {
            if (drawing) {
                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
                GlStateManager.func_179117_G();
                Shadow.drew();
            }
            ordered.clear();
        }
    }

    private void bind(RegionCache.Page page) {
        GlStateManager.func_179109_b((float) (page.x - cameraX),
                (float) (page.y - cameraY), (float) (page.z - cameraZ));
        if (!Vulkan.direct()) {
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, page.id);
            setPointers();
        }
    }

    private void drawQuads() {
        starts.flip();
        lengths.flip();
        GL14.glMultiDrawArrays(GL11.GL_QUADS, starts, lengths);
        Shadow.drew(); // The color array leaves the current color undefined.
    }

    private void queuePage(RegionCache.Page page, int count) {
        if (layerData.remaining() < 5 + 2 * count) Vulkan.layer(layerData);
        layerData.put(page.id).put(count)
                .put(Float.floatToRawIntBits((float) (page.x - cameraX)))
                .put(Float.floatToRawIntBits((float) (page.y - cameraY)))
                .put(Float.floatToRawIntBits((float) (page.z - cameraZ)))
                .put(page.ranges, 0, 2 * count);
    }

    private void sendLayer() {
        if (compareRanges) {
            if (referenceRanges.position() != layerData.position())
                throw new AssertionError("Native draw list length differs from Java");
            for (int i = 0; i < layerData.position(); ++i)
                if (layerData.get(i) != referenceRanges.get(i))
                    throw new AssertionError("Native draw list differs from Java at " + i);
            ++LayerTable.checked;
        }
        Vulkan.layer(layerData);
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
        GlStateManager.func_179117_G();
    }

    private void drawBatches() {
        if (Vulkan.layers()) {
            layerData.clear();
            for (int i = 0; i < batches.size(); ++i) {
                RegionCache.Page page = batches.get(i);
                queuePage(page, page.count);
            }
            sendLayer();
            return;
        }
        boolean elements = !Vulkan.direct() && !NativeTerrain.quads;
        boolean indirect = elements && NativeTerrain.indirect
                && GL11.glGetInteger(GL40.GL_DRAW_INDIRECT_BUFFER_BINDING) == 0;
        int saved = 0;
        if (elements) {
            saved = GL11.glGetInteger(GL15.GL_ELEMENT_ARRAY_BUFFER_BINDING);
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, RegionCache.indexBuffer);
        }
        try {
            for (int i = 0; i < batches.size(); i++) {
                RegionCache.Page page = batches.get(i);
                GlStateManager.func_179094_E(); // pushMatrix
                try {
                    bind(page);
                    if (Vulkan.active()) {
                        Vulkan.draw(page.id, page.ranges, page.count);
                        continue;
                    }
                    if (NativeTerrain.quads) {
                        starts.clear();
                        lengths.clear();
                        for (int j = 0; j < page.count * 2; j += 2) {
                            starts.put(page.ranges[j] * 4);
                            lengths.put(page.ranges[j + 1] * 4);
                        }
                        drawQuads();
                    } else if (indirect) {
                        commands.clear();
                        for (int j = 0; j < page.count * 2; j += 2)
                            commands.put(page.ranges[j + 1] * 6).put(1).put(0).put(page.ranges[j] * 4).put(0);
                        commands.flip();
                        GL43.glMultiDrawElementsIndirect(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_SHORT,
                                commands, page.count, 0);
                    } else if (NativeTerrain.multiDraw) {
                        NativeBridge.draw(page.ranges, page.count, page.bytes / Geometry.QUAD_BYTES);
                    } else {
                        for (int j = 0; j < page.count * 2; j += 2) {
                            GL11.glDrawElements(GL11.GL_TRIANGLES, page.ranges[j + 1] * 6,
                                    GL11.GL_UNSIGNED_SHORT, (long) page.ranges[j] * Geometry.INDEX_BYTES);
                        }
                    }
                } finally {
                    GlStateManager.func_179121_F(); // popMatrix
                }
            }
        } finally {
            if (elements) GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, saved);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GlStateManager.func_179117_G(); // resetColor, same postcondition as VboRenderList
            Shadow.drew();
        }
    }

    private static void setPointers() {
        GL11.glVertexPointer(3, GL11.GL_FLOAT, Geometry.STRIDE, 0L);
        GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, Geometry.STRIDE, 12L);
        GL11.glTexCoordPointer(2, GL11.GL_FLOAT, Geometry.STRIDE, 16L);
        OpenGlHelper.func_77472_b(OpenGlHelper.field_77476_b); // lightmap
        GL11.glTexCoordPointer(2, GL11.GL_SHORT, Geometry.STRIDE, 24L);
        OpenGlHelper.func_77472_b(OpenGlHelper.field_77478_a); // default texture unit
    }
}
