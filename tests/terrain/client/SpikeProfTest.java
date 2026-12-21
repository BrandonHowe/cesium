package terrain.client;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import com.google.common.util.concurrent.ListenableFuture;
import net.minecraft.network.INetHandler;
import net.minecraft.network.Packet;
import net.minecraft.network.PacketBuffer;
import net.minecraft.network.PacketThreadUtil;
import net.minecraft.network.ThreadQuickExitException;
import net.minecraft.util.IThreadListener;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Unit tests for SpikeProf and SpikeCommand:
 * - Zero overhead & lazy allocation when disabled
 * - Command parsing (/cesiumspikes toggle|on [sec]|off|status)
 * - Phase attribution, otherNs clamping, histogram percentiles, Top-5 worst frames
 * - OptiFine M5 238-frame fpsMin sliding window vs 1-second worst frame
 * - Auto-shutoff timer and asynchronous cesium-spikes.log file flush
 * - Real hook entry/exit flow & reentrancy safety
 */
public final class SpikeProfTest {
    private SpikeProfTest() {}

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static String join(String[] lines) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) sb.append('\n');
            sb.append(lines[i]);
        }
        return sb.toString();
    }

    private static void testZeroOverheadWhenOff() {
        require(!SpikeProf.enabled, "must be off by default");
        require(!SpikeProf.isActive(), "must not be active by default");
        require(!SpikeProf.isAllocatedForTest(), "buffers must not allocate before first enable");

        for (int i = 0; i < 1000; i++) {
            SpikeProf.frameStart();
            SpikeProf.beginPackets();
            SpikeProf.endPackets();
            SpikeProf.beginTick();
            SpikeProf.endTick();
            SpikeProf.beginSetup();
            SpikeProf.endSetup();
            SpikeProf.beginUpload();
            SpikeProf.endUpload();
            SpikeProf.beginTerrain();
            SpikeProf.endTerrain();
            SpikeProf.beginEntities();
            SpikeProf.beginEntity(new FakeEntityPlayer());
            SpikeProf.endEntity();
            SpikeProf.beginTileEntity(new FakeTileSkull());
            SpikeProf.endTileEntity();
            SpikeProf.endEntities();
            SpikeProf.beginParticles();
            SpikeProf.endParticles();
            SpikeProf.beginSky();
            SpikeProf.endSky();
            SpikeProf.beginHand();
            SpikeProf.endHand();
            SpikeProf.beginLightmap();
            SpikeProf.endLightmap();
            SpikeProf.beginHud();
            SpikeProf.endHud();
            SpikeProf.beginGui();
            SpikeProf.endGui();
            SpikeProf.beginFb();
            SpikeProf.endFb();
            SpikeProf.beginPresent();
            SpikeProf.endPresent();
            SpikeProf.recordEntityCull(123_456L);
            SpikeProf.recordFlush(234_567L);
            SpikeProf.recordFlush(234_567L, SpikeProf.FLUSH_RING);
            SpikeProf.recordTex(345_678L);
            SpikeProf.recordScheduledTask(5_000_000L, null, null);
            long ret = SpikeProf.frameEnd(1_234_567L);
            require(ret == 1_234_567L, "frameEnd must return exact frameNs");
        }
        require(!SpikeProf.isAllocatedForTest(), "off fast-path must never allocate buffers");
        require(SpikeProf.totalFramesForTest() == 0L, "off fast-path must not record frames");
    }

    private static void testCommandValidationAndToggle(File tempDir) {
        SpikeProf.setLogDirForTest(tempDir);
        SpikeProf.resetForTest();

        String stOff = join(SpikeCommand.execute(new String[] {"status"}));
        require(stOff.contains("OFF"), "expected OFF status: " + stOff);

        String badNum = join(SpikeCommand.execute(new String[] {"on", "abc"}));
        require(badNum.contains("Invalid duration") && !SpikeProf.isActive(), "bad duration accepted: " + badNum);

        String negNum = join(SpikeCommand.execute(new String[] {"on", "-5"}));
        require(negNum.contains(">= 0") && !SpikeProf.isActive(), "negative duration accepted: " + negNum);

        String unknown = join(SpikeCommand.execute(new String[] {"bogus"}));
        require(unknown.contains("Usage") && !SpikeProf.isActive(), "unknown subcommand accepted: " + unknown);

        // Toggle ON -> defaults to 30s auto-off.
        String onMsg = join(SpikeCommand.execute(new String[0]));
        require(onMsg.contains("30s auto-off") && SpikeProf.isActive(), "toggle on failed: " + onMsg);
        SpikeProf.frameStart();
        require(SpikeProf.enabled && SpikeProf.isAllocatedForTest(), "frameStart failed to arm session");
        require(SpikeProf.sessionDurationSecForTest() == 30, "default duration should be 30s");

        String stOn = join(SpikeCommand.execute(new String[] {"status"}));
        require(stOn.contains("ON") && stOn.contains("left"), "active status wrong: " + stOn);

        // Toggle OFF -> stops immediately.
        String offMsg = join(SpikeCommand.execute(new String[] {"toggle"}));
        require(!SpikeProf.enabled && !SpikeProf.isActive(), "toggle off failed");
        require(offMsg.contains("cesium-spikes.log"), "toggle off missing log path: " + offMsg);

        // Manual mode (/cesiumspikes on 0)
        String manualMsg = join(SpikeCommand.execute(new String[] {"on", "0"}));
        require(manualMsg.contains("manual off"), "manual mode message wrong: " + manualMsg);
        SpikeProf.frameStart();
        require(SpikeProf.enabled && SpikeProf.sessionDurationSecForTest() == 0, "manual duration not 0");
        String stManual = join(SpikeCommand.execute(new String[] {"status"}));
        require(stManual.contains("manual off"), "manual status wrong: " + stManual);
        SpikeCommand.execute(new String[] {"off"});
        require(!SpikeProf.enabled && !SpikeProf.isActive(), "off failed");
    }

    private static void testRecordingAttributionAndAutoShutoff(File tempDir) throws Exception {
        SpikeProf.setLogDirForTest(tempDir);
        File logFile = SpikeProf.logFile();
        if (logFile.exists()) logFile.delete();
        SpikeProf.resetForTest();

        final List<String> autoChat = new ArrayList<>();
        SpikeProf.setChatSinkForTest(new SpikeProf.ChatSink() {
            @Override public void send(String[] lines) {
                autoChat.addAll(Arrays.asList(lines));
            }
        });

        SpikeCommand.execute(new String[] {"on", "3"});
        SpikeProf.frameStart();
        require(SpikeProf.enabled, "session should be enabled");

        // Second 1: 1 spike at frame 0 (12.50 ms, entities-heavy), then 260 normal frames @ 3.80 ms (~1000.5 ms total)
        // Because 260 > 238, the 12.50 ms spike drops out of OptiFine's 238-frame window by the end of second 1!
        SpikeProf.recordFrame(12_500_000L, 100_000L, 0L, 0, 500_000L, 200_000L,
                1_000_000L, 9_500_000L, 300_000L, 500_000L);
        for (int i = 0; i < 260; i++) {
            SpikeProf.recordFrame(3_800_000L, 50_000L, 0L, 0, 300_000L, 100_000L,
                    800_000L, 1_000_000L, 200_000L, 1_000_000L);
        }
        require(SpikeProf.enabled, "should still be active after 1s");

        // Second 2: 245 normal frames @ 4.00 ms + 1 huge spike near the end (28.40 ms, 2 ticks)
        for (int i = 0; i < 245; i++) {
            SpikeProf.recordFrame(4_000_000L, 50_000L, 0L, 0, 300_000L, 100_000L,
                    800_000L, 1_000_000L, 200_000L, 1_200_000L);
        }
        SpikeProf.recordFrame(28_400_000L, 400_000L, 22_000_000L, 2, 500_000L, 100_000L,
                1_000_000L, 1_500_000L, 300_000L, 1_600_000L);
        require(SpikeProf.enabled, "should still be active after 2s");

        // Second 3: 4 more distinct spikes (15.00, 9.20, 6.80, 5.50 ms) + normal frames to cross 3.0s auto-shutoff
        SpikeProf.recordFrame(15_000_000L, 100_000L, 0L, 0, 400_000L, 100_000L,
                800_000L, 1_000_000L, 200_000L, 12_000_000L);
        SpikeProf.recordFrame(9_200_000L, 100_000L, 0L, 0, 6_500_000L, 100_000L,
                800_000L, 700_000L, 200_000L, 500_000L);
        SpikeProf.recordFrame(6_800_000L, 100_000L, 0L, 0, 300_000L, 100_000L,
                4_500_000L, 800_000L, 200_000L, 500_000L);
        SpikeProf.recordFrame(5_500_000L, 100_000L, 0L, 0, 300_000L, 100_000L,
                800_000L, 800_000L, 2_500_000L, 500_000L);
        for (int i = 0; i < 300 && SpikeProf.enabled; i++) {
            SpikeProf.recordFrame(4_000_000L, 50_000L, 0L, 0, 300_000L, 100_000L,
                    800_000L, 1_000_000L, 200_000L, 1_200_000L);
        }

        require(!SpikeProf.enabled && !SpikeProf.isActive(), "auto-shutoff did not fire at 3s");
        require(SpikeProf.topCountForTest() == 5, "expected 5 top spikes, got " + SpikeProf.topCountForTest());
        require(SpikeProf.topFrameNsForTest(0) == 28_400_000L, "top #1 wrong");
        require(SpikeProf.topFrameNsForTest(1) == 15_000_000L, "top #2 wrong");
        require(SpikeProf.topFrameNsForTest(2) == 12_500_000L, "top #3 wrong");
        require(SpikeProf.topFrameNsForTest(3) == 9_200_000L, "top #4 wrong");
        require(SpikeProf.topFrameNsForTest(4) == 6_800_000L, "top #5 wrong");

        // Verify chat summary sent automatically on shutoff.
        String summary = join(autoChat.toArray(new String[autoChat.size()]));
        require(summary.contains("Summary") && summary.contains("p50") && summary.contains("p95")
                && summary.contains("p99") && summary.contains("max 28.40ms"), "summary missing percentiles: " + summary);
        require(summary.contains("#1 @2s 28.40ms") && summary.contains("tick=22.00(2)")
                && summary.contains("oth=1.00"), "top #1 breakdown wrong: " + summary);
        require(summary.contains("#2 @3s 15.00ms") && summary.contains("pres=12.00"),
                "top #2 breakdown wrong: " + summary);
        require(summary.contains("#3 @1s 12.50ms") && summary.contains("ent=9.50"),
                "top #3 breakdown wrong: " + summary);
        require(summary.contains("#5 @3s 6.80ms") && summary.contains("ter=4.50"),
                "top #5 breakdown wrong: " + summary);

        // Verify async log file written cleanly to disk.
        SpikeProf.awaitFlush();
        require(logFile.isFile(), "cesium-spikes.log was not created");
        String log = new String(Files.readAllBytes(logFile.toPath()), StandardCharsets.UTF_8);
        require(log.contains("=== Cesium Spike Session"), "missing session header");
        // Second 1 had 12.50ms (80 fps) at frame 0, then 260 frames @ 3.80ms (avg=261 fps),
        // so min1s=80fps while OptiFine's 238-frame ofMin clamps at avgFps (261fps)!
        require(log.contains("[  1s]") && log.contains("min1s=80fps") && log.contains("ofMin=261fps"),
                "second 1 min1s vs ofMin mismatch:\n" + log);
        // Second 2 had 28.40ms (35 fps) right at the end, so both min1s=35fps and ofMin=35fps!
        require(log.contains("[  2s]") && log.contains("min1s=35fps") && log.contains("ofMin=35fps"),
                "second 2 min1s/ofMin mismatch:\n" + log);
        require(log.contains("[  3s") && log.contains("--- Summary ---"), "missing second 3 or summary:\n" + log);
    }

    private static void testRealHooksAndReentrancy(File tempDir) {
        SpikeProf.setLogDirForTest(tempDir);
        SpikeProf.resetForTest();
        SpikeProf.start(0);
        SpikeProf.frameStart();
        require(SpikeProf.enabled, "expected enabled");

        // Exercise every live hook including nested calls and unmatched end calls.
        SpikeProf.endPackets(); // harmless when depth == 0
        SpikeProf.beginPackets();
        SpikeProf.beginPackets();
        SpikeProf.endPackets();
        SpikeProf.endPackets();

        SpikeProf.beginTick();
        SpikeProf.endTick();
        SpikeProf.beginTick();
        SpikeProf.endTick();

        SpikeProf.beginSetup();
        SpikeProf.endSetup();
        SpikeProf.beginUpload();
        SpikeProf.endUpload();
        SpikeProf.beginTerrain();
        SpikeProf.endTerrain();
        SpikeProf.beginEntities();
        SpikeProf.endEntities();
        SpikeProf.beginParticles();
        SpikeProf.endParticles();
        SpikeProf.beginSky();
        SpikeProf.endSky();
        SpikeProf.beginHand();
        SpikeProf.endHand();
        SpikeProf.beginLightmap();
        SpikeProf.endLightmap();
        SpikeProf.beginHud();
        SpikeProf.endHud();
        SpikeProf.beginGui();
        SpikeProf.endGui();
        SpikeProf.beginFb();
        SpikeProf.endFb();
        SpikeProf.beginPresent();
        SpikeProf.endPresent();
        SpikeProf.recordEntityCull(410_000L);
        SpikeProf.recordFlush(600_000L);
        SpikeProf.recordFlush(600_000L);
        SpikeProf.recordTex(50_000L);
        SpikeProf.recordScheduledTask(300_000L, null, null);
        SpikeProf.recordScheduledTask(8_200_000L, Executors.callable(new FakeSlowPacketTask()), null);

        // Also exercise live runScheduledTask wrapper with a real FutureTask.
        Logger logger = LogManager.getLogger(SpikeProfTest.class);
        FutureTask<String> ft = new FutureTask<>(new Callable<String>() {
            @Override public String call() {
                return "ok";
            }
        });
        Object ftRes = SpikeProf.runScheduledTask(ft, logger);
        require("ok".equals(ftRes), "runScheduledTask failed to execute FutureTask");

        long out = SpikeProf.frameEnd(2_500_000L);
        require(out == 2_500_000L, "frameEnd mutated duration");
        String[] summary = SpikeProf.stop();
        String joined = join(summary);
        require(SpikeProf.totalFramesForTest() == 1L, "expected 1 recorded frame");
        require(joined.contains("(2)") && joined.contains("2.50ms"), "missing tick count or frame ms: " + joined);
        require(joined.contains("cull=0.41") && joined.contains("fl=1.20(2:oth=2)")
                && joined.contains("tex=0.05")
                && joined.contains("pkts=3/max=8.20ms[SpikeProfTest$FakeSlowPacketTask]/top=1x(8.20ms)[SpikeProfTest$FakeSlowPacketTask]"),
                "missing sub-phase attribution in summary:\n" + joined);
        SpikeProf.awaitFlush();
    }

    private static final class FakeSlowPacketTask implements Runnable {
        @Override public void run() {}
    }

    private static final class FakeEntityPlayer {}
    private static final class FakeEntityArmorStand {}
    private static final class FakeEntityItem {}
    private static final class FakeTileSkull {}
    private static final class FakeTileSign {}

    private static class FakePacketBase implements Packet<INetHandler> {
        @Override public void func_148837_a(PacketBuffer buf) {}
        @Override public void func_148840_b(PacketBuffer buf) {}
        @Override public void func_148833_a(INetHandler handler) {}
    }
    private static final class FakeChunkPacket extends FakePacketBase {}
    private static final class FakeTeleportPacket extends FakePacketBase {}

    private static final class FakeOptiFinePacketRunnable implements Runnable {
        final Packet<?> val$packetIn;
        FakeOptiFinePacketRunnable(Packet<?> pkt) { this.val$packetIn = pkt; }
        @Override public void run() {}
    }

    private static void testEntityAndTileBreakdownAndOverflow(File tempDir) {
        SpikeProf.setLogDirForTest(tempDir);
        SpikeProf.resetForTest();
        SpikeProf.start(0);
        SpikeProf.frameStart();

        // Top-2 entity attribution + nested beginEntity must NOT double-count.
        SpikeProf.beginEntity(new FakeEntityPlayer());
        SpikeProf.beginEntity(new FakeEntityArmorStand()); // nested draw inside player
        SpikeProf.endEntity();
        SpikeProf.endEntity();
        SpikeProf.endEntity(); // stray unbalanced exit is harmless

        SpikeProf.recordEntitySample(FakeEntityPlayer.class, 4_810_000L);
        SpikeProf.recordEntitySample(FakeEntityArmorStand.class, 1_120_000L);
        SpikeProf.recordEntitySample(FakeEntityArmorStand.class, 500_000L);
        SpikeProf.recordEntitySample(FakeEntityItem.class, 200_000L);

        // Tile entity attribution + nested beginTileEntity safety.
        SpikeProf.beginTileEntity(new FakeTileSkull());
        SpikeProf.beginTileEntity(new FakeTileSign());
        SpikeProf.endTileEntity();
        SpikeProf.endTileEntity();
        SpikeProf.recordTileEntitySample(FakeTileSkull.class, 710_000L);
        SpikeProf.recordTileEntitySample(FakeTileSign.class, 140_000L);

        SpikeProf.frameEnd(9_000_000L);
        String s1 = join(SpikeProf.stop());
        // Total entities = 1 (nested outer player) + 1 (player) + 2 (armor stand) + 1 (item) = 5.
        require(s1.contains("eEnt=") && s1.contains("(5:SpikeProfTest$FakeEntityPlayer=")
                && s1.contains("/2,SpikeProfTest$FakeEntityArmorStand=1.62/2)"),
                "entity breakdown wrong:\n" + s1);
        require(s1.contains("eTe=") && s1.contains("(3:SpikeProfTest$FakeTileSkull=")
                && s1.contains("/2)"),
                "tile entity breakdown wrong:\n" + s1);
        SpikeProf.awaitFlush();

        // Overflow (>16 distinct classes) goes into 17th OTHER bucket cleanly.
        SpikeProf.resetForTest();
        SpikeProf.start(0);
        SpikeProf.frameStart();
        Class<?>[] sixteen = {
                Byte.class, Short.class, Integer.class, Long.class, Float.class, Double.class,
                Boolean.class, Character.class, String.class, Object.class, Number.class,
                Void.class, Thread.class, StringBuilder.class, StringBuffer.class, Math.class
        };
        for (int i = 0; i < sixteen.length; i++) {
            SpikeProf.recordEntitySample(sixteen[i], 10_000L);
            SpikeProf.recordTileEntitySample(sixteen[i], 10_000L);
        }
        // 17th & 18th classes overflow into OTHER with heavy duration so OTHER wins top slot!
        SpikeProf.recordEntitySample(FakeEntityPlayer.class, 2_000_000L);
        SpikeProf.recordEntitySample(FakeEntityArmorStand.class, 1_500_000L);
        SpikeProf.recordTileEntitySample(FakeTileSkull.class, 1_200_000L);
        SpikeProf.recordTileEntitySample(FakeTileSign.class, 800_000L);
        SpikeProf.frameEnd(6_000_000L);
        String s2 = join(SpikeProf.stop());
        require(s2.contains("eEnt=3.66(18:OTHER=3.50/2,"), "entity overflow OTHER wrong:\n" + s2);
        require(s2.contains("eTe=2.16(18:OTHER=2.00/2)"), "tile entity overflow OTHER wrong:\n" + s2);
        SpikeProf.awaitFlush();
    }

    private static void testFlushReasonBreakdown(File tempDir) {
        SpikeProf.setLogDirForTest(tempDir);
        SpikeProf.resetForTest();
        SpikeProf.start(0);
        SpikeProf.frameStart();

        for (int i = 0; i < 12; i++) SpikeProf.recordFlush(5_000L, SpikeProf.FLUSH_RING);
        for (int i = 0; i < 4; i++) SpikeProf.recordFlush(10_000L, SpikeProf.FLUSH_MESH);
        SpikeProf.recordFlush(10_000L, SpikeProf.FLUSH_DRAW);
        SpikeProf.recordFlush(10_000L, SpikeProf.FLUSH_TEX);
        SpikeProf.recordFlush(10_000L, SpikeProf.FLUSH_TEX);
        SpikeProf.recordFlush(10_000L, SpikeProf.FLUSH_LIST);
        SpikeProf.recordFlush(10_000L, SpikeProf.FLUSH_FRAME);
        SpikeProf.recordFlush(10_000L, SpikeProf.FLUSH_SHADOW);
        SpikeProf.recordFlush(10_000L, SpikeProf.FLUSH_OTHER);
        SpikeProf.recordFlush(10_000L, 999); // invalid reason -> FLUSH_OTHER

        SpikeProf.frameEnd(5_000_000L);
        String summary = join(SpikeProf.stop());
        require(summary.contains("fl=0.18(24:ring=12,mesh=4,draw=1,tex=2,list=1,fr=1,shd=1,oth=2)"),
                "flush reason breakdown wrong:\n" + summary);
        SpikeProf.awaitFlush();
    }

    private static void testPacketUnwrappingAndFloodTop(File tempDir) {
        SpikeProf.setLogDirForTest(tempDir);
        SpikeProf.resetForTest();
        SpikeProf.start(0);
        SpikeProf.frameStart();

        // Capture a real net.minecraft.network.PacketThreadUtil$1 instance!
        final Runnable[] captured = new Runnable[1];
        IThreadListener listener = new IThreadListener() {
            @Override public ListenableFuture<Object> func_152344_a(Runnable r) {
                captured[0] = r;
                return null;
            }
            @Override public boolean func_152345_ab() { return false; }
        };
        try {
            PacketThreadUtil.func_180031_a(new FakeChunkPacket(), null, listener);
        } catch (ThreadQuickExitException expected) {
            // Expected control-flow throw from PacketThreadUtil.
        }
        require(captured[0] != null, "failed to capture PacketThreadUtil$1");
        require("net.minecraft.network.PacketThreadUtil$1".equals(captured[0].getClass().getName()),
                "unexpected runnable class: " + captured[0].getClass().getName());

        // Verify live runScheduledTask unwraps FutureTask -> RunnableAdapter -> PacketThreadUtil$1 -> FakeChunkPacket.
        Logger logger = LogManager.getLogger(SpikeProfTest.class);
        FutureTask<Object> ft = new FutureTask<>(Executors.callable(captured[0]));
        SpikeProf.runScheduledTask(ft, logger);
        // Verify OptiFine-style val$packetIn synthetic runnable also unwraps via type scan!
        Object ofCallable = Executors.callable(new FakeOptiFinePacketRunnable(new FakeTeleportPacket()));
        Class<?> unwrappedOf = SpikeProf.unwrapTaskClass(ofCallable, null);
        require(unwrappedOf == FakeTeleportPacket.class,
                "OptiFine-style packet runnable failed to unwrap: " + unwrappedOf);

        // Simulate 1 slow chunk packet (3.01ms) + 142 flood teleport packets (total 4.12ms).
        SpikeProf.recordScheduledTask(3_010_000L, Executors.callable(captured[0]), null);
        for (int i = 0; i < 142; i++) {
            long dt = i < 141 ? 29_000L : 31_000L; // 141*29000 + 31000 = 4,120,000 ns = 4.12 ms
            SpikeProf.recordScheduledTask(dt, ofCallable, null);
        }

        SpikeProf.frameEnd(10_000_000L);
        String summary = join(SpikeProf.stop());
        require(summary.contains("pkts=144/max=3.01ms[SpikeProfTest$FakeChunkPacket]/top=142x(4.12ms)[SpikeProfTest$FakeTeleportPacket]"),
                "packet unwrapping/flood top wrong:\n" + summary);
        SpikeProf.awaitFlush();
    }

    private static void testOthSubPhaseNonOverlapping(File tempDir) {
        SpikeProf.setLogDirForTest(tempDir);
        SpikeProf.resetForTest();
        SpikeProf.start(0);
        SpikeProf.frameStart();

        // Populate sub-phases inside ent (entCull/eEnt/eTe) and side-costs (fl/tex):
        // NONE of those should be subtracted from oth!
        SpikeProf.recordEntityCull(400_000L);
        SpikeProf.recordEntitySample(FakeEntityPlayer.class, 1_500_000L);
        SpikeProf.recordTileEntitySample(FakeTileSkull.class, 500_000L);
        SpikeProf.recordFlush(200_000L, SpikeProf.FLUSH_RING);
        SpikeProf.recordTex(300_000L);

        // 14 non-overlapping top-level phases summing to 13.50 ms out of 15.00 ms -> oth must be exactly 1.50 ms!
        SpikeProf.recordFrame(15_000_000L,
                1_000_000L, 2_000_000L, 1,   // pkt=1.00, tick=2.00(1)
                500_000L, 500_000L,          // setup=0.50, upl=0.50
                1_000_000L, 3_000_000L,      // ter=1.00, ent=3.00
                1_200_000L, 800_000L,        // part=1.20, sky=0.80
                400_000L, 300_000L,          // hand=0.40, lmap=0.30
                700_000L, 600_000L,          // hud=0.70, gui=0.60
                500_000L, 1_000_000L,        // fb=0.50, pres=1.00
                400_000L, 200_000L, 1, 300_000L,
                0, 0L, null);

        // Second frame where sum > frameNs: oth must clamp cleanly at 0.00!
        SpikeProf.recordFrame(2_000_000L,
                1_000_000L, 1_000_000L, 1,
                500_000L, 500_000L, 500_000L, 500_000L,
                500_000L, 500_000L, 500_000L, 500_000L,
                500_000L, 500_000L, 500_000L, 500_000L,
                0L, 0L, 0, 0L, 0, 0L, null);

        String summary = join(SpikeProf.stop());
        require(summary.contains("part=1.20 sky=0.80 hand=0.40 lmap=0.30 hud=0.70 gui=0.60 fb=0.50 pres=1.00 oth=1.50"),
                "sub-phase oth attribution wrong:\n" + summary);
        require(summary.contains("#2 @1s 2.00ms:") && summary.contains("oth=0.00"),
                "clamped oth=0.00 missing:\n" + summary);
        SpikeProf.awaitFlush();
    }

    private static void testFormattingAndHistogram() {
        StringBuilder sb = new StringBuilder();
        SpikeProf.appendMs2(sb, 0L);
        sb.append('|');
        SpikeProf.appendMs2(sb, 50_000L);
        sb.append('|');
        SpikeProf.appendMs2(sb, 8_476_000L);
        sb.append('|');
        SpikeProf.appendMs2(sb, 123_004_000L);
        require("0.00|0.05|8.48|123.00".equals(sb.toString()), "appendMs2 wrong: " + sb);

        require(SpikeProf.histBucket(0L) == 0, "hist bucket 0");
        require(SpikeProf.histBucket(1_250_000L) == 125, "hist bucket 1.25ms");
        require(SpikeProf.histBucket(25_000_000L) == 2050, "hist bucket 25ms");
        require(SpikeProf.histBucket(220_000_000L) == 3100, "hist bucket 220ms");
        require(SpikeProf.histBucket(10_000_000_000L) == 4095, "hist bucket clamp");
    }

    public static void run() {
        File tempDir = null;
        try {
            testZeroOverheadWhenOff();
            testFormattingAndHistogram();
            tempDir = Files.createTempDirectory("cesium-spikes-test").toFile();
            testCommandValidationAndToggle(tempDir);
            testRecordingAttributionAndAutoShutoff(tempDir);
            testRealHooksAndReentrancy(tempDir);
            testEntityAndTileBreakdownAndOverflow(tempDir);
            testFlushReasonBreakdown(tempDir);
            testPacketUnwrappingAndFloodTop(tempDir);
            testOthSubPhaseNonOverlapping(tempDir);
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            SpikeProf.resetForTest();
            SpikeProf.setChatSinkForTest(null);
            SpikeProf.setLogDirForTest(null);
            if (tempDir != null) {
                File[] files = tempDir.listFiles();
                if (files != null) {
                    for (File f : files) f.delete();
                }
                tempDir.delete();
            }
        }
        System.out.println("PASS SpikeProf & /cesiumspikes command");
    }
}
