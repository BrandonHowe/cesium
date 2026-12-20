package terrain.client;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.ChunkRenderContainer;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ClassInheritanceMultiMap;
import net.minecraft.util.EnumWorldBlockLayer;

/**
 * Subsets of Minecraft's own visibility list, in its original order. The game
 * replaces the entire list when visibility changes. Mesh completion is separate
 * and can happen on a worker thread, so only publish an invalidation there.
 */
public final class Visibility {
    private static final AtomicInteger generation = new AtomicInteger();
    private static final EnumWorldBlockLayer[] layers = EnumWorldBlockLayer.values();
    private static final List<List<Object>> nonempty = new ArrayList<>();
    private static final List<Object> tiles = new ArrayList<>();
    private static final List<Object> entities = new ArrayList<>();
    private static final List<ClassInheritanceMultiMap<?>> occupants = new ArrayList<>();
    private static List<?> snapshot, currentLayer, currentSource, entitySource;
    private static WorldClient entityWorld;
    private static NativeWalk order;
    private static int stamp, size;
    private static volatile boolean chunksDirty = true;
    static boolean enabled = !Boolean.getBoolean("nativeterrain.noVisibility");
    static int fullCount, entityCount, tileCount;

    static {
        for (EnumWorldBlockLayer ignored : layers) nonempty.add(new ArrayList<>());
    }

    private Visibility() {}

    public static void changed(RenderChunk chunk) {
        SectionSearch.changed(chunk);
        generation.incrementAndGet();
    }

    static int version() { return generation.get(); }

    static int mask(CompiledChunk mesh) {
        int mask = mesh.func_178485_b().isEmpty() ? 0 : 16;
        for (int j = 0; j < layers.length; j++)
            if (!mesh.func_178491_b(layers[j])) mask |= 1 << j;
        return mask;
    }

    static void chunksChanged() { chunksDirty = true; }

    static void rebuilding(List<?> source) {
        if (source == currentSource) currentLayer = currentSource = null;
        if (source == entitySource) entitySource = null;
        if (source == snapshot) {
            snapshot = null;
            order = null;
        }
    }

    static void clear() {
        snapshot = currentLayer = currentSource = entitySource = null;
        order = null;
        entityWorld = null;
        occupants.clear();
        entities.clear();
        tiles.clear();
        for (List<Object> list : nonempty) list.clear();
        fullCount = entityCount = tileCount = 0;
        chunksDirty = true;
    }

    private static boolean usable(List<?> source) {
        return enabled && NativeTerrain.active() && !source.isEmpty()
                && source.get(0) instanceof SectionInfo;
    }

    // The section walk already reads each CompiledChunk. Build its material
    // lists in breadth-first order and publish only if no mesh changed while
    // we read them. Workers can invalidate the snapshot, never mutate it.
    static int begin() {
        snapshot = null;
        order = null;
        tiles.clear();
        for (int i = 0; i < layers.length; i++) nonempty.get(i).clear();
        return generation.get();
    }

    static void append(Object info, int bits) {
        if ((bits & 16) != 0) tiles.add(info);
        for (bits &= 15; bits != 0; bits &= bits - 1)
            nonempty.get(Integer.numberOfTrailingZeros(bits)).add(info);
    }

    static boolean publish(List<?> source, int now) {
        if (now != generation.get()) return false;
        stamp = now;
        snapshot = source;
        fullCount = size = source.size();
        tileCount = tiles.size();
        return true;
    }

    static void useOrder(NativeWalk walk) {
        walk.publish(snapshot, nonempty, tiles);
        order = walk;
        tileCount = walk.subset(4).size();
    }

    private static List<?> material(int index) {
        return order != null && !NativeWalk.VERIFY ? order.subset(index) : nonempty.get(index);
    }

    static boolean current(NativeWalk walk) {
        return walk != null && order == walk && stamp == generation.get();
    }

    private static final boolean REFRESH = !Boolean.getBoolean("nativeterrain.noRefresh");
    private static boolean verifiedRefresh;

