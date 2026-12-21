package terrain.client;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import net.minecraft.client.Minecraft;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.Util;
import org.apache.logging.log4j.Logger;

/**
 * Toggleable, zero-overhead-when-off 1-second worst-frame spike profiler.
 *
 * <p>When disabled ({@link #enabled} == false), every per-phase bytecode hook
 * performs a single non-volatile boolean check and returns immediately without
 * touching {@link System#nanoTime()}, volatile memory, or the heap. Buffers and
 * the background log writer thread are allocated lazily on first enable.
 */
public final class SpikeProf {
    public static final int DEFAULT_SECONDS = 30;

    /** Non-volatile Client-thread fast-path flag polled by every phase hook. */
    public static boolean enabled;

    private static final int BUF_CAP = 4096;
    private static final int BUF_MASK = BUF_CAP - 1;
    private static final int OPTIFINE_WINDOW = 238;
    private static final int TOP_K = 5;
    private static final long ONE_SEC_NS = 1_000_000_000L;
    private static final long GC_POLL_THRESHOLD_NS = 3_000_000L;
    private static final long SLOW_PKT_THRESHOLD_NS = 2_000_000L;
    private static final int FLUSH_EVERY_SECONDS = 5;

    // Histogram:
    //   [0..1999]   : 0.00 ms .. 19.99 ms at 10 us resolution
    //   [2000..2999]: 20.0 ms .. 119.9 ms at 100 us resolution
    //   [3000..3999]: 120 ms  .. 1119 ms  at 1.0 ms resolution
    //   [4000..4095]: 1120 ms .. 2070 ms+ at 10 ms resolution
    private static final int HIST_SIZE = 4096;

    // Cross-thread control state (polled once per frame in frameStart).
    private static volatile boolean requested = Boolean.getBoolean("nativeterrain.spikeLog");
    private static volatile int requestedSeconds = Math.max(0, Integer.getInteger("nativeterrain.spikeSeconds", 0));
    private static volatile long requestedEpoch = requested ? 1L : 0L;
    private static long activeEpoch;

    // Lazily allocated circular buffers (never allocated if never enabled).
    private static boolean allocated;
    private static long[] bufFrameNs;
    private static long[] bufPacketsNs;
    private static long[] bufTickNs;
    private static int[] bufTickCount;
    private static long[] bufSetupNs;
    private static long[] bufUploadNs;
    private static long[] bufTerrainNs;
    private static long[] bufEntitiesNs;
    private static long[] bufHudNs;
    private static long[] bufPresentNs;
    private static long[] bufOtherNs;
    private static int[] bufGcCount;
    private static int[] bufGcMs;
    private static long[] bufEntCullNs;
    private static long[] bufFlushNs;
    private static int[] bufFlushCount;
    private static long[] bufTexNs;
    private static int[] bufPktCount;
    private static long[] bufMaxPktNs;
    private static Class<?>[] bufSlowestPkt;
    private static int[] hist;

    // Top-K worst frames across the entire session (sorted descending by frameNs).
    private static long[] topFrameNs;
    private static long[] topPacketsNs;
    private static long[] topTickNs;
    private static int[] topTickCount;
    private static long[] topSetupNs;
    private static long[] topUploadNs;
    private static long[] topTerrainNs;
    private static long[] topEntitiesNs;
    private static long[] topHudNs;
    private static long[] topPresentNs;
    private static long[] topOtherNs;
    private static int[] topGcCount;
    private static int[] topGcMs;
    private static long[] topEntCullNs;
    private static long[] topFlushNs;
    private static int[] topFlushCount;
    private static long[] topTexNs;
    private static int[] topPktCount;
    private static long[] topMaxPktNs;
    private static Class<?>[] topSlowestPkt;
    private static int[] topSecond;
    private static int topCount;

    // Lazily resolved task-unwrapping MethodHandles (zero allocation, never resolved unless enabled).
    private static MethodHandle futureCallableGetter;
    private static Class<?> runnableAdapterClass;
    private static MethodHandle adapterTaskGetter;
    private static Class<?> packetRunnableClass;
    private static MethodHandle packetFieldGetter;

    // Cached GC beans array (lazily populated on first enable, zero-alloc iteration).
    private static GarbageCollectorMXBean[] gcBeans;
    private static long lastGcCount;
    private static long lastGcTimeMs;

    // Per-frame phase accumulators & nesting depths (Client thread only).
    private static long packetsStart, tickStart, setupStart, uploadStart;
    private static long terrainStart, entitiesStart, hudStart, presentStart;
    private static int packetsDepth, tickDepth, setupDepth, uploadDepth;
    private static int terrainDepth, entitiesDepth, hudDepth, presentDepth;
    private static long curPacketsNs, curTickNs, curSetupNs, curUploadNs;
    private static long curTerrainNs, curEntitiesNs, curHudNs, curPresentNs;
    private static long curEntCullNs, curFlushNs, curTexNs, curMaxPktNs;
    private static int curTickCount, curFlushCount, curPktCount;
    private static Class<?> curSlowestPkt;

