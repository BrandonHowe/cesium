package terrain.vulkan;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.model.ModelBiped;
import net.minecraft.client.renderer.culling.ClippingHelper;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.layers.LayerArmorBase;
import net.minecraft.client.renderer.entity.layers.LayerBipedArmor;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.item.ItemArmor;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.event.RenderLivingEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.Event;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.IEventListener;
import net.minecraftforge.fml.common.eventhandler.ListenerList;

/** Unit tests for entity rendering helpers: Labels, Events, Holograms, Armor. */
public final class EntityRenderTest {
    private static final class DummyArmor extends ItemArmor {
        DummyArmor() { super(ArmorMaterial.DIAMOND, 3, 0); }
    }

    private static final class CustomBiped extends ModelBiped {
        CustomBiped() { super(1.0F); }
    }

    private static final class CustomArmorLayer extends LayerArmorBase<ModelBiped> {
        CustomArmorLayer() { super(null); }
        @Override protected void func_177177_a() {}
        @Override protected void func_177179_a(ModelBiped model, int slot) {}
    }

    private static final class StubEntity extends Entity {
        StubEntity(double x, double y, double z, AxisAlignedBB box) {
            super(null);
            field_70165_t = x;
            field_70163_u = y;
            field_70161_v = z;
            func_174826_a(box);
        }
        @Override public boolean func_70112_a(double distanceSq) {
            double d = func_174813_aQ().func_72320_b() * 4.0D;
            if (Double.isNaN(d) || d == 0.0D) d = 4.0D;
            d *= 64.0D;
            return distanceSq < d * d;
        }
        @Override protected void func_70088_a() {}
        @Override protected void func_70037_a(NBTTagCompound tag) {}
        @Override protected void func_70014_b(NBTTagCompound tag) {}
    }

    private static final class BoxRecorder extends ClippingHelper {
        double minX, minY, minZ, maxX, maxY, maxZ;
        boolean result;
        int calls;

        @Override public boolean func_78553_b(double x0, double y0, double z0, double x1, double y1, double z1) {
            minX = x0; minY = y0; minZ = z0;
            maxX = x1; maxY = y1; maxZ = z1;
            ++calls;
            return result;
        }
    }

    private static Field vulkanOwner() throws Exception {
        Field f = Vulkan.class.getDeclaredField("owner");
        f.setAccessible(true);
        return f;
    }

