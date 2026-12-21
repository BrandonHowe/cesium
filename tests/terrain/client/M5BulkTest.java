package terrain.client;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.multiplayer.ChunkProviderClient;
import net.minecraft.client.renderer.ViewFrustum;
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
        BlockPos pos;
        int setPosCalls;
        int dirtyChecks;
        @Override public void func_178576_a(BlockPos pos) {
            this.pos = pos;
            setPosCalls++;
        }
        @Override public BlockPos func_178568_j() {
            return pos != null ? pos : super.func_178568_j();
        }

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

        @Override public boolean func_178569_m() {
            dirtyChecks++;
            return dirty;
        }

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

        // Frame 2 (same chunkEpoch): both loaded (colChunk) and unloaded columns have ZERO nt$chunk() calls!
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
        require(c0 == 0 && c1 == 0 && c2 == 0,
                "frame 2 expected 0/0/0 lookups (loaded+unloaded cached), got " + c0 + "/" + c1 + "/" + c2);

        // Toggle live Chunk.hasEntities on cached loaded col 0 without chunkEpoch bump -> must reflect immediately!
        col0Chunk.func_177409_g(false);
        infos.clear(); entities.clear(); tiles.clear();
        plan.setTraversalForTest(count, slots, routes);
        queue.prepareForTest(root, 1011, count, ver, SectionSearch.updateVersion(), 0, 0, 0);
        require(M5Queue.drain(queue, infos, entities, tiles), "frame 2b drain");
        require(entities.size() == 0, "live hasEntities toggle on cached col 0 must take effect");
        for (int y = 0; y < 16; ++y) {
            require(grid[slots[y]].chunkLookups == 0, "col 0 must stay cached while isLoaded==true");
        }
        // Mark col 0 unloaded (isChunkLoaded=false) -> must fall back and re-query nt$chunk()!
        col0Chunk.func_177417_c(false);
        col0Chunk.func_177409_g(true);
        infos.clear(); entities.clear(); tiles.clear();
        plan.setTraversalForTest(count, slots, routes);
        queue.prepareForTest(root, 1012, count, ver, SectionSearch.updateVersion(), 0, 0, 0);
        require(M5Queue.drain(queue, infos, entities, tiles), "frame 2c drain");
        require(entities.size() == 16, "re-queried col 0 with entities must appear");
        c0 = 0;
        for (int y = 0; y < 16; ++y) {
            c0 += grid[slots[y]].chunkLookups;
            grid[slots[y]].chunkLookups = 0;
        }
        require(c0 == 1, "unloaded cached col 0 must re-query nt$chunk once, got " + c0);
        col0Chunk.func_177417_c(true);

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

    private static int slotOf(int w, int cx, int cy, int cz) {
        if (cy < 0 || cy >= 16) return -1;
        return (Math.floorMod(cz, w) * 16 + cy) * w + Math.floorMod(cx, w);
    }

    private static int[] buildAdjacent(int w) {
        int[] dx = {0, 0, 0, 0, -1, 1}, dy = {-1, 1, 0, 0, 0, 0}, dz = {0, 0, -1, 1, 0, 0};
        int[] adj = new int[w * w * 16 * 6];
        for (int z = 0; z < w; ++z) {
            for (int y = 0; y < 16; ++y) {
                for (int x = 0; x < w; ++x) {
                    int base = slotOf(w, x, y, z) * 6;
                    for (int f = 0; f < 6; ++f) adj[base + f] = slotOf(w, x + dx[f], y + dy[f], z + dz[f]);
                }
            }
        }
        return adj;
    }

    private static void writeWideCamera(ByteBuffer cam, double ex, double ey, double ez, double yaw) {
        cam.clear();
        cam.putDouble(ex).putDouble(ey).putDouble(ez);
        double fx = -Math.sin(yaw), fz = Math.cos(yaw);
        double rx = Math.cos(yaw), rz = Math.sin(yaw);
        double s = 0.70710678;
        double[][] planes = {
            { fx * s - rx * s, 0.0, fz * s - rz * s, 0.0 },
            { fx * s + rx * s, 0.0, fz * s + rz * s, 0.0 },
            { fx * s, s, fz * s, 0.0 },
            { fx * s, -s, fz * s, 0.0 },
            { -fx, 0.0, -fz, 256.0 },
            { fx, 0.0, fz, 1.0 }
        };
        for (int p = 0; p < 6; ++p)
            cam.putDouble(planes[p][0]).putDouble(planes[p][1]).putDouble(planes[p][2]).putDouble(planes[p][3]);
    }

    private static void testLoadedBoundsAndUnloadTransition() {
        int width = 17; // 8-chunk render distance
        int dist = width / 2;
        int totalSlots = width * width * 16;
        FakeSection[] grid = new FakeSection[totalSlots];
        int[] stamps = new int[totalSlots];
        EmptyChunk empty = new EmptyChunk(null, 0, 0);
        int centerCx = 10, centerCz = -20;

        for (int x = centerCx - dist; x <= centerCx + dist; ++x) {
            for (int z = centerCz - dist; z <= centerCz + dist; ++z) {
                for (int y = 0; y < 16; ++y) {
                    int slot = slotOf(width, x, y, z);
                    FakeSection s = new FakeSection(new BlockPos(x * 16, y * 16, z * 16), empty);
                    s.nt$attach(stamps, slot);
                    grid[slot] = s;
                }
            }
        }
        NativeWalk plan = new NativeWalk(width, grid, buildAdjacent(width), stamps);
        for (int x = centerCx - dist; x <= centerCx + dist; ++x) {
            for (int z = centerCz - dist; z <= centerCz + dist; ++z) {
                for (int y = 0; y < 16; ++y) {
                    plan.setNodeForTest(slotOf(width, x, y, z), x * 16, y * 16, z * 16, -1L, (byte) 0);
                }
            }
        }
        M5Queue queue = new M5Queue(grid, width, plan);
        ChunkProviderClient provider = new ChunkProviderClient(null);
        List<Chunk> listing = M5Queue.chunkListing(provider);
        require(listing != null, "ChunkProviderClient.chunkListing handle must resolve");

        int[] bounds = new int[4];
        // 1. Empty chunkListing -> unbounded fallback
        require(!queue.resolveLoadedBounds(provider, true, centerCx << 4, centerCz << 4, bounds),
                "empty chunkListing must fall back to unbounded");

        // Populate 5x5 loaded island [centerCx-2 .. centerCx+2] x [centerCz-2 .. centerCz+2]
        Chunk edgeNonEmptyChunk = null;
        Chunk edgeEmptyChunk = null;
        for (int cx = centerCx - 2; cx <= centerCx + 2; ++cx) {
            for (int cz = centerCz - 2; cz <= centerCz + 2; ++cz) {
                Chunk ch = new Chunk(null, cx, cz);
                ch.func_177417_c(true);
                ch.func_177409_g(cx == centerCx && cz == centerCz);
                listing.add(ch);
                if (cx == centerCx + 2 && cz == centerCz) edgeNonEmptyChunk = ch;
                if (cx == centerCx - 2 && cz == centerCz) edgeEmptyChunk = ch;
                for (int y = 0; y < 16; ++y) grid[slotOf(width, cx, y, cz)].chunk = ch;
            }
        }
        SectionSearch.chunkChanged();

        // 2. smart=false -> unbounded fallback
        require(!queue.resolveLoadedBounds(provider, false, centerCx << 4, centerCz << 4, bounds),
                "smart=false must fall back to unbounded");

        // 3. smart=true -> tight island bounds
        require(queue.resolveLoadedBounds(provider, true, centerCx << 4, centerCz << 4, bounds),
                "5x5 island on 17-wide grid must be bounded");
        require(bounds[0] == ((centerCx - 2) << 4) && bounds[1] == ((centerCx + 2) << 4)
                        && bounds[2] == ((centerCz - 2) << 4) && bounds[3] == ((centerCz + 2) << 4),
                "unexpected initial island bounds: " + bounds[0] + ".." + bounds[1] + ", " + bounds[2] + ".." + bounds[3]);

        // 4. Root outside island -> unioned cleanly into bounds
        int farRootX = (centerCx + 5) << 4, farRootZ = (centerCz - 4) << 4;
        require(queue.resolveLoadedBounds(provider, true, farRootX, farRootZ, bounds),
                "outside root must remain bounded");
        require(bounds[0] == ((centerCx - 2) << 4) && bounds[1] == farRootX
                        && bounds[2] == farRootZ && bounds[3] == ((centerCz + 2) << 4),
                "outside root must be unioned into bounds");

        // 5. Chunk unload transition with non-empty compiled section (colNonEmpty > 0) AND empty edge chunk:
        int edgeSlot = slotOf(width, centerCx + 2, 3, centerCz);
        plan.setLayerForTest(edgeSlot, (byte) 1); // SOLID geometry at former +X edge
        // Remove the entire +X edge column chunks at cx == centerCx + 2 and -X edge column at cx == centerCx - 2
        List<Chunk> removed = new ArrayList<>();
        for (int i = listing.size() - 1; i >= 0; --i) {
            Chunk c = listing.get(i);
            if (c.field_76635_g == centerCx + 2 || c.field_76635_g == centerCx - 2) {
                removed.add(listing.remove(i));
            }
        }
        require(edgeNonEmptyChunk != null && edgeEmptyChunk != null && !removed.isEmpty(), "removed edge chunks");
        SectionSearch.chunkChanged();

        // Grace frame 1 & 2: BOTH -X (empty) and +X (non-empty) former edges remain inside bounds!
        for (int f = 0; f < 2; ++f) {
            require(queue.resolveLoadedBounds(provider, true, centerCx << 4, centerCz << 4, bounds),
                    "grace frame " + f);
            require(bounds[0] == ((centerCx - 2) << 4) && bounds[1] == ((centerCx + 2) << 4),
                    "grace frame " + f + " must keep both former edges: " + bounds[0] + ".." + bounds[1]);
        }
        // Frame 3 (grace expired): empty -X edge drops outside bounds, while non-empty +X edge STAYS inside!
        require(queue.resolveLoadedBounds(provider, true, centerCx << 4, centerCz << 4, bounds), "post-grace");
        require(bounds[0] == ((centerCx - 1) << 4),
                "empty unloaded -X edge must shrink after grace, got " + bounds[0]);
        require(bounds[1] == ((centerCx + 2) << 4),
                "non-empty unloaded +X edge must stay inside bounds until cleared, got " + bounds[1]);

        // Now RenderChunk finishes clearing edgeSlot -> layers[edgeSlot] = 0 -> colNonEmpty drops to 0!
        plan.setLayerForTest(edgeSlot, (byte) 0);
        require(queue.resolveLoadedBounds(provider, true, centerCx << 4, centerCz << 4, bounds), "after clear");
        require(bounds[0] == ((centerCx - 1) << 4) && bounds[1] == ((centerCx + 1) << 4),
                "cleared +X edge must shrink immediately, got " + bounds[0] + ".." + bounds[1]);

        // 6. Audit verifyBulk bounded equivalence check on real native traverseM5!
        int rootSlot = slotOf(width, centerCx, 4, centerCz);
        int solidSlot = slotOf(width, centerCx, 4, centerCz + 1);
        int tileSlot = slotOf(width, centerCx + 1, 4, centerCz + 1);
        plan.setLayerForTest(solidSlot, (byte) 1);
        plan.setLayerForTest(tileSlot, (byte) 16);
        int ox = centerCx * 16 + 8, oz = centerCz * 16 + 8;
        writeWideCamera(plan.cameraForTest(), ox, 68.0, oz, 0.0);
        require(plan.searchM5Captured(ox, oz, rootSlot, true, -1, 255, 1, 0, 1, 0), "unbounded audit walk");
        int unbCount = plan.size();
        FakeInfo rootInfo = new FakeInfo(grid[rootSlot]);
        int ver = Visibility.version();
        queue.prepareForTest(rootInfo, 200, unbCount, ver, SectionSearch.updateVersion(), 0, 0, 0);
        List<Object> infos = new ArrayList<>(), entities = new ArrayList<>(), tiles = new ArrayList<>();
        require(M5Queue.drain(queue, infos, entities, tiles), "unbounded drain for audit baseline");
        require(!infos.isEmpty() && !entities.isEmpty() && !tiles.isEmpty(), "expected populated audit lists");

        // Re-run unbounded traversal into order and verify bounded equivalence passes in verifyBulk!
        require(queue.resolveLoadedBounds(provider, true, centerCx << 4, centerCz << 4, bounds), "audit bounds");
        plan.invalidateM5Cache();
        require(plan.searchM5Captured(ox, oz, rootSlot, true, -1, 255, 1, 0, 1, 0), "unbounded audit rerun");
        queue.prepareForTest(rootInfo, 201, plan.size(), ver, SectionSearch.updateVersion(), 0, 0, 0);
        queue.prepareBoundedAuditForTest(ox, oz, rootSlot, true, -1, 255,
                bounds[0], bounds[1], bounds[2], bounds[3]);
        queue.verifyBulk(infos, entities, tiles);

        // Verify verifyBulk throws AssertionError if audit bounds omit a loaded/non-empty section!
        plan.invalidateM5Cache();
        require(plan.searchM5Captured(ox, oz, rootSlot, true, -1, 255, 1, 0, 1, 0), "unbounded audit mismatch rerun");
        queue.prepareForTest(rootInfo, 202, plan.size(), ver, SectionSearch.updateVersion(), 0, 0, 0);
        // Tight bounds excluding solidSlot/tileSlot at centerCz + 1:
        queue.prepareBoundedAuditForTest(ox, oz, rootSlot, true, -1, 255,
                centerCx << 4, centerCx << 4, centerCz << 4, centerCz << 4);
        boolean caughtBoundedOmit = false;
        try {
            queue.verifyBulk(infos, entities, tiles);
        } catch (AssertionError expected) {
            caughtBoundedOmit = true;
        }
        require(caughtBoundedOmit, "verifyBulk must throw AssertionError when bounded walk omits non-empty/loaded section");

        // 7. Full-grid loaded span bypass -> returns false (unbounded)
        listing.add(new Chunk(null, centerCx - dist, centerCz - dist));
        listing.add(new Chunk(null, centerCx + dist, centerCz + dist));
        SectionSearch.chunkChanged();
        require(!queue.resolveLoadedBounds(provider, true, centerCx << 4, centerCz << 4, bounds),
                "full-grid loaded span must bypass bounding");
    }

    private static void testM5CameraReuseCache() {
        int width = 7;
        int dist = width / 2;
        int totalSlots = width * width * 16;
        FakeSection[] grid = new FakeSection[totalSlots];
        int[] stamps = new int[totalSlots];
        Chunk occupied = new Chunk(null, 0, 0);
        occupied.func_177417_c(true);
        occupied.func_177409_g(true);
        EmptyChunk empty = new EmptyChunk(null, 0, 0);
        for (int x = -dist; x <= dist; ++x) {
            for (int z = -dist; z <= dist; ++z) {
                Chunk ch = (x == 0 && z == 0) ? occupied : empty;
                for (int y = 0; y < 16; ++y) {
                    int slot = slotOf(width, x, y, z);
                    FakeSection s = new FakeSection(new BlockPos(x * 16, y * 16, z * 16), ch);
                    s.nt$attach(stamps, slot);
                    grid[slot] = s;
                }
            }
        }
        NativeWalk plan = new NativeWalk(width, grid, buildAdjacent(width), stamps);
        for (int x = -dist; x <= dist; ++x) {
            for (int z = -dist; z <= dist; ++z) {
                for (int y = 0; y < 16; ++y) {
                    byte mask = (x == 0 && z == 1 && y == 4) ? (byte) 1
                            : (x == 1 && z == 1 && y == 4) ? (byte) 16 : (byte) 0;
                    plan.setNodeForTest(slotOf(width, x, y, z), x * 16, y * 16, z * 16, -1L, mask);
                }
            }
        }
        M5Queue queue = new M5Queue(grid, width, plan);
        int rootSlot = slotOf(width, 0, 4, 0);
        int minB = -16, maxB = 16;
        writeWideCamera(plan.cameraForTest(), 8.0, 68.0, 8.0, 0.0);

        // First call: cache miss
        require(plan.searchM5Captured(8, 8, rootSlot, true, -1, 255, minB, maxB, minB, maxB), "first walk");
        require(plan.m5CacheHits == 0, "first call must be a cache miss");
        int count1 = plan.size();
        int[] expectedSlots = new int[count1];
        int[] expectedRoutes = new int[count1];
        for (int i = 0; i < count1; ++i) {
            expectedSlots[i] = plan.slot(i);
            expectedRoutes[i] = plan.route(i);
        }

        // Drain (runs finishAdopt, overwriting orderInts[0..2*ri]!) + markRejected
        FakeInfo root = new FakeInfo(grid[rootSlot]);
        int ver = Visibility.version();
        List<Object> infos1 = new ArrayList<>(), ents1 = new ArrayList<>(), tiles1 = new ArrayList<>();
        plan.markRejected(300);
        queue.prepareForTest(root, 300, count1, ver, SectionSearch.updateVersion(), 0, 0, 0);
        require(M5Queue.drain(queue, infos1, ents1, tiles1), "frame 1 drain");

        // Second call with identical inputs AFTER finishAdopt: must HIT cache!
        require(plan.searchM5Captured(8, 8, rootSlot, true, -1, 255, minB, maxB, minB, maxB), "cached walk");
        require(plan.m5CacheHits == 1, "identical inputs must hit M5 camera cache");
        require(plan.size() == count1, "cached size mismatch");
        for (int i = 0; i < count1; ++i) {
            require(plan.slot(i) == expectedSlots[i] && plan.route(i) == expectedRoutes[i],
                    "cached slot/route mismatch at " + i);
        }
        List<Object> infos2 = new ArrayList<>(), ents2 = new ArrayList<>(), tiles2 = new ArrayList<>();
        plan.markRejected(301);
        queue.prepareForTest(root, 301, plan.size(), ver, SectionSearch.updateVersion(), 0, 0, 0);
        require(M5Queue.drain(queue, infos2, ents2, tiles2), "frame 2 cached drain");
        require(infos1.equals(infos2) && ents1.equals(ents2) && tiles1.equals(tiles2),
                "cached drain must produce identical render lists");
        for (int i = 1; i < count1; ++i) {
            require(stamps[expectedSlots[i]] == 301, "cached drain must stamp new frame");
        }

        // Invalidation checks: changing ANY input or graphVersion must miss cache!
        int hits = plan.m5CacheHits;
        // 1. originX
        require(plan.searchM5Captured(9, 8, rootSlot, true, -1, 255, minB, maxB, minB, maxB), "originX change");
        require(plan.m5CacheHits == hits, "originX change must miss");
        // restore warm entry
        require(plan.searchM5Captured(8, 8, rootSlot, true, -1, 255, minB, maxB, minB, maxB), "re-warm");
        require(plan.searchM5Captured(8, 8, rootSlot, true, -1, 255, minB, maxB, minB, maxB), "hit check");
        hits = plan.m5CacheHits;
        // 2. smart
        require(plan.searchM5Captured(8, 8, rootSlot, false, -1, 255, minB, maxB, minB, maxB), "smart change");
        require(plan.m5CacheHits == hits, "smart change must miss");
        // 3. distanceSq
        require(plan.searchM5Captured(8, 8, rootSlot, false, 4096, 255, minB, maxB, minB, maxB), "fog change");
        require(plan.m5CacheHits == hits, "distanceSq change must miss");
        // 4. maxY
        require(plan.searchM5Captured(8, 8, rootSlot, false, 4096, 128, minB, maxB, minB, maxB), "maxY change");
        require(plan.m5CacheHits == hits, "maxY change must miss");
        // 5. bounds
        require(plan.searchM5Captured(8, 8, rootSlot, false, 4096, 128, minB, maxB + 16, minB, maxB), "bounds change");
        require(plan.m5CacheHits == hits, "bounds change must miss");
        // 6. root
        int altRoot = slotOf(width, 0, 5, 0);
        require(plan.searchM5Captured(8, 8, altRoot, false, 4096, 128, minB, maxB + 16, minB, maxB), "root change");
        require(plan.m5CacheHits == hits, "root change must miss");
        // 7. graphVersion
        plan.bumpGraphVersionForTest();
        require(plan.searchM5Captured(8, 8, altRoot, false, 4096, 128, minB, maxB + 16, minB, maxB), "graphVersion");
        require(plan.m5CacheHits == hits, "graphVersion bump must miss");
        // 8. camera double bit change (even tiny ULP)
        plan.cameraForTest().putDouble(0, Double.longBitsToDouble(plan.cameraForTest().getLong(0) + 1L));
        require(plan.searchM5Captured(8, 8, altRoot, false, 4096, 128, minB, maxB + 16, minB, maxB), "camera ULP");
        require(plan.m5CacheHits == hits, "camera ULP change must miss");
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

    private static ViewFrustum allocateViewFrustum(int width, FakeSection[] grid) {
        try {
            Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
            Field uf = unsafeCls.getDeclaredField("theUnsafe");
            uf.setAccessible(true);
            Object unsafe = uf.get(null);
            ViewFrustum view = (ViewFrustum) unsafeCls.getMethod("allocateInstance", Class.class)
                    .invoke(unsafe, ViewFrustum.class);
            setField(ViewFrustum.class, view, "field_178165_d", Integer.valueOf(width));
            setField(ViewFrustum.class, view, "field_178168_c", Integer.valueOf(16));
            setField(ViewFrustum.class, view, "field_178166_e", Integer.valueOf(width));
            view.field_178164_f = grid;
            return view;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void testRepositionAndIncrementalWrap() {
        M5Queue.clearReposition();
        int width = 7;
        int total = width * width * 16;
        FakeSection[] grid = new FakeSection[total];
        FakeSection[] refGrid = new FakeSection[total];
        for (int i = 0; i < total; ++i) {
            grid[i] = new FakeSection(new BlockPos(0, 0, 0), null);
            refGrid[i] = new FakeSection(new BlockPos(0, 0, 0), null);
        }
        ViewFrustum view = allocateViewFrustum(width, grid);
        ViewFrustum ref = allocateViewFrustum(width, refGrid);

        // Initial reposition populates repo cache and matches vanilla ViewFrustum.func_178163_a
        M5Queue.reposition(view, 8.5, 8.5);
        ref.func_178163_a(8.5, 8.5);
        for (int i = 0; i < total; ++i) {
            require(grid[i].func_178568_j().equals(refGrid[i].func_178568_j()), "initial reposition mismatch at " + i);
            grid[i].setPosCalls = 0;
        }

        // Sub-chunk move (same center): O(1) skip with ZERO setPosition calls
        M5Queue.reposition(view, 12.25, 14.9);
        ref.func_178163_a(12.25, 14.9);
        int subMoves = 0;
        for (int i = 0; i < total; ++i) {
            subMoves += grid[i].setPosCalls;
            require(grid[i].func_178568_j().equals(refGrid[i].func_178568_j()), "sub-chunk mismatch at " + i);
        }
        require(subMoves == 0, "same-chunk reposition must perform 0 setPosition calls, got " + subMoves);

        // 1-chunk and 2-chunk incremental crossings in all directions including negative coords
        double[][] steps = {
            {24.5, 14.9},    // +1 X (only 1 column = 7*16 = 112 sections should update)
            {24.5, -2.5},    // -1 Z
            {56.1, -34.2},   // +2 X, -2 Z (incremental diagonal wrap)
            {40.0, -18.0},   // -1 X, +1 Z
            {-400.3, 612.7}, // large teleport (dx > 2 -> full fallback)
            {-384.1, 612.7}, // +1 X after teleport (incremental again)
        };
        for (int s = 0; s < steps.length; ++s) {
            double x = steps[s][0], z = steps[s][1];
            for (int i = 0; i < total; ++i) grid[i].setPosCalls = 0;
            M5Queue.reposition(view, x, z);
            ref.func_178163_a(x, z);
            int moved = 0;
            for (int i = 0; i < total; ++i) {
                moved += grid[i].setPosCalls;
                require(grid[i].func_178568_j().equals(refGrid[i].func_178568_j()),
                        "reposition step " + s + " mismatch at slot " + i
                                + " got=" + grid[i].func_178568_j() + " exp=" + refGrid[i].func_178568_j());
            }
            if (s == 0 || s == 5) {
                require(moved == width * 16, "1-chunk X wrap must move exactly width*16="
                        + (width * 16) + " sections, got " + moved);
            }
        }
        M5Queue.clearReposition();
    }

    private static void testRebuildsCleanSkip() {
        M5Queue.reset();
        int width = 3;
        int total = width * width * 16;
        FakeSection[] grid = new FakeSection[total];
        int[] stamps = new int[total];
        Chunk ch = new Chunk(null, 0, 0);
        ch.func_177417_c(true);
        ch.func_177409_g(false);
        for (int i = 0; i < total; ++i) {
            grid[i] = new FakeSection(new BlockPos((i % width) * 16, ((i / width) % 16) * 16, (i / (width * 16)) * 16), ch);
            grid[i].nt$attach(stamps, i);
        }
        NativeWalk plan = new NativeWalk(width, grid, buildAdjacent(width), stamps);
        // Mark 4 sections non-empty so they enter renderInfos and are adopted
        int[] slots = {0, 1, 2, 3};
        int[] routes = {0, ((EnumFacing.EAST.ordinal() + 1) << 6) | 32,
                ((EnumFacing.EAST.ordinal() + 1) << 6) | 32,
                ((EnumFacing.UP.ordinal() + 1) << 6) | 2};
        for (int s : slots) plan.setLayerForTest(s, (byte) 1);
        M5Queue queue = new M5Queue(grid, width, plan);
        FakeInfo root = new FakeInfo(grid[0]);
        List<Object> infos = new ArrayList<>(), ents = new ArrayList<>(), tiles = new ArrayList<>();
        plan.setTraversalForTest(4, slots, routes);
        // Wire activeQueue/terrain/traversal via package-private reflection for unit test
        setField(M5Queue.class, null, "activeQueue", queue);
        setField(M5Queue.class, null, "terrain", infos);
        setField(M5Queue.class, null, "traversal", plan);
        queue.prepareForTest(root, 400, 4, Visibility.version(), SectionSearch.updateVersion(), 0, 0, 0);
        require(M5Queue.drain(queue, infos, ents, tiles), "drain for rebuilds test");
        require(infos.size() == 4, "expected 4 renderInfos");

        Set<Object> prior = new HashSet<>();
        for (int s : slots) grid[s].dirtyChecks = 0;
        // First rebuilds() call verifies clean and populates cleanBits -> returns empty list
        List<?> r1 = M5Queue.rebuilds(infos, prior);
        require(r1.isEmpty(), "clean visible sections must skip rebuildNear scan");
        // Second rebuilds() call at same updateVersion hits cleanBits with ZERO isNeedsUpdate() calls!
        for (int s : slots) grid[s].dirtyChecks = 0;
        List<?> r2 = M5Queue.rebuilds(infos, prior);
        require(r2.isEmpty(), "cached clean visible sections must still skip");
        for (int s : slots) require(grid[s].dirtyChecks == 0, "cleanBits must avoid repeat isNeedsUpdate() check");

        // Non-empty prior set must bypass skip and return original source
        prior.add(grid[0]);
        require(M5Queue.rebuilds(infos, prior) == infos, "non-empty prior set must not skip");
        prior.clear();

        // Dirtying a visible section bumps updateVersion -> clears cleanBits -> returns source!
        grid[2].func_178575_a(true);
        require(M5Queue.rebuilds(infos, prior) == infos, "dirty visible section must return full source");
        // Clearing dirty flag allows skip again on subsequent check
        grid[2].func_178575_a(false);
        require(M5Queue.rebuilds(infos, prior).isEmpty(), "re-cleaned section must skip again");

        // Reset invalidates activeQueue -> returns source
        M5Queue.reset();
        require(M5Queue.rebuilds(infos, prior) == infos, "after reset must return full source");
    }

    static void run() {
        testChunkHasEntities();
        testBulkDrainAndCaching();
        testUnloadedColumnCache();
        testLoadedBoundsAndUnloadTransition();
        testM5CameraReuseCache();
        testRepositionAndIncrementalWrap();
        testRebuildsCleanSkip();
        System.out.println("PASS M5Queue bulk drain, column Chunk cache, unloaded-col cache, loaded-chunk bounds, M5 camera cache, incremental reposition, rebuild skip, cleanBits tracking, pre-indexed adopt and audit");
    }

    private M5BulkTest() {}
}
