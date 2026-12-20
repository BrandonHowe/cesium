package terrain.vulkan;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.FloatBuffer;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.block.Block;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.tileentity.TileEntityChest;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;
import net.minecraft.world.WorldType;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

/**
 * Per-block-entity caches and dispatcher fast paths:
 * - Deduplicates redundant RenderHelper.enableStandardItemLighting() calls when
 *   lighting state and eye-space modelview matrix are unchanged.
 * - Caches World.getCombinedLight(pos, 0) per TileEntity across frames until a
 *   world, chunk, block, or light update bumps lightEpoch (still applying
 *   OptiFine dynamic lights on top when enabled).
 * - Caches TileEntity.getRenderBoundingBox() for stock implementations that do
 *   not override getRenderBoundingBox().
 * - Accelerates TextureManager.bindTexture() map lookups using epoch-tagged
 *   fields injected onto ResourceLocation.
 */
public final class Tiles {
    private static final boolean NO_LIGHT_DEDUPE = Boolean.getBoolean("nativeterrain.noTileLightDedupe");
    private static final boolean NO_LIGHT_CACHE = Boolean.getBoolean("nativeterrain.noTileLightCache");
    private static final boolean NO_BOX_CACHE = Boolean.getBoolean("nativeterrain.noTileBoxCache");
    private static final boolean NO_TEX_LOOKUP = Boolean.getBoolean("nativeterrain.noTexLookupCache");

    /** Injected onto net.minecraft.tileentity.TileEntity by TileHooks. */
    public interface TileCache {
        int nt$lightEpoch();
        int nt$lightVal();
        BlockPos nt$lightPos();
        void nt$setLight(int epoch, int value, BlockPos pos);

        int nt$boxEpoch();
        int nt$boxMeta();
        Block nt$boxBlock();
        BlockPos nt$boxPos();
        AxisAlignedBB nt$boxVal();
        Object nt$boxExtra();
        void nt$setBox(int epoch, int meta, Block block, BlockPos pos, AxisAlignedBB box, Object extra);
    }

    /** Injected onto net.minecraft.util.ResourceLocation by TileHooks. */
    public interface TexCache {
        int nt$texEpoch();
        Object nt$texObj();
        void nt$setTex(int epoch, Object obj);
    }

    // ---- Optional OptiFine DynamicLights bridge (resolved lazily without hard link) ----
    private static final MethodHandle IS_DYNAMIC_LIGHTS;
    private static final MethodHandle DYNAMIC_COMBINED_LIGHT;
    static {
        MethodHandle isDyn = null, dynLight = null;
        try {
            ClassLoader loader = Tiles.class.getClassLoader();
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            Class<?> config = Class.forName("Config", false, loader);
            Method mDyn = config.getMethod("isDynamicLights");
            isDyn = lookup.unreflect(mDyn).asType(MethodType.methodType(boolean.class));
            Class<?> dl = Class.forName("net.optifine.DynamicLights", false, loader);
            Method mLight = dl.getMethod("getCombinedLight", BlockPos.class, int.class);
            dynLight = lookup.unreflect(mLight).asType(MethodType.methodType(int.class, BlockPos.class, int.class));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            isDyn = dynLight = null;
        }
        IS_DYNAMIC_LIGHTS = isDyn;
        DYNAMIC_COMBINED_LIGHT = dynLight;
    }

    private static boolean dynamicLightsEnabled() {
        if (IS_DYNAMIC_LIGHTS == null || DYNAMIC_COMBINED_LIGHT == null) return false;
        try {
            return (boolean) IS_DYNAMIC_LIGHTS.invokeExact();
        } catch (Throwable e) {
            return false;
        }
    }

    private static int applyDynamicLights(BlockPos pos, int baseLight) {
        if (DYNAMIC_COMBINED_LIGHT == null) return baseLight;
        try {
            return (int) DYNAMIC_COMBINED_LIGHT.invokeExact(pos, baseLight);
        } catch (Throwable e) {
            return baseLight;
        }
    }

