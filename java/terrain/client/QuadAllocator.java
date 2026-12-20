package terrain.client;

import java.util.BitSet;

/** A region page is divided into runs of 16 quads. Releasing a run coalesces holes. */
final class QuadAllocator {
    private static final int UNIT = 16;
    private final BitSet busy;
    private final int capacity;
    private int used;

    QuadAllocator(int quads) {
        if (quads <= 0 || quads % UNIT != 0) throw new IllegalArgumentException();
        capacity = quads / UNIT;
        busy = new BitSet(capacity);
    }

    int reserve(int quads) {
        if (quads <= 0 || quads > capacity * UNIT) return -1;
        int count = (quads + UNIT - 1) / UNIT;
        if (used + count > capacity) return -1;
        int begin = busy.nextClearBit(0);
        while (begin + count <= capacity) {
            int next = busy.nextSetBit(begin);
            if (next < 0 || next >= begin + count) {
                busy.set(begin, begin + count);
                used += count;
                return begin * UNIT;
            }
            begin = busy.nextClearBit(next);
        }
        return -1;
    }

    void release(int first, int quads) {
        int begin = first / UNIT;
        int count = (quads + UNIT - 1) / UNIT;
        if (first < 0 || first % UNIT != 0 || quads <= 0 || quads > capacity * UNIT
                || begin + count > capacity || busy.nextClearBit(begin) < begin + count)
            throw new IllegalStateException("Invalid terrain allocation");
        busy.clear(begin, begin + count);
        used -= count;
    }

    boolean empty() { return used == 0; }
}
