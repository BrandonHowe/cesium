package terrain.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.world.WorldSettings;
import net.minecraft.world.WorldType;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.InputEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.GL11;

/** A second mod loaded only by the private, offline test client. */
@Mod(modid = "terrainsmoke", name = "Terrain test harness", version = "1",
     dependencies = "required-after:nativeterrain", clientSideOnly = true)
public final class Smoke {
    private int step, frames, switchedAt, menuFrames, effectFrames;
    private boolean launched, placed, verified, shot;
    private int comparisons;
    private Benchmark benchmark;
    private int scene;
    private final boolean ground = Boolean.getBoolean("terrain.ground");
    private final boolean hills = Boolean.getBoolean("terrain.hills");
    private final boolean combined = Boolean.getBoolean("nativeterrain.optifine");

    @SubscribeEvent public void compare(RenderWorldLastEvent event) {
        if (step == 2 && !verified) {
            PixelCheck.compare(event);
            if (combined) OptiFineTest.visible();
            else SearchTest.check(event);
            verified = true;
        }
        if (hills) {
            if (!placed) return;
            if (comparisons < 2 && frames >= 600 + 520 * comparisons && NativeTerrain.batched >= (ground ? 30 : 160)) {
                PixelCheck.compare(event);
                comparisons++;
            }
            return;
        }
        if (comparisons == 0 && frames >= 24 && NativeTerrain.batched >= 12) {
            PixelCheck.compare(event);
            comparisons++;
        } else if (comparisons == 1 && frames >= 56 && NativeTerrain.batched >= 12) {
            PixelCheck.compare(event);
            comparisons++;
        }
    }

    @Mod.EventHandler public void init(FMLInitializationEvent event) {
        if (!Boolean.getBoolean("terrain.isolatedTest")) return;
        System.out.println("NT_TEST renderer=" + GL11.glGetString(GL11.GL_RENDERER));
        String renderer = GL11.glGetString(GL11.GL_RENDERER).toLowerCase(java.util.Locale.ROOT);
        if (Boolean.getBoolean("terrain.gpu"))
            require(renderer.contains("zink") && !renderer.contains("llvmpipe")
                    && !renderer.contains("lavapipe"), "No hardware Zink renderer");
        else require(renderer.contains("llvmpipe"), "Requires software GL");
        MinecraftForge.EVENT_BUS.register(this);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError("NT_TEST " + message);
    }

