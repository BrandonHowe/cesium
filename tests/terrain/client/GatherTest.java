package terrain.client;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/** Compare native section grouping with independent Java selection and ordering. */
final class GatherTest {
    private static final int N = 80, PLANES = Geometry.PLANE_LAYOUT-7;
    private final ByteBuffer nodes = Geometry.direct(N*40), order = Geometry.direct(13*N+5*(N+1)*4);
    private final IntBuffer rows = Geometry.direct(N*3*64).asIntBuffer();
    private final ShortBuffer cuts = Geometry.direct(N*PLANES*2).asShortBuffer();
    private final IntBuffer out = Geometry.direct(16*1024).asIntBuffer();
    private final int[][] table = new int[N][Geometry.PLANE_LAYOUT];
    private final Random random = new Random(439);

    private GatherTest() {
        int[] permutation = new int[N];
        for (int i = 0; i < N; ++i) {
            int j = random.nextInt(i+1);
            permutation[i] = permutation[j];
            permutation[j] = i;
        }
        for (int s = 0; s < N; ++s) {
            int x = 29999808 + (s%5)*16, z = -29999808 + (s%7)*16;
            int y = s%8;
            nodes.putInt(40*s+24, x).putInt(40*s+28, z).putLong(40*s+32,
                    (long) y << 50 | (long) (1+random.nextInt(7)) << 54);
            order.putInt(8*s, permutation[s]);
            // Put three faces on every plane. Mix original grouping masks.
            int mask = random.nextInt(64), count = 2 + 6*17*3, visible = count;
            int k = 0, end = 2;
            table[s][k++] = 2 << 6;
            for (int group = 0; group < 2; ++group) {
                for (int f = 0; f < 6; ++f) {
                    if ((mask >> f & 1) != group) continue;
                    for (int i = 16; i >= 0; --i) {
                        table[s][7+17*f+i] = end;
                        cuts.put(s*PLANES+17*f+i, (short) end);
                        end += 3;
                    }
                    table[s][k++] = end << 6 | 1 << f;
                    if (group != 0) visible -= 51;
                }
            }
            for (int layer = 0; layer < 3; ++layer) {
                int page = s%9;
                rows.position((layer*N+s)*16);
                // All page IDs collide in the native lookup.
                rows.put(1+page*1024).put(29999872+page*256).put(128).put(-29999872)
                        .put(s*384).put(count).put(visible << 6 | mask)
                        .put(table[s], 0, 7).put(1+s*PLANES).put(1);
            }
        }
        for (int layer = 0; layer < 3; ++layer) {
            int count = 0;
            for (int i = 0; i < N; ++i) {
                int slot = order.getInt(i*8);
                if ((nodes.getLong(slot*40+32) & 1L << (54+layer)) != 0)
                    order.putInt(12*N+4*(5+layer*N+count++), i);
            }
            order.putInt(12*N+layer*4, count);
        }
    }

    private void verify(int layer, double x, double y, double z, double guard) {
        Map<Integer, ArrayList<Integer>> pages = new LinkedHashMap<>();
        int[] ranges = new int[14];
        int expected = 0, total = 0, drawn = 0;
        for (int i = 0; i < N; ++i) {
            int s = order.getInt(i*8);
            long metadata = nodes.getLong(s*40+32);
            if ((metadata & 1L << (54+layer)) == 0) continue;
            int base = (layer*N+s)*16;
            double dx = x-nodes.getInt(s*40+24), dy = y-16*((metadata >> 50) & 15), dz = z-nodes.getInt(s*40+28);
            int len = guard < 1
                    ? Geometry.selectPlanes(table[s], rows.get(base+4), dx, dy, dz, guard, ranges, 0)
                    : Geometry.select(table[s], rows.get(base+4), Geometry.hiddenMask(dx, dy, dz), ranges, 0);
            ++expected;
            total += rows.get(base+5);
            for (int j = 0; j < len; ++j) {
                pages.computeIfAbsent(rows.get(base), key -> new ArrayList<>()).add(ranges[j]);
                if (j%2 == 1) drawn += ranges[j];
            }
        }
        int words = NativeBridge.gather(nodes, order, N, rows, cuts, out, layer, expected, x,y,z,guard, x+.5,y-1,z);
        int p = 0;
        for (Map.Entry<Integer, ArrayList<Integer>> group : pages.entrySet()) {
            int id = group.getKey(), page = id >> 10;
            if (out.get(p++) != id || out.get(p++) != group.getValue().size()/2
                    || out.get(p++) != Float.floatToRawIntBits((float) (29999872+page*256 - (x+.5)))
                    || out.get(p++) != Float.floatToRawIntBits((float) (128 - (y-1)))
                    || out.get(p++) != Float.floatToRawIntBits((float) (-29999872 - z)))
                throw new AssertionError("Page or camera changed");
            for (int word : group.getValue()) if (out.get(p++) != word) throw new AssertionError("Draw changed");
        }
        int cap = out.capacity();
        if (words != p || out.get(cap-3) != total || out.get(cap-2) != total-drawn || out.get(cap-1) != pages.size())
            throw new AssertionError("Draw counters");
    }

    private void limits() {
        int layer = Long.numberOfTrailingZeros(nodes.getLong(32) >>> 54);
        int index = layer*N*16, expected = 0;
        for (int s = 0; s < N; ++s)
            if ((nodes.getLong(s*40+32) & 1L << (54+layer)) != 0) ++expected;
        int id = rows.get(index);
        rows.put(index, 0);
        if (NativeBridge.gather(nodes, order, N, rows, cuts, out, layer, expected, 0,0,0,8, 0,0,0) != 0)
            throw new AssertionError("Released mesh");
        rows.put(index, id);
        if (NativeBridge.gather(nodes, order, N, rows, cuts, out, layer, expected-1, 0,0,0,8, 0,0,0) != 0
                || NativeBridge.gather(nodes, order, N+1, rows, cuts, out, layer, expected, 0,0,0,8, 0,0,0) != 0
                || NativeBridge.gather(nodes, order, N, rows, cuts, Geometry.direct(20).asIntBuffer(),
                        layer, expected, 0,0,0,8, 0,0,0) != 0)
            throw new AssertionError("Invalid draw list accepted");
    }

    static void run() {
        GatherTest fixture = new GatherTest();
        fixture.limits();
        for (int i = 0; i < 128; ++i) {
            double x = 29999800 + fixture.random.nextDouble()*100;
            double y = fixture.random.nextDouble()*128;
            double z = -29999820 + fixture.random.nextDouble()*145;
            for (int layer = 0; layer < 3; ++layer)
                fixture.verify(layer, x, y, z, i%3 == 0 ? 8 : .125);
        }
        System.out.println("PASS 384 native draw lists, page collisions, camera offsets and fallback");
    }
}
