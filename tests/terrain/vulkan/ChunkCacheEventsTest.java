package terrain.vulkan;

import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.culling.ClippingHelper;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ClassInheritanceMultiMap;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.EmptyChunk;
import net.minecraftforge.client.event.RenderLivingEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.Event;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.IEventListener;
import net.minecraftforge.fml.common.eventhandler.ListenerList;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import terrain.client.M5Queue;
import terrain.client.SectionEntry;
import terrain.launch.TerrainTransformer;

/**
 * Unit tests for chunk caches and direct Forge events:
 * 1. EntityCull pass-local 64x64 column cache checked before nt$chunk() and
 *    EmptyChunk short-circuit (zero duplicate World.func_175726_f calls,
 *    interleaved BFS columns, and negative chunk coordinates).
 * 2. ForgeCalls direct non-reflective RenderLivingEvent posting (Pre/Post/
 *    Specials.Pre/Specials.Post, unpacked and packed forms, cancellation,
 *    idle skip, and reflective fallback on constructor mismatch).
 * 3. TileHooks chunkEpoch hooks on WorldClient.doPreChunk and
 *    ChunkProviderClient.loadChunk/unloadChunk (with idempotency).
 */
public final class ChunkCacheEventsTest implements Opcodes {
    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static Object allocateInstance(Class<?> cls) throws Exception {
        Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
        Field f = unsafeCls.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object u = f.get(null);
        return unsafeCls.getMethod("allocateInstance", Class.class).invoke(u, cls);
    }

    private static final class StubSection implements SectionEntry {
        final RenderChunk chunk;
        StubSection(RenderChunk chunk) { this.chunk = chunk; }
        @Override public RenderChunk nt$section() { return chunk; }
    }

    private static final class StubCompiled extends CompiledChunk {
        @Override public List<TileEntity> func_178485_b() { return Collections.emptyList(); }
    }

    private static final class StubChunk extends Chunk {
        private final ClassInheritanceMultiMap<Entity>[] lists;

        @SuppressWarnings("unchecked")
        StubChunk(int cx, int cz, ClassInheritanceMultiMap<Entity> sectionList) {
            super(null, cx, cz);
            this.lists = (ClassInheritanceMultiMap<Entity>[]) new ClassInheritanceMultiMap<?>[16];
            this.lists[4] = sectionList;
        }

        @Override public ClassInheritanceMultiMap<Entity>[] func_177429_s() { return lists; }
    }

    private static final class StubNodeSection extends RenderChunk implements M5Queue.Node {
        BlockPos pos;
        CompiledChunk compiled;
        Chunk chunk;
        int chunkGets;

        StubNodeSection(BlockPos pos) { super(null, null, pos, 0); }

        @Override public BlockPos func_178568_j() { return pos; }
        @Override public CompiledChunk func_178571_g() { return compiled; }
        @Override public Object nt$info() { return null; }
        @Override public Chunk nt$chunk() {
            chunkGets++;
            return chunk;
        }
    }

    private static final class StubPlainSection extends RenderChunk {
        BlockPos pos;
        CompiledChunk compiled;

        StubPlainSection(BlockPos pos) { super(null, null, pos, 0); }

        @Override public BlockPos func_178568_j() { return pos; }
        @Override public CompiledChunk func_178571_g() { return compiled; }
    }

    private static final class CountingWorld extends WorldClient {
        Chunk fallbackChunk;
        int lookups;

        private CountingWorld() { super(null, null, 0, null, null); }

        @Override public Chunk func_175726_f(BlockPos pos) {
            lookups++;
            return fallbackChunk;
        }
    }

    private static Chunk allocateChunk(int cx, int cz, ClassInheritanceMultiMap<Entity> map4) throws Exception {
        StubChunk c = (StubChunk) allocateInstance(StubChunk.class);
        Field fx = Chunk.class.getField("field_76635_g");
        fx.setAccessible(true);
        fx.setInt(c, cx);
        Field fz = Chunk.class.getField("field_76647_h");
        fz.setAccessible(true);
        fz.setInt(c, cz);
        @SuppressWarnings("unchecked")
        ClassInheritanceMultiMap<Entity>[] arr = (ClassInheritanceMultiMap<Entity>[]) new ClassInheritanceMultiMap<?>[16];
        arr[4] = map4;
        Field lf = StubChunk.class.getDeclaredField("lists");
        lf.setAccessible(true);
        lf.set(c, arr);
        return c;
    }

