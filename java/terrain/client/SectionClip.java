package terrain.client;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.Arrays;
import net.minecraft.client.renderer.culling.ClippingHelper;
import net.minecraft.client.renderer.culling.ClippingHelperImpl;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.util.AxisAlignedBB;

/**
 * Exact frustum tests for the regular 16-block grid. For each plane the
 * largest dot product is at the corner selected by its normal's signs.
 * Adjacent sections share nearly all the possible x, y and z terms. Keep
 * the same subtraction, multiplication and addition order as ClippingHelper.
 */
final class SectionClip {
    private static final Field helper = field("field_78552_a");
    private static final Field eyeX = field("field_78550_b"), eyeY = field("field_78551_c"), eyeZ = field("field_78549_d");
    private static final boolean disabled = Boolean.getBoolean("nativeterrain.noFrustum");
    private final double[] xs, ys = new double[16 * 6], zs;
    private final int width;
    private final double[] offsets = new double[6];
    private int minX, minZ;
    private final AxisAlignedBB[] boxes;
    private final int[] terms;

    SectionClip(int width) {
        this.width = width;
        boxes = new AxisAlignedBB[width * width * 16];
        terms = new int[boxes.length];
        xs = new double[width * 6];
        zs = new double[width * 6];
    }

    private static Field field(String name) {
        try {
            Field f = Frustum.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException | SecurityException e) {
            return null;
        }
    }

    static boolean capture(ICamera camera, ByteBuffer target) {
        return capture(camera, target, false);
    }

    private static final class M5 {
        static final Field disabled = findDisabled();

        private static Field findDisabled() {
            try {
                return ClippingHelper.class.getField("disabled");
            } catch (ReflectiveOperationException | SecurityException e) {
                return null;
            }
        }
    }

    static boolean capture(ICamera camera, ByteBuffer target, boolean m5) {
        if (disabled || camera.getClass() != Frustum.class || helper == null
                || eyeX == null || eyeY == null || eyeZ == null) return false;
        try {
            ClippingHelper clip = (ClippingHelper) helper.get(camera);
            if (clip.getClass() != ClippingHelper.class && clip.getClass() != ClippingHelperImpl.class) return false;
            if (m5 && (M5.disabled == null || M5.disabled.getBoolean(clip))) return false;
            target.clear();
            target.putDouble(eyeX.getDouble(camera)).putDouble(eyeY.getDouble(camera)).putDouble(eyeZ.getDouble(camera));
            for (int p = 0; p < 6; ++p) {
                float[] plane = clip.field_78557_a[p];
                for (int j = 0; j < 4; ++j) target.putDouble(plane[j]);
            }
            return true;
        } catch (IllegalAccessException e) {
            return false;
        }
    }

    boolean prepare(ICamera camera, int x, int z) {
        if (disabled || camera.getClass() != Frustum.class || helper == null
                || eyeX == null || eyeY == null || eyeZ == null) return false;
        try {
            ClippingHelper clip = (ClippingHelper) helper.get(camera);
            if (clip.getClass() != ClippingHelper.class && clip.getClass() != ClippingHelperImpl.class) return false;
            int firstX = (x & -16) - (width / 2) * 16;
            int firstZ = (z & -16) - (width / 2) * 16;
            if (firstX != minX || firstZ != minZ) {
                Arrays.fill(boxes, null);
                minX = firstX;
                minZ = firstZ;
            }
            double cx = eyeX.getDouble(camera), cy = eyeY.getDouble(camera), cz = eyeZ.getDouble(camera);
            for (int p = 0; p < 6; p++) {
                float[] plane = clip.field_78557_a[p];
                axis(xs, minX, cx, p, plane[0]);
                axis(ys, 0, cy, p, plane[1]);
                axis(zs, minZ, cz, p, plane[2]);
                offsets[p] = plane[3];
            }
            return true;
        } catch (IllegalAccessException e) {
            return false;
        }
    }

    private static void axis(double[] terms, int origin, double eye, int p, double normal) {
        if (normal > 0) origin += 16;
        for (int j = p; j < terms.length; j += 6, origin += 16) terms[j] = (origin - eye) * normal;
    }

    private int locate(AxisAlignedBB box) {
        int x = ((int) box.field_72340_a - minX) >> 4;
        int y = (int) box.field_72338_b >> 4;
        int z = ((int) box.field_72339_c - minZ) >> 4;
        if ((x | y | z) < 0 || x >= width || z >= width || y >= 16
                || box.field_72340_a != minX + x * 16 || box.field_72338_b != y * 16 || box.field_72339_c != minZ + z * 16
                || box.field_72336_d != minX + x * 16 + 16 || box.field_72337_e != y * 16 + 16
                || box.field_72334_f != minZ + z * 16 + 16) return -1;
        return (x * 6 << 20) | (y * 6 << 10) | (z * 6);
    }

    // Section boxes are immutable. Cache the array indices by box identity and
    // grid origin only. Position and orientation still affect every plane.
    boolean visible(int slot, ICamera camera, AxisAlignedBB box) {
        if (boxes[slot] != box) {
            boxes[slot] = box;
            terms[slot] = locate(box);
        }
        int key = terms[slot];
        if (key < 0) return camera.func_78546_a(box);
        int x = key >>> 20, y = key >>> 10 & 1023, z = key & 1023;
        for (int p = 0; p < 6; p++)
            if (!(xs[x+p] + ys[y+p] + zs[z+p] + offsets[p] > 0)) return false;
        return true;
    }
}
