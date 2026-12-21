package terrain.client;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import net.minecraft.client.renderer.ViewFrustum;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;
import net.minecraft.world.chunk.Chunk;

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
    private static final MethodHandle CHUNK_ENTITIES = resolveChunkEntities();
    private static M5Queue audit;
    static int applied, bulkApplied;
    private static List<?> terrain;
    private static NativeWalk traversal;
    private final RenderChunk[] grid;
    private final int width;
    private final NativeWalk plan;
    private final short[] slotCol;
    private final int[] colEpoch;
    private final byte[] colHasEntities;
    private final long[] cleanAt;
    private int drainEpoch;
    private int frame, checked, version;
    private int index, end;
    private int lastInfos, lastEntities, lastTiles;
    private int baseInfos = -1, baseEntities = -1, baseTiles = -1;
    private long auditDirtyVer;
    private Info first, auditRoot;
    private ArrayList<Object> auditInfos, auditEntities, auditTiles;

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
        colEpoch = new int[columns];
        colHasEntities = new byte[columns];
        cleanAt = new long[grid.length];
        slotCol = new short[grid.length];
        int stride = width * 16;
        for (int s = 0; s < grid.length; ++s)
            slotCol[s] = (short) ((s / stride) * width + (s % width));
    }

    public static void reset() {
        audit = null;
        if (traversal != null) traversal.clearAdopt();
        if (terrain != null) Visibility.rebuilding(terrain);
        terrain = null;
        traversal = null;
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
        return queue.start(original, root, origin, camera, frame, smart, fog ? distanceSq : -1, maxY, sections);
    }

    private Deque<?> start(Deque<?> original, Info root, BlockPos origin, ICamera camera, int frame,
                           boolean smart, int distanceSq, int maxY, List<?> sections) {
        BlockPos pos = root.nt$section().func_178568_j();
        int y = pos.func_177956_o() >> 4;
        if (y < 0 || y >= 16) return original;
        int slot = (Math.floorMod(pos.func_177952_p() >> 4, width)*16 + y)*width
                + Math.floorMod(pos.func_177958_n() >> 4, width);
        version = Visibility.version();
        if (grid[slot] != root.nt$section() || !plan.searchM5(camera, origin, slot, smart, distanceSq, maxY)
                || version != Visibility.version()) return original;
        terrain = sections;
        traversal = plan;
        // Alternate during image audits so both the queue comparison and
        // its production consumer are exercised in the same world.
        if (VERIFY_ALL || (NativeWalk.VERIFY && (frame & 1) == 0)) {
            // In a verification launch, compare against the unmodified M5
            // algorithm on the same camera, frame, fog and compiled meshes.
            this.frame = frame;
            checked = 0;
            auditRoot = root;
            auditDirtyVer = SectionSearch.updateVersion();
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

    boolean drainAll(List<Object> infos, List<Object> entities, List<Object> tiles) {
        if (CHUNK_ENTITIES == null || grid.length == 0 || !(grid[0] instanceof Node)) return false;
        final int total = end;
        final RenderChunk[] grid = this.grid;
        final byte[] layers = plan.layers;
        final int[] stamps = plan.stamps;
        final int frame = this.frame;
        final boolean trackDirty = grid[0] instanceof SectionStamp.Updates;
        final long dirtyVer = trackDirty ? SectionSearch.updateVersion() : 0L;
        final boolean preindex = plan.canPreindex() && infos.isEmpty();

        if (infos instanceof ArrayList && lastInfos > 16)
            ((ArrayList<?>) infos).ensureCapacity(Math.min(total, lastInfos + (lastInfos >>> 3) + 16));
        if (entities instanceof ArrayList && lastEntities > 16)
            ((ArrayList<?>) entities).ensureCapacity(Math.min(total, lastEntities + (lastEntities >>> 3) + 16));
        if (tiles instanceof ArrayList && lastTiles > 16)
            ((ArrayList<?>) tiles).ensureCapacity(Math.min(total, lastTiles + (lastTiles >>> 3) + 16));

        int epoch = ++drainEpoch;
        if (epoch == 0) {
            Arrays.fill(colEpoch, 0);
            epoch = ++drainEpoch;
        }
        if (preindex) plan.beginAdopt();

        final boolean fresh = version == Visibility.version();
        int ri = 0;
        for (int i = 0; i < total; ++i) {
            final int slot = plan.slot(i);
            final int route = i == 0 ? 0 : plan.route(i);
            if (i > 0) {
                if (stamps != null) stamps[slot] = frame;
                else grid[slot].func_178577_a(frame);
            }

            int mask;
            RenderChunk section = null;
            if (fresh) {
                mask = layers[slot] & 31;
            } else {
                section = grid[slot];
                CompiledChunk compiled = section.func_178571_g();
                mask = (compiled.func_178489_a() ? 0 : 1) | (compiled.func_178485_b().isEmpty() ? 0 : 16);
            }

            boolean addInfo = (mask & 15) != 0;
            if (!addInfo) {
                if (!trackDirty || dirtyVer == 0L || cleanAt[slot] != dirtyVer) {
                    if (section == null) section = grid[slot];
                    if (section.func_178569_m()) {
                        addInfo = true;
                    } else if (trackDirty && dirtyVer != 0L) {
                        cleanAt[slot] = dirtyVer;
                    }
                }
            }

            final int col = slotCol[slot];
            final boolean addEnt;
            if (colEpoch[col] == epoch) {
                addEnt = colHasEntities[col] != 0;
            } else {
                if (section == null) section = grid[slot];
                addEnt = chunkHasEntities(((Node) section).nt$chunk());
                colEpoch[col] = epoch;
                colHasEntities[col] = addEnt ? (byte) 1 : (byte) 0;
            }

            final boolean addTile = (mask & 16) != 0;

            if (addInfo | addEnt | addTile) {
                final Info info;
                if (i == 0) {
                    info = first;
                } else {
                    if (section == null) section = grid[slot];
                    info = (Info) ((Node) section).nt$info();
                    info.nt$initialize(FACES[(route >> 6) - 1], route & 63);
                }
                if (addInfo) {
                    infos.add(info);
                    if (preindex) plan.addAdopted(ri++, slot, fresh ? mask : (layers[slot] & 31));
                }
                if (addEnt) entities.add(info);
                if (addTile) tiles.add(info);
            }
        }
        first = null;
        index = total;
        lastInfos = infos.size();
        lastEntities = entities.size();
        lastTiles = tiles.size();
        if (preindex) plan.finishAdopt(infos, ri, fresh && version == Visibility.version());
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
        if (auditInfos == null) {
            auditInfos = new ArrayList<>();
            auditEntities = new ArrayList<>();
            auditTiles = new ArrayList<>();
        }
        auditInfos.clear();
        auditEntities.clear();
        auditTiles.clear();
        int epoch = ++drainEpoch;
        if (epoch == 0) {
            Arrays.fill(colEpoch, 0);
            epoch = ++drainEpoch;
        }
        final int total = plan.size();
        final byte[] layers = plan.layers;
        for (int i = 0; i < total; ++i) {
            final int slot = plan.slot(i);
            final RenderChunk section = grid[slot];
            final int mask = layers[slot] & 31;
            boolean addInfo = (mask & 15) != 0;
            if (!addInfo) {
                boolean cachedClean = trackDirty && auditDirtyVer != 0L && cleanAt[slot] == auditDirtyVer;
                boolean dirty = section.func_178569_m();
                if (cachedClean && dirty)
                    throw new AssertionError("M5 bulk cleanAt missed dirty flag at slot " + slot);
                addInfo = dirty;
                if (!dirty && trackDirty && auditDirtyVer != 0L) cleanAt[slot] = auditDirtyVer;
            }
            final int col = slotCol[slot];
            final boolean addEnt;
            if (colEpoch[col] == epoch) {
                addEnt = colHasEntities[col] != 0;
            } else {
                addEnt = chunkHasEntities(((Node) section).nt$chunk());
                colEpoch[col] = epoch;
                colHasEntities[col] = addEnt ? (byte) 1 : (byte) 0;
            }
            final boolean addTile = (mask & 16) != 0;
            if (addInfo | addEnt | addTile) {
                Object info = i == 0 ? auditRoot : ((Node) section).nt$info();
                if (addInfo) auditInfos.add(info);
                if (addEnt) auditEntities.add(info);
                if (addTile) auditTiles.add(info);
            }
        }
        if (version != Visibility.version() || (trackDirty && SectionSearch.updateVersion() != auditDirtyVer)) return;
        compareList("renderInfos", infos, baseInfos, auditInfos);
        compareList("renderInfosEntities", entities, baseEntities, auditEntities);
        compareList("renderInfosTileEntities", tiles, baseTiles, auditTiles);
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
        this.baseInfos = baseInfos;
        this.baseEntities = baseEntities;
        this.baseTiles = baseTiles;
    }
}
