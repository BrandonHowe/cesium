package terrain.vulkan;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.client.renderer.entity.ArmorStandRenderer;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.client.renderer.entity.layers.LayerCustomHead;
import net.minecraft.client.renderer.entity.layers.LayerHeldItem;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.entity.DataWatcher;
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
    private static final boolean MULTI_FAST = !Boolean.getBoolean("nativeterrain.noHologramMulti");
    private static final String ARMOR_LAYER = "net.minecraft.client.renderer.entity.ArmorStandRenderer$1";
    private static final Field LAYERS_FIELD = findField(RendererLivingEntity.class, "field_177097_h");
    private static final Field OUTLINES_FIELD = findField(RenderManager.class, "field_178639_r");
    private static final MethodHandle TAG_RANGE = findStaticFloat(RendererLivingEntity.class, "NAME_TAG_RANGE");
    private static final MethodHandle TAG_RANGE_SNEAK = findStaticFloat(RendererLivingEntity.class, "NAME_TAG_RANGE_SNEAK");
    private static final MethodHandle ENTITY_FIRE = findGetter(Entity.class, "field_70151_c", int.class);
    private static final MethodHandle WATCHER_MIRROR = findGetter(DataWatcher.class, "terrain$mirror",
            DataWatcher.WatchableObject[].class);

    static boolean auditing;

    private static ArmorStandRenderer verifiedRenderer;
    private static List<?> verifiedLayers;
    private static RenderManager cachedManager;
    private static int cachedManagerFrame = Integer.MIN_VALUE;
    private static boolean cachedManagerStock;
    private static EntityPlayerSP cachedSpecPlayer;
    private static int cachedSpecFrame = Integer.MIN_VALUE;
    private static int cachedSpecTick = Integer.MIN_VALUE;
    private static boolean cachedSpectator;
    private static long drawn, drawnMulti, drawnDirect, skippedNameless, skippedRange, auditDrawn, auditSkipped, frustumFast;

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

    private static MethodHandle findGetter(Class<?> owner, String name, Class<?> type) {
        try {
            Field f = owner.getDeclaredField(name);
            if (f.getType() != type) return null;
            f.setAccessible(true);
            return MethodHandles.lookup().unreflectGetter(f).asType(MethodType.methodType(type, owner));
        } catch (ReflectiveOperationException | SecurityException e) {
            return null;
        }
    }

    private static boolean isPlayerSpectator(EntityPlayerSP player) {
        int frame = Vulkan.frameCount();
        int tick = player.field_70173_aa;
        if (player == cachedSpecPlayer && frame == cachedSpecFrame && tick == cachedSpecTick) {
            if (Vulkan.audit() && cachedSpectator != player.func_175149_v())
                throw new AssertionError("Cached player spectator state diverged");
            return cachedSpectator;
        }
        boolean spec = player.func_175149_v();
        cachedSpecPlayer = player;
        cachedSpecFrame = frame;
        cachedSpecTick = tick;
        cachedSpectator = spec;
        return spec;
    }

    private static boolean hasStockArmorStandRenderer(RenderManager manager, EntityArmorStand stand) {
        int frame = Vulkan.frameCount();
        if (!Vulkan.audit() && manager == cachedManager && frame == cachedManagerFrame) {
            return cachedManagerStock;
        }
        Render<?> renderer = manager.func_78713_a(stand);
        boolean ok = renderer != null && renderer.getClass() == ArmorStandRenderer.class
                && stockLayers((ArmorStandRenderer) renderer);
        cachedManager = manager;
        cachedManagerFrame = frame;
        cachedManagerStock = ok;
        return ok;
    }

    private static DataWatcher.WatchableObject[] watcherMirror(Entity entity) {
        if (WATCHER_MIRROR == null) return null;
        DataWatcher dw = entity.func_70096_w();
        if (dw == null) return null;
        try {
            return (DataWatcher.WatchableObject[]) WATCHER_MIRROR.invokeExact(dw);
        } catch (Throwable e) {
            return null;
        }
    }

    private static boolean hasFireTicks(Entity entity) {
        if (ENTITY_FIRE == null) return entity.func_90999_ad();
        try {
            return ((int) ENTITY_FIRE.invokeExact(entity)) > 0;
        } catch (Throwable e) {
            return entity.func_90999_ad();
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
        AxisAlignedBB box;
        boolean degenerate;
        if (entity.getClass() == EntityArmorStand.class) {
            box = entity.func_174813_aQ();
            if (box == null) return -1;
            double avg = box.func_72320_b();
            double dx = entity.field_70165_t - camX;
            double dy = entity.field_70163_u - camY;
            double dz = entity.field_70161_v - camZ;
            double distSq = dx * dx + dy * dy + dz * dz;
            double d = avg * 4.0D;
            if (Double.isNaN(d) || d == 0.0D) d = 4.0D;
            d *= 64.0D;
            boolean inRange = distSq < d * d;
            if (Vulkan.audit() && inRange != entity.func_145770_h(camX, camY, camZ))
                throw new AssertionError("ArmorStand range check diverged from vanilla");
            if (!inRange) return 0;
            if (entity.field_70158_ak) return 1;
            degenerate = box.func_181656_b() || avg == 0.0D;
        } else {
            if (!entity.func_145770_h(camX, camY, camZ)) return 0;
            if (entity.field_70158_ak) return 1;
            box = entity.func_174813_aQ();
            if (box == null) return -1;
            degenerate = box.func_181656_b() || box.func_72320_b() == 0.0D;
        }
        Frustum frustum = (Frustum) camera;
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
        if (mc == null || mc.field_71439_g == null || isPlayerSpectator(mc.field_71439_g)) return false;
        EntityArmorStand stand = (EntityArmorStand) entity;
        if (stand.field_70737_aN != 0 || stand.field_70725_aQ != 0) return false;

        boolean invisible;
        boolean sneaking;
        boolean burning;
        boolean alwaysName;
        boolean small;
        String customName = null;
        DataWatcher.WatchableObject[] mirror = watcherMirror(stand);
        if (mirror != null && mirror.length > 10) {
            DataWatcher.WatchableObject w0 = mirror[0];
            DataWatcher.WatchableObject w2 = mirror[2];
            DataWatcher.WatchableObject w3 = mirror[3];
            DataWatcher.WatchableObject w10 = mirror[10];
            Object o0 = w0 != null ? w0.func_75669_b() : null;
            Object o2 = w2 != null ? w2.func_75669_b() : null;
            Object o3 = w3 != null ? w3.func_75669_b() : null;
            Object o10 = w10 != null ? w10.func_75669_b() : null;
            if (o0 instanceof Byte && o2 instanceof String && o3 instanceof Byte && o10 instanceof Byte) {
                byte b0 = ((Byte) o0).byteValue();
                invisible = (b0 & 32) != 0;
                sneaking = (b0 & 2) != 0;
                burning = ((b0 & 1) != 0 || hasFireTicks(stand)) && stand.func_90999_ad();
                customName = (String) o2;
                alwaysName = ((Byte) o3).byteValue() == 1;
                small = (((Byte) o10).byteValue() & 1) != 0;
                if (Vulkan.audit()) {
                    if (invisible != stand.func_82150_aj() || sneaking != stand.func_70093_af()
                            || burning != stand.func_90999_ad() || alwaysName != stand.func_174833_aM()
                            || small != stand.func_70631_g_()) {
                        throw new AssertionError("ArmorStand watcher mirror flags diverged");
                    }
                }
            } else {
                invisible = stand.func_82150_aj();
                sneaking = stand.func_70093_af();
                burning = stand.func_90999_ad();
                alwaysName = stand.func_174833_aM();
                small = stand.func_70631_g_();
            }
        } else {
            invisible = stand.func_82150_aj();
            sneaking = stand.func_70093_af();
            burning = stand.func_90999_ad();
            alwaysName = stand.func_174833_aM();
            small = stand.func_70631_g_();
        }

        if (!invisible || sneaking || burning) return false;
        if (!emptyEquipment(stand)) return false;
        if (!Events.allLivingIdle()) return false;
        if (!hasStockArmorStandRenderer(manager, stand)) return false;

        // Invisible empty stand with no always-render nametag draws nothing.
        if (!alwaysName) {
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
        Names cached = (customName != null && !customName.isEmpty())
                ? Names.entry(stand, customName) : Names.entry(stand);
        if (cached == null) return false;
        Labels.Label label = cached.label;
        if (!Labels.isValid(font, label)) {
            label = Labels.findCached(font, cached.formatted);
            if (label != null) cached.label = label;
        }
        int offsetY = labelOffsetY(cached.formatted);
        boolean singlePlate = label != null && Labels.canReplayPlate(label, label.width / 2, offsetY);
        boolean multiPlate = !singlePlate && MULTI_FAST && label != null
                && Labels.canReplayMultiPlate(label, label.width / 2, offsetY);
        if (!singlePlate && !multiPlate) {
            if (!MULTI_FAST || Vulkan.audit()) return false;
            return renderDirectLabel(manager, stand, font, cached, offsetY, x, y, z, small);
        }

        int half = label.width / 2;
        if (Vulkan.audit()) {
            if (!cached.formatted.equals(stand.func_145748_c_().func_150254_d()))
                throw new AssertionError("Hologram display name diverged");
            if (half != font.func_78256_a(cached.formatted) / 2)
                throw new AssertionError("Hologram label width diverged");
            if (!inLabelRange(distSq, range))
                throw new AssertionError("Hologram range calculation diverged");
        }

        double yAdj = y - (small ? (double) (stand.field_70131_O / 2.0F) : 0.0D);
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

        if (singlePlate) {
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
        } else {
            drawPlateBackground(half, offsetY);
            GlStateManager.func_179098_w();
            Labels.replayRun(label.dim);
            GlStateManager.func_179126_j();
            GlStateManager.func_179132_a(true);
            Labels.replayRun(label.bright);
            GlStateManager.func_179145_e();
            GlStateManager.func_179084_k();
            GlStateManager.func_179131_c(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.func_179121_F();
            ++drawnMulti;
        }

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

    private static void drawPlateBackground(int half, int offsetY) {
        Tessellator tess = Tessellator.func_178181_a();
        WorldRenderer wr = tess.func_178180_c();
        wr.func_181668_a(7, DefaultVertexFormats.field_181706_f);
        wr.func_181662_b(-half - 1, -1 + offsetY, 0.0D).func_181666_a(0.0F, 0.0F, 0.0F, 0.25F).func_181675_d();
        wr.func_181662_b(-half - 1, 8 + offsetY, 0.0D).func_181666_a(0.0F, 0.0F, 0.0F, 0.25F).func_181675_d();
        wr.func_181662_b(half + 1, 8 + offsetY, 0.0D).func_181666_a(0.0F, 0.0F, 0.0F, 0.25F).func_181675_d();
        wr.func_181662_b(half + 1, -1 + offsetY, 0.0D).func_181666_a(0.0F, 0.0F, 0.0F, 0.25F).func_181675_d();
        tess.func_78381_a();
    }

    /**
     * Render an invisible, unequipped ArmorStand hologram whose label is either
     * uncached (populating Labels on frame 1) or uncacheable (e.g. §n/§m/§k),
     * bypassing ArmorStandRenderer.doRender (rotateCorpse, ModelArmorStand, and
     * layer dispatch) while matching Render.func_147906_a state and output exactly.
     */
    private static boolean renderDirectLabel(RenderManager manager, EntityArmorStand stand, FontRenderer font,
                                             Names cached, int offsetY, double x, double y, double z, boolean small) {
        String text = cached.formatted;
        int width = Labels.width(font, text);
        int half = width / 2;
        double yAdj = y - (small ? (double) (stand.field_70131_O / 2.0F) : 0.0D);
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

        drawPlateBackground(half, offsetY);
        GlStateManager.func_179098_w();
        Labels.draw(font, text, -width / 2, offsetY, 553648127);
        GlStateManager.func_179126_j();
        GlStateManager.func_179132_a(true);
        Labels.draw(font, text, -width / 2, offsetY, -1);
        GlStateManager.func_179145_e();
        GlStateManager.func_179084_k();
        GlStateManager.func_179131_c(1.0F, 1.0F, 1.0F, 1.0F);
        GlStateManager.func_179121_F();
        Labels.Label populated = Labels.findCached(font, text);
        if (populated != null) cached.label = populated;
        ++drawnDirect;
        return true;
    }

    static void clear() {
        verifiedRenderer = null;
        verifiedLayers = null;
        cachedManager = null;
        cachedManagerFrame = Integer.MIN_VALUE;
        cachedSpecPlayer = null;
        cachedSpecFrame = Integer.MIN_VALUE;
        cachedSpecTick = Integer.MIN_VALUE;
        // The item frame holder keeps its world, so it goes with the other per-world entity state.
        Frames.clear();
        Players.clear();
        EntityLight.clear();
    }

    static void report() {
        if (drawn + drawnMulti + drawnDirect + skippedNameless + skippedRange + auditDrawn + auditSkipped + frustumFast != 0)
            System.out.println("[Native Terrain] holograms drawn=" + drawn
                    + (drawnMulti + drawnDirect != 0 ? " (multi=" + drawnMulti + " direct=" + drawnDirect + ")" : "")
                    + " nameless=" + skippedNameless + " outOfRange=" + skippedRange
                    + " frustum=" + frustumFast
                    + (auditDrawn + auditSkipped != 0 ? " audited=" + auditDrawn + "/" + auditSkipped : ""));
        drawn = drawnMulti = drawnDirect = skippedNameless = skippedRange = auditDrawn = auditSkipped = frustumFast = 0;
        Frames.report();
        EntityLight.report();
        Players.report();
        ItemMeshes.reportHeld();
    }
}