    private static StubNodeSection allocateNode(BlockPos pos, CompiledChunk compiled, Chunk chunk) throws Exception {
        StubNodeSection rc = (StubNodeSection) allocateInstance(StubNodeSection.class);
        rc.pos = pos;
        rc.compiled = compiled;
        rc.chunk = chunk;
        return rc;
    }

    private static StubPlainSection allocatePlain(BlockPos pos, CompiledChunk compiled) throws Exception {
        StubPlainSection rc = (StubPlainSection) allocateInstance(StubPlainSection.class);
        rc.pos = pos;
        rc.compiled = compiled;
        return rc;
    }

    private static CountingWorld allocateWorld(Chunk fallback) throws Exception {
        CountingWorld w = (CountingWorld) allocateInstance(CountingWorld.class);
        w.fallbackChunk = fallback;
        return w;
    }

    private static EntityItem newItem(double x, double y, double z) {
        EntityItem item = new EntityItem(null, x, y, z);
        item.field_70142_S = x;
        item.field_70137_T = y;
        item.field_70136_U = z;
        item.func_174826_a(new AxisAlignedBB(x - 0.125, y, z - 0.125, x + 0.125, y + 0.25, z + 0.125));
        return item;
    }

    private static void testEntityCullChunkCacheAndEmptyChunk() throws Exception {
        ClippingHelper helper = new ClippingHelper();
        helper.field_78554_d[0] = 0.01f;
        helper.field_78554_d[5] = 0.01f;
        helper.field_78554_d[10] = 0.01f;
        helper.field_78554_d[15] = 1.0f;
        Frustum frustum = new Frustum(helper);
        frustum.func_78547_a(8.0D, 64.0D, 8.0D);

        StubCompiled compiled = new StubCompiled();
        EmptyChunk emptyChunk = new EmptyChunk(null, 0, 0);

        ClassInheritanceMultiMap<Entity> mapA = new ClassInheritanceMultiMap<>(Entity.class);
        mapA.add(newItem(4.0, 66.0, 4.0));
        ClassInheritanceMultiMap<Entity> mapNeg = new ClassInheritanceMultiMap<>(Entity.class);
        mapNeg.add(newItem(-76.0, 66.0, -108.0));

        Chunk chunk00 = allocateChunk(0, 0, mapA);
        Chunk chunkNeg = allocateChunk(-5, -7, mapNeg);

        // Interleaved BFS order:
        // (0,4,0) [loaded], (2,4,3) [EmptyChunk], (-5,4,-7) [loaded negative coords],
        // (0,5,0) [same col as 0], (2,5,3) [same unloaded col], (-5,5,-7) [same neg col]
        StubNodeSection s0Y4 = allocateNode(new BlockPos(0, 64, 0), compiled, chunk00);
        StubNodeSection sEmptyY4 = allocateNode(new BlockPos(32, 64, 48), compiled, emptyChunk);
        StubNodeSection sNegY4 = allocateNode(new BlockPos(-80, 64, -112), compiled, chunkNeg);
        StubNodeSection s0Y5 = allocateNode(new BlockPos(0, 80, 0), compiled, chunk00);
        StubNodeSection sEmptyY5 = allocateNode(new BlockPos(32, 80, 48), compiled, emptyChunk);
        StubNodeSection sNegY5 = allocateNode(new BlockPos(-80, 80, -112), compiled, chunkNeg);

        List<Object> sections = new ArrayList<>();
        sections.add(new StubSection(s0Y4));
        sections.add(new StubSection(sEmptyY4));
        sections.add(new StubSection(sNegY4));
        sections.add(new StubSection(s0Y5));
        sections.add(new StubSection(sEmptyY5));
        sections.add(new StubSection(sNegY5));

        CountingWorld world = allocateWorld(emptyChunk);
        EntityCull.testBackend = new EntityCull.CullBackend() {
            @Override public void cull(FloatBuffer boxes, ByteBuffer fl, ByteBuffer outVis, int n, float[] vp) {
                for (int i = 0; i < n; ++i) outVis.put(i, EntityCull.VIS_VISIBLE);
            }
        };

        try {
            List<?> kept = EntityCull.prepareEntities(sections, world, frustum, null, 0.0F);
            // Only the 2 loaded Y=4 sections have entities.
            require(kept.size() == 2, "expected 2 surviving entity sections, got " + kept.size());
            // ZERO world.func_175726_f lookups even though EmptyChunk had coords (0,0) != (2,3)!
            require(world.lookups == 0,
                    "EmptyChunk from nt$chunk() must NEVER fall through to world.func_175726_f, got " + world.lookups);
            // Interleaved Y=5 sections MUST hit pass-local cache BEFORE calling nt$chunk()!
            require(s0Y4.chunkGets == 1 && s0Y5.chunkGets == 0,
                    "interleaved col (0,0) nt$chunk calls: " + s0Y4.chunkGets + "/" + s0Y5.chunkGets);
            require(sEmptyY4.chunkGets == 1 && sEmptyY5.chunkGets == 0,
                    "interleaved unloaded col (2,3) nt$chunk calls: " + sEmptyY4.chunkGets + "/" + sEmptyY5.chunkGets);
            require(sNegY4.chunkGets == 1 && sNegY5.chunkGets == 0,
                    "interleaved negative col (-5,-7) nt$chunk calls: " + sNegY4.chunkGets + "/" + sNegY5.chunkGets);

            // Non-Node plain sections with interleaved EmptyChunk column (3, 4) -> 1 world lookup total.
            world.lookups = 0;
            StubPlainSection pEmptyY4 = allocatePlain(new BlockPos(48, 64, 64), compiled);
            StubPlainSection pOtherY4 = allocatePlain(new BlockPos(64, 64, 80), compiled);
            StubPlainSection pEmptyY5 = allocatePlain(new BlockPos(48, 80, 64), compiled);
            List<Object> plain = new ArrayList<>();
            plain.add(new StubSection(pEmptyY4));
            plain.add(new StubSection(pOtherY4));
            plain.add(new StubSection(pEmptyY5));
            List<?> keptPlain = EntityCull.prepareEntities(plain, world, frustum, null, 0.0F);
            require(keptPlain.isEmpty(), "EmptyChunk plain sections must yield no entities");
            require(world.lookups == 2,
                    "expected 2 world lookups across 2 distinct interleaved unloaded columns, got " + world.lookups);
        } finally {
            EntityCull.testBackend = null;
            EntityCull.finish();
            EntityCull.report();
        }
    }

