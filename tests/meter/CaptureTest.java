package terrain.meter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public final class CaptureTest {
    public static void main(String[] args) throws Exception {
        Path path = Paths.get(args[0]);
        String options = "{\"width\":1920,\"height\":1080,\"fullscreen\":true,\"vsync\":false," +
                "\"limit\":260,\"vbo\":true,\"chunks\":16,\"fancy\":true,\"fov\":95.0," +
                "\"gui\":2,\"particles\":0,\"clouds\":0,\"mipmaps\":4,\"ao\":2}";
        long anchor = Long.MAX_VALUE - Capture.WARMUP_NS - 100;
        Capture run = new Capture(anchor);
        assert !run.frame(anchor + Capture.WARMUP_NS - 1);
        long first = anchor + Capture.WARMUP_NS;
        assert !run.frame(first);
        assert !run.frame(first);
        assert !run.frame(first - 1);
        assert run.size() == 0;
        // Monotonic arithmetic is valid across System.nanoTime's signed wrap.
        for (int i = 1; i <= 3000; ++i)
            assert run.frame(first + i * 10_000_000L) == (i == 3000);
        assert run.size() == 3000 && "timer".equals(run.reason());
        Capture.Report report = run.save(path, options, run.reason());
        assert report.summary.equals("30.0s, 100 FPS, p50 10.00 ms, p99 10.00 ms");
        assert Files.size(report.path) > 24000;
        Capture variable = new Capture(0);
        variable.frame(Capture.WARMUP_NS);
        long t = Capture.WARMUP_NS;
        for (int i = 1; i <= 100; ++i) variable.frame(t += i * 1_000_000L);
        Capture.Report tail = variable.save(path, options, "manual");
        assert tail.summary.endsWith("p50 50.00 ms, p99 99.00 ms");
        assert !tail.path.equals(report.path);
        Capture fast = new Capture(0);
        for (int i = 0; i <= Capture.CAPACITY; ++i)
            assert fast.frame(Capture.WARMUP_NS + i) == (i == Capture.CAPACITY);
        assert "capacity".equals(fast.reason());
        boolean refused = false;
        try { new Capture(0).save(path, "{}", "manual"); }
        catch (IllegalStateException expected) { refused = true; }
        assert refused;
        System.out.println("PASS frame recorder warmup, timer wrap, manual stop, percentiles and capacity");
    }
}
