package terrain.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.util.ChatComponentText;
import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.client.event.GuiOpenEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.client.registry.ClientRegistry;
import net.minecraftforge.fml.client.config.GuiMessageDialog;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.InputEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.GLContext;
import terrain.launch.OptiFineSupport;

@Mod(modid = "cesium", name = "Cesium", version = "0.1.0",
     clientSideOnly = true, acceptedMinecraftVersions = "[1.8.9]", acceptableRemoteVersions = "*")
public final class Cesium {
    static boolean available, nativeCopy, multiDraw, listInstalled, buffersInstalled;
    static boolean enabled = true;
    static boolean indirect;
    static boolean quads = Boolean.getBoolean("cesium.quads");
    static boolean ordered = !Boolean.getBoolean("cesium.noTranslucent");
    static boolean cull = !Boolean.getBoolean("cesium.noCull");
    static int meshQuads, skippedQuads;
    static long submitNanos, setupNanos;
    static int batched, vanilla, groups;
    private final FrameTimes frames = new FrameTimes();
    private KeyBinding toggle;
    private String unavailable;

    @Mod.EventHandler public void init(FMLInitializationEvent event) {
        if (Boolean.getBoolean("cesium.disable")) unavailable = "disabled at startup";
        else if (OptiFineSupport.installed()) unavailable = OptiFineSupport.check();
        if (unavailable == null) enable();
        toggle = new KeyBinding("key.cesium.toggle", Keyboard.KEY_F9, "key.categories.misc");
        ClientRegistry.registerKeyBinding(toggle);
        ClientCommandHandler.instance.func_71560_a(new SpikeCommand());
        MinecraftForge.EVENT_BUS.register(this);
        System.out.println("[Cesium] " + (available ? backend() : unavailable));
    }

    private void enable() {
        if (!GLContext.getCapabilities().OpenGL15) unavailable = "requires OpenGL 1.5";
        else if (RegionCache.budget() == 0) unavailable = "cache disabled";
        else {
            nativeCopy = NativeBridge.load();
            multiDraw = nativeCopy && GLContext.getCapabilities().OpenGL32 && NativeBridge.initMultiDraw();
            indirect = GLContext.getCapabilities().OpenGL43 && Boolean.getBoolean("cesium.indirect");
            if (!multiDraw && !indirect) quads = true;
            if (quads) indirect = false;
            // M5 may store its GL vertices relative to a region. Section
            // batching is safe only once Vulkan has taken ownership and
            // switched the workers to section-relative coordinates.
            available = !OptiFineSupport.installed();
            if (!available) unavailable = "OptiFine on OpenGL";
        }
        if (nativeCopy && Boolean.getBoolean("cesium.vulkan"))
            terrain.vulkan.Vulkan.arm();
    }

    private boolean vboChecked;

    /**
     * Batching needs VBOs. Turn them on so nobody has to find the option.
     * Runs on the first client tick: Forge reloads options.txt after mod init.
     * The renderer picks the setting up when the next world loads.
     */
    @SubscribeEvent public void firstTick(TickEvent.ClientTickEvent event) {
        if (vboChecked || event.phase != TickEvent.Phase.START) return;
        vboChecked = true;
        if (!available && !terrain.vulkan.Vulkan.armed()) return;
        if (!OpenGlHelper.field_176083_O || Boolean.getBoolean("cesium.keepVboSetting")) return;
        net.minecraft.client.settings.GameSettings settings = Minecraft.func_71410_x().field_71474_y;
        if (!settings.field_178881_t) {
            settings.field_178881_t = true;
            System.out.println("[Cesium] Enabled Use VBOs");
        }
    }

    @SubscribeEvent public void screen(GuiOpenEvent event) {
        if (event.gui == null || !terrain.vulkan.Vulkan.active() || !OptiFineSupport.requested()) return;
        // Active display lists and framebuffers belong to Vulkan until shutdown.
        if ("net.optifine.shaders.gui.GuiShaders".equals(event.gui.getClass().getName())) {
            event.gui = new GuiMessageDialog(Minecraft.func_71410_x().field_71462_r, "OptiFine shaders",
                    new ChatComponentText("Shader packs require OpenGL. Restart with -Dcesium.vulkan=false "
                            + "to use the OptiFine shader menu."), "gui.done");
        }
    }

