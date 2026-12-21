package terrain.client;

import com.sun.management.GarbageCollectionNotificationInfo;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import javax.management.NotificationEmitter;
import javax.management.openmbean.CompositeData;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.Teleporter;
import net.minecraft.world.WorldServer;

/**
 * Long recordings for frame-time tails. A short lap hides rare stalls, so
 * each scene here runs for tens of seconds and keeps every interval, each
 * collection the JVM reports and the bytes the client thread allocated.
 *
 * travel     Fly the real player around a circle so the integrated server
 *            streams new chunk columns and the client meshes and uploads
 *            them. Paced by wall time: both builds get the same chunk
 *            traffic per second.
 * hub        The crowded hub with the camera turning. Paced by frame.
 * concourse  The same crowd with players and camera moving.
 * switch     Dimension changes through the normal respawn packet, singly
 *            and three in a row, the shape a proxy sends on a server
 *            change. Every one runs Minecraft.loadWorld.
 */
final class Stutter {
    static final boolean ENABLED = Boolean.getBoolean("terrain.stutter");
    private static final boolean RETURN = Boolean.getBoolean("terrain.stutterReturn");
    private static final boolean FLIGHT_ONLY = Boolean.getBoolean("terrain.stutterFlightOnly");
    static final String[] SCENES = FLIGHT_ONLY ? new String[]{"travel"}
            : RETURN ? new String[]{"travel", "hub", "concourse", "switch", "return"}
            : new String[]{"travel", "hub", "concourse", "switch"};
    private static final int WARM = Integer.getInteger("terrain.stutterWarm", 768);
    private static final int FRAMES = Integer.getInteger("terrain.stutterFrames", 16384);
    private static final double TRAVEL_WARM = 5, TRAVEL = Integer.getInteger("terrain.stutterTravel", 45);
    private static final double SPEED = 20, RADIUS = 96;
    private static final int CYCLES = Integer.getInteger("terrain.stutterCycles", 3);
    private static final double NS = 1e-9;
    // Frame-time thresholds in milliseconds: one 144 Hz refresh, one 60 Hz
    // refresh, then stalls anyone would notice.
    private static final double[] LIMITS = {6.95, 16.7, 33.4, 50, 100};
    private static final int CAPACITY = 1 << 19;

    private static final class Collection {
        final String name, cause;
        final long ms, seen;
        Collection(String name, String cause, long ms, long seen) {
            this.name = name;
            this.cause = cause;
            this.ms = ms;
            this.seen = seen;
        }
    }

    private final long[] intervals = new long[CAPACITY];
    private final int[] allocated = new int[CAPACITY], worldUs = new int[CAPACITY], hudUs = new int[CAPACITY];
    private final byte[] collected = new byte[CAPACITY];
    private final List<Collection> collections = new ArrayList<>();
    private final List<GarbageCollectorMXBean> collectors = ManagementFactory.getGarbageCollectorMXBeans();
    private final MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
    private final com.sun.management.ThreadMXBean threads =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private final String client = System.getProperty("terrain.client", "forge");
    private final Hub hub = new Hub();
    private Control control;
    private Lobby lobby;
    private boolean running, measuring;
    private int scene = -1, frame, count, quiet, step, loads;
    private java.lang.reflect.Field fallbacks, terrainBytes;
    private long peakTerrain;
    private int fallbackFrames, peakFallbacks;
    private long before, began, bytesBefore, collectionsBefore, sceneStart, stepStart, peakHeap, worldReady;
    private double x, y, z, homeX, homeY, homeZ;
    private static final boolean TRACE_WORLDS = Boolean.getBoolean("terrain.stutterWorlds");
    private Entity camera;
    private volatile int arrivals;

    /** A client world replaced the previous one. Fired inside Minecraft.loadWorld's caller. */
    // Every client world this run has seen. One that is still reachable
    // after a change was not freed by the collections of that change.
    private final List<java.lang.ref.WeakReference<Object>> worlds = new ArrayList<>();

    void loaded(Object world) {
        arrivals++;
        synchronized (worlds) {
            worlds.add(new java.lang.ref.WeakReference<>(world));
        }
    }

    // The first world stays reachable through this harness's own camera.
    private int kept(Object current) {
        int kept = 0;
        synchronized (worlds) {
            for (int i = 1; i < worlds.size(); i++) {
                Object old = worlds.get(i).get();
                if (old != null && old != current) kept++;
            }
        }
        return kept;
    }

