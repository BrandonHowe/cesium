package terrain.client;

import java.nio.ByteBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.util.EnumWorldBlockLayer;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;

/** Replay the same visible terrain twice within one render event, before the camera can move. */
final class PixelCheck {
    private PixelCheck() {}

    private static ByteBuffer image(RenderWorldLastEvent event, boolean batched) {
        NativeTerrain.enabled = batched;
        Minecraft mc = Minecraft.func_71410_x();
        int width = mc.field_71443_c, height = mc.field_71440_d;
        ByteBuffer result = Geometry.direct(width * height * 4);
        GlStateManager.func_179132_a(true);
        GlStateManager.func_179126_j();
        GlStateManager.func_179098_w();
        GlStateManager.func_179084_k();
        GlStateManager.func_179103_j(GL11.GL_SMOOTH);
        GlStateManager.func_179141_d();
        GlStateManager.func_179092_a(GL11.GL_GREATER, 0.1f);
        mc.func_110434_K().func_110577_a(TextureMap.field_110575_b);
        GlStateManager.func_179082_a(0, 0, 0, 0);
        terrain.vulkan.Vulkan.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);
        for (EnumWorldBlockLayer layer : EnumWorldBlockLayer.values()) {
            if (layer == EnumWorldBlockLayer.TRANSLUCENT) {
                GlStateManager.func_179147_l();
                GlStateManager.func_179120_a(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ZERO);
            }
            event.context.func_174977_a(layer, event.partialTicks, 2, mc.func_175606_aa());
        }
        if (FrameAudit.VULKAN) result = FrameAudit.read(width, height, GL11.GL_RGBA);
        else GL11.glReadPixels(0, 0, width, height, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, result);
        GlStateManager.func_179084_k();
        GlStateManager.func_179103_j(GL11.GL_FLAT);
        return result;
    }

    static void compare(RenderWorldLastEvent event) {
        boolean original = NativeTerrain.enabled;
        boolean indirect = NativeTerrain.indirect;
        boolean quads = NativeTerrain.quads;
        try {
            compareMode(event);
            if (Boolean.getBoolean("terrain.variants")) {
                if (!org.lwjgl.opengl.GLContext.getCapabilities().OpenGL43)
                    throw new AssertionError("NT_TEST OpenGL 4.3 required for indirect comparison");
                NativeTerrain.indirect = true;
                NativeTerrain.quads = false;
                compareMode(event);
                NativeTerrain.indirect = false;
                NativeTerrain.quads = true;
                compareMode(event);
            }
        } finally {
            NativeTerrain.enabled = original;
            NativeTerrain.indirect = indirect;
            NativeTerrain.quads = quads;
        }
    }

    private static void compareMode(RenderWorldLastEvent event) {
        int vb = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        int eb = GL11.glGetInteger(GL15.GL_ELEMENT_ARRAY_BUFFER_BINDING);
        int count = NativeTerrain.batched;
        ByteBuffer reference = image(event, false);
        ByteBuffer actual = image(event, true);
        if (vb != GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING)
                || eb != GL11.glGetInteger(GL15.GL_ELEMENT_ARRAY_BUFFER_BINDING)
                || GL11.glGetError() != GL11.GL_NO_ERROR || NativeTerrain.batched <= count)
            throw new AssertionError("NT_TEST wrong GL state or no geometry");
        int drawn = 0, diff = 0, large = 0, missing = 0;
        for (int i = 0; i < reference.limit(); i += 4) {
            if (reference.get(i + 3) != 0) drawn++;
            if (reference.getInt(i) == actual.getInt(i)) continue;
            diff++;
            if ((reference.get(i + 3) == 0) != (actual.get(i + 3) == 0)) missing++;
            for (int c = 0; c < 4; c++) {
                int delta = Math.abs((reference.get(i + c) & 255) - (actual.get(i + c) & 255));
                if (delta > 3) { large++; break; }
            }
        }
        System.out.println("NT_TEST pixels covered=" + drawn + " changed=" + diff
                + " deltaOver3=" + large + " coverageMismatch=" + missing
                + " backend=" + (NativeTerrain.indirect ? "indirect" : NativeTerrain.quads ? "quads" : "indexed"));
        if (drawn < 10000 || large > drawn / 200 || missing > drawn / 1000)
            throw new AssertionError("NT_TEST significant shading or coverage mismatch");
    }
}
