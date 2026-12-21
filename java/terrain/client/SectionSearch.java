package terrain.client;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.RandomAccess;
import java.util.Arrays;
import java.util.List;
import net.minecraft.util.ClassInheritanceMultiMap;
import java.util.Queue;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.renderer.ViewFrustum;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;

/**
 * Walk the same section graph, keeping the game's roots, direction order,
 * portal checks, frame stamps and camera. The x/z grid wraps as the player
 * moves. Only its world positions change, so adjacency is built once.
 */
public final class SectionSearch {
    private static final EnumFacing[] faces = EnumFacing.values();
    private static final int[] exits = new int[64];
    private static final int[] offsetX = new int[6], offsetZ = new int[6];
    private static volatile SectionSearch current;
    private static final boolean NATIVE = !Boolean.getBoolean("nativeterrain.javaWalk");
    private final NativeWalk nativeWalk;
    private int lastFrame = Integer.MIN_VALUE;
    private M5Queue m5;
    private int centerX, centerZ;
    private boolean positioned;
    private static boolean verifiedPosition;
    static boolean enabled = !Boolean.getBoolean("nativeterrain.noSearch");
    static int searches;
    private static long started;

    static {
        for (int f = 0; f < 6; f++) {
            int reverse = 1 << faces[f].func_176734_d().ordinal();
            for (int path = 0; path < 64; ++path)
                if ((path & reverse) == 0) exits[path] |= 1 << f;
            offsetX[f] = faces[f].func_82601_c() * 16;
            offsetZ[f] = faces[f].func_82599_e() * 16;
        }
    }

    private final int width;
    private final RenderChunk[] grid;
    private final int[] adjacent, pending, routes, visited;
    private final byte[] boundsX, boundsZ;
    private final SectionInfo[] records;
    private final SectionClip clip;
    // CompiledChunk instances are replaced when geometry changes. Cache the
    // material and portal masks by identity, never by world coordinates alone.
    private final CompiledChunk[] meshes;
    private final byte[] portals, layers;
    private final ClassInheritanceMultiMap<?>[] occupants;
    private final long[] emptyAt, cleanAt;
    private static final AtomicLong updateVersion = new AtomicLong(1);
    private static final AtomicLong chunkEpoch = new AtomicLong(1);
    private static boolean verifiedUpdates;
    private List<?> published;
    private int publishedSize;

    private SectionSearch(int width, RenderChunk[] grid) {
        this.width = width;
        clip = new SectionClip(width);
        meshes = new CompiledChunk[grid.length];
        layers = new byte[grid.length];
        portals = new byte[grid.length * 6];
        occupants = new ClassInheritanceMultiMap<?>[grid.length];
        emptyAt = new long[grid.length];
        cleanAt = new long[grid.length];
        this.grid = grid;
        adjacent = new int[grid.length * 6];
        pending = new int[grid.length];
        routes = new int[grid.length];
        visited = new int[grid.length];
        int radius = (width / 2) * 16;
        // Fold horizontal distance checks into the mask of possible exits.
        // Include the two outer positions that can step back into range.
        boundsX = new byte[2 * (radius + 16) + 1];
        boundsZ = new byte[boundsX.length];
        for (int i = 0; i < boundsX.length; ++i) {
            int delta = i - radius - 16;
            for (int f = 0; f < 6; ++f) {
                if (Math.abs(delta + offsetX[f]) <= radius) boundsX[i] |= 1 << f;
                if (Math.abs(delta + offsetZ[f]) <= radius) boundsZ[i] |= 1 << f;
            }
        }
        records = new SectionInfo[grid.length];
        for (int z = 0; z < width; z++) {
            for (int y = 0; y < 16; y++) {
                for (int x = 0; x < width; x++) {
                    int base = index(x, y, z) * 6;
                    for (int f = 0; f < 6; f++)
                        adjacent[base + f] = index(x + faces[f].func_82601_c(),
                                y + faces[f].func_96559_d(), z + faces[f].func_82599_e());
                }
            }
        }
        nativeWalk = NATIVE && NativeTerrain.nativeCopy && terrain.vulkan.Vulkan.active()
                ? new NativeWalk(width, grid, adjacent) : null;
    }

