package terrain.client;

import java.lang.ref.WeakReference;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.util.MathHelper;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.World;
import terrain.vulkan.Vulkan;

/**
 * Runtime helpers for Wave 6A tick, font, and translucent quad-sort optimizations:
 * 1. Client-side active-chunk set reuse when render distance and player chunks are unchanged.
 * 2. Zero-allocation formatting code lookup for FontRenderer.renderStringAtPos.
 * 3. Thread-local zero-boxing stable primitive sort for WorldRenderer.sortVertexData.
 * 4. Conservative fast-path for stationary client-side invisible hologram armor stands.
 */
public final class TickOpt {
    private static final int AUDIT_LIMIT = 256;
    private static final int MAX_RETAINED_QUADS = 65536;
    private static final int MAX_RETAINED_QUAD_INTS = 256;
    private static final int INSERTION_SORT_THRESHOLD = 24;

    private static WeakReference<Object> cachedWorld = new WeakReference<>(null);
    private static WeakReference<Set<?>> cachedActiveSet = new WeakReference<>(null);
    private static int cachedRenderDistance = -1;
    private static int cachedActiveSize = -1;
    private static int cachedPlayerCount = -1;
    private static int[] cachedPlayerX = new int[16];
    private static int[] cachedPlayerZ = new int[16];
    private static boolean activeChunksReused;
    private static long activeChunkGen;
    private static WeakReference<Object> retainedWorld = new WeakReference<>(null);
    private static long retainedGen = -1L;
    private static int auditActiveChecks;
    private static int auditRetainChecks;

    private static final class SortScratch {
        float[] distances = new float[256];
        int[] order = new int[256];
        int[] aux = new int[256];
        int[] savedQuad = new int[64];
        int[] moveQuad = new int[64];
    }

    private static final ThreadLocal<SortScratch> SORT_SCRATCH = new ThreadLocal<SortScratch>() {
        @Override protected SortScratch initialValue() {
            return new SortScratch();
        }
    };

    private TickOpt() {}

    // ---- 1. WorldClient active-chunk cache ----

    public static boolean reuseActiveChunks(World world, Set<?> activeSet, int renderDistance) {
        activeChunksReused = false;
        if (world == null || !world.field_72995_K || world.getClass() != WorldClient.class) return false;
        if (activeSet == null || activeSet.getClass() != HashSet.class || renderDistance < 0) return false;
        return checkAndReuse(world, world.field_73010_i, activeSet, renderDistance, Vulkan.audit());
    }

    public static void recordActiveChunks(World world, Set<?> activeSet, int renderDistance) {
        activeChunksReused = false;
        if (world == null || !world.field_72995_K || world.getClass() != WorldClient.class
                || activeSet == null || activeSet.getClass() != HashSet.class || renderDistance < 0) {
            resetActiveChunkCache();
            return;
        }
        record(world, world.field_73010_i, activeSet, renderDistance);
    }

    public static boolean retainActiveChunks(Set<?> previous, Set<?> active, WorldClient world) {
        return retain(previous, active, world, Vulkan.audit());
    }

    static void resetActiveChunkCache() {
        cachedWorld = new WeakReference<>(null);
        cachedActiveSet = new WeakReference<>(null);
        cachedRenderDistance = -1;
        cachedActiveSize = -1;
        cachedPlayerCount = -1;
        activeChunksReused = false;
        retainedWorld = new WeakReference<>(null);
        retainedGen = -1L;
        auditActiveChecks = 0;
        auditRetainChecks = 0;
    }

    static boolean checkAndReuse(Object worldKey, List<? extends Entity> players,
            Set<?> activeSet, int renderDistance, boolean audit) {
        activeChunksReused = false;
        if (worldKey == null || worldKey != cachedWorld.get() || activeSet == null || activeSet != cachedActiveSet.get())
            return false;
        if (renderDistance != cachedRenderDistance || activeSet.size() != cachedActiveSize) return false;
        int count = players.size();
        if (count != cachedPlayerCount) return false;
        for (int i = 0; i < count; i++) {
            Entity player = players.get(i);
            if (player == null) return false;
            int cx = MathHelper.func_76128_c(player.field_70165_t / 16.0D);
            int cz = MathHelper.func_76128_c(player.field_70161_v / 16.0D);
            if (cx != cachedPlayerX[i] || cz != cachedPlayerZ[i]) return false;
        }
        if (audit && auditActiveChecks < AUDIT_LIMIT) {
            HashSet<ChunkCoordIntPair> expected = new HashSet<>(Math.max(16, activeSet.size() * 2));
            for (int i = 0; i < count; i++) {
                int cx = cachedPlayerX[i];
                int cz = cachedPlayerZ[i];
                for (int dx = -renderDistance; dx <= renderDistance; dx++) {
                    for (int dz = -renderDistance; dz <= renderDistance; dz++) {
                        expected.add(new ChunkCoordIntPair(dx + cx, dz + cz));
                    }
                }
            }
            if (!expected.equals(activeSet)) {
                throw new AssertionError("Cached activeChunkSet mismatch: expected " + expected.size()
                        + ", actual " + activeSet.size());
            }
            auditActiveChecks++;
        }
        activeChunksReused = true;
        return true;
    }