    // ---- 1A. Standard Item Lighting Dedupe ----
    private static boolean standardLighting;
    // With the matrix shadow, the model-view matrix the lights were set under
    // is identified by its stamp, and by its values once the stamp moves on.
    private static int savedStamp;
    private static final float[] savedModelView = new float[16];
    private static final FloatBuffer savedMatrix = BufferUtils.createFloatBuffer(16);
    private static final FloatBuffer checkMatrix = BufferUtils.createFloatBuffer(16);
    private static final FloatBuffer savedLight0 = BufferUtils.createFloatBuffer(16);
    private static final FloatBuffer savedLight1 = BufferUtils.createFloatBuffer(16);
    private static final FloatBuffer checkLight = BufferUtils.createFloatBuffer(16);
    private static long lightDedupeHits, lightDedupeMisses, lightDedupeAuditChecks;

    public static void invalidateLighting() {
        standardLighting = false;
    }

    public static void onStandardLightingApplied() {
        if (NO_LIGHT_DEDUPE || !Vulkan.active()) {
            standardLighting = false;
            return;
        }
        if (Shadow.live()) {
            savedStamp = Matrices.modelViewStamp();
            Matrices.modelView(savedModelView);
        } else {
            savedMatrix.clear();
            GL11.glGetFloat(GL11.GL_MODELVIEW_MATRIX, savedMatrix);
        }
        if (Vulkan.audit()) {
            savedLight0.clear();
            GL11.glGetLight(GL11.GL_LIGHT0, GL11.GL_POSITION, savedLight0);
            savedLight1.clear();
            GL11.glGetLight(GL11.GL_LIGHT1, GL11.GL_POSITION, savedLight1);
        }
        standardLighting = true;
    }