    // Session & 1-second window state (Client thread only).
    private static int bufWrite;
    private static int bufCount;
    private static long totalFrames;
    private static long totalFrameNs;
    private static long sessionElapsedNs;
    private static long sessionLimitNs;
    private static int sessionDurationSec;
    private static long totalGcCount;
    private static long totalGcMs;
    private static int windowIndex;
    private static long windowElapsedNs;
    private static int winFrames;
    private static long winTotalNs;
    private static long winWorstNs;
    private static long winPacketsNs, winTickNs, winSetupNs, winUploadNs;
    private static long winTerrainNs, winEntitiesNs, winHudNs, winPresentNs, winOtherNs;
    private static long winEntCullNs, winFlushNs, winTexNs, winMaxPktNs;
    private static int winWorstTicks, winWorstGcCount, winWorstGcMs;
    private static int winFlushCount, winPktCount;
    private static Class<?> winSlowestPkt;
    private static int winGcCount, winGcMs;

    // Buffered log text (Client thread only, handed off asynchronously every 5 s / stop).
    private static StringBuilder pendingLog;
    private static int pendingSeconds;
    private static boolean shutdownHookRegistered;

    // Async daemon file writer (lazily started on first flush).
    private static final Object LOG_LOCK = new Object();
    private static ArrayDeque<String> writeQueue;
    private static int inFlightWrites;
    private static boolean writerStarted;
    private static volatile File logDirOverride;

    interface ChatSink {
        void send(String[] lines);
    }

    private static volatile ChatSink chatSinkOverride;

    private SpikeProf() {}

    // ---- Bytecode hook entry points ----

    /** Called at the entry of Minecraft.func_71411_J (runGameLoop). */
    public static void frameStart() {
        boolean want = requested;
        if (!want && !enabled) return;
        if (want) {
            long epoch = requestedEpoch;
            if (!enabled) {
                beginSession(epoch, requestedSeconds);
            } else if (activeEpoch != epoch) {
                finishSession(false);
                beginSession(epoch, requestedSeconds);
            }
        } else {
            finishSession(false);
            return;
        }
        resetCurrentFrame();
    }

    /**
     * Called directly before FrameTimer.func_181747_a(J)V inside Minecraft.func_71411_J.
     * Receives and returns the exact frame duration passed to Minecraft's FrameTimer.
     */
    public static long frameEnd(long frameNs) {
        if (!enabled) return frameNs;
        recordFrame(frameNs, curPacketsNs, curTickNs, curTickCount, curSetupNs, curUploadNs,
                curTerrainNs, curEntitiesNs, curHudNs, curPresentNs,
                curEntCullNs, curFlushNs, curFlushCount, curTexNs,
                curPktCount, curMaxPktNs, curSlowestPkt);
        return frameNs;
    }

    /**
     * Replacement for {@code Util.func_181617_a(FutureTask, Logger)} inside
     * {@code Minecraft.func_71411_J}'s scheduledExecutables loop.
     */
    public static Object runScheduledTask(FutureTask<?> task, Logger logger) {
        if (!enabled) {
            return Util.func_181617_a(task, logger);
        }
        Object callable = readFutureCallable(task);
        long t0 = System.nanoTime();
        try {
            return Util.func_181617_a(task, logger);
        } finally {
            recordScheduledTask(System.nanoTime() - t0, callable, task);
        }
    }

    static void recordScheduledTask(long dt, Object callable, Object fallbackTask) {
        if (!enabled) return;
        if (dt < 0L) dt = 0L;
        curPktCount++;
        if (dt > curMaxPktNs) {
            curMaxPktNs = dt;
            curSlowestPkt = dt > SLOW_PKT_THRESHOLD_NS ? unwrapTaskClass(callable, fallbackTask) : null;
        }
    }

    public static void recordEntityCull(long ns) {
        if (!enabled) return;
        if (ns > 0L) curEntCullNs += ns;
    }

    public static void recordFlush(long ns) {
        if (!enabled) return;
        curFlushCount++;
        if (ns > 0L) curFlushNs += ns;
    }

    public static void recordTex(long ns) {
        if (!enabled) return;
        if (ns > 0L) curTexNs += ns;
    }

    public static void beginPackets() {
        if (!enabled) return;
        if (++packetsDepth == 1) packetsStart = System.nanoTime();
    }

    public static void endPackets() {
        if (!enabled) return;
        if (packetsDepth > 0 && --packetsDepth == 0) curPacketsNs += System.nanoTime() - packetsStart;
    }

    public static void beginTick() {
        if (!enabled) return;
        if (++tickDepth == 1) {
            tickStart = System.nanoTime();
            curTickCount++;
        }
    }

    public static void endTick() {
        if (!enabled) return;
        if (tickDepth > 0 && --tickDepth == 0) curTickNs += System.nanoTime() - tickStart;
    }

    public static void beginSetup() {
        if (!enabled) return;
        if (++setupDepth == 1) setupStart = System.nanoTime();
    }

    public static void endSetup() {
        if (!enabled) return;
        if (setupDepth > 0 && --setupDepth == 0) curSetupNs += System.nanoTime() - setupStart;
    }

    public static void beginUpload() {
        if (!enabled) return;
        if (++uploadDepth == 1) uploadStart = System.nanoTime();
    }

    public static void endUpload() {
        if (!enabled) return;
        if (uploadDepth > 0 && --uploadDepth == 0) curUploadNs += System.nanoTime() - uploadStart;
    }

    public static void beginTerrain() {
        if (!enabled) return;
        if (++terrainDepth == 1) terrainStart = System.nanoTime();
    }

    public static void endTerrain() {
        if (!enabled) return;
        if (terrainDepth > 0 && --terrainDepth == 0) curTerrainNs += System.nanoTime() - terrainStart;
    }

    public static void beginEntities() {
        if (!enabled) return;
        if (++entitiesDepth == 1) entitiesStart = System.nanoTime();
    }