    private String alive() {
        StringBuilder alive = new StringBuilder();
        synchronized (worlds) {
            for (int i = 0; i < worlds.size(); i++) alive.append(worlds.get(i).get() == null ? '.' : (char) ('0' + i % 10));
        }
        return alive.toString();
    }


    Stutter() {
        for (GarbageCollectorMXBean bean : collectors) {
            if (!(bean instanceof NotificationEmitter)) continue;
            ((NotificationEmitter) bean).addNotificationListener((notification, unused) -> {
                if (!GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(notification.getType()))
                    return;
                GarbageCollectionNotificationInfo info =
                        GarbageCollectionNotificationInfo.from((CompositeData) notification.getUserData());
                synchronized (collections) {
                    collections.add(new Collection(info.getGcName(), info.getGcCause(),
                            info.getGcInfo().getDuration(), System.nanoTime()));
                }
                if (TRACE_WORLDS && old(info.getGcName()))
                    System.out.println("NT_TEST worlds after " + info.getGcCause() + " alive=" + alive());
            }, null, null);
        }
    }

    boolean running() { return running; }

    private long collectionCount() {
        long total = 0;
        for (GarbageCollectorMXBean bean : collectors) total += bean.getCollectionCount();
        return total;
    }

    void begin(Minecraft mc, Control control, Lobby lobby, double x, double y, double z) {
        // Read existing counters without linking the harness to a particular
        // Native Terrain build. A control run has no terrain cache.
        if ("modded".equals(client)) {
            try {
                Class<?> cache = Class.forName("terrain.client.RegionCache");
                terrainBytes = cache.getDeclaredField("allocated");
                terrainBytes.setAccessible(true);
                fallbacks = Class.forName("terrain.client.NativeTerrain").getDeclaredField("vanilla");
                System.out.println("NT_TEST terrain budget_mib="
                        + (((Number) cache.getDeclaredMethod("budget").invoke(null)).longValue() >> 20));
            } catch (ReflectiveOperationException | SecurityException unavailable) {
                fallbacks = null;
            }
        }
        this.control = control;
        this.lobby = lobby;
        this.x = x;
        this.y = y;
        this.z = z;
        running = true;
        // The journey is first person: the real player moves, so the
        // server streams chunks exactly as it does in play.
        homeX = mc.field_71439_g.field_70165_t;
        homeY = mc.field_71439_g.field_70163_u;
        homeZ = mc.field_71439_g.field_70161_v;
        camera = mc.func_175606_aa();
        fly(mc);
        next(mc);
    }

    private void fly(Minecraft mc) {
        EntityPlayerSP player = mc.field_71439_g;
        mc.func_175607_a(player);
        player.field_71075_bZ.field_75100_b = true;
        player.func_71016_p();
    }

    private void next(Minecraft mc) {
        scene++;
        frame = count = quiet = step = 0;
        measuring = false;
        began = sceneStart = System.nanoTime();
        peakHeap = 0;
        if (scene == 1) {
            y = 104;
            hub.setUp(mc, x, y, z);
            lobby.setUp(mc, x, y, z);
            lobby.add(mc, Hub.PLAYERS);
        }
        if (scene == 2) lobby.resetPositions();
        if (scene < 3 && scene > 0) crowd(mc);
    }

    private void start() {
        measuring = true;
        count = 0;
        sceneStart = before = System.nanoTime();
        peakTerrain = fallbackFrames = peakFallbacks = 0;
        bytesBefore = threads.getThreadAllocatedBytes(Thread.currentThread().getId());
        collectionsBefore = collectionCount();
    }

    private void record(long now, long start, long last) {
        long bytes = threads.getThreadAllocatedBytes(Thread.currentThread().getId());
        long seen = collectionCount();
        if (count < CAPACITY) {
            intervals[count] = now - before;
            allocated[count] = (int) Math.min(Integer.MAX_VALUE, bytes - bytesBefore);
            worldUs[count] = (int) Math.min(Integer.MAX_VALUE, Math.max(0, last - start) / 1000);
            hudUs[count] = (int) Math.min(Integer.MAX_VALUE, Math.max(0, now - Math.max(last, start)) / 1000);
            collected[count] = (byte) Math.min(100, seen - collectionsBefore);
            count++;
        }
        if ((count & 31) == 0) peakHeap = Math.max(peakHeap, memory.getHeapMemoryUsage().getUsed());
        if (fallbacks != null) {
            try {
                int draws = fallbacks.getInt(null);
                if (draws > 0) fallbackFrames++;
                peakFallbacks = Math.max(peakFallbacks, draws);
                peakTerrain = Math.max(peakTerrain, ((Number) terrainBytes.get(null)).longValue());
            } catch (IllegalAccessException unavailable) {
                fallbacks = null;
            }
        }
        before = now;
        bytesBefore = bytes;
        collectionsBefore = seen;
    }

