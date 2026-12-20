package terrain.vulkan;

import java.nio.FloatBuffer;
import java.util.IdentityHashMap;
import javax.vecmath.Matrix4f;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms.TransformType;
import net.minecraftforge.client.model.IPerspectiveAwareModel;
import org.apache.commons.lang3.tuple.Pair;
import org.lwjgl.BufferUtils;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.IBakedModel;
import net.minecraft.client.resources.model.SimpleBakedModel;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumFacing;
import org.lwjgl.opengl.GL11;

/**
 * Retain the final interleaved geometry of static item models. Texture binds,
 * lighting, handedness, glint, enchantment animation, and transforms stay in
 * the game. A different tint or a custom model takes the original path.
 */
final class ItemMeshes {
    private static final boolean DISABLED = Boolean.getBoolean("nativeterrain.noItems");
    private static final boolean TRACE = Boolean.getBoolean("nativeterrain.traceItems");
    private static final int MAX_MODELS = 256, MAX_VERTICES = 262144;
    private static final IdentityHashMap<IBakedModel, Entry> cache = new IdentityHashMap<>();
    private static final Entry SKIP = new Entry();
    private static final boolean VIEWS = !Boolean.getBoolean("nativeterrain.noItemViews");
    private static final IdentityHashMap<IBakedModel, View[]> views = new IdentityHashMap<>();
    private static final String FORGE_ITEM = "net.minecraftforge.client.model.ItemLayerModel$BakedItemModel";
    private static int viewsChecked;
    private static Slot current;
    private static int vertices, names, hits, misses;

    // Forge's built-in flat items are backed by an immutable transform map.
    // The selected model can be different for GUI and third-person views.
    // Other implementations may choose a model dynamically on each call.
    private static final class View {
        final IBakedModel model;
        final FloatBuffer matrix;

        View(IBakedModel source, TransformType type) {
            Pair<? extends IBakedModel, Matrix4f> result = ((IPerspectiveAwareModel) source).handlePerspective(type);
            model = result.getLeft();
            Matrix4f transform = result.getRight();
            matrix = transform == null ? null : BufferUtils.createFloatBuffer(16);
            if (matrix != null) {
                float[] column = new float[4];
                for (int i = 0; i < 4; ++i) {
                    transform.getColumn(i, column);
                    matrix.put(column);
                }
                matrix.flip();
            }
        }

        void verify(IBakedModel source, TransformType type) {
            Pair<? extends IBakedModel, Matrix4f> next = ((IPerspectiveAwareModel) source).handlePerspective(type);
            Matrix4f expected = next.getRight();
            if (next.getLeft() != model || (expected == null) != (matrix == null))
                throw new AssertionError("Item view changed");
            if (matrix != null) {
                for (int i = 0; i < 16; i++)
                    if (Float.floatToRawIntBits(matrix.get(i)) != Float.floatToRawIntBits(expected.getElement(i % 4, i / 4)))
                        throw new AssertionError("Item transform changed");
            }
            ++viewsChecked;
        }
    }

    static IBakedModel view(IBakedModel model, TransformType type) {
        if (DISABLED || !VIEWS || model == null || type == null || !FORGE_ITEM.equals(model.getClass().getName()))
            return null;
        View[] byType = views.get(model);
        if (byType == null) {
            if (views.size() >= MAX_MODELS) return null;
            views.put(model, byType = new View[TransformType.values().length]);
        }
        View result = byType[type.ordinal()];
        if (result == null) byType[type.ordinal()] = result = new View(model, type);
        else if (Vulkan.audit()) result.verify(model, type);
        if (result.matrix != null) {
            Matrices.glMultMatrix(result.matrix);
            Vulkan.matrixChanged();
        }
        return result.model;
    }

    private static final class Slot {
        int id, color;
        boolean anaglyph;
    }

    private static final class Entry {
        final Slot solid = new Slot(), glint = new Slot();
        int tint = -1;
        int[] sprites = Sprites.NONE;

        boolean inspect(List<BakedQuad> quads) {
            for (BakedQuad q : quads) {
                if (!q.func_178212_b()) continue;
                int index = q.func_178211_c();
                if (tint != -1 && tint != index) return false;
                tint = index;
            }
            return true;
        }
    }

    private static Entry inspect(IBakedModel model) {
        Class<?> type = model.getClass();
        if (type != SimpleBakedModel.class
                && !FORGE_ITEM.equals(type.getName())
                && !type.getName().equals("net.minecraftforge.client.model.ItemLayerModel$BakedModel")) return SKIP;
        Entry entry = new Entry();
        if (!entry.inspect(model.func_177550_a())) return SKIP;
        for (EnumFacing face : EnumFacing.values())
            if (!entry.inspect(model.func_177551_a(face))) return SKIP;
        entry.sprites = Sprites.add(entry.sprites, model.func_177550_a());
        for (EnumFacing face : EnumFacing.values())
            entry.sprites = Sprites.add(entry.sprites, model.func_177551_a(face));
        return entry;
    }

    static boolean begin(IBakedModel model, int color, ItemStack stack) {
        current = null;
        if (DISABLED || model == null) return false;
        Entry entry = cache.get(model);
        if (entry == null) {
            if (cache.size() >= MAX_MODELS) return false;
            entry = inspect(model);
            if (TRACE) System.out.println("[TerrainVK] item model=" + model.getClass().getName()
                    + " eligible=" + (entry != SKIP) + " tint=" + entry.tint);
            cache.put(model, entry);
        }
        if (entry == SKIP) return false;
        boolean colored = stack != null && color == -1;
        Slot slot = colored ? entry.solid : entry.glint;
        boolean anaglyph = false;
        if (colored && entry.tint >= 0) {
            color = stack.func_77973_b().func_82790_a(stack, entry.tint);
            anaglyph = Minecraft.func_71410_x().field_71474_y.field_74337_g;
        }
        if (slot.id != 0 && (slot.color != color || slot.anaglyph != anaglyph)) return false;
        if (slot.id == 0) {
            if (vertices >= MAX_VERTICES) return false;
            slot.color = color;
            slot.anaglyph = anaglyph;
            current = slot;
            return false;
        }
        hits++;
        // Audit executes the original Java and GL path for independent pixels.
        if (Vulkan.audit()) {
            current = slot;
            return false;
        }
        Vulkan.playMesh(slot.id);
        Sprites.rendered(entry.sprites);
        GlStateManager.func_179117_G();
        return true;
    }

    static boolean draw(int mode, int first, int count) {
        if (current == null) return false;
        Slot slot = current;
        current = null;
        if (mode != GL11.GL_QUADS || first != 0 || count <= 0
                || count % 4 != 0 || (slot.id == 0 && count > MAX_VERTICES - vertices)) return false;
        if (slot.id == 0) {
            misses++;
            vertices += count;
            // OpenGL list names occupy the positive range in the renderer.
            slot.id = -(++names);
            Vulkan.recordItem(slot.id, mode, count);
        }
        Vulkan.playMesh(slot.id);
        return true;
    }

    static boolean recording() { return current != null; }
    static void finish() { current = null; }

    static void clear() {
        if (TRACE && (misses != 0 || hits != 0))
            System.out.println("[TerrainVK] item meshes=" + misses + " reused=" + hits + " vertices=" + vertices);
        if (names > 0) Vulkan.deleteItems(names);
        if (viewsChecked > 0) System.out.println("[Native Terrain] verified item transforms=" + viewsChecked);
        views.clear();
        viewsChecked = 0;
        cache.clear();
        vertices = names = hits = misses = 0;
        current = null;
    }

    private ItemMeshes() {}
}