    public static final class FakeReflectorCtor {
        final Constructor<?> target;
        FakeReflectorCtor(Constructor<?> target) { this.target = target; }
        public static Constructor<?> resolve(Object obj) {
            return obj instanceof FakeReflectorCtor ? ((FakeReflectorCtor) obj).target : null;
        }
    }

    private static final class EventCounters {
        int preCount, postCount, specialsPreCount, specialsPostCount;
        double lastX, lastY, lastZ;
        boolean cancelPre, cancelSpecialsPre;
    }

    private static int fallbackCalls;
    private static boolean fallbackReturn;

    public static boolean recordFallback(Object ctor, Object[] args) {
        fallbackCalls++;
        return fallbackReturn;
    }

    private static Constructor<?> livingCtor(Class<?> cls) throws Exception {
        return cls.getConstructor(EntityLivingBase.class, RendererLivingEntity.class,
                double.class, double.class, double.class);
    }

    private static void testForgeCallsDirectEvents() throws Exception {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        MethodHandle resolver = lookup.findStatic(FakeReflectorCtor.class, "resolve",
                MethodType.methodType(Constructor.class, Object.class));
        MethodHandle fallback = lookup.findStatic(ChunkCacheEventsTest.class, "recordFallback",
                MethodType.methodType(boolean.class, Object.class, Object[].class));

        FakeReflectorCtor preCtor = new FakeReflectorCtor(livingCtor(RenderLivingEvent.Pre.class));
        FakeReflectorCtor postCtor = new FakeReflectorCtor(livingCtor(RenderLivingEvent.Post.class));
        FakeReflectorCtor spPreCtor = new FakeReflectorCtor(livingCtor(RenderLivingEvent.Specials.Pre.class));
        FakeReflectorCtor spPostCtor = new FakeReflectorCtor(livingCtor(RenderLivingEvent.Specials.Post.class));
        FakeReflectorCtor disabledCtor = new FakeReflectorCtor(null);

        Field busField = MinecraftForge.EVENT_BUS.getClass().getDeclaredField("busID");
        busField.setAccessible(true);
        int busId = busField.getInt(MinecraftForge.EVENT_BUS);

        ListenerList preList = new RenderLivingEvent.Pre<>(null, null, 0, 0, 0).getListenerList();
        ListenerList postList = new RenderLivingEvent.Post<>(null, null, 0, 0, 0).getListenerList();
        ListenerList spPreList = new RenderLivingEvent.Specials.Pre<>(null, null, 0, 0, 0).getListenerList();
        ListenerList spPostList = new RenderLivingEvent.Specials.Post<>(null, null, 0, 0, 0).getListenerList();

        final EventCounters listeners = new EventCounters();
        final List<ListenerList> lists = new ArrayList<>();
        for (ListenerList ll : new ListenerList[]{preList, postList, spPreList, spPostList}) {
            if (!lists.contains(ll)) lists.add(ll);
        }
        IEventListener dispatcher = new IEventListener() {
            @Override public void invoke(Event e) {
                if (e instanceof RenderLivingEvent.Pre) {
                    RenderLivingEvent.Pre<?> ev = (RenderLivingEvent.Pre<?>) e;
                    listeners.preCount++;
                    listeners.lastX = ev.x; listeners.lastY = ev.y; listeners.lastZ = ev.z;
                    if (listeners.cancelPre && ev.isCancelable()) ev.setCanceled(true);
                } else if (e instanceof RenderLivingEvent.Post) {
                    RenderLivingEvent.Post<?> ev = (RenderLivingEvent.Post<?>) e;
                    listeners.postCount++;
                    listeners.lastX = ev.x; listeners.lastY = ev.y; listeners.lastZ = ev.z;
                } else if (e instanceof RenderLivingEvent.Specials.Pre) {
                    RenderLivingEvent.Specials.Pre<?> ev = (RenderLivingEvent.Specials.Pre<?>) e;
                    listeners.specialsPreCount++;
                    listeners.lastX = ev.x; listeners.lastY = ev.y; listeners.lastZ = ev.z;
                    if (listeners.cancelSpecialsPre && ev.isCancelable()) ev.setCanceled(true);
                } else if (e instanceof RenderLivingEvent.Specials.Post) {
                    RenderLivingEvent.Specials.Post<?> ev = (RenderLivingEvent.Specials.Post<?>) e;
                    listeners.specialsPostCount++;
                    listeners.lastX = ev.x; listeners.lastY = ev.y; listeners.lastZ = ev.z;
                }
            }
        };

        ForgeCalls.testCtorResolver = resolver;
        ForgeCalls.testPostFallback = fallback;
        fallbackCalls = 0;
        fallbackReturn = false;

        try {
            ForgeCalls.report(); // zero counters
            Events.resetLatch();
            Events.beginFrame();

            // 1. With no listeners registered, Events.idle() skips without calling direct or fallback.
            require(!ForgeCalls.specialsPost(spPostCtor, null, null, 1.0, 2.0, 3.0), "idle specialsPost");
            require(!ForgeCalls.specialsPre(spPreCtor, null, null, 1.0, 2.0, 3.0), "idle specialsPre");
            require(ForgeCalls.skippedEventsCount() == 2 && ForgeCalls.directEventsCount() == 0
                    && fallbackCalls == 0, "idle events must skip without posting");

            // 2. Register active listeners on Forge EVENT_BUS and refresh latch.
            for (ListenerList ll : lists) ll.register(busId, EventPriority.NORMAL, dispatcher);
            Events.beginFrame();

            // Unpacked specialsPost (HypixelHUD LevelHeadModule hot path!) -> direct zero-boxing!
            require(!ForgeCalls.specialsPost(spPostCtor, null, null, 1.5, 2.5, 3.5), "specialsPost return");
            require(listeners.specialsPostCount == 1 && listeners.lastX == 1.5
                    && listeners.lastY == 2.5 && listeners.lastZ == 3.5, "specialsPost values");

            // Unpacked specialsPre -> direct post (matches event.isCancelable() under standalone vs FML runtime)
            listeners.cancelSpecialsPre = true;
            boolean spPreRes = ForgeCalls.specialsPre(spPreCtor, null, null, 4.0, 5.0, 6.0);
            boolean spPreCancelable = new RenderLivingEvent.Specials.Pre<>(null, null, 0, 0, 0).isCancelable();
            require(spPreRes == spPreCancelable, "specialsPre cancel return mismatch");
            require(listeners.specialsPreCount == 1 && listeners.lastX == 4.0, "specialsPre values");

            // Unpacked livingPre and livingPost
            listeners.cancelPre = true;
            boolean preRes = ForgeCalls.livingPre(preCtor, null, null, 7.0, 8.0, 9.0);
            boolean preCancelable = new RenderLivingEvent.Pre<>(null, null, 0, 0, 0).isCancelable();
            require(preRes == preCancelable, "livingPre cancel return mismatch");
            require(!ForgeCalls.livingPost(postCtor, null, null, 10.0, 11.0, 12.0), "livingPost return");
            require(listeners.preCount == 1 && listeners.postCount == 1, "livingPre/Post counts");

            // Packed Object[] overload also takes direct path when args match!
            require(!ForgeCalls.specialsPost(spPostCtor, new Object[]{null, null, 13.0, 14.0, 15.0}),
                    "packed specialsPost return");
            require(listeners.specialsPostCount == 2 && listeners.lastZ == 15.0, "packed specialsPost values");

            require(fallbackCalls == 0, "reflective fallback must NOT be called for resolved constructors");
            require(ForgeCalls.directEventsCount() == 5 && ForgeCalls.postedEventsCount() == 5,
                    "expected 5 direct posted events, got " + ForgeCalls.directEventsCount() + "/"
                            + ForgeCalls.postedEventsCount());

            // 3. Deactivated or mismatched constructor falls back cleanly to Reflector.postForgeBusEvent!
            fallbackReturn = true;
            require(ForgeCalls.specialsPost(disabledCtor, null, null, 1.0, 2.0, 3.0),
                    "disabled constructor must delegate to fallback");
            require(ForgeCalls.specialsPost(preCtor, null, null, 1.0, 2.0, 3.0),
                    "mismatched constructor kind must delegate to fallback");
            require(fallbackCalls == 2, "expected 2 fallback calls, got " + fallbackCalls);
            require(ForgeCalls.directEventsCount() == 5, "fallback must not increment directEvents");
        } finally {
            for (ListenerList ll : lists) ll.unregister(busId, dispatcher);
            Events.resetLatch();
            ForgeCalls.testCtorResolver = null;
            ForgeCalls.testPostFallback = null;
            ForgeCalls.report();
        }
    }

