package terrain.vulkan;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import net.minecraft.client.entity.EntityOtherPlayerMP;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.entity.DataWatcher;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.util.BlockPos;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;
import net.minecraft.world.WorldType;

/**
 * Two light queries every drawn entity makes, for entities and renderers
 * that keep the game's own behavior.
 *
 * RendererLivingEntity.func_177092_a asks the entity for its brightness once
 * for the model and once more for each layer, and passes the answer only to
 * the renderer's color multiplier. A renderer that keeps the stock multiplier
 * ignores it, so the block position and the world lookup behind it are waste.
 *
 * RenderManager asks each entity for its packed light. The stock query builds
 * a block position to make two world calls with. One reused position gives
 * the same two calls the same coordinates.
 */
public final class EntityLight {
    private static final boolean TINT = !Boolean.getBoolean("nativeterrain.noTintSkip");
    private static final boolean EYE = !Boolean.getBoolean("nativeterrain.noEntityLight");
    private static final boolean EYE_CACHE = !Boolean.getBoolean("nativeterrain.noEntityLightCache");
    private static final boolean BLOCK_LOADED = !Boolean.getBoolean("nativeterrain.noEntityBlockPos");
    private static final String MULTIPLIER = "func_77030_a", BRIGHTNESS = "func_70013_c", LIGHT = "func_70070_b";
    private static final int CACHE_SIZE = 1024;
    private static final int CACHE_MASK = CACHE_SIZE - 1;

    private static final MethodHandle WATCHER_MIRROR;
    private static final MethodHandle IS_DYNAMIC_LIGHTS;
    private static final MethodHandle DYNAMIC_LIGHT_COUNT;
    private static final MethodHandle DYNAMIC_COMBINED_LIGHT;

    static {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        MethodHandle mirror = null;
        try {
            Field mf = DataWatcher.class.getDeclaredField("terrain$mirror");
            if (mf.getType() == DataWatcher.WatchableObject[].class) {
                mf.setAccessible(true);
                mirror = lookup.unreflectGetter(mf)
                        .asType(MethodType.methodType(DataWatcher.WatchableObject[].class, DataWatcher.class));
            }
        } catch (ReflectiveOperationException | SecurityException ignored) {
            mirror = null;
        }
        WATCHER_MIRROR = mirror;

        MethodHandle isDyn = null, dynCount = null, dynLight = null;
        try {
            ClassLoader loader = EntityLight.class.getClassLoader();
            Class<?> config = Class.forName("Config", false, loader);
            isDyn = lookup.unreflect(config.getMethod("isDynamicLights")).asType(MethodType.methodType(boolean.class));
            Class<?> dl = Class.forName("net.optifine.DynamicLights", false, loader);
            dynCount = lookup.unreflect(dl.getMethod("getCount")).asType(MethodType.methodType(int.class));
            dynLight = lookup.unreflect(dl.getMethod("getCombinedLight", BlockPos.class, int.class))
                    .asType(MethodType.methodType(int.class, BlockPos.class, int.class));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            isDyn = dynCount = dynLight = null;
        }
        IS_DYNAMIC_LIGHTS = isDyn;
        DYNAMIC_LIGHT_COUNT = dynCount;
        DYNAMIC_COMBINED_LIGHT = dynLight;
    }

    private static final ClassValue<Boolean> STOCK_TINT = new ClassValue<Boolean>() {
        @Override protected Boolean computeValue(Class<?> type) {
            return inherits(type, RendererLivingEntity.class, MULTIPLIER);
        }
    };
    private static final ClassValue<Boolean> STOCK_BRIGHTNESS = new ClassValue<Boolean>() {
        @Override protected Boolean computeValue(Class<?> type) {
            return inherits(type, Entity.class, BRIGHTNESS);
        }
    };
    private static final ClassValue<Boolean> STOCK_LIGHT = new ClassValue<Boolean>() {
        @Override protected Boolean computeValue(Class<?> type) {
            return inherits(type, Entity.class, LIGHT);
        }
    };

    private static final BlockPos.MutableBlockPos POSITION = new BlockPos.MutableBlockPos();
    private static final int[] cacheEpoch = new int[CACHE_SIZE];
    private static final long[] cachePos = new long[CACHE_SIZE];
    private static final int[] cacheVal = new int[CACHE_SIZE];
    private static World lastLightWorld;
    private static Method multiplier;
    private static long tintSkipped, tintAudited, lightFast, lightCacheHits, lightAudited, blockLoadedFast, blockLoadedAudited;

    private EntityLight() {}

