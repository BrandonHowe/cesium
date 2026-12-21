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
import net.minecraft.network.Packet;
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

    /** CommandRing flush reason tags (mirrored by CommandRing.FLUSH_*). */
    public static final int FLUSH_OTHER  = 0;
    public static final int FLUSH_RING   = 1;
    public static final int FLUSH_MESH   = 2;
    public static final int FLUSH_DRAW   = 3;
    public static final int FLUSH_TEX    = 4;
    public static final int FLUSH_LIST   = 5;
    public static final int FLUSH_FRAME  = 6;
    public static final int FLUSH_SHADOW = 7;
    public static final int FLUSH_COUNT  = 8;

    private static final int[] FLUSH_ORDER = {
            FLUSH_RING, FLUSH_MESH, FLUSH_DRAW, FLUSH_TEX,
            FLUSH_LIST, FLUSH_FRAME, FLUSH_SHADOW, FLUSH_OTHER
    };
    private static final String[] FLUSH_NAMES = {
            "oth", "ring", "mesh", "draw", "tex", "list", "fr", "shd"
    };

    /** Non-volatile Client-thread fast-path flag polled by every phase hook. */
    public static boolean enabled;

    private static final int BUF_CAP = 4096;
    private static final int BUF_MASK = BUF_CAP - 1;
    private static final int OPTIFINE_WINDOW = 238;
    private static final int TOP_K = 5;
    private static final int CLASS_SLOTS = 16;
    private static final int CLASS_OTHER = CLASS_SLOTS;
    private static final int CLASS_LEN = CLASS_SLOTS + 1;
    private static final long ONE_SEC_NS = 1_000_000_000L;
    private static final long GC_POLL_THRESHOLD_NS = 3_000_000L;
    private static final int FLUSH_EVERY_SECONDS = 5;

    // Histogram:
    //   [0..1999]   : 0.00 ms .. 19.99 ms at 10 us resolution
    //   [2000..2999]: 20.0 ms .. 119.9 ms at 100 us resolution
    //   [3000..3999]: 120 ms  .. 1119 ms  at 1.0 ms resolution
    //   [4000..4095]: 1120 ms .. 2070 ms+ at 10 ms resolution
    private static final int HIST_SIZE = 4096;

    // Cross-thread control state (polled once per frame in frameStart).
    private static volatile boolean requested = Boolean.getBoolean("cesium.spikeLog");
    private static volatile int requestedSeconds = Math.max(0, Integer.getInteger("cesium.spikeSeconds", 0));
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
    private static long[] topPartNs;
    private static long[] topSkyNs;
    private static long[] topHandNs;
    private static long[] topLmapNs;
    private static long[] topHudNs;
    private static long[] topGuiNs;
    private static long[] topFbNs;
    private static long[] topPresentNs;
    private static long[] topOtherNs;
    private static int[] topGcCount;
    private static int[] topGcMs;
    private static long[] topEntCullNs;
    private static long[] topFlushNs;
    private static int[] topFlushCount;
    private static int[] topFlushReasons;
    private static long[] topTexNs;
    private static int[] topPktCount;
    private static long[] topMaxPktNs;
    private static Class<?>[] topSlowestPkt;
    private static Class<?>[] topPktTopCls;
    private static long[] topPktTopNs;
    private static int[] topPktTopCnt;
    private static long[] topEntNs;
    private static int[] topEntCount;
    private static Class<?>[] topEnt1Cls;
    private static long[] topEnt1Ns;
    private static int[] topEnt1Cnt;
    private static Class<?>[] topEnt2Cls;
    private static long[] topEnt2Ns;
    private static int[] topEnt2Cnt;
    private static long[] topTeNs;
    private static int[] topTeCount;
    private static Class<?>[] topTe1Cls;
    private static long[] topTe1Ns;
    private static int[] topTe1Cnt;
    private static int[] topSecond;
    private static int topCount;

    // Lazily resolved task-unwrapping MethodHandles (zero allocation, never resolved unless enabled).
    private static MethodHandle futureCallableGetter;
    private static Class<?> runnableAdapterClass;
    private static MethodHandle adapterTaskGetter;
    private static Class<?> packetRunnableClass;
    private static MethodHandle packetFieldGetter;
    private static MethodHandle noPacketSentinel;
    private static ClassValue<MethodHandle> packetFieldCache;

    // Cached GC beans array (lazily populated on first enable, zero-alloc iteration).
    private static GarbageCollectorMXBean[] gcBeans;
    private static long lastGcCount;
    private static long lastGcTimeMs;

    // Per-frame phase accumulators & nesting depths (Client thread only).
    private static long packetsStart, tickStart, setupStart, uploadStart;
    private static long terrainStart, entitiesStart, partStart, skyStart;
    private static long handStart, lmapStart, hudStart, guiStart, fbStart, presentStart;
    private static int packetsDepth, tickDepth, setupDepth, uploadDepth;
    private static int terrainDepth, entitiesDepth, partDepth, skyDepth;
    private static int handDepth, lmapDepth, hudDepth, guiDepth, fbDepth, presentDepth;
    private static long curPacketsNs, curTickNs, curSetupNs, curUploadNs;
    private static long curTerrainNs, curEntitiesNs, curPartNs, curSkyNs;
    private static long curHandNs, curLmapNs, curHudNs, curGuiNs, curFbNs, curPresentNs;
    private static long curEntCullNs, curFlushNs, curTexNs, curMaxPktNs;
    private static int curTickCount, curFlushCount, curPktCount;
    private static Class<?> curSlowestPkt;

    // Per-frame entity, tile-entity, packet, and flush-reason breakdowns (lazily allocated, zero per-frame alloc).
    private static int entDepth, teDepth;
    private static long entStart, teStart;
    private static Class<?> entActiveClass, teActiveClass;
    private static long curEntNs, curTeNs;
    private static int curEntCount, curTeCount;
    private static Class<?>[] curEntCls;
    private static long[] curEntNsTbl;
    private static int[] curEntCntTbl;
    private static int curEntUsed;
    private static Class<?>[] curTeCls;
    private static long[] curTeNsTbl;
    private static int[] curTeCntTbl;
    private static int curTeUsed;
    private static Class<?>[] curPktCls;
    private static long[] curPktNsTbl;
    private static int[] curPktCntTbl;
    private static int curPktUsed;
    private static int[] curFlushReasons;

    // Zero-alloc scratch slots populated only when a frame wins worst-of-1s or Top-K.
    private static Class<?> snapEnt1Cls, snapEnt2Cls, snapTe1Cls, snapPktTopCls;
    private static long snapEnt1Ns, snapEnt2Ns, snapTe1Ns, snapPktTopNs;
    private static int snapEnt1Cnt, snapEnt2Cnt, snapTe1Cnt, snapPktTopCnt;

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
    private static long winTerrainNs, winEntitiesNs, winPartNs, winSkyNs;
    private static long winHandNs, winLmapNs, winHudNs, winGuiNs, winFbNs, winPresentNs, winOtherNs;
    private static long winEntCullNs, winFlushNs, winTexNs, winMaxPktNs;
    private static int winWorstTicks, winWorstGcCount, winWorstGcMs;
    private static int winFlushCount, winPktCount;
    private static int[] winFlushReasons;
    private static Class<?> winSlowestPkt;
    private static Class<?> winPktTopCls;
    private static long winPktTopNs;
    private static int winPktTopCnt;
    private static long winEntNs, winTeNs;
    private static int winEntCount, winTeCount;
    private static Class<?> winEnt1Cls, winEnt2Cls, winTe1Cls;
    private static long winEnt1Ns, winEnt2Ns, winTe1Ns;
    private static int winEnt1Cnt, winEnt2Cnt, winTe1Cnt;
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
                curTerrainNs, curEntitiesNs, curPartNs, curSkyNs, curHandNs, curLmapNs,
                curHudNs, curGuiNs, curFbNs, curPresentNs,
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
        Class<?> cls = unwrapTaskClass(callable, fallbackTask);
        if (dt > curMaxPktNs) {
            curMaxPktNs = dt;
            curSlowestPkt = cls;
        }
        if (cls != null) {
            curPktUsed = addClassTime(curPktCls, curPktNsTbl, curPktCntTbl, curPktUsed, cls, dt);
        }
    }

    public static void recordEntityCull(long ns) {
        if (!enabled) return;
        if (ns > 0L) curEntCullNs += ns;
    }

    public static void recordFlush(long ns) {
        recordFlush(ns, FLUSH_OTHER);
    }

    public static void recordFlush(long ns, int reason) {
        if (!enabled) return;
        curFlushCount++;
        if (ns > 0L) curFlushNs += ns;
        int r = (reason >= 0 && reason < FLUSH_COUNT) ? reason : FLUSH_OTHER;
        curFlushReasons[r]++;
    }

    public static void recordTex(long ns) {
        if (!enabled) return;
        if (ns > 0L) curTexNs += ns;
    }

    public static void beginEntity(Object entity) {
        if (!enabled) return;
        if (++entDepth == 1) {
            entActiveClass = entity != null ? entity.getClass() : null;
            entStart = System.nanoTime();
        }
    }

    public static void endEntity() {
        if (!enabled) return;
        if (entDepth > 0 && --entDepth == 0) {
            long dt = System.nanoTime() - entStart;
            if (dt < 0L) dt = 0L;
            Class<?> cls = entActiveClass;
            entActiveClass = null;
            recordEntitySample(cls, dt);
        }
    }

    static void recordEntitySample(Class<?> cls, long dt) {
        if (!enabled) return;
        if (dt < 0L) dt = 0L;
        curEntNs += dt;
        curEntCount++;
        curEntUsed = addClassTime(curEntCls, curEntNsTbl, curEntCntTbl, curEntUsed, cls, dt);
    }

    public static void beginTileEntity(Object tileEntity) {
        if (!enabled) return;
        if (++teDepth == 1) {
            teActiveClass = tileEntity != null ? tileEntity.getClass() : null;
            teStart = System.nanoTime();
        }
    }

    public static void endTileEntity() {
        if (!enabled) return;
        if (teDepth > 0 && --teDepth == 0) {
            long dt = System.nanoTime() - teStart;
            if (dt < 0L) dt = 0L;
            Class<?> cls = teActiveClass;
            teActiveClass = null;
            recordTileEntitySample(cls, dt);
        }
    }

    static void recordTileEntitySample(Class<?> cls, long dt) {
        if (!enabled) return;
        if (dt < 0L) dt = 0L;
        curTeNs += dt;
        curTeCount++;
        curTeUsed = addClassTime(curTeCls, curTeNsTbl, curTeCntTbl, curTeUsed, cls, dt);
    }

    private static int addClassTime(Class<?>[] clsTbl, long[] nsTbl, int[] cntTbl,
            int used, Class<?> cls, long dt) {
        if (cls == null) {
            nsTbl[CLASS_OTHER] += dt;
            cntTbl[CLASS_OTHER]++;
            return used;
        }
        for (int i = 0; i < used; i++) {
            if (clsTbl[i] == cls) {
                nsTbl[i] += dt;
                cntTbl[i]++;
                return used;
            }
        }
        if (used < CLASS_SLOTS) {
            clsTbl[used] = cls;
            nsTbl[used] = dt;
            cntTbl[used] = 1;
            return used + 1;
        }
        nsTbl[CLASS_OTHER] += dt;
        cntTbl[CLASS_OTHER]++;
        return used;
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

    public static void beginParticles() {
        if (!enabled) return;
        if (++partDepth == 1) partStart = System.nanoTime();
    }

    public static void endParticles() {
        if (!enabled) return;
        if (partDepth > 0 && --partDepth == 0) curPartNs += System.nanoTime() - partStart;
    }

    public static void beginSky() {
        if (!enabled) return;
        if (++skyDepth == 1) skyStart = System.nanoTime();
    }

    public static void endSky() {
        if (!enabled) return;
        if (skyDepth > 0 && --skyDepth == 0) curSkyNs += System.nanoTime() - skyStart;
    }

    public static void beginHand() {
        if (!enabled) return;
        if (++handDepth == 1) handStart = System.nanoTime();
    }

    public static void endHand() {
        if (!enabled) return;
        if (handDepth > 0 && --handDepth == 0) curHandNs += System.nanoTime() - handStart;
    }

    public static void beginLightmap() {
        if (!enabled) return;
        if (++lmapDepth == 1) lmapStart = System.nanoTime();
    }

    public static void endLightmap() {
        if (!enabled) return;
        if (lmapDepth > 0 && --lmapDepth == 0) curLmapNs += System.nanoTime() - lmapStart;
    }

    public static void beginHud() {
        if (!enabled) return;
        if (++hudDepth == 1) hudStart = System.nanoTime();
    }

    public static void endHud() {
        if (!enabled) return;
        if (hudDepth > 0 && --hudDepth == 0) curHudNs += System.nanoTime() - hudStart;
    }

    public static void beginGui() {
        if (!enabled) return;
        if (++guiDepth == 1) guiStart = System.nanoTime();
    }

    public static void endGui() {
        if (!enabled) return;
        if (guiDepth > 0 && --guiDepth == 0) curGuiNs += System.nanoTime() - guiStart;
    }

    public static void beginFb() {
        if (!enabled) return;
        if (++fbDepth == 1) fbStart = System.nanoTime();
    }

    public static void endFb() {
        if (!enabled) return;
        if (fbDepth > 0 && --fbDepth == 0) curFbNs += System.nanoTime() - fbStart;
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
                "[Cesium Spikes] Recording ON (" + dur + ") -> " + logFile().getPath()
        };
    }

    /** Stops recording immediately (called from /cesiumspikes off on the Client thread). */
    public static String[] stop() {
        if (!enabled && !requested) {
            return new String[] {
                    "[Cesium Spikes] Profiler is OFF. Log: " + logFile().getPath()
            };
        }
        requested = false;
        if (enabled) {
            return finishSession(false);
        }
        return new String[] {
                "[Cesium Spikes] Recording cancelled before first frame."
        };
    }

    public static String[] toggle() {
        return isActive() ? stop() : start(DEFAULT_SECONDS);
    }

    public static String[] status() {
        String path = logFile().getPath();
        if (!enabled && !requested) {
            return new String[] {
                    "[Cesium Spikes] Status: OFF | Log: " + path
            };
        }
        if (!enabled) {
            String dur = requestedSeconds == 0 ? "manual off" : requestedSeconds + "s";
            return new String[] {
                    "[Cesium Spikes] Status: STARTING (" + dur + ") | Log: " + path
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
                String.format(Locale.ROOT, "[Cesium Spikes] Status: ON (%.1fs elapsed, %s, %d frames) | Log: %s",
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
        return new File(dir, "cesium-spikes.log");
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
        topPartNs = new long[TOP_K];
        topSkyNs = new long[TOP_K];
        topHandNs = new long[TOP_K];
        topLmapNs = new long[TOP_K];
        topHudNs = new long[TOP_K];
        topGuiNs = new long[TOP_K];
        topFbNs = new long[TOP_K];
        topPresentNs = new long[TOP_K];
        topOtherNs = new long[TOP_K];
        topGcCount = new int[TOP_K];
        topGcMs = new int[TOP_K];
        topEntCullNs = new long[TOP_K];
        topFlushNs = new long[TOP_K];
        topFlushCount = new int[TOP_K];
        topFlushReasons = new int[TOP_K * FLUSH_COUNT];
        topTexNs = new long[TOP_K];
        topPktCount = new int[TOP_K];
        topMaxPktNs = new long[TOP_K];
        topSlowestPkt = new Class<?>[TOP_K];
        topPktTopCls = new Class<?>[TOP_K];
        topPktTopNs = new long[TOP_K];
        topPktTopCnt = new int[TOP_K];
        topEntNs = new long[TOP_K];
        topEntCount = new int[TOP_K];
        topEnt1Cls = new Class<?>[TOP_K];
        topEnt1Ns = new long[TOP_K];
        topEnt1Cnt = new int[TOP_K];
        topEnt2Cls = new Class<?>[TOP_K];
        topEnt2Ns = new long[TOP_K];
        topEnt2Cnt = new int[TOP_K];
        topTeNs = new long[TOP_K];
        topTeCount = new int[TOP_K];
        topTe1Cls = new Class<?>[TOP_K];
        topTe1Ns = new long[TOP_K];
        topTe1Cnt = new int[TOP_K];
        topSecond = new int[TOP_K];

        curEntCls = new Class<?>[CLASS_LEN];
        curEntNsTbl = new long[CLASS_LEN];
        curEntCntTbl = new int[CLASS_LEN];
        curTeCls = new Class<?>[CLASS_LEN];
        curTeNsTbl = new long[CLASS_LEN];
        curTeCntTbl = new int[CLASS_LEN];
        curPktCls = new Class<?>[CLASS_LEN];
        curPktNsTbl = new long[CLASS_LEN];
        curPktCntTbl = new int[CLASS_LEN];
        curFlushReasons = new int[FLUSH_COUNT];
        winFlushReasons = new int[FLUSH_COUNT];

        initTaskUnwrappers();

        List<GarbageCollectorMXBean> beans = ManagementFactory.getGarbageCollectorMXBeans();
        gcBeans = beans.toArray(new GarbageCollectorMXBean[beans.size()]);
        pendingLog = new StringBuilder(8192);
        allocated = true;

        if (!shutdownHookRegistered) {
            shutdownHookRegistered = true;
            try {
                Runtime.getRuntime().addShutdownHook(new Thread("Cesium-SpikeLog-Shutdown") {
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
        pendingLog.append("=== Cesium Spike Session ")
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
            Field pf = findPacketField(pktRunCls);
            if (pf != null) {
                pf.setAccessible(true);
                packetRunnableClass = pktRunCls;
                packetFieldGetter = lookup.unreflectGetter(pf)
                        .asType(MethodType.methodType(Object.class, Object.class));
            }
        } catch (ReflectiveOperationException | SecurityException ignored) {
            packetRunnableClass = null;
            packetFieldGetter = null;
        }
        try {
            noPacketSentinel = lookup.findStatic(SpikeProf.class, "noPacketValue",
                    MethodType.methodType(Object.class, Object.class));
        } catch (ReflectiveOperationException | SecurityException ignored) {
            noPacketSentinel = null;
        }
        if (packetFieldCache == null && noPacketSentinel != null) {
            final MethodHandle sentinel = noPacketSentinel;
            final MethodHandles.Lookup lkp = lookup;
            packetFieldCache = new ClassValue<MethodHandle>() {
                @Override protected MethodHandle computeValue(Class<?> type) {
                    if (Packet.class.isAssignableFrom(type)) return sentinel;
                    Field pf = findPacketField(type);
                    if (pf == null) return sentinel;
                    try {
                        pf.setAccessible(true);
                        return lkp.unreflectGetter(pf)
                                .asType(MethodType.methodType(Object.class, Object.class));
                    } catch (ReflectiveOperationException | SecurityException ignored) {
                        return sentinel;
                    }
                }
            };
        }
    }

    @SuppressWarnings("unused")
    private static Object noPacketValue(Object ignored) {
        return null;
    }

    private static Field findPacketField(Class<?> cls) {
        Field[] fields = cls.getDeclaredFields();
        for (int i = 0; i < fields.length; i++) {
            if (Packet.class.isAssignableFrom(fields[i].getType())) {
                return fields[i];
            }
        }
        return null;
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
        Class<?> cls = cur.getClass();
        if (cls == packetRunnableClass && packetFieldGetter != null) {
            try {
                Object pkt = packetFieldGetter.invokeExact(cur);
                if (pkt != null) return pkt.getClass();
            } catch (Throwable ignored) {
                // Fall back to runnable class.
            }
            return cls;
        }
        if (!(cur instanceof Packet<?>) && packetFieldCache != null) {
            MethodHandle getter = packetFieldCache.get(cls);
            if (getter != null && getter != noPacketSentinel) {
                try {
                    Object pkt = getter.invokeExact(cur);
                    if (pkt != null) return pkt.getClass();
                } catch (Throwable ignored) {
                    // Fall back to runnable class.
                }
            }
        }
        return cls;
    }

    private static void resetClassTable(Class<?>[] clsTbl, long[] nsTbl, int[] cntTbl, int used) {
        if (clsTbl == null) return;
        for (int i = 0; i < used; i++) {
            clsTbl[i] = null;
            nsTbl[i] = 0L;
            cntTbl[i] = 0;
        }
        clsTbl[CLASS_OTHER] = null;
        nsTbl[CLASS_OTHER] = 0L;
        cntTbl[CLASS_OTHER] = 0;
    }

    private static void resetCurrentFrame() {
        packetsDepth = tickDepth = setupDepth = uploadDepth = 0;
        terrainDepth = entitiesDepth = partDepth = skyDepth = 0;
        handDepth = lmapDepth = hudDepth = guiDepth = fbDepth = presentDepth = 0;
        curPacketsNs = curTickNs = curSetupNs = curUploadNs = 0L;
        curTerrainNs = curEntitiesNs = curPartNs = curSkyNs = 0L;
        curHandNs = curLmapNs = curHudNs = curGuiNs = curFbNs = curPresentNs = 0L;
        curEntCullNs = curFlushNs = curTexNs = curMaxPktNs = 0L;
        curTickCount = curFlushCount = curPktCount = 0;
        curSlowestPkt = null;
        entDepth = teDepth = 0;
        entActiveClass = teActiveClass = null;
        curEntNs = curTeNs = 0L;
        curEntCount = curTeCount = 0;
        resetClassTable(curEntCls, curEntNsTbl, curEntCntTbl, curEntUsed);
        curEntUsed = 0;
        resetClassTable(curTeCls, curTeNsTbl, curTeCntTbl, curTeUsed);
        curTeUsed = 0;
        resetClassTable(curPktCls, curPktNsTbl, curPktCntTbl, curPktUsed);
        curPktUsed = 0;
        if (curFlushReasons != null) {
            for (int i = 0; i < FLUSH_COUNT; i++) curFlushReasons[i] = 0;
        }
    }

    private static void resetWindow() {
        winFrames = 0;
        winTotalNs = 0L;
        winWorstNs = 0L;
        winPacketsNs = winTickNs = winSetupNs = winUploadNs = 0L;
        winTerrainNs = winEntitiesNs = winPartNs = winSkyNs = 0L;
        winHandNs = winLmapNs = winHudNs = winGuiNs = winFbNs = winPresentNs = winOtherNs = 0L;
        winEntCullNs = winFlushNs = winTexNs = winMaxPktNs = 0L;
        winWorstTicks = 0;
        winWorstGcCount = 0;
        winWorstGcMs = 0;
        winFlushCount = 0;
        if (winFlushReasons != null) {
            for (int i = 0; i < FLUSH_COUNT; i++) winFlushReasons[i] = 0;
        }
        winPktCount = 0;
        winSlowestPkt = null;
        winPktTopCls = null;
        winPktTopNs = 0L;
        winPktTopCnt = 0;
        winEntNs = winTeNs = 0L;
        winEntCount = winTeCount = 0;
        winEnt1Cls = winEnt2Cls = winTe1Cls = null;
        winEnt1Ns = winEnt2Ns = winTe1Ns = 0L;
        winEnt1Cnt = winEnt2Cnt = winTe1Cnt = 0;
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

    private static boolean beatsSlot(long nsA, int cntA, long nsB, int cntB) {
        return cntA > 0 && (cntB <= 0 || nsA > nsB || (nsA == nsB && cntA > cntB));
    }

    private static void snapshotCurrentBreakdowns() {
        // Top-2 entity classes by total time (tie-break by count).
        snapEnt1Cls = snapEnt2Cls = null;
        snapEnt1Ns = snapEnt2Ns = 0L;
        snapEnt1Cnt = snapEnt2Cnt = 0;
        if (curEntCount > 0 && curEntCls != null) {
            int b1 = -1, b2 = -1;
            for (int i = 0; i <= curEntUsed; i++) {
                int idx = i < curEntUsed ? i : CLASS_OTHER;
                int cnt = curEntCntTbl[idx];
                if (cnt <= 0) continue;
                long ns = curEntNsTbl[idx];
                if (b1 < 0 || beatsSlot(ns, cnt, curEntNsTbl[b1], curEntCntTbl[b1])) {
                    b2 = b1;
                    b1 = idx;
                } else if (b2 < 0 || beatsSlot(ns, cnt, curEntNsTbl[b2], curEntCntTbl[b2])) {
                    b2 = idx;
                }
            }
            if (b1 >= 0) {
                snapEnt1Cls = curEntCls[b1];
                snapEnt1Ns = curEntNsTbl[b1];
                snapEnt1Cnt = curEntCntTbl[b1];
            }
            if (b2 >= 0) {
                snapEnt2Cls = curEntCls[b2];
                snapEnt2Ns = curEntNsTbl[b2];
                snapEnt2Cnt = curEntCntTbl[b2];
            }
        }

        // Top-1 tile entity class by total time (tie-break by count).
        snapTe1Cls = null;
        snapTe1Ns = 0L;
        snapTe1Cnt = 0;
        if (curTeCount > 0 && curTeCls != null) {
            int b1 = -1;
            for (int i = 0; i <= curTeUsed; i++) {
                int idx = i < curTeUsed ? i : CLASS_OTHER;
                int cnt = curTeCntTbl[idx];
                if (cnt <= 0) continue;
                long ns = curTeNsTbl[idx];
                if (b1 < 0 || beatsSlot(ns, cnt, curTeNsTbl[b1], curTeCntTbl[b1])) {
                    b1 = idx;
                }
            }
            if (b1 >= 0) {
                snapTe1Cls = curTeCls[b1];
                snapTe1Ns = curTeNsTbl[b1];
                snapTe1Cnt = curTeCntTbl[b1];
            }
        }

        // Top-1 packet class by total time (tie-break by count).
        snapPktTopCls = null;
        snapPktTopNs = 0L;
        snapPktTopCnt = 0;
        if (curPktCount > 0 && curPktCls != null) {
            int b1 = -1;
            for (int i = 0; i <= curPktUsed; i++) {
                int idx = i < curPktUsed ? i : CLASS_OTHER;
                int cnt = curPktCntTbl[idx];
                if (cnt <= 0) continue;
                long ns = curPktNsTbl[idx];
                if (b1 < 0 || beatsSlot(ns, cnt, curPktNsTbl[b1], curPktCntTbl[b1])) {
                    b1 = idx;
                }
            }
            if (b1 >= 0) {
                snapPktTopCls = curPktCls[b1];
                snapPktTopNs = curPktNsTbl[b1];
                snapPktTopCnt = curPktCntTbl[b1];
            }
        }
    }

    static void recordFrame(long frameNs, long packetsNs, long tickNs, int tickCount,
            long setupNs, long uploadNs, long terrainNs, long entitiesNs, long hudNs, long presentNs) {
        recordFrame(frameNs, packetsNs, tickNs, tickCount, setupNs, uploadNs, terrainNs, entitiesNs,
                0L, 0L, 0L, 0L, hudNs, 0L, 0L, presentNs,
                0L, 0L, 0, 0L, 0, 0L, null);
    }

    static void recordFrame(long frameNs, long packetsNs, long tickNs, int tickCount,
            long setupNs, long uploadNs, long terrainNs, long entitiesNs,
            long partNs, long skyNs, long handNs, long lmapNs,
            long hudNs, long guiNs, long fbNs, long presentNs,
            long entCullNs, long flushNs, int flushCount, long texNs,
            int pktCount, long maxPktNs, Class<?> slowestPkt) {
        if (frameNs <= 0L) frameNs = 1L;
        long knownNs = packetsNs + tickNs + setupNs + uploadNs + terrainNs + entitiesNs
                + partNs + skyNs + handNs + lmapNs + hudNs + guiNs + fbNs + presentNs;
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

        boolean beatWin = frameNs > winWorstNs;
        boolean beatTop = topCount < TOP_K || frameNs > topFrameNs[TOP_K - 1];
        if (beatWin || beatTop) {
            snapshotCurrentBreakdowns();
        }

        if (beatWin) {
            winWorstNs = frameNs;
            winPacketsNs = packetsNs;
            winTickNs = tickNs;
            winWorstTicks = tickCount;
            winSetupNs = setupNs;
            winUploadNs = uploadNs;
            winTerrainNs = terrainNs;
            winEntitiesNs = entitiesNs;
            winPartNs = partNs;
            winSkyNs = skyNs;
            winHandNs = handNs;
            winLmapNs = lmapNs;
            winHudNs = hudNs;
            winGuiNs = guiNs;
            winFbNs = fbNs;
            winPresentNs = presentNs;
            winOtherNs = otherNs;
            winWorstGcCount = fGcCount;
            winWorstGcMs = fGcMs;
            winEntCullNs = entCullNs;
            winFlushNs = flushNs;
            winFlushCount = flushCount;
            for (int i = 0; i < FLUSH_COUNT; i++) winFlushReasons[i] = curFlushReasons[i];
            winTexNs = texNs;
            winPktCount = pktCount;
            winMaxPktNs = maxPktNs;
            winSlowestPkt = slowestPkt;
            winPktTopCls = snapPktTopCls;
            winPktTopNs = snapPktTopNs;
            winPktTopCnt = snapPktTopCnt;
            winEntNs = curEntNs;
            winEntCount = curEntCount;
            winEnt1Cls = snapEnt1Cls;
            winEnt1Ns = snapEnt1Ns;
            winEnt1Cnt = snapEnt1Cnt;
            winEnt2Cls = snapEnt2Cls;
            winEnt2Ns = snapEnt2Ns;
            winEnt2Cnt = snapEnt2Cnt;
            winTeNs = curTeNs;
            winTeCount = curTeCount;
            winTe1Cls = snapTe1Cls;
            winTe1Ns = snapTe1Ns;
            winTe1Cnt = snapTe1Cnt;
        }

        if (beatTop) {
            insertTop(frameNs, packetsNs, tickNs, tickCount, setupNs, uploadNs,
                    terrainNs, entitiesNs, partNs, skyNs, handNs, lmapNs,
                    hudNs, guiNs, fbNs, presentNs, otherNs, fGcCount, fGcMs,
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
            long setupNs, long uploadNs, long terrainNs, long entitiesNs,
            long partNs, long skyNs, long handNs, long lmapNs,
            long hudNs, long guiNs, long fbNs, long presentNs,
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
            topPartNs[pos] = topPartNs[pos - 1];
            topSkyNs[pos] = topSkyNs[pos - 1];
            topHandNs[pos] = topHandNs[pos - 1];
            topLmapNs[pos] = topLmapNs[pos - 1];
            topHudNs[pos] = topHudNs[pos - 1];
            topGuiNs[pos] = topGuiNs[pos - 1];
            topFbNs[pos] = topFbNs[pos - 1];
            topPresentNs[pos] = topPresentNs[pos - 1];
            topOtherNs[pos] = topOtherNs[pos - 1];
            topGcCount[pos] = topGcCount[pos - 1];
            topGcMs[pos] = topGcMs[pos - 1];
            topEntCullNs[pos] = topEntCullNs[pos - 1];
            topFlushNs[pos] = topFlushNs[pos - 1];
            topFlushCount[pos] = topFlushCount[pos - 1];
            int dstOff = pos * FLUSH_COUNT;
            int srcOff = (pos - 1) * FLUSH_COUNT;
            for (int r = 0; r < FLUSH_COUNT; r++) topFlushReasons[dstOff + r] = topFlushReasons[srcOff + r];
            topTexNs[pos] = topTexNs[pos - 1];
            topPktCount[pos] = topPktCount[pos - 1];
            topMaxPktNs[pos] = topMaxPktNs[pos - 1];
            topSlowestPkt[pos] = topSlowestPkt[pos - 1];
            topPktTopCls[pos] = topPktTopCls[pos - 1];
            topPktTopNs[pos] = topPktTopNs[pos - 1];
            topPktTopCnt[pos] = topPktTopCnt[pos - 1];
            topEntNs[pos] = topEntNs[pos - 1];
            topEntCount[pos] = topEntCount[pos - 1];
            topEnt1Cls[pos] = topEnt1Cls[pos - 1];
            topEnt1Ns[pos] = topEnt1Ns[pos - 1];
            topEnt1Cnt[pos] = topEnt1Cnt[pos - 1];
            topEnt2Cls[pos] = topEnt2Cls[pos - 1];
            topEnt2Ns[pos] = topEnt2Ns[pos - 1];
            topEnt2Cnt[pos] = topEnt2Cnt[pos - 1];
            topTeNs[pos] = topTeNs[pos - 1];
            topTeCount[pos] = topTeCount[pos - 1];
            topTe1Cls[pos] = topTe1Cls[pos - 1];
            topTe1Ns[pos] = topTe1Ns[pos - 1];
            topTe1Cnt[pos] = topTe1Cnt[pos - 1];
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
        topPartNs[pos] = partNs;
        topSkyNs[pos] = skyNs;
        topHandNs[pos] = handNs;
        topLmapNs[pos] = lmapNs;
        topHudNs[pos] = hudNs;
        topGuiNs[pos] = guiNs;
        topFbNs[pos] = fbNs;
        topPresentNs[pos] = presentNs;
        topOtherNs[pos] = otherNs;
        topGcCount[pos] = gcCount;
        topGcMs[pos] = gcMs;
        topEntCullNs[pos] = entCullNs;
        topFlushNs[pos] = flushNs;
        topFlushCount[pos] = flushCount;
        int off = pos * FLUSH_COUNT;
        for (int r = 0; r < FLUSH_COUNT; r++) topFlushReasons[off + r] = curFlushReasons[r];
        topTexNs[pos] = texNs;
        topPktCount[pos] = pktCount;
        topMaxPktNs[pos] = maxPktNs;
        topSlowestPkt[pos] = slowestPkt;
        topPktTopCls[pos] = snapPktTopCls;
        topPktTopNs[pos] = snapPktTopNs;
        topPktTopCnt[pos] = snapPktTopCnt;
        topEntNs[pos] = curEntNs;
        topEntCount[pos] = curEntCount;
        topEnt1Cls[pos] = snapEnt1Cls;
        topEnt1Ns[pos] = snapEnt1Ns;
        topEnt1Cnt[pos] = snapEnt1Cnt;
        topEnt2Cls[pos] = snapEnt2Cls;
        topEnt2Ns[pos] = snapEnt2Ns;
        topEnt2Cnt[pos] = snapEnt2Cnt;
        topTeNs[pos] = curTeNs;
        topTeCount[pos] = curTeCount;
        topTe1Cls[pos] = snapTe1Cls;
        topTe1Ns[pos] = snapTe1Ns;
        topTe1Cnt[pos] = snapTe1Cnt;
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
                winTerrainNs, winEntitiesNs, winPartNs, winSkyNs, winHandNs, winLmapNs,
                winHudNs, winGuiNs, winFbNs, winPresentNs, winOtherNs,
                winWorstGcCount, winWorstGcMs, winEntCullNs,
                winEntNs, winEntCount, winEnt1Cls, winEnt1Ns, winEnt1Cnt, winEnt2Cls, winEnt2Ns, winEnt2Cnt,
                winTeNs, winTeCount, winTe1Cls, winTe1Ns, winTe1Cnt,
                winFlushNs, winFlushCount, winFlushReasons, 0,
                winTexNs, winPktCount, winMaxPktNs, winSlowestPkt,
                winPktTopCls, winPktTopNs, winPktTopCnt);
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
                    "[Cesium Spikes] Stopped (0 frames recorded). Log: " + path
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
        sb.append("[Cesium Spikes] Summary (").append(totalFrames).append("f, ");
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
                    topUploadNs[i], topTerrainNs[i], topEntitiesNs[i], topPartNs[i], topSkyNs[i],
                    topHandNs[i], topLmapNs[i], topHudNs[i], topGuiNs[i], topFbNs[i], topPresentNs[i],
                    topOtherNs[i], topGcCount[i], topGcMs[i], topEntCullNs[i],
                    topEntNs[i], topEntCount[i], topEnt1Cls[i], topEnt1Ns[i], topEnt1Cnt[i],
                    topEnt2Cls[i], topEnt2Ns[i], topEnt2Cnt[i],
                    topTeNs[i], topTeCount[i], topTe1Cls[i], topTe1Ns[i], topTe1Cnt[i],
                    topFlushNs[i], topFlushCount[i], topFlushReasons, i * FLUSH_COUNT,
                    topTexNs[i], topPktCount[i], topMaxPktNs[i], topSlowestPkt[i],
                    topPktTopCls[i], topPktTopNs[i], topPktTopCnt[i]);
            lines[1 + i] = sb.toString();
        }
        lines[1 + topCount] = "[Cesium Spikes] Full log: " + path;
        return lines;
    }

    private static void appendBreakdown(StringBuilder sb, long pkt, long tick, int ticks,
            long setup, long upl, long ter, long ent, long part, long sky, long hand, long lmap,
            long hud, long gui, long fb, long pres, long oth,
            int gcCount, int gcMs, long entCull,
            long eEntNs, int eEntCount, Class<?> e1Cls, long e1Ns, int e1Cnt, Class<?> e2Cls, long e2Ns, int e2Cnt,
            long eTeNs, int eTeCount, Class<?> te1Cls, long te1Ns, int te1Cnt,
            long flushNs, int flushCount, int[] flushReasons, int flushOff,
            long texNs, int pktCount, long maxPktNs, Class<?> slowestPkt,
            Class<?> topPktCls, long topPktNs, int topPktCnt) {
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
        sb.append(" part=");
        appendMs2(sb, part);
        sb.append(" sky=");
        appendMs2(sb, sky);
        sb.append(" hand=");
        appendMs2(sb, hand);
        sb.append(" lmap=");
        appendMs2(sb, lmap);
        sb.append(" hud=");
        appendMs2(sb, hud);
        sb.append(" gui=");
        appendMs2(sb, gui);
        sb.append(" fb=");
        appendMs2(sb, fb);
        sb.append(" pres=");
        appendMs2(sb, pres);
        sb.append(" oth=");
        appendMs2(sb, oth);
        sb.append(" gc=").append(gcCount).append('/').append(gcMs).append("ms");
        sb.append(" cull=");
        appendMs2(sb, entCull);
        if (eEntCount > 0) {
            sb.append(" eEnt=");
            appendMs2(sb, eEntNs);
            sb.append('(').append(eEntCount);
            if (e1Cnt > 0) {
                sb.append(':');
                appendClassEntry(sb, e1Cls, e1Ns, e1Cnt);
                if (e2Cnt > 0) {
                    sb.append(',');
                    appendClassEntry(sb, e2Cls, e2Ns, e2Cnt);
                }
            }
            sb.append(')');
        }
        if (eTeCount > 0) {
            sb.append(" eTe=");
            appendMs2(sb, eTeNs);
            sb.append('(').append(eTeCount);
            if (te1Cnt > 0) {
                sb.append(':');
                appendClassEntry(sb, te1Cls, te1Ns, te1Cnt);
            }
            sb.append(')');
        }
        sb.append(" fl=");
        appendMs2(sb, flushNs);
        sb.append('(').append(flushCount);
        if (flushCount > 0 && flushReasons != null) {
            boolean any = false;
            for (int k = 0; k < FLUSH_ORDER.length; k++) {
                int r = FLUSH_ORDER[k];
                int n = flushReasons[flushOff + r];
                if (n <= 0) continue;
                sb.append(any ? ',' : ':').append(FLUSH_NAMES[r]).append('=').append(n);
                any = true;
            }
        }
        sb.append(") tex=");
        appendMs2(sb, texNs);
        sb.append(" pkts=").append(pktCount).append("/max=");
        appendMs2(sb, maxPktNs);
        sb.append("ms");
        if (slowestPkt != null) {
            sb.append('[');
            appendShortClassName(sb, slowestPkt);
            sb.append(']');
        }
        if (topPktCnt > 0) {
            sb.append("/top=").append(topPktCnt).append("x(");
            appendMs2(sb, topPktNs);
            sb.append("ms)[");
            appendShortClassName(sb, topPktCls);
            sb.append(']');
        }
    }

    private static void appendClassEntry(StringBuilder sb, Class<?> cls, long ns, int cnt) {
        appendShortClassName(sb, cls);
        sb.append('=');
        appendMs2(sb, ns);
        sb.append('/').append(cnt);
    }

    private static void appendShortClassName(StringBuilder sb, Class<?> cls) {
        if (cls == null) {
            sb.append("OTHER");
            return;
        }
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
                }, "Cesium-SpikeLog-Writer");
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
                System.err.println("[Cesium] Failed to write spike log: " + e.getMessage());
            } finally {
                synchronized (LOG_LOCK) {
                    inFlightWrites--;
                    LOG_LOCK.notifyAll();
                }
            }
        }
    }

    public static void awaitFlush() {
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

    public static void setLogDirForTest(File dir) {
        logDirOverride = dir;
    }

    static void setChatSinkForTest(ChatSink sink) {
        chatSinkOverride = sink;
    }

    public static void resetForTest() {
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
