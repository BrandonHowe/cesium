package terrain.vulkan;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Random;
import net.minecraft.world.ChunkCoordIntPair;

final class CenterTest {
    static void run() {
        Random random = new Random(771008);
        ChunkCenters filter = new ChunkCenters();
        HashSet<ChunkCoordIntPair> ref = new HashSet<>(), actual = new HashSet<>();
        int hits = 0;
        for (int tick = 0; tick < 96; tick++) {
            ref.clear();
            actual.clear();
            int d = tick == 0 ? 16 : random.nextInt(6);
            int origin = tick % 3 == 0 ? 0 : random.nextInt();
            for (int player = 0; player < 96; ++player) {
                int x = origin + (tick % 4 == 1 ? player : random.nextInt(4));
                int z = random.nextInt(3) - 2;
                if ((tick & 1) == 0 && player == 65) d++;
                boolean skip = filter.duplicate(player, x, z, d);
                if (skip) hits++;
                for (int i = -d; i <= d; ++i) {
                    for (int j = -d; j <= d; ++j) {
                        // Share the key object. HashMap tree bins use identity
                        // as a tie-breaker even for two unfiltered scans.
                        ChunkCoordIntPair key = new ChunkCoordIntPair(x + i, z + j);
                        if (ref.add(key) != (!skip && actual.add(key)))
                            throw new AssertionError("Different first insertion at " + tick);
                    }
                }
            }
            if (!Arrays.equals(ref.toArray(), actual.toArray()))
                throw new AssertionError("Different active chunks or iteration order at " + tick);
        }
        if (hits < 3000 || filter.duplicate(0, -1, -1, 16) || filter.duplicate(2, -1, -1, 16)
                || filter.duplicate(3, -1, -1, 17) || filter.duplicate(4, -1, -1, 33)
                || filter.duplicate(5, -1, -1, 33))
            throw new AssertionError("Unsafe or ineffective center reuse");
        System.out.println("PASS active chunk contents and order, " + hits + " duplicate squares");
    }

    private CenterTest() {}
}