    // A view of odd width W picks origins at multiples of 16 in the
    // interval [floor(x)-8-8W, floor(x)-8+8W). The left endpoint crosses
    // a multiple of 16 on exactly the same step as (floor(x)-1) >> 4.
    static int center(double position) {
        return (net.minecraft.util.MathHelper.func_76128_c(position) - 1) >> 4;
    }

    static void moved() {
        SectionSearch search = current;
        if (search != null) search.positioned = false;
        chunkChanged();
    }

    public static void reposition(ViewFrustum view, double x, double z) {
        SectionSearch search = current;
        if (search == null || search.nativeWalk == null || search.nativeWalk.stamps == null
                || view.getClass() != ViewFrustum.class || view.field_178164_f != search.grid
                || !NativeTerrain.active() || !(Math.abs(x) <= 30000000 && Math.abs(z) <= 30000000)) {
            view.func_178163_a(x, z);
            return;
        }
        int cx = center(x), cz = center(z);
        boolean same = search.positioned && search.centerX == cx && search.centerZ == cz;
        if (same && !NativeWalk.VERIFY) return;
        view.func_178163_a(x, z);
        if (same) {
            if (!search.positioned) throw new AssertionError("Unexpected section movement");
            if (!verifiedPosition) {
                verifiedPosition = true;
                System.out.println("[Native Terrain] view grid alignment verified");
            }
        }
        search.centerX = cx;
        search.centerZ = cz;
        search.positioned = true;
    }

    static void changed(RenderChunk chunk) {
        SectionSearch search = current;
        if (search != null && search.nativeWalk != null) search.nativeWalk.changed(chunk);
    }

    // Called after the original field store, including on compilation workers.
    // A section is only remembered as clean. Clearing the flag never invalidates
    // that fact. Newly exposed slots start unknown or keep their own history.
    public static void updateFlag(boolean value) {
        if (value) updateVersion.incrementAndGet();
    }

    static long updateVersion() { return updateVersion.get(); }

    public static void chunkChanged() {
        if (chunkEpoch.incrementAndGet() == 0L) chunkEpoch.incrementAndGet();
    }

    static long chunkEpoch() { return chunkEpoch.get(); }

    public static List<?> rebuilds(List<?> source, Set<?> prior) {
        SectionSearch search = lookup(source);
        if (search == null || search.nativeWalk == null || search.nativeWalk.stamps == null
                || !(search.grid[0] instanceof SectionStamp.Updates) || !prior.isEmpty()
                || !Visibility.current(search.nativeWalk)) return source;
        long version = updateVersion.get();
        if (version == 0 || !search.clean(version) || updateVersion.get() != version) return source;
        if (NativeWalk.VERIFY) {
            for (int i = 0; i < source.size(); ++i) {
                RenderChunk section = ((SectionInfo) source.get(i)).nt$section();
                if (section != search.grid[search.pending[i]]) throw new AssertionError("Section order");
                if (section.func_178569_m() && updateVersion.get() == version)
                    throw new AssertionError("Missed a section rebuild");
            }
            if (!verifiedUpdates) {
                verifiedUpdates = true;
                System.out.println("[Native Terrain] clean section scan verified");
            }
        }
        return Collections.emptyList();
    }

    private boolean clean(long version) {
        for (int i = 0; i < publishedSize; ++i) {
            int slot = pending[i];
            if (cleanAt[slot] == version) continue;
            if (grid[slot].func_178569_m()) return false;
            cleanAt[slot] = version;
        }
        return true;
    }

    public static int previous(int[] stamps, int slot, int initial) {
        return stamps == null ? initial : stamps[slot];
    }

    public static boolean mark(int[] stamps, int slot, int frame) {
        if (stamps[slot] == frame) return false;
        stamps[slot] = frame;
        return true;
    }

    private int index(int x, int y, int z) {
        if (y < 0 || y >= 16) return -1;
        return (Math.floorMod(z, width) * 16 + y) * width + Math.floorMod(x, width);
    }