    private static String backend() {
        if (terrain.vulkan.Vulkan.active()) return "Vulkan";
        if (indirect) return "indirect multi-draw";
        if (quads) return (nativeCopy ? "JNI" : "Java") + " / quad multi-draw";
        return multiDraw ? "JNI multi-draw" : (nativeCopy ? "JNI copy" : "Java") + " / indexed";
    }

    static boolean active() {
        return enabled && available && listInstalled && buffersInstalled && OpenGlHelper.func_176075_f();
    }

    private String status() {
        if (!available) return unavailable;
        if (!enabled) return terrain.vulkan.Vulkan.active() ? "Vulkan (terrain batching off)" : "vanilla drawing";
        if (!OpenGlHelper.func_176075_f()) return "enable Use VBOs in Video Settings";
        if (!listInstalled || !buffersInstalled)
            return terrain.vulkan.Vulkan.active() ? "Vulkan (unbatched)" : "vanilla renderer active";
        return backend();
    }

    @SubscribeEvent public void key(InputEvent.KeyInputEvent event) {
        if (!toggle.func_151468_f()) return;
        Minecraft mc = Minecraft.func_71410_x();
        if (available && OpenGlHelper.func_176075_f()) enabled = !enabled;
        frames.reset();
        if (mc.field_71439_g != null)
            mc.field_71439_g.func_145747_a(new ChatComponentText("Cesium - " + status()));
    }

    @SubscribeEvent public void frame(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.START) return;
        if (!available && terrain.vulkan.Vulkan.active()) available = true;
        batched = vanilla = groups = meshQuads = skippedQuads = 0;
        submitNanos = setupNanos = 0;
        Minecraft mc = Minecraft.func_71410_x();
        if (mc.field_71441_e == null || mc.field_71462_r != null) frames.reset();
        else frames.start(System.nanoTime());
    }

    private String gpuTimes = "";
    private long nextTiming;

    @SubscribeEvent public void beginHud(RenderGameOverlayEvent.Pre event) {
        if (event.type == RenderGameOverlayEvent.ElementType.ALL) terrain.vulkan.Vulkan.stage(7);
    }

    @SubscribeEvent public void overlay(RenderGameOverlayEvent.Text event) {
        if (!Minecraft.func_71410_x().field_71474_y.field_74330_P) return;
        event.left.add("Cesium - " + status());
        if (available && OpenGlHelper.func_176075_f()) {
            event.left.add(batched + " sections / " + groups + " batches, " + vanilla
                    + " vanilla, " + ((RegionCache.bytes() + 1048575) >> 20) + " MiB");
            long now = System.nanoTime();
            event.left.add(frames.describe(now));
            if (now >= nextTiming) {
                nextTiming = now + 500_000_000L;
                gpuTimes = terrain.vulkan.Vulkan.timings();
            }
            if (!gpuTimes.isEmpty()) event.left.add(gpuTimes);
        }
    }

    @SubscribeEvent public void chunk(ChunkEvent event) {
        if (event.world.field_72995_K) {
            Visibility.chunksChanged();
            SkyBlend.clear();
        }
    }

    @SubscribeEvent public void unload(WorldEvent.Unload event) {
        if (!event.world.field_72995_K || !Minecraft.func_71410_x().func_152345_ab()) return;
        releaseCaches();
        frames.reset();
    }

    /** The old view grid can outlive the world renderer when VBOs are switched off. */
    public static void releaseCaches() {
        terrain.vulkan.Vulkan.clearItems();
        CloudBatch.clear();
        SkyBlend.clear();
        SectionSearch.clear();
        CameraFaces.clear();
        Visibility.clear();
        RegionCache.clear();
    }
}