    private static boolean sameModelView() {
        if (Shadow.live()) {
            int stamp = Matrices.modelViewStamp();
            if (stamp == savedStamp) return true;
            // A matrix rebuilt from the same calls has a new stamp and the same values.
            if (!Matrices.sameModelView(savedModelView)) return false;
            savedStamp = stamp;
            return true;
        }
        checkMatrix.clear();
        GL11.glGetFloat(GL11.GL_MODELVIEW_MATRIX, checkMatrix);
        for (int i = 0; i < 16; ++i) {
            if (Float.floatToRawIntBits(savedMatrix.get(i)) != Float.floatToRawIntBits(checkMatrix.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static void verifyStandardLighting() {
        if (!GL11.glIsEnabled(GL11.GL_LIGHTING) || !GL11.glIsEnabled(GL11.GL_LIGHT0)
                || !GL11.glIsEnabled(GL11.GL_LIGHT1) || !GL11.glIsEnabled(GL11.GL_COLOR_MATERIAL)) {
            throw new AssertionError("Standard item lighting enable bit drifted");
        }
        if (GL11.glGetInteger(GL11.GL_SHADE_MODEL) != GL11.GL_FLAT) {
            throw new AssertionError("Standard item lighting shade model drifted");
        }
        if (GL11.glGetInteger(GL11.GL_COLOR_MATERIAL_FACE) != GL11.GL_FRONT_AND_BACK
                || GL11.glGetInteger(GL11.GL_COLOR_MATERIAL_PARAMETER) != GL11.GL_AMBIENT_AND_DIFFUSE) {
            throw new AssertionError("Standard item lighting color material drifted");
        }
        checkLight.clear();
        GL11.glGetLight(GL11.GL_LIGHT0, GL11.GL_POSITION, checkLight);
        for (int i = 0; i < 4; ++i) {
            if (Float.floatToRawIntBits(checkLight.get(i)) != Float.floatToRawIntBits(savedLight0.get(i))) {
                throw new AssertionError("Standard item lighting LIGHT0 position drifted");
            }
        }
        checkLight.clear();
        GL11.glGetLight(GL11.GL_LIGHT1, GL11.GL_POSITION, checkLight);
        for (int i = 0; i < 4; ++i) {
            if (Float.floatToRawIntBits(checkLight.get(i)) != Float.floatToRawIntBits(savedLight1.get(i))) {
                throw new AssertionError("Standard item lighting LIGHT1 position drifted");
            }
        }
        checkLight.clear();
        GL11.glGetFloat(GL11.GL_LIGHT_MODEL_AMBIENT, checkLight);
        if (Math.abs(checkLight.get(0) - 0.4f) > 1e-4f || Math.abs(checkLight.get(1) - 0.4f) > 1e-4f
                || Math.abs(checkLight.get(2) - 0.4f) > 1e-4f) {
            throw new AssertionError("Standard item lighting ambient model drifted");
        }
        ++lightDedupeAuditChecks;
    }

    public static void enableStandardItemLighting() {
        if (!NO_LIGHT_DEDUPE && Vulkan.active() && standardLighting && sameModelView()) {
            if (Vulkan.audit()) verifyStandardLighting();
            ++lightDedupeHits;
            return;
        }
        ++lightDedupeMisses;
        RenderHelper.func_74519_b();
    }

    // ---- 1B. Per-Block-Entity Light Cache ----
    private static final AtomicInteger LIGHT_EPOCH = new AtomicInteger(1);
    private static World lastLightWorld;
    private static long tileLightHits, tileLightMisses, tileLightAuditChecks;

    public static void invalidateLight() {
        if (LIGHT_EPOCH.incrementAndGet() == 0) LIGHT_EPOCH.incrementAndGet();
    }

    public static int lightEpoch() {
        return LIGHT_EPOCH.get();
    }

    public static int tileLight(World world, BlockPos pos, int min, TileEntity tile) {
        if (NO_LIGHT_CACHE || !Vulkan.active() || min != 0 || world == null
                || world.getClass() != WorldClient.class || tile == null || pos == null
                || pos.getClass() != BlockPos.class || !(tile instanceof TileCache)
                || world.func_175624_G() == WorldType.field_180272_g) {
            return world.func_175626_b(pos, min);
        }
        if (world != lastLightWorld) {
            lastLightWorld = world;
            invalidateLight();
        }
        int epoch = LIGHT_EPOCH.get();
        TileCache cache = (TileCache) tile;
        boolean dyn = dynamicLightsEnabled();
        if (cache.nt$lightEpoch() == epoch && cache.nt$lightPos() == pos) {
            int base = cache.nt$lightVal();
            int result = dyn ? applyDynamicLights(pos, base) : base;
            if (Vulkan.audit()) {
                int fresh = world.func_175626_b(pos, 0);
                if (result != fresh) {
                    throw new AssertionError("Stale tile light at " + pos + ": cached=" + result + " fresh=" + fresh);
                }
                ++tileLightAuditChecks;
            }
            ++tileLightHits;
            return result;
        }
        int base;
        int result;
        if (dyn) {
            base = Vulkan.combinedLight(world, pos, 0);
            if (base < 0) return world.func_175626_b(pos, 0);
            result = applyDynamicLights(pos, base);
            if (Vulkan.audit()) {
                int fresh = world.func_175626_b(pos, 0);
                if (result != fresh) {
                    throw new AssertionError("Tile dynamic light mismatch at " + pos + ": got=" + result + " fresh=" + fresh);
                }
                ++tileLightAuditChecks;
            }
        } else {
            base = world.func_175626_b(pos, 0);
            result = base;
        }
        cache.nt$setLight(epoch, base, pos);
        ++tileLightMisses;
        return result;
    }

    // ---- 1C. Per-Block-Entity getRenderBoundingBox Cache ----
    private static final ClassValue<Boolean> STOCK_BOX = new ClassValue<Boolean>() {
        @Override protected Boolean computeValue(Class<?> type) {
            if (!TileEntity.class.isAssignableFrom(type)) return Boolean.FALSE;
            try {
                Method m = type.getMethod("getRenderBoundingBox");
                return m.getDeclaringClass() == TileEntity.class;
            } catch (NoSuchMethodException e) {
                return Boolean.FALSE;
            }
        }
    };

    private static AxisAlignedBB auditExpectedBox;
    private static TileEntity auditExpectedTile;
    private static long tileBoxHits, tileBoxMisses, tileBoxAuditChecks;

    static boolean stockBox(Class<?> type) {
        return STOCK_BOX.get(type);
    }

    private static boolean sameChestNeighbors(TileEntityChest chest, Object extra) {
        if (!(extra instanceof TileEntityChest[])) return false;
        TileEntityChest[] prev = (TileEntityChest[]) extra;
        return prev.length == 4
                && prev[0] == chest.field_145992_i
                && prev[1] == chest.field_145990_j
                && prev[2] == chest.field_145991_k
                && prev[3] == chest.field_145988_l;
    }

    private static boolean boxesEqual(AxisAlignedBB a, AxisAlignedBB b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return Double.doubleToRawLongBits(a.field_72340_a) == Double.doubleToRawLongBits(b.field_72340_a)
                && Double.doubleToRawLongBits(a.field_72338_b) == Double.doubleToRawLongBits(b.field_72338_b)
                && Double.doubleToRawLongBits(a.field_72339_c) == Double.doubleToRawLongBits(b.field_72339_c)
                && Double.doubleToRawLongBits(a.field_72336_d) == Double.doubleToRawLongBits(b.field_72336_d)
                && Double.doubleToRawLongBits(a.field_72337_e) == Double.doubleToRawLongBits(b.field_72337_e)
                && Double.doubleToRawLongBits(a.field_72334_f) == Double.doubleToRawLongBits(b.field_72334_f);
    }

    public static AxisAlignedBB cachedBox(TileEntity tile) {
        if (NO_BOX_CACHE || !Vulkan.active() || tile == null || !(tile instanceof TileCache)
                || !STOCK_BOX.get(tile.getClass())) {
            return null;
        }
        World world = tile.func_145831_w();
        if (world == null) return null;
        BlockPos pos = tile.func_174877_v();
        if (pos == null || pos.getClass() != BlockPos.class) return null;
        TileCache cache = (TileCache) tile;
        int epoch = LIGHT_EPOCH.get();
        if (cache.nt$boxEpoch() != epoch || cache.nt$boxPos() != pos) return null;
        Block type = tile.func_145838_q();
        if (type == null || cache.nt$boxBlock() != type) return null;
        int meta = tile.func_145832_p();
        if (cache.nt$boxMeta() != meta) return null;
        if (tile instanceof TileEntityChest && !sameChestNeighbors((TileEntityChest) tile, cache.nt$boxExtra())) {
            return null;
        }
        AxisAlignedBB cached = cache.nt$boxVal();
        if (cached == null) return null;
        if (Vulkan.audit()) {
            auditExpectedTile = tile;
            auditExpectedBox = cached;
            return null;
        }
        ++tileBoxHits;
        return cached;
    }

    public static AxisAlignedBB storeBox(TileEntity tile, AxisAlignedBB fresh) {
        if (auditExpectedTile == tile && auditExpectedBox != null) {
            AxisAlignedBB expected = auditExpectedBox;
            auditExpectedTile = null;
            auditExpectedBox = null;
            if (!boxesEqual(expected, fresh)) {
                throw new AssertionError("Stale tile render box at " + tile.func_174877_v()
                        + ": cached=" + expected + " fresh=" + fresh);
            }
            ++tileBoxAuditChecks;
            ++tileBoxHits;
            return fresh;
        }
        if (NO_BOX_CACHE || !Vulkan.active() || tile == null || fresh == null
                || !(tile instanceof TileCache) || !STOCK_BOX.get(tile.getClass())) {
            return fresh;
        }
        World world = tile.func_145831_w();
        if (world == null) return fresh;
        BlockPos pos = tile.func_174877_v();
        if (pos == null || pos.getClass() != BlockPos.class) return fresh;
        Block type = tile.func_145838_q();
        if (type == null) return fresh;
        int meta = tile.func_145832_p();
        if (meta < 0) return fresh;
        TileCache cache = (TileCache) tile;
        Object extra = null;
        if (tile instanceof TileEntityChest) {
            TileEntityChest c = (TileEntityChest) tile;
            Object existing = cache.nt$boxExtra();
            TileEntityChest[] neighbors = existing instanceof TileEntityChest[]
                    ? (TileEntityChest[]) existing : new TileEntityChest[4];
            neighbors[0] = c.field_145992_i;
            neighbors[1] = c.field_145990_j;
            neighbors[2] = c.field_145991_k;
            neighbors[3] = c.field_145988_l;
            extra = neighbors;
        }
        cache.nt$setBox(LIGHT_EPOCH.get(), meta, type, pos, fresh, extra);
        ++tileBoxMisses;
        return fresh;
    }

    // ---- 2. Fast TextureManager.bindTexture Lookup ----
    private static final AtomicInteger TEX_EPOCH = new AtomicInteger(1);
    private static Map<?, ?> lastTexMap;
    private static long texLookupHits, texLookupMisses, texLookupAuditChecks;

    public static void invalidateTextures() {
        if (TEX_EPOCH.incrementAndGet() == 0) TEX_EPOCH.incrementAndGet();
    }

    public static void onResourceReload() {
        invalidateTextures();
        Signs.clear();
        Skulls.invalidateBanners();
    }

    public static int texEpoch() {
        return TEX_EPOCH.get();
    }

    public static Object lookupTexture(Map<?, ?> map, Object key) {
        if (NO_TEX_LOOKUP || !Vulkan.active() || map == null || key == null
                || key.getClass() != ResourceLocation.class || !(key instanceof TexCache)) {
            return map.get(key);
        }
        return lookupTextureUnchecked(map, (TexCache) key, key);
    }

    /** Package-private fast lookup helper, also directly unit-testable without Vulkan.active(). */
    static Object lookupTextureUnchecked(Map<?, ?> map, TexCache cache, Object key) {
        if (map != lastTexMap) {
            lastTexMap = map;
            invalidateTextures();
        }
        int epoch = TEX_EPOCH.get();
        if (cache.nt$texEpoch() == epoch) {
            Object cached = cache.nt$texObj();
            if (Vulkan.audit()) {
                Object fresh = map.get(key);
                if (cached != fresh) {
                    throw new AssertionError("Stale texture lookup for " + key + ": cached=" + cached + " fresh=" + fresh);
                }
                ++texLookupAuditChecks;
            }
            ++texLookupHits;
            return cached;
        }
        Object fresh = map.get(key);
        if (fresh != null) {
            cache.nt$setTex(epoch, fresh);
        }
        ++texLookupMisses;
        return fresh;
    }

    // ---- Lifecycle & Diagnostics ----
    static void clear() {
        standardLighting = false;
        lastLightWorld = null;
        lastTexMap = null;
        auditExpectedTile = null;
        auditExpectedBox = null;
        invalidateLight();
        invalidateTextures();
    }

    static void report() {
        if (lightDedupeHits + lightDedupeMisses != 0) {
            System.out.println("[Native Terrain] tile light dedupe hits=" + lightDedupeHits
                    + " misses=" + lightDedupeMisses + " audit=" + lightDedupeAuditChecks);
        }
        if (tileLightHits + tileLightMisses != 0) {
            System.out.println("[Native Terrain] tile light cache hits=" + tileLightHits
                    + " misses=" + tileLightMisses + " audit=" + tileLightAuditChecks);
        }
        if (tileBoxHits + tileBoxMisses != 0) {
            System.out.println("[Native Terrain] tile box cache hits=" + tileBoxHits
                    + " misses=" + tileBoxMisses + " audit=" + tileBoxAuditChecks);
        }
        if (texLookupHits + texLookupMisses != 0) {
            System.out.println("[Native Terrain] texture lookup cache hits=" + texLookupHits
                    + " misses=" + texLookupMisses + " audit=" + texLookupAuditChecks);
        }
        lightDedupeHits = lightDedupeMisses = lightDedupeAuditChecks = 0;
        tileLightHits = tileLightMisses = tileLightAuditChecks = 0;
        tileBoxHits = tileBoxMisses = tileBoxAuditChecks = 0;
        texLookupHits = texLookupMisses = texLookupAuditChecks = 0;
    }

    private Tiles() {}
}
