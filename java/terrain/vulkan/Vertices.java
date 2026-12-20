package terrain.vulkan;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.renderer.vertex.VertexFormat;

/** Write known, untranslated transient layouts without per-attribute dispatch. */
public final class Vertices {
    public interface Layout { boolean terrain$plain(); }
    private Vertices() {}

    public static boolean plain(double x, double y, double z, int element, boolean colorDisabled) {
        return Double.doubleToRawLongBits(x) == 0 && Double.doubleToRawLongBits(y) == 0
                && Double.doubleToRawLongBits(z) == 0 && element == 0 && !colorDisabled;
    }

    private static boolean accepts(WorldRenderer w, VertexFormat format, int bytes) {
        return Vulkan.active() && w.getClass() == WorldRenderer.class && w instanceof Layout && ((Layout) w).terrain$plain()
                && w.func_178973_g() == format && format.func_177338_f() == bytes
                && w.func_178966_f().order() == ByteOrder.LITTLE_ENDIAN;
    }

    private static int channel(float value) { return (int) (value * 255) & 255; }

    private static int attributes(WorldRenderer w, int size, double x, double y, double z, double u, double v,
                                  float r, float g, float b, float a) {
        int i = w.func_178989_h() * size;
        ByteBuffer data = w.func_178966_f();
        data.putFloat(i, (float) (x + 0.0)).putFloat(i + 4, (float) (y + 0.0)).putFloat(i + 8, (float) (z + 0.0));
        data.putFloat(i + 12, (float) u).putFloat(i + 16, (float) v);
        data.putInt(i + 20, channel(r) | (channel(g) << 8) | (channel(b) << 16) | (channel(a) << 24));
        return i + 24;
    }

    public static void particle(WorldRenderer w, double x, double y, double z, double u, double v,
                                float r, float g, float b, float a, int sky, int block) {
        if (accepts(w, DefaultVertexFormats.field_181704_d, 28)) {
            int i = attributes(w, 28, x, y, z, u, v, r, g, b, a);
            w.func_178966_f().putInt(i, (sky << 16) | (block & 65535));
        } else {
            w.func_181662_b(x, y, z).func_181673_a(u, v).func_181666_a(r, g, b, a).func_181671_a(sky, block);
        }
        w.func_181675_d();
    }

    public static void shadow(WorldRenderer w, double x, double y, double z, double u, double v,
                              float r, float g, float b, float a) {
        if (accepts(w, DefaultVertexFormats.field_181709_i, 24)) {
            attributes(w, 24, x, y, z, u, v, r, g, b, a);
        } else {
            w.func_181662_b(x, y, z).func_181673_a(u, v).func_181666_a(r, g, b, a);
        }
        w.func_181675_d();
    }
}