    static SectionSearch lookup(List<?> list) {
        return current != null && current.published == list && list.size() == current.publishedSize ? current : null;
    }

    static void invalidateOccupants() {
        if (current == null) return;
        Arrays.fill(current.occupants, null);
        Arrays.fill(current.emptyAt, 0);
    }

    boolean entities(List<?> source, net.minecraft.client.multiplayer.WorldClient world, List<Object> result) {
        long epoch = SectionOccupancy.epoch();
        for (int i = 0; i < publishedSize; ++i) {
            int slot = pending[i];
            if (epoch != 0 && emptyAt[slot] == epoch) continue;
            ClassInheritanceMultiMap<?> map = occupants[slot];
            if (map == null) {
                map = Visibility.collection(world, source.get(i));
                if (map == null) return false;
                occupants[slot] = map;
            }
            if (!map.isEmpty()) result.add(source.get(i));
            else if (map.getClass() == ClassInheritanceMultiMap.class) emptyAt[slot] = epoch;
        }
        if (epoch != SectionOccupancy.epoch()) return false;
        if (NativeWalk.VERIFY && epoch != 0) {
            int found = 0;
            for (int i = 0; i < publishedSize; ++i) {
                if (!occupants[pending[i]].isEmpty() && (found == result.size() || source.get(i) != result.get(found++)))
                    throw new AssertionError("Missing or reordered occupied section at " + i);
            }
            if (found != result.size()) throw new AssertionError("Extra occupied section");
        }
        return true;
    }

    private int allowed(int slot, int entry, CompiledChunk mesh) {
        int key = slot * 6 + entry;
        int mask = portals[key];
        if (mask < 0) {
            mask = 0;
            for (int f = 0; f < 6; ++f)
                if (mesh.func_178495_a(faces[entry], faces[f])) mask |= 1 << f;
            portals[key] = (byte) mask;
        }
        return mask;
    }

    public static void begin() { started = System.nanoTime(); }
    public static void end() { NativeTerrain.setupNanos += System.nanoTime() - started; }

    static void clear() {
        if (current != null && current.nativeWalk != null) current.nativeWalk.report();
        M5Queue.reset();
        M5Queue.clearReposition();
        TickOpt.clearVisualCaches();
        current = null;
        searches = 0;
        chunkChanged();
    }

    // A prior result is reusable only while it is still the exact list we
    // published. Drop every identity-based cache before touching its entries.
    static long recycled;
    private static final boolean LAZY = !Boolean.getBoolean("nativeterrain.eagerSections");

    public static List<Object> storage(List<Object> previous) {
        if (enabled && NativeTerrain.active()) {
            if (previous != null && (previous.getClass() == ArrayList.class || previous instanceof Sections)) {
                SectionSearch search = lookup(previous);
                if (search != null) {
                    search.published = null;
                    Visibility.rebuilding(previous);
                    previous.clear();
                    ++recycled;
                    return previous;
                }
            }
            if (NATIVE && LAZY && terrain.vulkan.Vulkan.active()) return new Sections();
        }
        return new ArrayList<>();
    }

    // The game owns a List. Only a few of its entries are usually read by
    // the material and entity passes. Defer their construction, retaining
    // vanilla objects and order, and expand to a normal list on any edits.
    private static final class Sections extends AbstractList<Object> implements RandomAccess {
        final ArrayList<Object> items = new ArrayList<>();
        SectionSearch view;
        SectionInfo root;
        int length;

        void attach(SectionSearch walk, SectionInfo first, int size) {
            clear();
            view = walk;
            root = first;
            length = size;
            walk.attached = this;
        }

        @Override public int size() { return view == null ? items.size() : length; }

        @Override public Object get(int index) {
            if (view == null) return items.get(index);
            if (index < 0 || index >= length) throw new IndexOutOfBoundsException();
            if (index == 0) return root;
            return view.info(root, view.pending[index], view.nativeWalk.route(index));
        }

        private void detach() {
            view.attached = null;
            view = null;
            root = null;
        }

        @Override public void clear() {
            if (view != null) detach();
            items.clear();
            ++modCount;
        }

