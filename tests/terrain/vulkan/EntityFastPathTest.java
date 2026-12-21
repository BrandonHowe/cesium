package terrain.vulkan;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.culling.ClippingHelper;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.model.ModelBiped;
import net.minecraft.client.renderer.entity.layers.LayerArmorBase;
import net.minecraft.client.renderer.entity.layers.LayerBipedArmor;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemArmor;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.tileentity.TileEntityChest;
import net.minecraft.tileentity.TileEntityEndPortal;
import net.minecraft.tileentity.TileEntityPiston;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ClassInheritanceMultiMap;
import net.minecraft.world.chunk.Chunk;
import terrain.client.SectionEntry;

/**
 * Runtime unit tests for entity fast paths:
 * - EntityCull section-inside & section-outside frustum classification,
 *   named-entity JNI bypass, wall-occlusion preservation, and outside fast-drop
 * - Armor.hasNoArmor on empty, skull-only, and armored stands
 * - Players.belowNameLabel caching & identity stability
 * - EntityLight.entityBlockLoaded zero-allocation rounding
 */
public final class EntityFastPathTest {
    private static Field vulkanOwner() throws Exception {
        Field f = Vulkan.class.getDeclaredField("owner");
        f.setAccessible(true);
        return f;
    }

    private static Object allocate(Class<?> type) throws Exception {
        Class<?> unsafe = Class.forName("sun.misc.Unsafe");
        Field f = unsafe.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return unsafe.getMethod("allocateInstance", Class.class).invoke(f.get(null), type);
    }

    private static final class CustomArmorLayer extends LayerArmorBase<ModelBiped> {
        CustomArmorLayer() { super(null); }
        @Override protected void func_177177_a() {}
        @Override protected void func_177179_a(ModelBiped model, int slot) {}
    }

    private static final class StubSection implements SectionEntry {
        final RenderChunk chunk;
        StubSection(RenderChunk chunk) { this.chunk = chunk; }
        @Override public RenderChunk nt$section() { return chunk; }
    }

    private static final class StubRenderChunk extends RenderChunk {
        private final BlockPos pos;
        private final CompiledChunk compiled;
        StubRenderChunk(BlockPos pos, CompiledChunk compiled) {
            super(null, null, pos, 0);
            this.pos = pos;
            this.compiled = compiled;
        }
        @Override public BlockPos func_178568_j() { return pos; }
        @Override public CompiledChunk func_178571_g() { return compiled; }
    }

    private static final class StubCompiled extends CompiledChunk {
        private final List<TileEntity> tiles;
        StubCompiled(List<TileEntity> tiles) { this.tiles = tiles; }
        @Override public List<TileEntity> func_178485_b() { return tiles; }
    }

    private static final class StubChunk extends Chunk {
        private final ClassInheritanceMultiMap<Entity>[] lists;
        @SuppressWarnings("unchecked")
        StubChunk(ClassInheritanceMultiMap<Entity> sectionList) {
            super(null, 0, 0);
            this.lists = (ClassInheritanceMultiMap<Entity>[]) new ClassInheritanceMultiMap<?>[16];
            this.lists[4] = sectionList;
        }
        @Override public ClassInheritanceMultiMap<Entity>[] func_177429_s() { return lists; }
    }

    private static final class StubWorld extends WorldClient {
        private final Chunk chunk;
        private BlockPos lastLoadedPos;
        private StubWorld(Chunk chunk) {
            super(null, null, 0, null, null);
            this.chunk = chunk;
        }
        @Override public Chunk func_175726_f(BlockPos pos) { return chunk; }
        @Override public boolean func_175667_e(BlockPos pos) {
            lastLoadedPos = new BlockPos(pos.func_177958_n(), pos.func_177956_o(), pos.func_177952_p());
            return pos.func_177958_n() >= -100;
        }
    }

    private static EntityItem itemAt(double x, double y, double z, String customName) {
        EntityItem item = new EntityItem(null, x, y, z);
        item.field_70142_S = x;
        item.field_70137_T = y;
        item.field_70136_U = z;
        item.func_174826_a(new AxisAlignedBB(x - 0.125, y, z - 0.125, x + 0.125, y + 0.25, z + 0.125));
        if (customName != null) {
            item.func_96094_a(customName);
            item.func_174805_g(true);
        }
        return item;
    }