    private static void testLabels() {
        if (Labels.LIMIT != 2048) throw new AssertionError("Expected Labels.LIMIT == 2048");
        // Exhaustively validate 128-entry LUT against reference logic.
        for (int c = 0; c < 512; ++c) {
            String code = "\u00a7" + (char) c + "abc";
            boolean expectedCode = "0123456789abcdeflor".indexOf(Character.toLowerCase((char) c)) >= 0;
            if (Labels.stable(code) != expectedCode)
                throw new AssertionError("Format LUT mismatch for char " + c);
            if (c != '\u00a7') {
                String plain = "a" + (char) c + "b";
                boolean expectedPlain = !Character.isISOControl((char) c);
                if (Labels.stable(plain) != expectedPlain)
                    throw new AssertionError("Control check mismatch for char " + c);
            }
        }
        if (Labels.stable("trailing\u00a7")) throw new AssertionError("Trailing section sign must be unstable");

        Labels.clear();
        // Negative-cache sentinel tests.
        String obfuscated = "\u00a7kMagic";
        if (Labels.resolve(obfuscated, null, 50) != null) throw new AssertionError("§k must not cache");
        if (!Labels.isCachedNegative(obfuscated)) throw new AssertionError("§k must be negatively cached");
        if (Labels.resolve(obfuscated, null, 50) != null) throw new AssertionError("Repeat §k must return null");
        if (Labels.validCount() != 0 || Labels.negativeCount() != 1)
            throw new AssertionError("Unexpected label counts after negative cache");

        // Positive cache + 1-entry memo + LRU eviction above 2048.
        Labels.Label first = Labels.resolve("Label-0", null, 42);
        if (first == null || first.width != 42 || !first.valid) throw new AssertionError("Missing cached label");
        if (Labels.resolve("Label-0", null, 99) != first) throw new AssertionError("1-entry memo miss");
        for (int i = 1; i < Labels.LIMIT; ++i) {
            Labels.Label next = Labels.resolve("Label-" + i, null, 10 + (i & 31));
            if (next == null || !next.valid) throw new AssertionError("Failed inserting label " + i);
        }
        if (Labels.validCount() != Labels.LIMIT)
            throw new AssertionError("Expected full valid cache: " + Labels.validCount());
        // Insert one more to force eviction of "Label-0".
        Labels.Label overflow = Labels.resolve("Label-overflow", null, 77);
        if (overflow == null || !overflow.valid || first.valid)
            throw new AssertionError("Eviction did not invalidate eldest label");
        if (Labels.validCount() != Labels.LIMIT)
            throw new AssertionError("Valid count drifted after eviction: " + Labels.validCount());
        if (overflow.dim.id != first.dim.id)
            throw new AssertionError("Evicted label mesh ID was not reused");

        // Multi-atlas plate eligibility checks
        Labels.Label multi = Labels.resolve("Multi-Atlas", null, 40);
        multi.dim.draws = 2;
        multi.dim.x = -20;
        multi.dim.y = 0;
        multi.bright.draws = 3;
        multi.bright.x = -20;
        multi.bright.y = 0;
        if (Labels.canReplayPlate(multi, 20, 0))
            throw new AssertionError("Multi-draw label must not qualify as singlePlate");
        if (!Labels.canReplayMultiPlate(multi, 20, 0))
            throw new AssertionError("Valid multi-draw label must qualify for multiPlate");
        if (Labels.canReplayMultiPlate(multi, 20, -10))
            throw new AssertionError("Y-offset mismatch must reject multiPlate");
        multi.bright.draws = Labels.ATLASES + 1;
        if (Labels.canReplayMultiPlate(multi, 20, 0))
            throw new AssertionError("Overflowed atlas count must reject multiPlate");
        if (Labels.canReplayMultiPlate(Labels.UNCACHEABLE, 20, 0))
            throw new AssertionError("UNCACHEABLE sentinel must reject multiPlate");
        if (!Labels.isCachedNegative(obfuscated))
            throw new AssertionError("Negative entry was unexpectedly evicted by valid insertion");

        Labels.clear();
        if (Labels.isCurrent(overflow) || Labels.validCount() != 0 || Labels.negativeCount() != 0)
            throw new AssertionError("Labels.clear() did not invalidate old entries");
    }

    private static void testEvents() throws Exception {
        Events.resetLatch();
        Events.beginFrame();
        for (int kind = 0; kind < 4; ++kind) {
            if (!Events.idle(kind)) throw new AssertionError("Expected idle event kind " + kind);
        }
        if (!Events.allLivingIdle()) throw new AssertionError("Expected allLivingIdle()");
        if (Events.postLivingPre(null, null, 0, 0, 0)
                || Events.postLivingPost(null, null, 0, 0, 0)
                || Events.postSpecialsPre(null, null, 0, 0, 0)
                || Events.postSpecialsPost(null, null, 0, 0, 0)) {
            throw new AssertionError("Idle event post returned true");
        }

        Field busField = MinecraftForge.EVENT_BUS.getClass().getDeclaredField("busID");
        busField.setAccessible(true);
        int busId = busField.getInt(MinecraftForge.EVENT_BUS);
        ListenerList preList = new RenderLivingEvent.Pre<>(null, null, 0, 0, 0).getListenerList();
        ListenerList postList = new RenderLivingEvent.Post<>(null, null, 0, 0, 0).getListenerList();
        final AtomicInteger calls = new AtomicInteger();
        IEventListener listener = new IEventListener() {
            @Override public void invoke(Event event) {
                calls.incrementAndGet();
                if (event.isCancelable()) event.setCanceled(true);
            }
        };
        preList.register(busId, EventPriority.NORMAL, listener);
        try {
            Events.beginFrame();
            if (Events.idle(Events.LIVING_PRE)) throw new AssertionError("Registered Pre listener not latched");
            if (Events.allLivingIdle()) throw new AssertionError("allLivingIdle() must be false with Pre listener");
            if (preList != postList && (!Events.idle(Events.LIVING_POST)
                    || !Events.idle(Events.SPECIALS_PRE) || !Events.idle(Events.SPECIALS_POST))) {
                throw new AssertionError("Unrelated event kinds should remain idle");
            }
            boolean canceled = Events.postLivingPre(null, null, 1, 2, 3);
            if (calls.get() != 1) throw new AssertionError("Pre listener was not invoked");
            if (preList != postList && !canceled) throw new AssertionError("Cancelable Pre event did not cancel");
        } finally {
            preList.unregister(busId, listener);
        }
        Events.beginFrame();
        if (!Events.idle(Events.LIVING_PRE) || !Events.allLivingIdle())
            throw new AssertionError("Unregistered listener did not restore idle state");
    }