    /** True when no class from {@code type} up to, but not including, {@code base} declares {@code name}. */
    static boolean inherits(Class<?> type, Class<?> base, String name) {
        if (type == null || !base.isAssignableFrom(type)) return false;
        try {
            for (Class<?> at = type; at != base; at = at.getSuperclass())
                for (Method method : at.getDeclaredMethods())
                    if (name.equals(method.getName())) return false;
        } catch (LinkageError | RuntimeException e) {
            return false;
        }
        return true;
    }

    static boolean stockTint(Class<?> renderer) { return STOCK_TINT.get(renderer); }
    static boolean stockBrightness(Class<?> entity) { return STOCK_BRIGHTNESS.get(entity); }
    static boolean stockLight(Class<?> entity) { return STOCK_LIGHT.get(entity); }

    /** True when the brightness of such an entity reaches nothing but the stock, constant color multiplier. */
    static boolean skipsTint(Class<?> renderer, Class<?> entity, World world) {
        return STOCK_TINT.get(renderer) && STOCK_BRIGHTNESS.get(entity)
                && world != null && world.getClass() == WorldClient.class;
    }

    /** Takes the place of {@code entity.func_70013_c(ticks)} in RendererLivingEntity.func_177092_a. */
    public static float tint(EntityLivingBase entity, float ticks, RendererLivingEntity<?> renderer) {
        if (TINT && Vulkan.active() && skipsTint(renderer.getClass(), entity.getClass(), entity.field_70170_p)) {
            if (Vulkan.audit()) auditTint(entity, ticks, renderer);
            ++tintSkipped;
            return 0;
        }
        return Vulkan.tintBrightness(entity, ticks, renderer);
    }

    private static void auditTint(EntityLivingBase entity, float ticks, RendererLivingEntity<?> renderer) {
        try {
            if (multiplier == null) {
                Method method = RendererLivingEntity.class.getDeclaredMethod(MULTIPLIER, EntityLivingBase.class,
                        float.class, float.class);
                method.setAccessible(true);
                multiplier = method;
            }
            Object skipped = multiplier.invoke(renderer, entity, 0F, ticks);
            Object stock = multiplier.invoke(renderer, entity, entity.func_70013_c(ticks), ticks);
            if (!skipped.equals(stock))
                throw new AssertionError("Color multiplier depends on brightness in " + renderer.getClass().getName());
            ++tintAudited;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Color multiplier audit failed", e);
        }
    }

    private static float eyeHeightFast(Entity entity) {
        if (entity.getClass() == EntityArmorStand.class && WATCHER_MIRROR != null) {
            DataWatcher dw = entity.func_70096_w();
            if (dw != null) {
                try {
                    DataWatcher.WatchableObject[] mirror =
                            (DataWatcher.WatchableObject[]) WATCHER_MIRROR.invokeExact(dw);
                    if (mirror != null && mirror.length > 10 && mirror[10] != null) {
                        Object o10 = mirror[10].func_75669_b();
                        if (o10 instanceof Byte) {
                            boolean small = (((Byte) o10).byteValue() & 1) != 0;
                            float h = small ? entity.field_70131_O * 0.5F : entity.field_70131_O * 0.9F;
                            if (Vulkan.audit() && h != entity.func_70047_e())
                                throw new AssertionError("ArmorStand eye height diverged");
                            return h;
                        }
                    }
                } catch (Throwable ignored) {}
            }
        }
        return entity.func_70047_e();
    }