    private static void testEntityCullSectionFastPaths() throws Exception {
        // Orthographic clip matrix covering [-100, 100]^3 in camera space:
        // x' = x / 100, y' = y / 100, z' = z / 100, w' = 1
        ClippingHelper helper = new ClippingHelper();
        helper.field_78554_d[0] = 0.01f;
        helper.field_78554_d[5] = 0.01f;
        helper.field_78554_d[10] = 0.01f;
        helper.field_78554_d[15] = 1.0f;
        if (!EntityCull.extractFrustumPlanes(helper.field_78554_d))
            throw new AssertionError("Failed to extract ortho frustum planes");

        // Section centered at (8, 8, 8) -> [-0..16] strictly inside [-100..100]
        if (EntityCull.classifySectionBox(8.0f, 8.0f, 8.0f, 4.0f) != EntityCull.SEC_INSIDE)
            throw new AssertionError("Expected SEC_INSIDE for interior section");
        // Section centered at (96, 8, 8) -> [88..104] straddles x=100
        if (EntityCull.classifySectionBox(96.0f, 8.0f, 8.0f, 4.0f) != EntityCull.SEC_INTERSECT)
            throw new AssertionError("Expected SEC_INTERSECT for straddling section");
        // Section centered at (150, 8, 8) -> padded [138..162] strictly outside x=100
        if (EntityCull.classifySectionBox(150.0f, 8.0f, 8.0f, 4.0f) != EntityCull.SEC_OUTSIDE)
            throw new AssertionError("Expected SEC_OUTSIDE for far section");

        Frustum frustum = new Frustum(helper);
        frustum.func_78547_a(0.0D, 64.0D, 0.0D);

        // --- Strictly-inside section test ---
        EntityItem named1 = itemAt(4.0, 66.0, 4.0, "PlayerA");
        EntityItem named2 = itemAt(12.0, 70.0, 12.0, "Hologram1");
        EntityItem unnamed = itemAt(8.0, 66.0, 8.0, null); // MUST still go to native backend for wall occlusion!
        ClassInheritanceMultiMap<Entity> insideMap = new ClassInheritanceMultiMap<>(Entity.class);
        insideMap.add(named1);
        insideMap.add(named2);
        insideMap.add(unnamed);

        StubChunk chunk = (StubChunk) allocate(StubChunk.class);
        @SuppressWarnings("unchecked")
        ClassInheritanceMultiMap<Entity>[] lists = (ClassInheritanceMultiMap<Entity>[]) new ClassInheritanceMultiMap<?>[16];
        lists[4] = insideMap;
        Field lf = StubChunk.class.getDeclaredField("lists");
        lf.setAccessible(true);
        lf.set(chunk, lists);

        StubWorld world = (StubWorld) allocate(StubWorld.class);
        Field cf = StubWorld.class.getDeclaredField("chunk");
        cf.setAccessible(true);
        cf.set(world, chunk);

        StubRenderChunk rc = (StubRenderChunk) allocate(StubRenderChunk.class);
        Field pf = StubRenderChunk.class.getDeclaredField("pos");
        pf.setAccessible(true);
        pf.set(rc, new BlockPos(0, 64, 0));

        final int[] count = new int[1];
        final byte[] flags = new byte[8];
        EntityCull.testBackend = new EntityCull.CullBackend() {
            @Override public void cull(FloatBuffer boxes, ByteBuffer fl, ByteBuffer outVis, int n, float[] vp) {
                count[0] = n;
                for (int i = 0; i < n; ++i) {
                    flags[i] = fl.get(i);
                    // Simulate a wall occluding any entity with FLAG_ALLOW_WALL!
                    outVis.put(i, (fl.get(i) & EntityCull.FLAG_ALLOW_WALL) != 0
                            ? EntityCull.VIS_WALL_OCCLUDED : EntityCull.VIS_VISIBLE);
                }
            }
        };

        try {
            EntityCull.report();
            List<?> kept = EntityCull.prepareEntities(
                    Collections.<Object>singletonList(new StubSection(rc)), world, frustum, null, 0.0F);
            // Only the 1 unnamed entity should be packed & sent to native backend!
            if (count[0] != 1)
                throw new AssertionError("Expected 1 box packed (2 named skipped via SEC_INSIDE), got " + count[0]);
            if (flags[0] != (EntityCull.FLAG_ALLOW_WALL | EntityCull.FLAG_IGNORE_FRUSTUM))
                throw new AssertionError("Expected FLAG_ALLOW_WALL|FLAG_IGNORE_FRUSTUM for inside wall-eligible entity, got " + flags[0]);
            if (EntityCull.sectionInsideSkippedCount() != 2)
                throw new AssertionError("Expected sectionInsideSkipped=2, got " + EntityCull.sectionInsideSkippedCount());
            if (kept.size() != 1) throw new AssertionError("Expected 1 surviving section");
            Iterator<?> it = EntityCull.entityIterator(insideMap);
            List<Object> surv = new ArrayList<>();
            while (it.hasNext()) surv.add(it.next());
            if (!surv.equals(Arrays.<Object>asList(named1, named2)))
                throw new AssertionError("Wall-occluded unnamed entity should be culled, named kept: " + surv);

            // --- Strictly-outside section test (entities + tiles) ---
            EntityItem outsideNormal = itemAt(164.0, 66.0, 4.0, "FarPlayer");
            EntityItem outsideProtected = itemAt(164.0, 66.0, 8.0, null);
            outsideProtected.field_70158_ak = true; // ignoreFrustumCheck -> MUST survive!
            ClassInheritanceMultiMap<Entity> outMap = new ClassInheritanceMultiMap<>(Entity.class);
            outMap.add(outsideNormal);
            outMap.add(outsideProtected);
            lists[4] = outMap;

            StubRenderChunk farRc = (StubRenderChunk) allocate(StubRenderChunk.class);
            pf.set(farRc, new BlockPos(160, 64, 0));
            count[0] = -1; // Verify native cull is NOT even invoked when 0 boxes need JNI!
            EntityCull.prepareEntities(Collections.<Object>singletonList(new StubSection(farRc)),
                    world, frustum, null, 0.0F);
            if (count[0] != -1)
                throw new AssertionError("Expected JNI cull skipped for SEC_OUTSIDE section, got count=" + count[0]);
            Iterator<?> outIt = EntityCull.entityIterator(outMap);
            List<Object> outSurv = new ArrayList<>();
            while (outIt.hasNext()) outSurv.add(outIt.next());
            if (!outSurv.equals(Collections.<Object>singletonList(outsideProtected)))
                throw new AssertionError("Expected only protected entity to survive SEC_OUTSIDE: " + outSurv);

            // Tile SEC_OUTSIDE test: chest and end portal dropped, piston protected!
            TileEntityChest farChest = new TileEntityChest();
            farChest.func_174878_a(new BlockPos(164, 65, 4));
            TileEntityEndPortal farPortal = new TileEntityEndPortal();
            farPortal.func_174878_a(new BlockPos(165, 65, 4));
            TileEntityPiston farPiston = new TileEntityPiston();
            farPiston.func_174878_a(new BlockPos(166, 65, 4));
            List<TileEntity> farTiles = Arrays.<TileEntity>asList(farChest, farPortal, farPiston);
            Field compF = StubRenderChunk.class.getDeclaredField("compiled");
            compF.setAccessible(true);
            compF.set(farRc, new StubCompiled(farTiles));
            count[0] = -1;
            EntityCull.prepareTiles(Collections.<Object>singletonList(new StubSection(farRc)),
                    frustum, null, 0.0F);
            if (count[0] != -1)
                throw new AssertionError("Expected JNI tile cull skipped for SEC_OUTSIDE section");
            Iterator<?> tit = EntityCull.tileIterator(farTiles);
            List<Object> tSurv = new ArrayList<>();
            while (tit.hasNext()) tSurv.add(tit.next());
            if (!tSurv.equals(Collections.<Object>singletonList(farPiston)))
                throw new AssertionError("Expected piston to survive and chest+portal to drop in SEC_OUTSIDE: " + tSurv);
            if (EntityCull.sectionOutsideDroppedCount() != 3)
                throw new AssertionError("Expected 3 outside fast-drops, got " + EntityCull.sectionOutsideDroppedCount());
            EntityCull.finish();
            EntityCull.report();
        } finally {
            EntityCull.testBackend = null;
            EntityCull.finish();
        }
    }