    private static boolean update(List<?> source) {
        boolean same = snapshot == source && source.size() == size;
        if (same && stamp == generation.get()) return true;
        NativeWalk prior = same && REFRESH ? order : null;
        int now = begin();
        boolean refreshed = prior != null && prior.refresh();
        if (!refreshed && source.get(0) instanceof M5Queue.Info) {
            prior = M5Queue.order(source);
            refreshed = prior != null && prior.adopt(source);
        }
        if (!refreshed || NativeWalk.VERIFY) {
            for (int i = 0; i < source.size(); i++) {
                Object info = source.get(i);
                if (!(info instanceof SectionEntry)) return false;
                append(info, mask(((SectionEntry) info).nt$section().func_178571_g()));
            }
        }
        if (!publish(source, now)) return false;
        if (refreshed) {
            useOrder(prior);
            if (NativeWalk.VERIFY && !verifiedRefresh) {
                verifiedRefresh = true;
                System.out.println("[Native Terrain] material list refresh verified");
            }
        }
        return true;
    }

    // The size lookup at the start of the filter loop chooses the list. Keep
    // that exact list for get(i) even if another chunk finishes in the meantime.
    public static List<?> select(List<?> source, EnumWorldBlockLayer layer) {
        currentSource = source;
        boolean supported = usable(source) || (enabled && NativeTerrain.active() && !source.isEmpty()
                && source.get(0) instanceof M5Queue.Info && M5Queue.order(source) != null);
        currentLayer = supported && update(source) ? material(layer.ordinal()) : source;
        return currentLayer;
    }

    // Forward layers have just been filtered. Hand off that same immutable
    // view until draw, or leave the vanilla loop and count untouched.
    public static int enqueue(int count, ChunkRenderContainer container, EnumWorldBlockLayer layer) {
        if (count == 0 || !(container instanceof TerrainList) || layer == EnumWorldBlockLayer.TRANSLUCENT
                || currentSource != snapshot || currentLayer != material(layer.ordinal())
                || currentLayer.size() != count || stamp != generation.get()) return 0;
        return ((TerrainList) container).accept(currentLayer, order) ? count : 0;
    }

    public static List<?> selected(List<?> source) {
        return currentSource == source ? currentLayer : source;
    }

    public static List<?> tiles(List<?> source) {
        if (!usable(source) || !update(source)) return source;
        return order != null && !NativeWalk.VERIFY ? order.subset(4) : tiles;
    }

    public static List<?> entities(List<?> source, WorldClient world) {
        if (!usable(source) || world == null) return source;
        // Store references to the live section collections, never a snapshot of
        // the entities. Entities may cross section boundaries between passes.
        if (chunksDirty || entityWorld != world) {
            chunksDirty = false;
            SectionSearch.invalidateOccupants();
            entitySource = null;
            entityWorld = world;
        }
        entities.clear();
        SectionSearch search = SectionSearch.lookup(source);
        if (search != null) {
            if (!search.entities(source, world, entities)) return source;
            entityCount = entities.size();
            return entities;
        }
        if (entitySource != source || occupants.size() != source.size()) {
            occupants.clear();
            entitySource = null;
            for (int i = 0; i < source.size(); i++) {
                ClassInheritanceMultiMap<?> map = collection(world, source.get(i));
                if (map == null) return source;
                occupants.add(map);
            }
            entitySource = source;
        }
        for (int i = 0; i < occupants.size(); i++)
            if (!occupants.get(i).isEmpty()) entities.add(source.get(i));
        entityCount = entities.size();
        return entities;
    }

    static ClassInheritanceMultiMap<?> collection(WorldClient world, Object info) {
        if (!(info instanceof SectionInfo)) return null;
        RenderChunk section = ((SectionInfo) info).nt$section();
        BlockPos pos = section.func_178568_j();
        ClassInheritanceMultiMap<?>[] map = world.func_175726_f(pos).func_177429_s();
        int index = pos.func_177956_o() >> 4;
        return index < 0 || index >= map.length ? null : map[index];
    }
}
