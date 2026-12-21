package terrain.vulkan;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.IdentityHashMap;
import javax.vecmath.Matrix4f;
import net.minecraft.block.Block;
import net.minecraft.client.model.ModelBiped;
import net.minecraft.client.model.ModelRenderer;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms.TransformType;
import net.minecraft.client.renderer.block.model.ItemTransformVec3f;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.client.renderer.entity.layers.LayerCustomHead;
import net.minecraft.client.renderer.entity.layers.LayerHeldItem;
import net.minecraft.client.renderer.texture.ITextureObject;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.resources.model.WeightedBakedModel;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.monster.EntityZombie;
import net.minecraft.entity.passive.EntityVillager;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemBlock;
import net.minecraft.util.EnumWorldBlockLayer;
import net.minecraft.util.ResourceLocation;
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
public final class ItemMeshes {
    private static final boolean DISABLED = Boolean.getBoolean("nativeterrain.noItems");
    private static final boolean HELD_FAST = !Boolean.getBoolean("nativeterrain.noHeldItemFast");
    private static final boolean HEAD_FAST = !Boolean.getBoolean("nativeterrain.noCustomHeadFast");
    private static final boolean TRACE = Boolean.getBoolean("nativeterrain.traceItems");
    private static final int MAX_MODELS = 1024, MAX_VERTICES = 262144;
    private static final IdentityHashMap<IBakedModel, Entry> cache = new IdentityHashMap<>();
    private static final Entry SKIP = new Entry();
    private static final boolean VIEWS = !Boolean.getBoolean("nativeterrain.noItemViews");
    private static final IdentityHashMap<IBakedModel, View[]> views = new IdentityHashMap<>();
    private static final String FORGE_ITEM = "net.minecraftforge.client.model.ItemLayerModel$BakedItemModel";
    private static final String FORGE_BAKED = "net.minecraftforge.client.model.ItemLayerModel$BakedModel";
    private static final String FORGE_FLEX_WRAPPER = "net.minecraftforge.client.model.IFlexibleBakedModel$Wrapper";
    private static final String FORGE_MAP_WRAPPER = "net.minecraftforge.client.model.IPerspectiveAwareModel$MapWrapper";
    private static final String FORGE_SMART_WRAPPER = "net.minecraftforge.client.model.ISmartBlockModel$Wrapper";
    private static final String FORGE_VANILLA_WRAPPER = "net.minecraftforge.client.model.ModelLoader$VanillaModelWrapper$1";
    private static final String FORGE_PERSP_INNER = "net.minecraftforge.client.model.ISmartBlockModel$PerspectiveWrapper$1";
    private static final String FORGE_WEIGHTED = "net.minecraftforge.client.model.ModelLoader$FlexibleWeightedBakedModel";
    private static final ResourceLocation GLINT_TEX = new ResourceLocation("textures/misc/enchanted_item_glint.png");
    private static final MethodHandle HELD_LAYER_RENDERER;
    private static final MethodHandle HEAD_LAYER_RENDERER;
    private static final MethodHandle FLEX_WRAPPER_PARENT;
    private static final MethodHandle MAP_WRAPPER_PARENT;
    private static final MethodHandle SMART_WRAPPER_PARENT;
    private static final MethodHandle WEIGHTED_BASE_MODEL;
    private static final ItemTransformVec3f DEFAULT_TRANSFORM;
    private static final Field TRANSFORM_SCALE;
    private static final Field VEC3F_X, VEC3F_Y, VEC3F_Z;
    private static final ClassValue<Boolean> STOCK_ITEM_MODEL = new ClassValue<Boolean>() {
        @Override protected Boolean computeValue(Class<?> type) {
            return EntityLight.inherits(type, Item.class, "getModel");
        }
    };

    private static MethodHandle getterHandle(String className, String fieldName) {
        try {
            Class<?> cls = Class.forName(className, false, ItemMeshes.class.getClassLoader());
            Field f = cls.getDeclaredField(fieldName);
            f.setAccessible(true);
            return MethodHandles.lookup().unreflectGetter(f)
                    .asType(MethodType.methodType(IBakedModel.class, Object.class));
        } catch (ReflectiveOperationException | LinkageError | SecurityException ignored) {
            return null;
        }
    }