    private static void testArmorEmptyCheck() {
        ItemStack[] playerEmpty = new ItemStack[4];
        if (!Armor.hasNoArmorSlots(playerEmpty, 0)) throw new AssertionError("Empty player armor should skip");

        // Stand wearing only a non-ItemArmor item (e.g. skull) in helmet slot 4 -> still no armor!
        Item nonArmor = new Item();
        ItemStack[] skullOnly = new ItemStack[5];
        skullOnly[4] = new ItemStack(nonArmor);
        if (!Armor.hasNoArmorSlots(skullOnly, 1)) throw new AssertionError("Skull-only stand should skip armor");

        // Stand wearing an ItemArmor helmet -> has armor!
        ItemStack[] armored = new ItemStack[5];
        armored[4] = new ItemStack(new ItemArmor(ItemArmor.ArmorMaterial.IRON, 2, 0));
        if (Armor.hasNoArmorSlots(armored, 1)) throw new AssertionError("Armored stand reported as empty");

        // Layer class recognition: stock LayerBipedArmor eligible, custom subclass rejected.
        if (!Armor.isStockArmorLayer(new LayerBipedArmor(null)))
            throw new AssertionError("LayerBipedArmor must be recognized as stock");
        if (Armor.isStockArmorLayer(new CustomArmorLayer()))
            throw new AssertionError("Custom LayerArmorBase subclass must not be treated as stock");
    }