    private static byte[] readClass(String internalName) throws Exception {
        try (InputStream in = ChunkCacheEventsTest.class.getResourceAsStream("/" + internalName + ".class")) {
            if (in == null) throw new AssertionError("Missing class resource " + internalName);
            ClassReader r = new ClassReader(in);
            ClassWriter w = new ClassWriter(0);
            r.accept(w, 0);
            return w.toByteArray();
        }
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

    private static void testChunkEpochHooks() throws Exception {
        TerrainTransformer transformer = new TerrainTransformer();

        // 1. WorldClient.func_73025_a (doPreChunk) calls SectionSearch.chunkChanged + Tiles.invalidateLight
        String wcName = "net.minecraft.client.multiplayer.WorldClient";
        byte[] wcRaw = readClass("net/minecraft/client/multiplayer/WorldClient");
        byte[] wcPatched = transformer.transform(wcName, wcName, wcRaw);
        require(wcPatched != wcRaw, "WorldClient not transformed");
        require(transformer.transform(wcName, wcName, wcPatched) == wcPatched, "WorldClient double transform");
        ClassNode wcNode = new ClassNode(ASM5);
        new ClassReader(wcPatched).accept(wcNode, 0);
        require(countCalls(wcNode, "func_73025_a", "terrain/client/SectionSearch", "chunkChanged") >= 1,
                "WorldClient.doPreChunk missing SectionSearch.chunkChanged");

        // 2. ChunkProviderClient.func_73158_c (loadChunk) & func_73234_b (unloadChunk) call SectionSearch.chunkChanged
        String cpcName = "net.minecraft.client.multiplayer.ChunkProviderClient";
        byte[] cpcRaw = readClass("net/minecraft/client/multiplayer/ChunkProviderClient");
        byte[] cpcPatched = transformer.transform(cpcName, cpcName, cpcRaw);
        require(cpcPatched != cpcRaw, "ChunkProviderClient not transformed");
        require(transformer.transform(cpcName, cpcName, cpcPatched) == cpcPatched,
                "ChunkProviderClient double transform");
        ClassNode cpcNode = new ClassNode(ASM5);
        new ClassReader(cpcPatched).accept(cpcNode, 0);
        require(countCalls(cpcNode, "func_73158_c", "terrain/client/SectionSearch", "chunkChanged") >= 1,
                "ChunkProviderClient.loadChunk missing SectionSearch.chunkChanged");
        require(countCalls(cpcNode, "func_73234_b", "terrain/client/SectionSearch", "chunkChanged") >= 1,
                "ChunkProviderClient.unloadChunk missing SectionSearch.chunkChanged");
    }

    public static final class DummyPlayerSpecials {
        int calls;
        EntityPlayer lastPlayer;
        double lastX, lastY, lastZ;

        public void onRenderPlayerSpecialsPost(EntityPlayer player, double x, double y, double z) {
            ++calls;
            lastPlayer = player;
            lastX = x;
            lastY = y;
            lastZ = z;
        }
    }

    private static void testPlayerSpecialsPostBridge() throws Exception {
        Events.clearPlayerSpecialsPostForTest();
        DummyPlayerSpecials receiver = new DummyPlayerSpecials();
        try {
            require(Events.registerPlayerSpecialsPost(receiver, "onRenderPlayerSpecialsPost"),
                    "registerPlayerSpecialsPost should succeed");
            require(!Events.registerPlayerSpecialsPost(receiver, "missingMethod"),
                    "missing method should return false");
            Events.beginFrame();
            require(Events.allLivingIdle(),
                    "player-only bridge must keep Events.allLivingIdle() == true for Holograms fast-path");

            // Non-player objects and null must not trigger the player-only callback.
            Events.firePlayerSpecialsPost(null, 1.0, 2.0, 3.0);
            Events.firePlayerSpecialsPost(new Object(), 1.0, 2.0, 3.0);
            Events.postSpecialsPost(null, null, 1.0, 2.0, 3.0);
            ForgeCalls.specialsPost(null, null, null, 1.0, 2.0, 3.0);
            require(receiver.calls == 0, "non-player entities must not invoke player-only callback");

            // Verify bound MethodHandle invokes receiver cleanly with exact coordinates.
            Events.invokePlayerSpecialsPostForTest(null, 4.5, 6.5, 8.5);
            require(receiver.calls == 1 && receiver.lastPlayer == null
                    && receiver.lastX == 4.5 && receiver.lastY == 6.5 && receiver.lastZ == 8.5,
                    "bound MethodHandle must invoke player-only callback");
        } finally {
            Events.clearPlayerSpecialsPostForTest();
            Events.resetLatch();
        }
    }

    public static void run() throws Exception {
        testEntityCullChunkCacheAndEmptyChunk();
        testForgeCallsDirectEvents();
        testPlayerSpecialsPostBridge();
        testChunkEpochHooks();
        System.out.println("PASS chunk cache and event tests (EntityCull 64x64 cache & EmptyChunk short-circuit, ForgeCalls direct events, player-only Specials.Post bridge, chunkEpoch hooks)");
    }

    private ChunkCacheEventsTest() {}
}
