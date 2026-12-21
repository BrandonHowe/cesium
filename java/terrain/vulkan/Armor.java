package terrain.vulkan;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.HashMap;
import net.minecraft.client.entity.EntityOtherPlayerMP;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.model.ModelArmorStandArmor;
import net.minecraft.client.model.ModelBase;
import net.minecraft.client.model.ModelBiped;
import net.minecraft.client.model.ModelRenderer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.client.renderer.entity.layers.LayerArmorBase;
import net.minecraft.client.renderer.entity.layers.LayerBipedArmor;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemArmor;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.ForgeHooksClient;

/**
 * Caches stock ItemArmor texture ResourceLocations and overlay locations per
 * exact ItemArmor instance, and leather dye colors per ItemStack identity,
 * when OptiFine CustomItems is inactive. Also deduplicates repeated
 * ModelBiped.setRotationAngles calls within a single stock
 * LayerBipedArmor.doRenderLayer invocation.
 *
 * A stock ItemArmor never overrides Forge's per-stack texture hook, so its
 * texture depends on the material, layer and type alone. Only the dye is a
 * property of the stack. Keeping the two apart means a crowd cannot evict
 * texture names, and each stack has four places to live instead of one.
 */
public final class Armor {
    private static final boolean DISABLED = Boolean.getBoolean("nativeterrain.noArmorCache");
    private static final boolean FAST_LAYER = !Boolean.getBoolean("nativeterrain.noArmorFast");
    // The earlier one-entry-per-slot table, kept for comparison runs.
    private static final boolean DIRECT_MAPPED = Boolean.getBoolean("nativeterrain.directArmorCache");
    private static final int WAYS = DIRECT_MAPPED ? 1 : 4;
    private static final Entry[] CACHE = new Entry[8192];
    private static final Textures[] TEXTURES = new Textures[256];
    private static final int TEXTURE_LIMIT = 192;
    private static final HashMap<String, ResourceLocation> LOCATIONS = new HashMap<>(64);
    private static final String ARMOR_STAND_LAYER = "net.minecraft.client.renderer.entity.ArmorStandRenderer$1";
    private static final ResourceLocation GLINT_TEX = new ResourceLocation("textures/misc/enchanted_item_glint.png");
    private static final MethodHandle CUSTOM_ITEMS;
    private static final MethodHandle CUSTOM_PROPERTIES;
    private static final MethodHandle SHADERS_ACTIVE;
    private static final MethodHandle EMISSIVE_ACTIVE;
    private static final MethodHandle LAYER_RENDERER;
    private static final MethodHandle LAYER_LEGGINGS;
    private static final MethodHandle LAYER_ARMOR;
    private static final MethodHandle LAYER_ALPHA;
    private static final MethodHandle LAYER_R;
    private static final MethodHandle LAYER_G;
    private static final MethodHandle LAYER_B;
    private static final MethodHandle LAYER_SKIP_GLINT;

    static {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        MethodHandle customItems = null, customProps = null, shaders = null, emissive = null;
        try {
            ClassLoader loader = Armor.class.getClassLoader();
            Class<?> config = Class.forName("Config", false, loader);
            customItems = MethodHandles.publicLookup().findStatic(config, "isCustomItems",
                    MethodType.methodType(boolean.class));
            shaders = MethodHandles.publicLookup().findStatic(config, "isShaders",
                    MethodType.methodType(boolean.class));
            Class<?> ci = Class.forName("net.optifine.CustomItems", false, loader);
            Field f = ci.getDeclaredField("itemProperties");
            f.setAccessible(true);
            // A constant handle folds to a plain static read. Field.get checks access on every call.
            customProps = lookup.unreflectGetter(f).asType(MethodType.methodType(Object.class));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            // Plain Forge without OptiFine.
        }
        try {
            Class<?> et = Class.forName("net.optifine.EmissiveTextures", false, Armor.class.getClassLoader());
            emissive = MethodHandles.publicLookup().findStatic(et, "isActive",
                    MethodType.methodType(boolean.class));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            // Plain Forge or older OptiFine without EmissiveTextures.
        }
        CUSTOM_ITEMS = customItems;
        CUSTOM_PROPERTIES = customProps;
        SHADERS_ACTIVE = shaders;
        EMISSIVE_ACTIVE = emissive;

        LAYER_RENDERER = layerField(lookup, "field_177190_a", RendererLivingEntity.class);
        LAYER_LEGGINGS = layerField(lookup, "field_177189_c", ModelBase.class);
        LAYER_ARMOR = layerField(lookup, "field_177186_d", ModelBase.class);
        LAYER_ALPHA = layerField(lookup, "field_177187_e", float.class);
        LAYER_R = layerField(lookup, "field_177184_f", float.class);
        LAYER_G = layerField(lookup, "field_177185_g", float.class);
        LAYER_B = layerField(lookup, "field_177192_h", float.class);
        LAYER_SKIP_GLINT = layerField(lookup, "field_177193_i", boolean.class);
    }

