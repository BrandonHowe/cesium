package terrain.vulkan;

import java.io.InputStream;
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
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.item.EntityMinecartEmpty;
import net.minecraft.entity.projectile.EntityWitherSkull;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.tileentity.TileEntityBanner;
import net.minecraft.tileentity.TileEntityChest;
import net.minecraft.tileentity.TileEntityEnchantmentTable;
import net.minecraft.tileentity.TileEntityEnderChest;
import net.minecraft.tileentity.TileEntityEndPortal;
import net.minecraft.tileentity.TileEntityPiston;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ClassInheritanceMultiMap;
import net.minecraft.world.chunk.Chunk;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import terrain.client.M5Queue;
import terrain.client.SectionEntry;
import terrain.launch.TerrainTransformer;

/**
 * Unit tests for Track 5: CullHooks bytecode patching (plain Forge + M5 shape)
 * and EntityCull bulk culling, nameplate protection, protected entities, and
 * block-entity finite/infinite box handling.
 */
public final class EntityCullTest implements Opcodes {
    private static final TerrainTransformer TRANSFORMER = new TerrainTransformer();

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
            this.lists[4] = sectionList; // y = 64 >> 4 == 4
        }

        @Override public ClassInheritanceMultiMap<Entity>[] func_177429_s() { return lists; }
    }

    private static final class StubWorld extends WorldClient {
        private final Chunk chunk;

        private StubWorld(Chunk chunk) {
            super(null, null, 0, null, null);
            this.chunk = chunk;
        }

        @Override public Chunk func_175726_f(BlockPos pos) { return chunk; }
    }

    // Stock-package test entity (extends EntityItem directly under net.minecraft.* check? No, test with real stock classes!).
    private static EntityItem newItem(double x, double y, double z) {
        EntityItem item = new EntityItem(null, x, y, z);
        item.field_70142_S = x;
        item.field_70137_T = y;
        item.field_70136_U = z;
        item.func_174826_a(new AxisAlignedBB(x - 0.125, y, z - 0.125, x + 0.125, y + 0.25, z + 0.125));
        return item;
    }

    private static EntityItem newNamedItem(double x, double y, double z, String name, boolean alwaysTag) {
        EntityItem item = newItem(x, y, z);
        if (name != null) item.func_96094_a(name);
        item.func_174805_g(alwaysTag);
        return item;
    }

    private static EntityWitherSkull newSkull(double x, double y, double z) {
        EntityWitherSkull skull = new EntityWitherSkull(null);
        skull.field_70165_t = skull.field_70142_S = x;
        skull.field_70163_u = skull.field_70137_T = y;
        skull.field_70161_v = skull.field_70136_U = z;
        skull.func_174826_a(new AxisAlignedBB(x - 0.15, y, z - 0.15, x + 0.15, y + 0.3, z + 0.15));
        return skull;
    }

    private static Object allocateInstance(Class<?> cls) throws Exception {
        Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
        java.lang.reflect.Field f = unsafeCls.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object u = f.get(null);
        return unsafeCls.getMethod("allocateInstance", Class.class).invoke(u, cls);
    }

    private static WorldClient allocateStubWorld(Chunk chunk) throws Exception {
        StubWorld w = (StubWorld) allocateInstance(StubWorld.class);
        java.lang.reflect.Field cf = StubWorld.class.getDeclaredField("chunk");
        cf.setAccessible(true);
        cf.set(w, chunk);
        return w;
    }

    private static Chunk allocateStubChunk(ClassInheritanceMultiMap<Entity> sectionList) throws Exception {
        StubChunk c = (StubChunk) allocateInstance(StubChunk.class);
        @SuppressWarnings("unchecked")
        ClassInheritanceMultiMap<Entity>[] arr = (ClassInheritanceMultiMap<Entity>[]) new ClassInheritanceMultiMap<?>[16];
        arr[4] = sectionList;
        java.lang.reflect.Field lf = StubChunk.class.getDeclaredField("lists");
        lf.setAccessible(true);
        lf.set(c, arr);
        return c;
    }

    private static RenderChunk allocateStubRenderChunk(BlockPos pos, CompiledChunk compiled) throws Exception {
        StubRenderChunk rc = (StubRenderChunk) allocateInstance(StubRenderChunk.class);
        java.lang.reflect.Field pf = StubRenderChunk.class.getDeclaredField("pos");
        pf.setAccessible(true);
        pf.set(rc, pos);
        java.lang.reflect.Field cf = StubRenderChunk.class.getDeclaredField("compiled");
        cf.setAccessible(true);
        cf.set(rc, compiled);
        return rc;
    }

    private static int countCalls(ClassNode node, String methodName, String owner, String name) {
        int count = 0;
        for (Object o : node.methods) {
            MethodNode m = (MethodNode) o;
            if (!methodName.equals(m.name)) continue;
            for (AbstractInsnNode n : m.instructions.toArray()) {
                if (n instanceof MethodInsnNode) {
                    MethodInsnNode c = (MethodInsnNode) n;
                    if (owner.equals(c.owner) && name.equals(c.name)) count++;
                }
            }
        }
        return count;
    }

    private static byte[] readClass(String internalName) throws Exception {
        try (InputStream in = EntityCullTest.class.getResourceAsStream("/" + internalName + ".class")) {
            if (in == null) throw new AssertionError("Missing class resource " + internalName);
            ClassReader r = new ClassReader(in);
            ClassWriter w = new ClassWriter(0);
            r.accept(w, 0);
            return w.toByteArray();
        }
    }

    private static void testBytecodeHooks() throws Exception {
        byte[] raw = readClass("net/minecraft/client/renderer/RenderGlobal");
        String mapped = "net.minecraft.client.renderer.RenderGlobal";

        // 1. Plain Forge RenderGlobal
        byte[] patched = TRANSFORMER.transform(mapped, mapped, raw);
        if (patched == raw) throw new AssertionError("Expected RenderGlobal transform");
        if (TRANSFORMER.transform(mapped, mapped, patched) != patched)
            throw new AssertionError("RenderGlobal double transform not idempotent");
        ClassNode forgeNode = new ClassNode(ASM5);
        new ClassReader(patched).accept(forgeNode, 0);
        verifyCullHooks(forgeNode, "plain Forge");

        // 2. OptiFine M5-shaped RenderGlobal (uses renderInfosEntities & renderInfosTileEntities)
        ClassNode m5Input = new ClassNode(ASM5);
        new ClassReader(raw).accept(m5Input, 0);
        for (Object o : m5Input.methods) {
            MethodNode m = (MethodNode) o;
            if (!"func_180446_a".equals(m.name)) continue;
            int seen = 0;
            for (AbstractInsnNode n : m.instructions.toArray()) {
                if (n.getOpcode() == GETFIELD) {
                    FieldInsnNode f = (FieldInsnNode) n;
                    if ("field_72755_R".equals(f.name)) {
                        f.name = (seen++ == 0) ? "renderInfosEntities" : "renderInfosTileEntities";
                    }
                }
            }
            if (seen != 2) throw new AssertionError("Expected 2 field_72755_R reads in RenderGlobal.func_180446_a");
        }
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        m5Input.accept(cw);
        byte[] m5Raw = cw.toByteArray();
        byte[] m5Patched = TRANSFORMER.transform(mapped, mapped, m5Raw);
        if (m5Patched == m5Raw) throw new AssertionError("Expected M5 RenderGlobal transform");
        if (TRANSFORMER.transform(mapped, mapped, m5Patched) != m5Patched)
            throw new AssertionError("M5 RenderGlobal double transform not idempotent");
        ClassNode m5Node = new ClassNode(ASM5);
        new ClassReader(m5Patched).accept(m5Node, 0);
        verifyCullHooks(m5Node, "OptiFine M5");
    }

    private static void verifyCullHooks(ClassNode node, String label) {
        String target = "terrain/vulkan/EntityCull";
        if (countCalls(node, "func_180446_a", target, "prepareEntities") != 1)
            throw new AssertionError(label + ": missing prepareEntities hook");
        if (countCalls(node, "func_180446_a", target, "entityIterator") != 1)
            throw new AssertionError(label + ": missing entityIterator hook");
        if (countCalls(node, "func_180446_a", target, "prepareTiles") != 1)
            throw new AssertionError(label + ": missing prepareTiles hook");
        if (countCalls(node, "func_180446_a", target, "tileIterator") != 1)
            throw new AssertionError(label + ": missing tileIterator hook");
        if (countCalls(node, "func_180446_a", target, "finish") < 2)
            throw new AssertionError(label + ": missing finish hooks on returns");
    }

    private static void testEntityAndTileCulling() throws Exception {
        ClippingHelper helper = new ClippingHelper();
        // Identity-ish clip matrix (just needs 16 finite floats for mock backend).
        helper.field_78554_d[0] = 1.0f;
        helper.field_78554_d[5] = 1.0f;
        helper.field_78554_d[10] = -1.0f;
        helper.field_78554_d[15] = 1.0f;
        Frustum frustum = new Frustum(helper);
        frustum.func_78547_a(10.0D, 64.0D, 10.0D);

        // ---- Entity test ----
        EntityItem visibleItem = newItem(10.0, 64.0, 5.0);     // idx 0 -> VIS_VISIBLE
        EntityItem wallItem = newItem(10.0, 64.0, -10.0);      // idx 1 -> VIS_WALL_OCCLUDED (skipped)
        EntityItem frustumItem = newItem(-50.0, 64.0, 10.0);   // idx 2 -> VIS_FRUSTUM_CULLED (skipped)
        EntityItem hologram = newNamedItem(10.0, 64.0, -10.0, "Hypixel NPC", true); // idx 3 -> allowWall MUST be 0!
        EntityItem unnamedItem2 = newNamedItem(10.0, 64.0, -12.0, null, false);     // idx 4 -> allowWall MUST be 1!
        EntityItem ignoreFrustumItem = newItem(-80.0, 64.0, 10.0);
        ignoreFrustumItem.field_70158_ak = true;               // protected -> NEVER submitted, always kept!
        EntityWitherSkull witherSkull = newSkull(-80.0, 64.0, 10.0); // protected -> NEVER submitted, always kept!

        ClassInheritanceMultiMap<Entity> entMap = new ClassInheritanceMultiMap<>(Entity.class);
        entMap.add(visibleItem);
        entMap.add(wallItem);
        entMap.add(frustumItem);
        entMap.add(hologram);
        entMap.add(unnamedItem2);
        entMap.add(ignoreFrustumItem);
        entMap.add(witherSkull);

        Chunk chunk = allocateStubChunk(entMap);
        WorldClient world = allocateStubWorld(chunk);
        BlockPos secPos = new BlockPos(0, 64, 0);
        RenderChunk rc = allocateStubRenderChunk(secPos, new StubCompiled(Collections.<TileEntity>emptyList()));
        List<Object> sections = Collections.<Object>singletonList(new StubSection(rc));

        final int[] capturedCount = new int[1];
        final byte[] capturedFlags = new byte[16];
        final float[] capturedBoxes = new float[16 * 6];
        EntityCull.testBackend = new EntityCull.CullBackend() {
            @Override public void cull(FloatBuffer boxes, ByteBuffer flags, ByteBuffer outVis, int count, float[] vp) {
                capturedCount[0] = count;
                for (int i = 0; i < count; ++i) {
                    capturedFlags[i] = flags.get(i);
                    for (int k = 0; k < 6; ++k) capturedBoxes[i * 6 + k] = boxes.get(i * 6 + k);
                }
                // 0: visible, 1: wall occluded, 2: frustum culled, 3: hologram (respect flag!), 4: unnamedStand (wall)
                outVis.put(0, EntityCull.VIS_VISIBLE);
                outVis.put(1, (flags.get(1) & EntityCull.FLAG_ALLOW_WALL) != 0
                        ? EntityCull.VIS_WALL_OCCLUDED : EntityCull.VIS_VISIBLE);
                outVis.put(2, EntityCull.VIS_FRUSTUM_CULLED);
                outVis.put(3, (flags.get(3) & EntityCull.FLAG_ALLOW_WALL) != 0
                        ? EntityCull.VIS_WALL_OCCLUDED : EntityCull.VIS_VISIBLE);
                outVis.put(4, (flags.get(4) & EntityCull.FLAG_ALLOW_WALL) != 0
                        ? EntityCull.VIS_WALL_OCCLUDED : EntityCull.VIS_VISIBLE);
            }
        };

        try {
            EntityCull.report(); // zero counters
            List<?> keptSections = EntityCull.prepareEntities(sections, world, frustum, null, 0.0F);
            if (capturedCount[0] != 5)
                throw new AssertionError("Expected 5 culled candidates (2 protected skipped), got " + capturedCount[0]);
            // Verify nameplate wall-occlusion protection!
            if (capturedFlags[0] != EntityCull.FLAG_ALLOW_WALL) throw new AssertionError("visibleItem should allow wall");
            if (capturedFlags[1] != EntityCull.FLAG_ALLOW_WALL) throw new AssertionError("wallItem should allow wall");
            if (capturedFlags[3] != 0) throw new AssertionError("hologram MUST NOT allow wall occlusion!");
            if (capturedFlags[4] != EntityCull.FLAG_ALLOW_WALL) throw new AssertionError("unnamedStand should allow wall");
            // Verify conservative vertical expansion (+0.5 top, +0.1 bottom -> half-extent = (0.25 + 0.6)/2 = 0.425).
            float itemEy = capturedBoxes[0 * 6 + 4];
            if (Math.abs(itemEy - 0.425f) > 1e-4f)
                throw new AssertionError("Unexpected vertical half-extent for item: " + itemEy);

            if (keptSections.size() != 1) throw new AssertionError("Expected 1 surviving section");
            Iterator<?> it = EntityCull.entityIterator(entMap);
            List<Object> survived = new ArrayList<>();
            while (it.hasNext()) survived.add(it.next());
            List<Object> expected = Arrays.<Object>asList(visibleItem, hologram, ignoreFrustumItem, witherSkull);
            if (!survived.equals(expected))
                throw new AssertionError("Unexpected entity survivors: " + survived + " vs " + expected);

            // ---- Tile entity test ----
            TileEntityChest chestVisible = new TileEntityChest();
            chestVisible.func_174878_a(new BlockPos(10, 64, 5));
            TileEntityEnderChest enderWall = new TileEntityEnderChest();
            enderWall.func_174878_a(new BlockPos(10, 64, -10));
            TileEntityEnchantmentTable tableFrustum = new TileEntityEnchantmentTable();
            tableFrustum.func_174878_a(new BlockPos(-40, 64, 10));
            TileEntityBanner bannerWall = new TileEntityBanner();
            bannerWall.func_174878_a(new BlockPos(10, 64, -15));
            TileEntityChest chestVisible2 = new TileEntityChest();
            chestVisible2.func_174878_a(new BlockPos(12, 64, 6));
            TileEntityPiston piston = new TileEntityPiston();
            piston.func_174878_a(new BlockPos(10, 64, -20));
            TileEntityEndPortal portalHidden = new TileEntityEndPortal();
            portalHidden.func_174878_a(new BlockPos(10, 64, -20));
            TileEntityEndPortal portalVisible = new TileEntityEndPortal();
            portalVisible.func_174878_a(new BlockPos(11, 64, 5));

            List<TileEntity> tiles = Arrays.<TileEntity>asList(
                    chestVisible, enderWall, tableFrustum, bannerWall, chestVisible2, piston, portalHidden, portalVisible);
            RenderChunk tileRc = allocateStubRenderChunk(secPos, new StubCompiled(tiles));
            List<Object> tileSections = Collections.<Object>singletonList(new StubSection(tileRc));

            EntityCull.testBackend = new EntityCull.CullBackend() {
                @Override public void cull(FloatBuffer boxes, ByteBuffer flags, ByteBuffer outVis, int count, float[] vp) {
                    capturedCount[0] = count;
                    for (int i = 0; i < count; ++i) {
                        capturedFlags[i] = flags.get(i);
                        for (int k = 0; k < 6; ++k) capturedBoxes[i * 6 + k] = boxes.get(i * 6 + k);
                    }
                    outVis.put(0, EntityCull.VIS_VISIBLE);        // chestVisible
                    outVis.put(1, EntityCull.VIS_WALL_OCCLUDED);  // enderWall
                    outVis.put(2, EntityCull.VIS_FRUSTUM_CULLED); // tableFrustum
                    outVis.put(3, EntityCull.VIS_WALL_OCCLUDED);  // bannerWall
                    outVis.put(4, EntityCull.VIS_VISIBLE);        // chestVisible2
                    outVis.put(5, EntityCull.VIS_WALL_OCCLUDED);  // portalHidden
                    outVis.put(6, EntityCull.VIS_VISIBLE);        // portalVisible
                }
            };

            List<?> keptTileSections = EntityCull.prepareTiles(tileSections, frustum, null, 0.0F);
            if (capturedCount[0] != 7)
                throw new AssertionError("Expected 7 tile candidates (only piston protected), got " + capturedCount[0]);
            for (int i = 0; i < 7; ++i) {
                if (capturedFlags[i] != EntityCull.FLAG_ALLOW_WALL)
                    throw new AssertionError("Finite tile " + i + " must allow wall occlusion");
            }
            // Verify exact 1x1x1 block AABB for TileEntityEndPortal (portalVisible at (11,64,5), cam at (10,64,10)):
            // center = (11.5-10, 64.5-64, 5.5-10) = (1.5, 0.5, -4.5), half-extents = (0.5, 0.5, 0.5).
            if (Math.abs(capturedBoxes[6 * 6] - 1.5f) > 1e-4f
                    || Math.abs(capturedBoxes[6 * 6 + 1] - 0.5f) > 1e-4f
                    || Math.abs(capturedBoxes[6 * 6 + 2] - (-4.5f)) > 1e-4f
                    || Math.abs(capturedBoxes[6 * 6 + 3] - 0.5f) > 1e-4f
                    || Math.abs(capturedBoxes[6 * 6 + 4] - 0.5f) > 1e-4f
                    || Math.abs(capturedBoxes[6 * 6 + 5] - 0.5f) > 1e-4f) {
                throw new AssertionError("Unexpected EndPortal AABB");
            }
            if (keptTileSections.size() != 1) throw new AssertionError("Expected 1 surviving tile section");
            Iterator<?> tit = EntityCull.tileIterator(tiles);
            List<Object> tileSurvived = new ArrayList<>();
            while (tit.hasNext()) tileSurvived.add(tit.next());
            List<Object> tileExpected = Arrays.<Object>asList(chestVisible, chestVisible2, piston, portalVisible);
            if (!tileSurvived.equals(tileExpected))
                throw new AssertionError("Unexpected tile survivors: " + tileSurvived + " vs " + tileExpected);

            if (EntityCull.testedCount() != 12 || EntityCull.frustumCulledCount() != 2 || EntityCull.wallCulledCount() != 5) {
                throw new AssertionError("Unexpected cull counters: tested=" + EntityCull.testedCount()
                        + " frustum=" + EntityCull.frustumCulledCount() + " wall=" + EntityCull.wallCulledCount());
            }

            // Section with all tiles culled is omitted completely from returned section list.
            List<TileEntity> allHidden = Collections.<TileEntity>singletonList(enderWall);
            RenderChunk hiddenRc = allocateStubRenderChunk(secPos, new StubCompiled(allHidden));
            EntityCull.testBackend = new EntityCull.CullBackend() {
                @Override public void cull(FloatBuffer boxes, ByteBuffer flags, ByteBuffer outVis, int count, float[] vp) {
                    outVis.put(0, EntityCull.VIS_WALL_OCCLUDED);
                }
            };
            List<?> noneLeft = EntityCull.prepareTiles(
                    Collections.<Object>singletonList(new StubSection(hiddenRc)), frustum, null, 0.0F);
            if (!noneLeft.isEmpty()) throw new AssertionError("Expected empty surviving tile sections");

            EntityCull.finish();
            EntityCull.report();
        } finally {
            EntityCull.testBackend = null;
            EntityCull.finish();
        }
    }

    private static final class StubNodeRenderChunk extends RenderChunk implements M5Queue.Node {
        private final BlockPos pos;
        private final CompiledChunk compiled;
        private final Chunk chunk;
        int chunkGets;

        StubNodeRenderChunk(BlockPos pos, CompiledChunk compiled, Chunk chunk) {
            super(null, null, pos, 0);
            this.pos = pos;
            this.compiled = compiled;
            this.chunk = chunk;
        }

        @Override public BlockPos func_178568_j() { return pos; }
        @Override public CompiledChunk func_178571_g() { return compiled; }
        @Override public Object nt$info() { return null; }
        @Override public Chunk nt$chunk() {
            chunkGets++;
            return chunk;
        }
    }

    private static final class CountingStubWorld extends WorldClient {
        private final Chunk chunk;
        int chunkLookups;

        private CountingStubWorld(Chunk chunk) {
            super(null, null, 0, null, null);
            this.chunk = chunk;
        }

        @Override public Chunk func_175726_f(BlockPos pos) {
            chunkLookups++;
            return chunk;
        }
    }

    private static StubNodeRenderChunk allocateNodeRenderChunk(BlockPos pos, CompiledChunk compiled, Chunk chunk)
            throws Exception {
        StubNodeRenderChunk rc = (StubNodeRenderChunk) allocateInstance(StubNodeRenderChunk.class);
        java.lang.reflect.Field pf = StubNodeRenderChunk.class.getDeclaredField("pos");
        pf.setAccessible(true);
        pf.set(rc, pos);
        java.lang.reflect.Field cf = StubNodeRenderChunk.class.getDeclaredField("compiled");
        cf.setAccessible(true);
        cf.set(rc, compiled);
        java.lang.reflect.Field chf = StubNodeRenderChunk.class.getDeclaredField("chunk");
        chf.setAccessible(true);
        chf.set(rc, chunk);
        return rc;
    }

    private static CountingStubWorld allocateCountingWorld(Chunk chunk) throws Exception {
        CountingStubWorld w = (CountingStubWorld) allocateInstance(CountingStubWorld.class);
        java.lang.reflect.Field cf = CountingStubWorld.class.getDeclaredField("chunk");
        cf.setAccessible(true);
        cf.set(w, chunk);
        return w;
    }

    private static void testSectionChunkFastPaths() throws Exception {
        ClippingHelper helper = new ClippingHelper();
        helper.field_78554_d[0] = 0.01f;
        helper.field_78554_d[5] = 0.01f;
        helper.field_78554_d[10] = 0.01f;
        helper.field_78554_d[15] = 1.0f;
        Frustum frustum = new Frustum(helper);
        frustum.func_78547_a(8.0D, 64.0D, 8.0D);

        // 1. Verify M5Queue.Node.nt$chunk() bypasses World.getChunkFromBlockCoords AND
        //    consecutive same-column sections reuse lastChunk without calling nt$chunk() twice!
        EntityItem hologram = newNamedItem(8.0, 66.0, 8.0, "Hypixel Lobby", true);
        hologram.func_174826_a(new AxisAlignedBB(8.0, 66.0, 8.0, 8.0, 66.0, 8.0)); // zero-size marker box!

        EntityItem alwaysTagOnly = newNamedItem(7.0, 66.0, 7.0, null, true); // slot 3 = 1, slot 2 = ""

        EntityItem unnamedEntity = newItem(6.0, 66.0, 6.0);

        EntityMinecartEmpty namedCart = new EntityMinecartEmpty(null, 10.0, 66.0, 10.0);
        namedCart.field_70142_S = 10.0; namedCart.field_70137_T = 66.0; namedCart.field_70136_U = 10.0;
        namedCart.func_96094_a("NamedCart");
        namedCart.func_174826_a(new AxisAlignedBB(9.5, 66.0, 9.5, 10.5, 67.0, 10.5));

        ClassInheritanceMultiMap<Entity> map4 = new ClassInheritanceMultiMap<>(Entity.class);
        map4.add(hologram);
        map4.add(alwaysTagOnly);
        map4.add(unnamedEntity);
        map4.add(namedCart);

        StubChunk chunk00 = (StubChunk) allocateStubChunk(map4);
        // Set Chunk.field_76635_g = 0, field_76647_h = 0 (already 0 from allocateInstance).
        CountingStubWorld world = allocateCountingWorld(chunk00);

        StubCompiled emptyCompiled = new StubCompiled(Collections.<TileEntity>emptyList());
        StubNodeRenderChunk rcY4 = allocateNodeRenderChunk(new BlockPos(0, 64, 0), emptyCompiled, chunk00);
        StubNodeRenderChunk rcY5 = allocateNodeRenderChunk(new BlockPos(0, 80, 0), emptyCompiled, chunk00);
        List<Object> nodeSections = new ArrayList<>();
        nodeSections.add(new StubSection(rcY4));
        nodeSections.add(new StubSection(rcY5));

        final int[] count = new int[1];
        final byte[] flags = new byte[2048];
        final float[] firstAndLast = new float[2];
        EntityCull.testBackend = new EntityCull.CullBackend() {
            @Override public void cull(FloatBuffer boxes, ByteBuffer fl, ByteBuffer outVis, int n, float[] vp) {
                count[0] = n;
                for (int i = 0; i < n; ++i) {
                    flags[i] = fl.get(i);
                    outVis.put(i, EntityCull.VIS_VISIBLE);
                }
                if (n > 0) {
                    firstAndLast[0] = boxes.get(0);
                    firstAndLast[1] = boxes.get((n - 1) * 6);
                }
            }
        };

        try {
            EntityCull.report();
            EntityCull.prepareEntities(nodeSections, world, frustum, null, 0.0F);
            if (world.chunkLookups != 0)
                throw new AssertionError("M5Queue.Node fast path must not call World.getChunkFromBlockCoords, got "
                        + world.chunkLookups);
            if (rcY4.chunkGets != 1 || rcY5.chunkGets != 0)
                throw new AssertionError("Expected 1 nt$chunk() call for same-column sections, got "
                        + rcY4.chunkGets + "/" + rcY5.chunkGets);
            // Section (0,64,0) is SEC_INSIDE: hologram & namedCart have names -> bypassed; only unnamedStand sent!
            if (count[0] != 1)
                throw new AssertionError("Expected 1 box (hologram + named minecart bypassed in SEC_INSIDE), got "
                        + count[0]);
            if (flags[0] != (EntityCull.FLAG_ALLOW_WALL | EntityCull.FLAG_IGNORE_FRUSTUM))
                throw new AssertionError("Unnamed stand in SEC_INSIDE must have ALLOW_WALL|IGNORE_FRUSTUM");

            // 2. Non-Node fallback: 2 Y-slices in same column must only call world.func_175726_f ONCE!
            world.chunkLookups = 0;
            RenderChunk plainY4 = allocateStubRenderChunk(new BlockPos(0, 64, 0), emptyCompiled);
            RenderChunk plainY5 = allocateStubRenderChunk(new BlockPos(0, 80, 0), emptyCompiled);
            List<Object> plainSections = new ArrayList<>();
            plainSections.add(new StubSection(plainY4));
            plainSections.add(new StubSection(plainY5));
            EntityCull.prepareEntities(plainSections, world, frustum, null, 0.0F);
            if (world.chunkLookups != 1)
                throw new AssertionError("Expected 1 chunk lookup across 2 sections in same column, got "
                        + world.chunkLookups);

            // 3. Test mid-pass boxCapacity growth (> 1024 boxes) preserves staged coordinates & flags!
            ClassInheritanceMultiMap<Entity> bigMap = new ClassInheritanceMultiMap<>(Entity.class);
            // Put section on frustum boundary (SEC_INTERSECT: x=96) so all 1100 items go to native backend.
            for (int k = 0; k < 1100; ++k) {
                bigMap.add(newItem(96.0 + (k & 7) * 0.5, 66.0, 8.0));
            }
            StubChunk bigChunk = (StubChunk) allocateStubChunk(bigMap);
            CountingStubWorld bigWorld = allocateCountingWorld(bigChunk);
            RenderChunk bigRc = allocateStubRenderChunk(new BlockPos(96, 64, 0), emptyCompiled);
            EntityCull.prepareEntities(Collections.<Object>singletonList(new StubSection(bigRc)),
                    bigWorld, frustum, null, 0.0F);
            if (count[0] != 1100)
                throw new AssertionError("Expected 1100 boxes after capacity growth, got " + count[0]);
            // Box 0 centerX = 96.0 - 8.0 = 88.0; must NOT be zeroed by buffer reallocation!
            if (Math.abs(firstAndLast[0] - 88.0f) > 1e-3f)
                throw new AssertionError("Box 0 clobbered during mid-pass growth: " + firstAndLast[0]);
            if (flags[0] != EntityCull.FLAG_ALLOW_WALL || flags[1099] != EntityCull.FLAG_ALLOW_WALL)
                throw new AssertionError("Flags clobbered during mid-pass growth");

            EntityCull.finish();
            EntityCull.report();
        } finally {
            EntityCull.testBackend = null;
            EntityCull.finish();
        }
    }

    public static void run() throws Exception {
        testBytecodeHooks();
        testEntityAndTileCulling();
        testSectionChunkFastPaths();
        ChunkCacheEventsTest.run();
        System.out.println("PASS EntityCullTest (Forge+M5 hooks, nameplate protection, entity/tile bulk culling, section chunk fast paths)");
    }

    public static void main(String[] args) throws Exception {
        run();
    }
}
