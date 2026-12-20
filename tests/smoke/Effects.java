package terrain.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.EntityRenderer;
import net.minecraft.util.ResourceLocation;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.inventory.GuiInventory;
import net.minecraft.entity.monster.EntityZombie;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.init.Items;
import net.minecraft.init.Blocks;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ChatComponentText;
import net.minecraft.tileentity.TileEntitySign;
import net.minecraft.tileentity.TileEntityEndPortal;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumParticleTypes;
import org.lwjgl.LWJGLException;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.DisplayMode;

/** Exercise the non-terrain renderer after the world and VBO tests finish. */
final class Effects {
    private Effects() {}

    private static final String[] PRESETS = {
        "invert", "blur", "flip", "creeper", "sobel", "fxaa", "spider", "desaturate", "wobble",
        "antialias", "art", "bits", "blobs", "blobs2", "bumpy", "color_convolve", "deconverge",
        "green", "notch", "ntsc", "outline", "pencil", "phosphor", "scan_pincushion", "entity_outline"
    };

    private static void load(Minecraft mc, String name) {
        try {
            java.lang.reflect.Method shader = EntityRenderer.class.getDeclaredMethod("func_175069_a", ResourceLocation.class);
            shader.setAccessible(true);
            shader.invoke(mc.field_71460_t, new ResourceLocation("shaders/post/" + name + ".json"));
            if (!mc.field_71460_t.func_147702_a()) throw new AssertionError("Did not activate " + name);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static boolean check(Minecraft mc, int frame) {
        FrameAudit.input(frame);
        EntityPlayerSP player = mc.field_71439_g;
        double x = player.field_70165_t, y = player.field_70163_u, z = player.field_70161_v;
        switch (frame) {
            case 1:
                mc.field_71474_y.field_74330_P = false;
                player.field_71071_by.field_70462_a[0] = new ItemStack(Items.field_151048_u);
                player.field_71071_by.field_70461_c = 0;
                for (int i = 0; i < 3; i++) {
                    EntityZombie mob = new EntityZombie(mc.field_71441_e);
                    mob.func_70080_a(x + (i - 1) * 1.35, y, z + 3, 175, 0);
                    mob.func_96094_a("Entity " + i);
                    mob.func_174805_g(true);
                    mob.func_70062_b(4, new ItemStack(Items.field_151161_ac));
                    if (i == 1) mob.func_70062_b(3, new ItemStack(Items.field_151163_ad));
                    mc.field_71441_e.func_73027_a(-260 - i, mob);
                    if (i == 2) mob.field_70737_aN = 10;
                }
                break;
            case 5:
                for (int i = 0; i < 18; ++i)
                    mc.field_71452_i.func_178927_a(EnumParticleTypes.FLAME.func_179348_c(), x - 1.2 + .14 * i,
                            y + 1.0 + .2 * Math.sin(i), z + 1.9, 0, 0.01, 0);
                break;
            case 6:
                FrameAudit.check("entity-particles");
                mc.field_71441_e.func_72877_b(16000);
                mc.field_71441_e.func_72894_k(1);
                break;
            case 9:
                FrameAudit.check("rain-night");
                mc.func_147108_a(new GuiInventory(player));
                break;
            case 12:
                FrameAudit.check("inventory");
                mc.func_147108_a(null);
                mc.field_71474_y.field_74330_P = true;
                break;
            case 16:
                FrameAudit.check("debug-hud");
                mc.field_71474_y.field_74330_P = false;
                mc.field_71474_y.field_74352_v = true;
                break;
            case 20:
                FrameAudit.check("vsync");
                mc.field_71474_y.field_74352_v = false;
                break;
            case 21:
                try {
                    // Request an X11 resize without updating Minecraft or LWJGL's
                    // public width/height. Only the normal event path can publish it.
                    java.lang.reflect.Field impl = Display.class.getDeclaredField("display_impl");
                    impl.setAccessible(true);
                    Object display = impl.get(null);
                    java.lang.reflect.Method reshape = display.getClass().getDeclaredMethod("reshape",
                            int.class, int.class, int.class, int.class);
                    reshape.setAccessible(true);
                    reshape.invoke(display, Display.getX(), Display.getY(), 720, 405);
                } catch (ReflectiveOperationException e) {
                    throw new AssertionError(e);
                }
                break;
            case 27:
                if (mc.field_71443_c != 720 || mc.field_71440_d != 405)
                    throw new AssertionError("Window resize event did not reach Minecraft");
                FrameAudit.check("window-resize");
                try {
                    // setDisplayMode replaces the X11 window. Like toggling fullscreen,
                    // a programmatic change also requires Minecraft.resize().
                    Display.setDisplayMode(new DisplayMode(800, 450));
                    java.lang.reflect.Method resize = Minecraft.class.getDeclaredMethod("func_71370_a", int.class, int.class);
                    resize.setAccessible(true);
                    resize.invoke(mc, Display.getWidth(), Display.getHeight());
                } catch (LWJGLException | ReflectiveOperationException e) {
                    throw new AssertionError(e);
                }
                break;
            case 32:
                if (mc.field_71443_c != 800 || mc.field_71440_d != 450)
                    throw new AssertionError("Resize did not reach Minecraft");
                FrameAudit.check("resize");
                mc.func_110436_a();
                break;
            case 44:
                FrameAudit.check("reload");
                System.out.println("NT_TEST entity, weather, HUD, inventory, vsync, resize and reload passed");
                break;
        }
        if (frame < 44) return false;
        if (!net.minecraft.client.renderer.OpenGlHelper.func_148822_b()) return true;
        int index = (frame - 44) / 3;
        int extra = frame - 44 - PRESETS.length * 3;
        if (extra > 0) return additional(mc, extra);
        if ((frame - 44) % 3 == 0 && index <= PRESETS.length) {
            if (index > 0) {
                FrameAudit.check("effect-" + PRESETS[index - 1]);
                mc.field_71460_t.func_181022_b();
            }
            if (index == PRESETS.length) {
                System.out.println("NT_TEST post effects=" + index);
                FrameAudit.verifyEffects();
                player.field_71071_by.field_70462_a[0].func_77966_a(Enchantment.field_180314_l, 1);
                return false;
            }
            load(mc, PRESETS[index]);
        }
        return false;
    }

    private static boolean additional(Minecraft mc, int frame) {
        switch (frame) {
            case 3:
                FrameAudit.check("enchantment");
                // The camera sits three blocks in front of the player in
                // this scene, exactly where the armored mobs were placed.
                for (int i = 0; i < 3; ++i) mc.field_71441_e.func_73028_b(-260 - i);
                mc.field_71474_y.field_74320_O = 2;
                break;
            case 7:
                FrameAudit.check("third-person-front");
                mc.field_71474_y.field_74320_O = 1;
                break;
            case 10:
                FrameAudit.check("third-person-back");
                mc.field_71474_y.field_74320_O = 0;
                mc.field_71474_y.field_74337_g = true;
                break;
            case 14:
                FrameAudit.check("anaglyph");
                mc.field_71474_y.field_74337_g = false;
                mc.func_71352_k();
                break;
            case 20:
                if (!Display.isFullscreen()) throw new AssertionError("Could not enter fullscreen");
                FrameAudit.check("fullscreen");
                mc.func_71352_k();
                break;
            case 26:
                if (Display.isFullscreen()) throw new AssertionError("Could not leave fullscreen");
                FrameAudit.check("windowed");
                System.out.println("NT_TEST enchanted item, third person, anaglyph and fullscreen passed");
                placeTileEntities(mc);
                break;
            case 40:
                FrameAudit.check("tile-entities");
                System.out.println("NT_TEST tile entities and End portal passed");
                return true;
        }
        return false;
    }

    private static void placeTileEntities(Minecraft mc) {
        EntityPlayerSP player = mc.field_71439_g;
        player.field_70177_z = player.field_70126_B = 0;
        player.field_70125_A = player.field_70127_C = 17;
        int x = (int) Math.floor(player.field_70165_t);
        int z = (int) Math.floor(player.field_70161_v) + 3;
        mc.field_71441_e.func_180501_a(new BlockPos(x - 2, 4, z), Blocks.field_150486_ae.func_176223_P(), 2);
        mc.field_71441_e.func_180501_a(new BlockPos(x + 2, 4, z), Blocks.field_150381_bn.func_176223_P(), 2);
        BlockPos sign = new BlockPos(x + 1, 4, z);
        mc.field_71441_e.func_180501_a(sign, Blocks.field_150472_an.func_176203_a(8), 2);
        TileEntitySign label = (TileEntitySign) mc.field_71441_e.func_175625_s(sign);
        label.field_145915_a[0] = new ChatComponentText("Fog and light");
        label.field_145915_a[1] = new ChatComponentText("§aA§bB§cC");
        label.field_145915_a[2] = new ChatComponentText("§nSmall text");
        label.field_145915_a[3] = new ChatComponentText("§lLarge text");
        for (int i = -1; i <= 0; ++i) {
            BlockPos portal = new BlockPos(x + i, 4, z);
            mc.field_71441_e.func_180501_a(portal, Blocks.field_150384_bq.func_176223_P(), 2);
            if (!(mc.field_71441_e.func_175625_s(portal) instanceof TileEntityEndPortal))
                throw new AssertionError("No End portal tile");
        }
    }
}
