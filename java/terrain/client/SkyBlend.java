package terrain.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.util.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.biome.BiomeGenBase;

/** Only reuse the base biome color. Time, rain and lightning are still applied by the game. */
public final class SkyBlend {
    private static volatile World world;
    private static int y, distance;
    private static boolean fancy;
    private static long tick;
    static int hits, misses;

    private SkyBlend() {}

    // Adjacent blend windows overlap. The stock final temperature method
    // depends only on base temperature, altitude and fixed horizontal noise.
    // Keep calling Forge's biome lookup and the biome's own sky-color method.
    private static final class Samples {
        final long[] position = new long[4096];
        final int[] height = new int[4096], base = new int[4096];
        final float[] value = new float[4096];
        int verified;
    }

    private static final ThreadLocal<Samples> samples = ThreadLocal.withInitial(Samples::new);

    public static float temperature(BiomeGenBase biome, BlockPos pos) {
        int y = pos.func_177956_o();
        if (y <= 64 || !NativeTerrain.enabled) return biome.func_180626_a(pos);
        int x = pos.func_177958_n(), z = pos.func_177952_p();
        int i = (x & 63) * 64 + (z & 63);
        long key = ((long) x << 32) | (z & 0xffffffffL);
        int base = Float.floatToRawIntBits(biome.field_76750_F);
        Samples cache = samples.get();
        if (cache.height[i] != y || cache.position[i] != key || cache.base[i] != base) {
            cache.value[i] = biome.func_180626_a(pos);
            cache.height[i] = y;
            cache.position[i] = key;
            cache.base[i] = base;
        } else if (NativeWalk.VERIFY) {
            if (Float.floatToRawIntBits(cache.value[i]) != Float.floatToRawIntBits(biome.func_180626_a(pos)))
                throw new AssertionError("Sky temperature changed at " + pos);
            if (++cache.verified == 16384) System.out.println("[Native Terrain] sky temperatures verified");
        }
        return cache.value[i];
    }

    static void clear() { world = null; }

    // Forge has compared X and Z before this hook. Temperature varies with Y.
    public static boolean valid(boolean initialized, World source, BlockPos pos) {
        if (!initialized || world != source || !NativeTerrain.enabled
                || y != pos.func_177956_o() || tick != source.func_82737_E()) return false;
        GameSettings settings = Minecraft.func_71410_x().field_71474_y;
        if (settings.field_151451_c != distance || settings.field_74347_j != fancy) return false;
        hits++;
        return true;
    }

    public static void remember(World source, BlockPos pos) {
        GameSettings settings = Minecraft.func_71410_x().field_71474_y;
        distance = settings.field_151451_c;
        fancy = settings.field_74347_j;
        y = pos.func_177956_o();
        tick = source.func_82737_E();
        misses++;
        world = source;
    }
}
