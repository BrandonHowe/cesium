package terrain.vulkan;

import java.lang.reflect.Method;
import net.minecraft.client.entity.EntityOtherPlayerMP;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.util.BlockPos;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;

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
    private static final boolean BLOCK_LOADED = !Boolean.getBoolean("nativeterrain.noEntityBlockPos");
    private static final String MULTIPLIER = "func_77030_a", BRIGHTNESS = "func_70013_c", LIGHT = "func_70070_b";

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
    private static Method multiplier;
    private static long tintSkipped, tintAudited, lightFast, lightAudited, blockLoadedFast, blockLoadedAudited;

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

    /** Takes the place of {@code entity.func_70070_b(partial)} in RenderManager. */
    public static int eye(Entity entity, float partial) {
        if (EYE && Vulkan.active() && entity.getClass() != EntityOtherPlayerMP.class
                && STOCK_LIGHT.get(entity.getClass())) {
            World world = entity.field_70170_p;
            if (world != null && world.getClass() == WorldClient.class) {
                BlockPos.MutableBlockPos eye = POSITION.func_181079_c(MathHelper.func_76128_c(entity.field_70165_t),
                        MathHelper.func_76128_c(entity.field_70163_u + (double) entity.func_70047_e()),
                        MathHelper.func_76128_c(entity.field_70161_v));
                int light = world.func_175667_e(eye) ? world.func_175626_b(eye, 0) : 0;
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
    static long blockLoadedFast() { return blockLoadedFast; }

    static void report() {
        if (tintSkipped + tintAudited + lightFast + lightAudited + blockLoadedFast + blockLoadedAudited != 0)
            System.out.println("[Native Terrain] entity light tintSkipped=" + tintSkipped + " eyeFast=" + lightFast
                    + " blockLoaded=" + blockLoadedFast
                    + (tintAudited + lightAudited + blockLoadedAudited != 0
                            ? " audited=" + tintAudited + "/" + lightAudited + "/" + blockLoadedAudited : ""));
        tintSkipped = tintAudited = lightFast = lightAudited = blockLoadedFast = blockLoadedAudited = 0;
    }
}
