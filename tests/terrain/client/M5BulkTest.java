package terrain.client;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumWorldBlockLayer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.EmptyChunk;

/**
 * Unit tests for M5Queue bulk drain: chunkHasEntities direct read, per-column
 * Chunk lookup caching, cleanAt dirty tracking, pre-indexed NativeWalk.adopt,
 * and verifyBulk divergence detection.
 */
final class M5BulkTest {
    private static final class FakeInfo implements M5Queue.Info {
        final RenderChunk section;
        EnumFacing face;
        int bits;

        FakeInfo(RenderChunk section) { this.section = section; }

        @Override public RenderChunk nt$section() { return section; }
        @Override public EnumFacing nt$face() { return face; }
        @Override public int nt$bits() { return bits; }
        @Override public void nt$initialize(EnumFacing face, int path) {
            this.face = face;
            this.bits = path;
        }
    }

    private static final class FakeSection extends RenderChunk
            implements M5Queue.Node, SectionStamp, SectionStamp.Updates {
        final FakeInfo info;
        Chunk chunk;
        int chunkLookups;
        int lastFrame = -1;
        boolean dirty;
        CompiledChunk compiled = CompiledChunk.field_178502_a;
        int[] stamps;
        int slot;

        FakeSection(BlockPos pos, Chunk chunk) {
            super(null, null, pos, 0);
            this.chunk = chunk;
            this.info = new FakeInfo(this);
        }

        // Avoid GL calls from RenderChunk.initModelviewMatrix during construction.
        @Override public void func_178576_a(BlockPos pos) {}

        @Override public boolean func_178577_a(int frame) {
            if (stamps != null) {
                if (stamps[slot] == frame) return false;
                stamps[slot] = frame;
                return true;
            }
            if (lastFrame == frame) return false;
            lastFrame = frame;
            return true;
        }

        @Override public boolean func_178569_m() { return dirty; }

        @Override public void func_178575_a(boolean value) {
            dirty = value;
            SectionSearch.updateFlag(value);
        }

        @Override public CompiledChunk func_178571_g() { return compiled; }

        @Override public Object nt$info() { return info; }

        @Override public Chunk nt$chunk() {
            chunkLookups++;
            return chunk;
        }

        @Override public void nt$attach(int[] stamps, int slot) {
            this.stamps = stamps;
            this.slot = slot;
        }

        @Override public int nt$slot() { return slot; }
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void testChunkHasEntities() {
        Chunk empty = new Chunk(null, 0, 0);
        empty.func_177409_g(false);
        Chunk occupied = new Chunk(null, 1, 0);
        occupied.func_177409_g(true);
        require(!M5Queue.chunkHasEntities(empty), "empty chunk must report false");
        require(M5Queue.chunkHasEntities(occupied), "occupied chunk must report true");
        require(M5Queue.chunkHasEntities(null), "null chunk must default to true");
        occupied.func_177409_g(false);
        require(!M5Queue.chunkHasEntities(occupied), "updated chunk must report false");
    }

    private static void testBulkDrainAndCaching() {
        int width = 3;
        int totalSlots = width * width * 16;
        Chunk[] columns = new Chunk[width * width];
        for (int z = 0; z < width; ++z) {
            for (int x = 0; x < width; ++x) {
                Chunk c = new Chunk(null, x, z);
                // Columns with (x + z) % 2 == 0 have entities
                c.func_177409_g(((x + z) & 1) == 0);
                columns[z * width + x] = c;
            }
        }
        FakeSection[] grid = new FakeSection[totalSlots];
        int[] stamps = new int[totalSlots];
        for (int z = 0; z < width; ++z) {
            for (int y = 0; y < 16; ++y) {
                for (int x = 0; x < width; ++x) {
                    int slot = (z * 16 + y) * width + x;
                    FakeSection s = new FakeSection(new BlockPos(x * 16, y * 16, z * 16), columns[z * width + x]);
                    s.nt$attach(stamps, slot);
                    grid[slot] = s;
                }
            }
        }

        int[] adjacent = new int[totalSlots * 6];
        NativeWalk plan = new NativeWalk(width, grid, adjacent, stamps);
        M5Queue queue = new M5Queue(grid, width, plan);

        // Traverse all 16 vertical sections of column (0,0) [entities=true]
        // and all 16 vertical sections of column (1,0) [entities=false].
        int count = 32;
        int[] slots = new int[count];
        int[] routes = new int[count];
        for (int y = 0; y < 16; ++y) {
            int s0 = (0 * 16 + y) * width + 0; // col 0 (entities=true)
            int s1 = (0 * 16 + y) * width + 1; // col 1 (entities=false)
            slots[y] = s0;
            routes[y] = y == 0 ? 0 : (((EnumFacing.UP.ordinal() + 1) << 6) | (1 << EnumFacing.UP.ordinal()));
            slots[16 + y] = s1;
            routes[16 + y] = (((EnumFacing.EAST.ordinal() + 1) << 6) | (1 << EnumFacing.EAST.ordinal()));
        }

        // Configure varied masks and dirty flags:
        // col 0: y=0 solid (bit 0), y=1 cutout+tile (bits 2|4 = 20), y=2 dirty empty, y=3..15 clean empty
        plan.layers[slots[0]] = 1;
        plan.layers[slots[1]] = 20;
        grid[slots[2]].func_178575_a(true);
        // col 1: y=0 translucent (bit 3 = 8), y=5 tile-only (bit 4 = 16, empty terrain!), y=10 dirty empty
        plan.layers[slots[16]] = 8;
        plan.layers[slots[16 + 5]] = 16;
        grid[slots[16 + 10]].func_178575_a(true);

        plan.setTraversalForTest(count, slots, routes);

        FakeInfo root = new FakeInfo(grid[slots[0]]);
        int ver = Visibility.version();
        int frame = 42;
        queue.prepareForTest(root, frame, count, ver, SectionSearch.updateVersion(), 0, 0, 0);

        List<Object> infos = new ArrayList<>();
        List<Object> entities = new ArrayList<>();
        List<Object> tiles = new ArrayList<>();
        require(M5Queue.drain(queue, infos, entities, tiles), "bulk drain must succeed");
        require(queue.isEmpty(), "queue must be empty after bulk drain");

        // Verify renderInfos: slots[0] (root), slots[1], slots[2] (dirty), slots[16], slots[26] (dirty)
        require(infos.size() == 5, "renderInfos count " + infos.size());
        require(infos.get(0) == root, "root must use original Info instance");
        require(infos.get(1) == grid[slots[1]].info, "infos[1]");
        require(infos.get(2) == grid[slots[2]].info, "infos[2]");
        require(infos.get(3) == grid[slots[16]].info, "infos[3]");
        require(infos.get(4) == grid[slots[26]].info, "infos[4]");

        // Verify renderInfosEntities: all 16 sections in col 0 (entities=true), 0 in col 1 (entities=false)
        require(entities.size() == 16, "renderInfosEntities count " + entities.size());
        require(entities.get(0) == root, "entities[0] must be root");
        for (int y = 1; y < 16; ++y)
            require(entities.get(y) == grid[slots[y]].info, "entities[" + y + "]");

        // Verify renderInfosTileEntities: slots[1] and slots[21] (tile-only empty section!)
        require(tiles.size() == 2, "renderInfosTileEntities count " + tiles.size());
        require(tiles.get(0) == grid[slots[1]].info && tiles.get(1) == grid[slots[21]].info, "tile infos");

        // Verify info face/bits initialized on added entries
        require(grid[slots[1]].info.nt$face() == EnumFacing.UP
                && grid[slots[1]].info.nt$bits() == (1 << EnumFacing.UP.ordinal()), "info route initialized");
        require(grid[slots[21]].info.nt$face() == EnumFacing.EAST
                && grid[slots[21]].info.nt$bits() == (1 << EnumFacing.EAST.ordinal()), "tile-only route initialized");

        // Verify frame stamps written for all i = 1..count-1
        for (int i = 1; i < count; ++i)
            require(stamps[slots[i]] == frame, "missing stamp at " + i);

        // Verify column caching: only 1 nt$chunk() lookup per 16-section column!
        int col0Lookups = 0, col1Lookups = 0;
        for (int y = 0; y < 16; ++y) {
            col0Lookups += grid[slots[y]].chunkLookups;
            col1Lookups += grid[slots[16 + y]].chunkLookups;
        }
        require(col0Lookups == 1 && col1Lookups == 1,
                "expected 1 chunk lookup per 16-section column, got " + col0Lookups + "/" + col1Lookups);

        // Verify pre-indexed NativeWalk.adopt(infos) O(1) fast path & layer subsets!
        require(plan.adopt(infos), "pre-indexed adopt must succeed");
        // SOLID (0): index 0 (slots[0])
        require(plan.subsetCountForTest(EnumWorldBlockLayer.SOLID.ordinal()) == 1
                && plan.subsetEntryForTest(0, 0) == 0, "SOLID subset");
        // CUTOUT (2): index 1 (slots[1])
        require(plan.subsetCountForTest(EnumWorldBlockLayer.CUTOUT.ordinal()) == 1
                && plan.subsetEntryForTest(2, 0) == 1, "CUTOUT subset");
        // TRANSLUCENT (3): index 3 (slots[16])
        require(plan.subsetCountForTest(EnumWorldBlockLayer.TRANSLUCENT.ordinal()) == 1
                && plan.subsetEntryForTest(3, 0) == 3, "TRANSLUCENT subset");
        // TILES (4) within renderInfos: index 1 (slots[1]); slots[21] isn't in renderInfos
        require(plan.subsetCountForTest(4) == 1 && plan.subsetEntryForTest(4, 0) == 1, "TILES subset");

        // Verify cleanAt cache invalidation when a clean section becomes dirty!
        grid[slots[16 + 7]].func_178575_a(true);
        plan.setTraversalForTest(count, slots, routes);
        queue.prepareForTest(root, frame + 1, count, ver, SectionSearch.updateVersion(), 0, 0, 0);
        infos.clear();
        entities.clear();
        tiles.clear();
        require(M5Queue.drain(queue, infos, entities, tiles), "second bulk drain");
        require(infos.size() == 6 && infos.contains(grid[slots[16 + 7]].info),
                "newly dirty section must appear after updateFlag(true)");

        // Verify verifyBulk passes when lists match and throws AssertionError on divergence!
        plan.setTraversalForTest(count, slots, routes);
        queue.prepareForTest(root, frame + 1, count, ver, SectionSearch.updateVersion(), 0, 0, 0);
        queue.verifyBulk(infos, entities, tiles);

        List<Object> badInfos = new ArrayList<>(infos);
        badInfos.remove(badInfos.size() - 1);
        boolean caught = false;
        try {
            queue.verifyBulk(badInfos, entities, tiles);
        } catch (AssertionError expected) {
            caught = true;
        }
        require(caught, "verifyBulk must throw AssertionError on renderInfos divergence");

        List<Object> badTiles = new ArrayList<>(tiles);
        badTiles.set(0, root);
        caught = false;
        try {
            queue.verifyBulk(infos, entities, badTiles);
        } catch (AssertionError expected) {
            caught = true;
        }
        // Verify markRejected bulk stamping
        int[] rej = { slots[3], slots[4], slots[16 + 2] };
        plan.setRejectedForTest(rej);
        plan.markRejected(frame + 7);
        for (int s : rej) require(stamps[s] == frame + 7, "markRejected missed stamp for slot " + s);

        // Verify fallback adopt(infos) after clearAdopt() produces identical subsets
        plan.clearAdopt();
        require(plan.adopt(infos), "fallback adopt after clearAdopt must succeed");
        require(plan.subsetCountForTest(0) == 1 && plan.subsetEntryForTest(0, 0) == 0, "fallback SOLID");
        require(plan.subsetCountForTest(2) == 1 && plan.subsetEntryForTest(2, 0) == 1, "fallback CUTOUT");
        require(plan.subsetCountForTest(3) == 1 && plan.subsetEntryForTest(3, 0) == 3, "fallback TRANSLUCENT");
        require(plan.subsetCountForTest(4) == 1 && plan.subsetEntryForTest(4, 0) == 1, "fallback TILES");

        // Verify stale-version drain (fresh == false -> finishAdopt indexed=false -> adopt reindexes)
        plan.setTraversalForTest(count, slots, routes);
        queue.prepareForTest(root, frame + 2, count, ver - 1, SectionSearch.updateVersion(), 0, 0, 0);
        List<Object> staleInfos = new ArrayList<>();
        List<Object> staleEntities = new ArrayList<>();
        List<Object> staleTiles = new ArrayList<>();
        require(M5Queue.drain(queue, staleInfos, staleEntities, staleTiles), "stale drain must succeed");
        require(plan.adopt(staleInfos), "adopt after stale drain must reindex");
        // In stale mode, CompiledChunk.DUMMY is empty so only dirty sections + root-if-dirty appear;
        // verify subset counts match layer masks of adopted staleInfos.
        int expectedSolid = 0;
        for (Object o : staleInfos) {
            int sl = ((FakeSection) ((M5Queue.Info) o).nt$section()).slot;
            if ((plan.layers[sl] & 1) != 0) expectedSolid++;
        }
        require(plan.subsetCountForTest(0) == expectedSolid, "reindexed SOLID count after stale drain");

        // Verify empty traversal (total == 0) clears subset counts cleanly
        plan.setTraversalForTest(0, slots, routes);
        queue.prepareForTest(root, frame + 3, 0, ver, SectionSearch.updateVersion(), 0, 0, 0);
        List<Object> emptyInfos = new ArrayList<>();
        require(M5Queue.drain(queue, emptyInfos, new ArrayList<>(), new ArrayList<>()), "empty drain");
        require(emptyInfos.isEmpty(), "empty drain must produce empty infos");
        require(plan.adopt(emptyInfos), "adopt empty infos");
        for (int l = 0; l < 5; ++l)
            require(plan.subsetCountForTest(l) == 0, "empty drain subset count " + l);

        // Verify large traversal (> 256 entries) exercises subset buffer growth and exact ordering
        testLargeSubsetBufferGrowth();
    }

    private static void testLargeSubsetBufferGrowth() {
        int width = 5; // 5 * 5 * 16 = 400 slots (> 256 initial subset buffer)
        int totalSlots = width * width * 16;
        Chunk[] columns = new Chunk[width * width];
        for (int i = 0; i < columns.length; ++i) {
            Chunk c = new Chunk(null, i % width, i / width);
            c.func_177409_g((i & 1) == 0);
            columns[i] = c;
        }
        FakeSection[] grid = new FakeSection[totalSlots];
        int[] stamps = new int[totalSlots];
        int[] slots = new int[totalSlots];
        int[] routes = new int[totalSlots];
        for (int z = 0; z < width; ++z) {
            for (int y = 0; y < 16; ++y) {
                for (int x = 0; x < width; ++x) {
                    int slot = (z * 16 + y) * width + x;
                    FakeSection s = new FakeSection(new BlockPos(x * 16, y * 16, z * 16), columns[z * width + x]);
                    s.nt$attach(stamps, slot);
                    grid[slot] = s;
                    slots[slot] = slot;
                    routes[slot] = slot == 0 ? 0 : (((EnumFacing.UP.ordinal() + 1) << 6) | 2);
                }
            }
        }
        NativeWalk plan = new NativeWalk(width, grid, new int[totalSlots * 6], stamps);
        M5Queue queue = new M5Queue(grid, width, plan);
        int[] expectedCounts = new int[5];
        for (int i = 0; i < totalSlots; ++i) {
            byte mask = (byte) ((i % 31) + 1); // bits 0..4 varied, always >= 1
            plan.layers[i] = mask;
            if ((mask & 15) != 0) {
                for (int l = 0; l < 5; ++l) if ((mask & (1 << l)) != 0) expectedCounts[l]++;
            }
        }
        plan.setTraversalForTest(totalSlots, slots, routes);
        FakeInfo root = new FakeInfo(grid[0]);
        queue.prepareForTest(root, 99, totalSlots, Visibility.version(), SectionSearch.updateVersion(), 0, 0, 0);
        List<Object> infos = new ArrayList<>();
        List<Object> entities = new ArrayList<>();
        List<Object> tiles = new ArrayList<>();
        require(M5Queue.drain(queue, infos, entities, tiles), "large bulk drain");
        require(plan.adopt(infos), "large pre-indexed adopt");
        for (int l = 0; l < 5; ++l) {
            require(plan.subsetCountForTest(l) == expectedCounts[l],
                    "large subset " + l + " count " + plan.subsetCountForTest(l) + " != " + expectedCounts[l]);
        }
        // Check first and last entry of SOLID subset match renderInfos indices
        int solidLen = plan.subsetCountForTest(0);
        require(solidLen > 100, "expected >100 solid entries");
        int lastSolidIdx = plan.subsetEntryForTest(0, solidLen - 1);
        FakeSection lastSolidSec = (FakeSection) ((M5Queue.Info) infos.get(lastSolidIdx)).nt$section();
        require((plan.layers[lastSolidSec.slot] & 1) != 0, "last solid subset entry must have SOLID bit");
    }

    private static void testUnloadedColumnCache() {
        // Verify isUnloadedEmpty classification
        EmptyChunk empty = new EmptyChunk(null, 0, 0);
        require(M5Queue.isUnloadedEmpty(empty), "unloaded EmptyChunk must be classified unloaded");
        EmptyChunk loadedEmpty = new EmptyChunk(null, 0, 0);
        loadedEmpty.func_177417_c(true);
        require(!M5Queue.isUnloadedEmpty(loadedEmpty), "loaded EmptyChunk must not be classified unloaded");
        Chunk realChunk = new Chunk(null, 0, 0);
        require(!M5Queue.isUnloadedEmpty(realChunk), "real Chunk must not be classified unloaded");
        require(!M5Queue.isUnloadedEmpty(null), "null Chunk must not be classified unloaded");

        int width = 3;
        int totalSlots = width * width * 16;
        // col 0: loaded chunk with entities; col 1: loaded chunk without entities; col 2: unloaded EmptyChunk
        Chunk col0Chunk = new Chunk(null, 0, 0);
        col0Chunk.func_177417_c(true);
        col0Chunk.func_177409_g(true);
        Chunk col1Chunk = new Chunk(null, 1, 0);
        col1Chunk.func_177417_c(true);
        col1Chunk.func_177409_g(false);
        EmptyChunk col2Empty = new EmptyChunk(null, 0, 0);

        FakeSection[] grid = new FakeSection[totalSlots];
        int[] stamps = new int[totalSlots];
        for (int z = 0; z < width; ++z) {
            for (int y = 0; y < 16; ++y) {
                for (int x = 0; x < width; ++x) {
                    int slot = (z * 16 + y) * width + x;
                    Chunk c = (z == 0 && x == 0) ? col0Chunk : (z == 0 && x == 1) ? col1Chunk : col2Empty;
                    FakeSection s = new FakeSection(new BlockPos(x * 16, y * 16, z * 16), c);
                    s.nt$attach(stamps, slot);
                    grid[slot] = s;
                }
            }
        }

        NativeWalk plan = new NativeWalk(width, grid, new int[totalSlots * 6], stamps);
        M5Queue queue = new M5Queue(grid, width, plan);

        // Traverse all 16 vertical sections of col 0, col 1, and col 2 (48 sections).
        int count = 48;
        int[] slots = new int[count];
        int[] routes = new int[count];
        for (int y = 0; y < 16; ++y) {
            slots[y] = y * width;
            routes[y] = y == 0 ? 0 : (((EnumFacing.UP.ordinal() + 1) << 6) | 2);
            slots[16 + y] = y * width + 1;
            routes[16 + y] = (((EnumFacing.EAST.ordinal() + 1) << 6) | 4);
            slots[32 + y] = y * width + 2;
            routes[32 + y] = (((EnumFacing.EAST.ordinal() + 1) << 6) | 4);
        }

        FakeInfo root = new FakeInfo(grid[slots[0]]);
        int ver = Visibility.version();
        List<Object> infos = new ArrayList<>();
        List<Object> entities = new ArrayList<>();
        List<Object> tiles = new ArrayList<>();

        // Frame 1: first drain queries each column once and records col 2 as unloaded.
        plan.setTraversalForTest(count, slots, routes);
        queue.prepareForTest(root, 100, count, ver, SectionSearch.updateVersion(), 0, 0, 0);
        require(M5Queue.drain(queue, infos, entities, tiles), "unloaded test frame 1 drain");
        require(entities.size() == 16, "frame 1 entities count " + entities.size());
        int c0 = 0, c1 = 0, c2 = 0;
        for (int y = 0; y < 16; ++y) {
            c0 += grid[slots[y]].chunkLookups;
            c1 += grid[slots[16 + y]].chunkLookups;
            c2 += grid[slots[32 + y]].chunkLookups;
            grid[slots[y]].chunkLookups = 0;
            grid[slots[16 + y]].chunkLookups = 0;
            grid[slots[32 + y]].chunkLookups = 0;
        }
        require(c0 == 1 && c1 == 1 && c2 == 1, "frame 1 expected 1/1/1 lookups, got " + c0 + "/" + c1 + "/" + c2);

        // Frame 2 (same chunkEpoch): loaded columns re-check once, unloaded col 2 has ZERO nt$chunk() calls!
        infos.clear(); entities.clear(); tiles.clear();
        plan.setTraversalForTest(count, slots, routes);
        queue.prepareForTest(root, 101, count, ver, SectionSearch.updateVersion(), 0, 0, 0);
        require(M5Queue.drain(queue, infos, entities, tiles), "unloaded test frame 2 drain");
        require(entities.size() == 16, "frame 2 entities count " + entities.size());
        c0 = c1 = c2 = 0;
        for (int y = 0; y < 16; ++y) {
            c0 += grid[slots[y]].chunkLookups;
            c1 += grid[slots[16 + y]].chunkLookups;
            c2 += grid[slots[32 + y]].chunkLookups;
            grid[slots[y]].chunkLookups = 0;
            grid[slots[16 + y]].chunkLookups = 0;
            grid[slots[32 + y]].chunkLookups = 0;
        }
        require(c0 == 1 && c1 == 1 && c2 == 0,
                "frame 2 expected 1/1/0 lookups (col 2 cached unloaded), got " + c0 + "/" + c1 + "/" + c2);

        // Now simulate a real chunk loading into col 2 with entities + SectionSearch.chunkChanged()!
        Chunk col2Loaded = new Chunk(null, 2, 0);
        col2Loaded.func_177417_c(true);
        col2Loaded.func_177409_g(true);
        for (int y = 0; y < 16; ++y) grid[slots[32 + y]].chunk = col2Loaded;
        SectionSearch.chunkChanged();

        infos.clear(); entities.clear(); tiles.clear();
        plan.setTraversalForTest(count, slots, routes);
        queue.prepareForTest(root, 102, count, ver, SectionSearch.updateVersion(), 0, 0, 0);
        require(M5Queue.drain(queue, infos, entities, tiles), "unloaded test frame 3 drain");
        require(entities.size() == 32, "newly loaded col 2 with entities must appear, got " + entities.size());
        c2 = 0;
        for (int y = 0; y < 16; ++y) {
            c2 += grid[slots[32 + y]].chunkLookups;
            grid[slots[32 + y]].chunkLookups = 0;
        }
        require(c2 == 1, "col 2 must be re-queried after chunkChanged(), got " + c2);

        // Verify SectionSearch.moved() also invalidates unloadedAt cache!
        for (int y = 0; y < 16; ++y) grid[slots[32 + y]].chunk = col2Empty;
        SectionSearch.chunkChanged();
        infos.clear(); entities.clear(); tiles.clear();
        plan.setTraversalForTest(count, slots, routes);
        queue.prepareForTest(root, 103, count, ver, SectionSearch.updateVersion(), 0, 0, 0);
        require(M5Queue.drain(queue, infos, entities, tiles), "unloaded test frame 4 drain");
        for (int y = 0; y < 16; ++y) grid[slots[32 + y]].chunkLookups = 0;

        SectionSearch.moved();
        infos.clear(); entities.clear(); tiles.clear();
        plan.setTraversalForTest(count, slots, routes);
        queue.prepareForTest(root, 104, count, ver, SectionSearch.updateVersion(), 0, 0, 0);
        require(M5Queue.drain(queue, infos, entities, tiles), "unloaded test frame 5 drain");
        c2 = 0;
        for (int y = 0; y < 16; ++y) c2 += grid[slots[32 + y]].chunkLookups;
        require(c2 == 1, "SectionSearch.moved() must invalidate unloadedAt cache, got " + c2);

        // Verify verifyBulk throws AssertionError if a cached-unloaded column silently becomes loaded!
        // Frame 5 just populated unloadedAt[col2]. Replace col2 chunk WITHOUT bumping chunkEpoch:
        for (int y = 0; y < 16; ++y) grid[slots[32 + y]].chunk = col2Loaded;
        plan.setTraversalForTest(count, slots, routes);
        queue.prepareForTest(root, 105, count, ver, SectionSearch.updateVersion(), 0, 0, 0);
        boolean caughtStale = false;
        try {
            queue.verifyBulk(infos, entities, tiles);
        } catch (AssertionError expected) {
            caughtStale = true;
        }
        require(caughtStale, "verifyBulk must throw AssertionError if unloadedAt missed a loaded chunk");
    }

    static void run() {
        testChunkHasEntities();
        testBulkDrainAndCaching();
        testUnloadedColumnCache();
        System.out.println("PASS M5Queue bulk drain, column Chunk cache, unloaded-col cache, cleanAt tracking, pre-indexed adopt and audit");
    }

    private M5BulkTest() {}
}