    private static void place(Entity entity, double x, double y, double z, float yaw, float pitch) {
        entity.func_70080_a(x, y, z, yaw, pitch);
        entity.field_70142_S = entity.field_70169_q = x;
        entity.field_70137_T = entity.field_70167_r = y;
        entity.field_70136_U = entity.field_70166_s = z;
        entity.field_70126_B = yaw;
        entity.field_70127_C = pitch;
        entity.field_70159_w = entity.field_70181_x = entity.field_70179_y = 0;
    }

    private void crowd(Minecraft mc) {
        double phase = (frame % 384) * (2 * Math.PI / 384);
        boolean moving = scene == 2;
        Scene.pose(mc, x, y, z, moving ? 5 : 4, phase, 1);
        lobby.animate(phase, moving);
        hub.animate(frame);
    }

    private boolean settled(Minecraft mc) {
        String detail = mc.field_71438_f.func_72735_c();
        // The server does not always resend every column of the outer ring
        // after a long trip. Wait for the count to stop changing instead.
        int side = 2 * mc.field_71474_y.field_151451_c + 1;
        int columns = mc.field_71441_e.func_72863_F().func_73152_e();
        boolean idle = detail.matches(".*pC: *0+, pU: *0+,.*") && control.backlog(mc.field_71438_f) == 0
                && columns >= side * side * 9 / 10 && columns == loadedBefore;
        loadedBefore = columns;
        quiet = idle ? quiet + 1 : 0;
        if (++polls % 2000 == 0)
            System.out.println("NT_TEST settling " + detail + " loaded="
                    + mc.field_71441_e.func_72863_F().func_73152_e() + " rebuilds=" + control.backlog(mc.field_71438_f));
        if (polls > 120000) throw new AssertionError("NT_TEST chunks did not settle after the journey " + detail);
        return quiet >= 480;
    }

    private void transfer(Minecraft mc, final int... dimensions) {
        final MinecraftServer server = mc.func_71401_C();
        final double px = x, py = y, pz = z;
        final String name = mc.field_71439_g.func_70005_c_();
        server.func_152344_a(() -> {
            // Forge's overload takes the teleporter. It is absent from the
            // unpatched jar this harness compiles against.
            try {
                Object manager = server.func_71203_ab();
                java.lang.reflect.Method move = manager.getClass().getMethod("transferPlayerToDimension",
                        EntityPlayerMP.class, int.class, Teleporter.class);
                for (int dimension : dimensions) {
                    EntityPlayerMP player = server.func_71203_ab().func_152612_a(name);
                    WorldServer target = server.func_71218_a(dimension);
                    move.invoke(manager, player, dimension, new Teleporter(target) {
                        @Override public void func_180266_a(Entity entity, float yaw) {
                            entity.func_70012_b(px, py, pz, 22, 29);
                        }
                    });
                }
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("NT_TEST dimension change failed", failure);
            }
        });
    }

