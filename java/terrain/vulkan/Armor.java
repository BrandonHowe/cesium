package terrain.vulkan;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.HashMap;
import net.minecraft.client.model.ModelBiped;
import net.minecraft.client.model.ModelRenderer;
import net.minecraft.client.renderer.entity.layers.LayerArmorBase;
import net.minecraft.client.renderer.entity.layers.LayerBipedArmor;
import net.minecraft.entity.Entity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemArmor;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.ForgeHooksClient;

/**
 * Caches stock ItemArmor texture ResourceLocations, overlay locations and
 * leather dye colors per (ItemStack identity, slot) when OptiFine CustomItems
 * is inactive, and deduplicates repeated ModelBiped.setRotationAngles calls
 * within a single stock LayerBipedArmor.doRenderLayer invocation.
 */
final class Armor {
    private static final boolean DISABLED = Boolean.getBoolean("nativeterrain.noArmorCache");
    private static final Entry[] CACHE = new Entry[4096];
    private static final HashMap<String, ResourceLocation> LOCATIONS = new HashMap<>(64);
    private static final MethodHandle CUSTOM_ITEMS;
    private static final Field CUSTOM_PROPERTIES;

    static {
        MethodHandle customItems = null;
        Field customProps = null;
        try {
            ClassLoader loader = Armor.class.getClassLoader();
            Class<?> config = Class.forName("Config", false, loader);
            customItems = MethodHandles.publicLookup().findStatic(config, "isCustomItems",
                    MethodType.methodType(boolean.class));
            Class<?> ci = Class.forName("net.optifine.CustomItems", false, loader);
            Field f = ci.getDeclaredField("itemProperties");
            f.setAccessible(true);
            customProps = f;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            // Plain Forge without OptiFine.
        }
        CUSTOM_ITEMS = customItems;
        CUSTOM_PROPERTIES = customProps;
    }

    private static final class Entry {
        final WeakReference<ItemStack> stackRef;
        final ItemArmor item;
        final NBTTagCompound tag;
        final int slot;
        final ResourceLocation base, overlay;
        final int color;

        Entry(ItemStack stack, ItemArmor item, NBTTagCompound tag, int slot,
              ResourceLocation base, ResourceLocation overlay, int color) {
            this.stackRef = new WeakReference<>(stack);
            this.item = item;
            this.tag = tag;
            this.slot = slot;
            this.base = base;
            this.overlay = overlay;
            this.color = color;
        }

        boolean matches(ItemStack stack, ItemArmor item, int slot) {
            return this.stackRef.get() == stack && this.item == item
                    && this.slot == slot && this.tag == stack.func_77978_p();
        }
    }

    private static long resourceHits, resourceMisses, colorHits, angleSkips, angleAudit;

    // Rotation memo state for the currently executing LayerBipedArmor.func_177141_a call.
    private static int layerDepth;
    private static boolean layerActive;
    private static Entity activeEntity;
    private static int p1, p2, p3, p4, p5, p6;
    private static ModelBiped seen0, seen1;
    private static int swing0, left0, right0, flags0;
    private static int swing1, left1, right1, flags1;
    private static ModelBiped auditModel;
    private static final int[] auditSnapshot = new int[35];

    private Armor() {}

    static boolean customItemsActive() {
        if (CUSTOM_ITEMS == null) return false;
        try {
            if (!(boolean) CUSTOM_ITEMS.invokeExact()) return false;
            if (CUSTOM_PROPERTIES != null && CUSTOM_PROPERTIES.get(null) == null) return false;
            return true;
        } catch (Throwable e) {
            return true;
        }
    }

    private static ResourceLocation intern(String path) {
        ResourceLocation loc = LOCATIONS.get(path);
        if (loc == null) {
            loc = new ResourceLocation(path);
            LOCATIONS.put(path, loc);
        }
        return loc;
    }

    static String formatPath(ItemArmor item, int slot, String type) {
        String texture = item.func_82812_d().func_179242_c();
        String domain = "minecraft";
        int colon = texture.indexOf(':');
        if (colon != -1) {
            domain = texture.substring(0, colon);
            texture = texture.substring(colon + 1);
        }
        int layer = slot == 2 ? 2 : 1;
        String suffix = type == null ? "" : "_" + type;
        return domain + ":textures/models/armor/" + texture + "_layer_" + layer + suffix + ".png";
    }

    private static int slotIndex(ItemStack stack, int slot) {
        int h = System.identityHashCode(stack) * 31 + slot;
        return (h ^ (h >>> 16)) & (CACHE.length - 1);
    }

