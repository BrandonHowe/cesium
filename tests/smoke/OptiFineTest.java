package terrain.client;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.model.ModelBiped;
import net.minecraft.client.model.ModelRenderer;
import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.init.Blocks;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.event.GuiOpenEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.client.config.GuiMessageDialog;
import org.lwjgl.opengl.GL11;
import terrain.vulkan.Vulkan;

/** M5 owns its own queue and stores the visible actors and tile entities separately. */
final class OptiFineTest {
    // Use a private copy of the model. Do not change the shared reset counter.
    static void model() {
        if (!Vulkan.audit() || Boolean.getBoolean("nativeterrain.noPoses")) return;
        ModelRenderer head = new ModelBiped().field_78116_c;
        try {
            Field stamp = ModelRenderer.class.getDeclaredField("countResetDisplayList");
            Field poses = Vulkan.class.getDeclaredField("auditPoses");
            Field scale = ModelRenderer.class.getField("scaleX");
            stamp.setAccessible(true);
            poses.setAccessible(true);
            head.func_78785_a(1f / 16);
            int current = stamp.getInt(head);
            int before = poses.getInt(null);
            head.func_78785_a(1f / 16);
            if (poses.getInt(null) != before + 1) throw new AssertionError("Plain M5 model missed Vulkan pose");
            stamp.setInt(head, current - 1);
            head.func_78785_a(1f / 16);
            if (stamp.getInt(head) != current || poses.getInt(null) != before + 1)
                throw new AssertionError("Used an expired M5 model");
            scale.setFloat(head, 1.5f);
            before = poses.getInt(null);
            head.func_78785_a(1f / 16);
            if (poses.getInt(null) != before) throw new AssertionError("Skipped M5 model scale");
            scale.setFloat(head, 1f);
            java.lang.reflect.Method texture = ModelRenderer.class.getMethod("setTextureLocation", ResourceLocation.class);
            texture.invoke(head, TextureMap.field_110575_b);
            head.func_78785_a(1f / 16);
            if (poses.getInt(null) != before) throw new AssertionError("Skipped M5 model texture");
            texture.invoke(head, (Object) null);
            Class<?> updater = Class.forName("net.optifine.entity.model.anim.ModelUpdater");
            Object variables = Array.newInstance(Class.forName("net.optifine.entity.model.anim.ModelVariableUpdater"), 0);
            Object animation = updater.getConstructor(variables.getClass()).newInstance(variables);
            ModelRenderer.class.getMethod("setModelUpdater", updater).invoke(head, animation);
            head.func_78785_a(1f / 16);
            if (poses.getInt(null) != before) throw new AssertionError("Skipped M5 model updater");
            Vulkan.glDeleteLists((Integer) ModelRenderer.class.getMethod("getDisplayList").invoke(head), 1);
            System.out.println("NT_TEST M5 model reset, scale, texture and updater passed");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static void placeTiles(Minecraft mc) {
        // Face the three different connections of a horizontal row plus
        // a single unconnected block. All are the same white wool block.
        BlockPos feet = new BlockPos(mc.field_71439_g);
        for (int x : new int[]{-2, -1, 0, 2}) {
            mc.field_71441_e.func_180501_a(feet.func_177982_a(x, 1, 4), Blocks.field_150325_L.func_176223_P(), 2);
        }
    }

    static void checkTiles(Minecraft mc) {
        int w = mc.field_71443_c, h = mc.field_71440_d;
        ByteBuffer image = FrameAudit.read(w, h, GL11.GL_RGBA);
        int[] count = new int[4], sum = new int[4];
        for (int x = 0; x < w; ++x) {
            int at = 4 * ((h / 2 + h / 12) * w + x);
            int r = image.get(at) & 255, g = image.get(at + 1) & 255, b = image.get(at + 2) & 255;
            int tile = r > 65 && g < 15 && b < 15 ? 0 : g > 65 && r < 15 && b < 15 ? 1
                    : b > 65 && r < 15 && g < 15 ? 2 : r > 65 && b > 65 && g < 15 ? 3 : -1;
            if (tile < 0) continue;
            ++count[tile];
            sum[tile] += x;
        }
        for (int i = 0; i < 4; ++i) {
            if (count[i] < w / 20) throw new AssertionError("NT_TEST missing connected tile " + i
                    + " widths=" + Arrays.toString(count));
            sum[i] /= count[i];
        }
        // At yaw 0 the block with the larger world X appears on the left.
        if (!(sum[3] < sum[0] && sum[0] < sum[1] && sum[1] < sum[2]))
            throw new AssertionError("NT_TEST tile order " + Arrays.toString(sum));
        System.out.println("NT_TEST custom connected tiles passed " + Arrays.toString(sum));
    }

    static void settings(Minecraft mc) {
        try {
            Class<?> config = Class.forName("Config");
            if (!(Boolean) config.getMethod("isRenderRegions").invoke(null) || Vulkan.renderRegions(true)
                    || !(Boolean) config.getMethod("isConnectedTextures").invoke(null))
                throw new AssertionError("NT_TEST OptiFine region settings changed or CTM missing");
            GuiScreen shaders = (GuiScreen) Class.forName("net.optifine.shaders.gui.GuiShaders")
                    .getConstructor(GuiScreen.class, GameSettings.class).newInstance(mc.field_71462_r, mc.field_71474_y);
            GuiOpenEvent open = new GuiOpenEvent(shaders);
            MinecraftForge.EVENT_BUS.post(open);
            if (!(open.gui instanceof GuiMessageDialog)) throw new AssertionError("NT_TEST Missing shader menu guard");
            GuiScreen menu = mc.field_71462_r;
            for (String name : new String[]{"AF_LEVEL", "AA_LEVEL"}) {
                GameSettings.Options option = GameSettings.Options.valueOf(name);
                float before = mc.field_71474_y.func_74296_a(option);
                mc.field_71474_y.func_74304_a(option, 4);
                if (!(mc.field_71462_r instanceof GuiMessageDialog) || mc.field_71474_y.func_74296_a(option) != before
                        || (Boolean) config.getMethod("isMultiTexture").invoke(null))
                    throw new AssertionError("NT_TEST unsafe OptiFine quality change " + name);
                mc.func_147108_a(menu);
            }
            System.out.println("NT_TEST M5 settings and shader menu passed");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static void visible() {
        try {
            RenderGlobal global = Minecraft.func_71410_x().field_71438_f;
            Field section = Class.forName("net.minecraft.client.renderer.RenderGlobal$ContainerLocalRenderInformation")
                    .getDeclaredField("field_178036_a");
            section.setAccessible(true);
            for (String name : new String[]{"field_72755_R", "renderInfosEntities", "renderInfosTileEntities"}) {
                Field field = RenderGlobal.class.getDeclaredField(name);
                field.setAccessible(true);
                Set<RenderChunk> seen = new HashSet<>();
                for (Object info : (List<?>) field.get(global)) {
                    RenderChunk chunk = (RenderChunk) section.get(info);
                    if (chunk == null || !seen.add(chunk))
                        throw new AssertionError("NT_TEST Invalid OptiFine section in " + name);
                }
                if (name.equals("field_72755_R") && seen.isEmpty())
                    throw new AssertionError("NT_TEST No visible M5 terrain");
            }
            System.out.println("NT_TEST M5 terrain, actor and tile lists passed");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
