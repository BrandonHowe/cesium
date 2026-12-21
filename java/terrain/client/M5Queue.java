package terrain.client;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import net.minecraft.client.multiplayer.ChunkProviderClient;
import net.minecraft.client.renderer.ViewFrustum;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.EmptyChunk;
import net.minecraft.world.chunk.IChunkProvider;

/**
 * In M5 the game builds three different render lists while draining a
 * single queue. Reuse the installation's own render info objects and list
 * tests, substituting only the order in which neighbors enter the queue
 * and draining all three lists in bulk directly from the native traversal.
 */
public final class M5Queue extends ArrayDeque<Object> {
    private static final long serialVersionUID = 1L;
    private static final EnumFacing[] FACES = EnumFacing.values();
    private static final boolean VERIFY_ALL = Boolean.getBoolean("nativeterrain.verifyWalk");
    private static final boolean NO_BULK = Boolean.getBoolean("nativeterrain.noM5Bulk");
    private static final boolean UNLOADED_COL_CACHE = !Boolean.getBoolean("nativeterrain.noUnloadedColCache");
    private static final boolean LOADED_COL_CACHE = !Boolean.getBoolean("nativeterrain.noLoadedColCache")
            && UNLOADED_COL_CACHE;
    private static final boolean NO_LOADED_BOUNDS = Boolean.getBoolean("nativeterrain.noLoadedBounds")
            || !UNLOADED_COL_CACHE;
    private static final boolean NO_REPOSITION = Boolean.getBoolean("nativeterrain.noM5Reposition")
            || Boolean.getBoolean("nativeterrain.noPositionCache");
    private static final boolean NO_REBUILD_SKIP = Boolean.getBoolean("nativeterrain.noM5RebuildSkip")
            || Boolean.getBoolean("nativeterrain.noRebuildCache");
    private static final MethodHandle CHUNK_ENTITIES = resolveChunkEntities();
    private static final MethodHandle VIEW_WORLD = resolveViewWorld();
    private static final MethodHandle VIEW_COUNT_X = resolveViewInt("field_178165_d", "countChunksX");
    private static final MethodHandle VIEW_COUNT_Y = resolveViewInt("field_178168_c", "countChunksY");
    private static final MethodHandle VIEW_COUNT_Z = resolveViewInt("field_178166_e", "countChunksZ");
    private static final MethodHandle CHUNK_LISTING = resolveChunkListing();
    private static M5Queue audit;
    private static M5Queue activeQueue;
    static int applied, bulkApplied;
    private static List<?> terrain;
    private static NativeWalk traversal;
    private static ViewFrustum repoView;
    private static RenderChunk[] repoGrid;
    private static int repoWidth, repoCenterX, repoCenterZ, repoX0, repoZ0;
    private static boolean repoValid;
    private static final boolean[] repoColMoved = new boolean[65];
    private static final int[] repoColX = new int[65];
    private final RenderChunk[] grid;
    private final int width;
    private final NativeWalk plan;
    private final short[] slotCol;
    private final int[] colState;
    private final int[] unloadedAt;
    private final Chunk[] colChunk;
    private boolean colChunkPopulated;
    private int lastUnloadedKey;
    private final long[] cleanBits;
    private long cleanVer;
    private long unloadedEpochHi;
    private int drainEpoch;
    private int frame, checked, version;
    private int index, end;
    private int lastInfos, lastEntities, lastTiles;
    private int baseInfos = -1, baseEntities = -1, baseTiles = -1;
    private long auditDirtyVer, auditChunkVer;
    private Info first, auditRoot;
    private ArrayList<Object> auditInfos, auditEntities, auditTiles;
    private ArrayList<Object> auditBoundedInfos, auditBoundedEntities, auditBoundedTiles;
    private ChunkProviderClient boundsProvider;
    private long boundsChunkEpoch = -1L;
    private int boundsNonEmptyVer = -1;
    private boolean boundsValid;
    private int boundsMinX, boundsMaxX, boundsMinZ, boundsMaxZ;
    private boolean hasPrevLoaded;
    private int prevLoadedMinX, prevLoadedMaxX, prevLoadedMinZ, prevLoadedMaxZ;
    private int graceMinX, graceMaxX, graceMinZ, graceMaxZ;
    private int unloadGraceFrames;
    private boolean graceApplied;
    private final int[] boundsOut = new int[4];
    private boolean auditBounded, auditSmart;
    private int auditOriginX, auditOriginZ, auditRootSlot, auditDistanceSq, auditMaxY;
    private int auditMinX, auditMaxX, auditMinZ, auditMaxZ;

    public interface Info extends SectionEntry {
        EnumFacing nt$face();
        int nt$bits();
        void nt$initialize(EnumFacing face, int path);
    }

    public interface Node {
        Object nt$info();
        Chunk nt$chunk();
    }

