package terrain.client;

import java.nio.ByteBuffer;
import java.util.Random;

/** Compare the packed traversal with a queue using ordinary six-direction tests. */
final class WalkTest {
    private static final int[] DX = {0, 0, 0, 0, -1, 1}, DY = {-1, 1, 0, 0, 0, 0}, DZ = {0, 0, -1, 1, 0, 0};

    private static int index(int w, int x, int y, int z) {
        if (y < 0 || y >= 16) return -1;
        return (Math.floorMod(z, w) * 16 + y) * w + Math.floorMod(x, w);
    }

    private static boolean visible(ByteBuffer camera, int x, int y, int z) {
        for (int p = 0; p < 6; ++p) {
            boolean inside = false;
            int k = (3 + p * 4) * 8;
            for (int i = 0; i < 8; ++i) {
                if ((x + (i & 1) * 16 - camera.getDouble(0)) * camera.getDouble(k)
                        + (y + ((i >> 1) & 1) * 16 - camera.getDouble(8)) * camera.getDouble(k + 8)
                        + (z + (i >> 2) * 16 - camera.getDouble(16)) * camera.getDouble(k + 16)
                        + camera.getDouble(k + 24) > 0) {
                    inside = true;
                    break;
                }
            }
            if (!inside) return false;
        }
        return true;
    }

    // Check all eight corners independently. The M5 parent uses strict
    // containment for the side planes and intersection for the other two.
    private static boolean visibleM5(ByteBuffer camera, int x, int y, int z, boolean parent) {
        int size = parent ? 32 : 16;
        for (int p = 0; p < 6; ++p) {
            int inside = 0;
            int k = (3 + p * 4) * 8;
            for (int i = 0; i < 8; ++i) {
                float a = (float) (x + (i & 1) * size - camera.getDouble(0));
                float b = (float) (y + ((i >> 1) & 1) * size - camera.getDouble(8));
                float c = (float) (z + (i >> 2) * size - camera.getDouble(16));
                if (a * (float) camera.getDouble(k) + b * (float) camera.getDouble(k + 8)
                        + c * (float) camera.getDouble(k + 16) + (float) camera.getDouble(k + 24) > 0) ++inside;
            }
            if (inside < (parent && p < 4 ? 8 : 1)) return false;
        }
        return true;
    }

    private static void check(Random random, int width, int trial, ByteBuffer nodes, ByteBuffer out, ByteBuffer camera) {
        int size = width * width * 16, distance = width / 2;
        int cx = random.nextInt(3500000) - 1750000, cz = random.nextInt(3500000) - 1750000;
        int ox = cx * 16 + random.nextInt(16), oz = cz * 16 + random.nextInt(16);
        int cy = random.nextInt(16);
        boolean smart = (trial & 1) != 0;
        for (int x = cx - distance; x <= cx + distance; ++x) {
            for (int z = cz - distance; z <= cz + distance; ++z) {
                for (int y = 0; y < 16; ++y) {
                    int k = index(width, x, y, z) * 40;
                    for (int f = 0; f < 6; ++f)
                        nodes.putInt(k + f * 4, index(width, x + DX[f], y + DY[f], z + DZ[f]));
                    long portals = ((trial & 2) != 0 ? random.nextLong() : -1L) & ((1L << 36) - 1);
                    nodes.putInt(k + 24, x * 16).putInt(k + 28, z * 16);
                    nodes.putLong(k + 32, portals | (long) Math.floorMod(x, width) << 36
                            | (long) Math.floorMod(z, width) << 43 | (long) y << 50 | (long) random.nextInt(32) << 54);
                }
            }
        }
        camera.clear();
        camera.putDouble(ox + random.nextDouble()).putDouble(cy * 16.0).putDouble(oz + random.nextDouble());
        for (int p = 0; p < 6; ++p) {
            for (int i = 0; i < 3; ++i)
                camera.putDouble(trial % 5 == 0 ? (p / 2 == i ? (p % 2 == 0 ? -1 : 1) : 0)
                        : ((double) random.nextFloat() - 0.5) * 2);
            camera.putDouble(trial % 4 == 0 ? 2048 : trial % 5 == 0 ? 0 : random.nextInt(width * 9));
        }
        verify(width, nodes, out, camera, cx, cy, cz, ox, oz, smart, 0);
        int fog = ((trial & 4) != 0) ? distance * distance * 256 : -1;
        int maxY = trial % 3 == 0 ? 255 : (trial % 16) * 16;
        verify(width, nodes, out, camera, cx, cy, cz, ox, oz, smart, 0, true, fog, maxY);
        if (trial > 1) return;
        long revision = (width*2L + trial) * 1000;
        for (int i = 0; i < 72; ++i) {
            // Small view changes, exact plane boundaries, a jump, a new
            // camera section, mutable portals and a different search mode.
            double angle = i < 32 ? (i-16)*.00028 : .74 + (i-32)*.00064;
            camera.clear();
            camera.putDouble(ox + i*.031).putDouble(cy*16 + (i%5)*.07).putDouble(oz + (i-16)*.015625);
            for (int p = 0; p < 6; ++p) {
                double a = angle + p*Math.PI*.5;
                if (p < 4) camera.putDouble(Math.sin(a)).putDouble(.03 * (p-1)).putDouble(Math.cos(a));
                else camera.putDouble(0).putDouble(p==4 ? -1 : 1).putDouble(0);
                camera.putDouble(p < 4 ? (width/2)*10.0 : 96);
            }
            if (i == 45) {
                int at = index(width,cx,cy,cz)*40 + 32;
                nodes.putLong(at, nodes.getLong(at) ^ (31L << 54));
                ++revision;
            }
            // A different output must receive the entire queue even for
            // the same graph revision, root and camera as a warm lookup.
            if (i == 24) {
                verify(width, nodes, out, camera, cx, cy, cz, ox, oz, smart, revision);
                ByteBuffer replacement = Geometry.direct(out.capacity());
                verify(width, nodes, replacement, camera, cx, cy, cz, ox, oz, smart, revision);
            }
            int off = i >= 60 ? 1 : 0;
            verify(width, nodes, out, camera, cx+off, cy, cz, ox, oz,
                    i >= 56 ? !smart : smart, revision);
        }
    }