    private static void testHolograms() throws Exception {
        if (!Holograms.inLabelRange(0.0, 64.0F) || !Holograms.inLabelRange(4095.9, 64.0F))
            throw new AssertionError("In-range label rejected");
        if (Holograms.inLabelRange(4096.0, 64.0F))
            throw new AssertionError("Strict < NAME_TAG_RANGE^2 violated at boundary");
        if (!Holograms.inLabelRange(4096.0, 128.0F) || Holograms.inLabelRange(4096.1, 128.0F))
            throw new AssertionError("64*64 cap mismatch when Forge range > 64");
        if (!Holograms.inLabelRange(1023.9, 32.0F) || Holograms.inLabelRange(1024.0, 32.0F))
            throw new AssertionError("Custom Forge range < 64 mismatch");
        if (Holograms.labelOffsetY("deadmau5") != -10 || Holograms.labelOffsetY("Steve") != 0)
            throw new AssertionError("deadmau5 offset mismatch");
        if (Holograms.nameTagRange(false) != 64.0F || Holograms.nameTagRange(true) != 32.0F)
            throw new AssertionError("Default NAME_TAG_RANGE mismatch");

        BoxRecorder clip = new BoxRecorder();
        Frustum frustum = new Frustum(clip);
        frustum.func_78547_a(10.0, 20.0, 30.0);
        // Zero-size box (marker armor stand) must expand to [pos-2, pos+2] without allocating AxisAlignedBB.
        StubEntity marker = new StubEntity(15.0, 25.0, 35.0, new AxisAlignedBB(15.0, 25.0, 35.0, 15.0, 25.0, 35.0));
        if (Holograms.shouldRender(marker, frustum, 10.0, 20.0, 30.0) != -1)
            throw new AssertionError("shouldRender must fall through when Vulkan is inactive");

        Field owner = vulkanOwner();
        Object prev = owner.get(null);
        owner.set(null, Thread.currentThread());
        try {
            clip.result = true;
            int visible = Holograms.shouldRender(marker, frustum, 10.0, 20.0, 30.0);
            if (visible != 1 || clip.calls != 1)
                throw new AssertionError("Zero-size frustum fast path failed");
            if (clip.minX != 3.0 || clip.minY != 3.0 || clip.minZ != 3.0
                    || clip.maxX != 7.0 || clip.maxY != 7.0 || clip.maxZ != 7.0)
                throw new AssertionError("Zero-size box expansion mismatch");
            clip.result = false;
            if (Holograms.shouldRender(marker, frustum, 10.0, 20.0, 30.0) != 0)
                throw new AssertionError("Culled marker should return 0");
        } finally {
            owner.set(null, prev);
        }
    }

