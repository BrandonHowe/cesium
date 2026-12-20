package terrain.client;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.nio.FloatBuffer;

/** Forge 1.8.9 BLOCK vertices: position, RGBA, texture UV, lightmap UV. */
final class Geometry {
    static final int STRIDE = 28;
    static final int QUAD_BYTES = 4 * STRIDE;
    static final int MAX_QUADS = 1 << 14; // four vertices per unsigned-short index range
    static final int MAX_BATCH = 1024;
    static final int PLANES = 17, PLANE_LAYOUT = 7 + 6 * PLANES;
    static final int PAGE_QUADS = 65536;
    static final int INDEX_BYTES = 6 * Short.BYTES;
    static final float SCALE = 1.000001f;
    static final float BIAS = 8f * SCALE - 8f; // T(-8) * S * T(+8) in RenderChunk

    private Geometry() {}

    static ByteBuffer direct(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }

    static boolean supported(ByteBuffer input) {
        return input.isDirect() && input.order() == ByteOrder.nativeOrder()
            && input.position() == 0 && input.limit() > 0
            && input.limit() % QUAD_BYTES == 0 && input.limit() <= QUAD_BYTES * MAX_QUADS;
    }

    // Preserve source state and all non-position bytes, including arbitrary packed color bits.
    static long rebase(ByteBuffer input, ByteBuffer output, int x, int y, int z, boolean useNative, int mask) {
        return rebase(input, output, x, y, z, useNative, mask, null);
    }

    static long rebase(ByteBuffer input, ByteBuffer output, int x, int y, int z, boolean useNative,
                       int mask, int[] directions) {
        if (!supported(input) || input == output || !output.isDirect() || output.isReadOnly()
                || output.order() != ByteOrder.nativeOrder() || output.capacity() < input.limit())
            throw new IllegalArgumentException("Expected distinct, native-order direct quad buffers");
        int bytes = input.limit();
        output.clear();
        output.limit(bytes);
        if (useNative) return NativeBridge.partition(input, output, bytes, x, y, z, mask, directions);
        output.put(input.duplicate()).flip();
        for (int i = 0; i < bytes; i += STRIDE) {
            output.putFloat(i,     (input.getFloat(i)     * SCALE + BIAS) + x);
            output.putFloat(i + 4, (input.getFloat(i + 4) * SCALE + BIAS) + y);
            output.putFloat(i + 8, (input.getFloat(i + 8) * SCALE + BIAS) + z);
        }
        return bytes / QUAD_BYTES;
    }

    // Bits are +X, -X, +Y, -Y, +Z, -Z. Keep an eight-block guard on either side
    // to allow for the eye offset, view bobbing and nearby camera movement.
    static int hiddenMask(double x, double y, double z) {
        return hiddenMask(x, y, z, 8);
    }

    static int hiddenMask(double x, double y, double z, double guard) {
        return (x < -guard ? 1 : x > 16 + guard ? 2 : 0)
             | (y < -guard ? 4 : y > 16 + guard ? 8 : 0)
             | (z < -guard ? 16 : z > 16 + guard ? 32 : 0);
    }

    // The render list uses the interpolated entity origin. Eye height, bobbing
    // and third-person offsets are already baked into the GL view matrix.
    // Recover its perspective center in those same coordinates. Reject
    // reflected, non-affine and poorly conditioned cameras.
    static boolean eye(FloatBuffer m, FloatBuffer p, double[] out) {
        if (!(p.get(0) > 0 && p.get(5) > 0) || p.get(1) != 0 || p.get(3) != 0
                || p.get(4) != 0 || p.get(7) != 0 || p.get(11) != -1
                || p.get(12) != 0 || p.get(13) != 0 || p.get(15) != 0
                || m.get(3) != 0 || m.get(7) != 0 || m.get(11) != 0 || m.get(15) != 1)
            return false;
        double a = m.get(0), b = m.get(4), c = m.get(8);
        double d = m.get(1), e = m.get(5), f = m.get(9);
        double g = m.get(2), h = m.get(6), i = m.get(10);
        double x = -m.get(12), y = -m.get(13), z = -m.get(14);
        double det = a*(e*i - f*h) + b*(f*g - d*i) + c*(d*h - e*g);
        if (!(det > 0.25 && det < 4 && a*a+b*b+c*c+d*d+e*e+f*f+g*g+h*h+i*i < 8)) return false;
        out[0] = (x*(e*i-f*h) + y*(c*h-b*i) + z*(b*f-c*e)) / det;
        out[1] = (x*(f*g-d*i) + y*(a*i-c*g) + z*(c*d-a*f)) / det;
        out[2] = (x*(d*h-e*g) + y*(b*g-a*h) + z*(a*e-b*d)) / det;
        return Math.abs(out[0]) < 16 && Math.abs(out[1]) < 16 && Math.abs(out[2]) < 16;
    }

    // Each word holds the exclusive end and the face bit (zero for arbitrary
    // models). Coalesce adjacent visible runs, including empty excluded runs.
    // A six-sided section has at most three excluded runs and four results.
    static int select(int[] directions, int first, int mask, int[] ranges, int out) {
        int start = 0, end = 0;
        for (int i = 0; i < 7; ++i) {
            int word = directions[i];
            int next = word >>> 6;
            if ((word & mask) != 0 && next != end) {
                if (start != end) {
                    ranges[out++] = first + start;
                    ranges[out++] = end - start;
                }
                start = next;
            }
            end = next;
        }
        if (start != end) {
            ranges[out++] = first + start;
            ranges[out++] = end - start;
        }
        return out;
    }

    // Truncate each direction to the planes that face the eye. Irregular
    // geometry (bit zero) is always included. Round partial blocks toward
    // visibility. At most seven nonempty intervals can be generated.
    static int selectPlanes(int[] directions, int first, double x, double y, double z, double guard,
                            int[] ranges, int out) {
        int end = 0, start = 0;
        for (int i = 0; i < 7; ++i) {
            int word = directions[i], next = word >>> 6, bit = word & 63;
            if (bit != 0 && next != end) {
                int face = Integer.numberOfTrailingZeros(bit);
                double value = face < 2 ? x : face < 4 ? y : z;
                double limit = ((face & 1) == 0 ? value : 16 - value) + guard;
                int keep = limit < 0 ? next : limit >= 16 ? end
                        : directions[7 + PLANES * face + (int) limit];
                if (keep != end) {
                    if (start != end) {
                        ranges[out++] = first + start;
                        ranges[out++] = end - start;
                    }
                    start = keep;
                }
            }
            end = next;
        }
        if (start != end) {
            ranges[out++] = first + start;
            ranges[out++] = end - start;
        }
        return out;
    }

    static ShortBuffer indices() {
        ShortBuffer out = direct(MAX_QUADS * INDEX_BYTES).asShortBuffer();
        for (int i = 0; i < MAX_QUADS * 4; i += 4) {
            out.put((short) i).put((short) (i + 1)).put((short) (i + 3));
            out.put((short) (i + 1)).put((short) (i + 2)).put((short) (i + 3));
        }
        out.flip();
        return out;
    }
}