    /** Returns true after the last scene. Called at the end of every rendered frame. */
    boolean frame(Minecraft mc, long start, long last) {
        long now = System.nanoTime();
        if (measuring) record(now, start, last);
        else before = now;
        double elapsed = (now - began) * NS;
        if (scene == 0 || scene == 4) {
            if (mc.field_71441_e == null || mc.field_71439_g == null) return false;
            if (frame == -1) {
                // Back at the start. Let the outer ring load before the crowd arrives.
                if ((now - began) * NS > 2 && settled(mc)) next(mc);
                return false;
            }
            double angle = SPEED * elapsed / RADIUS;
            double px = x - RADIUS + RADIUS * Math.cos(angle), pz = z + RADIUS * Math.sin(angle);
            float yaw = (float) Math.toDegrees(Math.atan2(Math.sin(angle), Math.cos(angle)));
            place(mc.field_71439_g, px, y, pz, yaw, 24);
            if (scene == 4) {
                if (elapsed < TRAVEL) return false;
                report(mc);
                System.out.println("NT_TEST return kept_worlds=" + kept(mc.field_71441_e)
                        + " heap_mb=" + (memory.getHeapMemoryUsage().getUsed() >> 20));
                return true;
            }
            if (!measuring && elapsed >= TRAVEL_WARM) start();
            if (measuring && elapsed >= TRAVEL_WARM + TRAVEL) {
                report(mc);
                if (FLIGHT_ONLY) {
                    System.out.println("NT_TEST stutterFlightOnly");
                    return true;
                }
                frame = -1;
                began = now;
                quiet = 0;
                measuring = false;
                place(mc.field_71439_g, homeX, homeY, homeZ, 0, 0);
                mc.func_175607_a(camera);
                place(camera, x, y, z, 22, 29);
            }
            return false;
        }
        if (scene < 3) {
            frame++;
            if (frame == WARM) start();
            if (frame == WARM + FRAMES) {
                report(mc);
                next(mc);
                if (scene == 3) {
                    loads = arrivals;
                    requests = requests();
                    start();
                    stepStart = System.nanoTime();
                }
                return false;
            }
            crowd(mc);
            return false;
        }
        // Each step waits for the respawn packets, the new world and a quiet
        // spell in it before the next request.
        boolean ready = mc.field_71441_e != null && mc.field_71439_g != null && mc.field_71462_r == null;
        if (step > 0 && arrivals == loads && ready) {
            if (worldReady == 0) worldReady = now;
        } else worldReady = 0;
        // An odd count means the last request was the single change into the
        // other dimension. The triple that follows ends back in the overworld.
        boolean single = step % 2 == 0;
        double wait = step == 0 ? 1 : single ? 7 : 4;
        if (step == 0 ? (now - stepStart) * NS >= wait : worldReady != 0 && (now - worldReady) * NS >= wait) {
            if (step > 0) stall(now);
            if (step == 2 * CYCLES) {
                report(mc);
                if (!RETURN) return true;
                // Record the entire return flight, including its first frame,
                // so a delayed collection cannot hide in a second warmup.
                next(mc);
                fly(mc);
                start();
                return false;
            }
            int[] route = single ? new int[]{-1} : new int[]{0, -1, 0};
            loads += route.length;
            transfer(mc, route);
            step++;
            stepStart = now;
            worldReady = 0;
            stepFirst = count;
        }
        return false;
    }

    private int stepFirst, polls, loadedBefore;

    private void stall(long now) {
        long worst = 0, late = 0;
        for (int i = stepFirst; i < count; ++i) {
            worst = Math.max(worst, intervals[i]);
            if (intervals[i] > 50_000_000L) late += intervals[i];
        }
        long gcMs = 0;
        long[] after = requests();
        int explicit = 0, full = 0;
        synchronized (collections) {
            for (Collection c : collections) {
                if (c.seen < stepStart || c.seen > now) continue;
                gcMs += c.ms;
                if (old(c.name)) {
                    full++;
                    if ("System.gc()".equals(c.cause)) explicit++;
                }
            }
        }
        System.out.printf(Locale.ROOT, "NT_TEST world change %s index=%d loads=%d seconds=%.2f frames=%d worst_ms=%.1f "
                + "over50_total_ms=%.1f gc_ms=%d full=%d explicit=%d requested=%d skipped=%d automatic=%d "
                + "kept_worlds=%d heap_mb=%d%n", client,
                step, step % 2 == 1 ? 1 : 3, (now - stepStart) * NS, count - stepFirst, worst * 1e-6, late * 1e-6,
                gcMs, full, explicit, requests[0] < 0 ? -1 : after[0] - requests[0],
                requests[0] < 0 ? -1 : after[0] - requests[0] - (after[1] - requests[1]),
                requests.length < 3 || after.length < 3 ? 0 : after[2] - requests[2],
                kept(Minecraft.func_71410_x().field_71441_e),
                memory.getHeapMemoryUsage().getUsed() >> 20);
        requests = after;
    }

    private long[] requests = {-1, -1};

    // The mod counts the collections a world change asked for and the ones
    // it ran. A build without that policy has no such class.
    private static long[] requests() {
        try {
            return (long[]) Class.forName("terrain.client.WorldMemory").getMethod("counts").invoke(null);
        } catch (ReflectiveOperationException | LinkageError e) {
            return new long[] {-1, -1};
        }
    }

    private static boolean old(String collector) {
        return collector.contains("MarkSweep") || collector.contains("Old") || collector.contains("ConcurrentMark");
    }