    private static void verify(int width, ByteBuffer nodes, ByteBuffer out, ByteBuffer camera,
                               int cx, int cy, int cz, int ox, int oz, boolean smart, long revision) {
        verify(width, nodes, out, camera, cx, cy, cz, ox, oz, smart, revision, false, -1, 255);
    }

    private static void verify(int width, ByteBuffer nodes, ByteBuffer out, ByteBuffer camera,
                               int cx, int cy, int cz, int ox, int oz, boolean smart, long revision,
                               boolean m5, int fog, int maxY) {
        int size = width*width*16, distance = width/2;
        int[] order = new int[size], routes = new int[size];
        boolean[] seen = new boolean[size];
        int tail = 1, clipped = 0;
        order[0] = index(width, cx, cy, cz);
        seen[order[0]] = true;
        long counts = m5 ? NativeBridge.traverseM5(nodes, out, camera, width, ox, oz, order[0], smart, fog, maxY)
                : NativeBridge.traverse(nodes, out, camera, width, ox, oz, order[0], smart, revision);
        for (int head = 0; head < tail; ++head) {
            int slot = order[head], route = routes[head];
            if (slot != out.getInt(head * 8) || route != out.getInt(head * 8 + 4))
                throw new AssertionError("Incorrect native section or route");
            int entry = ((route >>> 6) & 7) - 1;
            for (int f = 0; f < 6; ++f) {
                if (smart && (route & (1 << (f ^ 1))) != 0) continue;
                if (smart && entry >= 0 && (nodes.getLong(slot * 40 + 32) & (1L << (6 * entry + f))) == 0) continue;
                int x = nodes.getInt(slot * 40 + 24) + 16 * DX[f], z = nodes.getInt(slot * 40 + 28) + 16 * DZ[f];
                int y = (slot / width) % 16 + DY[f];
                if (m5) {
                    if (Math.abs((x >> 4) - cx) > distance || Math.abs((z >> 4) - cz) > distance || y*16 > maxY)
                        continue;
                    if (fog >= 0 && (x-ox)*(x-ox) + (z-oz)*(z-oz) > fog) continue;
                } else if (Math.abs(x - ox) > distance * 16 || Math.abs(z - oz) > distance * 16) continue;
                int next = index(width, x >> 4, y, z >> 4);
                if (next < 0 || seen[next]) continue;
                seen[next] = true;
                if (m5 ? !visibleM5(camera, x, y*16, z, false)
                        && !visibleM5(camera, x & ~31, (y*16) & ~31, z & ~31, true)
                        : !visible(camera, x, y*16, z)) {
                    if (next != out.getInt(size * 8 + 4 * clipped++)) throw new AssertionError("Invalid frame stamp");
                    continue;
                }
                order[tail] = next;
                routes[tail++] = (m5 ? 0 : (route / 512 + 1) * 512) | ((f + 1) * 64) | (route & 63) | (1 << f);
            }
        }
        for (int layer = 0; !m5 && layer < 5; ++layer) {
            int n = 0;
            for (int i = 0; i < tail; ++i) {
                if ((nodes.getLong(order[i]*40+32) & 1L << (54+layer)) == 0) continue;
                if (out.getInt(12*size + 4*(5 + layer*size + n++)) != i)
                    throw new AssertionError("Material order differs from BFS");
            }
            if (out.getInt(12*size + 4*layer) != n) throw new AssertionError("Material count");
        }
        if ((int) counts != tail || (counts >>> 32) != clipped) throw new AssertionError("Incorrect native queue length");
    }

    static void run() {
        Random random = new Random(1989189);
        ByteBuffer camera = Geometry.direct(27 * 8);
        for (int w : new int[] {3, 5, 7, 17, 33, 65}) {
            int capacity = w * w * 16;
            ByteBuffer nodes = Geometry.direct(capacity * 40), out = Geometry.direct(capacity * 13 + 5*(capacity+1)*Integer.BYTES);
            for (int trial = 0; trial < (w <= 17 ? 64 : 16); ++trial)
                check(random, w, trial, nodes, out, camera);
            if (NativeBridge.walk(nodes, Geometry.direct(64), camera, w, 0, 0, 0, true) != 0
                    || NativeBridge.traverseM5(nodes, Geometry.direct(64), camera, w, 0, 0, 0, true, -1, 255) != 0
                    || NativeBridge.traverseM5(nodes, out, camera, w, 0, 0, capacity, true, -1, 255) != 0
                    || NativeBridge.walk(nodes, out, camera, w, 0, 0, capacity, true) != 0)
                throw new AssertionError("Invalid native traversal parameters accepted");
        }
        System.out.println("PASS 288 independent and 888 consecutive grid walks, material order, frame stamps, routes and clipping");
        System.out.println("PASS 288 M5 grid walks with fog, height bounds, child and parent frustum planes");
        M5BulkTest.run();
    }
}