    private static MethodHandle layerField(MethodHandles.Lookup lookup, String name, Class<?> type) {
        try {
            Field f = LayerArmorBase.class.getDeclaredField(name);
            f.setAccessible(true);
            return lookup.unreflectGetter(f).asType(MethodType.methodType(type, LayerArmorBase.class));
        } catch (ReflectiveOperationException | SecurityException e) {
            return null;
        }
    }

    /** One leather stack's dye. A stack is recognized by identity and by the identity of its tag. */
    private static final class Entry {
        final WeakReference<ItemStack> stackRef;
        final ItemArmor item;
        final NBTTagCompound tag;
        final int color;

        Entry(ItemStack stack, ItemArmor item, NBTTagCompound tag, int color) {
            this.stackRef = new WeakReference<>(stack);
            this.item = item;
            this.tag = tag;
            this.color = color;
        }

        boolean matches(ItemStack stack, ItemArmor item, NBTTagCompound tag) {
            return this.stackRef.get() == stack && this.item == item && this.tag == tag;
        }
    }

    /** The four names of one armor item: layer 1 and 2, each plain and overlay. */
    private static final class Textures {
        final ItemArmor item;
        final ResourceLocation[] names = new ResourceLocation[4];
        final String[] paths = new String[4];

        Textures(ItemArmor item) {
            this.item = item;
        }
    }

