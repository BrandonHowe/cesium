package terrain.client;

import java.util.Arrays;
import java.util.Locale;

/** Rolling interval between render ticks, including waits (e.g. V-Sync). */
final class FrameTimes {
    private final long[] samples = new long[512];
    private final long[] sorted = new long[samples.length];
    private long last, nextUpdate;
    private int size, cursor;
    private String text = "";

    void reset() {
        last = nextUpdate = size = cursor = 0;
        text = "";
    }

    void start(long now) {
        if (last != 0 && now > last) {
            samples[cursor] = now - last;
            cursor = (cursor + 1) % samples.length;
            if (size < samples.length) size++;
        }
        last = now;
    }

    String describe(long now) {
        if (size == 0) return "Sampling frame times";
        if (now >= nextUpdate || text.isEmpty()) {
            System.arraycopy(samples, 0, sorted, 0, size);
            Arrays.sort(sorted, 0, size);
            text = String.format(Locale.ROOT, "Frames (%d) p50 %.2f / p99 %.2f ms", size,
                    sorted[(size - 1) / 2] * 1e-6, sorted[(99 * size - 1) / 100] * 1e-6);
            nextUpdate = now + 500_000_000L;
        }
        return text;
    }
}