    private static void testBelowNameCache() {
        Players.clear();
        String health = "\u00a7c\u2665";
        String stars = "\u00a7e\u2605";
        String a1 = Players.belowNameLabel(20, health);
        String a2 = Players.belowNameLabel(20, health);
        if (!"20 \u00a7c\u2665".equals(a1) || a1 != a2)
            throw new AssertionError("Below-name label did not return identical cached String");
        String b = Players.belowNameLabel(15, health);
        String c = Players.belowNameLabel(20, stars);
        if (!"15 \u00a7c\u2665".equals(b) || !"20 \u00a7e\u2605".equals(c))
            throw new AssertionError("Below-name label collision");
        if (Players.scoreHits() < 1) throw new AssertionError("Expected below-name cache hit");
        Players.report();
    }

    private static void testEntityBlockLoaded() throws Exception {
        // Test via exact WorldClient class? StubWorld is a subclass, so verify fallback + rounding!
        EntityItem e = itemAt(-1.25, 64.9, -0.1, null);
        StubWorld stub = (StubWorld) allocate(StubWorld.class);
        boolean res = EntityLight.entityBlockLoaded(stub, e);
        if (!res || stub.lastLoadedPos == null
                || stub.lastLoadedPos.func_177958_n() != -2
                || stub.lastLoadedPos.func_177956_o() != 64
                || stub.lastLoadedPos.func_177952_p() != -1) {
            throw new AssertionError("Unexpected entityBlockLoaded coords: " + stub.lastLoadedPos);
        }
    }

    public static void run() throws Exception {
        Field owner = vulkanOwner();
        Object previous = owner.get(null);
        owner.set(null, Thread.currentThread());
        try {
            testEntityCullSectionFastPaths();
            testArmorEmptyCheck();
            testBelowNameCache();
            testEntityBlockLoaded();
        } finally {
            owner.set(null, previous);
        }
        System.out.println("PASS entity fast path tests (EntityCull sections, Armor empty-skip, Players below-name, EntityLight blockLoaded)");
    }

    private EntityFastPathTest() {}
}
