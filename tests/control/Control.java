package terrain.client;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Field;
import java.nio.FloatBuffer;
import java.util.Set;
import java.util.Arrays;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.init.Blocks;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.entity.Entity;
import net.minecraft.entity.monster.EntityZombie;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.world.WorldServer;
import net.minecraftforge.fml.common.gameevent.PlayerEvent;
import net.minecraftforge.event.entity.EntityJoinWorldEvent;
import net.minecraft.util.BlockPos;
import net.minecraft.world.WorldSettings;
import net.minecraft.world.WorldType;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;

/** Same camera driver in two fresh JVMs. Compiles and runs with no renderer jar on the classpath. */
@Mod(modid = "terraincontrol", name = "Independent frame test", version = "1", clientSideOnly = true)
public final class Control {
    private static final boolean FIXED = Boolean.getBoolean("terrain.fixedEntities");
    private static final boolean LOBBY = Boolean.getBoolean("terrain.lobby");
    private static final boolean ISLANDS = Boolean.getBoolean("terrain.islands");
    private static final boolean HUB = Boolean.getBoolean("terrain.hub");
    private static final boolean STUTTER = Stutter.ENABLED;
    private static final boolean SCREENSHOTS = Boolean.getBoolean("terrain.screenshots");
    private static final boolean COMBINED = Boolean.getBoolean("nativeterrain.optifine");
    private static final int WIDTH = Integer.getInteger("terrain.width", 1280);
    private static final int HEIGHT = Integer.getInteger("terrain.height", 720);
    private static final int DISTANCE = Integer.getInteger("terrain.distance", 12);
    private static final String[] SCENES = STUTTER ? Stutter.SCENES : HUB ? new String[]{"hub", "concourse"} : LOBBY
            ? new String[]{"still", "turn", "flight", "ground", "match", "rush", "lobby", "plaza"}
            : FIXED ? new String[]{"still", "turn", "flight", "ground", "mobs"}
            : new String[]{"still", "turn", "flight", "ground"};
    private static final String DIR = System.getProperty("terrain.pair", "");
    private static final boolean PAIRED = !DIR.isEmpty(), FIRST = Boolean.getBoolean("terrain.first");
    private static final int WARM = 768, LAP = 384, SETTLE = 64;
    private static final int ROUNDS = 6, SAMPLES = PAIRED ? LAP * ROUNDS : 1536;
    private final long[] intervals = new long[SAMPLES];
    private final long[] world = new long[SAMPLES], hud = new long[SAMPLES], other = new long[SAMPLES];
    private final long[] clientCpu = new long[SAMPLES];
    private final ThreadMXBean threads = ManagementFactory.getThreadMXBean();
    private final String client = System.getProperty("terrain.client", "forge");
    private boolean started, placed, inspected;
    private int scene, frame, stable, chunks;
    private int query;
    private long before, start, last, cpuBefore;
    private double x, y, z;
    private final Lobby lobby = LOBBY ? new Lobby() : null;
    private final Hub hub = HUB ? new Hub() : null;
    private final Stutter stutter = STUTTER ? new Stutter() : null;

    @SubscribeEvent public void arrived(net.minecraftforge.event.world.WorldEvent.Load event) {
        if (STUTTER && event.world.field_72995_K) stutter.loaded(event.world);
    }

