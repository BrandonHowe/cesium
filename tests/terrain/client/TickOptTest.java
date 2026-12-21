package terrain.client;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.particle.EntityFX;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityBoat;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.ClassInheritanceMultiMap;
import net.minecraft.util.MathHelper;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;

/** Unit tests for Wave 6A TickOpt runtime helpers. */
public final class TickOptTest {
    private static final String FORMAT_CODES = "0123456789abcdefklmnor";
    private static final Object UNSAFE;
    private static final Method ALLOCATE_INSTANCE;

    static {
        try {
            Class<?> cls = Class.forName("sun.misc.Unsafe");
            Field f = cls.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            UNSAFE = f.get(null);
            ALLOCATE_INSTANCE = cls.getMethod("allocateInstance", Class.class);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private TickOptTest() {}

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocate(Class<T> type) {
        try {
            return (T) ALLOCATE_INSTANCE.invoke(UNSAFE, type);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void setField(Class<?> owner, Object target, String name, Object value) {
        try {
            Field f = owner.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static Entity dummyPlayer(double x, double z) {
        Entity p = allocate(EntityItem.class);
        p.field_70165_t = x;
        p.field_70161_v = z;
        return p;
    }

    private static WorldClient dummyWorldClient(List<Entity> players) {
        WorldClient wc = allocate(WorldClient.class);
        setField(World.class, wc, "field_72995_K", Boolean.TRUE);
        setField(World.class, wc, "field_73010_i", players);
        return wc;
    }

    private static void rebuild(List<Entity> players, HashSet<ChunkCoordIntPair> set, int radius) {
        set.clear();
        for (Entity p : players) {
            int cx = MathHelper.func_76128_c(p.field_70165_t / 16.0D);
            int cz = MathHelper.func_76128_c(p.field_70161_v / 16.0D);
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    set.add(new ChunkCoordIntPair(dx + cx, dz + cz));
                }
            }
        }
    }

    private static void testActiveChunkCache() {
        TickOpt.resetActiveChunkCache();
        List<Entity> players = new ArrayList<>();
        Entity p0 = dummyPlayer(16.5, -32.2);
        players.add(p0);
        WorldClient worldA = dummyWorldClient(players);
        WorldClient worldB = dummyWorldClient(players);
        HashSet<ChunkCoordIntPair> active = new HashSet<>();
        HashSet<ChunkCoordIntPair> previous = new HashSet<>();

        // Tick 1: cold cache miss via public WorldClient entry points
        require(!TickOpt.reuseActiveChunks(worldA, active, 4), "cold cache must miss");
        rebuild(players, active, 4);
        TickOpt.recordActiveChunks(worldA, active, 4);
        previous.add(new ChunkCoordIntPair(999, 999));
        previous.add(new ChunkCoordIntPair(1, -3));
        require(TickOpt.retainActiveChunks(previous, active, worldA), "first retain must remove stale chunk");
        require(previous.size() == 1 && previous.contains(new ChunkCoordIntPair(1, -3)), "stale chunk not pruned");

        // Tick 2: player moves within the same chunk (cx=1: [16,32), cz=-3: [-48,-32)) -> hit + retain fast-path
        p0.field_70165_t = 31.999;
        p0.field_70161_v = -48.0;
        require(TickOpt.reuseActiveChunks(worldA, active, 4), "same chunk must hit");
        require(!TickOpt.retainActiveChunks(previous, active, worldA), "unchanged active set retain must fast-path");

        // Tick 3: player crosses chunk boundary -> miss + rebuild + retain runs
        p0.field_70165_t = 32.0;
        require(!TickOpt.checkAndReuse(worldA, players, active, 4, true), "chunk boundary crossing must miss");
        rebuild(players, active, 4);
        TickOpt.record(worldA, players, active, 4);
        previous.add(new ChunkCoordIntPair(-3, -3));
        require(TickOpt.retain(previous, active, worldA, true), "retain after miss must prune old chunks");
        require(!previous.contains(new ChunkCoordIntPair(-3, -3)), "out-of-range chunk remained");

        // Tick 4: render distance change -> miss
        require(!TickOpt.checkAndReuse(worldA, players, active, 5, true), "render distance change must miss");
        rebuild(players, active, 5);
        TickOpt.record(worldA, players, active, 5);
        require(!TickOpt.retain(previous, active, worldA, true), "subset retain returns false");
        require(TickOpt.checkAndReuse(worldA, players, active, 5, true), "new render distance should hit");

        // Tick 5: adding a second player in the SAME chunk still hits deduplicated unique-chunk cache
        players.add(dummyPlayer(33.0, -47.0));
        require(TickOpt.checkAndReuse(worldA, players, active, 5, true), "duplicate chunk player must still hit");

        // Tick 5b: player in a NEW chunk -> miss
        players.add(dummyPlayer(-100.0, 200.0));
        require(!TickOpt.checkAndReuse(worldA, players, active, 5, true), "added player in new chunk must miss");
        rebuild(players, active, 5);
        TickOpt.record(worldA, players, active, 5);
        require(TickOpt.checkAndReuse(worldA, players, active, 5, true), "multi-player hit");

        // Swapping player order in playerEntities still hits deduplicated unique-chunk cache
        Entity firstPlayer = players.remove(0);
        players.add(firstPlayer);
        require(TickOpt.checkAndReuse(worldA, players, active, 5, true), "reordered players must still hit");

        // Tick 6: world swap -> miss
        require(!TickOpt.checkAndReuse(worldB, players, active, 5, true), "different world must miss");

        // Tick 7: external activeSet size mutation -> miss
        active.add(new ChunkCoordIntPair(777, 777));
        require(!TickOpt.checkAndReuse(worldA, players, active, 5, true), "size mutation must miss");
        active.remove(new ChunkCoordIntPair(777, 777));

        // Tick 8: audit mode detects tampered contents with identical size
        ChunkCoordIntPair victim = active.iterator().next();
        active.remove(victim);
        active.add(new ChunkCoordIntPair(8888, 8888));
        boolean caught = false;
        try {
            TickOpt.checkAndReuse(worldA, players, active, 5, true);
        } catch (AssertionError expected) {
            caught = true;
        }
        require(caught, "audit mode must catch tampered activeChunkSet");
        TickOpt.resetActiveChunkCache();
    }

    private static void testResumableActiveChunkIterator() {
        TickOpt.resetActiveChunkCache();
        List<Entity> players = new ArrayList<>();
        Entity p0 = dummyPlayer(0.0, 0.0);
        players.add(p0);
        WorldClient world = dummyWorldClient(players);
        HashSet<ChunkCoordIntPair> active = new HashSet<>();
        HashSet<ChunkCoordIntPair> previous = new HashSet<>();
        HashSet<ChunkCoordIntPair> refPrev = new HashSet<>();

        rebuild(players, active, 3); // 7x7 = 49 chunks
        TickOpt.recordActiveChunks(world, active, 3);

        // Simulate 12 ticks (more than 2 full cycles of 49 chunks at 10/tick) and verify exact parity with vanilla.
        for (int tick = 0; tick < 12; tick++) {
            boolean reused = TickOpt.reuseActiveChunks(world, active, 3);
            require(reused, "expected activeChunkSet reuse on tick " + tick);
            TickOpt.retainActiveChunks(previous, active, world);
            if (previous.size() == active.size()) previous.clear();
            List<ChunkCoordIntPair> optVisited = new ArrayList<>();
            int count = 0;
            Iterator<?> it = TickOpt.activeChunkIterator(active, previous, world);
            while (it.hasNext()) {
                ChunkCoordIntPair pair = (ChunkCoordIntPair) it.next();
                if (!previous.contains(pair)) {
                    optVisited.add(pair);
                    previous.add(pair);
                    if (++count >= 10) break;
                }
            }

            // Vanilla reference
            refPrev.retainAll(active);
            if (refPrev.size() == active.size()) refPrev.clear();
            List<ChunkCoordIntPair> refVisited = new ArrayList<>();
            int refCount = 0;
            for (ChunkCoordIntPair pair : active) {
                if (!refPrev.contains(pair)) {
                    refVisited.add(pair);
                    refPrev.add(pair);
                    if (++refCount >= 10) break;
                }
            }
            require(optVisited.equals(refVisited), "resumable iterator diverged on tick " + tick);
            require(previous.equals(refPrev), "previousActiveChunkSet diverged on tick " + tick);
        }

        // Verify abnormal partial tick (< 10 added) resets cursor cleanly on the next tick.
        previous.clear();
        Iterator<?> partialIt = TickOpt.activeChunkIterator(active, previous, world);
        for (int k = 0; k < 3 && partialIt.hasNext(); k++) {
            previous.add((ChunkCoordIntPair) partialIt.next());
        }
        Iterator<?> afterPartial = TickOpt.activeChunkIterator(active, previous, world);
        require(afterPartial != partialIt, "partial tick (<10 added) must reset saved iterator");
        TickOpt.resetActiveChunkCache();
    }

    private static EntityFX dummyParticle(boolean dead) {
        EntityFX fx = allocate(EntityFX.class);
        fx.field_70128_L = dead;
        return fx;
    }

    private static void testCompactDeadParticles() {
        List<EntityFX> empty = new ArrayList<>();
        TickOpt.compactDeadParticles(empty);
        require(empty.isEmpty(), "empty list");

        EntityFX a = dummyParticle(false);
        EntityFX b = dummyParticle(true);
        EntityFX c = dummyParticle(false);
        EntityFX d = dummyParticle(true);
        EntityFX e = dummyParticle(false);
        List<EntityFX> mixed = new ArrayList<>(Arrays.asList(a, b, c, d, e));
        TickOpt.compactDeadParticles(mixed);
        require(mixed.size() == 3 && mixed.get(0) == a && mixed.get(1) == c && mixed.get(2) == e,
                "mixed particle compaction order mismatch");

        // expireOldestParticles + compactDeadParticles
        TickOpt.expireOldestParticles(mixed, 2);
        require(a.field_70128_L && c.field_70128_L && !e.field_70128_L, "expireOldestParticles failed");
        TickOpt.compactDeadParticles(mixed);
        require(mixed.size() == 1 && mixed.get(0) == e, "compaction after expire failed");

        // All dead
        e.field_70128_L = true;
        TickOpt.compactDeadParticles(mixed);
        require(mixed.isEmpty(), "all-dead compaction failed");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void testFastEntityCollisionBoxes() {
        WorldClient world = allocate(WorldClient.class);
        setField(World.class, world, "field_72995_K", Boolean.TRUE);
        final Chunk chunk = allocate(Chunk.class);
        ClassInheritanceMultiMap<Entity>[] lists = new ClassInheritanceMultiMap[16];
        for (int i = 0; i < 16; i++) {
            lists[i] = new ClassInheritanceMultiMap<>(Entity.class);
        }
        setField(Chunk.class, chunk, "field_76645_j", lists);

        // Add non-collidable EntityItem (should be skipped) and collidable EntityBoat (should be included).
        EntityItem mover = allocate(EntityItem.class);
        mover.func_174826_a(new AxisAlignedBB(1.0, 64.0, 1.0, 1.5, 64.5, 1.5));

        EntityItem nearbyItem = allocate(EntityItem.class);
        AxisAlignedBB itemBox = new AxisAlignedBB(1.1, 64.0, 1.1, 1.6, 64.5, 1.6);
        nearbyItem.func_174826_a(itemBox);
        lists[4].add(nearbyItem);

        EntityBoat boat = allocate(EntityBoat.class);
        AxisAlignedBB boatBox = new AxisAlignedBB(1.2, 64.0, 1.2, 2.7, 64.6, 2.7);
        boat.func_174826_a(boatBox);
        lists[4].add(boat);

        EntityBoat farBoat = allocate(EntityBoat.class);
        farBoat.func_174826_a(new AxisAlignedBB(10.0, 64.0, 10.0, 11.5, 64.6, 11.5));
        lists[4].add(farBoat);

        IChunkProvider provider = (IChunkProvider) java.lang.reflect.Proxy.newProxyInstance(
                IChunkProvider.class.getClassLoader(),
                new Class<?>[] {IChunkProvider.class},
                new java.lang.reflect.InvocationHandler() {
                    @Override public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("func_73149_a".equals(n)) {
                            return ((Integer) args[0]).intValue() == 0 && ((Integer) args[1]).intValue() == 0;
                        }
                        if ("func_73154_d".equals(n)) return chunk;
                        return null;
                    }
                });
        setField(World.class, world, "field_73020_y", provider);

        AxisAlignedBB query = new AxisAlignedBB(1.0, 64.0, 1.0, 1.5, 64.5, 1.5);
        List<AxisAlignedBB> out = new ArrayList<>();
        TickOpt.appendEntityCollisionBoxes(world, mover, query, out);
        require(out.size() == 1 && out.get(0) == boatBox,
                "expected only colliding boat box, got " + out.size());

        // Self exclusion + custom getCollisionBox: boat querying boatBox excludes itself,
        // and includes nearbyItem's box via EntityBoat.func_70114_g(nearbyItem) (matching vanilla).
        List<AxisAlignedBB> selfOut = new ArrayList<>();
        TickOpt.appendEntityCollisionBoxes(world, boat, boatBox, selfOut);
        require(selfOut.size() == 1 && selfOut.get(0) == itemBox,
                "expected only nearbyItem custom collision box (and not self boatBox), got " + selfOut.size());
    }

    private static void testFormatCodeIndex() {
        for (int c = 0; c <= 0xFFFF; c++) {
            String single = String.valueOf((char) c);
            String lower = single.toLowerCase(Locale.ENGLISH);
            int expected = FORMAT_CODES.indexOf(lower.charAt(0));
            String prefixed = "\u00a7" + single;
            int actual = TickOpt.formatCodeIndex(prefixed, 1);
            if (actual != expected) {
                throw new AssertionError("formatCodeIndex mismatch for U+" + Integer.toHexString(c)
                        + ": expected " + expected + ", got " + actual);
            }
        }
        String sample = "\u00a76\u272a \u00a7b\u00a7LHypixel \u00a7R\u00a7kX\u00a7z";
        require(TickOpt.formatCodeIndex(sample, 1) == 6, "§6");
        require(TickOpt.formatCodeIndex(sample, 5) == 11, "§b");
        require(TickOpt.formatCodeIndex(sample, 7) == 17, "§L");
        require(TickOpt.formatCodeIndex(sample, 17) == 21, "§R");
        require(TickOpt.formatCodeIndex(sample, 19) == 16, "§k");
        require(TickOpt.formatCodeIndex(sample, 22) == -1, "§z");
    }

    private static void vanillaSortReference(
            int vertexCount,
            FloatBuffer floatBuf,
            IntBuffer intBuf,
            double xOff,
            double yOff,
            double zOff,
            VertexFormat format,
            float x,
            float y,
            float z,
            TextureAtlasSprite[] sprites) {
        int quadCount = vertexCount / 4;
        final float[] dists = new float[quadCount];
        int intSize = format.func_181719_f();
        int nextOff = format.func_177338_f();
        float dx = (float) ((double) x + xOff);
        float dy = (float) ((double) y + yOff);
        float dz = (float) ((double) z + zOff);
        for (int i = 0; i < quadCount; i++) {
            int base = i * nextOff;
            float cx = (floatBuf.get(base) + floatBuf.get(base + intSize)
                    + floatBuf.get(base + intSize * 2) + floatBuf.get(base + intSize * 3)) * 0.25F - dx;
            float cy = (floatBuf.get(base + 1) + floatBuf.get(base + intSize + 1)
                    + floatBuf.get(base + intSize * 2 + 1) + floatBuf.get(base + intSize * 3 + 1)) * 0.25F - dy;
            float cz = (floatBuf.get(base + 2) + floatBuf.get(base + intSize + 2)
                    + floatBuf.get(base + intSize * 2 + 2) + floatBuf.get(base + intSize * 3 + 2)) * 0.25F - dz;
            dists[i] = cx * cx + cy * cy + cz * cz;
        }
        Integer[] order = new Integer[quadCount];
        for (int i = 0; i < quadCount; i++) order[i] = i;
        Arrays.sort(order, new Comparator<Integer>() {
            @Override public int compare(Integer a, Integer b) {
                return Float.compare(dists[b], dists[a]);
            }
        });
        BitSet bits = new BitSet();
        int[] tmp = new int[nextOff];
        for (int i = 0; (i = bits.nextClearBit(i)) < order.length; i++) {
            int j = order[i];
            if (j != i) {
                intBuf.limit(j * nextOff + nextOff);
                intBuf.position(j * nextOff);
                intBuf.get(tmp);
                int l = j;
                int i1 = order[j];
                while (l != i) {
                    intBuf.limit(i1 * nextOff + nextOff);
                    intBuf.position(i1 * nextOff);
                    IntBuffer slice = intBuf.slice();
                    intBuf.limit(l * nextOff + nextOff);
                    intBuf.position(l * nextOff);
                    intBuf.put(slice);
                    bits.set(l);
                    l = i1;
                    i1 = order[i1];
                }
                intBuf.limit(i * nextOff + nextOff);
                intBuf.position(i * nextOff);
                intBuf.put(tmp);
            }
            bits.set(i);
        }
        intBuf.limit(intBuf.capacity());
        intBuf.position(vertexCount * intSize);
        if (sprites != null) {
            TextureAtlasSprite[] out = new TextureAtlasSprite[quadCount];
            for (int i = 0; i < quadCount; i++) out[i] = sprites[order[i]];
            System.arraycopy(out, 0, sprites, 0, quadCount);
        }
    }

    private static void verifySortCase(int quadCount, int pattern, boolean withSprites, long seed) {
        VertexFormat format = DefaultVertexFormats.field_176600_a;
        int vertexCount = quadCount * 4;
        int quadInts = format.func_177338_f();
        int totalInts = Math.max(1, quadCount) * quadInts;
        ByteBuffer refBytes = ByteBuffer.allocateDirect(totalInts * 4).order(ByteOrder.nativeOrder());
        ByteBuffer optBytes = ByteBuffer.allocateDirect(totalInts * 4).order(ByteOrder.nativeOrder());
        FloatBuffer refFloats = refBytes.asFloatBuffer();
        IntBuffer refInts = refBytes.asIntBuffer();
        FloatBuffer optFloats = optBytes.asFloatBuffer();
        IntBuffer optInts = optBytes.asIntBuffer();
        Random rng = new Random(seed);

        TextureAtlasSprite[] refSprites = withSprites ? new TextureAtlasSprite[quadCount] : null;
        TextureAtlasSprite[] optSprites = withSprites ? new TextureAtlasSprite[quadCount] : null;
        int stride = format.func_181719_f();
        for (int q = 0; q < quadCount; q++) {
            float baseX;
            if (pattern == 0) baseX = rng.nextFloat() * 32.0f - 16.0f;
            else if (pattern == 1) baseX = (quadCount - q) * 1.5f;
            else if (pattern == 2) baseX = q * 1.5f;
            else if (pattern == 3) baseX = (q % 5) * 2.0f;
            else baseX = 4.0f;
            float baseY = pattern == 0 ? rng.nextFloat() * 16.0f : 0.0f;
            float baseZ = pattern == 0 ? rng.nextFloat() * 32.0f - 16.0f : 0.0f;
            int base = q * quadInts;
            for (int v = 0; v < 4; v++) {
                int off = base + v * stride;
                refFloats.put(off, baseX + (v == 1 || v == 2 ? 1.0f : 0.0f));
                refFloats.put(off + 1, baseY + (v >= 2 ? 1.0f : 0.0f));
                refFloats.put(off + 2, baseZ);
                refInts.put(off + 3, (q << 4) | v);
                refInts.put(off + 4, q * 31 + v);
                refInts.put(off + 5, ~q);
                refInts.put(off + 6, q ^ (v * 0x5555));
            }
            if (withSprites) {
                TextureAtlasSprite s = allocate(TextureAtlasSprite.class);
                refSprites[q] = s;
                optSprites[q] = s;
            }
        }
        refBytes.rewind();
        optBytes.rewind();
        optBytes.put(refBytes);
        refBytes.rewind();
        optBytes.rewind();

        double xOff = -12.25, yOff = 64.5, zOff = 33.75;
        float cx = 14.125f, cy = -60.25f, cz = -30.5f;
        vanillaSortReference(vertexCount, refFloats, refInts, xOff, yOff, zOff, format, cx, cy, cz, refSprites);
        TickOpt.sortVertexData(vertexCount, optFloats, optInts, xOff, yOff, zOff, format, cx, cy, cz, optSprites);

        require(optInts.limit() == refInts.limit(), "IntBuffer limit mismatch for quadCount=" + quadCount);
        require(optInts.position() == refInts.position(), "IntBuffer position mismatch for quadCount=" + quadCount);
        for (int i = 0; i < quadCount * quadInts; i++) {
            if (optInts.get(i) != refInts.get(i)) {
                throw new AssertionError("Sorted buffer mismatch at int " + i + " (quadCount=" + quadCount
                        + ", pattern=" + pattern + ")");
            }
        }
        if (withSprites) {
            for (int i = 0; i < quadCount; i++) {
                if (optSprites[i] != refSprites[i]) {
                    throw new AssertionError("Sorted quadSprites mismatch at " + i + " (quadCount=" + quadCount + ")");
                }
            }
        }
    }

    private static void testSortVertexData() throws Exception {
        float[] specials = {0.0f, -0.0f, Float.NaN, 5.0f, 5.0f, Float.POSITIVE_INFINITY, 1.0f, Float.NaN, -0.0f, 0.0f};
        int[] actualOrder = new int[specials.length];
        int[] aux = new int[specials.length];
        Integer[] refOrder = new Integer[specials.length];
        for (int i = 0; i < specials.length; i++) {
            actualOrder[i] = i;
            refOrder[i] = i;
        }
        TickOpt.sortIndicesDescending(actualOrder, aux, specials, specials.length);
        Arrays.sort(refOrder, new Comparator<Integer>() {
            @Override public int compare(Integer a, Integer b) {
                return Float.compare(specials[b], specials[a]);
            }
        });
        for (int i = 0; i < specials.length; i++) {
            require(actualOrder[i] == refOrder[i], "Special float sort mismatch at " + i);
        }

        int[] sizes = {0, 1, 2, 3, 7, 24, 25, 64, 513};
        long seed = 0x6A0001L;
        for (int size : sizes) {
            for (int pattern = 0; pattern < 5; pattern++) {
                verifySortCase(size, pattern, false, seed++);
                verifySortCase(size, pattern, true, seed++);
            }
        }

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                final int tid = t;
                futures.add(pool.submit(new Callable<Void>() {
                    @Override public Void call() {
                        for (int iter = 0; iter < 20; iter++) {
                            verifySortCase(100 + tid * 37 + iter, iter % 5, (iter & 1) == 0, 1000L * tid + iter);
                        }
                        return null;
                    }
                }));
            }
            for (Future<Void> f : futures) f.get();
        } finally {
            pool.shutdownNow();
        }
    }

    private static void testArmorStandFastTickGuards() {
        require(!TickOpt.fastArmorStandBaseTick(null, false, 0, false, 0, 0f, 0f, 0f, 0f), "null stand");

        // Positive cases: stationary no-gravity client stands (both invisible holograms and visible decorative stands)
        require(TickOpt.canFastTickArmorStand(true, false, false, 40, true, true, 70.0, true,
                0, false, 0, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, true, false, true, true),
                "stationary invisible client hologram must qualify");
        require(TickOpt.canFastTickArmorStand(true, false, false, 40, false, true, 70.0, true,
                0, false, 0, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, true, false, true, true),
                "stationary visible no-gravity client stand must qualify");

        // Every single conservative guard rejects unsafe/dynamic states
        require(!TickOpt.canFastTickArmorStand(false, false, false, 40, true, true, 70.0, true,
                0, false, 0, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, true, false, true, true), "server world");
        require(!TickOpt.canFastTickArmorStand(true, true, false, 40, true, true, 70.0, true,
                0, false, 0, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, true, false, true, true), "dead");
        require(!TickOpt.canFastTickArmorStand(true, false, true, 40, true, true, 70.0, true,
                0, false, 0, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, true, false, true, true), "firstUpdate");
        require(!TickOpt.canFastTickArmorStand(true, false, false, 5, true, true, 70.0, true,
                0, false, 0, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, true, false, true, true), "ticksExisted<=5");
        require(!TickOpt.canFastTickArmorStand(true, false, false, 40, true, false, 70.0, true,
                0, false, 0, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, true, false, true, true), "hasGravity");
        require(!TickOpt.canFastTickArmorStand(true, false, false, 40, true, true, -65.0, true,
                0, false, 0, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, true, false, true, true), "voidY");
        require(!TickOpt.canFastTickArmorStand(true, false, false, 40, true, true, 70.0, false,
                0, false, 0, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, true, false, true, true), "riding");
        require(!TickOpt.canFastTickArmorStand(true, false, false, 40, true, true, 70.0, true,
                3, false, 0, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, true, false, true, true), "interpolation");
        require(!TickOpt.canFastTickArmorStand(true, false, false, 40, true, true, 70.0, true,
                0, true, 0, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, true, false, true, true), "jumping");
        require(!TickOpt.canFastTickArmorStand(true, false, false, 40, true, true, 70.0, true,
                0, false, 1, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, true, false, true, true), "recentlyHit");
        require(!TickOpt.canFastTickArmorStand(true, false, false, 40, true, true, 70.0, true,
                0, false, 0, 0.01, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, true, false, true, true), "motion");
        require(!TickOpt.canFastTickArmorStand(true, false, false, 40, true, true, 70.0, true,
                0, false, 0, 0.0, 0.0, 0.0, false, true, 0, 0, 0, 20.0f, true, false, true, true), "posMoved");
        require(!TickOpt.canFastTickArmorStand(true, false, false, 40, true, true, 70.0, true,
                0, false, 0, 0.0, 0.0, 0.0, true, false, 0, 0, 0, 20.0f, true, false, true, true), "rotMoved");
        require(!TickOpt.canFastTickArmorStand(true, false, false, 40, true, true, 70.0, true,
                0, false, 0, 0.0, 0.0, 0.0, true, true, 1, 0, 0, 20.0f, true, false, true, true), "hurtTime");
        require(!TickOpt.canFastTickArmorStand(true, false, false, 40, true, true, 70.0, true,
                0, false, 0, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 0.0f, true, false, true, true), "zeroHealth");
        require(!TickOpt.canFastTickArmorStand(true, false, false, 40, true, true, 70.0, true,
                0, false, 0, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, false, false, true, true), "nonIdleMotion");
        require(!TickOpt.canFastTickArmorStand(true, false, false, 40, true, true, 70.0, true,
                0, false, 0, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, true, true, true, true), "statusFlag");
        require(!TickOpt.canFastTickArmorStand(true, false, false, 40, true, true, 70.0, true,
                0, false, 0, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, true, false, false, true), "potions");
        require(!TickOpt.canFastTickArmorStand(true, false, false, 40, true, true, 70.0, true,
                0, false, 0, 0.0, 0.0, 0.0, true, true, 0, 0, 0, 20.0f, true, false, true, false), "targets");
    }

    public static void run() {
        try {
            testActiveChunkCache();
            testResumableActiveChunkIterator();
            testCompactDeadParticles();
            testFastEntityCollisionBoxes();
            testFormatCodeIndex();
            testSortVertexData();
            testArmorStandFastTickGuards();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        System.out.println("PASS Wave 6A/8B TickOpt (active-chunk cache + resumable iterator, particle compaction, fast entity collisions, format lookup, stable primitive quad sort, armor stand fast-path)");
    }
}
