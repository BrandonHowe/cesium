package terrain.client;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;

/**
 * Minecraft asks for a collection every time it replaces the client world.
 * A proxy transfer can replace the world several times within a few ticks.
 * The outgoing worlds can still be reachable when those requests run.
 *
 * By default only repeats are skipped and only if the old generation has
 * grown little since the previous request returned and the heap has room.
 * The optional G1 mode also leaves collection to the VM on entry into a
 * world with ample headroom. Recovery and shutdown never route through here.
 */
public final class WorldMemory {
    private static final long MIB = 1L << 20;
    /** A request this soon after the previous one returned belongs to the same burst. */
    static final long BURST_NANOS = 1_000_000_000L;
    /** Growth since the last world-change request returned. From here on even a repeat runs. */
    static final long REDUNDANT = 16 * MIB;
    private static final boolean KEEP = Boolean.getBoolean("nativeterrain.keepWorldGc");
    private static final MemoryPoolMXBean OLD = oldGeneration();
    private static final boolean G1_LOADS = Boolean.getBoolean("nativeterrain.g1WorldLoads")
            && OLD != null && "G1 Old Gen".equals(OLD.getName());
    private static long last, requested, collected, automatic;
    private static long oldAfterRequest = -1;
    private static boolean ran;

    private WorldMemory() {}

    private static MemoryPoolMXBean oldGeneration() {
        try {
            for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
                String name = pool.getName();
                if (pool.getType() == MemoryType.HEAP && pool.isValid()
                        && (name.contains("Old Gen") || name.contains("Tenured")))
                    return pool;
            }
        } catch (RuntimeException | LinkageError unavailable) {
            // Fall through to the time window.
        }
        return null;
    }

    /**
     * @param used heap in use in bytes
     * @param max the heap limit in bytes
     * @param grown old generation growth since the last request returned, or -1 when unknown
     * @param sinceLast nanoseconds since the last request returned, or -1 if none has run
     */
    static boolean redundant(long used, long max, long grown, long sinceLast) {
        // Within an eighth of the limit, collect exactly as the game asks.
        if (max > 0 && max != Long.MAX_VALUE && max - used < max / 8) return false;
        if (sinceLast < 0 || sinceLast >= BURST_NANOS) return false;
        return grown < REDUNDANT;
    }

    // Leave both a proportional reserve and space for a burst of chunk data.
    // If the limit is unavailable, use the normal world-change policy.
    static boolean ampleSpace(long used, long max) {
        return max > 0 && max != Long.MAX_VALUE && used >= 0
                && max - used >= Math.max(512 * MIB, max / 3);
    }

    private static long oldBytes() {
        if (OLD == null) return -1;
        try {
            MemoryUsage now = OLD.getUsage();
            return now == null ? -1 : now.getUsed();
        } catch (RuntimeException | LinkageError invalid) {
            return -1;
        }
    }

    /** Stands in for System.gc() in Minecraft.loadWorld and launchIntegratedServer. */
    public static void worldChanged() {
        worldChanged(null);
    }

    /** The opt-in loadWorld hook passes the incoming world. Never retain it. */
    public static void worldChanged(Object incoming) {
        if (KEEP) {
            System.gc();
            return;
        }
        Runtime runtime = Runtime.getRuntime();
        synchronized (WorldMemory.class) {
            requested++;
            long heap = runtime.totalMemory() - runtime.freeMemory();
            long max = runtime.maxMemory();
            if (incoming != null && G1_LOADS && ampleSpace(heap, max)) {
                automatic++;
                return;
            }
            long used = oldBytes();
            long grown = used < 0 || oldAfterRequest < 0 ? -1 : Math.max(0, used - oldAfterRequest);
            if (redundant(heap, max, grown,
                    ran ? System.nanoTime() - last : -1)) return;
            collected++;
        }
        System.gc();
        // Java 8 G1 can leave getCollectionUsage() at zero after a concurrent
        // cycle. Compare live readings on either side of the quiet spell so
        // previously retained data does not look like new promotions.
        synchronized (WorldMemory.class) {
            oldAfterRequest = oldBytes();
            last = System.nanoTime();
            ran = true;
        }
    }

    /** Requests seen, requests issued and loads left to G1. All zero with the original behavior kept. */
    public static synchronized long[] counts() {
        return new long[]{requested, collected, automatic};
    }
}
