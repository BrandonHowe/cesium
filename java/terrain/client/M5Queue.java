package terrain.client;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import net.minecraft.client.renderer.ViewFrustum;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;

/**
 * In M5 the game builds three different render lists while draining a
 * single queue. Reuse the installation's own render info objects and list
 * tests, substituting only the order in which neighbors enter the queue.
 */
public final class M5Queue extends ArrayDeque<Object> {
    private static final long serialVersionUID = 1L;
    private static final EnumFacing[] FACES = EnumFacing.values();
    private static final boolean VERIFY_ALL = Boolean.getBoolean("nativeterrain.verifyWalk");
    private static M5Queue audit;
    static int applied;
    private static List<?> terrain;
    private static NativeWalk traversal;
    private final RenderChunk[] grid;
    private final int width;
    private final NativeWalk plan;
    private int frame, checked, version;
    private int index, end;
    private Info first;

    public interface Info extends SectionEntry {
        EnumFacing nt$face();
        int nt$bits();
        void nt$initialize(EnumFacing face, int path);
    }

    public interface Node {
        Object nt$info();
    }

    M5Queue(RenderChunk[] grid, int width, NativeWalk plan) {
        this.grid = grid;
        this.width = width;
        this.plan = plan;
    }

    public static void reset() {
        audit = null;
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
        M5Queue queue = audit;
        audit = null;
        if (queue == null || queue.version != Visibility.version()) return;
        if (queue.checked != queue.plan.size())
            throw new AssertionError("M5 walk length " + queue.checked + " vs " + queue.plan.size());
        queue.plan.checkStamps(queue.frame, queue.checked);
    }
}
