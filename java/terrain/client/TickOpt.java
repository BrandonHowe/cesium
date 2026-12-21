package terrain.client;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiIngame;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.particle.EntityFX;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.entity.DataWatcher;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.boss.IBossDisplayData;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.scoreboard.Score;
import net.minecraft.scoreboard.ScoreObjective;
import net.minecraft.scoreboard.ScorePlayerTeam;
import net.minecraft.scoreboard.Scoreboard;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ClassInheritanceMultiMap;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;
import net.minecraft.util.MathHelper;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import terrain.vulkan.Vulkan;

/**
 * Runtime helpers for Wave 6A + Wave 8B tick, font, particle, collision, and quad-sort optimizations:
 * 1. Client-side active-chunk set reuse (deduplicated unique player chunks) + O(10) resumable
 *    WorldClient.updateBlocks iterator.
 * 2. Zero-allocation formatting code lookup for FontRenderer.renderStringAtPos.
 * 3. Thread-local zero-boxing stable primitive sort for WorldRenderer.sortVertexData.
 * 4. Conservative fast-path for stationary client-side no-gravity EntityArmorStands (using direct
 *    activePotionsMap + DataWatcher mirror access).
 * 5. O(N) in-place particle compaction for EffectRenderer.updateEffectAlphaLayer.
 * 6. Zero-allocation entity-collision scan for World.getCollidingBoundingBoxes on WorldClient.
 */
public final class TickOpt {
    private static final int AUDIT_LIMIT = 256;
    private static final int MAX_RETAINED_QUADS = 65536;
    private static final int MAX_RETAINED_QUAD_INTS = 256;
    private static final int INSERTION_SORT_THRESHOLD = 24;
    private static final int CF_COLLISION_BB = 1;
    private static final int CF_HAS_PARTS = 2;

    private static final MethodHandle ACTIVE_POTIONS;
    private static final MethodHandle ENTITY_FIRE;
    private static final MethodHandle WATCHER_MIRROR;
    private static final MethodHandle WATCHER_STAMP;
    private static final MethodHandle MULTI_MAP_VALUES;
    private static final MethodHandle WORLD_MAX_ENTITY_RADIUS;

    static {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        ACTIVE_POTIONS = findGetter(lookup, EntityLivingBase.class, "field_70713_bf", Map.class);
        ENTITY_FIRE = findGetter(lookup, Entity.class, "field_70151_c", int.class);
        MULTI_MAP_VALUES = findGetter(lookup, ClassInheritanceMultiMap.class, "field_181745_e", List.class);

        MethodHandle wMirror = null;
        MethodHandle wStamp = null;
        try {
            Field mf = DataWatcher.class.getDeclaredField("terrain$mirror");
            Field sf = DataWatcher.class.getDeclaredField("terrain$stamp");
            if (mf.getType() == DataWatcher.WatchableObject[].class && sf.getType() == int.class) {
                mf.setAccessible(true);
                sf.setAccessible(true);
                wMirror = lookup.unreflectGetter(mf)
                        .asType(MethodType.methodType(DataWatcher.WatchableObject[].class, DataWatcher.class));
                wStamp = lookup.unreflectGetter(sf)
                        .asType(MethodType.methodType(int.class, DataWatcher.class));
            }
        } catch (ReflectiveOperationException | SecurityException ignored) {
            wMirror = null;
            wStamp = null;
        }
        WATCHER_MIRROR = wMirror;
        WATCHER_STAMP = wStamp;

        MethodHandle maxRadius = null;
        try {
            Field rf = World.class.getDeclaredField("MAX_ENTITY_RADIUS");
            if (rf.getType() == double.class) {
                rf.setAccessible(true);
                maxRadius = lookup.unreflectGetter(rf).asType(MethodType.methodType(double.class));
            }
        } catch (ReflectiveOperationException | SecurityException ignored) {
            maxRadius = null;
        }
        WORLD_MAX_ENTITY_RADIUS = maxRadius;
    }

    private static MethodHandle findGetter(MethodHandles.Lookup lookup, Class<?> owner, String name, Class<?> type) {
        try {
            Field f = owner.getDeclaredField(name);
            f.setAccessible(true);
            return lookup.unreflectGetter(f).asType(MethodType.methodType(type, owner));
        } catch (ReflectiveOperationException | SecurityException ignored) {
            return null;
        }
    }