        void expand() {
            if (view == null) return;
            items.ensureCapacity(length);
            for (int i = 0; i < length; ++i) items.add(get(i));
            detach();
        }

        @Override public void add(int index, Object item) {
            expand();
            items.add(index, item);
            ++modCount;
        }

        @Override public Object set(int index, Object item) {
            expand();
            return items.set(index, item);
        }

        @Override public Object remove(int index) {
            expand();
            Object result = items.remove(index);
            ++modCount;
            return result;
        }
    }

    private Sections attached;

    static M5Queue m5(ViewFrustum view, int distance, int frame) {
        if (!enabled || !NATIVE || !NativeTerrain.active() || !terrain.vulkan.Vulkan.active()
                || view.getClass() != ViewFrustum.class || distance < 1 || distance > 32) return null;
        int width = distance * 2 + 1;
        RenderChunk[] grid = view.field_178164_f;
        if (grid.length != width * width * 16 || !(grid[0] instanceof M5Queue.Node)) return null;
        if (current == null || current.grid != grid) current = new SectionSearch(width, grid);
        SectionSearch search = current;
        boolean fresh = frame > search.lastFrame;
        search.lastFrame = frame;
        if (!fresh || search.nativeWalk == null) return null;
        if (search.m5 == null) search.m5 = new M5Queue(grid, width, search.nativeWalk);
        return search.m5;
    }

    // Called at the head of the original queue loop. Returning false gives the
    // still-intact queue to Minecraft, including for nonstandard render grids.
    public static boolean drained(Queue<?> roots, List<Object> output, ViewFrustum view, BlockPos origin,
                                  int distance, ICamera camera, int frame, boolean smart) {
        if (roots.isEmpty()) return true;
        if (!enabled || !NativeTerrain.active() || !output.isEmpty()
                || view.getClass() != ViewFrustum.class || distance < 1 || distance > 32) return false;
        int width = distance * 2 + 1;
        RenderChunk[] grid = view.field_178164_f;
        if (grid.length != width * width * 16 || roots.size() > grid.length) return false;
        if (current == null || current.grid != grid) current = new SectionSearch(width, grid);
        return current.walk(roots, output, origin, distance * 16, camera, frame, smart);
    }