    // The hub reuses the turning and moving crowd cameras.
    private int role() { return HUB ? scene + 6 : scene; }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError("NT_TEST " + message);
    }

    @Mod.EventHandler public void init(FMLInitializationEvent event) {
        if (!Boolean.getBoolean("terrain.isolatedTest")) return;
        String renderer = GL11.glGetString(GL11.GL_RENDERER);
        System.out.println("NT_TEST renderer=" + renderer);
        String gl = renderer.toLowerCase(Locale.ROOT);
        require(gl.contains("zink") && !gl.contains("llvmpipe") && !gl.contains("lavapipe"), "No GPU");
        require("modded".equals(client) == Loader.isModLoaded("nativeterrain"), "Unexpected mod list");
        require((COMBINED || client.startsWith("optifine-")) == (getClass().getClassLoader()
                .getResource("optifine/OptiFineForgeTweaker.class") != null), "Unexpected OptiFine presence");
        MinecraftForge.EVENT_BUS.register(this);
    }

    // Only the disposable integrated test server receives this filter. Keep
    // the local player and add the exact same client-side subjects to each JVM.
    @SubscribeEvent public void spawning(EntityJoinWorldEvent event) {
        if (FIXED && !event.world.field_72995_K && !(event.entity instanceof EntityPlayer))
            event.setCanceled(true);
    }

    @SubscribeEvent public void prepare(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.player instanceof EntityPlayerMP)) return;
        EntityPlayerMP player = (EntityPlayerMP) event.player;
        WorldServer world = (WorldServer) player.field_70170_p;
        // Center the local player and camera on the same chunk in both
        // processes. Vanilla can randomize the player spawn by ten blocks.
        // Keep illumination identical even when the clients take different
        // amounts of real time to generate, upload and render the same map.
        world.func_82736_K().func_82764_b("doDaylightCycle", "false");
        world.func_72877_b(6000);
        BlockPos spawn = world.func_175694_M();
        int x = spawn.func_177958_n(), z = spawn.func_177952_p();
        world.func_73040_p().func_72695_c(player);
        if (ISLANDS) Islands.build(world, x, z);
        int y = world.func_175645_m(spawn).func_177956_o();
        player.func_70634_a(x + .25, y + .25, z + .25);
        world.func_73040_p().func_72683_a(player);
        // Generate the neighbors needed to finish lighting the outer edge
        // before either client starts its warm-up. This is never timed.
        int radius = DISTANCE + 2;
        for (int dx = -radius; dx <= radius; ++dx)
            for (int dz = -radius; dz <= radius; ++dz)
                world.func_72964_e((x >> 4) + dx, (z >> 4) + dz);
        for (int dx = -DISTANCE; dx <= DISTANCE; ++dx)
            for (int dz = -DISTANCE; dz <= DISTANCE; ++dz)
                world.func_72964_e((x >> 4) + dx, (z >> 4) + dz).func_150804_b(false);
        System.out.println("NT_TEST prepared local view " + x + "," + y + "," + z);
    }

    private void crowd(Minecraft mc) {
        y = 104;
        for (int i = 0; i < 100; i++) {
            EntityZombie zombie = new EntityZombie(mc.field_71441_e);
            double mx = x + (i % 10 - 4.5) * 1.4, my = y - 3, mz = z + 12 + i / 10 * 2;
            zombie.func_70080_a(mx, my, mz, 180, 0);
            zombie.field_70142_S = zombie.field_70169_q = mx;
            zombie.field_70137_T = zombie.field_70167_r = my;
            zombie.field_70136_U = zombie.field_70166_s = mz;
            zombie.field_70759_as = zombie.field_70761_aq = 180;
            mc.field_71441_e.func_73027_a(-1000 - i, zombie);
        }
    }

    @SubscribeEvent public void tick(TickEvent.ClientTickEvent event) {
        Minecraft mc = Minecraft.func_71410_x();
        if (started || event.phase != TickEvent.Phase.END || !(mc.field_71462_r instanceof GuiMainMenu)) return;
        started = true;
        require(OpenGlHelper.func_176075_f(), "VBO disabled");
        require(mc.field_71474_y.field_151451_c == DISTANCE && !mc.field_71474_y.field_74352_v
                && mc.field_71474_y.field_74347_j == LOBBY, "Video settings");
        if (Boolean.getBoolean("terrain.direct")) require(!OpenGlHelper.func_148822_b(), "FBO enabled");
        mc.field_71474_y.func_74303_b();
        System.out.println("NT_TEST settings client=" + client + " vbo=" + OpenGlHelper.func_176075_f()
                + " map=" + (ISLANDS ? "islands" : "forest")
                + " chunks=" + mc.field_71474_y.field_151451_c + " fancy=" + mc.field_71474_y.field_74347_j
                + " fov=" + mc.field_71474_y.field_74334_X + " gui=" + mc.field_71474_y.field_74335_Z
                + " particles=" + mc.field_71474_y.field_74362_aa + " clouds=" + mc.field_71474_y.field_74345_l
                + " mipmaps=" + mc.field_71474_y.field_151442_I + " ao=" + mc.field_71474_y.field_74348_k
                + " limit=" + mc.field_71474_y.field_74350_i + " fullscreen=" + Display.isFullscreen()
                + " mesa_glthread=" + System.getenv("mesa_glthread")
                + " vsync=" + mc.field_71474_y.field_74352_v
                + " fbo=" + OpenGlHelper.func_148822_b()
                + " processors=" + Runtime.getRuntime().availableProcessors());
        WorldSettings settings = new WorldSettings(4567123L, WorldSettings.GameType.CREATIVE, false, false,
                ISLANDS ? WorldType.field_77138_c : WorldType.field_77137_b);
        if (ISLANDS) settings.func_82750_a("3;minecraft:air;1;");
        mc.func_71371_a("Comparison", "Comparison", settings);
    }

    private long restores, waitForRestore;
    private boolean checkedSnapshot;
    private float savedFov, blockDepth;

    // Run only in the dual-render validation client. Require at least one
    // comparison on a real hit, then change projection and nearby geometry.
    private void testStill(Minecraft mc) {
        if (frame < 300 || frame > 541) return;
        long previous = restores;
        try {
            restores = (long) Class.forName("terrain.vulkan.Vulkan").getMethod("terrainRestores").invoke(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        boolean restored = restores > previous;
        if (frame > 300 && frame < 380 && restored && !checkedSnapshot) {
            FrameAudit.check("still-reused");
            checkedSnapshot = true;
        }
        if (frame == 505) {
            savedFov = mc.field_71474_y.field_74334_X;
            mc.field_71474_y.field_74334_X = 67;
        }
        if (frame == 506) {
            require(!restored, "Reused terrain at a different FOV");
            FrameAudit.check("still-zoom");
            mc.field_71474_y.field_74334_X = savedFov;
        }
        if (frame == 510 || frame == 526) {
            for (int dy = -3; dy <= 2; dy++) {
                for (int dx = -4; dx <= 1; dx++) {
                    BlockPos pos = new BlockPos(x + dx, y + dy, z + 4);
                    require(mc.field_71441_e.func_180501_a(pos,
                            (frame == 510 ? Blocks.field_150340_R : Blocks.field_150350_a).func_176223_P(), 2),
                            "Failed test wall change");
                }
            }
        }
        if (frame == 525 || frame == 541) {
            FrameAudit.check(frame == 525 ? "still-wall" : "still-removed");
            float depth = FrameAudit.depth(WIDTH, HEIGHT).get(WIDTH * (HEIGHT / 2) + WIDTH / 2);
            if (frame == 525) blockDepth = depth;
            else {
                require(depth > blockDepth + 0.002f, "Unchanged wall depth " + blockDepth + "/" + depth);
                System.out.println("NT_TEST wall depth=" + blockDepth + "/" + depth + " restores=" + restores);
            }
        }
    }

    @SubscribeEvent public void inspect(RenderWorldLastEvent event) {
        last = System.nanoTime();
        if (FrameAudit.DUAL && LOBBY && !HUB && scene == 0 && stable >= 240) testStill(Minecraft.func_71410_x());
        if (query != 0) {
            GL15.glEndQuery(GL30.GL_PRIMITIVES_GENERATED);
            int primitives = GL15.glGetQueryObjectui(query, GL15.GL_QUERY_RESULT);
            GL15.glDeleteQueries(query);
            query = 0;
            Minecraft mc = Minecraft.func_71410_x();
            int width = mc.field_71443_c, height = mc.field_71440_d;
            FloatBuffer depth = FrameAudit.depth(width, height);
            if (FrameAudit.DUAL) FrameAudit.check(SCENES[scene] + "-" + frame);
            int covered = 0;
            long checksum = 0;
            for (int at = 0; at < width * height; at++) {
                float d = depth.get(at);
                if (d < 1.0f) covered++;
                checksum += (long) ((1.0 - d) * 1e8);
            }
            Entity view = mc.func_175606_aa();
            System.out.printf(Locale.ROOT,
                    "NT_TEST workload path=%s phase=%d xyz=%.2f,%.2f,%.2f yaw=%.2f pitch=%.2f primitives=%d depth=%d sum=%d%n",
                    SCENES[scene], frame, view.field_70165_t, view.field_70163_u, view.field_70161_v,
                    view.field_70177_z, view.field_70125_A, primitives, covered, checksum);
            String entities = mc.field_71438_f.func_72723_d();
            System.out.println("NT_TEST subjects path=" + SCENES[scene] + " phase=" + frame + " " + entities);
            if ("modded".equals(client)) terrainCounters();
            if (FIXED && role() >= 4) {
                int visible = Integer.parseInt(entities.substring(entities.indexOf(':') + 1, entities.indexOf('/')).trim());
                int expected = HUB ? 400 : LOBBY ? (scene < 6 ? Lobby.SMALL : Lobby.CROWD) : 100;
                if (HUB) hub.report(mc);
                require(visible >= expected, "Crowd missing subjects " + entities);
            }
            require(covered > width * height / 50, "Incomplete depth coverage");
            if (FrameAudit.VULKAN && !FrameAudit.DUAL) require(primitives == 0, "Unexpected OpenGL world draws");
            else require(primitives > 10000, "Incomplete reference geometry");
        }
        if (!placed || inspected || stable < 240) return;
        inspected = true;
        System.out.println("NT_TEST worldFramebuffer=" + GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING)
                + " fogEnd=" + GL11.glGetFloat(GL11.GL_FOG_END)
                + " fogMode=" + GL11.glGetInteger(GL11.GL_FOG_MODE)
                + " depthBits=" + GL11.glGetInteger(GL11.GL_DEPTH_BITS));
        if ("modded".equals(client)) {
            try {
                Class<?> renderer = Class.forName("terrain.client.NativeTerrain");
                int batched = renderer.getDeclaredField("batched").getInt(null);
                if (COMBINED && Boolean.getBoolean("terrain.expectFallback")) {
                    require(!FrameAudit.VULKAN && batched == 0 && !renderer.getDeclaredField("available").getBoolean(null),
                            "OptiFine fallback mixed renderer paths");
                    require((Boolean) Class.forName("Config").getMethod("isShaders").invoke(null)
                            == Boolean.getBoolean("terrain.expectShader"), "Unexpected shader pack state");
                } else require(batched > 0, "No terrain batches");
                System.out.println("NT_TEST batched=" + batched + " groups="
                        + renderer.getDeclaredField("groups").getInt(null));
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        }
    }

    private void terrainCounters() {
        try {
            Class<?> renderer = Class.forName("terrain.client.NativeTerrain");
            Class<?> cache = Class.forName("terrain.client.RegionCache");
            Class<?> sky = Class.forName("terrain.client.SkyBlend");
            long recycled = Class.forName("terrain.client.SectionSearch").getDeclaredField("recycled").getLong(null);
            int walks = Class.forName("terrain.client.NativeWalk").getDeclaredField("total").getInt(null);
            int verified = Class.forName("terrain.client.NativeWalk").getDeclaredField("verified").getInt(null);
            long occupancy = (long) Class.forName("terrain.client.SectionOccupancy").getDeclaredMethod("epoch").invoke(null);
            long bulk = Class.forName("terrain.client.TerrainList").getDeclaredField("accepted").getLong(null);
            Class<?> table = Class.forName("terrain.client.LayerTable");
            long gathered = table.getDeclaredField("gathered").getLong(null);
            long checked = table.getDeclaredField("checked").getLong(null);
            if (FrameAudit.DUAL && gathered != checked)
                throw new AssertionError("Unchecked native draw list " + gathered + "/" + checked);
            if (FrameAudit.VULKAN && !HUB && scene == 1 && COMBINED) {
                require(renderer.getDeclaredField("batched").getInt(null) > 0, "Missing M5 terrain batches");
                if (LOBBY) require(occupancy > 0, "Missing M5 entity notifications");
                if (!Boolean.getBoolean("nativeterrain.noM5Walk") && !Boolean.getBoolean("nativeterrain.noSearch")
                        && !Boolean.getBoolean("nativeterrain.noFrustum") && !Boolean.getBoolean("nativeterrain.javaWalk")) {
                    require(walks > 0, "Missing native M5 visibility queue");
                    if (FrameAudit.DUAL) {
                        require(verified > 0, "M5 comparison did not exercise the original queue");
                        if (!Boolean.getBoolean("nativeterrain.verifyWalk"))
                            require(Class.forName("terrain.client.M5Queue").getDeclaredField("applied").getInt(null) > 0,
                                    "M5 image audit missed the native queue");
                    }
                    if (FrameAudit.DUAL && !Boolean.getBoolean("nativeterrain.noVisibility")
                            && !Boolean.getBoolean("nativeterrain.noBulk"))
                        require(bulk > 0, "Missing M5 terrain layer handoff");
                }
            }
            if (FrameAudit.VULKAN && !HUB && scene == 1 && !COMBINED && !Boolean.getBoolean("nativeterrain.noSearch")
                    && !Boolean.getBoolean("nativeterrain.noVisibility") && !Boolean.getBoolean("nativeterrain.disable")) {
                if (!Boolean.getBoolean("nativeterrain.javaWalk") && !Boolean.getBoolean("nativeterrain.noFrustum"))
                    require(walks > 0 && (!FrameAudit.DUAL || verified > 0), "No native section walks");
                if (!Boolean.getBoolean("nativeterrain.freshLists")) require(recycled > 0, "No section list reuse");
                if (LOBBY) require(occupancy > 0, "No entity index notifications");
                if (!Boolean.getBoolean("nativeterrain.noBulk")) require(bulk > 0, "No bulk layer draws");
            }
            System.out.println("NT_TEST terrain path=" + SCENES[scene] + " phase=" + frame
                    + " sky=" + sky.getDeclaredField("hits").getInt(null) + "/"
                    + sky.getDeclaredField("misses").getInt(null)
                    + " recycled=" + recycled + " walks=" + walks
                    + " verified=" + verified
                    + " occupancy=" + occupancy
                    + " bulk=" + bulk + " gathered=" + gathered + " checked=" + checked
                    + " pagesBytes=" + cache.getDeclaredMethod("bytes").invoke(null)
                    + " budget=" + cache.getDeclaredMethod("budget").invoke(null)
                    + " quads=" + renderer.getDeclaredField("meshQuads").getInt(null)
                    + " skipped=" + renderer.getDeclaredField("skippedQuads").getInt(null)
                    + " batched=" + renderer.getDeclaredField("batched").getInt(null)
                    + " fallback=" + renderer.getDeclaredField("vanilla").getInt(null)
                    + " groups=" + renderer.getDeclaredField("groups").getInt(null));
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private void position(Minecraft mc) {
        int t = PAIRED && frame >= WARM ? (frame - WARM) % (LAP + SETTLE) - SETTLE : frame;
        double phase = (t % LAP) * (2 * Math.PI / LAP);
        boolean running = LOBBY && (role() == 5 || role() == 7);
        Scene.pose(mc, x, y, z, running ? 5 : Math.min(role(), 4), phase, 1);
        if (LOBBY && role() >= 4) lobby.animate(phase, running);
        if (HUB) hub.animate(frame);
    }

    private void signal(String name) {
        try {
            require(new File(DIR, scene + "-" + name).createNewFile(), "Duplicate turn " + name);
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    private void await(String name) {
        File flag = new File(DIR, scene + "-" + name), abort = new File(DIR, "abort");
        long end = System.nanoTime() + 150_000_000_000L;
        while (!flag.exists()) {
            require(!abort.exists() && System.nanoTime() < end, "Peer stopped before " + name);
            try {
                Thread.sleep(5);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AssertionError(failure);
            }
        }
    }

    // Drain outstanding work, then alternate complete laps in ABBA order. A
    // paused client cannot submit another frame until its peer hands over.
    private void turn(int round) {
        GL11.glFinish();
        if (FrameAudit.VULKAN) {
            try {
                Class.forName("terrain.vulkan.Vulkan").getMethod("drain").invoke(null);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError("Vulkan queue did not drain", e);
            }
        }
        if (round == 0) {
            signal("ready-" + FIRST);
            await("ready-" + !FIRST);
        } else {
            int previous = round - 1;
            boolean wentFirst = FIRST == (previous % 2 == 0);
            long elapsed = 0;
            for (int i = previous * LAP; i < round * LAP; i++) elapsed += intervals[i];
            System.out.printf(Locale.ROOT, "NT_TEST lap %s path=%s index=%d first=%b ns=%d%n",
                    client, SCENES[scene], previous, wentFirst, elapsed);
            signal("done-" + previous + "-" + FIRST);
            await("done-" + previous + "-" + !FIRST);
        }
        if (round < ROUNDS && FIRST != (round % 2 == 0)) await("done-" + round + "-" + !FIRST);
    }

    private void report() {
        // Emit raw intervals only after the last timed lap and its GPU drain.
        // A reader can reproduce percentiles across multiple complete trials.
        if (PAIRED) {
            StringBuilder series = new StringBuilder(4096);
            for (int round = 0; round < ROUNDS; ++round) {
                series.setLength(0);
                series.append("NT_TEST samples path=").append(SCENES[scene]).append(" lap=").append(round).append(" ns=");
                for (int i = 0; i < LAP; ++i) {
                    if (i > 0) series.append(',');
                    series.append(intervals[round * LAP + i]);
                }
                System.out.println(series);
            }
        }
        long total = 0;
        for (long interval : intervals) total += interval;
        Arrays.sort(intervals);
        System.out.printf(Locale.ROOT,
                "NT_TEST %s scene=%s frames=%d avg_fps=%.2f p50_ms=%.3f p99_ms=%.3f%n",
                client, SCENES[scene], SAMPLES, SAMPLES * 1e9 / total,
                intervals[(SAMPLES - 1) / 2] * 1e-6, intervals[(99 * SAMPLES - 1) / 100] * 1e-6);
        System.out.printf(Locale.ROOT,
                "NT_TEST median_us %s path=%s world=%.2f overlay=%.2f between=%.2f client_cpu=%.2f%n",
                client, SCENES[scene], median(world), median(hud), median(other), median(clientCpu));
        if ("modded".equals(client) && Boolean.getBoolean("nativeterrain.timings")) {
            try {
                Object info = Class.forName("terrain.vulkan.Vulkan").getMethod("timings").invoke(null);
                System.out.println("NT_TEST GPU path=" + SCENES[scene] + " " + info);
                Object detail = Class.forName("terrain.vulkan.Vulkan").getMethod("stages").invoke(null);
                System.out.println("NT_TEST GPU_stages path=" + SCENES[scene] + " " + detail);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        }
    }

    private static double median(long[] data) {
        Arrays.sort(data);
        return data[(data.length - 1) / 2] * 0.001;
    }

    private void sample(int index, long now, long cpu) {
        intervals[index] = now - before;
        world[index] = last - start;
        hud[index] = now - last;
        other[index] = start - before;
        clientCpu[index] = cpu - cpuBefore;
    }

    // The dispatcher can be idle while the renderer has thousands of
    // unscheduled rebuilds in its own set. Check both before warm-up.
    private Field rebuilds;
    int backlog(RenderGlobal renderer) {
        try {
            if (rebuilds == null) {
                rebuilds = RenderGlobal.class.getDeclaredField("field_175009_l");
                rebuilds.setAccessible(true);
            }
            return ((Set<?>) rebuilds.get(renderer)).size();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Could not check section backlog", e);
        }
    }

    @SubscribeEvent public void render(TickEvent.RenderTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            // Inspect two already settled views in the discarded warm-up.
            if (placed && scene < SCENES.length && stable >= 240 && (frame == 384 || frame == 480)
                    && query == 0) {
                query = GL15.glGenQueries();
                GL15.glBeginQuery(GL30.GL_PRIMITIVES_GENERATED, query);
            }
            start = System.nanoTime();
            return;
        }
        if (event.phase != TickEvent.Phase.END || !started || scene == SCENES.length) return;
        Minecraft mc = Minecraft.func_71410_x();
        if (STUTTER && stutter.running()) {
            if (!stutter.frame(mc, start, last)) return;
            scene = SCENES.length;
            require(GL11.glGetError() == GL11.GL_NO_ERROR, "GL error");
            mc.func_71403_a(null);
            System.out.println("NT_TEST PASS");
            mc.func_71400_g();
            return;
        }
        if (mc.field_71441_e == null || mc.field_71439_g == null || mc.field_71462_r != null) return;
        if (!placed) {
            BlockPos spawn = mc.field_71441_e.func_175694_M();
            if (mc.field_71441_e.func_175645_m(spawn).func_177956_o() < 1) return;
            Scene.view(mc);
            Entity view = mc.func_175606_aa();
            x = view.field_70165_t;
            y = view.field_70163_u;
            z = view.field_70161_v;
            placed = true;
            return;
        }
        if (stable < 240) {
            if (++frame % 20 != 0) return;
            String detail = mc.field_71438_f.func_72735_c();
            int visible = Integer.parseInt(detail.substring(detail.indexOf(':') + 1, detail.indexOf('/')).trim());
            boolean idle = detail.matches(".*pC: *0+, pU: *0+,.*");
            int loaded = mc.field_71441_e.func_72863_F().func_73152_e();
            // A quiet render queue alone is not sufficient while the integrated
            // server is still sending the outer ring of chunks.
            int side = 2 * DISTANCE + 1;
            int work = backlog(mc.field_71438_f);
            long time = mc.field_71441_e.func_72820_D();
            detail += " loaded=" + loaded + " rebuilds=" + work + " time=" + time;
            int minimum = ISLANDS ? 20 : COMBINED || client.startsWith("optifine-") ? 390 : 440;
            stable = loaded >= side * side && visible >= minimum
                    && visible == chunks && idle && work == 0 && time == 6000
                    && !mc.field_71441_e.func_82736_K().func_82766_b("doDaylightCycle") ? stable + 20 : 0;
            require(frame < 40000, "Chunks did not settle " + detail);
            chunks = visible;
            if (frame % 1000 == 0) System.out.println("NT_TEST settling " + detail);
            if (stable < 240) return;
            require(!mc.func_147107_h(), "Frame cap enabled");
            require(mc.field_71443_c == WIDTH && mc.field_71440_d == HEIGHT, "Wrong resolution");
            require(Display.isFullscreen() == LOBBY, "Unexpected fullscreen mode");
            System.out.println("NT_TEST ready " + detail + " resolution=" + WIDTH + "x" + HEIGHT);
            frame = 0;
            if (STUTTER) {
                stutter.begin(mc, this, lobby, x, y, z);
                return;
            }
            if (HUB) {
                y = 104;
                hub.setUp(mc, x, y, z);
                lobby.setUp(mc, x, y, z);
                lobby.add(mc, Hub.PLAYERS);
            }
            position(mc);
            return;
        }

        // In the comparison client the smoothed fog color can keep changing
        // past frame 380. Hold this unmeasured pose until we compare an actual
        // restore. Never alter the warm-up or pacing in the timed clients.
        if (FrameAudit.DUAL && LOBBY && !HUB && scene == 0 && frame == 370 && !checkedSnapshot) {
            if (waitForRestore == 0) waitForRestore = System.nanoTime();
            require(System.nanoTime() - waitForRestore < 30_000_000_000L, "No stationary terrain hit");
            return;
        }

        if (FrameAudit.DUAL && LOBBY && !HUB && scene == 4 && frame == 432) lobby.changeLabels();
        if (FrameAudit.DUAL && LOBBY && !HUB && scene == 6 && frame >= 396 && frame <= 462 && frame % 6 == 0)
            lobby.evictLabels(frame);
        boolean playerChecks = FrameAudit.DUAL && LOBBY && !HUB && (scene == 4 || scene == 6);
        if (playerChecks && frame == 496)
            FrameAudit.check(SCENES[scene] + "-hud");
        if (playerChecks) {
            if (frame == 500) lobby.appearance(true);
            if (frame == 502) {
                FrameAudit.check(SCENES[scene] + "-players");
                lobby.appearance(false);
            }
            if (frame == 504) FrameAudit.check(SCENES[scene] + "-restored");
        }
        if (SCREENSHOTS && (frame == 384 || frame == 480))
            FrameAudit.screenshot(SCENES[scene] + "-" + frame, WIDTH, HEIGHT);
        long now = System.nanoTime(), cpu = threads.getCurrentThreadCpuTime();
        int offset = frame - WARM;
        if (!PAIRED && offset >= 0) sample(offset, now, cpu);
        if (PAIRED && offset >= 0 && offset % (LAP + SETTLE) >= SETTLE) {
            int round = offset / (LAP + SETTLE);
            sample(offset - SETTLE * (round + 1), now, cpu);
        }
        before = now;
        cpuBefore = cpu;
        frame++;
        if (PAIRED && frame >= WARM && (frame - WARM) % (LAP + SETTLE) == 0)
            turn((frame - WARM) / (LAP + SETTLE));
        if (frame == (SCREENSHOTS ? 512 : WARM + SAMPLES + (PAIRED ? ROUNDS * SETTLE : 0))) {
            require(GL11.glGetError() == GL11.GL_NO_ERROR, "GL error");
            if (!SCREENSHOTS) report();
            frame = 0;
            if (++scene == SCENES.length) {
                mc.func_71403_a(null);
                System.out.println("NT_TEST PASS");
                mc.func_71400_g();
                return;
            }
            if (HUB) {
                lobby.resetPositions();
            } else if (LOBBY && scene == 4) {
                y = 104;
                lobby.setUp(mc, x, y, z);
            } else if (scene == 4) crowd(mc);
            if (LOBBY && !HUB && scene == 6) {
                lobby.resetPositions();
                lobby.add(mc, Lobby.CROWD);
            }
            if (!HUB && scene == 3) {
                BlockPos spawn = mc.field_71441_e.func_175694_M();
                y = mc.field_71441_e.func_175645_m(spawn).func_177956_o() + 0.25;
                require(y > 1, "Ground camera inside void");
                System.out.println("NT_TEST groundY=" + y);
            }
        }
        position(mc);
    }
}