    private static final ClassValue<Boolean> HAS_CUSTOM_COLLISION_BOX = new ClassValue<Boolean>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("func_70114_g", Entity.class).getDeclaringClass() != Entity.class;
            } catch (ReflectiveOperationException | SecurityException e) {
                return Boolean.TRUE;
            }
        }
    };

    private static final ClassValue<Integer> OTHER_COLLISION_FLAGS = new ClassValue<Integer>() {
        @Override protected Integer computeValue(Class<?> type) {
            int flags = 0;
            try {
                if (type.getMethod("func_70046_E").getDeclaringClass() != Entity.class) {
                    flags |= CF_COLLISION_BB;
                }
            } catch (ReflectiveOperationException | SecurityException e) {
                flags |= CF_COLLISION_BB;
            }
            try {
                if (type.getMethod("func_70021_al").getDeclaringClass() != Entity.class) {
                    flags |= CF_HAS_PARTS;
                }
            } catch (ReflectiveOperationException | SecurityException e) {
                flags |= CF_HAS_PARTS;
            }
            return flags;
        }
    };

    private static WeakReference<Object> cachedWorld = new WeakReference<>(null);
    private static WeakReference<Set<?>> cachedActiveSet = new WeakReference<>(null);
    private static int cachedRenderDistance = -1;
    private static int cachedActiveSize = -1;
    private static int cachedUniqueCount = -1;
    private static long[] cachedUniqueChunks = new long[16];
    private static long[] scratchUniqueChunks = new long[16];
    private static boolean activeChunksReused;
    private static long activeChunkGen;
    private static WeakReference<Object> retainedWorld = new WeakReference<>(null);
    private static long retainedGen = -1L;
    private static WeakReference<Object> iterWorld = new WeakReference<>(null);
    private static WeakReference<Set<?>> iterActiveSet = new WeakReference<>(null);
    private static WeakReference<Set<?>> iterPrevSet = new WeakReference<>(null);
    private static long iterGen = -1L;
    private static int iterPrevSizeBefore = -1;
    private static Iterator<?> savedActiveIter;
    private static int auditActiveChecks;
    private static int auditRetainChecks;
    private static int auditCollisionChecks;
    private static int auditParticleLightChecks;
    private static int auditChatChecks;
    private static int auditBossChecks;
    private static int auditScoreboardChecks;

    // ---- 7. Zero-alloc particle brightness (EntityFX.func_180434_a) ----
    private static final ClassValue<Boolean> STOCK_PARTICLE_LIGHT = new ClassValue<Boolean>() {
        @Override protected Boolean computeValue(Class<?> type) {
            if (!Entity.class.isAssignableFrom(type)) return Boolean.FALSE;
            try {
                for (Class<?> c = type; c != Entity.class; c = c.getSuperclass()) {
                    for (Method m : c.getDeclaredMethods()) {
                        if ("func_70070_b".equals(m.getName()) && m.getParameterTypes().length == 1
                                && m.getParameterTypes()[0] == float.class) {
                            return Boolean.FALSE;
                        }
                    }
                }
                return Boolean.TRUE;
            } catch (LinkageError | SecurityException e) {
                return Boolean.FALSE;
            }
        }
    };
    private static final BlockPos.MutableBlockPos PARTICLE_POS = new BlockPos.MutableBlockPos();

    // ---- 8. Cached GuiNewChat formatted text (GuiNewChat.func_146230_a) ----
    private static final int CHAT_CACHE_SIZE = 64;
    private static final int CHAT_CACHE_MASK = CHAT_CACHE_SIZE - 1;
    private static final class ChatEntry {
        final WeakReference<IChatComponent> ref;
        final String text;
        final int siblings;
        ChatEntry(IChatComponent component, String text, int siblings) {
            this.ref = new WeakReference<>(component);
            this.text = text;
            this.siblings = siblings;
        }
    }
    private static final ChatEntry[] chatEntries = new ChatEntry[CHAT_CACHE_SIZE];

    // ---- 9. Cached BossStatus display name (BossStatus.func_82824_a) ----
    private static final ClassValue<Boolean> STOCK_BOSS_NAME = new ClassValue<Boolean>() {
        @Override protected Boolean computeValue(Class<?> type) {
            if (!Entity.class.isAssignableFrom(type)) return Boolean.FALSE;
            try {
                for (Class<?> c = type; c != Entity.class; c = c.getSuperclass()) {
                    for (Method m : c.getDeclaredMethods()) {
                        if (m.getParameterTypes().length != 0) continue;
                        String name = m.getName();
                        if ("func_145748_c_".equals(name) || "func_174823_aP".equals(name)
                                || "func_110124_au".equals(name)) {
                            return Boolean.FALSE;
                        }
                    }
                }
                return Boolean.TRUE;
            } catch (LinkageError | SecurityException e) {
                return Boolean.FALSE;
            }
        }
    };
    private static String lastBossRawName;
    private static String lastBossFormattedName;

    // ---- 10. Zero-alloc GuiIngame scoreboard rendering (GuiIngame.func_180475_a) ----
    private static final int SCORE_RED_MIN = -64;
    private static final int SCORE_RED_MAX = 256;
    private static final String[] SCORE_RED_STRINGS = new String[SCORE_RED_MAX - SCORE_RED_MIN];
    static {
        for (int i = SCORE_RED_MIN; i < SCORE_RED_MAX; ++i) {
            SCORE_RED_STRINGS[i - SCORE_RED_MIN] = EnumChatFormatting.RED + "" + i;
        }
    }
    private static final int SB_CACHE_SIZE = 32;
    private static final int SB_CACHE_MASK = SB_CACHE_SIZE - 1;
    private static final String[] sbPrefix = new String[SB_CACHE_SIZE];
    private static final String[] sbPlayer = new String[SB_CACHE_SIZE];
    private static final String[] sbSuffix = new String[SB_CACHE_SIZE];
    private static final String[] sbFormatted = new String[SB_CACHE_SIZE];
    private static final String[] sbWidthName = new String[SB_CACHE_SIZE];
    private static final String[] sbWidthScore = new String[SB_CACHE_SIZE];
    private static final FontRenderer[] sbWidthFont = new FontRenderer[SB_CACHE_SIZE];
    private static final int[] sbWidthVal = new int[SB_CACHE_SIZE];
    private static int sbWidthFontFlags = -1;
    private static final ArrayList<Score> sbScratch = new ArrayList<>(32);
    private static final String[] sbRowNames = new String[15];
    private static final String[] sbRowScores = new String[15];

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

    public static Iterator<?> activeChunkIterator(Set<?> active, Set<?> previous, WorldClient world) {
        return nextActiveChunkIterator(active, previous, world);
    }

    static void resetActiveChunkCache() {
        cachedWorld = new WeakReference<>(null);
        cachedActiveSet = new WeakReference<>(null);
        cachedRenderDistance = -1;
        cachedActiveSize = -1;
        cachedUniqueCount = -1;
        activeChunksReused = false;
        retainedWorld = new WeakReference<>(null);
        retainedGen = -1L;
        resetActiveIter();
        auditActiveChecks = 0;
        auditRetainChecks = 0;
        auditCollisionChecks = 0;
    }

    private static void resetActiveIter() {
        iterWorld = new WeakReference<>(null);
        iterActiveSet = new WeakReference<>(null);
        iterPrevSet = new WeakReference<>(null);
        iterGen = -1L;
        iterPrevSizeBefore = -1;
        savedActiveIter = null;
    }

    private static int collectUniquePlayerChunks(List<? extends Entity> players, long[] out) {
        int count = players.size();
        int unique = 0;
        for (int i = 0; i < count; i++) {
            Entity player = players.get(i);
            if (player == null) return -1;
            int cx = MathHelper.func_76128_c(player.field_70165_t / 16.0D);
            int cz = MathHelper.func_76128_c(player.field_70161_v / 16.0D);
            long key = (((long) cx) << 32) | (cz & 0xffffffffL);
            // Insert into sorted unique array (typically 1-16 unique chunks in a lobby).
            int lo = 0;
            int hi = unique;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                long v = out[mid];
                if (v < key) lo = mid + 1;
                else if (v > key) hi = mid;
                else {
                    lo = -1;
                    break;
                }
            }
            if (lo < 0) continue;
            if (unique >= out.length) return -2;
            if (lo < unique) System.arraycopy(out, lo, out, lo + 1, unique - lo);
            out[lo] = key;
            unique++;
        }
        return unique;
    }

    static boolean checkAndReuse(Object worldKey, List<? extends Entity> players,
            Set<?> activeSet, int renderDistance, boolean audit) {
        activeChunksReused = false;
        if (worldKey == null || worldKey != cachedWorld.get() || activeSet == null || activeSet != cachedActiveSet.get())
            return false;
        if (renderDistance != cachedRenderDistance || activeSet.size() != cachedActiveSize) return false;
        int playerCount = players.size();
        if (scratchUniqueChunks.length < playerCount) {
            scratchUniqueChunks = new long[Math.max(playerCount, scratchUniqueChunks.length * 2)];
        }
        int unique = collectUniquePlayerChunks(players, scratchUniqueChunks);
        if (unique < 0 || unique != cachedUniqueCount) return false;
        for (int i = 0; i < unique; i++) {
            if (scratchUniqueChunks[i] != cachedUniqueChunks[i]) return false;
        }
        if (audit && auditActiveChecks < AUDIT_LIMIT) {
            HashSet<ChunkCoordIntPair> expected = new HashSet<>(Math.max(16, activeSet.size() * 2));
            for (int i = 0; i < unique; i++) {
                long key = cachedUniqueChunks[i];
                int cx = (int) (key >> 32);
                int cz = (int) key;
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
        int playerCount = players.size();
        if (cachedUniqueChunks.length < playerCount) {
            int cap = Math.max(playerCount, cachedUniqueChunks.length * 2);
            cachedUniqueChunks = new long[cap];
            if (scratchUniqueChunks.length < cap) scratchUniqueChunks = new long[cap];
        }
        int unique = collectUniquePlayerChunks(players, cachedUniqueChunks);
        if (unique < 0) {
            resetActiveChunkCache();
            return;
        }
        if (worldKey != cachedWorld.get()) cachedWorld = new WeakReference<>(worldKey);
        if (activeSet != cachedActiveSet.get()) cachedActiveSet = new WeakReference<>(activeSet);
        cachedRenderDistance = renderDistance;
        cachedActiveSize = activeSet.size();
        cachedUniqueCount = unique;
        activeChunkGen++;
        resetActiveIter();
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
        if (changed) resetActiveIter();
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

    /**
     * Resumable iterator for {@code WorldClient.func_147456_g} (updateBlocks).
     *
     * <p>Vanilla restarts {@code activeChunkSet.iterator()} from element 0 every tick and
     * skips all previously processed chunks via {@code previousActiveChunkSet.contains},
     * costing O(N^2 / 10) over a cycle. When {@code activeChunkSet} is unchanged and the
     * prior tick stopped early after adding exactly 10 chunks, every chunk before the saved
     * cursor is already in {@code previousActiveChunkSet}, so resuming the iterator yields
     * the exact same next 10 chunks in O(10) time.
     */
    static Iterator<?> nextActiveChunkIterator(Set<?> active, Set<?> previous, Object worldKey) {
        if (active == null) return null;
        if (worldKey == null || worldKey != cachedWorld.get()
                || active != cachedActiveSet.get()
                || active.getClass() != HashSet.class
                || previous == null || previous.getClass() != HashSet.class) {
            resetActiveIter();
            return active.iterator();
        }
        int prevSize = previous.size();
        if (activeChunksReused && savedActiveIter != null
                && worldKey == iterWorld.get()
                && active == iterActiveSet.get()
                && previous == iterPrevSet.get()
                && iterGen == activeChunkGen
                && iterPrevSizeBefore >= 0
                && prevSize == iterPrevSizeBefore + 10
                && savedActiveIter.hasNext()) {
            iterPrevSizeBefore = prevSize;
            return savedActiveIter;
        }
        Iterator<?> fresh = active.iterator();
        if (worldKey != iterWorld.get()) iterWorld = new WeakReference<>(worldKey);
        if (active != iterActiveSet.get()) iterActiveSet = new WeakReference<>(active);
        if (previous != iterPrevSet.get()) iterPrevSet = new WeakReference<>(previous);
        iterGen = activeChunkGen;
        iterPrevSizeBefore = prevSize;
        savedActiveIter = fresh;
        return fresh;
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

    // ---- 4. Safe stationary client EntityArmorStand fast-path ----

    private static boolean hasNoActivePotions(EntityArmorStand stand) {
        if (ACTIVE_POTIONS != null) {
            try {
                Map<?, ?> map = (Map<?, ?>) ACTIVE_POTIONS.invokeExact((EntityLivingBase) stand);
                return map == null || map.isEmpty();
            } catch (Throwable ignored) {
                // Fall through to standard getter.
            }
        }
        return stand.func_70651_bq().isEmpty();
    }

    private static boolean hasFireTicks(EntityArmorStand stand) {
        if (ENTITY_FIRE != null) {
            try {
                return ((int) ENTITY_FIRE.invokeExact((Entity) stand)) > 0;
            } catch (Throwable ignored) {
                // Fall through to standard burning check.
            }
        }
        return stand.func_70027_ad();
    }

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
        // Fast primitive field rejection before touching DataWatcher or activePotionsMap.
        if (!stand.field_70170_p.field_72995_K || stand.field_70128_L || firstUpdate || stand.field_70173_aa <= 5
                || stand.field_70163_u < -64.0D
                || stand.field_70154_o != null || stand.field_70153_n != null
                || newPosRotationIncrements > 0 || isJumping || recentlyHit > 0
                || stand.field_70159_w != 0.0D || stand.field_70181_x != 0.0D || stand.field_70179_y != 0.0D
                || stand.field_70165_t != stand.field_70169_q || stand.field_70163_u != stand.field_70167_r
                || stand.field_70161_v != stand.field_70166_s
                || stand.field_70165_t != stand.field_70142_S || stand.field_70163_u != stand.field_70137_T
                || stand.field_70161_v != stand.field_70136_U
                || stand.field_70177_z != stand.field_70126_B || stand.field_70125_A != stand.field_70127_C
                || stand.field_70737_aN != 0 || stand.field_70172_ad != 0 || stand.field_70725_aQ != 0
                || stand.field_70733_aJ != 0.0F || stand.field_70732_aI != 0.0F
                || onGroundSpeedFactor != 0.0F || prevOnGroundSpeedFactor != 0.0F
                || movedDistance != prevMovedDistance
                || stand.field_70702_br != 0.0F || stand.field_70701_bs != 0.0F
                || stand.func_70090_H()
                || stand.func_70643_av() != null || stand.func_110144_aD() != null) {
            return false;
        }

        boolean readFromMirror = false;
        if (WATCHER_MIRROR != null && WATCHER_STAMP != null) {
            DataWatcher dw = stand.func_70096_w();
            if (dw != null) {
                try {
                    int stamp = (int) WATCHER_STAMP.invokeExact(dw);
                    if (stamp != Integer.MIN_VALUE || WATCHER_MIRROR != null) {
                        DataWatcher.WatchableObject[] mirror =
                                (DataWatcher.WatchableObject[]) WATCHER_MIRROR.invokeExact(dw);
                        if (mirror != null && mirror.length > 10) {
                            DataWatcher.WatchableObject w0 = mirror[0];
                            DataWatcher.WatchableObject w6 = mirror[6];
                            DataWatcher.WatchableObject w7 = mirror[7];
                            DataWatcher.WatchableObject w10 = mirror[10];
                            if (w0 != null && w6 != null && w7 != null && w10 != null) {
                                Object o0 = w0.func_75669_b();
                                Object o6 = w6.func_75669_b();
                                Object o7 = w7.func_75669_b();
                                Object o10 = w10.func_75669_b();
                                if (o0 instanceof Byte && o6 instanceof Float
                                        && o7 instanceof Integer && o10 instanceof Byte) {
                                    byte flags0 = ((Byte) o0).byteValue();
                                    byte standFlags = ((Byte) o10).byteValue();
                                    boolean noGravity = (standFlags & 2) != 0;
                                    float health = ((Float) o6).floatValue();
                                    int potionColor = ((Integer) o7).intValue();
                                    // Bit 0 = burning, bit 3 = sprinting.
                                    boolean activeStatusFlag = ((flags0 & 9) != 0) || hasFireTicks(stand);
                                    readFromMirror = true;
                                    if (!noGravity || health <= 0.0F || activeStatusFlag || potionColor != 0) {
                                        return false;
                                    }
                                    if (!hasNoActivePotions(stand)) return false;
                                    stand.field_70760_ar = stand.field_70126_B;
                                    stand.field_70761_aq = stand.field_70177_z;
                                    stand.field_70758_at = stand.field_70759_as;
                                    stand.field_70141_P = stand.field_70140_Q;
                                    stand.field_70727_aS = stand.field_70726_aT;
                                    return true;
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                    readFromMirror = false;
                }
            }
        }

        if (!readFromMirror) {
            boolean noGravity = stand.func_175423_p();
            float health = stand.func_110143_aJ();
            boolean activeStatusFlag = stand.func_70027_ad() || stand.func_70051_ag();
            int potionColor = stand.func_70096_w().func_75679_c(7);
            if (!canFastTickArmorStand(true, false, false, stand.field_70173_aa, stand.func_82150_aj(),
                    noGravity, stand.field_70163_u, true, 0, false, 0,
                    0.0D, 0.0D, 0.0D, true, true, 0, 0, 0, health, true,
                    activeStatusFlag, potionColor == 0 && hasNoActivePotions(stand), true)) {
                return false;
            }
        }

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
        // Visibility does not alter EntityLivingBase.onUpdate when potionColor == 0 and noPotions;
        // keeping noGravity ensures survival/gravity stands always run full vanilla physics.
        return isRemote && !isDead && !firstUpdate && ticksExisted > 5
                && noGravity && posY >= -64.0D && noRide
                && newPosRotationIncrements <= 0 && !isJumping && recentlyHit <= 0
                && motionX == 0.0D && motionY == 0.0D && motionZ == 0.0D
                && posUnchanged && rotUnchanged
                && hurtTime == 0 && hurtResistantTime == 0 && deathTime == 0
                && health > 0.0F && idleMotionState && !activeStatusFlag
                && noPotions && noTargets;
    }

    // ---- 5. O(N) in-place particle compaction (EffectRenderer.func_178925_a) ----

    /**
     * Single-pass O(N) in-place removal of dead particles, preserving exact live particle order.
     * Replaces vanilla/OptiFine {@code list.removeAll(deadList)} which is O(N * M) on ArrayList.
     */
    public static void compactDeadParticles(List<EntityFX> list) {
        int size = list.size();
        int write = 0;
        for (int read = 0; read < size; read++) {
            EntityFX fx = list.get(read);
            if (fx == null || !fx.field_70128_L) {
                if (write != read) list.set(write, fx);
                write++;
            }
        }
        if (write < size) {
            list.subList(write, size).clear();
        }
    }

    /**
     * Marks the oldest {@code count} particles dead (matching OptiFine's >20ms budget trim)
     * so a single subsequent {@link #compactDeadParticles(List)} pass removes them in O(N).
     */
    public static void expireOldestParticles(List<EntityFX> list, int count) {
        int limit = Math.min(count, list.size());
        for (int i = 0; i < limit; i++) {
            EntityFX fx = list.get(i);
            if (fx != null) fx.func_70106_y();
        }
    }

    // ---- 6. Zero-alloc entity collision scan (World.func_72945_a) ----

    /**
     * Exact replacement for the entity-collision tail of {@code World.getCollidingBoundingBoxes}.
     * Avoids allocating an expanded {@code AxisAlignedBB} and temporary {@code ArrayList<Entity>},
     * and skips per-entity AABB/spectator checks for non-collidable classes (e.g. players, armor stands)
     * when {@code entityIn} does not override {@code Entity.getCollisionBox(Entity)}.
     */
    public static void appendEntityCollisionBoxes(World world, Entity entityIn, AxisAlignedBB bb,
            List<AxisAlignedBB> out) {
        if (world == null || entityIn == null || bb == null) return;
        if (!world.field_72995_K || world.getClass() != WorldClient.class || MULTI_MAP_VALUES == null) {
            appendEntityCollisionBoxesVanilla(world, entityIn, bb, out);
            return;
        }
        int sizeBefore = out.size();
        boolean selfCustom = HAS_CUSTOM_COLLISION_BOX.get(entityIn.getClass()).booleanValue();
        double exMinX = bb.field_72340_a - 0.25D;
        double exMinY = bb.field_72338_b - 0.25D;
        double exMinZ = bb.field_72339_c - 0.25D;
        double exMaxX = bb.field_72336_d + 0.25D;
        double exMaxY = bb.field_72337_e + 0.25D;
        double exMaxZ = bb.field_72334_f + 0.25D;

        double maxR = 2.0D;
        if (WORLD_MAX_ENTITY_RADIUS != null) {
            try {
                maxR = (double) WORLD_MAX_ENTITY_RADIUS.invokeExact();
            } catch (Throwable ignored) {
                maxR = 2.0D;
            }
        }

        int minCX = MathHelper.func_76128_c((exMinX - maxR) / 16.0D);
        int maxCX = MathHelper.func_76128_c((exMaxX + maxR) / 16.0D);
        int minCZ = MathHelper.func_76128_c((exMinZ - maxR) / 16.0D);
        int maxCZ = MathHelper.func_76128_c((exMaxZ + maxR) / 16.0D);
        int rawMinCY = MathHelper.func_76128_c((exMinY - maxR) / 16.0D);
        int rawMaxCY = MathHelper.func_76128_c((exMaxY + maxR) / 16.0D);

        IChunkProvider provider = world.func_72863_F();
        if (provider == null) return;

        Class<?> lastSkipCls = null;
        for (int cx = minCX; cx <= maxCX; cx++) {
            for (int cz = minCZ; cz <= maxCZ; cz++) {
                if (!provider.func_73149_a(cx, cz)) continue;
                Chunk chunk = world.func_72964_e(cx, cz);
                if (chunk == null) continue;
                ClassInheritanceMultiMap<Entity>[] lists = chunk.func_177429_s();
                if (lists == null || lists.length == 0) continue;
                int minCY = MathHelper.func_76125_a(rawMinCY, 0, lists.length - 1);
                int maxCY = MathHelper.func_76125_a(rawMaxCY, 0, lists.length - 1);
                for (int cy = minCY; cy <= maxCY; cy++) {
                    ClassInheritanceMultiMap<Entity> map = lists[cy];
                    if (map == null) continue;
                    List<?> vals;
                    try {
                        vals = (List<?>) MULTI_MAP_VALUES.invokeExact(map);
                    } catch (Throwable ignored) {
                        out.subList(sizeBefore, out.size()).clear();
                        appendEntityCollisionBoxesVanilla(world, entityIn, bb, out);
                        return;
                    }
                    if (vals == null || vals.isEmpty()) continue;
                    int m = vals.size();
                    for (int j = 0; j < m; j++) {
                        Entity other = (Entity) vals.get(j);
                        if (other == null || other == entityIn) continue;
                        if (!selfCustom) {
                            Class<?> cls = other.getClass();
                            if (cls == lastSkipCls) continue;
                            int flags = OTHER_COLLISION_FLAGS.get(cls).intValue();
                            if (flags == 0) {
                                lastSkipCls = cls;
                                continue;
                            }
                            if (intersectsCoords(other.func_174813_aQ(), exMinX, exMinY, exMinZ, exMaxX, exMaxY, exMaxZ)) {
                                if ((flags & CF_COLLISION_BB) != 0 && !isSpectator(other)) {
                                    AxisAlignedBB coll = other.func_70046_E();
                                    if (coll != null && coll.func_72326_a(bb)) out.add(coll);
                                }
                                if ((flags & CF_HAS_PARTS) != 0) {
                                    addCollidingParts(entityIn, other, bb, exMinX, exMinY, exMinZ, exMaxX, exMaxY, exMaxZ,
                                            false, out);
                                }
                            }
                        } else {
                            if (intersectsCoords(other.func_174813_aQ(), exMinX, exMinY, exMinZ, exMaxX, exMaxY, exMaxZ)) {
                                if (!isSpectator(other)) {
                                    AxisAlignedBB coll = other.func_70046_E();
                                    if (coll != null && coll.func_72326_a(bb)) out.add(coll);
                                    AxisAlignedBB custom = entityIn.func_70114_g(other);
                                    if (custom != null && custom.func_72326_a(bb)) out.add(custom);
                                }
                                addCollidingParts(entityIn, other, bb, exMinX, exMinY, exMinZ, exMaxX, exMaxY, exMaxZ,
                                        true, out);
                            }
                        }
                    }
                }
            }
        }

        if (Vulkan.audit() && auditCollisionChecks < AUDIT_LIMIT) {
            List<AxisAlignedBB> expected = new java.util.ArrayList<>(out.size() - sizeBefore + 2);
            appendEntityCollisionBoxesVanilla(world, entityIn, bb, expected);
            int actualCount = out.size() - sizeBefore;
            boolean match = actualCount == expected.size();
            for (int i = 0; match && i < actualCount; i++) {
                AxisAlignedBB a = out.get(sizeBefore + i);
                AxisAlignedBB b = expected.get(i);
                if (a != b && (a == null || b == null
                        || a.field_72340_a != b.field_72340_a || a.field_72338_b != b.field_72338_b
                        || a.field_72339_c != b.field_72339_c || a.field_72336_d != b.field_72336_d
                        || a.field_72337_e != b.field_72337_e || a.field_72334_f != b.field_72334_f)) {
                    match = false;
                }
            }
            if (!match) {
                throw new AssertionError("Fast entity collision boxes diverged: actual=" + actualCount
                        + ", expected=" + expected.size());
            }
            auditCollisionChecks++;
        }
    }

    private static void addCollidingParts(Entity entityIn, Entity owner, AxisAlignedBB bb,
            double exMinX, double exMinY, double exMinZ, double exMaxX, double exMaxY, double exMaxZ,
            boolean selfCustom, List<AxisAlignedBB> out) {
        Entity[] parts = owner.func_70021_al();
        if (parts == null) return;
        for (int i = 0; i < parts.length; i++) {
            Entity part = parts[i];
            if (part == null || part == entityIn) continue;
            if (!intersectsCoords(part.func_174813_aQ(), exMinX, exMinY, exMinZ, exMaxX, exMaxY, exMaxZ)) continue;
            if (isSpectator(part)) continue;
            AxisAlignedBB coll = part.func_70046_E();
            if (coll != null && coll.func_72326_a(bb)) out.add(coll);
            if (selfCustom) {
                AxisAlignedBB custom = entityIn.func_70114_g(part);
                if (custom != null && custom.func_72326_a(bb)) out.add(custom);
            }
        }
    }

    private static boolean intersectsCoords(AxisAlignedBB box,
            double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        return box != null
                && box.field_72336_d > minX && box.field_72340_a < maxX
                && box.field_72337_e > minY && box.field_72338_b < maxY
                && box.field_72334_f > minZ && box.field_72339_c < maxZ;
    }

    private static boolean isSpectator(Entity entity) {
        return entity instanceof EntityPlayer && ((EntityPlayer) entity).func_175149_v();
    }

    private static void appendEntityCollisionBoxesVanilla(World world, Entity entityIn, AxisAlignedBB bb,
            List<AxisAlignedBB> out) {
        List<Entity> list = world.func_72839_b(entityIn, bb.func_72314_b(0.25D, 0.25D, 0.25D));
        for (int i = 0; i < list.size(); i++) {
            Entity other = list.get(i);
            AxisAlignedBB coll = other.func_70046_E();
            if (coll != null && coll.func_72326_a(bb)) out.add(coll);
            coll = entityIn.func_70114_g(other);
            if (coll != null && coll.func_72326_a(bb)) out.add(coll);
        }
    }

    // ---- 7. Zero-alloc particle brightness (EntityFX.func_180434_a) ----

    /**
     * Exact zero-allocation replacement for {@code fx.func_70070_b(partialTicks)} in
     * {@code EntityFX.func_180434_a}, reusing a single {@code MutableBlockPos} on the client render thread.
     */
    public static int particleBrightness(EntityFX fx, float partialTicks) {
        if (fx != null && STOCK_PARTICLE_LIGHT.get(fx.getClass()).booleanValue()) {
            World world = fx.field_70170_p;
            if (world != null && world.getClass() == WorldClient.class) {
                BlockPos.MutableBlockPos pos = PARTICLE_POS.func_181079_c(
                        MathHelper.func_76128_c(fx.field_70165_t),
                        MathHelper.func_76128_c(fx.field_70163_u + (double) fx.func_70047_e()),
                        MathHelper.func_76128_c(fx.field_70161_v));
                int light = world.func_175667_e(pos) ? world.func_175626_b(pos, 0) : 0;
                if (Vulkan.audit() && auditParticleLightChecks < AUDIT_LIMIT) {
                    if (light != fx.func_70070_b(partialTicks)) {
                        throw new AssertionError("Particle brightness diverged for " + fx.getClass().getName());
                    }
                    auditParticleLightChecks++;
                }
                return light;
            }
        }
        return fx.func_70070_b(partialTicks);
    }

    // ---- 8. Cached GuiNewChat formatted text (GuiNewChat.func_146230_a) ----

    private static boolean isPureLeafTextTree(IChatComponent root, List<IChatComponent> siblings) {
        if (root.getClass() != ChatComponentText.class) return false;
        for (int i = 0, n = siblings.size(); i < n; ++i) {
            IChatComponent sib = siblings.get(i);
            if (sib == null || sib.getClass() != ChatComponentText.class || !sib.func_150253_a().isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Identity-keyed weak cache for {@code IChatComponent.func_150254_d()} in {@code GuiNewChat.drawChat},
     * eliminating per-frame {@code StringBuilder}/{@code char[]} allocations across visible chat lines.
     */
    public static String cachedChatText(IChatComponent component) {
        if (component == null) return "";
        if (component.getClass() != ChatComponentText.class) {
            return component.func_150254_d();
        }
        List<IChatComponent> siblings = component.func_150253_a();
        int sibs = siblings.size();
        int idx = System.identityHashCode(component) & CHAT_CACHE_MASK;
        ChatEntry e1 = chatEntries[idx];
        if (e1 != null && e1.ref.get() == component && e1.siblings == sibs) {
            if (Vulkan.audit() && auditChatChecks < AUDIT_LIMIT) {
                if (!e1.text.equals(component.func_150254_d()))
                    throw new AssertionError("Cached chat text diverged");
                auditChatChecks++;
            }
            return e1.text;
        }
        int alt = idx ^ 1;
        ChatEntry e2 = chatEntries[alt];
        if (e2 != null && e2.ref.get() == component && e2.siblings == sibs) {
            if (Vulkan.audit() && auditChatChecks < AUDIT_LIMIT) {
                if (!e2.text.equals(component.func_150254_d()))
                    throw new AssertionError("Cached chat text diverged");
                auditChatChecks++;
            }
            return e2.text;
        }
        String text = component.func_150254_d();
        if (isPureLeafTextTree(component, siblings)) {
            int dst = (e1 == null || e1.ref.get() == null) ? idx
                    : (e2 == null || e2.ref.get() == null) ? alt : idx;
            chatEntries[dst] = new ChatEntry(component, text, sibs);
        }
        return text;
    }

    static void clearChatCacheForTest() {
        Arrays.fill(chatEntries, null);
        auditChatChecks = 0;
    }

    // ---- 9. Cached BossStatus display name (BossStatus.func_82824_a) ----

    /**
     * Zero-allocation replacement for {@code boss.func_145748_c_().func_150254_d()} in
     * {@code BossStatus.setBossStatus}, avoiding per-frame UUID/NBT hover serialization.
     */
    public static String bossDisplayName(IBossDisplayData boss) {
        if (boss instanceof Entity && STOCK_BOSS_NAME.get(boss.getClass()).booleanValue()) {
            String raw = ((Entity) boss).func_70005_c_();
            if (raw != null) {
                String formatted;
                if (raw == lastBossRawName && lastBossFormattedName != null) {
                    formatted = lastBossFormattedName;
                } else {
                    formatted = raw + "\u00a7r";
                    lastBossRawName = raw;
                    lastBossFormattedName = formatted;
                }
                if (Vulkan.audit() && auditBossChecks < AUDIT_LIMIT) {
                    if (!formatted.equals(boss.func_145748_c_().func_150254_d()))
                        throw new AssertionError("Boss display name diverged");
                    auditBossChecks++;
                }
                return formatted;
            }
        }
        return boss.func_145748_c_().func_150254_d();
    }

    static void clearBossCacheForTest() {
        lastBossRawName = null;
        lastBossFormattedName = null;
        auditBossChecks = 0;
    }

    // ---- 10. Zero-alloc GuiIngame scoreboard rendering (GuiIngame.func_180475_a) ----

    static String formatScoreTeamName(ScorePlayerTeam team, String playerName) {
        if (team == null) return playerName;
        if (team.getClass() != ScorePlayerTeam.class) return ScorePlayerTeam.func_96667_a(team, playerName);
        String pre = team.func_96668_e();
        String suf = team.func_96663_f();
        if (pre == null) pre = "";
        if (suf == null) suf = "";
        if (pre.isEmpty() && suf.isEmpty()) return playerName;
        int idx = (System.identityHashCode(pre) ^ (System.identityHashCode(playerName) * 31)
                ^ (System.identityHashCode(suf) * 17)) & SB_CACHE_MASK;
        if (sbPrefix[idx] == pre && sbPlayer[idx] == playerName && sbSuffix[idx] == suf) {
            return sbFormatted[idx];
        }
        String formatted = ScorePlayerTeam.func_96667_a(team, playerName);
        sbPrefix[idx] = pre;
        sbPlayer[idx] = playerName;
        sbSuffix[idx] = suf;
        sbFormatted[idx] = formatted;
        return formatted;
    }

    static String formatScorePoints(int points) {
        if (points >= SCORE_RED_MIN && points < SCORE_RED_MAX) {
            return SCORE_RED_STRINGS[points - SCORE_RED_MIN];
        }
        return EnumChatFormatting.RED + "" + points;
    }

    private static int cachedScoreRowWidth(FontRenderer font, String rowName, String scoreStr) {
        int flags = (font.func_82883_a() ? 1 : 0) | (font.func_78260_a() ? 2 : 0);
        if (flags != sbWidthFontFlags) {
            Arrays.fill(sbWidthFont, null);
            Arrays.fill(sbWidthName, null);
            Arrays.fill(sbWidthScore, null);
            Arrays.fill(sbWidthVal, 0);
            sbWidthFontFlags = flags;
        }
        int idx = (System.identityHashCode(rowName) ^ (System.identityHashCode(scoreStr) * 31)) & SB_CACHE_MASK;
        if (sbWidthFont[idx] == font && sbWidthName[idx] == rowName && sbWidthScore[idx] == scoreStr) {
            return sbWidthVal[idx];
        }
        int w = font.func_78256_a(rowName + ": " + scoreStr);
        sbWidthFont[idx] = font;
        sbWidthName[idx] = rowName;
        sbWidthScore[idx] = scoreStr;
        sbWidthVal[idx] = w;
        return w;
    }

    /**
     * Exact zero-allocation replacement for {@code GuiIngame.func_180475_a} (renderScoreboard).
     * Reuses a scratch list and small identity caches for team formatting, red score strings,
     * and row widths while preserving exact vanilla truncation and draw order.
     */
    public static boolean renderScoreboard(GuiIngame gui, ScoreObjective objective, ScaledResolution scaledRes) {
        if (gui == null || objective == null || scaledRes == null) return false;
        FontRenderer font = gui.func_175179_f();
        if (font == null) return false;
        Scoreboard scoreboard = objective.func_96682_a();
        Collection<Score> raw = scoreboard.func_96534_i(objective);
        sbScratch.clear();
        for (Score s : raw) {
            if (s != null) {
                String name = s.func_96653_e();
                if (name != null && !name.startsWith("#")) {
                    sbScratch.add(s);
                }
            }
        }
        int filteredSize = sbScratch.size();
        int start = 0;
        if (filteredSize > 15) {
            int skip = raw.size() - 15;
            if (skip > 0) start = Math.min(filteredSize, skip);
        }
        int count = filteredSize - start;
        if (count > sbRowNames.length) {
            sbScratch.clear();
            return false;
        }
        String title = objective.func_96678_d();
        int maxWidth = font.func_78256_a(title);
        boolean audit = Vulkan.audit() && auditScoreboardChecks < AUDIT_LIMIT;
        for (int i = 0; i < count; ++i) {
            Score score = sbScratch.get(start + i);
            String playerName = score.func_96653_e();
            ScorePlayerTeam team = scoreboard.func_96509_i(playerName);
            String rowName = formatScoreTeamName(team, playerName);
            String scoreStr = formatScorePoints(score.func_96652_c());
            sbRowNames[i] = rowName;
            sbRowScores[i] = scoreStr;
            int w = cachedScoreRowWidth(font, rowName, scoreStr);
            if (audit) {
                String expectedName = ScorePlayerTeam.func_96667_a(team, playerName);
                String expectedScore = EnumChatFormatting.RED + "" + score.func_96652_c();
                if (!rowName.equals(expectedName) || !scoreStr.equals(expectedScore)
                        || w != font.func_78256_a(expectedName + ": " + expectedScore)) {
                    throw new AssertionError("Scoreboard cache diverged from vanilla");
                }
            }
            if (w > maxWidth) maxWidth = w;
        }
        if (audit) auditScoreboardChecks++;
        int fontH = font.field_78288_b;
        int totalH = count * fontH;
        int baseY = scaledRes.func_78328_b() / 2 + totalH / 3;
        int margin = 3;
        int leftX = scaledRes.func_78326_a() - maxWidth - margin;
        int rightX = scaledRes.func_78326_a() - margin + 2;
        for (int i = 0; i < count; ++i) {
            int row = i + 1;
            int y = baseY - row * fontH;
            String rowName = sbRowNames[i];
            String scoreStr = sbRowScores[i];
            Gui.func_73734_a(leftX - 2, y, rightX, y + fontH, 1342177280);
            font.func_78276_b(rowName, leftX, y, 553648127);
            font.func_78276_b(scoreStr, rightX - font.func_78256_a(scoreStr), y, 553648127);
            if (row == count) {
                Gui.func_73734_a(leftX - 2, y - fontH - 1, rightX, y - 1, 1610612736);
                Gui.func_73734_a(leftX - 2, y - 1, rightX, y, 1342177280);
                font.func_78276_b(title, leftX + maxWidth / 2 - font.func_78256_a(title) / 2,
                        y - fontH, 553648127);
            }
        }
        sbScratch.clear();
        for (int i = 0; i < count; ++i) {
            sbRowNames[i] = null;
            sbRowScores[i] = null;
        }
        return true;
    }

    public static void clearScoreboardWidthCache() {
        Arrays.fill(sbWidthName, null);
        Arrays.fill(sbWidthScore, null);
        Arrays.fill(sbWidthFont, null);
        Arrays.fill(sbWidthVal, 0);
        sbWidthFontFlags = -1;
    }

    public static void clearVisualCaches() {
        Arrays.fill(chatEntries, null);
        lastBossRawName = null;
        lastBossFormattedName = null;
        Arrays.fill(sbPrefix, null);
        Arrays.fill(sbPlayer, null);
        Arrays.fill(sbSuffix, null);
        Arrays.fill(sbFormatted, null);
        clearScoreboardWidthCache();
    }

    static void clearScoreboardCacheForTest() {
        Arrays.fill(sbPrefix, null);
        Arrays.fill(sbPlayer, null);
        Arrays.fill(sbSuffix, null);
        Arrays.fill(sbFormatted, null);
        clearScoreboardWidthCache();
        auditScoreboardChecks = 0;
    }
}
