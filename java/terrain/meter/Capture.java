package terrain.meter;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Locale;

/** One client-side recording. The render thread only appends monotonic intervals. */
final class Capture {
    static final long WARMUP_NS = 4_000_000_000L;
    static final long SAMPLE_NS = 30_000_000_000L;
    static final int CAPACITY = 524_288;
    private final long[] intervals = new long[CAPACITY];
    private final long start;
    private long previous, elapsed;
    private boolean measuring;
    private int count;

    Capture(long now) { start = now; }

    // A sample spans two consecutive render tick starts, including any
    // presentation waits, GC pauses and game ticks that fell between them.
    boolean frame(long now) {
        if (!measuring) {
            if (now - start >= WARMUP_NS) {
                previous = now;
                measuring = true;
            }
            return false;
        }
        long delta = now - previous;
        if (delta > 0 && count < intervals.length) {
            previous = now;
            intervals[count++] = delta;
            elapsed += delta;
        }
        return elapsed >= SAMPLE_NS || count == intervals.length;
    }

    int size() { return count; }
    String reason() { return elapsed >= SAMPLE_NS ? "timer" : "capacity"; }

    static final class Report {
        final String summary;
        final Path path;
        Report(String summary, Path path) {
            this.summary = summary;
            this.path = path;
        }
    }

    // Run off the game thread, after the capture has been detached. The
    // settings object contains only numeric and boolean graphics options.
    Report save(Path folder, String settings, String reason) throws IOException {
        if (count == 0) throw new IllegalStateException("Empty capture");
        long[] sorted = Arrays.copyOf(intervals, count);
        Arrays.sort(sorted);
        double fps = count * 1e9 / elapsed;
        double p50 = 1e-6 * sorted[(count - 1) / 2];
        double p99 = 1e-6 * sorted[(99 * count - 1) / 100];
        Files.createDirectories(folder);
        String time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Path temp = Files.createTempFile(folder, "frames-" + time + "-", ".part");
        String name = temp.getFileName().toString();
        Path output = folder.resolve(name.substring(0, name.length() - 5) + ".json");
        try {
            write(temp, settings, reason, fps, p50, p99);
            try {
                Files.move(temp, output, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, output);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        String summary = String.format(Locale.ROOT, "%.1fs, %.0f FPS, p50 %.2f ms, p99 %.2f ms",
                elapsed * 1e-9, fps, p50, p99);
        return new Report(summary, output);
    }

    private void write(Path output, String settings, String reason, double fps, double p50, double p99)
            throws IOException {
        try (BufferedWriter file = Files.newBufferedWriter(output, StandardCharsets.UTF_8)) {
            file.write("{\n  \"format\": 1,\n  \"settings\": " + settings + ",\n");
            file.write("  \"end\": \"" + reason + "\",\n");
            file.write(String.format(Locale.ROOT,
                    "  \"frames\": %d, \"duration_ns\": %d, \"fps\": %.4f, \"p50_ms\": %.5f, \"p99_ms\": %.5f,\n",
                    count, elapsed, fps, p50, p99));
            file.write("  \"frame_ns\": [");
            for (int i = 0; i < count; ++i) {
                if (i != 0) file.write(',');
                if ((i & 15) == 0) file.write("\n    ");
                file.write(Long.toString(intervals[i]));
            }
            file.write("\n  ]\n}\n");
        }
    }
}