    public static void endEntities() {
        if (!enabled) return;
        if (entitiesDepth > 0 && --entitiesDepth == 0) curEntitiesNs += System.nanoTime() - entitiesStart;
    }

    public static void beginHud() {
        if (!enabled) return;
        if (++hudDepth == 1) hudStart = System.nanoTime();
    }

    public static void endHud() {
        if (!enabled) return;
        if (hudDepth > 0 && --hudDepth == 0) curHudNs += System.nanoTime() - hudStart;
    }

    public static void beginPresent() {
        if (!enabled) return;
        if (++presentDepth == 1) presentStart = System.nanoTime();
    }

    public static void endPresent() {
        if (!enabled) return;
        if (presentDepth > 0 && --presentDepth == 0) curPresentNs += System.nanoTime() - presentStart;
    }

    // ---- Command / lifecycle API ----

    public static boolean isActive() {
        return enabled || requested;
    }

    public static String[] start(int seconds) {
        if (seconds < 0) seconds = DEFAULT_SECONDS;
        requestedSeconds = seconds;
        requestedEpoch++;
        requested = true;
        String dur = seconds == 0 ? "manual off" : seconds + "s auto-off";
        return new String[] {
                "[NT Spikes] Recording ON (" + dur + ") -> " + logFile().getPath()
        };
    }

    /** Stops recording immediately (called from /ntspikes off on the Client thread). */
    public static String[] stop() {
        if (!enabled && !requested) {
            return new String[] {
                    "[NT Spikes] Profiler is OFF. Log: " + logFile().getPath()
            };
        }
        requested = false;
        if (enabled) {
            return finishSession(false);
        }
        return new String[] {
                "[NT Spikes] Recording cancelled before first frame."
        };
    }

    public static String[] toggle() {
        return isActive() ? stop() : start(DEFAULT_SECONDS);
    }

    public static String[] status() {
        String path = logFile().getPath();
        if (!enabled && !requested) {
            return new String[] {
                    "[NT Spikes] Status: OFF | Log: " + path
            };
        }
        if (!enabled) {
            String dur = requestedSeconds == 0 ? "manual off" : requestedSeconds + "s";
            return new String[] {
                    "[NT Spikes] Status: STARTING (" + dur + ") | Log: " + path
            };
        }
        double elapsedSec = sessionElapsedNs * 1e-9;
        String remaining;
        if (sessionLimitNs <= 0L) {
            remaining = "manual off";
        } else {
            double rem = Math.max(0.0, (sessionLimitNs - sessionElapsedNs) * 1e-9);
            remaining = String.format(Locale.ROOT, "%.1fs left", rem);
        }
        return new String[] {
                String.format(Locale.ROOT, "[NT Spikes] Status: ON (%.1fs elapsed, %s, %d frames) | Log: %s",
                        elapsedSec, remaining, totalFrames, path)
        };
    }

    public static File logFile() {
        File dir = logDirOverride;
        if (dir == null) {
            try {
                Minecraft mc = Minecraft.func_71410_x();
                if (mc != null && mc.field_71412_D != null) dir = new File(mc.field_71412_D, "logs");
            } catch (Throwable ignored) {
                // Headless unit test without Minecraft initialized.
            }
        }
        if (dir == null) dir = new File("logs");
        return new File(dir, "nt-spikes.log");
    }

    // ---- Internal recording logic ----

    private static void ensureAllocated() {
        if (allocated) return;
        bufFrameNs = new long[BUF_CAP];
        bufPacketsNs = new long[BUF_CAP];
        bufTickNs = new long[BUF_CAP];
        bufTickCount = new int[BUF_CAP];
        bufSetupNs = new long[BUF_CAP];
        bufUploadNs = new long[BUF_CAP];
        bufTerrainNs = new long[BUF_CAP];
        bufEntitiesNs = new long[BUF_CAP];
        bufHudNs = new long[BUF_CAP];
        bufPresentNs = new long[BUF_CAP];
        bufOtherNs = new long[BUF_CAP];
        bufGcCount = new int[BUF_CAP];
        bufGcMs = new int[BUF_CAP];
        bufEntCullNs = new long[BUF_CAP];
        bufFlushNs = new long[BUF_CAP];
        bufFlushCount = new int[BUF_CAP];
        bufTexNs = new long[BUF_CAP];
        bufPktCount = new int[BUF_CAP];
        bufMaxPktNs = new long[BUF_CAP];
        bufSlowestPkt = new Class<?>[BUF_CAP];
        hist = new int[HIST_SIZE];

        topFrameNs = new long[TOP_K];
        topPacketsNs = new long[TOP_K];
        topTickNs = new long[TOP_K];
        topTickCount = new int[TOP_K];
        topSetupNs = new long[TOP_K];
        topUploadNs = new long[TOP_K];
        topTerrainNs = new long[TOP_K];
        topEntitiesNs = new long[TOP_K];
        topHudNs = new long[TOP_K];
        topPresentNs = new long[TOP_K];
        topOtherNs = new long[TOP_K];
        topGcCount = new int[TOP_K];
        topGcMs = new int[TOP_K];
        topEntCullNs = new long[TOP_K];
        topFlushNs = new long[TOP_K];
        topFlushCount = new int[TOP_K];
        topTexNs = new long[TOP_K];
        topPktCount = new int[TOP_K];
        topMaxPktNs = new long[TOP_K];
        topSlowestPkt = new Class<?>[TOP_K];
        topSecond = new int[TOP_K];

        initTaskUnwrappers();

        List<GarbageCollectorMXBean> beans = ManagementFactory.getGarbageCollectorMXBeans();
        gcBeans = beans.toArray(new GarbageCollectorMXBean[beans.size()]);
        pendingLog = new StringBuilder(8192);
        allocated = true;

        if (!shutdownHookRegistered) {
            shutdownHookRegistered = true;
            try {
                Runtime.getRuntime().addShutdownHook(new Thread("NT-SpikeLog-Shutdown") {
                    @Override public void run() {
                        if (enabled) finishSession(false);
                        awaitFlush();
                    }
                });
            } catch (IllegalStateException ignored) {
                // JVM already shutting down.
            }
        }
    }

