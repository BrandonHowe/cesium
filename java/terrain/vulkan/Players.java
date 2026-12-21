package terrain.vulkan;

import java.util.Arrays;
import java.util.List;
import net.minecraft.client.entity.AbstractClientPlayer;
import net.minecraft.client.entity.EntityOtherPlayerMP;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.client.renderer.entity.layers.LayerArrow;
import net.minecraft.client.renderer.entity.layers.LayerCape;
import net.minecraft.client.renderer.entity.layers.LayerCustomHead;
import net.minecraft.client.renderer.entity.layers.LayerDeadmau5Head;
import net.minecraft.client.renderer.entity.layers.LayerHeldItem;
import net.minecraft.client.renderer.entity.layers.LayerRenderer;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EnumPlayerModelParts;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;

/**
 * Pure-Java fast paths for stock living-entity layer dispatch and player
 * below-name score formatting:
 * - Indexed layer loop (zero Iterator allocation) in RendererLivingEntity.renderLayers
 * - Immediate skip of inert stock layers (empty armor, null held item, 0 arrows,
 *   non-deadmau5, capeless, non-block/non-skull helmet) without calling
 *   setBrightness/unsetBrightness or megamorphic LayerRenderer.doRenderLayer
 * - Cached below-name score string ("points displayName") in RenderPlayer so
 *   scoreboards within 10 blocks allocate no StringBuilder/String and hit Labels
 *   by string identity.
 */
public final class Players {
    /** Implemented synthetically on RendererLivingEntity by EntityHooks. */
    public interface Brightness {
        boolean terrain$setBrightness(EntityLivingBase entity, float partialTicks, boolean combineTextures);
        void terrain$unsetBrightness();
        List<?> terrain$layers();
    }

    private static final boolean LAYER_SKIP = !Boolean.getBoolean("nativeterrain.noLayerSkip");
    private static final boolean BELOW_NAME = !Boolean.getBoolean("nativeterrain.noBelowNameCache");

    private static final ClassValue<Boolean> STOCK_SET_BRIGHTNESS = new ClassValue<Boolean>() {
        @Override protected Boolean computeValue(Class<?> type) {
            return EntityLight.inherits(type, RendererLivingEntity.class, "func_177092_a");
        }
    };

    private static final int SCORE_SLOTS = 256;
    private static final ScoreEntry[] SCORE_CACHE = new ScoreEntry[SCORE_SLOTS];

    private static final class ScoreEntry {
        final int points;
        final String objective;
        final String formatted;

        ScoreEntry(int points, String objective, String formatted) {
            this.points = points;
            this.objective = objective;
            this.formatted = formatted;
        }
    }

    private static long layersSkipped, layersRun, brightnessSkipped, layerAudited;
    private static long scoreHits, scoreMisses, scoreAudited;

    private Players() {}

    private static ItemStack helmetOf(EntityLivingBase entity) {
        Class<?> cls = entity.getClass();
        if (cls == EntityOtherPlayerMP.class || cls == EntityPlayerSP.class) {
            InventoryPlayer inv = ((EntityPlayer) entity).field_71071_by;
            if (inv != null && inv.field_70460_b != null && inv.field_70460_b.length == 4) {
                return inv.field_70460_b[3];
            }
        } else if (cls == EntityArmorStand.class) {
            ItemStack[] eq = entity.func_70035_c();
            if (eq != null && eq.length == 5) {
                return eq[4];
            }
        }
        return entity.func_82169_q(3);
    }