    private static Entry lookupOrCreate(ItemStack stack, ItemArmor item, int slot) {
        int index = slotIndex(stack, slot);
        Entry entry = CACHE[index];
        if (entry != null && entry.matches(stack, item, slot)) {
            ++resourceHits;
            return entry;
        }
        ++resourceMisses;
        ResourceLocation base = intern(formatPath(item, slot, null));
        ResourceLocation overlay = intern(formatPath(item, slot, "overlay"));
        int color = item.func_82814_b(stack);
        entry = new Entry(stack, item, stack.func_77978_p(), slot, base, overlay, color);
        CACHE[index] = entry;
        return entry;
    }

    static ResourceLocation resource(LayerArmorBase<?> layer, Entity entity, ItemStack stack, int slot, String type) {
        if (DISABLED || !Vulkan.active() || stack == null || customItemsActive()) return null;
        if (type != null && !"overlay".equals(type)) return null;
        Item raw = stack.func_77973_b();
        if (raw == null || raw.getClass() != ItemArmor.class) return null;
        ItemArmor item = (ItemArmor) raw;
        int normalized = slot == 2 ? 2 : 1;
        Entry entry = lookupOrCreate(stack, item, normalized);
        ResourceLocation result = type == null ? entry.base : entry.overlay;
        if (Vulkan.audit()) {
            String expected = formatPath(item, normalized, type);
            String forged = ForgeHooksClient.getArmorTexture(entity, stack, expected, normalized, type);
            if (!result.equals(new ResourceLocation(forged)))
                throw new AssertionError("Armor texture cache diverged: " + result + " vs " + forged);
        }
        return result;
    }

    static int color(ItemArmor item, ItemStack stack) {
        if (DISABLED || !Vulkan.active() || item == null || stack == null
                || item.getClass() != ItemArmor.class || customItemsActive()) {
            return item.func_82814_b(stack);
        }
        if (item.func_82812_d() != ItemArmor.ArmorMaterial.LEATHER) return -1;
        int layer = item.field_77881_a == 2 ? 2 : 1;
        int index = slotIndex(stack, layer);
        Entry entry = CACHE[index];
        int value;
        if (entry != null && entry.matches(stack, item, layer)) {
            ++colorHits;
            value = entry.color;
        } else {
            entry = lookupOrCreate(stack, item, layer);
            value = entry.color;
        }
        if (Vulkan.audit() && value != item.func_82814_b(stack))
            throw new AssertionError("Armor dye color diverged");
        return value;
    }

    static void beginLayer(LayerArmorBase<?> layer, Entity entity,
                           float limbSwing, float limbSwingAmount, float ageInTicks,
                           float netHeadYaw, float headPitch, float scale) {
        ++layerDepth;
        if (DISABLED || !Vulkan.active() || layerDepth != 1
                || layer == null || layer.getClass() != LayerBipedArmor.class || entity == null) {
            layerActive = false;
            return;
        }
        layerActive = true;
        activeEntity = entity;
        p1 = Float.floatToRawIntBits(limbSwing);
        p2 = Float.floatToRawIntBits(limbSwingAmount);
        p3 = Float.floatToRawIntBits(ageInTicks);
        p4 = Float.floatToRawIntBits(netHeadYaw);
        p5 = Float.floatToRawIntBits(headPitch);
        p6 = Float.floatToRawIntBits(scale);
        seen0 = seen1 = null;
        auditModel = null;
    }

    static void endLayer() {
        if (auditModel != null) {
            verifySnapshot(auditModel);
            auditModel = null;
        }
        if (layerDepth > 0) --layerDepth;
        if (layerDepth == 0) {
            layerActive = false;
            activeEntity = null;
            seen0 = seen1 = null;
        }
    }

    private static int modelFlags(ModelBiped model) {
        return (model.field_78093_q ? 1 : 0)
                | (model.field_78091_s ? 2 : 0)
                | (model.field_78117_n ? 4 : 0)
                | (model.field_78118_o ? 8 : 0);
    }

    private static void capturePart(ModelRenderer part, int offset) {
        if (part == null) return;
        auditSnapshot[offset] = Float.floatToRawIntBits(part.field_78795_f);
        auditSnapshot[offset + 1] = Float.floatToRawIntBits(part.field_78796_g);
        auditSnapshot[offset + 2] = Float.floatToRawIntBits(part.field_78808_h);
        auditSnapshot[offset + 3] = Float.floatToRawIntBits(part.field_78797_d);
        auditSnapshot[offset + 4] = Float.floatToRawIntBits(part.field_78798_e);
    }