    private static void testArmor() throws Exception {
        ItemArmor leatherHelm = new ItemArmor(ItemArmor.ArmorMaterial.LEATHER, 0, 0);
        ItemArmor diamondLegs = new ItemArmor(ItemArmor.ArmorMaterial.DIAMOND, 3, 2);
        DummyArmor customArmor = new DummyArmor();

        if (!Armor.formatPath(leatherHelm, 1, null).equals("minecraft:textures/models/armor/leather_layer_1.png")
                || !Armor.formatPath(leatherHelm, 1, "overlay")
                        .equals("minecraft:textures/models/armor/leather_layer_1_overlay.png")
                || !Armor.formatPath(diamondLegs, 2, null)
                        .equals("minecraft:textures/models/armor/diamond_layer_2.png")) {
            throw new AssertionError("Armor path formatting mismatch");
        }

        Field owner = vulkanOwner();
        Object prev = owner.get(null);
        owner.set(null, Thread.currentThread());
        Armor.clear();
        try {
            ItemStack leatherStack = new ItemStack(leatherHelm);
            ItemStack diamondStack = new ItemStack(diamondLegs);
            ItemStack customStack = new ItemStack(customArmor);

            ResourceLocation base1 = Armor.resource(null, null, leatherStack, 1, null);
            ResourceLocation base2 = Armor.resource(null, null, leatherStack, 1, null);
            ResourceLocation ov1 = Armor.resource(null, null, leatherStack, 1, "overlay");
            if (base1 == null || base1 != base2 || ov1 == null
                    || !base1.equals(new ResourceLocation("minecraft:textures/models/armor/leather_layer_1.png"))
                    || !ov1.equals(new ResourceLocation("minecraft:textures/models/armor/leather_layer_1_overlay.png"))) {
                throw new AssertionError("Armor resource cache mismatch");
            }
            if (Armor.resource(null, null, customStack, 1, null) != null)
                throw new AssertionError("ItemArmor subclass must bypass cache");

            // Default leather dye color and custom dyed NBT color.
            if (Armor.color(leatherHelm, leatherStack) != 10511680)
                throw new AssertionError("Default leather dye color mismatch");
            NBTTagCompound tag = new NBTTagCompound();
            NBTTagCompound display = new NBTTagCompound();
            display.func_74768_a("color", 0x112233);
            tag.func_74782_a("display", display);
            leatherStack.func_77982_d(tag);
            if (Armor.color(leatherHelm, leatherStack) != 0x112233)
                throw new AssertionError("Updated leather NBT dye color not picked up");
            if (Armor.color(diamondLegs, diamondStack) != -1)
                throw new AssertionError("Non-leather dye color must be -1");

            // ModelBiped rotation memo within a single stock LayerBipedArmor call.
            LayerBipedArmor stockLayer = new LayerBipedArmor(null);
            CustomArmorLayer customLayer = new CustomArmorLayer();
            ModelBiped modelArmor = new ModelBiped(1.0F);
            ModelBiped modelLegs = new ModelBiped(0.5F);
            CustomBiped customModel = new CustomBiped();
            Entity dummyEntity = new StubEntity(0, 0, 0, new AxisAlignedBB(0, 0, 0, 1, 2, 1));

            Armor.beginLayer(stockLayer, dummyEntity, 1.0F, 0.5F, 12.0F, 30.0F, -10.0F, 0.0625F);
            try {
                if (Armor.skipAngles(modelArmor, 1.0F, 0.5F, 12.0F, 30.0F, -10.0F, 0.0625F, dummyEntity))
                    throw new AssertionError("First helmet angle call must not skip");
                if (!Armor.skipAngles(modelArmor, 1.0F, 0.5F, 12.0F, 30.0F, -10.0F, 0.0625F, dummyEntity))
                    throw new AssertionError("Second modelArmor call (chestplate) should skip");
                if (Armor.skipAngles(modelLegs, 1.0F, 0.5F, 12.0F, 30.0F, -10.0F, 0.0625F, dummyEntity))
                    throw new AssertionError("First leggings call must not skip");
                if (!Armor.skipAngles(modelLegs, 1.0F, 0.5F, 12.0F, 30.0F, -10.0F, 0.0625F, dummyEntity))
                    throw new AssertionError("Repeat leggings call (glint/overlay) should skip");
                if (!Armor.skipAngles(modelArmor, 1.0F, 0.5F, 12.0F, 30.0F, -10.0F, 0.0625F, dummyEntity))
                    throw new AssertionError("Boots call sharing modelArmor should skip");
                if (Armor.skipAngles(customModel, 1.0F, 0.5F, 12.0F, 30.0F, -10.0F, 0.0625F, dummyEntity))
                    throw new AssertionError("ModelBiped subclass must never skip");
                modelArmor.field_78117_n = true;
                if (Armor.skipAngles(modelArmor, 1.0F, 0.5F, 12.0F, 30.0F, -10.0F, 0.0625F, dummyEntity))
                    throw new AssertionError("Changed model state must recompute angles");
            } finally {
                Armor.endLayer();
            }
            if (Armor.skipAngles(modelArmor, 1.0F, 0.5F, 12.0F, 30.0F, -10.0F, 0.0625F, dummyEntity))
                throw new AssertionError("Must not skip outside LayerArmorBase.doRenderLayer");

            Armor.beginLayer(customLayer, dummyEntity, 1.0F, 0.5F, 12.0F, 30.0F, -10.0F, 0.0625F);
            try {
                if (Armor.skipAngles(modelArmor, 1.0F, 0.5F, 12.0F, 30.0F, -10.0F, 0.0625F, dummyEntity)
                        || Armor.skipAngles(modelArmor, 1.0F, 0.5F, 12.0F, 30.0F, -10.0F, 0.0625F, dummyEntity)) {
                    throw new AssertionError("Custom LayerArmorBase subclass must never skip");
                }
            } finally {
                Armor.endLayer();
            }
        } finally {
            Armor.clear();
            owner.set(null, prev);
        }
    }

