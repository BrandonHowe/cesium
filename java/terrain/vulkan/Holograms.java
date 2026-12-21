package terrain.vulkan;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.client.renderer.entity.ArmorStandRenderer;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.client.renderer.entity.layers.LayerCustomHead;
import net.minecraft.client.renderer.entity.layers.LayerHeldItem;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.item.ItemStack;
import net.minecraft.util.AxisAlignedBB;

/**
 * Fast path for invisible, unequipped ArmorStand holograms whose formatted
 * nameplate is already cached in Labels. Replicates vanilla visibility,
 * Forge NAME_TAG_RANGE, 64-block cap, child/deadmau5 offsets and GL post-state.
 */
public final class Holograms {
    public interface Outlines {
        boolean terrain$renderOutlines();
    }

    private static final boolean DISABLED = Boolean.getBoolean("nativeterrain.noHolograms");
    private static final String ARMOR_LAYER = "net.minecraft.client.renderer.entity.ArmorStandRenderer$1";
    private static final Field LAYERS_FIELD = findField(RendererLivingEntity.class, "field_177097_h");
    private static final Field OUTLINES_FIELD = findField(RenderManager.class, "field_178639_r");
    private static final MethodHandle TAG_RANGE = findStaticFloat(RendererLivingEntity.class, "NAME_TAG_RANGE");
    private static final MethodHandle TAG_RANGE_SNEAK = findStaticFloat(RendererLivingEntity.class, "NAME_TAG_RANGE_SNEAK");

    static boolean auditing;

    private static ArmorStandRenderer verifiedRenderer;
    private static List<?> verifiedLayers;
    private static long drawn, skippedNameless, skippedRange, auditDrawn, auditSkipped, frustumFast;

    private Holograms() {}

    private static Field findField(Class<?> owner, String name) {
        try {
            Field f = owner.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException | SecurityException e) {
            return null;
        }
    }

    private static MethodHandle findStaticFloat(Class<?> owner, String name) {
        try {
            return MethodHandles.publicLookup().findStaticGetter(owner, name, float.class);
        } catch (ReflectiveOperationException | SecurityException e) {
            return null;
        }
    }

    static float nameTagRange(boolean sneaking) {
        MethodHandle handle = sneaking ? TAG_RANGE_SNEAK : TAG_RANGE;
        if (handle == null) return sneaking ? 32.0F : 64.0F;
        try {
            return (float) handle.invokeExact();
        } catch (Throwable e) {
            return sneaking ? 32.0F : 64.0F;
        }
    }

    private static boolean renderOutlines(RenderManager manager) {
        if (manager instanceof Outlines) return ((Outlines) manager).terrain$renderOutlines();
        if (OUTLINES_FIELD == null) return true;
        try {
            return OUTLINES_FIELD.getBoolean(manager);
        } catch (IllegalAccessException e) {
            return true;
        }
    }