    private static MethodHandle resolveChunkEntities() {
        for (String name : new String[]{"field_76644_m", "hasEntities"}) {
            try {
                Field field = Chunk.class.getDeclaredField(name);
                if (field.getType() != boolean.class) continue;
                field.setAccessible(true);
                return MethodHandles.lookup().unreflectGetter(field)
                        .asType(MethodType.methodType(boolean.class, Chunk.class));
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
        }
        return null;
    }

    private static MethodHandle resolveViewWorld() {
        for (String name : new String[]{"field_178167_b", "world"}) {
            try {
                Field field = ViewFrustum.class.getDeclaredField(name);
                if (field.getType() != World.class) continue;
                field.setAccessible(true);
                return MethodHandles.lookup().unreflectGetter(field)
                        .asType(MethodType.methodType(World.class, ViewFrustum.class));
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
        }
        return null;
    }

    private static MethodHandle resolveViewInt(String srg, String mcp) {
        for (String name : new String[]{srg, mcp}) {
            try {
                Field field = ViewFrustum.class.getDeclaredField(name);
                if (field.getType() != int.class) continue;
                field.setAccessible(true);
                return MethodHandles.lookup().unreflectGetter(field)
                        .asType(MethodType.methodType(int.class, ViewFrustum.class));
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
        }
        return null;
    }

    private static int viewSquareWidth(ViewFrustum view, int length) {
        if (VIEW_COUNT_X == null || VIEW_COUNT_Y == null || VIEW_COUNT_Z == null) return 0;
        try {
            int cx = (int) VIEW_COUNT_X.invokeExact(view);
            int cy = (int) VIEW_COUNT_Y.invokeExact(view);
            int cz = (int) VIEW_COUNT_Z.invokeExact(view);
            if (cy == 16 && cx == cz && cx >= 3 && cx <= 65 && (cx & 1) == 1 && cx * cx * 16 == length) {
                return cx;
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    private static MethodHandle resolveChunkListing() {
        for (String name : new String[]{"field_73237_c", "chunkListing"}) {
            try {
                Field field = ChunkProviderClient.class.getDeclaredField(name);
                if (!List.class.isAssignableFrom(field.getType())) continue;
                field.setAccessible(true);
                return MethodHandles.lookup().unreflectGetter(field)
                        .asType(MethodType.methodType(List.class, ChunkProviderClient.class));
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
        }
        return null;
    }

    static World viewWorld(ViewFrustum view) {
        if (view == null || VIEW_WORLD == null) return null;
        try {
            return (World) VIEW_WORLD.invokeExact(view);
        } catch (Throwable e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    static List<Chunk> chunkListing(ChunkProviderClient provider) {
        if (provider == null || CHUNK_LISTING == null) return null;
        try {
            return (List<Chunk>) CHUNK_LISTING.invokeExact(provider);
        } catch (Throwable e) {
            return null;
        }
    }

    /** Direct zero-reflection read of Chunk.hasEntities (field_76644_m). */
    public static boolean chunkHasEntities(Chunk chunk) {
        if (chunk == null || CHUNK_ENTITIES == null) return true;
        try {
            return (boolean) CHUNK_ENTITIES.invokeExact(chunk);
        } catch (Throwable e) {
            return true;
        }
    }

    M5Queue(RenderChunk[] grid, int width, NativeWalk plan) {
        this.grid = grid;
        this.width = width;
        this.plan = plan;
        int columns = width * width;
        colState = new int[columns];
        unloadedAt = new int[columns];
        colChunk = new Chunk[columns];
        cleanBits = new long[(grid.length + 63) >>> 6];
        slotCol = new short[grid.length];
        int stride = width * 16;
        for (int s = 0; s < grid.length; ++s)
            slotCol[s] = (short) ((s / stride) * width + (s % width));
    }

    public static void reset() {
        audit = null;
        activeQueue = null;
        if (traversal != null) traversal.clearAdopt();
        if (terrain != null) Visibility.rebuilding(terrain);
        terrain = null;
        traversal = null;
    }

    static void clearReposition() {
        repoView = null;
        repoGrid = null;
        repoValid = false;
    }

    static int baseCoord(int base, int size, int index) {
        int i = index << 4;
        int j = i - base + (size >> 1);
        if (j < 0) j -= size - 1;
        return i - (j / size) * size;
    }

    /**
     * Skip or incrementally update ViewFrustum.func_178163_a on OptiFine M5.
     * Staying inside the same chunk is O(1); crossing 1-2 chunk boundaries only
     * updates the wrapped rows/columns whose coordinates actually changed.
     */
    public static void reposition(ViewFrustum view, double x, double z) {
        if (NO_REPOSITION || view == null || view.getClass() != ViewFrustum.class
                || !(Math.abs(x) <= 30000000.0D && Math.abs(z) <= 30000000.0D)) {
            if (view != null) view.func_178163_a(x, z);
            clearReposition();
            return;
        }
        RenderChunk[] chunks = view.field_178164_f;
        if (chunks == null || chunks.length == 0 || (chunks.length & 15) != 0) {
            view.func_178163_a(x, z);
            clearReposition();
            return;
        }
        int cx = SectionSearch.center(x);
        int cz = SectionSearch.center(z);
        if (repoValid && repoView == view && repoGrid == chunks && chunks[0] != null) {
            BlockPos p0 = chunks[0].func_178568_j();
            if (p0.func_177958_n() == repoX0 && p0.func_177956_o() == 0 && p0.func_177952_p() == repoZ0) {
                if (cx == repoCenterX && cz == repoCenterZ) {
                    if (NativeWalk.VERIFY) {
                        long before = SectionSearch.chunkEpoch();
                        view.func_178163_a(x, z);
                        if (SectionSearch.chunkEpoch() != before)
                            throw new AssertionError("M5 reposition missed section movement");
                    }
                    return;
                }
                int dx = Math.abs(cx - repoCenterX);
                int dz = Math.abs(cz - repoCenterZ);
                int w = repoWidth;
                if (w >= 3 && w <= 65 && (w & 1) == 1 && dx <= 2 && dz <= 2 && w * w * 16 == chunks.length) {
                    int baseX = MathHelper.func_76128_c(x) - 8;
                    int baseZ = MathHelper.func_76128_c(z) - 8;
                    int size = w << 4;
                    int stride = w << 4;
                    boolean[] colMoved = repoColMoved;
                    int[] colX = repoColX;
                    for (int ix = 0; ix < w; ++ix) {
                        int nx = baseCoord(baseX, size, ix);
                        colX[ix] = nx;
                        colMoved[ix] = chunks[ix].func_178568_j().func_177958_n() != nx;
                    }
                    for (int iz = 0; iz < w; ++iz) {
                        int nz = baseCoord(baseZ, size, iz);
                        int rowBase = iz * stride;
                        boolean rowMoved = chunks[rowBase].func_178568_j().func_177952_p() != nz;
                        for (int ix = 0; ix < w; ++ix) {
                            if (!rowMoved && !colMoved[ix]) continue;
                            int nx = colX[ix];
                            for (int iy = 0; iy < 16; ++iy) {
                                RenderChunk rc = chunks[rowBase + iy * w + ix];
                                BlockPos cur = rc.func_178568_j();
                                int ny = iy << 4;
                                if (cur.func_177958_n() != nx || cur.func_177956_o() != ny
                                        || cur.func_177952_p() != nz) {
                                    rc.func_178576_a(new BlockPos(nx, ny, nz));
                                }
                            }
                        }
                    }
                    if (NativeWalk.VERIFY) {
                        long before = SectionSearch.chunkEpoch();
                        view.func_178163_a(x, z);
                        if (SectionSearch.chunkEpoch() != before)
                            throw new AssertionError("M5 incremental reposition missed section movement");
                    }
                    repoCenterX = cx;
                    repoCenterZ = cz;
                    repoX0 = colX[0];
                    repoZ0 = baseCoord(baseZ, size, 0);
                    return;
                }
            }
        }
        view.func_178163_a(x, z);
        int w = viewSquareWidth(view, chunks.length);
        if (w > 0 && chunks[0] != null) {
            BlockPos p0 = chunks[0].func_178568_j();
            if (p0.func_177956_o() == 0) {
                repoView = view;
                repoGrid = chunks;
                repoWidth = w;
                repoCenterX = cx;
                repoCenterZ = cz;
                repoX0 = p0.func_177958_n();
                repoZ0 = p0.func_177952_p();
                repoValid = true;
                return;
            }
        }
        clearReposition();
    }

    /**
     * Skip the RenderGlobal.setupTerrain rebuildNear scan over renderInfos when
     * chunksToUpdate is empty and every visible section is verified clean in
     * cleanBits at the current updateVersion.
     */
    public static List<?> rebuilds(List<?> source, Set<?> prior) {
        M5Queue q = activeQueue;
        if (NO_REBUILD_SKIP || q == null || prior == null || !prior.isEmpty()
                || source == null || source != terrain || traversal != q.plan
                || q.grid.length == 0 || !(q.grid[0] instanceof SectionStamp.Updates)
                || !q.plan.hasAdopted(source)) {
            return source;
        }
        long dv = SectionSearch.updateVersion();
        if (dv == 0L) return source;
        q.syncCleanVersion(dv);
        long[] bits = q.cleanBits;
        RenderChunk[] chunks = q.grid;
        NativeWalk walk = q.plan;
        int n = source.size();
        for (int i = 0; i < n; ++i) {
            int slot = walk.adoptedSlot(i);
            long mask = 1L << slot;
            if ((bits[slot >>> 6] & mask) != 0L) continue;
            if (chunks[slot].func_178569_m()) return source;
            bits[slot >>> 6] |= mask;
        }
        if (SectionSearch.updateVersion() != dv) return source;
        if (NativeWalk.VERIFY) {
            for (int i = 0; i < n; ++i) {
                RenderChunk sec = ((Info) source.get(i)).nt$section();
                if (sec != chunks[walk.adoptedSlot(i)]) throw new AssertionError("M5 rebuilds order mismatch");
                if (sec.func_178569_m() && SectionSearch.updateVersion() == dv)
                    throw new AssertionError("M5 rebuilds missed dirty section");
            }
        }
        return Collections.emptyList();
    }

    static NativeWalk order(List<?> source) { return source == terrain ? traversal : null; }

    public static Deque<?> prepare(Deque<?> original, ViewFrustum view, BlockPos origin, int distance,
                                   ICamera camera, int frame, boolean smart, boolean fog, int maxY, int distanceSq,
                                   List<?> sections) {
        reset();
        if (original.size() != 1 || !(original.peek() instanceof Info)) return original;
        Info root = (Info) original.peek();
        if (root.nt$face() != null || root.nt$bits() != 0 || !(root.nt$section() instanceof Node)) return original;
        M5Queue queue = SectionSearch.m5(view, distance, frame);
        if (queue == null || !queue.isEmpty()) return original;
        return queue.start(view, original, root, origin, camera, frame, smart, fog ? distanceSq : -1, maxY, sections);
    }

    private boolean resolveLoadedBounds(ViewFrustum view, boolean smart,
                                        int rootBlockX, int rootBlockZ, int[] out) {
        if (NO_LOADED_BOUNDS || !smart) return false;
        World world = viewWorld(view);
        if (world == null) return false;
        IChunkProvider provider = world.func_72863_F();
        if (!(provider instanceof ChunkProviderClient)) return false;
        return resolveLoadedBounds((ChunkProviderClient) provider, true, rootBlockX, rootBlockZ, out);
    }

    boolean resolveLoadedBounds(ChunkProviderClient provider, boolean smart,
                                int rootBlockX, int rootBlockZ, int[] out) {
        if (NO_LOADED_BOUNDS || !smart || provider == null) return false;
        long ce = SectionSearch.chunkEpoch();
        int nev = plan.nonEmptyVersion();
        if (provider != boundsProvider || ce != boundsChunkEpoch || nev != boundsNonEmptyVer
                || unloadGraceFrames > 0 || graceApplied) {
            recomputeBounds(provider, ce, nev);
        }
        if (!boundsValid) return false;
        int minX = Math.min(boundsMinX, rootBlockX);
        int maxX = Math.max(boundsMaxX, rootBlockX);
        int minZ = Math.min(boundsMinZ, rootBlockZ);
        int maxZ = Math.max(boundsMaxZ, rootBlockZ);
        long spanX = (long) maxX - (long) minX;
        long spanZ = (long) maxZ - (long) minZ;
        long fullSpan = (long) (width - 2) * 16L;
        if (spanX >= fullSpan && spanZ >= fullSpan) return false;
        out[0] = minX;
        out[1] = maxX;
        out[2] = minZ;
        out[3] = maxZ;
        return true;
    }

    private void recomputeBounds(ChunkProviderClient provider, long ce, int nev) {
        if (provider != boundsProvider) {
            hasPrevLoaded = false;
            unloadGraceFrames = 0;
            graceApplied = false;
        } else if (ce != boundsChunkEpoch && hasPrevLoaded) {
            if (unloadGraceFrames > 0) {
                if (prevLoadedMinX < graceMinX) graceMinX = prevLoadedMinX;
                if (prevLoadedMaxX > graceMaxX) graceMaxX = prevLoadedMaxX;
                if (prevLoadedMinZ < graceMinZ) graceMinZ = prevLoadedMinZ;
                if (prevLoadedMaxZ > graceMaxZ) graceMaxZ = prevLoadedMaxZ;
            } else {
                graceMinX = prevLoadedMinX;
                graceMaxX = prevLoadedMaxX;
                graceMinZ = prevLoadedMinZ;
                graceMaxZ = prevLoadedMaxZ;
            }
            unloadGraceFrames = 2;
        }
        List<Chunk> listing = chunkListing(provider);
        if (listing == null || listing.isEmpty()) {
            boundsValid = false;
            hasPrevLoaded = false;
            unloadGraceFrames = 0;
            graceApplied = false;
        } else {
            int lMinX = Integer.MAX_VALUE, lMaxX = Integer.MIN_VALUE;
            int lMinZ = Integer.MAX_VALUE, lMaxZ = Integer.MIN_VALUE;
            boolean anyLoaded = false;
            for (int i = 0, n = listing.size(); i < n; ++i) {
                Chunk c = listing.get(i);
                if (c == null || c instanceof EmptyChunk) continue;
                int bx = c.field_76635_g << 4;
                int bz = c.field_76647_h << 4;
                if (bx < lMinX) lMinX = bx;
                if (bx > lMaxX) lMaxX = bx;
                if (bz < lMinZ) lMinZ = bz;
                if (bz > lMaxZ) lMaxZ = bz;
                anyLoaded = true;
            }
            if (!anyLoaded) {
                boundsValid = false;
                hasPrevLoaded = false;
                unloadGraceFrames = 0;
                graceApplied = false;
            } else {
                int minX = lMinX, maxX = lMaxX, minZ = lMinZ, maxZ = lMaxZ;
                if (unloadGraceFrames > 0) {
                    if (graceMinX < minX) minX = graceMinX;
                    if (graceMaxX > maxX) maxX = graceMaxX;
                    if (graceMinZ < minZ) minZ = graceMinZ;
                    if (graceMaxZ > maxZ) maxZ = graceMaxZ;
                    --unloadGraceFrames;
                    graceApplied = true;
                } else {
                    graceApplied = false;
                }
                boundsOut[0] = minX;
                boundsOut[1] = maxX;
                boundsOut[2] = minZ;
                boundsOut[3] = maxZ;
                plan.expandNonEmptyBounds(boundsOut);
                boundsMinX = boundsOut[0];
                boundsMaxX = boundsOut[1];
                boundsMinZ = boundsOut[2];
                boundsMaxZ = boundsOut[3];
                prevLoadedMinX = lMinX;
                prevLoadedMaxX = lMaxX;
                prevLoadedMinZ = lMinZ;
                prevLoadedMaxZ = lMaxZ;
                hasPrevLoaded = true;
                boundsValid = true;
            }
        }
        boundsProvider = provider;
        boundsChunkEpoch = ce;
        boundsNonEmptyVer = nev;
    }

    private Deque<?> start(ViewFrustum view, Deque<?> original, Info root, BlockPos origin, ICamera camera, int frame,
                           boolean smart, int distanceSq, int maxY, List<?> sections) {
        BlockPos pos = root.nt$section().func_178568_j();
        int y = pos.func_177956_o() >> 4;
        if (y < 0 || y >= 16) return original;
        int slot = (Math.floorMod(pos.func_177952_p() >> 4, width)*16 + y)*width
                + Math.floorMod(pos.func_177958_n() >> 4, width);
        version = Visibility.version();
        if (grid[slot] != root.nt$section() || !plan.sync()) return original;
        boolean auditFrame = VERIFY_ALL || (NativeWalk.VERIFY && (frame & 1) == 0);
        boolean bounded = resolveLoadedBounds(view, smart, pos.func_177958_n(), pos.func_177952_p(), boundsOut);
        int minX = bounded ? boundsOut[0] : 1;
        int maxX = bounded ? boundsOut[1] : 0;
        int minZ = bounded ? boundsOut[2] : 1;
        int maxZ = bounded ? boundsOut[3] : 0;
        boolean ok = auditFrame
                ? plan.searchM5(camera, origin, slot, smart, distanceSq, maxY)
                : plan.searchM5(camera, origin, slot, smart, distanceSq, maxY, minX, maxX, minZ, maxZ);
        if (!ok || version != Visibility.version()) return original;
        terrain = sections;
        traversal = plan;
        activeQueue = this;
        // Alternate during image audits so both the queue comparison and
        // its production consumer are exercised in the same world.
        if (auditFrame) {
            // In a verification launch, compare against the unmodified M5
            // algorithm on the same camera, frame, fog and compiled meshes.
            this.frame = frame;
            checked = 0;
            auditRoot = root;
            auditDirtyVer = SectionSearch.updateVersion();
            auditChunkVer = SectionSearch.chunkEpoch();
            auditBounded = bounded;
            auditOriginX = origin.func_177958_n();
            auditOriginZ = origin.func_177952_p();
            auditRootSlot = slot;
            auditSmart = smart;
            auditDistanceSq = distanceSq;
            auditMaxY = maxY;
            auditMinX = minX;
            auditMaxX = maxX;
            auditMinZ = minZ;
            auditMaxZ = maxZ;
            baseInfos = baseEntities = baseTiles = -1;
            audit = this;
            return original;
        }
        first = (Info) original.remove();
        ++applied;
        this.frame = frame;
        index = 0;
        end = plan.size();
        plan.markRejected(frame);
        return this;
    }

    /**
     * Bulk-drain the M5 native BFS traversal into RenderGlobal's three lists,
     * mirroring every side effect of OptiFine M5's loop body while avoiding
     * per-section Deque.poll(), CompiledChunk cache misses, reflection, and
     * redundant per-column Chunk lookups.
     */
    @SuppressWarnings("unchecked")
    public static boolean drain(Deque<?> queue, List<?> infos, List<?> entities, List<?> tiles) {
        if (NO_BULK) return false;
        if (queue instanceof M5Queue) {
            return ((M5Queue) queue).drainAll((List<Object>) infos, (List<Object>) entities, (List<Object>) tiles);
        }
        M5Queue a = audit;
        if (a != null) {
            a.baseInfos = infos.size();
            a.baseEntities = entities.size();
            a.baseTiles = tiles.size();
        }
        return false;
    }

    private int nextColEpoch() {
        int epoch2 = (drainEpoch += 2);
        if (epoch2 == 0) {
            Arrays.fill(colState, 0);
            epoch2 = (drainEpoch = 2);
        }
        return epoch2;
    }

    private boolean syncCleanVersion(long dirtyVer) {
        if (dirtyVer == 0L) return false;
        if (dirtyVer != cleanVer) {
            Arrays.fill(cleanBits, 0L);
            cleanVer = dirtyVer;
        }
        return true;
    }

    private int resolveUnloadedKey(long chunkVer) {
        if (!UNLOADED_COL_CACHE || chunkVer == 0L) return 0;
        long hi = chunkVer >>> 31;
        int lo = (int) (chunkVer & 0x7fffffffL);
        if (lo == 0) return 0;
        if (hi != unloadedEpochHi) {
            Arrays.fill(unloadedAt, 0);
            if (colChunkPopulated) {
                Arrays.fill(colChunk, null);
                colChunkPopulated = false;
            }
            unloadedEpochHi = hi;
            lastUnloadedKey = lo;
        } else if (lo != lastUnloadedKey) {
            if (colChunkPopulated) {
                Arrays.fill(colChunk, null);
                colChunkPopulated = false;
            }
            lastUnloadedKey = lo;
        }
        return lo;
    }

    static boolean isUnloadedEmpty(Chunk ch) {
        return ch != null && ch.getClass() == EmptyChunk.class && !ch.func_177410_o();
    }

    private static void verifyUnloadedCol(int col, int slot, Chunk ch) {
        if (!isUnloadedEmpty(ch) || chunkHasEntities(ch)) {
            throw new AssertionError("M5 bulk unloadedAt missed loaded chunk at col " + col
                    + " slot " + slot + " hasEntities=" + chunkHasEntities(ch) + " chunk=" + ch);
        }
    }

    boolean drainAll(List<Object> infos, List<Object> entities, List<Object> tiles) {
        if (CHUNK_ENTITIES == null || grid.length == 0 || !(grid[0] instanceof Node)) return false;
        final int total = end;
        final RenderChunk[] grid = this.grid;
        final byte[] layers = plan.layers;
        final int[] stamps = plan.stamps;
        final int frame = this.frame;
        final boolean trackDirty = grid[0] instanceof SectionStamp.Updates;
        final boolean useClean = trackDirty && syncCleanVersion(SectionSearch.updateVersion());
        final int unloadedKey = resolveUnloadedKey(UNLOADED_COL_CACHE ? SectionSearch.chunkEpoch() : 0L);
        final boolean preindex = plan.canPreindex() && infos.isEmpty();
        final boolean fresh = version == Visibility.version();

        if (total <= 0) {
            first = null;
            index = 0;
            lastInfos = infos.size();
            lastEntities = entities.size();
            lastTiles = tiles.size();
            if (preindex) plan.finishAdopt(infos, 0, fresh && version == Visibility.version(), 0, 0, 0, 0, 0);
            ++bulkApplied;
            return true;
        }

        final ArrayList<Object> infoArr = infos.getClass() == ArrayList.class ? (ArrayList<Object>) infos : null;
        final ArrayList<Object> entArr = entities.getClass() == ArrayList.class ? (ArrayList<Object>) entities : null;
        final ArrayList<Object> tileArr = tiles.getClass() == ArrayList.class ? (ArrayList<Object>) tiles : null;
        if (infos instanceof ArrayList && lastInfos > 16)
            ((ArrayList<?>) infos).ensureCapacity(Math.min(total, lastInfos + (lastInfos >>> 3) + 16));
        if (entities instanceof ArrayList && lastEntities > 16)
            ((ArrayList<?>) entities).ensureCapacity(Math.min(total, lastEntities + (lastEntities >>> 3) + 16));
        if (tiles instanceof ArrayList && lastTiles > 16)
            ((ArrayList<?>) tiles).ensureCapacity(Math.min(total, lastTiles + (lastTiles >>> 3) + 16));

        final int epoch2 = nextColEpoch();
        final int[] steps = plan.readM5Steps(total);
        final int[] adoptSteps = preindex ? plan.adoptStepBuffer() : null;
        final short[] slotCol = this.slotCol;
        final int[] colState = this.colState;
        final int[] unloadedAt = this.unloadedAt;
        final Chunk[] colChunk = this.colChunk;
        final long[] cleanBits = this.cleanBits;
        final boolean cacheLoaded = LOADED_COL_CACHE && unloadedKey != 0;
        final EnumFacing[] faces = FACES;

        int[] sub0 = null, sub1 = null, sub2 = null, sub3 = null, sub4 = null;
        if (preindex) {
            plan.clearAdopt();
            if (fresh) {
                plan.prepareSubsetBuffers(total);
                sub0 = plan.subBuf0;
                sub1 = plan.subBuf1;
                sub2 = plan.subBuf2;
                sub3 = plan.subBuf3;
                sub4 = plan.subBuf4;
            }
        }

        int ri = 0, n0 = 0, n1 = 0, n2 = 0, n3 = 0, n4 = 0;

        // Peel i == 0 (root): no frame stamp, reuse original Info without nt$initialize.
        {
            final int slot0 = steps[0];
            int mask0;
            RenderChunk sec0 = null;
            if (fresh) {
                mask0 = layers[slot0] & 31;
            } else {
                sec0 = grid[slot0];
                CompiledChunk compiled = sec0.func_178571_g();
                mask0 = (compiled.func_178489_a() ? 0 : 1) | (compiled.func_178485_b().isEmpty() ? 0 : 16);
            }
            boolean addInfo0 = (mask0 & 15) != 0;
            if (!addInfo0 && (!useClean || (cleanBits[slot0 >>> 6] & (1L << slot0)) == 0L)) {
                if (sec0 == null) sec0 = grid[slot0];
                if (sec0.func_178569_m()) addInfo0 = true;
                else if (useClean) cleanBits[slot0 >>> 6] |= (1L << slot0);
            }
            final int col0 = slotCol[slot0];
            final boolean addEnt0;
            if (unloadedKey != 0 && unloadedAt[col0] == unloadedKey) {
                Chunk cached0 = colChunk[col0];
                if (cached0 == null) {
                    if (NativeWalk.VERIFY) {
                        if (sec0 == null) sec0 = grid[slot0];
                        verifyUnloadedCol(col0, slot0, ((Node) sec0).nt$chunk());
                    }
                    addEnt0 = false;
                    colState[col0] = epoch2;
                } else if (cached0.func_177410_o()) {
                    addEnt0 = chunkHasEntities(cached0);
                    colState[col0] = epoch2 | (addEnt0 ? 1 : 0);
                } else {
                    if (sec0 == null) sec0 = grid[slot0];
                    Chunk ch0 = ((Node) sec0).nt$chunk();
                    addEnt0 = chunkHasEntities(ch0);
                    colState[col0] = epoch2 | (addEnt0 ? 1 : 0);
                    if (!addEnt0 && isUnloadedEmpty(ch0)) {
                        colChunk[col0] = null;
                    } else if (cacheLoaded && ch0 != null && ch0.func_177410_o()) {
                        colChunk[col0] = ch0;
                        colChunkPopulated = true;
                    } else {
                        colChunk[col0] = null;
                        unloadedAt[col0] = 0;
                    }
                }
            } else {
                if (sec0 == null) sec0 = grid[slot0];
                Chunk ch0 = ((Node) sec0).nt$chunk();
                addEnt0 = chunkHasEntities(ch0);
                colState[col0] = epoch2 | (addEnt0 ? 1 : 0);
                if (unloadedKey != 0) {
                    if (!addEnt0 && isUnloadedEmpty(ch0)) {
                        colChunk[col0] = null;
                        unloadedAt[col0] = unloadedKey;
                    } else if (cacheLoaded && ch0 != null && ch0.func_177410_o()) {
                        colChunk[col0] = ch0;
                        colChunkPopulated = true;
                        unloadedAt[col0] = unloadedKey;
                    }
                }
            }
            final boolean addTile0 = (mask0 & 16) != 0;
            if (addInfo0 | addEnt0 | addTile0) {
                final Info root = first;
                if (addInfo0) {
                    if (infoArr != null) infoArr.add(root);
                    else infos.add(root);
                    if (preindex) {
                        adoptSteps[0] = slot0;
                        if (fresh && mask0 != 0) {
                            if ((mask0 & 1) != 0) sub0[n0++] = 0;
                            if ((mask0 & 2) != 0) sub1[n1++] = 0;
                            if ((mask0 & 4) != 0) sub2[n2++] = 0;
                            if ((mask0 & 8) != 0) sub3[n3++] = 0;
                            if ((mask0 & 16) != 0) sub4[n4++] = 0;
                        }
                        ri = 1;
                    }
                }
                if (addEnt0) {
                    if (entArr != null) entArr.add(root);
                    else entities.add(root);
                }
                if (addTile0) {
                    if (tileArr != null) tileArr.add(root);
                    else tiles.add(root);
                }
            }
        }

        if (fresh && stamps != null) {
            for (int i = 1; i < total; ++i) {
                final int slot = steps[i << 1];
                stamps[slot] = frame;
                final int mask = layers[slot] & 31;

                boolean addInfo = (mask & 15) != 0;
                RenderChunk section = null;
                if (!addInfo && (!useClean || (cleanBits[slot >>> 6] & (1L << slot)) == 0L)) {
                    section = grid[slot];
                    if (section.func_178569_m()) {
                        addInfo = true;
                    } else if (useClean) {
                        cleanBits[slot >>> 6] |= (1L << slot);
                    }
                }

                final int col = slotCol[slot];
                final int cs = colState[col];
                final boolean addEnt;
                if ((cs & ~1) == epoch2) {
                    addEnt = (cs & 1) != 0;
                } else if (unloadedKey != 0 && unloadedAt[col] == unloadedKey) {
                    Chunk cached = colChunk[col];
                    if (cached == null) {
                        if (NativeWalk.VERIFY) {
                            if (section == null) section = grid[slot];
                            verifyUnloadedCol(col, slot, ((Node) section).nt$chunk());
                        }
                        addEnt = false;
                        colState[col] = epoch2;
                    } else if (cached.func_177410_o()) {
                        addEnt = chunkHasEntities(cached);
                        colState[col] = epoch2 | (addEnt ? 1 : 0);
                    } else {
                        if (section == null) section = grid[slot];
                        Chunk ch = ((Node) section).nt$chunk();
                        addEnt = chunkHasEntities(ch);
                        colState[col] = epoch2 | (addEnt ? 1 : 0);
                        if (!addEnt && isUnloadedEmpty(ch)) {
                            colChunk[col] = null;
                        } else if (cacheLoaded && ch != null && ch.func_177410_o()) {
                            colChunk[col] = ch;
                            colChunkPopulated = true;
                        } else {
                            colChunk[col] = null;
                            unloadedAt[col] = 0;
                        }
                    }
                } else {
                    if (section == null) section = grid[slot];
                    Chunk ch = ((Node) section).nt$chunk();
                    addEnt = chunkHasEntities(ch);
                    colState[col] = epoch2 | (addEnt ? 1 : 0);
                    if (unloadedKey != 0) {
                        if (!addEnt && isUnloadedEmpty(ch)) {
                            colChunk[col] = null;
                            unloadedAt[col] = unloadedKey;
                        } else if (cacheLoaded && ch != null && ch.func_177410_o()) {
                            colChunk[col] = ch;
                            colChunkPopulated = true;
                            unloadedAt[col] = unloadedKey;
                        }
                    }
                }

                final boolean addTile = (mask & 16) != 0;
                if (addInfo | addEnt | addTile) {
                    if (section == null) section = grid[slot];
                    final Info info = (Info) ((Node) section).nt$info();
                    final int route = steps[(i << 1) + 1];
                    info.nt$initialize(faces[(route >> 6) - 1], route & 63);
                    if (addInfo) {
                        if (infoArr != null) infoArr.add(info);
                        else infos.add(info);
                        if (preindex) {
                            adoptSteps[ri << 1] = slot;
                            if (mask != 0) {
                                if ((mask & 1) != 0) sub0[n0++] = ri;
                                if ((mask & 2) != 0) sub1[n1++] = ri;
                                if ((mask & 4) != 0) sub2[n2++] = ri;
                                if ((mask & 8) != 0) sub3[n3++] = ri;
                                if ((mask & 16) != 0) sub4[n4++] = ri;
                            }
                            ri++;
                        }
                    }
                    if (addEnt) {
                        if (entArr != null) entArr.add(info);
                        else entities.add(info);
                    }
                    if (addTile) {
                        if (tileArr != null) tileArr.add(info);
                        else tiles.add(info);
                    }
                }
            }
        } else {
            for (int i = 1; i < total; ++i) {
                final int slot = steps[i << 1];
                RenderChunk section = null;
                if (stamps != null) stamps[slot] = frame;
                else {
                    section = grid[slot];
                    section.func_178577_a(frame);
                }

                int mask;
                if (fresh) {
                    mask = layers[slot] & 31;
                } else {
                    if (section == null) section = grid[slot];
                    CompiledChunk compiled = section.func_178571_g();
                    mask = (compiled.func_178489_a() ? 0 : 1) | (compiled.func_178485_b().isEmpty() ? 0 : 16);
                }

                boolean addInfo = (mask & 15) != 0;
                if (!addInfo && (!useClean || (cleanBits[slot >>> 6] & (1L << slot)) == 0L)) {
                    if (section == null) section = grid[slot];
                    if (section.func_178569_m()) {
                        addInfo = true;
                    } else if (useClean) {
                        cleanBits[slot >>> 6] |= (1L << slot);
                    }
                }

                final int col = slotCol[slot];
                final int cs = colState[col];
                final boolean addEnt;
                if ((cs & ~1) == epoch2) {
                    addEnt = (cs & 1) != 0;
                } else if (unloadedKey != 0 && unloadedAt[col] == unloadedKey) {
                    Chunk cached = colChunk[col];
                    if (cached == null) {
                        if (NativeWalk.VERIFY) {
                            if (section == null) section = grid[slot];
                            verifyUnloadedCol(col, slot, ((Node) section).nt$chunk());
                        }
                        addEnt = false;
                        colState[col] = epoch2;
                    } else if (cached.func_177410_o()) {
                        addEnt = chunkHasEntities(cached);
                        colState[col] = epoch2 | (addEnt ? 1 : 0);
                    } else {
                        if (section == null) section = grid[slot];
                        Chunk ch = ((Node) section).nt$chunk();
                        addEnt = chunkHasEntities(ch);
                        colState[col] = epoch2 | (addEnt ? 1 : 0);
                        if (!addEnt && isUnloadedEmpty(ch)) {
                            colChunk[col] = null;
                        } else if (cacheLoaded && ch != null && ch.func_177410_o()) {
                            colChunk[col] = ch;
                            colChunkPopulated = true;
                        } else {
                            colChunk[col] = null;
                            unloadedAt[col] = 0;
                        }
                    }
                } else {
                    if (section == null) section = grid[slot];
                    Chunk ch = ((Node) section).nt$chunk();
                    addEnt = chunkHasEntities(ch);
                    colState[col] = epoch2 | (addEnt ? 1 : 0);
                    if (unloadedKey != 0) {
                        if (!addEnt && isUnloadedEmpty(ch)) {
                            colChunk[col] = null;
                            unloadedAt[col] = unloadedKey;
                        } else if (cacheLoaded && ch != null && ch.func_177410_o()) {
                            colChunk[col] = ch;
                            colChunkPopulated = true;
                            unloadedAt[col] = unloadedKey;
                        }
                    }
                }

                final boolean addTile = (mask & 16) != 0;
                if (addInfo | addEnt | addTile) {
                    if (section == null) section = grid[slot];
                    final Info info = (Info) ((Node) section).nt$info();
                    final int route = steps[(i << 1) + 1];
                    info.nt$initialize(faces[(route >> 6) - 1], route & 63);
                    if (addInfo) {
                        if (infoArr != null) infoArr.add(info);
                        else infos.add(info);
                        if (preindex) {
                            adoptSteps[ri << 1] = slot;
                            ri++;
                        }
                    }
                    if (addEnt) {
                        if (entArr != null) entArr.add(info);
                        else entities.add(info);
                    }
                    if (addTile) {
                        if (tileArr != null) tileArr.add(info);
                        else tiles.add(info);
                    }
                }
            }
        }
        first = null;
        index = total;
        lastInfos = infos.size();
        lastEntities = entities.size();
        lastTiles = tiles.size();
        if (preindex) plan.finishAdopt(infos, ri, fresh && version == Visibility.version(), n0, n1, n2, n3, n4);
        ++bulkApplied;
        return true;
    }

    // This private replacement only enters the two verified call sites
    // isEmpty and poll. Resolve one object just as M5 reads it and avoid
    // filling a second, temporary array of references on every camera turn.
    @Override public boolean isEmpty() { return index == end; }

    @Override public Object poll() {
        if (isEmpty()) return null;
        int i = index++;
        if (i == 0) {
            Info root = first;
            first = null;
            return root;
        }
        int slot = plan.slot(i), route = plan.route(i);
        RenderChunk section = grid[slot];
        if (plan.stamps == null) section.func_178577_a(frame);
        else plan.stamps[slot] = frame;
        Info info = (Info) ((Node) section).nt$info();
        info.nt$initialize(FACES[(route >> 6) - 1], route & 63);
        return info;
    }

    public static void check(Object value) {
        M5Queue queue = audit;
        if (queue == null) return;
        if (queue.version != Visibility.version()) {
            audit = null;
            return;
        }
        NativeWalk plan = queue.plan;
        int i = queue.checked++;
        Info info = (Info) value;
        int route = info.nt$bits() | (info.nt$face() == null ? 0 : (info.nt$face().ordinal() + 1) << 6);
        if (i >= plan.size() || info.nt$section() != queue.grid[plan.slot(i)] || route != plan.route(i))
            throw new AssertionError("M5 walk frame " + queue.frame + " at " + i + " expected "
                    + info.nt$section().func_178568_j() + "/" + route + " got " + (i >= plan.size() ? "end"
                    : queue.grid[plan.slot(i)].func_178568_j() + "/" + plan.route(i)));
    }

    public static void finish() {
        finish(null, null, null);
    }

    public static void finish(List<?> infos, List<?> entities, List<?> tiles) {
        M5Queue queue = audit;
        audit = null;
        if (queue == null || queue.version != Visibility.version()) return;
        if (queue.checked != queue.plan.size())
            throw new AssertionError("M5 walk length " + queue.checked + " vs " + queue.plan.size());
        queue.plan.checkStamps(queue.frame, queue.checked);
        if (!NO_BULK && infos != null && entities != null && tiles != null && queue.baseInfos >= 0)
            queue.verifyBulk(infos, entities, tiles);
    }

    void verifyBulk(List<?> infos, List<?> entities, List<?> tiles) {
        if (CHUNK_ENTITIES == null || grid.length == 0 || !(grid[0] instanceof Node)) return;
        final boolean trackDirty = grid[0] instanceof SectionStamp.Updates;
        if (trackDirty && SectionSearch.updateVersion() != auditDirtyVer) return;
        if (UNLOADED_COL_CACHE && SectionSearch.chunkEpoch() != auditChunkVer) return;
        if (auditInfos == null) {
            auditInfos = new ArrayList<>();
            auditEntities = new ArrayList<>();
            auditTiles = new ArrayList<>();
        }
        auditInfos.clear();
        auditEntities.clear();
        auditTiles.clear();
        final int epoch2 = nextColEpoch();
        final boolean useClean = trackDirty && syncCleanVersion(auditDirtyVer);
        final int unloadedKey = resolveUnloadedKey(auditChunkVer);
        final int total = plan.size();
        final byte[] layers = plan.layers;
        for (int i = 0; i < total; ++i) {
            final int slot = plan.slot(i);
            final RenderChunk section = grid[slot];
            final int mask = layers[slot] & 31;
            boolean addInfo = (mask & 15) != 0;
            if (!addInfo) {
                boolean cachedClean = useClean && (cleanBits[slot >>> 6] & (1L << slot)) != 0L;
                boolean dirty = section.func_178569_m();
                if (cachedClean && dirty)
                    throw new AssertionError("M5 bulk cleanAt missed dirty flag at slot " + slot);
                addInfo = dirty;
                if (!dirty && useClean) cleanBits[slot >>> 6] |= (1L << slot);
            }
            final int col = slotCol[slot];
            final int cs = colState[col];
            final boolean addEnt;
            if ((cs & ~1) == epoch2) {
                addEnt = (cs & 1) != 0;
            } else {
                boolean cachedCol = unloadedKey != 0 && unloadedAt[col] == unloadedKey;
                Chunk cachedObj = cachedCol ? colChunk[col] : null;
                Chunk ch = ((Node) section).nt$chunk();
                addEnt = chunkHasEntities(ch);
                if (cachedCol && cachedObj == null && (addEnt || !isUnloadedEmpty(ch))) {
                    throw new AssertionError("M5 bulk unloadedAt missed loaded chunk at col " + col
                            + " slot " + slot + " hasEntities=" + addEnt + " chunk=" + ch);
                }
                if (cachedCol && cachedObj != null && cachedObj.func_177410_o() && cachedObj != ch) {
                    throw new AssertionError("M5 bulk colChunk stale at col " + col + " slot " + slot);
                }
                colState[col] = epoch2 | (addEnt ? 1 : 0);
                if (unloadedKey != 0) {
                    if (!addEnt && isUnloadedEmpty(ch)) {
                        colChunk[col] = null;
                        unloadedAt[col] = unloadedKey;
                    } else if (LOADED_COL_CACHE && ch != null && ch.func_177410_o()) {
                        colChunk[col] = ch;
                        colChunkPopulated = true;
                        unloadedAt[col] = unloadedKey;
                    }
                }
            }
            final boolean addTile = (mask & 16) != 0;
            if (addInfo | addEnt | addTile) {
                Object info = i == 0 ? auditRoot : ((Node) section).nt$info();
                if (addInfo) auditInfos.add(info);
                if (addEnt) auditEntities.add(info);
                if (addTile) auditTiles.add(info);
            }
        }
        if (version != Visibility.version() || (trackDirty && SectionSearch.updateVersion() != auditDirtyVer)
                || (UNLOADED_COL_CACHE && SectionSearch.chunkEpoch() != auditChunkVer)) return;
        compareList("renderInfos", infos, baseInfos, auditInfos);
        compareList("renderInfosEntities", entities, baseEntities, auditEntities);
        compareList("renderInfosTileEntities", tiles, baseTiles, auditTiles);
        if (auditBounded) {
            verifyBoundedEquivalence(infos, entities, tiles, trackDirty);
        }
    }

    private void verifyBoundedEquivalence(List<?> infos, List<?> entities, List<?> tiles, boolean trackDirty) {
        if (version != Visibility.version() || (trackDirty && SectionSearch.updateVersion() != auditDirtyVer)
                || (UNLOADED_COL_CACHE && SectionSearch.chunkEpoch() != auditChunkVer)) return;
        long boundedLen = plan.verifyBoundedM5(auditOriginX, auditOriginZ, auditRootSlot, auditSmart,
                auditDistanceSq, auditMaxY, auditMinX, auditMaxX, auditMinZ, auditMaxZ);
        int boundedTotal = (int) boundedLen;
        if (boundedTotal <= 0) {
            throw new AssertionError("M5 bounded traversal failed on audit frame " + frame);
        }
        if (auditBoundedInfos == null) {
            auditBoundedInfos = new ArrayList<>();
            auditBoundedEntities = new ArrayList<>();
            auditBoundedTiles = new ArrayList<>();
        }
        auditBoundedInfos.clear();
        auditBoundedEntities.clear();
        auditBoundedTiles.clear();
        final int epoch2 = nextColEpoch();
        final byte[] layers = plan.layers;
        for (int i = 0; i < boundedTotal; ++i) {
            final int slot = plan.orderSlot(i);
            final RenderChunk section = grid[slot];
            final int mask = layers[slot] & 31;
            boolean addInfo = (mask & 15) != 0 || section.func_178569_m();
            final int col = slotCol[slot];
            final int cs = colState[col];
            final boolean addEnt;
            if ((cs & ~1) == epoch2) {
                addEnt = (cs & 1) != 0;
            } else {
                addEnt = chunkHasEntities(((Node) section).nt$chunk());
                colState[col] = epoch2 | (addEnt ? 1 : 0);
            }
            final boolean addTile = (mask & 16) != 0;
            if (addInfo | addEnt | addTile) {
                Object info = i == 0 ? auditRoot : ((Node) section).nt$info();
                if (addInfo) auditBoundedInfos.add(info);
                if (addEnt) auditBoundedEntities.add(info);
                if (addTile) auditBoundedTiles.add(info);
            }
        }
        if (version != Visibility.version() || (trackDirty && SectionSearch.updateVersion() != auditDirtyVer)
                || (UNLOADED_COL_CACHE && SectionSearch.chunkEpoch() != auditChunkVer)) return;
        compareList("bounded renderInfosEntities", entities, baseEntities, auditBoundedEntities);
        compareList("bounded renderInfosTileEntities", tiles, baseTiles, auditBoundedTiles);
        int bi = 0, bLen = auditBoundedInfos.size();
        for (int ai = baseInfos, aEnd = infos.size(); ai < aEnd; ++ai) {
            Object actual = infos.get(ai);
            if (bi < bLen && auditBoundedInfos.get(bi) == actual) {
                ++bi;
                continue;
            }
            // Any section omitted by loaded-chunk bounds must be an empty unloaded
            // section that only entered renderInfos due to needsUpdate == true.
            RenderChunk sec = ((Info) actual).nt$section();
            Chunk ch = ((Node) sec).nt$chunk();
            CompiledChunk compiled = sec.func_178571_g();
            if (!compiled.func_178489_a() || !compiled.func_178485_b().isEmpty()
                    || !isUnloadedEmpty(ch) || !sec.func_178569_m()) {
                throw new AssertionError("M5 bounded renderInfos frame " + frame
                        + " omitted non-empty/loaded section at " + sec.func_178568_j()
                        + " empty=" + compiled.func_178489_a() + " dirty=" + sec.func_178569_m()
                        + " chunk=" + ch);
            }
        }
        if (bi != bLen) {
            throw new AssertionError("M5 bounded renderInfos frame " + frame
                    + " had extra entry at " + bi + " / " + bLen);
        }
    }

    private void compareList(String name, List<?> actual, int base, List<Object> expected) {
        int actualLen = actual.size() - base;
        if (actualLen != expected.size())
            throw new AssertionError("M5 bulk " + name + " frame " + frame + " size " + actualLen
                    + " != " + expected.size());
        for (int i = 0; i < actualLen; ++i) {
            if (actual.get(base + i) != expected.get(i))
                throw new AssertionError("M5 bulk " + name + " frame " + frame + " diverged at " + i);
        }
    }

    // Package-private test entry point to exercise bulk drain directly.
    void prepareForTest(Info root, int frame, int count, int version, long auditDirtyVer,
                        int baseInfos, int baseEntities, int baseTiles) {
        this.first = root;
        this.auditRoot = root;
        this.frame = frame;
        this.index = 0;
        this.end = count;
        this.version = version;
        this.auditDirtyVer = auditDirtyVer;
        this.auditChunkVer = SectionSearch.chunkEpoch();
        this.auditBounded = false;
        this.baseInfos = baseInfos;
        this.baseEntities = baseEntities;
        this.baseTiles = baseTiles;
    }

    void prepareBoundedAuditForTest(int originX, int originZ, int rootSlot, boolean smart,
                                    int distanceSq, int maxY, int minX, int maxX, int minZ, int maxZ) {
        this.auditBounded = true;
        this.auditOriginX = originX;
        this.auditOriginZ = originZ;
        this.auditRootSlot = rootSlot;
        this.auditSmart = smart;
        this.auditDistanceSq = distanceSq;
        this.auditMaxY = maxY;
        this.auditMinX = minX;
        this.auditMaxX = maxX;
        this.auditMinZ = minZ;
        this.auditMaxZ = maxZ;
    }
}