    static void record(Object worldKey, List<? extends Entity> players, Set<?> activeSet, int renderDistance) {
        activeChunksReused = false;
        if (worldKey != cachedWorld.get()) cachedWorld = new WeakReference<>(worldKey);
        if (activeSet != cachedActiveSet.get()) cachedActiveSet = new WeakReference<>(activeSet);
        cachedRenderDistance = renderDistance;
        cachedActiveSize = activeSet.size();
        int count = players.size();
        if (count > cachedPlayerX.length) {
            int cap = Math.max(count, cachedPlayerX.length * 2);
            cachedPlayerX = new int[cap];
            cachedPlayerZ = new int[cap];
        }
        for (int i = 0; i < count; i++) {
            Entity player = players.get(i);
            if (player == null) {
                resetActiveChunkCache();
                return;
            }
            cachedPlayerX[i] = MathHelper.func_76128_c(player.field_70165_t / 16.0D);
            cachedPlayerZ[i] = MathHelper.func_76128_c(player.field_70161_v / 16.0D);
        }
        cachedPlayerCount = count;
        activeChunkGen++;
    }

    static boolean retain(Set<?> previous, Set<?> active, Object worldKey, boolean audit) {
        if (activeChunksReused && worldKey != null && worldKey == cachedWorld.get()
                && active != null && active == cachedActiveSet.get()
                && previous != null && previous.getClass() == HashSet.class
                && worldKey == retainedWorld.get() && retainedGen == activeChunkGen
                && previous.size() <= active.size()) {
            if (audit && auditRetainChecks < AUDIT_LIMIT) {
                if (!active.containsAll(previous)) {
                    throw new AssertionError("previousActiveChunkSet contains chunk outside cached activeChunkSet");
                }
                auditRetainChecks++;
            }
            return false;
        }
        boolean changed = previous.retainAll(active);
        if (worldKey != null && worldKey == cachedWorld.get()
                && active != null && active == cachedActiveSet.get()
                && previous.getClass() == HashSet.class) {
            if (worldKey != retainedWorld.get()) retainedWorld = new WeakReference<>(worldKey);
            retainedGen = activeChunkGen;
        } else {
            retainedGen = -1L;
        }
        return changed;
    }

    // ---- 2. Zero-alloc FontRenderer § format code lookup ----

    /**
     * Exact zero-allocation replacement for:
     * {@code "0123456789abcdefklmnor".indexOf(text.toLowerCase(Locale.ENGLISH).charAt(index))}.
     */
    public static int formatCodeIndex(String text, int index) {
        char c = text.charAt(index);
        if (c < 128) {
            if (c >= '0' && c <= '9') return c - '0';
            if (c >= 'a' && c <= 'f') return c - 'a' + 10;
            if (c >= 'A' && c <= 'F') return c - 'A' + 10;
            if (c >= 'k' && c <= 'o') return c - 'k' + 16;
            if (c >= 'K' && c <= 'O') return c - 'K' + 16;
            if (c == 'r' || c == 'R') return 21;
            return -1;
        }
        // Only BMP non-ASCII character whose Locale.ENGLISH lowercase is in "0123456789abcdefklmnor" is U+212A ('k').
        return c == '\u212A' ? 16 : -1;
    }

    // ---- 3. Zero-box stable primitive WorldRenderer.sortVertexData ----