    static {
        MethodHandle h = null;
        try {
            Field f = LayerHeldItem.class.getDeclaredField("field_177206_a");
            f.setAccessible(true);
            h = MethodHandles.lookup().unreflectGetter(f)
                    .asType(MethodType.methodType(RendererLivingEntity.class, LayerHeldItem.class));
        } catch (ReflectiveOperationException | SecurityException ignored) {
            h = null;
        }
        HELD_LAYER_RENDERER = h;

        MethodHandle head = null;
        try {
            Field f = LayerCustomHead.class.getDeclaredField("field_177209_a");
            f.setAccessible(true);
            head = MethodHandles.lookup().unreflectGetter(f)
                    .asType(MethodType.methodType(ModelRenderer.class, LayerCustomHead.class));
        } catch (ReflectiveOperationException | SecurityException ignored) {
            head = null;
        }
        HEAD_LAYER_RENDERER = head;

        FLEX_WRAPPER_PARENT = getterHandle(FORGE_FLEX_WRAPPER, "parent");
        MAP_WRAPPER_PARENT = getterHandle(FORGE_MAP_WRAPPER, "parent");
        SMART_WRAPPER_PARENT = getterHandle(FORGE_SMART_WRAPPER, "parent");
        MethodHandle wBase = null;
        try {
            Field f = WeightedBakedModel.class.getDeclaredField("field_177566_c");
            f.setAccessible(true);
            wBase = MethodHandles.lookup().unreflectGetter(f)
                    .asType(MethodType.methodType(IBakedModel.class, Object.class));
        } catch (ReflectiveOperationException | LinkageError | SecurityException ignored) {
            wBase = null;
        }
        WEIGHTED_BASE_MODEL = wBase;

        ItemTransformVec3f dt = null;
        Field ts = null, vx = null, vy = null, vz = null;
        try {
            dt = ItemTransformVec3f.field_178366_a;
            ts = ItemTransformVec3f.class.getDeclaredField("field_178363_d");
            ts.setAccessible(true);
            Class<?> vec = ts.getType();
            vx = vec.getField("x");
            vy = vec.getField("y");
            vz = vec.getField("z");
        } catch (ReflectiveOperationException | NoClassDefFoundError | ExceptionInInitializerError | SecurityException ignored) {
            dt = null;
            ts = vx = vy = vz = null;
        }
        DEFAULT_TRANSFORM = dt;
        TRANSFORM_SCALE = ts;
        VEC3F_X = vx;
        VEC3F_Y = vy;
        VEC3F_Z = vz;
    }

    private static final HeldEntry[] heldTable = new HeldEntry[1024];
    private static int heldCount;
    private static final HeldEntry[] headTable = new HeldEntry[1024];
    private static int headCount;
    private static TextureManager lastTexMgr;
    private static ITextureObject cachedBlocksTex;
    private static long heldHits, heldAudited;
    private static long headHits, headAudited;

    private static int viewsChecked;
    private static Slot current;
    private static int vertices, names, hits, misses;

    static final class HeldEntry {
        final Item item;
        final int meta;
        final IBakedModel rawModel;
        final View view;
        final ItemCameraTransforms cameraTransforms;
        final Entry entry;
        final boolean gui3d;
        final boolean blockRenderType2;
        final boolean translucentBlock;

        HeldEntry(Item item, int meta, IBakedModel rawModel, View view, ItemCameraTransforms cameraTransforms,
                  Entry entry, boolean gui3d, boolean blockRenderType2, boolean translucentBlock) {
            this.item = item;
            this.meta = meta;
            this.rawModel = rawModel;
            this.view = view;
            this.cameraTransforms = cameraTransforms;
            this.entry = entry;
            this.gui3d = gui3d;
            this.blockRenderType2 = blockRenderType2;
            this.translucentBlock = translucentBlock;
        }
    }