    private static void testNamesAndEntityLight() throws Exception {
        // Two-way Names cache: two entities whose entityIds collide mod 4096 must not thrash
        Names.clear();
        if (!Names.stock(EntityArmorStand.class))
            throw new AssertionError("EntityArmorStand must be recognized as stock display name");
        StubEntity entA = new StubEntity(0, 0, 0, new AxisAlignedBB(0, 0, 0, 1, 2, 1));
        StubEntity entB = new StubEntity(0, 0, 0, new AxisAlignedBB(0, 0, 0, 1, 2, 1));
        entA.func_145769_d(42);
        entB.func_145769_d(42 + 4096);
        String nameA = "\u00a76Hypixel Top #1";
        String nameB = "\u00a7bHypixel Top #2";
        Names eA1 = Names.entry(entA, nameA);
        Names eB1 = Names.entry(entB, nameB);
        if (eA1 == null || eB1 == null
                || !"\u00a76Hypixel Top #1\u00a7r".equals(eA1.formatted)
                || !"\u00a7bHypixel Top #2\u00a7r".equals(eB1.formatted)) {
            throw new AssertionError("Names.entry formatted mismatch");
        }
        if (Names.entry(entA, nameA) != eA1 || Names.entry(entB, nameB) != eB1) {
            throw new AssertionError("2-way Names cache thrashed colliding entityIds mod 4096");
        }
        Names.clear();

        // EntityLight.packPos injectivity across negative/positive coords and Y [0..255]
        int[][] coords = {
            {0, 0, 0}, {1, 0, 0}, {-1, 0, 0}, {0, 255, 0},
            {-33554432, 0, -33554432}, {33554431, 255, 33554431},
            {-123456, 64, 654321}, {123456, 65, -654321}
        };
        long[] packed = new long[coords.length];
        for (int i = 0; i < coords.length; ++i) {
            packed[i] = EntityLight.packPos(coords[i][0], coords[i][1], coords[i][2]);
            int slot = EntityLight.posSlot(coords[i][0], coords[i][1], coords[i][2]);
            if (slot < 0 || slot >= 1024) throw new AssertionError("EntityLight.posSlot out of bounds: " + slot);
            for (int j = 0; j < i; ++j) {
                if (packed[i] == packed[j]) throw new AssertionError("EntityLight.packPos collision between " + i + " and " + j);
            }
        }
        EntityLight.clear();
    }

    public static void run() throws Exception {
        testLabels();
        testEvents();
        testHolograms();
        testNamesAndEntityLight();
        testArmor();
        System.out.println("PASS entity rendering tests (Labels, Events, Holograms, Names, EntityLight, Armor)");
    }

    private EntityRenderTest() {}
}