    private boolean walk(Queue<?> roots, List<Object> output, BlockPos origin, int radius,
                         ICamera camera, int frame, boolean smart) {
        if (attached != null) attached.expand();
        published = null;
        int tail = 0;
        for (Object root : roots) {
            if (!(root instanceof SectionInfo)) return false;
            RenderChunk chunk = ((SectionInfo) root).nt$section();
            BlockPos pos = chunk.func_178568_j();
            int slot = index(pos.func_177958_n() >> 4, pos.func_177956_o() >> 4, pos.func_177952_p() >> 4);
            if (slot < 0 || grid[slot] != chunk) return false;
            pending[tail++] = slot;
            routes[slot] = 0;
        }
        SectionInfo factory = (SectionInfo) roots.peek();
        // Leave a little headroom when the visible set grows.
        if (output.getClass() == ArrayList.class && publishedSize > 10)
            ((ArrayList<?>) output).ensureCapacity(publishedSize + (publishedSize >>> 3));
        while (!roots.isEmpty()) output.add(roots.remove());
        if (++searches == 0) {
            Arrays.fill(visited, 0);
            searches++;
        }
        boolean collect = Visibility.enabled;
        int generation = collect ? Visibility.begin() : 0;
        boolean fresh = frame > lastFrame;
        lastFrame = frame;
        boolean found = collect && fresh && tail == 1 && nativeWalk != null
                && nativeWalk.search(camera, origin, pending[0], smart) && generation == Visibility.version();
        if (found && !NativeWalk.VERIFY) {
            publishNative(factory, output, frame, generation);
            return true;
        }
        boolean regular = clip.prepare(camera, origin.func_177958_n(), origin.func_177952_p());
        for (int head = 0; head < tail; head++) {
            int slot = pending[head];
            RenderChunk chunk = grid[slot];
            BlockPos pos = chunk.func_178568_j();
            int x = pos.func_177958_n() - origin.func_177958_n() + radius + 16;
            int z = pos.func_177952_p() - origin.func_177952_p() + radius + 16;
            // Six path bits, three arrival bits (zero for a root), then depth.
            int route = routes[slot], path = route & 63, arrival = (route >>> 6) & 7;
            int depth = (route >>> 9) + 1;
            CompiledChunk mesh = chunk.func_178571_g();
            if (meshes[slot] != mesh) {
                meshes[slot] = mesh;
                layers[slot] = (byte) Visibility.mask(mesh);
                Arrays.fill(portals, slot * 6, slot * 6 + 6, (byte) -1);
            }
            if (collect && layers[slot] != 0) Visibility.append(output.get(head), layers[slot]);
            if ((x | z) < 0 || x >= boundsX.length || z >= boundsZ.length) continue;
            int allowed = boundsX[x] & boundsZ[z] & (smart ? exits[path] : 63);
            if (smart && arrival != 0)
                allowed &= allowed(slot, faces[arrival - 1].func_176734_d().ordinal(), mesh);
            for (; allowed != 0; allowed &= allowed - 1) {
                int f = Integer.numberOfTrailingZeros(allowed);
                int next = adjacent[slot * 6 + f];
                if (next < 0 || visited[next] == searches) continue;
                visited[next] = searches;
                RenderChunk neighbor = grid[next];
                if (!neighbor.func_178577_a(frame)) continue;
                if (regular ? !clip.visible(next, camera, neighbor.field_178591_c)
                            : !camera.func_78546_a(neighbor.field_178591_c)) continue;
                int childPath = path | (1 << f);
                int childRoute = (depth << 9) | ((f + 1) << 6) | childPath;
                SectionInfo info = records[next];
                if (info == null || routes[next] != childRoute || info.nt$section() != neighbor) {
                    info = factory.nt$next(neighbor, faces[f], depth);
                    for (int bits = childPath; bits != 0; bits &= bits - 1)
                        info.nt$path().add(faces[Integer.numberOfTrailingZeros(bits)]);
                    records[next] = info;
                    routes[next] = childRoute;
                }
                output.add(info);
                pending[tail++] = next;
            }
        }
        publishedSize = tail;
        published = output;
        if (collect && Visibility.publish(output, generation) && found) {
            nativeWalk.verify(frame, tail, pending, routes, layers);
            if (output instanceof Sections) {
                for (int i = 1; i < tail; ++i)
                    if (info(factory, pending[i], nativeWalk.route(i)) != output.get(i))
                        throw new AssertionError("Deferred section mismatch " + i);
                ((Sections) output).attach(this, factory, tail);
            }
            Visibility.useOrder(nativeWalk);
        }
        return true;
    }

    private SectionInfo info(SectionInfo factory, int slot, int route) {
        SectionInfo info = records[slot];
        // The native snapshot validates the stock grid's chunk identities.
        if (info == null || route != routes[slot]) {
            info = factory.nt$next(grid[slot], faces[((route >>> 6) & 7) - 1], route >>> 9);
            for (int bits = route & 63; bits != 0; bits &= bits - 1)
                info.nt$path().add(faces[Integer.numberOfTrailingZeros(bits)]);
            records[slot] = info;
            routes[slot] = route;
        }
        return info;
    }

    private void publishNative(SectionInfo factory, List<Object> output, int frame, int generation) {
        int count = nativeWalk.size();
        for (int i = 1; i < count; ++i) {
            int slot = pending[i] = nativeWalk.slot(i);
            if (nativeWalk.stamps != null) nativeWalk.stamps[slot] = frame;
            else grid[slot].func_178577_a(frame);
        }
        if (output instanceof Sections) ((Sections) output).attach(this, factory, count);
        else for (int i = 1; i < count; ++i)
            output.add(info(factory, pending[i], nativeWalk.route(i)));
        nativeWalk.markRejected(frame);
        publishedSize = count;
        published = output;
        if (Visibility.publish(output, generation)) Visibility.useOrder(nativeWalk);
    }
}