    private static boolean dynamicLightsActive() {
        if (IS_DYNAMIC_LIGHTS == null || DYNAMIC_COMBINED_LIGHT == null) return false;
        try {
            if (!(boolean) IS_DYNAMIC_LIGHTS.invokeExact()) return false;
            return DYNAMIC_LIGHT_COUNT == null || (int) DYNAMIC_LIGHT_COUNT.invokeExact() > 0;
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

    static long packPos(int x, int y, int z) {
        return (((long) (x & 0x3FFFFFF)) << 38) | (((long) (y & 0xFFF)) << 26) | ((long) (z & 0x3FFFFFF));
    }

    static int posSlot(int x, int y, int z) {
        return ((x * 73856093) ^ (y * 19349663) ^ (z * 83492791)) & CACHE_MASK;
    }

    /** Takes the place of {@code entity.func_70070_b(partial)} in RenderManager. */
    public static int eye(Entity entity, float partial) {
        if (EYE && Vulkan.active() && entity.getClass() != EntityOtherPlayerMP.class
                && STOCK_LIGHT.get(entity.getClass())) {
            World world = entity.field_70170_p;
            if (world != null && world.getClass() == WorldClient.class) {
                int bx = MathHelper.func_76128_c(entity.field_70165_t);
                int by = MathHelper.func_76128_c(entity.field_70163_u + (double) eyeHeightFast(entity));
                int bz = MathHelper.func_76128_c(entity.field_70161_v);
                BlockPos.MutableBlockPos eye = POSITION.func_181079_c(bx, by, bz);
                int light;
                if (EYE_CACHE && by >= 0 && by <= 255
                        && bx >= -33554432 && bx <= 33554431 && bz >= -33554432 && bz <= 33554431
                        && world.func_175624_G() != WorldType.field_180272_g) {
                    if (world != lastLightWorld) {
                        lastLightWorld = world;
                        Arrays.fill(cacheEpoch, 0);
                    }
                    int epoch = Tiles.lightEpoch();
                    int slot = posSlot(bx, by, bz);
                    long packed = packPos(bx, by, bz);
                    boolean dyn = dynamicLightsActive();
                    if (epoch != 0 && cacheEpoch[slot] == epoch && cachePos[slot] == packed) {
                        int cached = cacheVal[slot];
                        if (cached == 0) {
                            light = 0;
                        } else {
                            int base = cached & 0x3FFFFFFF;
                            light = dyn ? applyDynamicLights(eye, base) : base;
                        }
                        ++lightCacheHits;
                    } else {
                        int stored;
                        if (world.func_175667_e(eye)) {
                            if (dyn) {
                                int base = Vulkan.combinedLight(world, eye, 0);
                                if (base < 0) {
                                    light = world.func_175626_b(eye, 0);
                                    stored = -1;
                                } else {
                                    light = applyDynamicLights(eye, base);
                                    stored = base | 0x40000000;
                                }
                            } else {
                                int base = world.func_175626_b(eye, 0);
                                light = base;
                                stored = base | 0x40000000;
                            }
                        } else {
                            light = 0;
                            stored = 0;
                        }
                        if (epoch != 0 && stored >= 0) {
                            cacheEpoch[slot] = epoch;
                            cachePos[slot] = packed;
                            cacheVal[slot] = stored;
                        }
                    }
                } else {
                    light = world.func_175667_e(eye) ? world.func_175626_b(eye, 0) : 0;
                }
                if (Vulkan.audit()) {
                    if (light != entity.func_70070_b(partial))
                        throw new AssertionError("Entity light differs for " + entity.getClass().getName());
                    ++lightAudited;
                }
                ++lightFast;
                return light;
            }
        }
        return Vulkan.playerLight(entity, partial);
    }

    /**
     * Takes the place of {@code world.func_175667_e(new BlockPos(entity))} in
     * RenderGlobal.func_180446_a, reusing one MutableBlockPos to eliminate
     * per-entity BlockPos allocation every frame.
     */
    public static boolean entityBlockLoaded(WorldClient world, Entity entity) {
        if (BLOCK_LOADED && Vulkan.active() && world != null && entity != null
                && world.getClass() == WorldClient.class) {
            BlockPos.MutableBlockPos pos = POSITION.func_181079_c(
                    MathHelper.func_76128_c(entity.field_70165_t),
                    MathHelper.func_76128_c(entity.field_70163_u),
                    MathHelper.func_76128_c(entity.field_70161_v));
            boolean loaded = world.func_175667_e(pos);
            if (Vulkan.audit()) {
                if (loaded != world.func_175667_e(new BlockPos(entity)))
                    throw new AssertionError("Entity block-loaded check diverged");
                ++blockLoadedAudited;
            }
            ++blockLoadedFast;
            return loaded;
        }
        return world.func_175667_e(new BlockPos(entity));
    }

    static long tintSkipped() { return tintSkipped; }
    static long lightFast() { return lightFast; }
    static long lightCacheHits() { return lightCacheHits; }
    static long blockLoadedFast() { return blockLoadedFast; }

    static void clear() {
        lastLightWorld = null;
        Arrays.fill(cacheEpoch, 0);
    }

    static void report() {
        if (tintSkipped + tintAudited + lightFast + lightAudited + blockLoadedFast + blockLoadedAudited != 0)
            System.out.println("[Native Terrain] entity light tintSkipped=" + tintSkipped + " eyeFast=" + lightFast
                    + (lightCacheHits != 0 ? " (cached=" + lightCacheHits + ")" : "")
                    + " blockLoaded=" + blockLoadedFast
                    + (tintAudited + lightAudited + blockLoadedAudited != 0
                            ? " audited=" + tintAudited + "/" + lightAudited + "/" + blockLoadedAudited : ""));
        tintSkipped = tintAudited = lightFast = lightCacheHits = lightAudited = blockLoadedFast = blockLoadedAudited = 0;
    }
}
