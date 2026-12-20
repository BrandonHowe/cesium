package terrain.client;

import java.util.Arrays;
import java.util.Locale;
import net.minecraft.client.Minecraft;

/** Balanced blocks of full game frames. Skip the first few intervals after every switch. */
final class Benchmark {
    private static final String[] PATHS = {"still", "turn", "flight", "ground"};
    private final int scene;
    private final boolean moving, ground;
    private final boolean gpu = Boolean.getBoolean("terrain.gpu");
    private final boolean nativeMulti = NativeTerrain.multiDraw;
    private final boolean normalQuads = NativeTerrain.quads;
    private final String[] labels = Boolean.getBoolean("terrain.variants")
            ? new String[]{"vanilla", "indexed", "indirect", "quads"} : new String[]{"vanilla", "regions"};
    private final int[] order = labels.length == 4
            ? new int[]{0,1,3,2, 1,2,0,3, 2,3,1,0, 3,0,2,1} : new int[]{0,1,1,0};
    private final int warmup = gpu ? 768 : 128;
    private final int skip = gpu ? 12 : 4;
    private final int block = gpu ? 96 : 32;
    private final int rounds = labels.length * (gpu ? 12 : 8);
    private final int samples = block * rounds / labels.length;
    private final long[][] times = new long[labels.length][samples];
    private final long[][] setups = new long[labels.length][samples];
    private final long[][] submits = new long[labels.length][samples];
    private final int[] counts = new int[labels.length];
    private final int[] draws = new int[labels.length];
    private final int[] sections = new int[labels.length];
    private final long[] mesh = new long[labels.length], skipped = new long[labels.length];
    private int frames, mode, stable;
    private boolean waiting;
    private double centerX, centerY, centerZ;
    private long before;

    Benchmark(int scene) {
        this.scene = scene;
        ground = scene == 3;
        moving = scene > 0;
        waiting = !ground && scene < 2 && Boolean.getBoolean("terrain.hills");
    }

    private void report(int i) {
        if (counts[i] != samples) throw new AssertionError("NT_TEST missing frames");
        long sum = 0;
        for (long elapsed : times[i]) sum += elapsed;
        Arrays.sort(times[i]);
        Arrays.sort(setups[i]);
        Arrays.sort(submits[i]);
        System.out.printf(Locale.ROOT, "NT_TEST %s frames=%d avg_fps=%.2f p50_ms=%.3f p99_ms=%.3f setup_us=%.2f submit_us=%.2f draws=%.1f sections=%.1f quads=%.0f skipped=%.0f scene=%s%n",
                labels[i], samples, 1.0e9 * samples / sum, times[i][(samples - 1) / 2] * 1e-6,
                times[i][(99 * samples - 1) / 100] * 1e-6, setups[i][(samples - 1) / 2] * 1e-3, submits[i][(samples - 1) / 2] * 1e-3,
                (double) draws[i] / samples, (double) sections[i] / samples,
                (double) mesh[i] / samples, (double) skipped[i] / samples, PATHS[scene]);
    }

    private void select(int next) {
        mode = next;
        NativeTerrain.enabled = mode != 0;
        NativeTerrain.multiDraw = nativeMulti;
        NativeTerrain.cull = true;
        NativeTerrain.indirect = mode == 2;
        NativeTerrain.quads = labels.length == 4 ? mode == 3 : normalQuads;
    }

    boolean frame(Minecraft mc) {
        if (labels.length == 4 && !nativeMulti) throw new AssertionError("Native multi-draw unavailable");
        if (waiting) {
            // The fixed seed and view cover about a thousand section layers at distance 12.
            int sections = NativeTerrain.batched + NativeTerrain.vanilla;
            if (sections >= 970) stable++;
            else stable = 0;
            if (stable < 80) return false;
            waiting = false;
        }
        long now = System.nanoTime();
        int offset = frames++ - warmup;
        if (offset == -warmup) {
            if (Boolean.getBoolean("terrain.hills")) {
                net.minecraft.util.BlockPos spawn = mc.field_71441_e.func_175694_M();
                centerX = spawn.func_177958_n() + 0.25;
                centerZ = spawn.func_177952_p() + 0.25;
                centerY = ground ? mc.field_71441_e.func_175645_m(spawn).func_177956_o() + 0.25
                        : Math.max(104, spawn.func_177956_o() + 30);
                if (centerY < 1) throw new AssertionError("NT_TEST camera in void");
            }
            if (mc.func_147107_h() || mc.field_71474_y.field_74352_v)
                throw new AssertionError("NT_TEST frame limit active");
            System.out.println("NT_TEST benchmark " + mc.field_71443_c + "x" + mc.field_71440_d
                    + " renderDistance=" + mc.field_71474_y.field_151451_c);
        }
        if (offset >= 0 && offset % (skip + block) >= skip) {
            int k = counts[mode]++;
            mesh[mode] += NativeTerrain.meshQuads;
            skipped[mode] += NativeTerrain.skippedQuads;
            times[mode][k] = now - before;
            setups[mode][k] = NativeTerrain.setupNanos;
            submits[mode][k] = NativeTerrain.submitNanos;
            boolean grouped = NativeTerrain.multiDraw || NativeTerrain.quads;
            draws[mode] += NativeTerrain.vanilla + (grouped ? NativeTerrain.groups : NativeTerrain.batched);
            sections[mode] += NativeTerrain.vanilla + NativeTerrain.batched;
        }
        before = now;
        if (offset + 1 == rounds * (skip + block)) {
            for (int i = 0; i < labels.length; i++) report(i);
            if (SectionSearch.searches == 0 || Visibility.fullCount == 0)
                throw new AssertionError("NT_TEST no accelerated visibility walk");
            System.out.println("NT_TEST searches=" + SectionSearch.searches);
            System.out.println("NT_TEST cameraCacheHits=" + CameraFaces.hits + " misses=" + CameraFaces.misses);
            System.out.println("NT_TEST visible=" + Visibility.fullCount + " withEntities="
                    + Visibility.entityCount + " withTiles=" + Visibility.tileCount);
            NativeTerrain.enabled = true;
            NativeTerrain.indirect = false;
            NativeTerrain.multiDraw = nativeMulti;
            NativeTerrain.quads = normalQuads;
            return true;
        }
        int round = offset < -1 ? frames / 32 : (offset + 1) / (skip + block);
        if (moving) {
            double phase = ((offset + 1) % (skip + block) - skip) * (2.0 * Math.PI / block);
            Scene.pose(mc, centerX, centerY, centerZ, scene, phase, 0.25);
        }
        select(order[round % order.length]);
        return false;
    }
}
