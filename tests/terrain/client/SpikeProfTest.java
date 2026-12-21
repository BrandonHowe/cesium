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
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Unit tests for Wave 7C SpikeProf and SpikeCommand:
 * - Zero overhead & lazy allocation when disabled
 * - Command parsing (/ntspikes toggle|on [sec]|off|status)
 * - Phase attribution, otherNs clamping, histogram percentiles, Top-5 worst frames
 * - OptiFine M5 238-frame fpsMin sliding window vs 1-second worst frame
 * - Auto-shutoff timer and asynchronous nt-spikes.log file flush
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
            SpikeProf.endEntities();
            SpikeProf.beginHud();
            SpikeProf.endHud();
            SpikeProf.beginPresent();
            SpikeProf.endPresent();
            SpikeProf.recordEntityCull(123_456L);
            SpikeProf.recordFlush(234_567L);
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
        require(offMsg.contains("nt-spikes.log"), "toggle off missing log path: " + offMsg);

        // Manual mode (/ntspikes on 0)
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
        require(logFile.isFile(), "nt-spikes.log was not created");
        String log = new String(Files.readAllBytes(logFile.toPath()), StandardCharsets.UTF_8);
        require(log.contains("=== Native Terrain Spike Session"), "missing session header");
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
        SpikeProf.beginHud();
        SpikeProf.endHud();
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
        require(joined.contains("cull=0.41") && joined.contains("fl=1.20(2)")
                && joined.contains("tex=0.05") && joined.contains("pkts=3/max=8.20ms[SpikeProfTest$FakeSlowPacketTask]"),
                "missing sub-phase attribution in summary:\n" + joined);
        SpikeProf.awaitFlush();
    }

    private static final class FakeSlowPacketTask implements Runnable {
        @Override public void run() {}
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
            tempDir = Files.createTempDirectory("nt-spikes-test").toFile();
            testCommandValidationAndToggle(tempDir);
            testRecordingAttributionAndAutoShutoff(tempDir);
            testRealHooksAndReentrancy(tempDir);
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
        System.out.println("PASS Wave 7C SpikeProf & /ntspikes command");
    }
}
