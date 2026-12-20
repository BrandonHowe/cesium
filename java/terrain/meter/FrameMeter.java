package terrain.meter;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.client.settings.KeyBinding;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.client.registry.ClientRegistry;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.InputEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.Display;

/** Optional, independent Forge mod. No renderer hooks and no network or world data in the output. */
@Mod(modid = "framemeter", name = "Frame Meter", version = "0.1.0",
        clientSideOnly = true, acceptedMinecraftVersions = "[1.8.9]", acceptableRemoteVersions = "*")
public final class FrameMeter {
    private KeyBinding key;
    private Capture capture;
    private Object world;
    private int width, height;
    private String settings;
    private volatile String notification;
    private volatile boolean saving;

    @Mod.EventHandler public void init(FMLInitializationEvent event) {
        key = new KeyBinding("Start or stop frame capture", Keyboard.KEY_F10, "key.categories.misc");
        ClientRegistry.registerKeyBinding(key);
        MinecraftForge.EVENT_BUS.register(this);
    }

    private static String options(Minecraft mc) {
        GameSettings s = mc.field_71474_y;
        return String.format(Locale.ROOT,
                "{\"width\":%d,\"height\":%d,\"fullscreen\":%b,\"vsync\":%b,\"limit\":%d,\"vbo\":%b," +
                "\"chunks\":%d,\"fancy\":%b,\"fov\":%s,\"gui\":%d,\"particles\":%d,\"clouds\":%d," +
                "\"mipmaps\":%d,\"ao\":%d}",
                mc.field_71443_c, mc.field_71440_d, Display.isFullscreen(), s.field_74352_v, s.field_74350_i,
                OpenGlHelper.func_176075_f(), s.field_151451_c, s.field_74347_j, s.field_74334_X, s.field_74335_Z,
                s.field_74362_aa, s.field_74345_l, s.field_151442_I, s.field_74348_k);
    }

    private static void show(Minecraft mc, String text) {
        // Local action bar only. It expires before the first scored frame.
        mc.field_71456_v.func_110326_a(text, false);
    }

    @SubscribeEvent public void key(InputEvent.KeyInputEvent event) {
        if (!key.func_151468_f() || saving) return;
        Minecraft mc = Minecraft.func_71410_x();
        if (capture != null) {
            finish(mc, "manual");
        } else if (mc.field_71441_e != null && mc.field_71462_r == null && mc.field_71415_G) {
            world = mc.field_71441_e;
            width = mc.field_71443_c;
            height = mc.field_71440_d;
            settings = options(mc);
            capture = new Capture(System.nanoTime());
            show(mc, "Frame Meter   4s warmup, then 30s recording");
        }
    }

    @SubscribeEvent public void frame(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.START) return;
        if (capture == null && notification == null) return;
        Minecraft mc = Minecraft.func_71410_x();
        if (notification != null && mc.field_71441_e != null && mc.field_71462_r == null) {
            show(mc, notification);
            notification = null;
        }
        if (capture == null) return;
        if (mc.field_71441_e != world) finish(mc, "world");
        else if (mc.field_71462_r != null || !mc.field_71415_G) finish(mc, "menu");
        else if (width != mc.field_71443_c || height != mc.field_71440_d) finish(mc, "resize");
        else if (capture.frame(System.nanoTime())) finish(mc, capture.reason());
    }

    private void finish(Minecraft mc, String reason) {
        Capture ready = capture;
        capture = null;
        world = null;
        if (ready.size() == 0) {
            notification = "Frame Meter canceled during warmup";
            return;
        }
        Path folder = mc.field_71412_D.toPath().resolve("logs").resolve("frame-meter");
        String video = settings;
        String end = ("timer".equals(reason) || "manual".equals(reason)) && !video.equals(options(mc))
                ? "settings" : reason;
        saving = true;
        Thread writer = new Thread(() -> {
            try {
                Capture.Report report = ready.save(folder, video, end);
                System.out.println("[Frame Meter] " + report.summary + " (" + end + ") saved " + report.path.getFileName());
                notification = report.summary;
            } catch (IOException | RuntimeException error) {
                System.err.println("[Frame Meter] " + error);
                notification = "Frame Meter could not save. Check the log.";
            } finally {
                saving = false;
            }
        }, "Frame Meter writer");
        writer.start();
    }
}