    /**
     * Replacement loop for RendererLivingEntity.func_177093_a on stock remote/local
     * players and armor stands when OptiFine EmissiveTextures is inactive.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static boolean renderLayers(RendererLivingEntity renderer, EntityLivingBase entity,
                                       float limbSwing, float limbSwingAmount, float partialTicks,
                                       float ageInTicks, float netHeadYaw, float headPitch, float scale) {
        if (!LAYER_SKIP || !Vulkan.active() || renderer == null || entity == null
                || !(renderer instanceof Brightness) || Armor.emissiveActive()) {
            return false;
        }
        Class<?> entityCls = entity.getClass();
        boolean isPlayer = entityCls == EntityOtherPlayerMP.class || entityCls == EntityPlayerSP.class;
        boolean isStand = entityCls == EntityArmorStand.class;
        if (!isPlayer && !isStand) return false;

        Brightness bridge = (Brightness) renderer;
        List<?> layers = bridge.terrain$layers();
        if (layers == null) return false;

        boolean auditing = Vulkan.audit();
        boolean noBrightness = entity.field_70737_aN <= 0 && entity.field_70725_aQ <= 0
                && STOCK_SET_BRIGHTNESS.get(renderer.getClass())
                && EntityLight.skipsTint(renderer.getClass(), entityCls, entity.field_70170_p);

        AbstractClientPlayer player = isPlayer ? (AbstractClientPlayer) entity : null;
        for (int i = 0, n = layers.size(); i < n; ++i) {
            LayerRenderer layer = (LayerRenderer) layers.get(i);
            if (layer == null) continue;
            Class<?> cls = layer.getClass();

            if (cls == LayerArrow.class) {
                if (entity.func_85035_bI() <= 0) {
                    ++layersSkipped;
                    continue;
                }
            } else if (cls == LayerDeadmau5Head.class && player != null) {
                if (!"deadmau5".equals(player.func_70005_c_()) || !player.func_152123_o() || player.func_82150_aj()) {
                    ++layersSkipped;
                    continue;
                }
            } else if (cls == LayerCape.class && player != null) {
                if (!player.func_152122_n() || player.func_82150_aj() || player.func_110303_q() == null
                        || !Vulkan.visiblePart(player, EnumPlayerModelParts.CAPE)) {
                    ++layersSkipped;
                    continue;
                }
            } else if (cls == LayerHeldItem.class) {
                if (entity.func_70694_bm() == null) {
                    ++layersSkipped;
                    continue;
                }
            } else if (cls == LayerCustomHead.class) {
                ItemStack helmet = helmetOf(entity);
                if (auditing && helmet != entity.func_82169_q(3)) {
                    throw new AssertionError("LayerCustomHead helmet lookup diverged");
                }
                if (helmet == null || helmet.func_77973_b() == null) {
                    ++layersSkipped;
                    continue;
                }
                Item item = helmet.func_77973_b();
                if (!(item instanceof ItemBlock) && item != Items.field_151144_bL) {
                    // Vanilla LayerCustomHead calls GlStateManager.color(1,1,1,1) before skipping non-block/non-skull.
                    GlStateManager.func_179131_c(1.0F, 1.0F, 1.0F, 1.0F);
                    ++layersSkipped;
                    continue;
                }
            } else if (Armor.isStockArmorLayer(layer)) {
                if (Armor.hasNoArmor(entity)) {
                    if (auditing) {
                        for (int s = 0; s < 4; ++s) {
                            ItemStack st = entity.func_82169_q(s);
                            if (st != null && st.func_77973_b() instanceof net.minecraft.item.ItemArmor)
                                throw new AssertionError("Layer-list empty armor skip diverged");
                        }
                        ++layerAudited;
                    }
                    ++layersSkipped;
                    continue;
                }
            }

            boolean bright;
            if (noBrightness) {
                if (auditing && i == 0) {
                    if (bridge.terrain$setBrightness(entity, partialTicks, layer.func_177142_b())) {
                        bridge.terrain$unsetBrightness();
                        throw new AssertionError("Expected setBrightness=false for unhurt stock entity");
                    }
                    ++layerAudited;
                }
                ++brightnessSkipped;
                bright = false;
            } else {
                bright = bridge.terrain$setBrightness(entity, partialTicks, layer.func_177142_b());
            }

            layer.func_177141_a(entity, limbSwing, limbSwingAmount, partialTicks, ageInTicks, netHeadYaw, headPitch, scale);
            if (bright) {
                bridge.terrain$unsetBrightness();
            }
            ++layersRun;
        }
        return true;
    }

    /**
     * Cached formatting for RenderPlayer.func_177069_a's below-name scoreboard
     * text: {@code points + " " + displayName}. Keeps the exact String identity
     * stable across frames so Labels avoids StringBuilder and HashMap lookups.
     */
    public static String belowNameLabel(int points, String displayName) {
        if (!BELOW_NAME || displayName == null || !Vulkan.active()) {
            return points + " " + displayName;
        }
        int h = (points * 31) ^ System.identityHashCode(displayName);
        int idx = (h ^ (h >>> 16)) & (SCORE_SLOTS - 1);
        ScoreEntry cached = SCORE_CACHE[idx];
        if (cached != null && cached.points == points && cached.objective == displayName) {
            ++scoreHits;
            if (Vulkan.audit()) {
                if (!cached.formatted.equals(points + " " + displayName))
                    throw new AssertionError("Below-name score cache diverged");
                ++scoreAudited;
            }
            return cached.formatted;
        }
        ++scoreMisses;
        String formatted = points + " " + displayName;
        SCORE_CACHE[idx] = new ScoreEntry(points, displayName, formatted);
        return formatted;
    }

    static long layersSkipped() { return layersSkipped; }
    static long layersRun() { return layersRun; }
    static long scoreHits() { return scoreHits; }

    static void clear() {
        Arrays.fill(SCORE_CACHE, null);
    }

    static void report() {
        if (layersSkipped + layersRun + scoreHits + scoreMisses != 0) {
            System.out.println("[Native Terrain] player layers skipped=" + layersSkipped
                    + " run=" + layersRun + " brightSkipped=" + brightnessSkipped
                    + " belowNameHits=" + scoreHits + " misses=" + scoreMisses
                    + (layerAudited + scoreAudited != 0 ? " audited=" + layerAudited + "/" + scoreAudited : ""));
        }
        layersSkipped = layersRun = brightnessSkipped = layerAudited = 0;
        scoreHits = scoreMisses = scoreAudited = 0;
    }
}