    private static long resourceHits, resourceMisses, colorHits, colorMisses, angleSkips, angleAudit;
    private static long emptySkips, fastLayers, fastSlots, fastAudited;
    private static int textureCount, victim;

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
            if (CUSTOM_PROPERTIES != null && (Object) CUSTOM_PROPERTIES.invokeExact() == null) return false;
            return true;
        } catch (Throwable e) {
            return true;
        }
    }

    static boolean shadersActive() {
        if (SHADERS_ACTIVE == null) return false;
        try {
            return (boolean) SHADERS_ACTIVE.invokeExact();
        } catch (Throwable e) {
            return true;
        }
    }

    static boolean emissiveActive() {
        if (EMISSIVE_ACTIVE == null) return false;
        try {
            return (boolean) EMISSIVE_ACTIVE.invokeExact();
        } catch (Throwable e) {
            return true;
        }
    }

    private static boolean isArmorStack(ItemStack stack) {
        return stack != null && stack.func_77973_b() instanceof ItemArmor;
    }

    static boolean isStockArmorLayer(Object layer) {
        if (layer == null) return false;
        Class<?> cls = layer.getClass();
        return cls == LayerBipedArmor.class || ARMOR_STAND_LAYER.equals(cls.getName());
    }

    static boolean hasNoArmorSlots(ItemStack[] slots, int offset) {
        if (slots == null || slots.length < offset + 4) return false;
        return !isArmorStack(slots[offset]) && !isArmorStack(slots[offset + 1])
                && !isArmorStack(slots[offset + 2]) && !isArmorStack(slots[offset + 3]);
    }

    /** True when all four armor slots of a stock player or armor stand carry no ItemArmor. */
    static boolean hasNoArmor(EntityLivingBase entity) {
        if (entity == null) return false;
        Class<?> cls = entity.getClass();
        if (cls == EntityOtherPlayerMP.class || cls == EntityPlayerSP.class) {
            InventoryPlayer inv = ((EntityPlayer) entity).field_71071_by;
            return inv != null && inv.field_70460_b != null && inv.field_70460_b.length == 4
                    && hasNoArmorSlots(inv.field_70460_b, 0);
        }
        if (cls == EntityArmorStand.class) {
            ItemStack[] eq = entity.func_70035_c();
            return eq != null && eq.length == 5 && hasNoArmorSlots(eq, 1);
        }
        return false;
    }

    /**
     * Consolidated fast-path for stock LayerBipedArmor / ArmorStandRenderer$1.
     * Skips empty armor sets immediately, and for stock ItemArmor + ModelBiped
     * / ModelArmorStandArmor sets up poses once, binds cached textures without
     * reflection, and draws only the 2-3 visible parts per slot.
     */
    public static boolean renderLayer(LayerArmorBase<?> layer, EntityLivingBase entity,
                                      float limbSwing, float limbSwingAmount, float partialTicks,
                                      float ageInTicks, float netHeadYaw, float headPitch, float scale) {
        if (DISABLED || !FAST_LAYER || !Vulkan.active() || layer == null || entity == null
                || LAYER_RENDERER == null || !isStockArmorLayer(layer)) {
            return false;
        }
        Class<?> entityCls = entity.getClass();
        ItemStack s1, s2, s3, s4;
        if (entityCls == EntityOtherPlayerMP.class || entityCls == EntityPlayerSP.class) {
            InventoryPlayer inv = ((EntityPlayer) entity).field_71071_by;
            if (inv == null || inv.field_70460_b == null || inv.field_70460_b.length != 4) return false;
            ItemStack[] a = inv.field_70460_b;
            s1 = a[0]; s2 = a[1]; s3 = a[2]; s4 = a[3];
        } else if (entityCls == EntityArmorStand.class) {
            ItemStack[] eq = entity.func_70035_c();
            if (eq == null || eq.length != 5) return false;
            s1 = eq[1]; s2 = eq[2]; s3 = eq[3]; s4 = eq[4];
        } else {
            return false;
        }

        if (!isArmorStack(s1)) s1 = null;
        if (!isArmorStack(s2)) s2 = null;
        if (!isArmorStack(s3)) s3 = null;
        if (!isArmorStack(s4)) s4 = null;

        boolean auditing = Vulkan.audit();
        if (s4 == null && s3 == null && s2 == null && s1 == null) {
            if (auditing) {
                for (int slot = 0; slot < 4; ++slot) {
                    if (isArmorStack(entity.func_82169_q(slot)))
                        throw new AssertionError("Armor empty-skip diverged on slot " + slot);
                }
                ++fastAudited;
            }
            ++emptySkips;
            return true;
        }

        if (customItemsActive() || shadersActive() || emissiveActive()) return false;
        if ((s4 != null && s4.func_77973_b().getClass() != ItemArmor.class)
                || (s3 != null && s3.func_77973_b().getClass() != ItemArmor.class)
                || (s2 != null && s2.func_77973_b().getClass() != ItemArmor.class)
                || (s1 != null && s1.func_77973_b().getClass() != ItemArmor.class)) {
            return false;
        }

        RendererLivingEntity<?> renderer;
        ModelBase rawLeggings, rawArmor;
        float alpha, colorR, colorG, colorB;
        boolean skipGlint;
        try {
            renderer = (RendererLivingEntity<?>) LAYER_RENDERER.invokeExact(layer);
            rawLeggings = (ModelBase) LAYER_LEGGINGS.invokeExact(layer);
            rawArmor = (ModelBase) LAYER_ARMOR.invokeExact(layer);
            alpha = (float) LAYER_ALPHA.invokeExact(layer);
            colorR = (float) LAYER_R.invokeExact(layer);
            colorG = (float) LAYER_G.invokeExact(layer);
            colorB = (float) LAYER_B.invokeExact(layer);
            skipGlint = (boolean) LAYER_SKIP_GLINT.invokeExact(layer);
        } catch (Throwable e) {
            return false;
        }
        if (renderer == null || rawLeggings == null || rawArmor == null) return false;
        Class<?> legCls = rawLeggings.getClass(), armCls = rawArmor.getClass();
        if ((armCls != ModelBiped.class && armCls != ModelArmorStandArmor.class) || legCls != armCls) {
            return false;
        }
        ModelBiped modelArmor = (ModelBiped) rawArmor;
        ModelBiped modelLeggings = (ModelBiped) rawLeggings;
        ModelBase mainModel = renderer.func_177087_b();
        if (mainModel == null) return false;

        boolean needArmor = (s4 != null || s3 != null || s1 != null);
        boolean needLegs = (s2 != null);
        if (needArmor) {
            modelArmor.func_178686_a(mainModel);
            modelArmor.func_78087_a(limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale, entity);
        }
        if (needLegs) {
            modelLeggings.func_178686_a(mainModel);
            if (needArmor) {
                copyPartTransform(modelArmor.field_78115_e, modelLeggings.field_78115_e);
                copyPartTransform(modelArmor.field_178721_j, modelLeggings.field_178721_j);
                copyPartTransform(modelArmor.field_178722_k, modelLeggings.field_178722_k);
                if (auditing) {
                    int bx = Float.floatToRawIntBits(modelLeggings.field_78115_e.field_78795_f);
                    int by = Float.floatToRawIntBits(modelLeggings.field_78115_e.field_78796_g);
                    int rx = Float.floatToRawIntBits(modelLeggings.field_178721_j.field_78795_f);
                    int lx = Float.floatToRawIntBits(modelLeggings.field_178722_k.field_78795_f);
                    modelLeggings.func_78087_a(limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale, entity);
                    if (bx != Float.floatToRawIntBits(modelLeggings.field_78115_e.field_78795_f)
                            || by != Float.floatToRawIntBits(modelLeggings.field_78115_e.field_78796_g)
                            || rx != Float.floatToRawIntBits(modelLeggings.field_178721_j.field_78795_f)
                            || lx != Float.floatToRawIntBits(modelLeggings.field_178722_k.field_78795_f)) {
                        throw new AssertionError("Armor leggings pose copy diverged");
                    }
                    ++fastAudited;
                }
            } else {
                modelLeggings.func_78087_a(limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale, entity);
            }
        }

        boolean isChild = needArmor ? modelArmor.field_78091_s : modelLeggings.field_78091_s;
        if (!isChild) {
            GlStateManager.func_179094_E();
            if (Vulkan.crouched(entity)) {
                GlStateManager.func_179109_b(0.0F, 0.2F, 0.0F);
            }
        }

        ResourceLocation lastTex = null;
        boolean colorAtBase = false;
        for (int slot = 4; slot >= 1; --slot) {
            ItemStack stack = slot == 4 ? s4 : slot == 3 ? s3 : slot == 2 ? s2 : s1;
            if (stack == null) continue;
            ItemArmor item = (ItemArmor) stack.func_77973_b();
            ModelBiped model = slot == 2 ? modelLeggings : modelArmor;
            int texLayer = slot == 2 ? 2 : 1;

            ResourceLocation baseTex = texture(item, texLayer, false);
            if (auditing) {
                if (ForgeHooksClient.getArmorModel(entity, stack, slot, model) != model)
                    throw new AssertionError("Stock ItemArmor returned custom armor model");
                String expected = texturePath(item, texLayer, false);
                String forged = ForgeHooksClient.getArmorTexture(entity, stack, expected, texLayer, null);
                if (!expected.equals(forged))
                    throw new AssertionError("Armor fast texture diverged: " + expected + " vs " + forged);
                ++fastAudited;
            }
            if (baseTex != lastTex) {
                renderer.func_110776_a(baseTex);
                lastTex = baseTex;
            }

            if (item.func_82812_d() == ItemArmor.ArmorMaterial.LEATHER) {
                int rgb = dye(item, stack);
                if (auditing && rgb != item.func_82814_b(stack))
                    throw new AssertionError("Armor fast dye color diverged");
                float r = ((rgb >> 16) & 255) / 255.0F;
                float g = ((rgb >> 8) & 255) / 255.0F;
                float b = (rgb & 255) / 255.0F;
                GlStateManager.func_179131_c(colorR * r, colorG * g, colorB * b, alpha);
                renderSlotParts(model, slot, scale, isChild);

                ResourceLocation overlayTex = texture(item, texLayer, true);
                if (auditing) {
                    String expected = texturePath(item, texLayer, true);
                    String forged = ForgeHooksClient.getArmorTexture(entity, stack, expected, texLayer, "overlay");
                    if (!expected.equals(forged))
                        throw new AssertionError("Armor fast overlay diverged: " + expected + " vs " + forged);
                }
                renderer.func_110776_a(overlayTex);
                lastTex = overlayTex;
                GlStateManager.func_179131_c(colorR, colorG, colorB, alpha);
                colorAtBase = true;
                renderSlotParts(model, slot, scale, isChild);
            } else {
                if (!colorAtBase) {
                    GlStateManager.func_179131_c(colorR, colorG, colorB, alpha);
                    colorAtBase = true;
                }
                renderSlotParts(model, slot, scale, isChild);
            }

            if (!skipGlint && stack.func_77962_s()) {
                renderSlotGlint(renderer, entity, model, slot, partialTicks, scale, isChild);
                lastTex = null;
                colorAtBase = false;
            }
            ++fastSlots;
        }

        if (!isChild) {
            GlStateManager.func_179121_F();
        }
        ++fastLayers;
        return true;
    }

    private static void copyPartTransform(ModelRenderer src, ModelRenderer dst) {
        dst.field_78795_f = src.field_78795_f;
        dst.field_78796_g = src.field_78796_g;
        dst.field_78808_h = src.field_78808_h;
        dst.field_78800_c = src.field_78800_c;
        dst.field_78797_d = src.field_78797_d;
        dst.field_78798_e = src.field_78798_e;
    }

    private static void renderPart(ModelRenderer part, float scale) {
        part.field_78806_j = true;
        part.func_78785_a(scale);
    }

    private static void renderSlotParts(ModelBiped m, int slot, float scale, boolean isChild) {
        if (!isChild) {
            switch (slot) {
                case 4:
                    renderPart(m.field_78116_c, scale);
                    renderPart(m.field_178720_f, scale);
                    break;
                case 3:
                    renderPart(m.field_78115_e, scale);
                    renderPart(m.field_178723_h, scale);
                    renderPart(m.field_178724_i, scale);
                    break;
                case 2:
                    renderPart(m.field_78115_e, scale);
                    renderPart(m.field_178721_j, scale);
                    renderPart(m.field_178722_k, scale);
                    break;
                case 1:
                    renderPart(m.field_178721_j, scale);
                    renderPart(m.field_178722_k, scale);
                    break;
                default:
                    break;
            }
            return;
        }
        if (slot == 4) {
            GlStateManager.func_179094_E();
            GlStateManager.func_179152_a(0.75F, 0.75F, 0.75F);
            GlStateManager.func_179109_b(0.0F, 16.0F * scale, 0.0F);
            renderPart(m.field_78116_c, scale);
            GlStateManager.func_179121_F();
            GlStateManager.func_179094_E();
            GlStateManager.func_179152_a(0.5F, 0.5F, 0.5F);
            GlStateManager.func_179109_b(0.0F, 24.0F * scale, 0.0F);
            renderPart(m.field_178720_f, scale);
            GlStateManager.func_179121_F();
            return;
        }
        GlStateManager.func_179094_E();
        GlStateManager.func_179152_a(0.5F, 0.5F, 0.5F);
        GlStateManager.func_179109_b(0.0F, 24.0F * scale, 0.0F);
        if (slot == 3) {
            renderPart(m.field_78115_e, scale);
            renderPart(m.field_178723_h, scale);
            renderPart(m.field_178724_i, scale);
        } else if (slot == 2) {
            renderPart(m.field_78115_e, scale);
            renderPart(m.field_178721_j, scale);
            renderPart(m.field_178722_k, scale);
        } else if (slot == 1) {
            renderPart(m.field_178721_j, scale);
            renderPart(m.field_178722_k, scale);
        }
        GlStateManager.func_179121_F();
    }

    private static void renderSlotGlint(RendererLivingEntity<?> renderer, EntityLivingBase entity,
                                        ModelBiped model, int slot, float partialTicks, float scale, boolean isChild) {
        float f = (float) entity.field_70173_aa + partialTicks;
        renderer.func_110776_a(GLINT_TEX);
        GlStateManager.func_179147_l();
        GlStateManager.func_179143_c(514);
        GlStateManager.func_179132_a(false);
        GlStateManager.func_179131_c(0.5F, 0.5F, 0.5F, 1.0F);
        for (int i = 0; i < 2; ++i) {
            GlStateManager.func_179140_f();
            GlStateManager.func_179112_b(768, 1);
            float f2 = 0.76F;
            GlStateManager.func_179131_c(0.5F * f2, 0.25F * f2, 0.8F * f2, 1.0F);
            GlStateManager.func_179128_n(5890);
            GlStateManager.func_179096_D();
            float f3 = 0.33333334F;
            GlStateManager.func_179152_a(f3, f3, f3);
            GlStateManager.func_179114_b(30.0F - (float) i * 60.0F, 0.0F, 0.0F, 1.0F);
            GlStateManager.func_179109_b(0.0F, f * (0.001F + (float) i * 0.003F) * 20.0F, 0.0F);
            GlStateManager.func_179128_n(5888);
            renderSlotParts(model, slot, scale, isChild);
        }
        GlStateManager.func_179128_n(5890);
        GlStateManager.func_179096_D();
        GlStateManager.func_179128_n(5888);
        GlStateManager.func_179145_e();
        GlStateManager.func_179132_a(true);
        GlStateManager.func_179143_c(515);
        GlStateManager.func_179084_k();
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

    private static int spread(Object key) {
        int h = System.identityHashCode(key);
        return h ^ (h >>> 16);
    }

    /** Open addressing by identity. Entries are never removed between clears, so a probe ends at the first gap. */
    private static ResourceLocation texture(ItemArmor item, int layer, boolean overlay) {
        int mask = TEXTURES.length - 1, i = spread(item) & mask;
        Textures found = TEXTURES[i];
        while (found != null && found.item != item) found = TEXTURES[i = (i + 1) & mask];
        int name = (layer == 2 ? 2 : 0) + (overlay ? 1 : 0);
        if (found != null && found.names[name] != null) {
            ++resourceHits;
            return found.names[name];
        }
        ++resourceMisses;
        String path = formatPath(item, layer, overlay ? "overlay" : null);
        ResourceLocation location = intern(path);
        if (found == null) {
            // Past the limit the name is still interned. Only the lookup by item is lost.
            if (textureCount >= TEXTURE_LIMIT) return location;
            TEXTURES[i] = found = new Textures(item);
            ++textureCount;
        }
        found.names[name] = location;
        found.paths[name] = path;
        return location;
    }

    private static String texturePath(ItemArmor item, int layer, boolean overlay) {
        int mask = TEXTURES.length - 1, i = spread(item) & mask;
        Textures found = TEXTURES[i];
        while (found != null && found.item != item) found = TEXTURES[i = (i + 1) & mask];
        int name = (layer == 2 ? 2 : 0) + (overlay ? 1 : 0);
        if (found != null && found.paths[name] != null) return found.paths[name];
        return formatPath(item, layer, overlay ? "overlay" : null);
    }

    private static int dye(ItemArmor item, ItemStack stack) {
        NBTTagCompound tag = stack.func_77978_p();
        int base = (spread(stack) & (CACHE.length / WAYS - 1)) * WAYS, slot = -1;
        for (int k = 0; k < WAYS; ++k) {
            Entry entry = CACHE[base + k];
            if (entry == null) {
                if (slot < 0) slot = base + k;
            } else if (entry.matches(stack, item, tag)) {
                ++colorHits;
                return entry.color;
            } else {
                ItemStack owner = entry.stackRef.get();
                // A collected stack, or this stack with an older tag, gives up its place first.
                if (owner == null || owner == stack) slot = base + k;
            }
        }
        ++colorMisses;
        int color = item.func_82814_b(stack);
        if (slot < 0) slot = base + (victim++ & (WAYS - 1));
        CACHE[slot] = new Entry(stack, item, tag, color);
        return color;
    }

    static ResourceLocation resource(LayerArmorBase<?> layer, Entity entity, ItemStack stack, int slot, String type) {
        if (DISABLED || !Vulkan.active() || stack == null || customItemsActive()) return null;
        if (type != null && !"overlay".equals(type)) return null;
        Item raw = stack.func_77973_b();
        if (raw == null || raw.getClass() != ItemArmor.class) return null;
        ItemArmor item = (ItemArmor) raw;
        int normalized = slot == 2 ? 2 : 1;
        ResourceLocation result = texture(item, normalized, type != null);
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
        int value = dye(item, stack);
        if (Vulkan.audit() && value != item.func_82814_b(stack))
            throw new AssertionError("Armor dye color diverged");
        return value;
    }

    static long colorMisses() { return colorMisses; }
    static long resourceMisses() { return resourceMisses; }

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
        Arrays.fill(TEXTURES, null);
        textureCount = 0;
        LOCATIONS.clear();
        layerDepth = 0;
        layerActive = false;
        activeEntity = null;
        seen0 = seen1 = null;
        auditModel = null;
    }

    static long emptySkips() { return emptySkips; }
    static long fastLayers() { return fastLayers; }
    static long fastSlots() { return fastSlots; }

    static void report() {
        if (resourceHits + resourceMisses + colorHits + colorMisses + angleSkips + emptySkips + fastLayers != 0)
            System.out.println("[Native Terrain] armor cache hits=" + resourceHits + " misses=" + resourceMisses
                    + " dyeHits=" + colorHits + " dyeMisses=" + colorMisses + " angleSkips=" + angleSkips
                    + " fastLayers=" + fastLayers + " fastSlots=" + fastSlots + " emptySkips=" + emptySkips
                    + (angleAudit + fastAudited != 0 ? " audited=" + angleAudit + "/" + fastAudited : ""));
        resourceHits = resourceMisses = colorHits = colorMisses = angleSkips = angleAudit = 0;
        emptySkips = fastLayers = fastSlots = fastAudited = 0;
    }
}
