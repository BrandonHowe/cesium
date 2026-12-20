package terrain.client;

import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.vertex.VertexFormat;
import org.lwjgl.opengl.GL11;
import terrain.vulkan.Vulkan;

/**
 * The fancy cloud loop builds the same 8 x 8 tiles for two color masks.
 * Capture the game's own vertices as one mesh. Motion within the same cloud
 * texel only translates that mesh. The game still applies blend and fog.
 */
public final class CloudBatch {
    private static final boolean disabled = Boolean.getBoolean("nativeterrain.noCloudCache");
    private static int list, tiles;
    private static boolean building, valid;
    private static float u, v, x, y, z, r, g, b;
    static int hits, builds;

    private CloudBatch() {}

    public static boolean reuse(float height, float red, float green, float blue,
                                float texU, float texV, float offsetX, float offsetZ) {
        building = false;
        if (disabled || !NativeTerrain.active()) return false;
        if (valid && texU == u && texV == v && height == y && r == red && g == green && b == blue) {
            hits++;
            GlStateManager.func_179094_E();
            try {
                GlStateManager.func_179109_b(x - offsetX, 0, z - offsetZ);
                Vulkan.glCallList(list);
            } finally {
                GlStateManager.func_179121_F();
                GlStateManager.func_179117_G();
            }
            return true;
        }
        if (list == 0) list = GL11.glGenLists(1);
        if (list == 0) return false;
        tiles = 0;
        valid = false;
        building = true;
        u = texU;
        v = texV;
        x = offsetX;
        y = height;
        z = offsetZ;
        r = red;
        g = green;
        b = blue;
        return false;
    }

    public static void begin(WorldRenderer builder, int mode, VertexFormat format) {
        if (!building || tiles == 0) builder.func_181668_a(mode, format);
    }

    public static void draw(Tessellator tess) {
        if (!building) {
            tess.func_78381_a();
            return;
        }
        if (++tiles != 64) return;
        building = false;
        Vulkan.glNewList(list, GL11.GL_COMPILE);
        try {
            tess.func_78381_a();
        } finally {
            Vulkan.glEndList();
        }
        valid = true;
        builds++;
        Vulkan.glCallList(list);
    }

    static void clear() {
        if (list != 0) Vulkan.glDeleteLists(list, 1);
        list = tiles = 0;
        building = valid = false;
    }
}