    private void report(Minecraft mc) {
        long end = System.nanoTime();
        String name = SCENES[scene];
        int n = count;
        if (n == 0 || n == CAPACITY)
            throw new AssertionError("NT_TEST missing or truncated frame intervals for " + name);
        long total = 0, bytes = 0;
        int[] over = new int[LIMITS.length];
        for (int i = 0; i < n; ++i) {
            total += intervals[i];
            bytes += allocated[i];
            for (int k = 0; k < LIMITS.length; ++k) if (intervals[i] > LIMITS[k] * 1e6) over[k]++;
        }
        // The slowest frames, with what the client thread was doing in each.
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; ++i) order[i] = i;
        Arrays.sort(order, (a, b) -> Long.compare(intervals[b], intervals[a]));
        for (int k = 0; k < Math.min(24, n); ++k) {
            int i = order[k];
            if (intervals[i] < 4_000_000L) break;
            double ms = intervals[i] * 1e-6;
            System.out.printf(Locale.ROOT, "NT_TEST spike %s path=%s frame=%d at_s=%.2f ms=%.2f collections=%d "
                    + "world_ms=%.2f overlay_ms=%.2f between_ms=%.2f alloc_kb=%d%n", client, name, i,
                    offset(i) * NS, ms, collected[i], worldUs[i] * 1e-3, hudUs[i] * 1e-3,
                    ms - worldUs[i] * 1e-3 - hudUs[i] * 1e-3, allocated[i] >> 10);
        }
        int young = 0, full = 0, explicit = 0;
        long youngMs = 0, fullMs = 0;
        synchronized (collections) {
            for (Collection c : collections) {
                if (c.seen < sceneStart || c.seen > end) continue;
                if (old(c.name)) {
                    full++;
                    fullMs += c.ms;
                } else {
                    young++;
                    youngMs += c.ms;
                }
                if (old(c.name) && "System.gc()".equals(c.cause)) explicit++;
                if (c.ms >= 20 || old(c.name))
                    System.out.printf(Locale.ROOT, "NT_TEST collection %s path=%s at_s=%.2f collector=%s cause=%s ms=%d%n",
                            client, name, (c.seen - sceneStart) * NS, c.name.replace(' ', '_'),
                            c.cause.replace(' ', '_'), c.ms);
            }
        }
        long[] sorted = Arrays.copyOf(intervals, n);
        Arrays.sort(sorted);
        if (fallbacks != null)
            System.out.printf(Locale.ROOT, "NT_TEST terrain path=%s cache_peak_mib=%.2f fallback_frames=%d "
                    + "max_fallback_sections=%d%n", name, peakTerrain / 1048576.0, fallbackFrames, peakFallbacks);
        StringBuilder limits = new StringBuilder();
        for (int k = 0; k < LIMITS.length; ++k)
            limits.append(String.format(Locale.ROOT, " over_%s=%d", LIMITS[k] == (int) LIMITS[k]
                    ? String.valueOf((int) LIMITS[k]) : String.valueOf(LIMITS[k]), over[k]));
        System.out.printf(Locale.ROOT, "NT_TEST stutter %s scene=%s frames=%d seconds=%.2f avg_fps=%.1f p50_ms=%.3f "
                + "p95_ms=%.3f p99_ms=%.3f p999_ms=%.3f max_ms=%.2f%s young=%d young_ms=%d full=%d full_ms=%d "
                + "explicit=%d alloc_kb_frame=%.1f alloc_mb_s=%.1f peak_heap_mb=%d committed_mb=%d%n",
                client, name, n, total * NS, n / (total * NS), rank(sorted, .5), rank(sorted, .95), rank(sorted, .99),
                rank(sorted, .999), sorted[n - 1] * 1e-6, limits, young, youngMs, full, fullMs, explicit,
                bytes / 1024.0 / n, bytes / 1048576.0 / (total * NS), peakHeap >> 20,
                memory.getHeapMemoryUsage().getCommitted() >> 20);
        StringBuilder series = new StringBuilder(1 << 16);
        for (int part = 0; part * 8192 < n; ++part) {
            series.setLength(0);
            series.append("NT_TEST samples stutter=").append(name).append(" part=").append(part).append(" ns=");
            for (int i = part * 8192; i < Math.min(n, part * 8192 + 8192); ++i) {
                if (i > part * 8192) series.append(',');
                series.append(intervals[i]);
            }
            System.out.println(series);
        }
        measuring = false;
    }

    private long offset(int index) {
        long sum = 0;
        for (int i = 0; i <= index; ++i) sum += intervals[i];
        return sum;
    }

    private static double rank(long[] sorted, double fraction) {
        return sorted[Math.max(0, (int) Math.ceil(fraction * sorted.length) - 1)] * 1e-6;
    }
}