    private static void beginSession(long epoch, int seconds) {
        ensureAllocated();
        activeEpoch = epoch;
        sessionDurationSec = seconds;
        sessionLimitNs = seconds > 0 ? seconds * ONE_SEC_NS : 0L;
        bufWrite = 0;
        bufCount = 0;
        totalFrames = 0L;
        totalFrameNs = 0L;
        sessionElapsedNs = 0L;
        totalGcCount = 0L;
        totalGcMs = 0L;
        topCount = 0;
        for (int i = 0; i < TOP_K; i++) topFrameNs[i] = 0L;
        for (int i = 0; i < HIST_SIZE; i++) hist[i] = 0;
        windowIndex = 0;
        windowElapsedNs = 0L;
        resetWindow();
        resetCurrentFrame();
        snapshotGcBaseline();

        pendingLog.setLength(0);
        pendingSeconds = 0;
        String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date());
        pendingLog.append("=== Native Terrain Spike Session ")
                .append(stamp)
                .append(" (duration=")
                .append(seconds == 0 ? "manual" : seconds + "s")
                .append(") ===\n");
        enabled = true;
    }

    private static void initTaskUnwrappers() {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        try {
            Field f = FutureTask.class.getDeclaredField("callable");
            f.setAccessible(true);
            futureCallableGetter = lookup.unreflectGetter(f)
                    .asType(MethodType.methodType(Object.class, FutureTask.class));
        } catch (ReflectiveOperationException | SecurityException ignored) {
            futureCallableGetter = null;
        }
        try {
            Class<?> adapterCls = Class.forName("java.util.concurrent.Executors$RunnableAdapter");
            Field tf = adapterCls.getDeclaredField("task");
            tf.setAccessible(true);
            runnableAdapterClass = adapterCls;
            adapterTaskGetter = lookup.unreflectGetter(tf)
                    .asType(MethodType.methodType(Object.class, Object.class));
        } catch (ReflectiveOperationException | SecurityException ignored) {
            runnableAdapterClass = null;
            adapterTaskGetter = null;
        }
        try {
            Class<?> pktRunCls = Class.forName("net.minecraft.network.PacketThreadUtil$1", false,
                    SpikeProf.class.getClassLoader());
            Field pf = pktRunCls.getDeclaredField("field_180030_a");
            pf.setAccessible(true);
            packetRunnableClass = pktRunCls;
            packetFieldGetter = lookup.unreflectGetter(pf)
                    .asType(MethodType.methodType(Object.class, Object.class));
        } catch (ReflectiveOperationException | SecurityException ignored) {
            packetRunnableClass = null;
            packetFieldGetter = null;
        }
    }

    private static Object readFutureCallable(FutureTask<?> task) {
        if (task == null || futureCallableGetter == null) return null;
        try {
            return futureCallableGetter.invokeExact(task);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Class<?> unwrapTaskClass(Object callable, Object fallbackTask) {
        Object cur = callable != null ? callable : fallbackTask;
        if (cur == null) return null;
        if (runnableAdapterClass != null && runnableAdapterClass.isInstance(cur) && adapterTaskGetter != null) {
            try {
                Object inner = adapterTaskGetter.invokeExact(cur);
                if (inner != null) cur = inner;
            } catch (Throwable ignored) {
                // Keep outer object.
            }
        }
        if (packetRunnableClass != null && packetRunnableClass.isInstance(cur) && packetFieldGetter != null) {
            try {
                Object pkt = packetFieldGetter.invokeExact(cur);
                if (pkt != null) return pkt.getClass();
            } catch (Throwable ignored) {
                // Fall back to runnable class.
            }
        }
        return cur.getClass();
    }

    private static void resetCurrentFrame() {
        packetsDepth = tickDepth = setupDepth = uploadDepth = 0;
        terrainDepth = entitiesDepth = hudDepth = presentDepth = 0;
        curPacketsNs = curTickNs = curSetupNs = curUploadNs = 0L;
        curTerrainNs = curEntitiesNs = curHudNs = curPresentNs = 0L;
        curEntCullNs = curFlushNs = curTexNs = curMaxPktNs = 0L;
        curTickCount = curFlushCount = curPktCount = 0;
        curSlowestPkt = null;
    }

    private static void resetWindow() {
        winFrames = 0;
        winTotalNs = 0L;
        winWorstNs = 0L;
        winPacketsNs = winTickNs = winSetupNs = winUploadNs = 0L;
        winTerrainNs = winEntitiesNs = winHudNs = winPresentNs = winOtherNs = 0L;
        winEntCullNs = winFlushNs = winTexNs = winMaxPktNs = 0L;
        winWorstTicks = 0;
        winWorstGcCount = 0;
        winWorstGcMs = 0;
        winFlushCount = 0;
        winPktCount = 0;
        winSlowestPkt = null;
        winGcCount = 0;
        winGcMs = 0;
    }

    private static void snapshotGcBaseline() {
        long count = 0L;
        long time = 0L;
        for (int i = 0; i < gcBeans.length; i++) {
            long c = gcBeans[i].getCollectionCount();
            long t = gcBeans[i].getCollectionTime();
            if (c > 0L) count += c;
            if (t > 0L) time += t;
        }
        lastGcCount = count;
        lastGcTimeMs = time;
    }

    private static long pollGcDeltaPacked() {
        long count = 0L;
        long time = 0L;
        for (int i = 0; i < gcBeans.length; i++) {
            long c = gcBeans[i].getCollectionCount();
            long t = gcBeans[i].getCollectionTime();
            if (c > 0L) count += c;
            if (t > 0L) time += t;
        }
        int dc = count > lastGcCount ? (int) (count - lastGcCount) : 0;
        int dt = time > lastGcTimeMs ? (int) (time - lastGcTimeMs) : 0;
        lastGcCount = count;
        lastGcTimeMs = time;
        return (((long) dc) << 32) | (dt & 0xffffffffL);
    }

    static void recordFrame(long frameNs, long packetsNs, long tickNs, int tickCount,
            long setupNs, long uploadNs, long terrainNs, long entitiesNs, long hudNs, long presentNs) {
        recordFrame(frameNs, packetsNs, tickNs, tickCount, setupNs, uploadNs, terrainNs, entitiesNs,
                hudNs, presentNs, 0L, 0L, 0, 0L, 0, 0L, null);
    }

    static void recordFrame(long frameNs, long packetsNs, long tickNs, int tickCount,
            long setupNs, long uploadNs, long terrainNs, long entitiesNs, long hudNs, long presentNs,
            long entCullNs, long flushNs, int flushCount, long texNs,
            int pktCount, long maxPktNs, Class<?> slowestPkt) {
        if (frameNs <= 0L) frameNs = 1L;
        long knownNs = packetsNs + tickNs + setupNs + uploadNs + terrainNs + entitiesNs + hudNs + presentNs;
        long otherNs = frameNs > knownNs ? frameNs - knownNs : 0L;

        int fGcCount = 0;
        int fGcMs = 0;
        if (frameNs > GC_POLL_THRESHOLD_NS) {
            long packed = pollGcDeltaPacked();
            fGcCount = (int) (packed >>> 32);
            fGcMs = (int) packed;
            if (fGcCount > 0 || fGcMs > 0) {
                winGcCount += fGcCount;
                winGcMs += fGcMs;
                totalGcCount += fGcCount;
                totalGcMs += fGcMs;
            }
        }

        int slot = bufWrite & BUF_MASK;
        bufFrameNs[slot] = frameNs;
        bufPacketsNs[slot] = packetsNs;
        bufTickNs[slot] = tickNs;
        bufTickCount[slot] = tickCount;
        bufSetupNs[slot] = setupNs;
        bufUploadNs[slot] = uploadNs;
        bufTerrainNs[slot] = terrainNs;
        bufEntitiesNs[slot] = entitiesNs;
        bufHudNs[slot] = hudNs;
        bufPresentNs[slot] = presentNs;
        bufOtherNs[slot] = otherNs;
        bufGcCount[slot] = fGcCount;
        bufGcMs[slot] = fGcMs;
        bufEntCullNs[slot] = entCullNs;
        bufFlushNs[slot] = flushNs;
        bufFlushCount[slot] = flushCount;
        bufTexNs[slot] = texNs;
        bufPktCount[slot] = pktCount;
        bufMaxPktNs[slot] = maxPktNs;
        bufSlowestPkt[slot] = slowestPkt;
        bufWrite++;
        if (bufCount < BUF_CAP) bufCount++;

        hist[histBucket(frameNs)]++;
        totalFrames++;
        totalFrameNs += frameNs;
        sessionElapsedNs += frameNs;
        windowElapsedNs += frameNs;
        winFrames++;
        winTotalNs += frameNs;

        if (frameNs > winWorstNs) {
            winWorstNs = frameNs;
            winPacketsNs = packetsNs;
            winTickNs = tickNs;
            winWorstTicks = tickCount;
            winSetupNs = setupNs;
            winUploadNs = uploadNs;
            winTerrainNs = terrainNs;
            winEntitiesNs = entitiesNs;
            winHudNs = hudNs;
            winPresentNs = presentNs;
            winOtherNs = otherNs;
            winWorstGcCount = fGcCount;
            winWorstGcMs = fGcMs;
            winEntCullNs = entCullNs;
            winFlushNs = flushNs;
            winFlushCount = flushCount;
            winTexNs = texNs;
            winPktCount = pktCount;
            winMaxPktNs = maxPktNs;
            winSlowestPkt = slowestPkt;
        }

        if (topCount < TOP_K || frameNs > topFrameNs[TOP_K - 1]) {
            insertTop(frameNs, packetsNs, tickNs, tickCount, setupNs, uploadNs,
                    terrainNs, entitiesNs, hudNs, presentNs, otherNs, fGcCount, fGcMs,
                    entCullNs, flushNs, flushCount, texNs, pktCount, maxPktNs, slowestPkt,
                    windowIndex + 1);
        }

        if (windowElapsedNs >= ONE_SEC_NS) {
            flushWindow(false);
        }

        if (sessionLimitNs > 0L && sessionElapsedNs >= sessionLimitNs) {
            requested = false;
            finishSession(true);
        }
    }

    private static void insertTop(long frameNs, long packetsNs, long tickNs, int tickCount,
            long setupNs, long uploadNs, long terrainNs, long entitiesNs, long hudNs, long presentNs,
            long otherNs, int gcCount, int gcMs, long entCullNs, long flushNs, int flushCount,
            long texNs, int pktCount, long maxPktNs, Class<?> slowestPkt, int sec) {
        int pos = topCount < TOP_K ? topCount++ : TOP_K - 1;
        while (pos > 0 && frameNs > topFrameNs[pos - 1]) {
            topFrameNs[pos] = topFrameNs[pos - 1];
            topPacketsNs[pos] = topPacketsNs[pos - 1];
            topTickNs[pos] = topTickNs[pos - 1];
            topTickCount[pos] = topTickCount[pos - 1];
            topSetupNs[pos] = topSetupNs[pos - 1];
            topUploadNs[pos] = topUploadNs[pos - 1];
            topTerrainNs[pos] = topTerrainNs[pos - 1];
            topEntitiesNs[pos] = topEntitiesNs[pos - 1];
            topHudNs[pos] = topHudNs[pos - 1];
            topPresentNs[pos] = topPresentNs[pos - 1];
            topOtherNs[pos] = topOtherNs[pos - 1];
            topGcCount[pos] = topGcCount[pos - 1];
            topGcMs[pos] = topGcMs[pos - 1];
            topEntCullNs[pos] = topEntCullNs[pos - 1];
            topFlushNs[pos] = topFlushNs[pos - 1];
            topFlushCount[pos] = topFlushCount[pos - 1];
            topTexNs[pos] = topTexNs[pos - 1];
            topPktCount[pos] = topPktCount[pos - 1];
            topMaxPktNs[pos] = topMaxPktNs[pos - 1];
            topSlowestPkt[pos] = topSlowestPkt[pos - 1];
            topSecond[pos] = topSecond[pos - 1];
            pos--;
        }
        topFrameNs[pos] = frameNs;
        topPacketsNs[pos] = packetsNs;
        topTickNs[pos] = tickNs;
        topTickCount[pos] = tickCount;
        topSetupNs[pos] = setupNs;
        topUploadNs[pos] = uploadNs;
        topTerrainNs[pos] = terrainNs;
        topEntitiesNs[pos] = entitiesNs;
        topHudNs[pos] = hudNs;
        topPresentNs[pos] = presentNs;
        topOtherNs[pos] = otherNs;
        topGcCount[pos] = gcCount;
        topGcMs[pos] = gcMs;
        topEntCullNs[pos] = entCullNs;
        topFlushNs[pos] = flushNs;
        topFlushCount[pos] = flushCount;
        topTexNs[pos] = texNs;
        topPktCount[pos] = pktCount;
        topMaxPktNs[pos] = maxPktNs;
        topSlowestPkt[pos] = slowestPkt;
        topSecond[pos] = sec;
    }

    private static void flushWindow(boolean partial) {
        if (winFrames <= 0) return;
        // Catch any tiny GC pause that occurred on sub-3ms frames during this window.
        long packed = pollGcDeltaPacked();
        int extraGc = (int) (packed >>> 32);
        int extraMs = (int) packed;
        if (extraGc > 0 || extraMs > 0) {
            winGcCount += extraGc;
            winGcMs += extraMs;
            totalGcCount += extraGc;
            totalGcMs += extraMs;
        }

        windowIndex++;
        int avgFps = winTotalNs > 0L ? (int) Math.round(winFrames * 1e9 / winTotalNs) : 0;
        int min1sFps = winWorstNs > 0L ? (int) (ONE_SEC_NS / winWorstNs) : 0;
        int ofMinFps = computeOptiFineMinFps(avgFps);

        StringBuilder sb = pendingLog;
        sb.append('[');
        if (windowIndex < 10) sb.append("  ");
        else if (windowIndex < 100) sb.append(' ');
        sb.append(windowIndex).append(partial ? "s*]" : "s]");
        sb.append(" avg=").append(avgFps).append("fps");
        sb.append(" min1s=").append(min1sFps).append("fps");
        sb.append(" ofMin=").append(ofMinFps).append("fps");
        sb.append(" worst=");
        appendMs2(sb, winWorstNs);
        sb.append("ms (");
        appendBreakdown(sb, winPacketsNs, winTickNs, winWorstTicks, winSetupNs, winUploadNs,
                winTerrainNs, winEntitiesNs, winHudNs, winPresentNs, winOtherNs,
                winWorstGcCount, winWorstGcMs, winEntCullNs, winFlushNs, winFlushCount,
                winTexNs, winPktCount, winMaxPktNs, winSlowestPkt);
        if (winGcCount != winWorstGcCount || winGcMs != winWorstGcMs) {
            sb.append(" winGc=").append(winGcCount).append('/').append(winGcMs).append("ms");
        }
        sb.append(")\n");

        windowElapsedNs = 0L;
        resetWindow();
        pendingSeconds++;
        if (pendingSeconds >= FLUSH_EVERY_SECONDS) {
            enqueueFlush();
        }
    }

    /** Matches OptiFine M5 Config.getFpsMin(): worst frame over up to 238 frames within 1 second. */
    static int computeOptiFineMinFps(int currentAvgFps) {
        int count = bufCount;
        if (count <= 0) return 0;
        int limit = count < OPTIFINE_WINDOW ? count : OPTIFINE_WINDOW;
        int avg = currentAvgFps > 0 ? currentAvgFps : 1;
        long maxNs = ONE_SEC_NS / avg;
        long sumNs = 0L;
        int idx = (bufWrite - 1) & BUF_MASK;
        for (int i = 0; i < limit && sumNs < ONE_SEC_NS; i++) {
            long ns = bufFrameNs[idx];
            if (ns > maxNs) maxNs = ns;
            sumNs += ns;
            idx = (idx - 1) & BUF_MASK;
        }
        return maxNs > 0L ? (int) (1_000_000_000.0 / maxNs) : 0;
    }

    private static String[] finishSession(boolean notifyChat) {
        enabled = false;
        if (winFrames > 0) flushWindow(true);

        String[] summary = buildSummaryLines();
        if (pendingLog != null) {
            pendingLog.append("--- Summary ---\n");
            for (int i = 0; i < summary.length; i++) {
                pendingLog.append(summary[i]).append('\n');
            }
            pendingLog.append('\n');
            enqueueFlush();
        }
        if (notifyChat) deliverChat(summary);
        return summary;
    }

    private static String[] buildSummaryLines() {
        String path = logFile().getPath();
        if (totalFrames <= 0L) {
            return new String[] {
                    "[NT Spikes] Stopped (0 frames recorded). Log: " + path
            };
        }
        double elapsedSec = sessionElapsedNs * 1e-9;
        double avgFps = totalFrameNs > 0L ? totalFrames * 1e9 / totalFrameNs : 0.0;
        long p50Ns = percentileNs(0.50);
        long p95Ns = percentileNs(0.95);
        long p99Ns = percentileNs(0.99);
        long worstNs = topCount > 0 ? topFrameNs[0] : 0L;
        int worstFps = worstNs > 0L ? (int) (ONE_SEC_NS / worstNs) : 0;

        String[] lines = new String[2 + topCount];
        StringBuilder sb = new StringBuilder(160);
        sb.append("[NT Spikes] Summary (").append(totalFrames).append("f, ");
        appendSec1(sb, elapsedSec);
        sb.append("s): avg ").append(Math.round(avgFps)).append("fps | p50 ");
        appendMs2(sb, p50Ns);
        sb.append(" / p95 ");
        appendMs2(sb, p95Ns);
        sb.append(" / p99 ");
        appendMs2(sb, p99Ns);
        sb.append(" / max ");
        appendMs2(sb, worstNs);
        sb.append("ms (").append(worstFps).append("fps) | GC ");
        sb.append(totalGcCount).append('/').append(totalGcMs).append("ms");
        lines[0] = sb.toString();

        for (int i = 0; i < topCount; i++) {
            sb.setLength(0);
            sb.append("  #").append(i + 1).append(" @").append(topSecond[i]).append("s ");
            appendMs2(sb, topFrameNs[i]);
            sb.append("ms: ");
            appendBreakdown(sb, topPacketsNs[i], topTickNs[i], topTickCount[i], topSetupNs[i],
                    topUploadNs[i], topTerrainNs[i], topEntitiesNs[i], topHudNs[i], topPresentNs[i],
                    topOtherNs[i], topGcCount[i], topGcMs[i], topEntCullNs[i], topFlushNs[i],
                    topFlushCount[i], topTexNs[i], topPktCount[i], topMaxPktNs[i], topSlowestPkt[i]);
            lines[1 + i] = sb.toString();
        }
        lines[1 + topCount] = "[NT Spikes] Full log: " + path;
        return lines;
    }

    private static void appendBreakdown(StringBuilder sb, long pkt, long tick, int ticks,
            long setup, long upl, long ter, long ent, long hud, long pres, long oth,
            int gcCount, int gcMs, long entCull, long flushNs, int flushCount,
            long texNs, int pktCount, long maxPktNs, Class<?> slowestPkt) {
        sb.append("pkt=");
        appendMs2(sb, pkt);
        sb.append(" tick=");
        appendMs2(sb, tick);
        sb.append('(').append(ticks).append(") setup=");
        appendMs2(sb, setup);
        sb.append(" upl=");
        appendMs2(sb, upl);
        sb.append(" ter=");
        appendMs2(sb, ter);
        sb.append(" ent=");
        appendMs2(sb, ent);
        sb.append(" hud=");
        appendMs2(sb, hud);
        sb.append(" pres=");
        appendMs2(sb, pres);
        sb.append(" oth=");
        appendMs2(sb, oth);
        sb.append(" gc=").append(gcCount).append('/').append(gcMs).append("ms");
        sb.append(" cull=");
        appendMs2(sb, entCull);
        sb.append(" fl=");
        appendMs2(sb, flushNs);
        sb.append('(').append(flushCount).append(") tex=");
        appendMs2(sb, texNs);
        sb.append(" pkts=").append(pktCount).append("/max=");
        appendMs2(sb, maxPktNs);
        sb.append("ms");
        if (slowestPkt != null) {
            sb.append('[');
            appendShortClassName(sb, slowestPkt);
            sb.append(']');
        }
    }

    private static void appendShortClassName(StringBuilder sb, Class<?> cls) {
        String name = cls.getName();
        int dot = name.lastIndexOf('.');
        sb.append(name, dot + 1, name.length());
    }

    static void appendMs2(StringBuilder sb, long ns) {
        long c = ns > 0L ? (ns + 5_000L) / 10_000L : 0L;
        long whole = c / 100L;
        long frac = c % 100L;
        sb.append(whole).append('.');
        if (frac < 10L) sb.append('0');
        sb.append(frac);
    }

    private static void appendSec1(StringBuilder sb, double sec) {
        long tenths = Math.round(sec * 10.0);
        if (tenths < 0L) tenths = 0L;
        sb.append(tenths / 10L).append('.').append(tenths % 10L);
    }

    static int histBucket(long ns) {
        if (ns <= 0L) return 0;
        long us = ns / 1_000L;
        if (us < 20_000L) return (int) (us / 10L);                 // 0..1999  (10 us)
        if (us < 120_000L) return 2000 + (int) ((us - 20_000L) / 100L); // 2000..2999 (100 us)
        if (us < 1_120_000L) return 3000 + (int) ((us - 120_000L) / 1_000L); // 3000..3999 (1 ms)
        int b = 4000 + (int) ((us - 1_120_000L) / 10_000L);        // 4000..4095 (10 ms)
        return b < HIST_SIZE ? b : HIST_SIZE - 1;
    }

    static long bucketMidNs(int bucket) {
        if (bucket < 2000) return bucket * 10_000L + 5_000L;
        if (bucket < 3000) return 20_000_000L + (bucket - 2000) * 100_000L + 50_000L;
        if (bucket < 4000) return 120_000_000L + (bucket - 3000) * 1_000_000L + 500_000L;
        return 1_120_000_000L + (bucket - 4000) * 10_000_000L + 5_000_000L;
    }

    static long percentileNs(double p) {
        if (totalFrames <= 0L) return 0L;
        long target = (long) Math.ceil(p * totalFrames);
        if (target < 1L) target = 1L;
        long seen = 0L;
        for (int i = 0; i < HIST_SIZE; i++) {
            seen += hist[i];
            if (seen >= target) return bucketMidNs(i);
        }
        return topCount > 0 ? topFrameNs[0] : 0L;
    }

    // ---- Async log writer ----

    private static void enqueueFlush() {
        if (pendingLog == null || pendingLog.length() == 0) return;
        String chunk = pendingLog.toString();
        pendingLog.setLength(0);
        pendingSeconds = 0;
        synchronized (LOG_LOCK) {
            if (writeQueue == null) writeQueue = new ArrayDeque<>();
            writeQueue.addLast(chunk);
            inFlightWrites++;
            if (!writerStarted) {
                writerStarted = true;
                Thread t = new Thread(new Runnable() {
                    @Override public void run() {
                        writerLoop();
                    }
                }, "NT-SpikeLog-Writer");
                t.setDaemon(true);
                t.start();
            }
            LOG_LOCK.notifyAll();
        }
    }

    private static void writerLoop() {
        while (true) {
            String chunk;
            synchronized (LOG_LOCK) {
                while (writeQueue.isEmpty()) {
                    try {
                        LOG_LOCK.wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                chunk = writeQueue.removeFirst();
            }
            try {
                File file = logFile();
                File parent = file.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                try (Writer out = new OutputStreamWriter(new FileOutputStream(file, true), StandardCharsets.UTF_8)) {
                    out.write(chunk);
                }
            } catch (IOException e) {
                System.err.println("[Native Terrain] Failed to write spike log: " + e.getMessage());
            } finally {
                synchronized (LOG_LOCK) {
                    inFlightWrites--;
                    LOG_LOCK.notifyAll();
                }
            }
        }
    }

    static void awaitFlush() {
        synchronized (LOG_LOCK) {
            long deadline = System.currentTimeMillis() + 5000L;
            while (inFlightWrites > 0) {
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0L) break;
                try {
                    LOG_LOCK.wait(rem);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private static void deliverChat(String[] lines) {
        ChatSink sink = chatSinkOverride;
        if (sink != null) {
            sink.send(lines);
            return;
        }
        try {
            Minecraft mc = Minecraft.func_71410_x();
            if (mc != null && mc.field_71439_g != null) {
                for (int i = 0; i < lines.length; i++) {
                    mc.field_71439_g.func_145747_a(new ChatComponentText(lines[i]));
                }
                return;
            }
        } catch (Throwable ignored) {
            // Headless / pre-world fallback.
        }
        for (int i = 0; i < lines.length; i++) System.out.println(lines[i]);
    }

    // ---- Package-private test helpers ----

    static boolean isAllocatedForTest() {
        return allocated;
    }

    static int sessionDurationSecForTest() {
        return sessionDurationSec;
    }

    static long totalFramesForTest() {
        return totalFrames;
    }

    static int topCountForTest() {
        return topCount;
    }

    static long topFrameNsForTest(int index) {
        return topFrameNs[index];
    }

    static void setLogDirForTest(File dir) {
        logDirOverride = dir;
    }

    static void setChatSinkForTest(ChatSink sink) {
        chatSinkOverride = sink;
    }

    static void resetForTest() {
        requested = false;
        enabled = false;
        requestedSeconds = 0;
        requestedEpoch = 0L;
        activeEpoch = 0L;
        resetCurrentFrame();
        resetWindow();
        totalFrames = 0L;
        totalFrameNs = 0L;
        sessionElapsedNs = 0L;
        sessionLimitNs = 0L;
        sessionDurationSec = 0;
        totalGcCount = 0L;
        totalGcMs = 0L;
        topCount = 0;
        bufWrite = 0;
        bufCount = 0;
        windowIndex = 0;
        windowElapsedNs = 0L;
        if (pendingLog != null) pendingLog.setLength(0);
        pendingSeconds = 0;
    }
}