    @SubscribeEvent public void tick(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.START && FrameAudit.VULKAN && !shot && effectFrames >= 5
                && Keyboard.isKeyDown(Keyboard.KEY_F2)) {
            FrameAudit.screenshot();
            shot = true;
        }
        if (event.phase != TickEvent.Phase.END || launched) return;
        Minecraft mc = Minecraft.func_71410_x();
        if (!(mc.field_71462_r instanceof GuiMainMenu)) return;
        if (FrameAudit.DUAL && menuFrames < 3) return;
        launched = true;
        if (Boolean.getBoolean("terrain.benchmark")) {
            scene = ground ? 3 : Boolean.getBoolean("terrain.moving") ? 1 : 0;
            benchmark = new Benchmark(scene);
        }
        System.out.println("NT_TEST menu vbo=" + OpenGlHelper.func_176075_f()
                + " list=" + NativeTerrain.listInstalled + " multi=" + NativeTerrain.multiDraw);
        if (combined) OptiFineTest.settings(mc);
        else {
            try {
                Class<?> info = Class.forName("net.minecraft.client.renderer.RenderGlobal$ContainerLocalRenderInformation");
                require(SectionInfo.class.isAssignableFrom(info), "Missing visibility record accessor");
            } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        }
        require(OpenGlHelper.func_176075_f(), "VBOs off");
        require(NativeTerrain.available && NativeTerrain.listInstalled, "Renderer missing");
        require(NativeTerrain.multiDraw != Boolean.getBoolean("nativeterrain.javaOnly"), "Unexpected backend");
        mc.func_71371_a("TemporaryTerrain", "TemporaryTerrain",
                new WorldSettings(4567123L, WorldSettings.GameType.CREATIVE, false, false, hills ? WorldType.field_77137_b : WorldType.field_77138_c));
    }

    private static void toggle() {
        KeyBinding.func_74507_a(Keyboard.KEY_F9);
        MinecraftForge.EVENT_BUS.post(new InputEvent.KeyInputEvent());
    }

    @SubscribeEvent public void render(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.func_71410_x();
        if (!launched) {
            if (FrameAudit.DUAL && mc.field_71462_r instanceof GuiMainMenu && ++menuFrames == 3)
                FrameAudit.check("main-menu");
            return;
        }
        if (effectFrames > 0 && !Effects.check(mc, ++effectFrames)) return;
        if (mc.field_71441_e == null || mc.field_71439_g == null || mc.field_71462_r != null) return;
        ++frames;
        if (FrameAudit.VULKAN && !hills && frames == 24) FrameAudit.depthClears();
        if (combined && !hills && frames == 25) OptiFineTest.model();
        if (frames == 20 || frames == 50 || frames == 62) FrameAudit.check("flat-" + frames);
        if (hills && !placed && frames >= 4) {
            if (ground && mc.field_71441_e.func_175645_m(mc.field_71441_e.func_175694_M()).func_177956_o() < 1) {
                require(frames < 4000, "Spawn chunk unavailable");
                return;
            }
            Scene.view(mc);
            placed = true;
            frames = 4;
        }
        if (!hills && frames == 35) {
            require(comparisons == 1, "Flat scene did not render");
            Scene.populate(mc);
            if (combined) OptiFineTest.placeTiles(mc);
        }
        if (benchmark != null && comparisons == 2 && frames > 65) {
            if (ground && frames <= 1800) return;
            if (benchmark.frame(mc)) {
                if (Boolean.getBoolean("terrain.suite") && scene < 3) {
                    benchmark = new Benchmark(++scene);
                } else {
                    benchmark = null;
                    frames = 66;
                }
            }
            return;
        }
        if (frames % (hills ? 150 : 30) == 1)
            System.out.println("NT_TEST frame=" + frames + " batched=" + NativeTerrain.batched
                    + " groups=" + NativeTerrain.groups + " regular=" + NativeTerrain.vanilla
                    + " bytes=" + RegionCache.bytes());
        require(frames < (hills ? 4400 : 500), "No world rendering progress");
        require(GL11.glGetError() == GL11.GL_NO_ERROR, "GL error");
        if (step == 0 && NativeTerrain.batched >= 12 && frames > 65 && comparisons == 2) {
            require(NativeTerrain.groups < NativeTerrain.batched, "No grouping");
            if (combined && !hills) OptiFineTest.checkTiles(mc);
            System.out.println("NT_TEST switching off");
            toggle();
            require(!NativeTerrain.enabled, "F9 did not turn off");
            step++;
        } else if (step == 1 && NativeTerrain.vanilla >= 4) {
            require(NativeTerrain.batched == 0, "Vanilla switch ignored");
            toggle();
            require(NativeTerrain.enabled, "F9 did not turn on");
            mc.field_71474_y.field_74330_P = true;
            step++;
        } else if (step == 2 && NativeTerrain.batched >= 4 && verified) {
            if (!hills) {
                CameraTest.check(mc);
                mc.field_71474_y.field_178881_t = false;
            }
            System.out.println("NT_TEST reloading renderers");
            mc.field_71438_f.func_72712_a();
            switchedAt = frames;
            step = hills ? 4 : 3;
        } else if (step == 3 && frames >= switchedAt + 6) {
            require(!OpenGlHelper.func_176075_f() && NativeTerrain.batched == 0, "VBO off ignored");
            FrameAudit.check("display-lists");
            require(RegionCache.bytes() == 0 && SectionSearch.searches == 0 && Visibility.fullCount == 0,
                    "VBO off left a stale world or GPU cache");
            mc.field_71474_y.field_178881_t = true;
            mc.field_71438_f.func_72712_a();
            require(OpenGlHelper.func_176075_f(), "VBO switch failed");
            System.out.println("NT_TEST VBO off/on passed");
            step++;
        } else if (step == 4 && NativeTerrain.batched >= 4) {
            if (FrameAudit.VULKAN && !hills && effectFrames == 0) {
                Effects.check(mc, ++effectFrames);
                return;
            }
            require(!FrameAudit.VULKAN || hills || shot, "F2 test skipped");
            System.out.println("NT_TEST visible=" + NativeTerrain.batched + " groups=" + NativeTerrain.groups);
            mc.func_71403_a(null);
            require(RegionCache.bytes() == 0, "World unload leaked cache");
            System.out.println("NT_TEST PASS");
            mc.func_71400_g();
            step++;
        }
    }
}