    private static List<?> readLayers(ArmorStandRenderer renderer) {
        if (LAYERS_FIELD == null) return null;
        try {
            return (List<?>) LAYERS_FIELD.get(renderer);
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    private static boolean checkStockLayerElements(List<?> layers) {
        if (layers == null || layers.size() != 3) return false;
        Object l0 = layers.get(0), l1 = layers.get(1), l2 = layers.get(2);
        return l0 != null && ARMOR_LAYER.equals(l0.getClass().getName())
                && l1 != null && l1.getClass() == LayerHeldItem.class
                && l2 != null && l2.getClass() == LayerCustomHead.class;
    }

    static boolean stockLayers(ArmorStandRenderer renderer) {
        if (renderer == verifiedRenderer) {
            if (verifiedLayers == null || verifiedLayers.size() != 3) return false;
            if (Vulkan.audit() && (verifiedLayers != readLayers(renderer) || !checkStockLayerElements(verifiedLayers)))
                throw new AssertionError("ArmorStandRenderer layer list mutated");
            return true;
        }
        List<?> layers = readLayers(renderer);
        if (!checkStockLayerElements(layers)) return false;
        verifiedRenderer = renderer;
        verifiedLayers = layers;
        return true;
    }

    static boolean emptyEquipment(EntityArmorStand stand) {
        ItemStack[] inv = stand.func_70035_c();
        return inv != null && inv.length == 5
                && inv[0] == null && inv[1] == null && inv[2] == null && inv[3] == null && inv[4] == null;
    }

    static boolean inLabelRange(double distSq, float forgeRange) {
        return distSq < (double) (forgeRange * forgeRange) && distSq <= 4096.0D;
    }

    static int labelOffsetY(String text) {
        return "deadmau5".equals(text) ? -10 : 0;
    }

    /**
     * Zero-allocation frustum check for Render.func_177071_a, avoiding the
     * per-frame AxisAlignedBB allocation for zero-size marker armor stands.
     * Returns -1 to fall through to vanilla, 0 for false, 1 for true.
     */
    public static int shouldRender(Entity entity, ICamera camera, double camX, double camY, double camZ) {
        if (DISABLED || !Vulkan.active() || entity == null || camera == null
                || camera.getClass() != Frustum.class) return -1;
        if (!entity.func_145770_h(camX, camY, camZ)) return 0;
        if (entity.field_70158_ak) return 1;
        AxisAlignedBB box = entity.func_174813_aQ();
        if (box == null) return -1;
        Frustum frustum = (Frustum) camera;
        boolean degenerate = box.func_181656_b() || box.func_72320_b() == 0.0D;
        boolean visible;
        if (degenerate) {
            double px = entity.field_70165_t, py = entity.field_70163_u, pz = entity.field_70161_v;
            visible = frustum.func_78548_b(px - 2.0D, py - 2.0D, pz - 2.0D, px + 2.0D, py + 2.0D, pz + 2.0D);
        } else {
            visible = frustum.func_78548_b(box.field_72340_a, box.field_72338_b, box.field_72339_c,
                    box.field_72336_d, box.field_72337_e, box.field_72334_f);
        }
        ++frustumFast;
        if (Vulkan.audit()) {
            AxisAlignedBB expectedBox = degenerate
                    ? new AxisAlignedBB(entity.field_70165_t - 2.0D, entity.field_70163_u - 2.0D,
                            entity.field_70161_v - 2.0D, entity.field_70165_t + 2.0D,
                            entity.field_70163_u + 2.0D, entity.field_70161_v + 2.0D)
                    : box;
            if (visible != camera.func_78546_a(expectedBox))
                throw new AssertionError("Zero-alloc frustum check diverged from vanilla");
        }
        return visible ? 1 : 0;
    }

    public static boolean render(RenderManager manager, Entity entity, double x, double y, double z,
                                 float partialTicks) {
        if (DISABLED || auditing || !Vulkan.active() || entity == null
                || entity.getClass() != EntityArmorStand.class) return false;
        if (manager == null || manager.field_78724_e == null || renderOutlines(manager)) return false;
        Minecraft mc = Minecraft.func_71410_x();
        if (mc == null || mc.field_71439_g == null || mc.field_71439_g.func_175149_v()) return false;
        EntityArmorStand stand = (EntityArmorStand) entity;
        if (!stand.func_82150_aj() || stand.func_70093_af() || stand.func_90999_ad()) return false;
        if (stand.field_70737_aN != 0 || stand.field_70725_aQ != 0) return false;
        if (!emptyEquipment(stand)) return false;
        if (!Events.allLivingIdle()) return false;
        Render<?> renderer = manager.func_78713_a(stand);
        if (renderer == null || renderer.getClass() != ArmorStandRenderer.class
                || !stockLayers((ArmorStandRenderer) renderer)) return false;

        // Invisible empty stand with no always-render nametag draws nothing.
        if (!stand.func_174833_aM()) {
            if (Vulkan.audit()) {
                ++auditSkipped;
                return false;
            }
            GlStateManager.func_179141_d();
            GlStateManager.func_179132_a(true);
            GlStateManager.func_179089_o();
            ++skippedNameless;
            return true;
        }
        if (manager.field_78734_h == null) return false;
        double distSq = stand.func_70068_e(manager.field_78734_h);
        float range = nameTagRange(false);
        boolean withinForge = distSq < (double) (range * range);
        if (!withinForge || distSq > 4096.0D) {
            if (Vulkan.audit()) {
                ++auditSkipped;
                return false;
            }
            GlStateManager.func_179141_d();
            GlStateManager.func_179132_a(true);
            GlStateManager.func_179089_o();
            if (withinForge) GlStateManager.func_179092_a(516, 0.1F);
            ++skippedRange;
            return true;
        }

        FontRenderer font = manager.func_78716_a();
        if (font == null) return false;
        Names cached = Names.entry(stand);
        if (cached == null) return false;
        Labels.Label label = cached.label;
        if (!Labels.isValid(font, label)) {
            label = Labels.findCached(font, cached.formatted);
            if (label == null) return false;
            cached.label = label;
        }
        int offsetY = labelOffsetY(cached.formatted);
        int half = label.width / 2;
        if (!Labels.canReplayPlate(label, half, offsetY)) return false;

        if (Vulkan.audit()) {
            if (!cached.formatted.equals(stand.func_145748_c_().func_150254_d()))
                throw new AssertionError("Hologram display name diverged");
            if (half != font.func_78256_a(cached.formatted) / 2)
                throw new AssertionError("Hologram label width diverged");
            if (!inLabelRange(distSq, range))
                throw new AssertionError("Hologram range calculation diverged");
        }

        double yAdj = y - (stand.func_70631_g_() ? (double) (stand.field_70131_O / 2.0F) : 0.0D);
        float scale = 0.016666668F * 1.6F;
        GlStateManager.func_179141_d();
        GlStateManager.func_179089_o();
        GlStateManager.func_179092_a(516, 0.1F);
        GlStateManager.func_179094_E();
        GlStateManager.func_179109_b((float) x + 0.0F, (float) yAdj + stand.field_70131_O + 0.5F, (float) z);
        Shadow.glNormal3f(0.0F, 1.0F, 0.0F);
        Vulkan.normalChanged();
        GlStateManager.func_179114_b(-manager.field_78735_i, 0.0F, 1.0F, 0.0F);
        GlStateManager.func_179114_b(manager.field_78732_j, 1.0F, 0.0F, 0.0F);
        GlStateManager.func_179152_a(-scale, -scale, scale);
        GlStateManager.func_179140_f();
        GlStateManager.func_179132_a(false);
        GlStateManager.func_179097_i();
        GlStateManager.func_179147_l();
        GlStateManager.func_179120_a(770, 771, 1, 0);
        GlStateManager.func_179090_x();

        if (!Labels.replayPlate(label, half, offsetY)) {
            GlStateManager.func_179098_w();
            GlStateManager.func_179126_j();
            GlStateManager.func_179132_a(true);
            GlStateManager.func_179145_e();
            GlStateManager.func_179084_k();
            GlStateManager.func_179131_c(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.func_179121_F();
            return false;
        }

        // Exact post-state of Labels.nameplate + Render.func_147906_a.
        GlStateManager.func_179117_G();
        GlStateManager.func_179098_w();
        GlStateManager.func_179141_d();
        GlStateManager.func_179144_i(label.bright.texture[0]);
        GlStateManager.func_179126_j();
        GlStateManager.func_179132_a(true);
        GlStateManager.func_179145_e();
        GlStateManager.func_179084_k();
        GlStateManager.func_179131_c(1.0F, 1.0F, 1.0F, 1.0F);
        GlStateManager.func_179121_F();
        ++drawn;

        if (Vulkan.audit()) {
            ++auditDrawn;
            auditing = true;
            try {
                manager.func_147939_a(entity, x, y, z, 0.0F, partialTicks, true);
            } finally {
                auditing = false;
            }
        }
        return true;
    }

    static void clear() {
        verifiedRenderer = null;
        verifiedLayers = null;
        // The item frame holder keeps its world, so it goes with the other per-world entity state.
        Frames.clear();
        Players.clear();
    }

    static void report() {
        if (drawn + skippedNameless + skippedRange + auditDrawn + auditSkipped + frustumFast != 0)
            System.out.println("[Native Terrain] holograms drawn=" + drawn
                    + " nameless=" + skippedNameless + " outOfRange=" + skippedRange
                    + " frustum=" + frustumFast
                    + (auditDrawn + auditSkipped != 0 ? " audited=" + auditDrawn + "/" + auditSkipped : ""));
        drawn = skippedNameless = skippedRange = auditDrawn = auditSkipped = frustumFast = 0;
        Frames.report();
        EntityLight.report();
        Players.report();
        ItemMeshes.reportHeld();
    }
}
