package terrain.meter.test;

import java.awt.AWTException;
import java.awt.Robot;
import java.awt.event.KeyEvent;
import java.io.File;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.gui.GuiIngameMenu;
import net.minecraft.world.WorldSettings;
import net.minecraft.world.WorldType;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

/** Exercise a real key in a disposable game. No production-specific test hooks. */
@Mod(modid = "metersmoketest", version = "1", clientSideOnly = true)
public final class MeterSmoke {
    private boolean started;
    private long start;
    private Robot input;
    private int state;
    private long next;

    @Mod.EventHandler public void init(FMLInitializationEvent event) {
        if (!Boolean.getBoolean("terrain.isolatedTest")) throw new AssertionError("Expected isolated client");
        if (!Loader.isModLoaded("framemeter")) throw new AssertionError("Frame Meter was not loaded");
        MinecraftForge.EVENT_BUS.register(this);
    }

    @SubscribeEvent public void tick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || state == 10) return;
        Minecraft mc = Minecraft.func_71410_x();
        if (!started && mc.field_71462_r instanceof GuiMainMenu) {
            started = true;
            mc.func_71371_a("Meter", "Meter",
                    new WorldSettings(4567123L, WorldSettings.GameType.CREATIVE, false, false, WorldType.field_77138_c));
            return;
        }
        if (mc.field_71441_e == null || (state != 9 && mc.field_71462_r != null)) return;
        long now = System.nanoTime();
        if (start == 0) {
            try { input = new Robot(); }
            catch (AWTException error) { throw new AssertionError(error); }
            // The private compositor has no physical seat. AWT/XTEST
            // still delivers real key events to the LWJGL client window.
            if (!mc.field_71415_G && !org.lwjgl.opengl.Display.isActive()) {
                System.out.println("NT_TEST simulating game focus on private display");
                mc.field_71415_G = true;
            }
            start = now;
            next = now + 2_000_000_000L;
        }
        if (now - start > 90_000_000_000L) throw new AssertionError("No frame captures, state " + state);
        if (now < next || (state != 9 && !mc.field_71415_G)) return;
        switch (state) {
            case 0: // Start and cancel during warmup.
            case 1:
            case 2: // Full timed recording.
            case 4: // Manual recording.
            case 5:
            case 7: // Interrupt with a menu.
                input.keyPress(KeyEvent.VK_F10);
                input.keyRelease(KeyEvent.VK_F10);
                System.out.println("NT_TEST pressed F10 at step " + state);
                next = now + (state == 4 || state == 7 ? 5_500_000_000L : 700_000_000L);
                break;
            case 8:
                mc.func_71385_j();
                next = now + 750_000_000L;
                break;
            default:
                File dir = new File(mc.field_71412_D, "logs/frame-meter");
                File[] files = dir.listFiles((base, name) -> name.endsWith(".json"));
                next = now + 200_000_000L;
                if (files == null || files.length != state / 3) return;
                if (state == 9) {
                    if (!(mc.field_71462_r instanceof GuiIngameMenu))
                        throw new AssertionError("Pause screen did not open");
                    mc.func_71403_a(null);
                    System.out.println("NT_TEST PASS F10 timer, manual, warmup cancel and pause menu");
                    mc.func_71400_g();
                }
        }
        state++;
    }
}
