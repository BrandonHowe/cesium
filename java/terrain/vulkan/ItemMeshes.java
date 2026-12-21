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
import net.minecraft.client.renderer.block.model.ItemCameraTransforms;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms.TransformType;
import net.minecraft.client.renderer.block.model.ItemTransformVec3f;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.client.renderer.entity.layers.LayerHeldItem;
import net.minecraft.client.renderer.texture.ITextureObject;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.entity.EntityLivingBase;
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
    private static final boolean TRACE = Boolean.getBoolean("nativeterrain.traceItems");
    private static final int MAX_MODELS = 1024, MAX_VERTICES = 262144;
    private static final IdentityHashMap<IBakedModel, Entry> cache = new IdentityHashMap<>();
    private static final Entry SKIP = new Entry();
    private static final boolean VIEWS = !Boolean.getBoolean("nativeterrain.noItemViews");
    private static final IdentityHashMap<IBakedModel, View[]> views = new IdentityHashMap<>();
    private static final String FORGE_ITEM = "net.minecraftforge.client.model.ItemLayerModel$BakedItemModel";
    private static final String FORGE_BAKED = "net.minecraftforge.client.model.ItemLayerModel$BakedModel";
    private static final ResourceLocation GLINT_TEX = new ResourceLocation("textures/misc/enchanted_item_glint.png");
    private static final MethodHandle HELD_LAYER_RENDERER;
    private static final ItemTransformVec3f DEFAULT_TRANSFORM;
    private static final Field TRANSFORM_SCALE;
    private static final Field VEC3F_X, VEC3F_Y, VEC3F_Z;
    private static final ClassValue<Boolean> STOCK_ITEM_MODEL = new ClassValue<Boolean>() {
        @Override protected Boolean computeValue(Class<?> type) {
            return EntityLight.inherits(type, Item.class, "getModel");
        }
    };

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
    private static TextureManager lastTexMgr;
    private static ITextureObject cachedBlocksTex;
    private static long heldHits, heldAudited;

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

    private static int heldSlot(Item item, int meta) {
        int h = System.identityHashCode(item) ^ (meta * 0x9e3779b9);
        return (h ^ (h >>> 16)) & (heldTable.length - 1);
    }

    private static HeldEntry findHeld(Item item, int meta) {
        int mask = heldTable.length - 1, idx = heldSlot(item, meta);
        for (int step = 0; step < heldTable.length; ++step) {
            HeldEntry e = heldTable[idx];
            if (e == null) return null;
            if (e.item == item && e.meta == meta) return e;
            idx = (idx + 1) & mask;
        }
        return null;
    }

    private static void putHeld(HeldEntry entry) {
        if (heldCount >= 768) return;
        int mask = heldTable.length - 1, idx = heldSlot(entry.item, entry.meta);
        while (heldTable[idx] != null) idx = (idx + 1) & mask;
        heldTable[idx] = entry;
        ++heldCount;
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

    static HeldEntry resolveHeld(Item item, int meta, IBakedModel raw) {
        if (raw == null || raw.func_177553_d()) {
            HeldEntry skip = new HeldEntry(item, meta, null, null, null, SKIP, false, false, false);
            putHeld(skip);
            return skip;
        }
        Class<?> rawType = raw.getClass();
        String rawName = rawType.getName();
        boolean forgeItem = FORGE_ITEM.equals(rawName);
        boolean simpleModel = rawType == SimpleBakedModel.class;
        boolean forgeBaked = !simpleModel && FORGE_BAKED.equals(rawName);
        if (!forgeItem && !simpleModel && !forgeBaked) {
            HeldEntry skip = new HeldEntry(item, meta, null, null, null, SKIP, false, false, false);
            putHeld(skip);
            return skip;
        }
        View v = null;
        ItemCameraTransforms applyTransforms = null;
        IBakedModel meshModel;
        if (forgeItem) {
            if (!VIEWS) {
                HeldEntry skip = new HeldEntry(item, meta, null, null, null, SKIP, false, false, false);
                putHeld(skip);
                return skip;
            }
            View[] byType = views.get(raw);
            v = byType != null ? byType[TransformType.THIRD_PERSON.ordinal()] : null;
            if (v == null || v.model == null) return null;
            meshModel = v.model;
        } else {
            if (simpleModel) {
                ItemCameraTransforms transforms = raw.func_177552_f();
                ItemTransformVec3f third = transforms != null
                        ? transforms.func_181688_b(TransformType.THIRD_PERSON) : DEFAULT_TRANSFORM;
                if (isNegativeScale(third)) {
                    HeldEntry skip = new HeldEntry(item, meta, null, null, null, SKIP, false, false, false);
                    putHeld(skip);
                    return skip;
                }
                if (transforms != null && third != null && third != DEFAULT_TRANSFORM) {
                    applyTransforms = transforms;
                }
            }
            meshModel = raw;
        }
        Entry e = cache.get(meshModel);
        if (e == SKIP) {
            HeldEntry skip = new HeldEntry(item, meta, null, null, null, SKIP, false, false, false);
            putHeld(skip);
            return skip;
        }
        if (e == null || e.solid.id == 0) return null;
        boolean gui3d = raw.func_177556_c();
        Block block = Block.func_149634_a(item);
        boolean blockType2 = item instanceof ItemBlock && block != null && block.func_149645_b() == 2;
        boolean translucent = block != null && block.func_180664_k() == EnumWorldBlockLayer.TRANSLUCENT;
        HeldEntry h = new HeldEntry(item, meta, raw, v, applyTransforms, e, gui3d, blockType2, translucent);
        putHeld(h);
        return h;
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
        HeldEntry h = findHeld(item, meta);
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

    static void reportHeld() {
        if (heldHits + heldAudited != 0)
            System.out.println("[Native Terrain] held items fast=" + heldHits
                    + (heldAudited != 0 ? " audited=" + heldAudited : ""));
        heldHits = heldAudited = 0;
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
        lastTexMgr = null;
        cachedBlocksTex = null;
        vertices = names = hits = misses = 0;
        current = null;
    }

    private ItemMeshes() {}
}