    /**
     * Unwrap known immutable Forge/vanilla delegation wrappers to the underlying
     * static leaf model (SimpleBakedModel, ItemLayerModel$BakedItemModel, or
     * ItemLayerModel$BakedModel). Returns null for custom or dynamic models.
     */
    static IBakedModel unwrapStatic(IBakedModel model) {
        IBakedModel cur = model;
        for (int depth = 0; depth < 8 && cur != null; ++depth) {
            Class<?> type = cur.getClass();
            if (type == SimpleBakedModel.class) return cur;
            String name = type.getName();
            if (FORGE_ITEM.equals(name) || FORGE_BAKED.equals(name)) return cur;
            try {
                if (FORGE_FLEX_WRAPPER.equals(name)) {
                    if (FLEX_WRAPPER_PARENT == null) return null;
                    cur = (IBakedModel) FLEX_WRAPPER_PARENT.invokeExact((Object) cur);
                } else if (FORGE_MAP_WRAPPER.equals(name)) {
                    if (MAP_WRAPPER_PARENT == null) return null;
                    cur = (IBakedModel) MAP_WRAPPER_PARENT.invokeExact((Object) cur);
                } else if (FORGE_VANILLA_WRAPPER.equals(name) || FORGE_PERSP_INNER.equals(name)) {
                    if (SMART_WRAPPER_PARENT == null) return null;
                    cur = (IBakedModel) SMART_WRAPPER_PARENT.invokeExact((Object) cur);
                } else if (type == WeightedBakedModel.class || FORGE_WEIGHTED.equals(name)) {
                    if (WEIGHTED_BASE_MODEL == null) return null;
                    cur = (IBakedModel) WEIGHTED_BASE_MODEL.invokeExact((Object) cur);
                } else {
                    return null;
                }
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    static boolean isStaticPerspectiveModel(IBakedModel model) {
        if (model == null) return false;
        String name = model.getClass().getName();
        if (FORGE_ITEM.equals(name)) return true;
        if (FORGE_MAP_WRAPPER.equals(name)) return unwrapStatic(model) != null;
        if (FORGE_VANILLA_WRAPPER.equals(name)) {
            if (SMART_WRAPPER_PARENT == null) return false;
            try {
                IBakedModel parent = (IBakedModel) SMART_WRAPPER_PARENT.invokeExact((Object) model);
                return parent != null && FORGE_MAP_WRAPPER.equals(parent.getClass().getName())
                        && unwrapStatic(parent) != null;
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }

    static boolean isNegativeDeterminant(Matrix4f m) {
        if (m == null) return false;
        float det = m.m00 * (m.m11 * m.m22 - m.m12 * m.m21)
                - m.m01 * (m.m10 * m.m22 - m.m12 * m.m20)
                + m.m02 * (m.m10 * m.m21 - m.m11 * m.m20);
        return det < 0.0F;
    }

    // Forge's built-in flat items and vanilla block wrappers are backed by an
    // immutable transform map. The selected model can be different for GUI and
    // third-person views. Other implementations may choose dynamically.
    private static final class View {
        final IBakedModel model;
        final IBakedModel canonical;
        final FloatBuffer matrix;
        final boolean negativeScale;

        View(IBakedModel source, TransformType type) {
            Pair<? extends IBakedModel, Matrix4f> result = ((IPerspectiveAwareModel) source).handlePerspective(type);
            model = result.getLeft();
            canonical = unwrapStatic(model);
            Matrix4f transform = result.getRight();
            negativeScale = isNegativeDeterminant(transform);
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
            IBakedModel left = next.getLeft();
            boolean sameModel = left == model
                    || (canonical != null && left != null && model != null
                        && left.getClass() == model.getClass() && unwrapStatic(left) == canonical);
            if (!sameModel || (expected == null) != (matrix == null))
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
        if (DISABLED || !VIEWS || model == null || type == null || !isStaticPerspectiveModel(model))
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
                && !FORGE_BAKED.equals(type.getName())) return SKIP;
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
        IBakedModel key = unwrapStatic(model);
        if (key == null) return false;
        Entry entry = cache.get(key);
        if (entry == null) {
            if (cache.size() >= MAX_MODELS) return false;
            entry = inspect(key);
            if (TRACE) System.out.println("[TerrainVK] item model=" + model.getClass().getName()
                    + " leaf=" + key.getClass().getName()
                    + " eligible=" + (entry != SKIP) + " tint=" + entry.tint);
            cache.put(key, entry);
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

    private static int tableSlot(HeldEntry[] table, Item item, int meta) {
        int h = System.identityHashCode(item) ^ (meta * 0x9e3779b9);
        return (h ^ (h >>> 16)) & (table.length - 1);
    }

    private static HeldEntry findTable(HeldEntry[] table, Item item, int meta) {
        int mask = table.length - 1, idx = tableSlot(table, item, meta);
        for (int step = 0; step < table.length; ++step) {
            HeldEntry e = table[idx];
            if (e == null) return null;
            if (e.item == item && e.meta == meta) return e;
            idx = (idx + 1) & mask;
        }
        return null;
    }

    private static void putHeld(HeldEntry entry) {
        if (heldCount >= 768) return;
        int mask = heldTable.length - 1, idx = tableSlot(heldTable, entry.item, entry.meta);
        while (heldTable[idx] != null) idx = (idx + 1) & mask;
        heldTable[idx] = entry;
        ++heldCount;
    }

    private static void putHead(HeldEntry entry) {
        if (headCount >= 768) return;
        int mask = headTable.length - 1, idx = tableSlot(headTable, entry.item, entry.meta);
        while (headTable[idx] != null) idx = (idx + 1) & mask;
        headTable[idx] = entry;
        ++headCount;
    }

    static boolean isNegativeScale(float sx, float sy, float sz) {
        return (sx < 0.0F) ^ (sy < 0.0F) ^ (sz < 0.0F);
    }

    static boolean isNegativeScale(ItemTransformVec3f transform) {
        if (transform == null || transform == DEFAULT_TRANSFORM) return false;
        if (TRANSFORM_SCALE == null) return false;
        try {
            Object scale = TRANSFORM_SCALE.get(transform);
            if (scale == null) return false;
            return isNegativeScale(VEC3F_X.getFloat(scale), VEC3F_Y.getFloat(scale), VEC3F_Z.getFloat(scale));
        } catch (ReflectiveOperationException | NoClassDefFoundError ignored) {
            return true;
        }
    }

    private static HeldEntry resolveItem(Item item, int meta, IBakedModel raw, TransformType type, boolean forHead) {
        if (raw == null || raw.func_177553_d()) {
            HeldEntry skip = new HeldEntry(item, meta, null, null, null, SKIP, false, false, false);
            if (forHead) putHead(skip); else putHeld(skip);
            return skip;
        }
        IBakedModel staticLeaf = unwrapStatic(raw);
        if (staticLeaf == null) {
            HeldEntry skip = new HeldEntry(item, meta, null, null, null, SKIP, false, false, false);
            if (forHead) putHead(skip); else putHeld(skip);
            return skip;
        }
        boolean perspective = isStaticPerspectiveModel(raw);
        View v = null;
        ItemCameraTransforms applyTransforms = null;
        IBakedModel meshLeaf;
        if (perspective) {
            if (!VIEWS) {
                HeldEntry skip = new HeldEntry(item, meta, null, null, null, SKIP, false, false, false);
                if (forHead) putHead(skip); else putHeld(skip);
                return skip;
            }
            View[] byType = views.get(raw);
            v = byType != null ? byType[type.ordinal()] : null;
            if (v == null || v.model == null) return null;
            if (v.negativeScale) {
                HeldEntry skip = new HeldEntry(item, meta, null, null, null, SKIP, false, false, false);
                if (forHead) putHead(skip); else putHeld(skip);
                return skip;
            }
            meshLeaf = v.canonical != null ? v.canonical : unwrapStatic(v.model);
            if (meshLeaf == null) {
                HeldEntry skip = new HeldEntry(item, meta, null, null, null, SKIP, false, false, false);
                if (forHead) putHead(skip); else putHeld(skip);
                return skip;
            }
        } else {
            if (!(raw instanceof IPerspectiveAwareModel)) {
                if (!FORGE_BAKED.equals(raw.getClass().getName())) {
                    ItemCameraTransforms transforms = raw.func_177552_f();
                    ItemTransformVec3f tf = transforms != null ? transforms.func_181688_b(type) : DEFAULT_TRANSFORM;
                    if (isNegativeScale(tf)) {
                        HeldEntry skip = new HeldEntry(item, meta, null, null, null, SKIP, false, false, false);
                        if (forHead) putHead(skip); else putHeld(skip);
                        return skip;
                    }
                    if (transforms != null && tf != null && tf != DEFAULT_TRANSFORM) {
                        applyTransforms = transforms;
                    }
                }
            } else {
                // Unknown IPerspectiveAwareModel subclass: keep vanilla path.
                HeldEntry skip = new HeldEntry(item, meta, null, null, null, SKIP, false, false, false);
                if (forHead) putHead(skip); else putHeld(skip);
                return skip;
            }
            meshLeaf = staticLeaf;
        }
        Entry e = cache.get(meshLeaf);
        if (e == SKIP) {
            HeldEntry skip = new HeldEntry(item, meta, null, null, null, SKIP, false, false, false);
            if (forHead) putHead(skip); else putHeld(skip);
            return skip;
        }
        if (e == null || e.solid.id == 0) return null;
        boolean gui3d = raw.func_177556_c();
        Block block = Block.func_149634_a(item);
        boolean blockType2 = item instanceof ItemBlock && block != null && block.func_149645_b() == 2;
        boolean translucent = block != null && block.func_180664_k() == EnumWorldBlockLayer.TRANSLUCENT;
        HeldEntry h = new HeldEntry(item, meta, raw, v, applyTransforms, e, gui3d, blockType2, translucent);
        if (forHead) putHead(h); else putHeld(h);
        return h;
    }

    static HeldEntry resolveHeld(Item item, int meta, IBakedModel raw) {
        return resolveItem(item, meta, raw, TransformType.THIRD_PERSON, false);
    }

    static HeldEntry resolveHead(Item item, int meta, IBakedModel raw) {
        return resolveItem(item, meta, raw, TransformType.HEAD, true);
    }

    static boolean isSkippedHeld(HeldEntry h) { return h != null && h.entry == SKIP; }

    /**
     * Direct fast-path for LayerHeldItem.doRenderLayer when the entity holds
     * a cached ItemMeshes item (Forge BakedItemModel, SimpleBakedModel, or
     * ItemLayerModel$BakedModel). Collapses four nested matrix pushes, three
     * ItemModelMesher lookups, and redundant TextureManager lookups while
     * preserving exact transforms, sneaking offset, block scale, and glint.
     */
    public static boolean renderHeldItem(LayerHeldItem layer, EntityLivingBase entity) {
        if (DISABLED || !HELD_FAST || !Vulkan.active() || layer == null || entity == null
                || layer.getClass() != LayerHeldItem.class || HELD_LAYER_RENDERER == null) {
            return false;
        }
        ItemStack stack = entity.func_70694_bm();
        if (stack == null) return true;
        Item item = stack.func_77973_b();
        if (item == null || !STOCK_ITEM_MODEL.get(item.getClass())) return false;
        if (entity instanceof EntityPlayer) {
            EntityPlayer player = (EntityPlayer) entity;
            if (player.field_71104_cf != null) return false;
            if (item == Items.field_151031_f && player.func_71011_bu() != null) return false;
        }
        if (Armor.customItemsActive() || Armor.shadersActive() || Armor.emissiveActive()) return false;

        int meta = stack.func_77984_f() ? 0 : stack.func_77960_j();
        HeldEntry h = findTable(heldTable, item, meta);
        if (h == null) {
            Minecraft mc = Minecraft.func_71410_x();
            if (mc == null || mc.func_175599_af() == null) return false;
            IBakedModel raw = mc.func_175599_af().func_175037_a().func_178089_a(stack);
            h = resolveHeld(item, meta, raw);
            if (h == null) return false;
        }
        if (h.entry == SKIP) return false;

        boolean hasEffect = stack.func_77962_s();
        if (hasEffect && h.entry.glint.id == 0) return false;

        Minecraft mc = Minecraft.func_71410_x();
        if (mc == null) return false;
        if (h.entry.tint >= 0) {
            int color = item.func_82790_a(stack, h.entry.tint);
            boolean anaglyph = mc.field_71474_y.field_74337_g;
            if (h.entry.solid.color != color || h.entry.solid.anaglyph != anaglyph) return false;
        }

        RendererLivingEntity<?> renderer;
        try {
            renderer = (RendererLivingEntity<?>) HELD_LAYER_RENDERER.invokeExact(layer);
        } catch (Throwable e) {
            return false;
        }
        if (renderer == null || !(renderer.func_177087_b() instanceof ModelBiped)) return false;
        ModelBiped mainModel = (ModelBiped) renderer.func_177087_b();

        if (Vulkan.audit()) {
            IBakedModel expected = mc.func_175599_af().func_175037_a().func_178089_a(stack);
            if (expected != h.rawModel || expected.func_177556_c() != h.gui3d)
                throw new AssertionError("Held item model cache diverged");
            if (h.view != null) h.view.verify(h.rawModel, TransformType.THIRD_PERSON);
            ++heldAudited;
            return false;
        }

        TextureManager tm = mc.func_110434_K();
        ITextureObject blocksTex = cachedBlocksTex;
        if (tm != lastTexMgr || blocksTex == null) {
            blocksTex = tm.func_110581_b(TextureMap.field_110575_b);
            if (blocksTex == null) return false;
            lastTexMgr = tm;
            cachedBlocksTex = blocksTex;
        }

        GlStateManager.func_179094_E();
        if (mainModel.field_78091_s) {
            GlStateManager.func_179109_b(0.0F, 0.625F, 0.0F);
            GlStateManager.func_179114_b(-20.0F, -1.0F, 0.0F, 0.0F);
            GlStateManager.func_179152_a(0.5F, 0.5F, 0.5F);
        }
        mainModel.func_178718_a(0.0625F);
        GlStateManager.func_179109_b(-0.0625F, 0.4375F, 0.0625F);
        if (h.blockRenderType2) {
            GlStateManager.func_179109_b(0.0F, 0.1875F, -0.3125F);
            GlStateManager.func_179114_b(20.0F, 1.0F, 0.0F, 0.0F);
            GlStateManager.func_179114_b(45.0F, 0.0F, 1.0F, 0.0F);
            GlStateManager.func_179152_a(-0.375F, -0.375F, 0.375F);
        }
        if (Vulkan.crouched(entity)) {
            GlStateManager.func_179109_b(0.0F, 0.203125F, 0.0F);
        }
        if (h.gui3d && h.translucentBlock) {
            GlStateManager.func_179132_a(false);
        }

        tm.func_110577_a(TextureMap.field_110575_b);
        blocksTex.func_174936_b(false, false);
        GlStateManager.func_179152_a(2.0F, 2.0F, 2.0F);
        GlStateManager.func_179131_c(1.0F, 1.0F, 1.0F, 1.0F);
        GlStateManager.func_179091_B();
        GlStateManager.func_179092_a(516, 0.1F);
        GlStateManager.func_179147_l();
        GlStateManager.func_179120_a(770, 771, 1, 0);
        if (h.view != null) {
            if (h.view.matrix != null) {
                Matrices.glMultMatrix(h.view.matrix);
                Vulkan.matrixChanged();
            }
        } else if (h.cameraTransforms != null) {
            h.cameraTransforms.func_181689_a(TransformType.THIRD_PERSON);
        }
        GlStateManager.func_179152_a(0.5F, 0.5F, 0.5F);
        GlStateManager.func_179109_b(-0.5F, -0.5F, -0.5F);

        Vulkan.playMesh(h.entry.solid.id);
        Sprites.rendered(h.entry.sprites);
        GlStateManager.func_179117_G();
        if (hasEffect) {
            renderHeldGlint(tm, h.entry.glint.id, h.entry.sprites);
        }

        GlStateManager.func_179107_e(1029);
        GlStateManager.func_179101_C();
        GlStateManager.func_179084_k();
        blocksTex.func_174935_a();
        if (h.translucentBlock) {
            GlStateManager.func_179132_a(true);
        }
        GlStateManager.func_179121_F();
        ++heldHits;
        return true;
    }

    /**
     * Direct fast-path for LayerCustomHead.doRenderLayer when an entity wears
     * a cached ItemBlock (SimpleBakedModel, Forge VanillaModelWrapper$1,
     * MapWrapper, WeightedBakedModel, etc.). Skulls, non-block helmets, and
     * built-in renderers (e.g. chests) keep the stock LayerCustomHead path.
     */
    public static boolean renderCustomHead(LayerCustomHead layer, EntityLivingBase entity, float scale) {
        if (DISABLED || !HEAD_FAST || !Vulkan.active() || layer == null || entity == null
                || layer.getClass() != LayerCustomHead.class || HEAD_LAYER_RENDERER == null) {
            return false;
        }
        ItemStack stack = entity.func_82169_q(3);
        if (stack == null) return true;
        Item item = stack.func_77973_b();
        if (item == null) return true;
        if (!(item instanceof ItemBlock) || !STOCK_ITEM_MODEL.get(item.getClass())) return false;
        if (Armor.customItemsActive() || Armor.shadersActive() || Armor.emissiveActive()) return false;

        int meta = stack.func_77984_f() ? 0 : stack.func_77960_j();
        HeldEntry h = findTable(headTable, item, meta);
        if (h == null) {
            Minecraft mc = Minecraft.func_71410_x();
            if (mc == null || mc.func_175599_af() == null) return false;
            IBakedModel raw = mc.func_175599_af().func_175037_a().func_178089_a(stack);
            h = resolveHead(item, meta, raw);
            if (h == null) return false;
        }
        if (h.entry == SKIP) return false;

        boolean hasEffect = stack.func_77962_s();
        if (hasEffect && h.entry.glint.id == 0) return false;

        Minecraft mc = Minecraft.func_71410_x();
        if (mc == null) return false;
        if (h.entry.tint >= 0) {
            int color = item.func_82790_a(stack, h.entry.tint);
            boolean anaglyph = mc.field_71474_y.field_74337_g;
            if (h.entry.solid.color != color || h.entry.solid.anaglyph != anaglyph) return false;
        }

        ModelRenderer headRenderer;
        try {
            headRenderer = (ModelRenderer) HEAD_LAYER_RENDERER.invokeExact(layer);
        } catch (Throwable e) {
            return false;
        }
        if (headRenderer == null) return false;

        if (Vulkan.audit()) {
            IBakedModel expected = mc.func_175599_af().func_175037_a().func_178089_a(stack);
            if (expected != h.rawModel || expected.func_177556_c() != h.gui3d)
                throw new AssertionError("Custom head item model cache diverged");
            if (h.view != null) h.view.verify(h.rawModel, TransformType.HEAD);
            ++headAudited;
            return false;
        }

        TextureManager tm = mc.func_110434_K();
        ITextureObject blocksTex = cachedBlocksTex;
        if (tm != lastTexMgr || blocksTex == null) {
            blocksTex = tm.func_110581_b(TextureMap.field_110575_b);
            if (blocksTex == null) return false;
            lastTexMgr = tm;
            cachedBlocksTex = blocksTex;
        }

        GlStateManager.func_179094_E();
        if (Vulkan.crouched(entity)) {
            GlStateManager.func_179109_b(0.0F, 0.2F, 0.0F);
        }
        boolean villager = entity instanceof EntityVillager
                || (entity instanceof EntityZombie && ((EntityZombie) entity).func_82231_m());
        if (!villager && entity.func_70631_g_()) {
            float f = 2.0F;
            float f1 = 1.4F;
            GlStateManager.func_179152_a(f1 / f, f1 / f, f1 / f);
            GlStateManager.func_179109_b(0.0F, 16.0F * scale, 0.0F);
        }
        headRenderer.func_78794_c(0.0625F);
        GlStateManager.func_179131_c(1.0F, 1.0F, 1.0F, 1.0F);
        float f2 = 0.625F;
        GlStateManager.func_179109_b(0.0F, -0.25F, 0.0F);
        GlStateManager.func_179114_b(180.0F, 0.0F, 1.0F, 0.0F);
        GlStateManager.func_179152_a(f2, -f2, -f2);
        if (villager) {
            GlStateManager.func_179109_b(0.0F, 0.1875F, 0.0F);
        }
        if (h.gui3d && h.translucentBlock) {
            GlStateManager.func_179132_a(false);
        }

        tm.func_110577_a(TextureMap.field_110575_b);
        blocksTex.func_174936_b(false, false);
        GlStateManager.func_179152_a(2.0F, 2.0F, 2.0F);
        GlStateManager.func_179131_c(1.0F, 1.0F, 1.0F, 1.0F);
        GlStateManager.func_179091_B();
        GlStateManager.func_179092_a(516, 0.1F);
        GlStateManager.func_179147_l();
        GlStateManager.func_179120_a(770, 771, 1, 0);
        if (h.view != null) {
            if (h.view.matrix != null) {
                Matrices.glMultMatrix(h.view.matrix);
                Vulkan.matrixChanged();
            }
        } else if (h.cameraTransforms != null) {
            h.cameraTransforms.func_181689_a(TransformType.HEAD);
        }
        GlStateManager.func_179152_a(0.5F, 0.5F, 0.5F);
        GlStateManager.func_179109_b(-0.5F, -0.5F, -0.5F);

        Vulkan.playMesh(h.entry.solid.id);
        Sprites.rendered(h.entry.sprites);
        GlStateManager.func_179117_G();
        if (hasEffect) {
            renderHeldGlint(tm, h.entry.glint.id, h.entry.sprites);
        }

        GlStateManager.func_179107_e(1029);
        GlStateManager.func_179101_C();
        GlStateManager.func_179084_k();
        blocksTex.func_174935_a();
        if (h.translucentBlock) {
            GlStateManager.func_179132_a(true);
        }
        GlStateManager.func_179121_F();
        ++headHits;
        return true;
    }

    private static void renderHeldGlint(TextureManager tm, int glintId, int[] sprites) {
        GlStateManager.func_179132_a(false);
        GlStateManager.func_179143_c(514);
        GlStateManager.func_179140_f();
        GlStateManager.func_179112_b(768, 1);
        tm.func_110577_a(GLINT_TEX);
        GlStateManager.func_179128_n(5890);

        GlStateManager.func_179094_E();
        GlStateManager.func_179152_a(8.0F, 8.0F, 8.0F);
        float f = (float) (Minecraft.func_71386_F() % 3000L) / 3000.0F / 8.0F;
        GlStateManager.func_179109_b(f, 0.0F, 0.0F);
        GlStateManager.func_179114_b(-50.0F, 0.0F, 0.0F, 1.0F);
        Vulkan.playMesh(glintId);
        Sprites.rendered(sprites);
        GlStateManager.func_179117_G();
        GlStateManager.func_179121_F();

        GlStateManager.func_179094_E();
        GlStateManager.func_179152_a(8.0F, 8.0F, 8.0F);
        float f1 = (float) (Minecraft.func_71386_F() % 4873L) / 4873.0F / 8.0F;
        GlStateManager.func_179109_b(-f1, 0.0F, 0.0F);
        GlStateManager.func_179114_b(10.0F, 0.0F, 0.0F, 1.0F);
        Vulkan.playMesh(glintId);
        Sprites.rendered(sprites);
        GlStateManager.func_179117_G();
        GlStateManager.func_179121_F();

        GlStateManager.func_179128_n(5888);
        GlStateManager.func_179112_b(770, 771);
        GlStateManager.func_179145_e();
        GlStateManager.func_179143_c(515);
        GlStateManager.func_179132_a(true);
        tm.func_110577_a(TextureMap.field_110575_b);
    }

    static long heldHits() { return heldHits; }
    static long headHits() { return headHits; }

    static void reportHeld() {
        if (heldHits + heldAudited != 0)
            System.out.println("[Native Terrain] held items fast=" + heldHits
                    + (heldAudited != 0 ? " audited=" + heldAudited : ""));
        if (headHits + headAudited != 0)
            System.out.println("[Native Terrain] custom heads fast=" + headHits
                    + (headAudited != 0 ? " audited=" + headAudited : ""));
        heldHits = heldAudited = 0;
        headHits = headAudited = 0;
    }

    static void clear() {
        if (TRACE && (misses != 0 || hits != 0))
            System.out.println("[TerrainVK] item meshes=" + misses + " reused=" + hits + " vertices=" + vertices);
        if (names > 0) Vulkan.deleteItems(names);
        if (viewsChecked > 0) System.out.println("[Native Terrain] verified item transforms=" + viewsChecked);
        views.clear();
        viewsChecked = 0;
        cache.clear();
        Arrays.fill(heldTable, null);
        heldCount = 0;
        Arrays.fill(headTable, null);
        headCount = 0;
        lastTexMgr = null;
        cachedBlocksTex = null;
        vertices = names = hits = misses = 0;
        current = null;
    }

    private ItemMeshes() {}
}
