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
        testBoundedM5();
        M5BulkTest.run();
    }

    private static void buildGrid(Random random, int width, int cx, int cz,
                                  int islandMinCx, int islandMaxCx, int islandMinCz, int islandMaxCz,
                                  ByteBuffer nodes) {
        int distance = width / 2;
        for (int x = cx - distance; x <= cx + distance; ++x) {
            for (int z = cz - distance; z <= cz + distance; ++z) {
                boolean inside = x >= islandMinCx && x <= islandMaxCx && z >= islandMinCz && z <= islandMaxCz;
                for (int y = 0; y < 16; ++y) {
                    int k = index(width, x, y, z) * 40;
                    for (int f = 0; f < 6; ++f)
                        nodes.putInt(k + f * 4, index(width, x + DX[f], y + DY[f], z + DZ[f]));
                    // Loaded island has varied portals (including walls/caves); unloaded exterior is open air.
                    long portals = (inside && random.nextInt(3) == 0 ? random.nextLong() : -1L) & ((1L << 36) - 1);
                    nodes.putInt(k + 24, x * 16).putInt(k + 28, z * 16);
                    nodes.putLong(k + 32, portals | (long) Math.floorMod(x, width) << 36
                            | (long) Math.floorMod(z, width) << 43 | (long) y << 50
                            | (long) (inside ? (1 + random.nextInt(31)) : 0) << 54);
                }
            }
        }
    }

    private static void fillWideFrustum(ByteBuffer camera, double ex, double ey, double ez,
                                        double yaw, double pitch, double farDist) {
        camera.clear();
        camera.putDouble(ex).putDouble(ey).putDouble(ez);
        double cy = Math.cos(yaw), sy = Math.sin(yaw);
        double cp = Math.cos(pitch), sp = Math.sin(pitch);
        // Forward vector
        double fx = -sy * cp, fy = sp, fz = cy * cp;
        // Right vector
        double rx = cy, ry = 0, rz = sy;
        // Up vector
        double ux = sy * sp, uy = cp, uz = -cy * sp;
        // ~90 deg FOV frustum: 4 side planes + near/far
        double s = 0.70710678;
        // Right, Left, Bottom, Top, Far, Near
        double[][] planes = {
            { fx * s - rx * s, fy * s - ry * s, fz * s - rz * s, 0.0 },
            { fx * s + rx * s, fy * s + ry * s, fz * s + rz * s, 0.0 },
            { fx * s + ux * s, fy * s + uy * s, fz * s + uz * s, 0.0 },
            { fx * s - ux * s, fy * s - uy * s, fz * s - uz * s, 0.0 },
            { -fx, -fy, -fz, farDist },
            { fx, fy, fz, 1.0 }
        };
        for (int p = 0; p < 6; ++p) {
            camera.putDouble(planes[p][0]).putDouble(planes[p][1]).putDouble(planes[p][2]).putDouble(planes[p][3]);
        }
    }

    private static void verifyBoundedMatchesIsland(
            ByteBuffer nodes, ByteBuffer outUnbounded, ByteBuffer outBounded, ByteBuffer camera,
            int width, int ox, int oz, int root, int distanceSq, int maxY,
            int islandMinX, int islandMaxX, int islandMinZ, int islandMaxZ,
            int passMinX, int passMaxX, int passMinZ, int passMaxZ) {
        long unb = NativeBridge.traverseM5(nodes, outUnbounded, camera, width, ox, oz, root, true, distanceSq, maxY);
        long bnd = NativeBridge.traverseM5(nodes, outBounded, camera, width, ox, oz, root, true, distanceSq, maxY,
                passMinX, passMaxX, passMinZ, passMaxZ);
        int unbCount = (int) unb, bndCount = (int) bnd;
        if (unbCount <= 0 || bndCount <= 0 || bndCount > unbCount) {
            throw new AssertionError("Invalid bounded counts: bounded=" + bndCount + " unbounded=" + unbCount);
        }
        int rootX = nodes.getInt(root * 40 + 24), rootZ = nodes.getInt(root * 40 + 28);
        int effMinX = Math.min(passMinX, rootX), effMaxX = Math.max(passMaxX, rootX);
        int effMinZ = Math.min(passMinZ, rootZ), effMaxZ = Math.max(passMaxZ, rootZ);
        // Every node emitted by bounded walk must lie inside effective envelope.
        for (int i = 0; i < bndCount; ++i) {
            int slot = outBounded.getInt(i * 8);
            int wx = nodes.getInt(slot * 40 + 24), wz = nodes.getInt(slot * 40 + 28);
            if (wx < effMinX || wx > effMaxX || wz < effMinZ || wz > effMaxZ) {
                throw new AssertionError("Bounded walk escaped envelope at (" + wx + "," + wz + ")");
            }
        }
        // Filter unbounded output to nodes inside effective envelope: must match bounded output 1-for-1 (slot + route + order)!
        int bi = 0;
        int islandMatched = 0;
        for (int ui = 0; ui < unbCount; ++ui) {
            int slot = outUnbounded.getInt(ui * 8);
            int route = outUnbounded.getInt(ui * 8 + 4);
            int wx = nodes.getInt(slot * 40 + 24), wz = nodes.getInt(slot * 40 + 28);
            if (wx >= effMinX && wx <= effMaxX && wz >= effMinZ && wz <= effMaxZ) {
                if (bi >= bndCount) {
                    throw new AssertionError("Bounded walk missed in-envelope node at unbounded index " + ui);
                }
                int bSlot = outBounded.getInt(bi * 8);
                int bRoute = outBounded.getInt(bi * 8 + 4);
                if (bSlot != slot || bRoute != route) {
                    throw new AssertionError("Bounded walk diverged at " + bi + ": expected "
                            + slot + "/" + route + " got " + bSlot + "/" + bRoute);
                }
                if (wx >= islandMinX && wx <= islandMaxX && wz >= islandMinZ && wz <= islandMaxZ) {
                    ++islandMatched;
                }
                ++bi;
            }
        }
        if (bi != bndCount) {
            throw new AssertionError("Bounded walk had extra nodes: matched=" + bi + " bndCount=" + bndCount);
        }
        if (islandMatched == 0 && rootX >= islandMinX && rootX <= islandMaxX
                && rootZ >= islandMinZ && rootZ <= islandMaxZ) {
            throw new AssertionError("Expected non-zero island sections");
        }
    }

    private static void testBoundedM5() {
        Random random = new Random(8080801);
        int width = 61; // 30-chunk render distance (61 x 61 x 16 = 59,536 sections)
        int capacity = width * width * 16;
        ByteBuffer nodes = Geometry.direct(capacity * 40);
        int outBytes = capacity * 13 + 5 * (capacity + 1) * Integer.BYTES;
        ByteBuffer outUnb = Geometry.direct(outBytes);
        ByteBuffer outBnd = Geometry.direct(outBytes);
        ByteBuffer camera = Geometry.direct(27 * 8);

        // 1. 30-chunk grid with a 12x12 loaded island (144 columns out of 3,721), negative & positive world coords.
        int centerCx = -100, centerCz = 250;
        int islandMinCx = centerCx - 6, islandMaxCx = centerCx + 5;
        int islandMinCz = centerCz - 6, islandMaxCz = centerCz + 5;
        int minBlockX = islandMinCx << 4, maxBlockX = islandMaxCx << 4;
        int minBlockZ = islandMinCz << 4, maxBlockZ = islandMaxCz << 4;
        buildGrid(random, width, centerCx, centerCz, islandMinCx, islandMaxCx, islandMinCz, islandMaxCz, nodes);

        long totalUnb = 0, totalBnd = 0;
        double[] yaws = { 0.0, 0.78, 1.57, 2.35, 3.14, 4.2, 5.5 };
        for (int i = 0; i < yaws.length; ++i) {
            int ox = centerCx * 16 + 8, oz = centerCz * 16 + 8;
            int root = index(width, centerCx, 4, centerCz);
            fillWideFrustum(camera, ox, 68.0, oz, yaws[i], -0.1, 512.0);
            int fog = (i & 1) == 0 ? 30 * 30 * 256 : -1;
            verifyBoundedMatchesIsland(nodes, outUnb, outBnd, camera, width, ox, oz, root, fog, 255,
                    minBlockX, maxBlockX, minBlockZ, maxBlockZ, minBlockX, maxBlockX, minBlockZ, maxBlockZ);
            long u = NativeBridge.traverseM5(nodes, outUnb, camera, width, ox, oz, root, true, fog, 255);
            long b = NativeBridge.traverseM5(nodes, outBnd, camera, width, ox, oz, root, true, fog, 255,
                    minBlockX, maxBlockX, minBlockZ, maxBlockZ);
            totalUnb += (int) u;
            totalBnd += (int) b;
        }
        double ratio = (double) totalUnb / Math.max(1L, totalBnd);
        if (ratio < 5.0) {
            throw new AssertionError("Expected >5x visited section reduction at 30-chunk 12x12 island, got "
                    + ratio + "x (unbounded=" + totalUnb + ", bounded=" + totalBnd + ")");
        }

        // 2. Root outside loaded island (flying outside island looking back in):
        // verify BOTH pre-unioned bounds and raw island bounds (C++ auto-union of root).
        int[][] outsideRoots = {
            { centerCx + 14, 6, centerCz },
            { centerCx - 15, 5, centerCz + 12 },
            { centerCx, 8, centerCz - 16 }
        };
        for (int[] rc : outsideRoots) {
            int rcx = rc[0], rcy = rc[1], rcz = rc[2];
            int ox = rcx * 16 + 8, oz = rcz * 16 + 8;
            int root = index(width, rcx, rcy, rcz);
            double dx = (centerCx - rcx) * 16.0, dz = (centerCz - rcz) * 16.0;
            double yaw = Math.atan2(-dx, dz);
            fillWideFrustum(camera, ox, rcy * 16 + 8.0, oz, yaw, -0.1, 600.0);
            // Pre-unioned
            int uMinX = Math.min(minBlockX, rcx << 4), uMaxX = Math.max(maxBlockX, rcx << 4);
            int uMinZ = Math.min(minBlockZ, rcz << 4), uMaxZ = Math.max(maxBlockZ, rcz << 4);
            verifyBoundedMatchesIsland(nodes, outUnb, outBnd, camera, width, ox, oz, root, -1, 255,
                    minBlockX, maxBlockX, minBlockZ, maxBlockZ, uMinX, uMaxX, uMinZ, uMaxZ);
            // Raw island bounds (C++ must union root safely)
            verifyBoundedMatchesIsland(nodes, outUnb, outBnd, camera, width, ox, oz, root, -1, 255,
                    minBlockX, maxBlockX, minBlockZ, maxBlockZ, minBlockX, maxBlockX, minBlockZ, maxBlockZ);
        }

        // 3. smart == false must ignore bounds completely and match unbounded bit-for-bit!
        {
            int ox = centerCx * 16 + 8, oz = centerCz * 16 + 8;
            int root = index(width, centerCx, 4, centerCz);
            fillWideFrustum(camera, ox, 68.0, oz, 0.5, 0.0, 512.0);
            long u = NativeBridge.traverseM5(nodes, outUnb, camera, width, ox, oz, root, false, -1, 255);
            long b = NativeBridge.traverseM5(nodes, outBnd, camera, width, ox, oz, root, false, -1, 255,
                    minBlockX, maxBlockX, minBlockZ, maxBlockZ);
            if (u != b) {
                throw new AssertionError("smart=false must ignore bounds: unbounded=" + u + " bounded=" + b);
            }
            int cnt = (int) u;
            for (int i = 0; i < cnt; ++i) {
                if (outUnb.getInt(i * 8) != outBnd.getInt(i * 8)
                        || outUnb.getInt(i * 8 + 4) != outBnd.getInt(i * 8 + 4)) {
                    throw new AssertionError("smart=false diverged at " + i);
                }
            }
        }

        // 4. Generation-stamped M5Seen wraparound stress test (> 65,536 calls across tiny width,
        // then verify full 61-wide grid produces exact results with zero stale seen stamps).
        {
            int smallW = 3, smallCap = smallW * smallW * 16;
            ByteBuffer sNodes = Geometry.direct(smallCap * 40);
            ByteBuffer sOut = Geometry.direct(smallCap * 13 + 5 * (smallCap + 1) * Integer.BYTES);
            buildGrid(random, smallW, 0, 0, 0, 0, 0, 0, sNodes);
            fillWideFrustum(camera, 8.0, 68.0, 8.0, 0.0, 0.0, 128.0);
            int sRoot = index(smallW, 0, 4, 0);
            long expectedSmall = NativeBridge.traverseM5(sNodes, sOut, camera, smallW, 8, 8, sRoot, true, -1, 255,
                    0, 0, 0, 0);
            for (int i = 0; i < 65540; ++i) {
                long r = NativeBridge.traverseM5(sNodes, sOut, camera, smallW, 8, 8, sRoot, true, -1, 255,
                        0, 0, 0, 0);
                if (r != expectedSmall) {
                    throw new AssertionError("M5Seen generation wraparound diverged at call " + i);
                }
            }
            // Now re-verify full 61-wide grid after wraparound
            int ox = centerCx * 16 + 8, oz = centerCz * 16 + 8;
            int root = index(width, centerCx, 4, centerCz);
            fillWideFrustum(camera, ox, 68.0, oz, 1.1, -0.1, 512.0);
            verifyBoundedMatchesIsland(nodes, outUnb, outBnd, camera, width, ox, oz, root, -1, 255,
                    minBlockX, maxBlockX, minBlockZ, maxBlockZ, minBlockX, maxBlockX, minBlockZ, maxBlockZ);
        }

        System.out.printf("PASS Wave 8A bounded traverseM5 (30-chunk 12x12 island: unbounded=%d bounded=%d %.1fx reduction, outside-root, smart=false, 65540-call seen wrap)%n",
                totalUnb, totalBnd, ratio);
    }
}