    public static void sortVertexData(
            int vertexCount,
            FloatBuffer rawFloatBuffer,
            IntBuffer rawIntBuffer,
            double xOffset,
            double yOffset,
            double zOffset,
            VertexFormat vertexFormat,
            float x,
            float y,
            float z,
            TextureAtlasSprite[] quadSprites) {
        int vertexInts = vertexFormat.func_181719_f();
        int quadCount = vertexCount / 4;
        if (quadCount <= 1) {
            rawIntBuffer.limit(rawIntBuffer.capacity());
            rawIntBuffer.position(vertexCount * vertexInts);
            return;
        }
        int quadInts = vertexFormat.func_177338_f();
        SortScratch scratch = SORT_SCRATCH.get();
        float[] distances;
        int[] order;
        int[] aux;
        if (quadCount <= MAX_RETAINED_QUADS) {
            if (scratch.distances.length < quadCount) {
                int cap = Math.min(MAX_RETAINED_QUADS, Math.max(quadCount, scratch.distances.length * 2));
                scratch.distances = new float[cap];
                scratch.order = new int[cap];
                scratch.aux = new int[cap];
            }
            distances = scratch.distances;
            order = scratch.order;
            aux = scratch.aux;
        } else {
            distances = new float[quadCount];
            order = new int[quadCount];
            aux = new int[quadCount];
        }

        float dx = (float) ((double) x + xOffset);
        float dy = (float) ((double) y + yOffset);
        float dz = (float) ((double) z + zOffset);
        int s1 = vertexInts;
        int s2 = vertexInts * 2;
        int s3 = vertexInts * 3;
        boolean sorted = true;
        float prevDist = 0.0F;
        for (int i = 0; i < quadCount; i++) {
            int base = i * quadInts;
            float f0 = rawFloatBuffer.get(base);
            float f1 = rawFloatBuffer.get(base + 1);
            float f2 = rawFloatBuffer.get(base + 2);
            float f3 = rawFloatBuffer.get(base + s1);
            float f4 = rawFloatBuffer.get(base + s1 + 1);
            float f5 = rawFloatBuffer.get(base + s1 + 2);
            float f6 = rawFloatBuffer.get(base + s2);
            float f7 = rawFloatBuffer.get(base + s2 + 1);
            float f8 = rawFloatBuffer.get(base + s2 + 2);
            float f9 = rawFloatBuffer.get(base + s3);
            float f10 = rawFloatBuffer.get(base + s3 + 1);
            float f11 = rawFloatBuffer.get(base + s3 + 2);
            float cx = (f0 + f3 + f6 + f9) * 0.25F - dx;
            float cy = (f1 + f4 + f7 + f10) * 0.25F - dy;
            float cz = (f2 + f5 + f8 + f11) * 0.25F - dz;
            float dist = cx * cx + cy * cy + cz * cz;
            distances[i] = dist;
            order[i] = i;
            aux[i] = i;
            if (i > 0 && sorted && !beforeOrEqual(prevDist, dist)) sorted = false;
            prevDist = dist;
        }
        if (sorted) {
            rawIntBuffer.limit(rawIntBuffer.capacity());
            rawIntBuffer.position(vertexCount * vertexInts);
            return;
        }

        mergeSort(aux, order, distances, 0, quadCount);

        int[] savedQuad;
        int[] moveQuad;
        if (quadInts <= MAX_RETAINED_QUAD_INTS) {
            if (scratch.savedQuad.length < quadInts) {
                int cap = Math.min(MAX_RETAINED_QUAD_INTS, Math.max(quadInts, scratch.savedQuad.length * 2));
                scratch.savedQuad = new int[cap];
                scratch.moveQuad = new int[cap];
            }
            savedQuad = scratch.savedQuad;
            moveQuad = scratch.moveQuad;
        } else {
            savedQuad = new int[quadInts];
            moveQuad = new int[quadInts];
        }

        boolean permuteSprites = quadSprites != null && quadSprites.length >= quadCount;
        rawIntBuffer.limit(rawIntBuffer.capacity());
        for (int i = 0; i < quadCount; i++) {
            int first = order[i];
            if (first < 0 || first == i) {
                order[i] = -1;
                continue;
            }
            rawIntBuffer.position(first * quadInts);
            rawIntBuffer.get(savedQuad, 0, quadInts);
            TextureAtlasSprite savedSprite = permuteSprites ? quadSprites[first] : null;
            int dst = first;
            int src = order[dst];
            order[dst] = -1;
            while (dst != i) {
                rawIntBuffer.position(src * quadInts);
                rawIntBuffer.get(moveQuad, 0, quadInts);
                rawIntBuffer.position(dst * quadInts);
                rawIntBuffer.put(moveQuad, 0, quadInts);
                if (permuteSprites) quadSprites[dst] = quadSprites[src];
                dst = src;
                src = order[dst];
                order[dst] = -1;
            }
            rawIntBuffer.position(i * quadInts);
            rawIntBuffer.put(savedQuad, 0, quadInts);
            if (permuteSprites) quadSprites[i] = savedSprite;
        }
        rawIntBuffer.position(vertexCount * vertexInts);
    }

    /** Stable descending index sort matching Arrays.sort(Integer[], (a, b) -> Float.compare(d[b], d[a])). */
    static void sortIndicesDescending(int[] order, int[] aux, float[] distances, int n) {
        if (n <= 1) return;
        System.arraycopy(order, 0, aux, 0, n);
        mergeSort(aux, order, distances, 0, n);
    }

    private static boolean beforeOrEqual(float da, float db) {
        if (da > db) return true;
        if (da < db) return false;
        return Float.compare(db, da) <= 0;
    }

