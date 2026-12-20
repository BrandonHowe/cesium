package terrain.vulkan;

/**
 * A client's active chunk set is the union of equal-sized squares around
 * players. The first player at a center inserts every pair. Subsequent
 * additions of those same coordinates to a HashSet are no-ops. Only the
 * render thread calls this, and each scan starts with player zero.
 */
final class ChunkCenters {
    private final long[] keys = new long[64];
    private int used, next, distance;

    boolean duplicate(int index, int x, int z, int radius) {
        if (index == 0 || index != next || radius != distance) {
            used = 0;
            distance = radius;
        }
        next = index + 1;
        if (radius < 0 || radius > 32) return false;
        long key = (long) x << 32 | (z & 0xffffffffL);
        for (int i = 0; i < used; ++i) if (keys[i] == key) return true;
        if (used < keys.length) keys[used++] = key;
        return false;
    }
}