    private static void verifyPart(ModelRenderer part, int offset) {
        if (part == null) return;
        if (auditSnapshot[offset] != Float.floatToRawIntBits(part.field_78795_f)
                || auditSnapshot[offset + 1] != Float.floatToRawIntBits(part.field_78796_g)
                || auditSnapshot[offset + 2] != Float.floatToRawIntBits(part.field_78808_h)
                || auditSnapshot[offset + 3] != Float.floatToRawIntBits(part.field_78797_d)
                || auditSnapshot[offset + 4] != Float.floatToRawIntBits(part.field_78798_e)) {
            throw new AssertionError("ModelBiped rotation memo diverged");
        }
    }

    private static void captureSnapshot(ModelBiped m) {
        capturePart(m.field_78116_c, 0);
        capturePart(m.field_178720_f, 5);
        capturePart(m.field_78115_e, 10);
        capturePart(m.field_178723_h, 15);
        capturePart(m.field_178724_i, 20);
        capturePart(m.field_178721_j, 25);
        capturePart(m.field_178722_k, 30);
    }

    private static void verifySnapshot(ModelBiped m) {
        verifyPart(m.field_78116_c, 0);
        verifyPart(m.field_178720_f, 5);
        verifyPart(m.field_78115_e, 10);
        verifyPart(m.field_178723_h, 15);
        verifyPart(m.field_178724_i, 20);
        verifyPart(m.field_178721_j, 25);
        verifyPart(m.field_178722_k, 30);
        ++angleAudit;
    }

    static boolean skipAngles(ModelBiped model, float limbSwing, float limbSwingAmount, float ageInTicks,
                              float netHeadYaw, float headPitch, float scale, Entity entity) {
        if (auditModel != null) {
            verifySnapshot(auditModel);
            auditModel = null;
        }
        if (DISABLED || !layerActive || layerDepth != 1 || model == null
                || model.getClass() != ModelBiped.class || entity != activeEntity) return false;
        if (Float.floatToRawIntBits(limbSwing) != p1
                || Float.floatToRawIntBits(limbSwingAmount) != p2
                || Float.floatToRawIntBits(ageInTicks) != p3
                || Float.floatToRawIntBits(netHeadYaw) != p4
                || Float.floatToRawIntBits(headPitch) != p5
                || Float.floatToRawIntBits(scale) != p6) return false;

        int swing = Float.floatToRawIntBits(model.field_78095_p);
        int left = model.field_78119_l;
        int right = model.field_78120_m;
        int flags = modelFlags(model);

        if (seen0 == model) {
            if (swing == swing0 && left == left0 && right == right0 && flags == flags0) {
                ++angleSkips;
                if (Vulkan.audit()) {
                    captureSnapshot(model);
                    auditModel = model;
                    return false;
                }
                return true;
            }
            swing0 = swing;
            left0 = left;
            right0 = right;
            flags0 = flags;
            return false;
        }
        if (seen1 == model) {
            if (swing == swing1 && left == left1 && right == right1 && flags == flags1) {
                ++angleSkips;
                if (Vulkan.audit()) {
                    captureSnapshot(model);
                    auditModel = model;
                    return false;
                }
                return true;
            }
            swing1 = swing;
            left1 = left;
            right1 = right;
            flags1 = flags;
            return false;
        }
        if (seen0 == null) {
            seen0 = model;
            swing0 = swing;
            left0 = left;
            right0 = right;
            flags0 = flags;
        } else if (seen1 == null) {
            seen1 = model;
            swing1 = swing;
            left1 = left;
            right1 = right;
            flags1 = flags;
        }
        return false;
    }

    static void clear() {
        Arrays.fill(CACHE, null);
        LOCATIONS.clear();
        layerDepth = 0;
        layerActive = false;
        activeEntity = null;
        seen0 = seen1 = null;
        auditModel = null;
    }

    static void report() {
        if (resourceHits + resourceMisses + colorHits + angleSkips != 0)
            System.out.println("[Native Terrain] armor cache hits=" + resourceHits + " misses=" + resourceMisses
                    + " dyeHits=" + colorHits + " angleSkips=" + angleSkips
                    + (angleAudit != 0 ? " auditedAngles=" + angleAudit : ""));
        resourceHits = resourceMisses = colorHits = angleSkips = angleAudit = 0;
    }
}