    private static void mergeSort(int[] src, int[] dst, float[] distances, int lo, int hi) {
        int len = hi - lo;
        if (len <= INSERTION_SORT_THRESHOLD) {
            for (int i = lo + 1; i < hi; i++) {
                int key = dst[i];
                float keyDist = distances[key];
                int j = i - 1;
                while (j >= lo && !beforeOrEqual(distances[dst[j]], keyDist)) {
                    dst[j + 1] = dst[j];
                    j--;
                }
                dst[j + 1] = key;
            }
            return;
        }
        int mid = (lo + hi) >>> 1;
        mergeSort(dst, src, distances, lo, mid);
        mergeSort(dst, src, distances, mid, hi);
        if (beforeOrEqual(distances[src[mid - 1]], distances[src[mid]])) {
            System.arraycopy(src, lo, dst, lo, len);
            return;
        }
        int p = lo;
        int q = mid;
        int k = lo;
        while (p < mid && q < hi) {
            if (beforeOrEqual(distances[src[p]], distances[src[q]])) {
                dst[k++] = src[p++];
            } else {
                dst[k++] = src[q++];
            }
        }
        if (p < mid) {
            System.arraycopy(src, p, dst, k, mid - p);
        } else {
            System.arraycopy(src, q, dst, k, hi - q);
        }
    }

    // ---- 4. Safe stationary client hologram EntityArmorStand fast-path ----

    public static boolean fastArmorStandBaseTick(
            EntityArmorStand stand,
            boolean firstUpdate,
            int newPosRotationIncrements,
            boolean isJumping,
            int recentlyHit,
            float onGroundSpeedFactor,
            float prevOnGroundSpeedFactor,
            float movedDistance,
            float prevMovedDistance) {
        if (stand == null || stand.field_70170_p == null || stand.getClass() != EntityArmorStand.class) return false;
        if (!canFastTickArmorStand(
                stand.field_70170_p.field_72995_K,
                stand.field_70128_L,
                firstUpdate,
                stand.field_70173_aa,
                stand.func_82150_aj(),
                stand.func_175423_p(),
                stand.field_70163_u,
                stand.field_70154_o == null && stand.field_70153_n == null,
                newPosRotationIncrements,
                isJumping,
                recentlyHit,
                stand.field_70159_w, stand.field_70181_x, stand.field_70179_y,
                stand.field_70165_t == stand.field_70169_q && stand.field_70163_u == stand.field_70167_r
                        && stand.field_70161_v == stand.field_70166_s
                        && stand.field_70165_t == stand.field_70142_S && stand.field_70163_u == stand.field_70137_T
                        && stand.field_70161_v == stand.field_70136_U,
                stand.field_70177_z == stand.field_70126_B && stand.field_70125_A == stand.field_70127_C,
                stand.field_70737_aN, stand.field_70172_ad, stand.field_70725_aQ,
                stand.func_110143_aJ(),
                stand.field_70733_aJ == 0.0F && stand.field_70732_aI == 0.0F
                        && onGroundSpeedFactor == 0.0F && prevOnGroundSpeedFactor == 0.0F
                        && movedDistance == prevMovedDistance
                        && stand.field_70702_br == 0.0F && stand.field_70701_bs == 0.0F,
                stand.func_70090_H() || stand.func_70027_ad() || stand.func_70051_ag(),
                stand.func_70651_bq().isEmpty() && stand.func_70096_w().func_75679_c(7) == 0,
                stand.func_70643_av() == null && stand.func_110144_aD() == null))
            return false;

        stand.field_70760_ar = stand.field_70126_B;
        stand.field_70761_aq = stand.field_70177_z;
        stand.field_70758_at = stand.field_70759_as;
        stand.field_70141_P = stand.field_70140_Q;
        stand.field_70727_aS = stand.field_70726_aT;
        return true;
    }

    static boolean canFastTickArmorStand(
            boolean isRemote,
            boolean isDead,
            boolean firstUpdate,
            int ticksExisted,
            boolean invisible,
            boolean noGravity,
            double posY,
            boolean noRide,
            int newPosRotationIncrements,
            boolean isJumping,
            int recentlyHit,
            double motionX,
            double motionY,
            double motionZ,
            boolean posUnchanged,
            boolean rotUnchanged,
            int hurtTime,
            int hurtResistantTime,
            int deathTime,
            float health,
            boolean idleMotionState,
            boolean activeStatusFlag,
            boolean noPotions,
            boolean noTargets) {
        return isRemote && !isDead && !firstUpdate && ticksExisted > 5
                && invisible && noGravity && posY >= -64.0D && noRide
                && newPosRotationIncrements <= 0 && !isJumping && recentlyHit <= 0
                && motionX == 0.0D && motionY == 0.0D && motionZ == 0.0D
                && posUnchanged && rotUnchanged
                && hurtTime == 0 && hurtResistantTime == 0 && deathTime == 0
                && health > 0.0F && idleMotionState && !activeStatusFlag
                && noPotions && noTargets;
    }
}
