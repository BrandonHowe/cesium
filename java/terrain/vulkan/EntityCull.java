package terrain.vulkan;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.culling.ClippingHelper;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.entity.DataWatcher;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLiving;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.monster.EntityGuardian;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.projectile.EntityWitherSkull;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.tileentity.TileEntityBanner;
import net.minecraft.tileentity.TileEntityBeacon;
import net.minecraft.tileentity.TileEntityChest;
import net.minecraft.tileentity.TileEntityEnchantmentTable;
import net.minecraft.tileentity.TileEntityEnderChest;
import net.minecraft.tileentity.TileEntityEndPortal;
import net.minecraft.tileentity.TileEntityPiston;
import net.minecraft.tileentity.TileEntitySign;
import net.minecraft.tileentity.TileEntitySkull;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ClassInheritanceMultiMap;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.EmptyChunk;
import terrain.client.M5Queue;
import terrain.client.SectionEntry;
import terrain.client.SpikeProf;

/**
 * Bulk native SSE2 frustum + analytical occlusion::Shadows wall culling for
 * entities and block entities inside RenderGlobal.renderEntities.
 *
 * Correctness invariants:
 * - Through-wall nameplates: EntityPlayer, named entities (hasCustomName /
 *   alwaysRenderNameTag), and the crosshair-pointed entity NEVER enable wall
 *   occlusion (allowWallOcclusion = 0), preserving vanilla dim nametags drawn
 *   with GL_DEPTH_TEST disabled behind solid walls.
 * - Protected entities: viewEntity, entities ridden by the local player,
 *   ignoreFrustumCheck entities, EntityWitherSkull, leashed EntityLiving,
 *   beaming EntityGuardian, and unknown non-vanilla entity classes bypass
 *   culling completely.
 * - Block entities: never cull TileEntity.INFINITE_EXTENT_AABB, beacons,
 *   end portals, pistons, or any non-finite/null AABB; all finite block
 *   entities enable wall occlusion (none disable GL_DEPTH_TEST).
 * - Conservative expansion: entity boxes are padded horizontally (+0.25 + |dx|),
 *   bottom (+0.1 + |dy|), and top (+0.5 + |dy|) for held items, hats, flames,
 *   and tick interpolation.
 */
public final class EntityCull {
    static final byte FLAG_ALLOW_WALL = 1;
    static final byte FLAG_IGNORE_FRUSTUM = 2;

    static final byte VIS_FRUSTUM_CULLED = 0;
    static final byte VIS_WALL_OCCLUDED = 1;
    static final byte VIS_VISIBLE = 2;

    private static final boolean DISABLED = Boolean.getBoolean("nativeterrain.noEntityCull");
    private static final boolean SECTION_FAST = !Boolean.getBoolean("nativeterrain.noEntitySectionFast");
    private static final int INITIAL_CAP = 1024;

    static final int SEC_OUTSIDE = -1;
    static final int SEC_INTERSECT = 0;
    static final int SEC_INSIDE = 1;

    interface CullBackend {
        void cull(FloatBuffer boxes, ByteBuffer flags, ByteBuffer outVis, int count, float[] viewProj16);
    }

    // Package-private test hook (null in production -> calls Vulkan.cullBoxes directly).
    static CullBackend testBackend;

    private static final MethodHandle FRUSTUM_HELPER;
    private static final MethodHandle FRUSTUM_X;
    private static final MethodHandle FRUSTUM_Y;
    private static final MethodHandle FRUSTUM_Z;
    private static final MethodHandle MULTI_MAP_VALUES;
    private static final MethodHandle INFO_SECTION;
    private static final MethodHandle TILE_RENDER_BOX;
    private static final MethodHandle WATCHER_MIRROR;
    private static final MethodHandle WATCHER_STAMP;
    private static final AxisAlignedBB INFINITE_AABB;

    static {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        FRUSTUM_HELPER = findGetter(lookup, Frustum.class, "field_78552_a", ClippingHelper.class);
        FRUSTUM_X = findGetter(lookup, Frustum.class, "field_78550_b", double.class);
        FRUSTUM_Y = findGetter(lookup, Frustum.class, "field_78551_c", double.class);
        FRUSTUM_Z = findGetter(lookup, Frustum.class, "field_78549_d", double.class);
        MULTI_MAP_VALUES = findGetter(lookup, ClassInheritanceMultiMap.class, "field_181745_e", List.class);

        MethodHandle infoSec = null;
        try {
            Class<?> infoCls = Class.forName(
                    "net.minecraft.client.renderer.RenderGlobal$ContainerLocalRenderInformation",
                    false, EntityCull.class.getClassLoader());
            Field f = infoCls.getDeclaredField("field_178036_a");
            f.setAccessible(true);
            infoSec = lookup.unreflectGetter(f).asType(MethodType.methodType(RenderChunk.class, Object.class));
        } catch (ReflectiveOperationException | SecurityException ignored) {
            infoSec = null;
        }
        INFO_SECTION = infoSec;

        MethodHandle tileBox = null;
        AxisAlignedBB infiniteBox = null;
        try {
            Method m = TileEntity.class.getMethod("getRenderBoundingBox");
            tileBox = lookup.unreflect(m).asType(MethodType.methodType(AxisAlignedBB.class, TileEntity.class));
        } catch (ReflectiveOperationException | SecurityException ignored) {
            tileBox = null;
        }
        try {
            Field f = TileEntity.class.getField("INFINITE_EXTENT_AABB");
            Object val = f.get(null);
            if (val instanceof AxisAlignedBB) infiniteBox = (AxisAlignedBB) val;
        } catch (ReflectiveOperationException | SecurityException ignored) {
            infiniteBox = null;
        }
        TILE_RENDER_BOX = tileBox;
        INFINITE_AABB = infiniteBox;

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

    private static final int CF_PROTECTED = 1;
    private static final int CF_LIVING = 2;
    private static final int CF_GUARDIAN = 4;
    private static final int CF_PLAYER = 8;
    private static final int CF_WATCHER_NAME = 16;

    private static final ClassValue<Integer> ENTITY_FLAGS = new ClassValue<Integer>() {
        @Override protected Integer computeValue(Class<?> type) {
            int flags = 0;
            boolean stock = type.getName().startsWith("net.minecraft.");
            if (!stock || EntityWitherSkull.class.isAssignableFrom(type)) flags |= CF_PROTECTED;
            if (EntityLiving.class.isAssignableFrom(type)) flags |= CF_LIVING;
            if (EntityGuardian.class.isAssignableFrom(type)) flags |= CF_GUARDIAN;
            if (EntityPlayer.class.isAssignableFrom(type)) flags |= CF_PLAYER;
            if (stock && (flags & CF_PLAYER) == 0 && usesStockWatcherName(type)) {
                flags |= CF_WATCHER_NAME;
            }
            return flags;
        }
    };

    private static boolean usesStockWatcherName(Class<?> type) {
        try {
            if (type.getMethod("func_145818_k_").getDeclaringClass() != Entity.class) return false;
            if (type.getMethod("func_174833_aM").getDeclaringClass() != Entity.class) return false;
            Class<?> forRender = type.getMethod("func_94059_bO").getDeclaringClass();
            return forRender == Entity.class || forRender == EntityLivingBase.class;
        } catch (ReflectiveOperationException | SecurityException e) {
            return false;
        }
    }

    // Reusable direct native buffers and flat Java staging mirrors (never reallocated in steady state).
    private static int boxCapacity = INITIAL_CAP;
    private static FloatBuffer boxesBuf = allocateFloatBuffer(INITIAL_CAP * 6);
    private static ByteBuffer flagsBuf = allocateByteBuffer(INITIAL_CAP);
    private static ByteBuffer outVisBuf = allocateByteBuffer(INITIAL_CAP);
    private static float[] boxesArr = new float[INITIAL_CAP * 6];
    private static byte[] flagsArr = new byte[INITIAL_CAP];
    private static byte[] outVisArr = new byte[INITIAL_CAP];
    private static double[] auditBoxes;

    // Pass-local 64x64 direct-mapped chunk column cache (zero collisions up to render distance 31;
    // populated slots are cleared in finally before prepareEntities returns).
    private static final int CHUNK_CACHE_SIDE = 64;
    private static final int CHUNK_CACHE_SIDE_MASK = CHUNK_CACHE_SIDE - 1;
    private static final int CHUNK_CACHE_SIZE = CHUNK_CACHE_SIDE * CHUNK_CACHE_SIDE;
    private static final long[] chunkCacheKeys = new long[CHUNK_CACHE_SIZE];
    private static final int[] chunkCacheEpoch = new int[CHUNK_CACHE_SIZE];
    private static final Chunk[] chunkCacheVals = new Chunk[CHUNK_CACHE_SIZE];
    private static final int[] chunkCacheDirty = new int[CHUNK_CACHE_SIZE];
    private static int chunkEpoch;

    // Reusable candidate staging arrays (shared between entities & tiles passes, which are sequential).
    private static Object[] candItems = new Object[INITIAL_CAP];
    private static int[] candBoxIdx = new int[INITIAL_CAP];
    private static Object[] secInfos = new Object[256];
    private static Object[] secSources = new Object[256];
    private static int[] secStarts = new int[256];
    private static int[] secEnds = new int[256];

    // Active surviving entity pass state.
    private static final ArrayList<Object> filteredEntitySections = new ArrayList<>(256);
    private static Object[] entitySurvivors = new Object[INITIAL_CAP];
    private static Object[] entitySurvivingMaps = new Object[256];
    private static int[] entitySurvivingStarts = new int[256];
    private static int[] entitySurvivingEnds = new int[256];
    private static int entitySurvivingCount, entitySurvivingSecCount, entitySecCursor;
    private static boolean entityPassActive;
    private static final SliceIterator entityIter = new SliceIterator();

    // Active surviving block-entity pass state.
    private static final ArrayList<Object> filteredTileSections = new ArrayList<>(256);
    private static Object[] tileSurvivors = new Object[INITIAL_CAP];
    private static Object[] tileSurvivingLists = new Object[256];
    private static int[] tileSurvivingStarts = new int[256];
    private static int[] tileSurvivingEnds = new int[256];
    private static int tileSurvivingCount, tileSurvivingSecCount, tileSecCursor;
    private static boolean tilePassActive;
    private static final SliceIterator tileIter = new SliceIterator();

    // Reusable 6-plane unit-normal frustum extracted once per pass from ClippingHelper.clippingMatrix.
    private static final float[] frustumPlanes = new float[24];
    private static final float[] frustumAbsSum = new float[6];

    // Audit / diagnostic counters.
    private static long tested, frustumCulled, wallCulled;
    private static long entityTested, entityFrustum, entityWall;
    private static long tileTested, tileFrustum, tileWall;
    private static long sectionInsideSkipped, sectionOutsideDropped, sectionAudited;

    private EntityCull() {}

    private static FloatBuffer allocateFloatBuffer(int floats) {
        return ByteBuffer.allocateDirect(floats * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    private static ByteBuffer allocateByteBuffer(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }

    private static void ensureBoxCapacity(int needed) {
        if (needed <= boxCapacity) return;
        int next = boxCapacity;
        while (next < needed) next <<= 1;
        boxCapacity = next;
        boxesBuf = allocateFloatBuffer(next * 6);
        flagsBuf = allocateByteBuffer(next);
        outVisBuf = allocateByteBuffer(next);
        boxesArr = Arrays.copyOf(boxesArr, next * 6);
        flagsArr = Arrays.copyOf(flagsArr, next);
        outVisArr = new byte[next];
        if (auditBoxes != null) auditBoxes = Arrays.copyOf(auditBoxes, next * 6);
    }

    private static void ensureAuditBoxes(int needed) {
        if (auditBoxes == null) {
            auditBoxes = new double[Math.max(boxCapacity, needed) * 6];
        } else if (auditBoxes.length < needed * 6) {
            auditBoxes = Arrays.copyOf(auditBoxes, Math.max(boxCapacity, needed) * 6);
        }
    }

    private static void ensureCandCapacity(int needed) {
        if (needed <= candItems.length) return;
        int next = candItems.length;
        while (next < needed) next <<= 1;
        candItems = Arrays.copyOf(candItems, next);
        candBoxIdx = Arrays.copyOf(candBoxIdx, next);
    }

    private static void ensureSecCapacity(int needed) {
        if (needed <= secInfos.length) return;
        int next = secInfos.length;
        while (next < needed) next <<= 1;
        secInfos = Arrays.copyOf(secInfos, next);
        secSources = Arrays.copyOf(secSources, next);
        secStarts = Arrays.copyOf(secStarts, next);
        secEnds = Arrays.copyOf(secEnds, next);
    }

    private static void ensureEntitySurvCapacity(int items, int secs) {
        if (items > entitySurvivors.length) {
            int next = entitySurvivors.length;
            while (next < items) next <<= 1;
            entitySurvivors = Arrays.copyOf(entitySurvivors, next);
        }
        if (secs > entitySurvivingMaps.length) {
            int next = entitySurvivingMaps.length;
            while (next < secs) next <<= 1;
            entitySurvivingMaps = Arrays.copyOf(entitySurvivingMaps, next);
            entitySurvivingStarts = Arrays.copyOf(entitySurvivingStarts, next);
            entitySurvivingEnds = Arrays.copyOf(entitySurvivingEnds, next);
        }
    }

    private static void ensureTileSurvCapacity(int items, int secs) {
        if (items > tileSurvivors.length) {
            int next = tileSurvivors.length;
            while (next < items) next <<= 1;
            tileSurvivors = Arrays.copyOf(tileSurvivors, next);
        }
        if (secs > tileSurvivingLists.length) {
            int next = tileSurvivingLists.length;
            while (next < secs) next <<= 1;
            tileSurvivingLists = Arrays.copyOf(tileSurvivingLists, next);
            tileSurvivingStarts = Arrays.copyOf(tileSurvivingStarts, next);
            tileSurvivingEnds = Arrays.copyOf(tileSurvivingEnds, next);
        }
    }

    private static RenderChunk renderChunkOf(Object info) {
        if (info instanceof SectionEntry) return ((SectionEntry) info).nt$section();
        if (INFO_SECTION == null || info == null) return null;
        try {
            return (RenderChunk) INFO_SECTION.invokeExact(info);
        } catch (Throwable e) {
            return null;
        }
    }

    private static ClippingHelper clippingHelperOf(Frustum frustum) {
        if (FRUSTUM_HELPER == null) return null;
        try {
            return (ClippingHelper) FRUSTUM_HELPER.invokeExact(frustum);
        } catch (Throwable e) {
            return null;
        }
    }

    private static List<?> valuesOf(ClassInheritanceMultiMap<?> map) {
        if (MULTI_MAP_VALUES == null) return null;
        try {
            return (List<?>) MULTI_MAP_VALUES.invokeExact(map);
        } catch (Throwable e) {
            return null;
        }
    }

    private static AxisAlignedBB tileRenderBoxOf(TileEntity tile) {
        if (TILE_RENDER_BOX == null) return null;
        try {
            return (AxisAlignedBB) TILE_RENDER_BOX.invokeExact(tile);
        } catch (Throwable e) {
            return null;
        }
    }

    static boolean isFiniteBox(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        return Double.isFinite(minX) && Double.isFinite(minY) && Double.isFinite(minZ)
                && Double.isFinite(maxX) && Double.isFinite(maxY) && Double.isFinite(maxZ)
                && minX <= maxX && minY <= maxY && minZ <= maxZ;
    }

    static boolean isProtectedEntity(Entity e, Entity viewEntity, Entity localPlayer) {
        return isProtectedEntityFast(e, ENTITY_FLAGS.get(e.getClass()), viewEntity, localPlayer);
    }

    private static boolean isProtectedEntityFast(Entity e, int cf, Entity viewEntity, Entity localPlayer) {
        if (e == viewEntity) return true;
        if (e.field_70153_n != null && e.field_70153_n == localPlayer) return true;
        if (e.field_70158_ak) return true; // ignoreFrustumCheck
        if ((cf & (CF_PROTECTED | CF_LIVING | CF_GUARDIAN)) == 0) return false;
        if ((cf & CF_PROTECTED) != 0) return true;
        if ((cf & CF_LIVING) != 0 && ((EntityLiving) e).func_110167_bD()) return true; // leashed
        return (cf & CF_GUARDIAN) != 0 && ((EntityGuardian) e).func_175474_cn(); // beam target
    }

    static boolean canRenderName(Entity e, Entity pointedEntity) {
        return (e instanceof EntityPlayer)
                || e.func_145818_k_()   // hasCustomName()
                || e.func_174833_aM()   // getAlwaysRenderNameTag()
                || e.func_94059_bO()    // getAlwaysRenderNameTagForRender()
                || e == pointedEntity;
    }

    private static boolean canRenderNameFast(Entity e, int cf, Entity pointedEntity, boolean auditing) {
        boolean result;
        if ((cf & CF_PLAYER) != 0 || e == pointedEntity) {
            result = true;
        } else if ((cf & CF_WATCHER_NAME) != 0) {
            result = watcherHasName(e);
        } else {
            result = e.func_145818_k_() || e.func_174833_aM() || e.func_94059_bO();
        }
        if (auditing) {
            boolean expected = canRenderName(e, pointedEntity);
            if (result != expected) {
                throw new AssertionError("EntityCull fast canRenderName diverged for " + e.getClass().getName()
                        + ": got " + result + " expected " + expected);
            }
        }
        return result;
    }

    private static boolean watcherHasName(Entity e) {
        if (WATCHER_MIRROR != null && WATCHER_STAMP != null) {
            DataWatcher dw = e.func_70096_w();
            if (dw != null) {
                try {
                    // Single volatile acquire load establishes happens-before with writer updates.
                    int stamp = (int) WATCHER_STAMP.invokeExact(dw);
                    if (stamp != Integer.MIN_VALUE || WATCHER_MIRROR != null) {
                        DataWatcher.WatchableObject[] mirror =
                                (DataWatcher.WatchableObject[]) WATCHER_MIRROR.invokeExact(dw);
                        if (mirror != null && mirror.length > 3) {
                            DataWatcher.WatchableObject w2 = mirror[2];
                            DataWatcher.WatchableObject w3 = mirror[3];
                            if (w2 != null && w3 != null) {
                                Object o2 = w2.func_75669_b();
                                if (o2 instanceof String) {
                                    if (!((String) o2).isEmpty()) return true;
                                    Object o3 = w3.func_75669_b();
                                    if (o3 instanceof Byte) {
                                        return ((Byte) o3).byteValue() == 1;
                                    }
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                    // Fall through to standard getters below.
                }
            }
        }
        // Stock entities with CF_WATCHER_NAME never have func_94059_bO() true unless func_174833_aM() is true.
        return e.func_145818_k_() || e.func_174833_aM();
    }

    /**
     * Extracts 6 inward-pointing unit-normal frustum planes from OpenGL
     * column-major clip matrix {@code vp} (identical convention to native
     * {@code occlusion::buildFrustum6}). Returns false if degenerate.
     */
    static boolean extractFrustumPlanes(float[] vp) {
        if (vp == null || vp.length < 16) return false;
        float maxAbs = 0.0f;
        for (int i = 0; i < 16; ++i) {
            float v = vp[i];
            if (!Float.isFinite(v)) return false;
            float a = Math.abs(v);
            if (a > maxAbs) maxAbs = a;
        }
        if (maxAbs < 1e-6f) return false;

        float r00 = vp[0], r01 = vp[4], r02 = vp[8],  r03 = vp[12];
        float r10 = vp[1], r11 = vp[5], r12 = vp[9],  r13 = vp[13];
        float r20 = vp[2], r21 = vp[6], r22 = vp[10], r23 = vp[14];
        float r30 = vp[3], r31 = vp[7], r32 = vp[11], r33 = vp[15];

        return setPlane(0, r30 - r00, r31 - r01, r32 - r02, r33 - r03)
                && setPlane(1, r30 + r00, r31 + r01, r32 + r02, r33 + r03)
                && setPlane(2, r30 - r10, r31 - r11, r32 - r12, r33 - r13)
                && setPlane(3, r30 + r10, r31 + r11, r32 + r12, r33 + r13)
                && setPlane(4, r30 + r20, r31 + r21, r32 + r22, r33 + r23)
                && setPlane(5, r30 - r20, r31 - r21, r32 - r22, r33 - r23);
    }

    private static boolean setPlane(int idx, float nx, float ny, float nz, float d) {
        float len = (float) Math.sqrt((double) nx * nx + (double) ny * ny + (double) nz * nz);
        if (!Float.isFinite(len) || len < 1e-6f || !Float.isFinite(d)) return false;
        float inv = 1.0f / len;
        nx *= inv;
        ny *= inv;
        nz *= inv;
        d *= inv;
        int pOff = idx * 4;
        frustumPlanes[pOff] = nx;
        frustumPlanes[pOff + 1] = ny;
        frustumPlanes[pOff + 2] = nz;
        frustumPlanes[pOff + 3] = d;
        frustumAbsSum[idx] = Math.abs(nx) + Math.abs(ny) + Math.abs(nz);
        return true;
    }

    /**
     * Classifies a 16x16x16 chunk section centered at camera-relative
     * {@code (cx, cy, cz)} against the 6 extracted frustum planes.
     * Returns {@link #SEC_OUTSIDE} only if the box padded by {@code padOutside}
     * on every side is strictly outside at least one plane; returns
     * {@link #SEC_INSIDE} only if the unpadded 16x16x16 section is strictly
     * inside all 6 planes with >0.05 block margin.
     */
    static int classifySectionBox(float cx, float cy, float cz, float padOutside) {
        final float[] planes = frustumPlanes;
        final float[] absSums = frustumAbsSum;
        float outsideExtent = 8.0f + padOutside;
        boolean allInside = true;
        for (int p = 0; p < 6; ++p) {
            int pOff = p << 2;
            float dist = planes[pOff] * cx + planes[pOff + 1] * cy
                    + planes[pOff + 2] * cz + planes[pOff + 3];
            float absSum = absSums[p];
            if (dist + outsideExtent * absSum < -0.05f) return SEC_OUTSIDE;
            if (dist - 8.0f * absSum <= 0.05f) allInside = false;
        }
        return allInside ? SEC_INSIDE : SEC_INTERSECT;
    }

    private static boolean inSection(double x, double y, double z, int sx, int sy, int sz) {
        return x >= sx && x <= sx + 16 && y >= sy && y <= sy + 16 && z >= sz && z <= sz + 16;
    }

    private static boolean isBoundedStockTile(Class<?> cls) {
        return cls == TileEntitySign.class || cls == TileEntityBanner.class
                || cls == TileEntitySkull.class || cls == TileEntityEnchantmentTable.class
                || cls == TileEntityChest.class || cls == TileEntityEnderChest.class
                || cls == TileEntityEndPortal.class;
    }

    private static void runNativeCull(int count, float[] viewProj16) {
        boxesBuf.clear();
        boxesBuf.put(boxesArr, 0, count * 6);
        boxesBuf.rewind();
        flagsBuf.clear();
        flagsBuf.put(flagsArr, 0, count);
        flagsBuf.rewind();
        outVisBuf.clear();
        if (testBackend != null) {
            testBackend.cull(boxesBuf, flagsBuf, outVisBuf, count, viewProj16);
        } else {
            Vulkan.cullBoxes(boxesBuf, flagsBuf, outVisBuf, count, viewProj16);
        }
        outVisBuf.clear();
        outVisBuf.get(outVisArr, 0, count);
    }

    private static void verifyEmptyChunk(Chunk c) {
        ClassInheritanceMultiMap<Entity>[] lists = c.func_177429_s();
        if (lists == null) return;
        for (int k = 0; k < lists.length; ++k) {
            ClassInheritanceMultiMap<Entity> m = lists[k];
            if (m != null && !m.isEmpty()) {
                throw new AssertionError("EmptyChunk unexpectedly contained entities at y=" + k);
            }
        }
    }

    /**
     * Bulk-culls all entities across the visible render sections before the
     * entities loop in RenderGlobal.func_180446_a. Returns a filtered list of
     * sections that still have at least one visible entity, and prepares
     * entityIterator() to yield only the surviving entities per section.
     */
    public static List<?> prepareEntities(List<?> sections, WorldClient world, ICamera camera,
                                          Entity viewEntity, float partialTicks) {
        if (!SpikeProf.enabled) {
            return prepareEntitiesInner(sections, world, camera, viewEntity, partialTicks);
        }
        long t0 = System.nanoTime();
        try {
            return prepareEntitiesInner(sections, world, camera, viewEntity, partialTicks);
        } finally {
            SpikeProf.recordEntityCull(System.nanoTime() - t0);
        }
    }

    private static List<?> prepareEntitiesInner(List<?> sections, WorldClient world, ICamera camera,
                                                Entity viewEntity, float partialTicks) {
        resetEntityPass();
        if (DISABLED || (!Vulkan.active() && testBackend == null) || sections == null || sections.isEmpty()
                || world == null || camera == null || camera.getClass() != Frustum.class) {
            return sections;
        }
        if (FRUSTUM_HELPER == null || FRUSTUM_X == null || FRUSTUM_Y == null || FRUSTUM_Z == null) {
            return sections;
        }
        Frustum frustum = (Frustum) camera;
        ClippingHelper helper = clippingHelperOf(frustum);
        if (helper == null || helper.field_78554_d == null || helper.field_78554_d.length < 16) {
            return sections;
        }
        double camX, camY, camZ;
        try {
            camX = (double) FRUSTUM_X.invokeExact(frustum);
            camY = (double) FRUSTUM_Y.invokeExact(frustum);
            camZ = (double) FRUSTUM_Z.invokeExact(frustum);
        } catch (Throwable e) {
            return sections;
        }
        if (!Double.isFinite(camX) || !Double.isFinite(camY) || !Double.isFinite(camZ)) {
            return sections;
        }

        Minecraft mc = testBackend != null ? null : Minecraft.func_71410_x();
        Entity localPlayer = mc != null ? mc.field_71439_g : null;
        Entity pointedEntity = mc != null ? mc.field_147125_j : null;
        boolean auditing = Vulkan.audit();
        boolean hasPlanes = SECTION_FAST && extractFrustumPlanes(helper.field_78554_d);

        int candCount = 0;
        int boxCount = 0;
        int secCount = 0;
        long passInside = 0, passOutside = 0, passSecAudit = 0;

        final ArrayList<?> secArr = sections.getClass() == ArrayList.class ? (ArrayList<?>) sections : null;
        int lastCx = Integer.MIN_VALUE, lastCz = Integer.MIN_VALUE;
        Chunk lastChunk = null;
        int cEpoch = ++chunkEpoch;
        if (cEpoch == 0) {
            Arrays.fill(chunkCacheEpoch, 0);
            cEpoch = ++chunkEpoch;
        }
        int dirtyCount = 0;
        boolean dirtyOverflow = false;
        Class<?> lastCls = null;
        int lastCf = 0;

        try {
            for (int i = 0, n = secArr != null ? secArr.size() : sections.size(); i < n; ++i) {
                Object info = secArr != null ? secArr.get(i) : sections.get(i);
                RenderChunk section = (info instanceof SectionEntry)
                        ? ((SectionEntry) info).nt$section() : renderChunkOf(info);
                if (section == null) return sections;
                BlockPos pos = section.func_178568_j();
                if (pos == null) return sections;
                int sx = pos.func_177958_n(), sy = pos.func_177956_o(), sz = pos.func_177952_p();
                int yIndex = sy >> 4;
                if (yIndex < 0) continue;

                int cx = sx >> 4, cz = sz >> 4;
                Chunk chunk;
                if (cx == lastCx && cz == lastCz) {
                    chunk = lastChunk;
                } else {
                    long key = (((long) cx) << 32) | (cz & 0xffffffffL);
                    int slot = ((cz & CHUNK_CACHE_SIDE_MASK) << 6) | (cx & CHUNK_CACHE_SIDE_MASK);
                    if (chunkCacheEpoch[slot] == cEpoch && chunkCacheKeys[slot] == key) {
                        chunk = chunkCacheVals[slot];
                    } else {
                        chunk = null;
                        boolean resolved = false;
                        if (section instanceof M5Queue.Node) {
                            Chunk c = ((M5Queue.Node) section).nt$chunk();
                            if (c != null) {
                                if (c.getClass() == EmptyChunk.class) {
                                    if (auditing) verifyEmptyChunk(c);
                                    resolved = true;
                                } else if (c.field_76635_g == cx && c.field_76647_h == cz) {
                                    chunk = c;
                                    resolved = true;
                                }
                            }
                        }
                        if (!resolved) {
                            Chunk c = world.func_175726_f(pos);
                            if (c != null && c.getClass() == EmptyChunk.class) {
                                if (auditing) verifyEmptyChunk(c);
                            } else {
                                chunk = c;
                            }
                        }
                        chunkCacheKeys[slot] = key;
                        chunkCacheEpoch[slot] = cEpoch;
                        chunkCacheVals[slot] = chunk;
                        if (chunk != null) {
                            if (dirtyCount < chunkCacheDirty.length) {
                                chunkCacheDirty[dirtyCount++] = slot;
                            } else {
                                dirtyOverflow = true;
                            }
                        }
                    }
                    lastCx = cx;
                    lastCz = cz;
                    lastChunk = chunk;
                }
                if (chunk == null) continue;
                ClassInheritanceMultiMap<Entity>[] lists = chunk.func_177429_s();
                if (yIndex >= lists.length) continue;
                ClassInheritanceMultiMap<Entity> map = lists[yIndex];
                if (map == null) continue;
                List<?> rawList = valuesOf(map);
                if (rawList != null) {
                    if (rawList.isEmpty()) continue;
                } else if (map.isEmpty()) {
                    continue;
                }

                int secClass = hasPlanes
                        ? classifySectionBox((float) (sx + 8.0D - camX), (float) (sy + 8.0D - camY),
                                (float) (sz + 8.0D - camZ), 4.0F)
                        : SEC_INTERSECT;

                int start = candCount;
                if (rawList != null) {
                    ArrayList<?> entArr = rawList.getClass() == ArrayList.class ? (ArrayList<?>) rawList : null;
                    int m = entArr != null ? entArr.size() : rawList.size();
                    ensureCandCapacity(candCount + m);
                    ensureBoxCapacity(boxCount + m);
                    if (auditing) ensureAuditBoxes(boxCount + m);
                    for (int j = 0; j < m; ++j) {
                        Object obj = entArr != null ? entArr.get(j) : rawList.get(j);
                        if (!(obj instanceof Entity)) continue;
                        Entity e = (Entity) obj;
                        Class<?> cls = e.getClass();
                        int cf;
                        if (cls == lastCls) {
                            cf = lastCf;
                        } else {
                            lastCls = cls;
                            cf = lastCf = ENTITY_FLAGS.get(cls);
                        }
                        int bi;
                        if (secClass == SEC_INSIDE
                                && inSection(e.field_70165_t, e.field_70163_u, e.field_70161_v, sx, sy, sz)) {
                            if (canRenderNameFast(e, cf, pointedEntity, auditing)) {
                                if (auditing) {
                                    if (!frustum.func_78548_b(e.field_70165_t, e.field_70163_u, e.field_70161_v,
                                            e.field_70165_t, e.field_70163_u, e.field_70161_v)) {
                                        throw new AssertionError("Section-inside entity point outside vanilla Frustum");
                                    }
                                    passSecAudit++;
                                }
                                passInside++;
                                bi = -1;
                            } else {
                                bi = stageEntity(e, cf, viewEntity, localPlayer, pointedEntity, camX, camY, camZ,
                                        boxCount, auditing, true, true);
                                if (bi == boxCount) boxCount++;
                            }
                        } else if (secClass == SEC_OUTSIDE && canFastDropOutsideEntity(e, cf, viewEntity, localPlayer,
                                sx, sy, sz, frustum, auditing)) {
                            passOutside++;
                            if (auditing) passSecAudit++;
                            continue;
                        } else {
                            bi = stageEntity(e, cf, viewEntity, localPlayer, pointedEntity, camX, camY, camZ,
                                    boxCount, auditing, false, false);
                            if (bi == boxCount) boxCount++;
                        }
                        candItems[candCount] = e;
                        candBoxIdx[candCount] = bi;
                        candCount++;
                    }
                } else {
                    for (Entity e : map) {
                        if (e == null) continue;
                        Class<?> cls = e.getClass();
                        int cf;
                        if (cls == lastCls) {
                            cf = lastCf;
                        } else {
                            lastCls = cls;
                            cf = lastCf = ENTITY_FLAGS.get(cls);
                        }
                        int bi;
                        if (secClass == SEC_INSIDE
                                && inSection(e.field_70165_t, e.field_70163_u, e.field_70161_v, sx, sy, sz)) {
                            if (canRenderNameFast(e, cf, pointedEntity, auditing)) {
                                if (auditing) {
                                    if (!frustum.func_78548_b(e.field_70165_t, e.field_70163_u, e.field_70161_v,
                                            e.field_70165_t, e.field_70163_u, e.field_70161_v)) {
                                        throw new AssertionError("Section-inside entity point outside vanilla Frustum");
                                    }
                                    passSecAudit++;
                                }
                                passInside++;
                                bi = -1;
                            } else {
                                ensureBoxCapacity(boxCount + 1);
                                if (auditing) ensureAuditBoxes(boxCount + 1);
                                bi = stageEntity(e, cf, viewEntity, localPlayer, pointedEntity, camX, camY, camZ,
                                        boxCount, auditing, true, true);
                                if (bi == boxCount) boxCount++;
                            }
                        } else if (secClass == SEC_OUTSIDE && canFastDropOutsideEntity(e, cf, viewEntity, localPlayer,
                                sx, sy, sz, frustum, auditing)) {
                            passOutside++;
                            if (auditing) passSecAudit++;
                            continue;
                        } else {
                            ensureBoxCapacity(boxCount + 1);
                            if (auditing) ensureAuditBoxes(boxCount + 1);
                            bi = stageEntity(e, cf, viewEntity, localPlayer, pointedEntity, camX, camY, camZ,
                                    boxCount, auditing, false, false);
                            if (bi == boxCount) boxCount++;
                        }
                        ensureCandCapacity(candCount + 1);
                        candItems[candCount] = e;
                        candBoxIdx[candCount] = bi;
                        candCount++;
                    }
                }
                if (candCount > start) {
                    ensureSecCapacity(secCount + 1);
                    secInfos[secCount] = info;
                    secSources[secCount] = map;
                    secStarts[secCount] = start;
                    secEnds[secCount] = candCount;
                    secCount++;
                }
            }
        } finally {
            if (dirtyOverflow) {
                Arrays.fill(chunkCacheVals, null);
            } else {
                for (int k = 0; k < dirtyCount; ++k) {
                    chunkCacheVals[chunkCacheDirty[k]] = null;
                }
            }
        }

        sectionInsideSkipped += passInside;
        sectionOutsideDropped += passOutside;
        sectionAudited += passSecAudit;
        entityFrustum += passOutside;
        frustumCulled += passOutside;
        tested += passOutside;
        entityTested += passOutside;

        if (secCount == 0) {
            filteredEntitySections.clear();
            entityPassActive = true;
            return filteredEntitySections;
        }

        if (boxCount > 0) {
            runNativeCull(boxCount, helper.field_78554_d);
        }

        filteredEntitySections.clear();
        filteredEntitySections.ensureCapacity(secCount);
        ensureEntitySurvCapacity(candCount, secCount);
        int survCount = 0;
        int survSecs = 0;
        long passTested = 0, passFrustum = 0, passWall = 0;
        final byte[] visArr = outVisArr;

        for (int s = 0; s < secCount; ++s) {
            int secSurvStart = survCount;
            int end = secEnds[s];
            for (int k = secStarts[s]; k < end; ++k) {
                int bi = candBoxIdx[k];
                if (bi >= 0) {
                    passTested++;
                    byte vis = visArr[bi];
                    if (vis == VIS_FRUSTUM_CULLED) {
                        if (auditing) {
                            int off = bi * 6;
                            if (frustum.func_78548_b(auditBoxes[off], auditBoxes[off + 1], auditBoxes[off + 2],
                                    auditBoxes[off + 3], auditBoxes[off + 4], auditBoxes[off + 5])) {
                                throw new AssertionError("Entity bulk frustum cull diverged from vanilla Frustum");
                            }
                        }
                        passFrustum++;
                        continue;
                    }
                    if (vis == VIS_WALL_OCCLUDED) {
                        passWall++;
                        continue;
                    }
                }
                entitySurvivors[survCount++] = candItems[k];
            }
            if (survCount > secSurvStart) {
                filteredEntitySections.add(secInfos[s]);
                entitySurvivingMaps[survSecs] = secSources[s];
                entitySurvivingStarts[survSecs] = secSurvStart;
                entitySurvivingEnds[survSecs] = survCount;
                survSecs++;
            }
        }

        clearStaging(candCount, secCount);

        tested += passTested;
        frustumCulled += passFrustum;
        wallCulled += passWall;
        entityTested += passTested;
        entityFrustum += passFrustum;
        entityWall += passWall;

        entitySurvivingCount = survCount;
        entitySurvivingSecCount = survSecs;
        entitySecCursor = 0;
        entityPassActive = true;
        return filteredEntitySections;
    }

    private static boolean canFastDropOutsideEntity(Entity e, int cf, Entity viewEntity, Entity localPlayer,
                                                    int sx, int sy, int sz, Frustum frustum, boolean auditing) {
        if (isProtectedEntityFast(e, cf, viewEntity, localPlayer)) return false;
        if (!inSection(e.field_70165_t, e.field_70163_u, e.field_70161_v, sx, sy, sz)) return false;
        if (!(Math.abs(e.field_70165_t - e.field_70142_S) <= 1.0D
                && Math.abs(e.field_70163_u - e.field_70137_T) <= 1.0D
                && Math.abs(e.field_70161_v - e.field_70136_U) <= 1.0D)) {
            return false;
        }
        AxisAlignedBB box = e.func_174813_aQ();
        if (box == null) return false;
        double minX = box.field_72340_a, minY = box.field_72338_b, minZ = box.field_72339_c;
        double maxX = box.field_72336_d, maxY = box.field_72337_e, maxZ = box.field_72334_f;
        if (minX <= maxX && minY <= maxY && minZ <= maxZ) {
            double edgeSum = (maxX - minX) + (maxY - minY) + (maxZ - minZ);
            if (edgeSum == 0.0D) {
                minX = e.field_70165_t - 2.0D; minY = e.field_70163_u - 2.0D; minZ = e.field_70161_v - 2.0D;
                maxX = e.field_70165_t + 2.0D; maxY = e.field_70163_u + 2.0D; maxZ = e.field_70161_v + 2.0D;
            } else if (!Double.isFinite(edgeSum) || !Double.isFinite(minX) || !Double.isFinite(minY)
                    || !Double.isFinite(minZ) || !Double.isFinite(maxX) || !Double.isFinite(maxY)
                    || !Double.isFinite(maxZ)
                    || minX < sx - 2.0D || maxX > sx + 18.0D
                    || minY < sy - 2.0D || maxY > sy + 18.0D
                    || minZ < sz - 2.0D || maxZ > sz + 18.0D) {
                return false;
            }
        } else if (box.func_181656_b() || box.func_72320_b() == 0.0D) {
            minX = e.field_70165_t - 2.0D; minY = e.field_70163_u - 2.0D; minZ = e.field_70161_v - 2.0D;
            maxX = e.field_70165_t + 2.0D; maxY = e.field_70163_u + 2.0D; maxZ = e.field_70161_v + 2.0D;
        } else {
            return false;
        }
        if (auditing && frustum.func_78548_b(minX, minY, minZ, maxX, maxY, maxZ)) {
            throw new AssertionError("Section-outside entity fast-drop diverged from vanilla Frustum");
        }
        return true;
    }

    private static int stageEntity(Entity e, int cf, Entity viewEntity, Entity localPlayer, Entity pointedEntity,
                                   double camX, double camY, double camZ, int boxIndex, boolean auditing,
                                   boolean ignoreFrustum, boolean knownNoName) {
        if (isProtectedEntityFast(e, cf, viewEntity, localPlayer)) return -1;
        AxisAlignedBB box = e.func_174813_aQ();
        if (box == null) return -1;

        double origMinX = box.field_72340_a, origMinY = box.field_72338_b, origMinZ = box.field_72339_c;
        double origMaxX = box.field_72336_d, origMaxY = box.field_72337_e, origMaxZ = box.field_72334_f;
        if (origMinX <= origMaxX && origMinY <= origMaxY && origMinZ <= origMaxZ) {
            double edgeSum = (origMaxX - origMinX) + (origMaxY - origMinY) + (origMaxZ - origMinZ);
            if (edgeSum == 0.0D) {
                double px = e.field_70165_t, py = e.field_70163_u, pz = e.field_70161_v;
                origMinX = px - 2.0D; origMinY = py - 2.0D; origMinZ = pz - 2.0D;
                origMaxX = px + 2.0D; origMaxY = py + 2.0D; origMaxZ = pz + 2.0D;
                if (!isFiniteBox(origMinX, origMinY, origMinZ, origMaxX, origMaxY, origMaxZ)) return -1;
            } else if (!Double.isFinite(edgeSum) || !Double.isFinite(origMinX) || !Double.isFinite(origMinY)
                    || !Double.isFinite(origMinZ) || !Double.isFinite(origMaxX)
                    || !Double.isFinite(origMaxY) || !Double.isFinite(origMaxZ)) {
                return -1;
            }
        } else if (box.func_181656_b() || box.func_72320_b() == 0.0D) {
            double px = e.field_70165_t, py = e.field_70163_u, pz = e.field_70161_v;
            origMinX = px - 2.0D; origMinY = py - 2.0D; origMinZ = pz - 2.0D;
            origMaxX = px + 2.0D; origMaxY = py + 2.0D; origMaxZ = pz + 2.0D;
            if (!isFiniteBox(origMinX, origMinY, origMinZ, origMaxX, origMaxY, origMaxZ)) return -1;
        } else {
            return -1;
        }

        double dx = Math.abs(e.field_70165_t - e.field_70142_S);
        double dy = Math.abs(e.field_70163_u - e.field_70137_T);
        double dz = Math.abs(e.field_70161_v - e.field_70136_U);
        if (!(dx <= 16.0D && dy <= 16.0D && dz <= 16.0D)) {
            return -1;
        }

        double padX = 0.25D + dx;
        double padZ = 0.25D + dz;
        double padBot = 0.1D + dy;
        double padTop = 0.5D + dy; // Conservative +0.5 vertical margin for held items, hats, flames.

        double minX = origMinX - padX, maxX = origMaxX + padX;
        double minY = origMinY - padBot, maxY = origMaxY + padTop;
        double minZ = origMinZ - padZ, maxZ = origMaxZ + padZ;

        int off = boxIndex * 6;
        float[] boxes = boxesArr;
        boxes[off] = (float) ((minX + maxX) * 0.5D - camX);
        boxes[off + 1] = (float) ((minY + maxY) * 0.5D - camY);
        boxes[off + 2] = (float) ((minZ + maxZ) * 0.5D - camZ);
        boxes[off + 3] = (float) ((maxX - minX) * 0.5D);
        boxes[off + 4] = (float) ((maxY - minY) * 0.5D);
        boxes[off + 5] = (float) ((maxZ - minZ) * 0.5D);

        byte flag = (knownNoName || !canRenderNameFast(e, cf, pointedEntity, auditing)) ? FLAG_ALLOW_WALL : (byte) 0;
        if (ignoreFrustum) flag |= FLAG_IGNORE_FRUSTUM;
        flagsArr[boxIndex] = flag;

        if (auditing) {
            auditBoxes[off] = origMinX;
            auditBoxes[off + 1] = origMinY;
            auditBoxes[off + 2] = origMinZ;
            auditBoxes[off + 3] = origMaxX;
            auditBoxes[off + 4] = origMaxY;
            auditBoxes[off + 5] = origMaxZ;
        }
        return boxIndex;
    }

    /**
     * Replacement for ClassInheritanceMultiMap.iterator() inside the entities
     * loop of RenderGlobal.func_180446_a.
     */
    public static Iterator<?> entityIterator(ClassInheritanceMultiMap<?> map) {
        if (entityPassActive && entitySecCursor < entitySurvivingSecCount
                && entitySurvivingMaps[entitySecCursor] == map) {
            int start = entitySurvivingStarts[entitySecCursor];
            int end = entitySurvivingEnds[entitySecCursor];
            entitySecCursor++;
            entityIter.reset(entitySurvivors, start, end);
            return entityIter;
        }
        return map.iterator();
    }

    /**
     * Bulk-culls all chunk-local block entities across visible render sections
     * before the block-entities loop in RenderGlobal.func_180446_a.
     */
    public static List<?> prepareTiles(List<?> sections, ICamera camera, Entity viewEntity, float partialTicks) {
        if (!SpikeProf.enabled) {
            return prepareTilesInner(sections, camera, viewEntity, partialTicks);
        }
        long t0 = System.nanoTime();
        try {
            return prepareTilesInner(sections, camera, viewEntity, partialTicks);
        } finally {
            SpikeProf.recordEntityCull(System.nanoTime() - t0);
        }
    }

    private static List<?> prepareTilesInner(List<?> sections, ICamera camera, Entity viewEntity, float partialTicks) {
        resetTilePass();
        if (DISABLED || (!Vulkan.active() && testBackend == null) || sections == null || sections.isEmpty()
                || camera == null || camera.getClass() != Frustum.class) {
            return sections;
        }
        if (FRUSTUM_HELPER == null || FRUSTUM_X == null || FRUSTUM_Y == null || FRUSTUM_Z == null) {
            return sections;
        }
        Frustum frustum = (Frustum) camera;
        ClippingHelper helper = clippingHelperOf(frustum);
        if (helper == null || helper.field_78554_d == null || helper.field_78554_d.length < 16) {
            return sections;
        }
        double camX, camY, camZ;
        try {
            camX = (double) FRUSTUM_X.invokeExact(frustum);
            camY = (double) FRUSTUM_Y.invokeExact(frustum);
            camZ = (double) FRUSTUM_Z.invokeExact(frustum);
        } catch (Throwable e) {
            return sections;
        }
        if (!Double.isFinite(camX) || !Double.isFinite(camY) || !Double.isFinite(camZ)) {
            return sections;
        }

        boolean auditing = Vulkan.audit();
        boolean hasPlanes = SECTION_FAST && extractFrustumPlanes(helper.field_78554_d);
        int candCount = 0;
        int boxCount = 0;
        int secCount = 0;
        long passTileOutside = 0, passTileAudit = 0;

        final ArrayList<?> secArr = sections.getClass() == ArrayList.class ? (ArrayList<?>) sections : null;
        for (int i = 0, n = secArr != null ? secArr.size() : sections.size(); i < n; ++i) {
            Object info = secArr != null ? secArr.get(i) : sections.get(i);
            RenderChunk section = (info instanceof SectionEntry)
                    ? ((SectionEntry) info).nt$section() : renderChunkOf(info);
            if (section == null) return sections;
            CompiledChunk compiled = section.func_178571_g();
            if (compiled == null) continue;
            List<TileEntity> tiles = compiled.func_178485_b();
            if (tiles == null || tiles.isEmpty()) continue;

            BlockPos secPos = section.func_178568_j();
            int sx = 0, sy = 0, sz = 0;
            int secClass = SEC_INTERSECT;
            if (hasPlanes && secPos != null) {
                sx = secPos.func_177958_n();
                sy = secPos.func_177956_o();
                sz = secPos.func_177952_p();
                secClass = classifySectionBox((float) (sx + 8.0D - camX), (float) (sy + 8.0D - camY),
                        (float) (sz + 8.0D - camZ), 2.5F);
            }

            int start = candCount;
            int m = tiles.size();
            ensureCandCapacity(candCount + m);
            ensureBoxCapacity(boxCount + m);
            if (auditing) ensureAuditBoxes(boxCount + m);
            for (int j = 0; j < m; ++j) {
                TileEntity te = tiles.get(j);
                if (te == null) continue;
                Class<?> cls = te.getClass();
                BlockPos pos = null;
                boolean bounded = false;
                if (secClass != SEC_INTERSECT) {
                    bounded = isBoundedStockTile(cls);
                    if (bounded) {
                        pos = te.func_174877_v();
                        if (secClass == SEC_OUTSIDE && pos != null
                                && inSection(pos.func_177958_n(), pos.func_177956_o(), pos.func_177952_p(), sx, sy, sz)) {
                            if (auditing) {
                                double tx = pos.func_177958_n(), ty = pos.func_177956_o(), tz = pos.func_177952_p();
                                if (frustum.func_78548_b(tx - 1.0D, ty - 1.0D, tz - 1.0D,
                                        tx + 2.0D, ty + 2.25D, tz + 2.0D)) {
                                    throw new AssertionError("Section-outside tile fast-drop diverged from vanilla Frustum");
                                }
                                passTileAudit++;
                            }
                            passTileOutside++;
                            continue;
                        }
                    }
                }
                boolean ignoreFrustum = secClass == SEC_INSIDE && bounded && pos != null
                        && inSection(pos.func_177958_n(), pos.func_177956_o(), pos.func_177952_p(), sx, sy, sz);
                int bi = stageTile(te, cls, pos, camX, camY, camZ, boxCount, auditing, ignoreFrustum);
                if (bi == boxCount) boxCount++;
                candItems[candCount] = te;
                candBoxIdx[candCount] = bi;
                candCount++;
            }
            if (candCount > start) {
                ensureSecCapacity(secCount + 1);
                secInfos[secCount] = info;
                secSources[secCount] = tiles;
                secStarts[secCount] = start;
                secEnds[secCount] = candCount;
                secCount++;
            }
        }

        sectionOutsideDropped += passTileOutside;
        sectionAudited += passTileAudit;
        tileFrustum += passTileOutside;
        frustumCulled += passTileOutside;
        tested += passTileOutside;
        tileTested += passTileOutside;

        if (secCount == 0) {
            filteredTileSections.clear();
            tilePassActive = true;
            return filteredTileSections;
        }

        if (boxCount > 0) {
            runNativeCull(boxCount, helper.field_78554_d);
        }

        filteredTileSections.clear();
        filteredTileSections.ensureCapacity(secCount);
        ensureTileSurvCapacity(candCount, secCount);
        int survCount = 0;
        int survSecs = 0;
        long passTested = 0, passFrustum = 0, passWall = 0;
        final byte[] visArr = outVisArr;

        for (int s = 0; s < secCount; ++s) {
            int secSurvStart = survCount;
            int end = secEnds[s];
            for (int k = secStarts[s]; k < end; ++k) {
                int bi = candBoxIdx[k];
                if (bi >= 0) {
                    passTested++;
                    byte vis = visArr[bi];
                    if (vis == VIS_FRUSTUM_CULLED) {
                        if (auditing) {
                            int off = bi * 6;
                            if (frustum.func_78548_b(auditBoxes[off], auditBoxes[off + 1], auditBoxes[off + 2],
                                    auditBoxes[off + 3], auditBoxes[off + 4], auditBoxes[off + 5])) {
                                throw new AssertionError("Tile bulk frustum cull diverged from vanilla Frustum");
                            }
                        }
                        passFrustum++;
                        continue;
                    }
                    if (vis == VIS_WALL_OCCLUDED) {
                        passWall++;
                        continue;
                    }
                }
                tileSurvivors[survCount++] = candItems[k];
            }
            if (survCount > secSurvStart) {
                filteredTileSections.add(secInfos[s]);
                tileSurvivingLists[survSecs] = secSources[s];
                tileSurvivingStarts[survSecs] = secSurvStart;
                tileSurvivingEnds[survSecs] = survCount;
                survSecs++;
            }
        }

        clearStaging(candCount, secCount);

        tested += passTested;
        frustumCulled += passFrustum;
        wallCulled += passWall;
        tileTested += passTested;
        tileFrustum += passFrustum;
        tileWall += passWall;

        tileSurvivingCount = survCount;
        tileSurvivingSecCount = survSecs;
        tileSecCursor = 0;
        tilePassActive = true;
        return filteredTileSections;
    }

    private static int stageTile(TileEntity te, Class<?> cls, BlockPos cachedPos,
                                 double camX, double camY, double camZ,
                                 int boxIndex, boolean auditing, boolean ignoreFrustum) {
        if (cls == TileEntityBeacon.class || cls == TileEntityPiston.class) {
            return -1;
        }
        double minX, minY, minZ, maxX, maxY, maxZ;
        if (cls == TileEntitySign.class) {
            BlockPos p = cachedPos != null ? cachedPos : te.func_174877_v();
            if (p == null) return -1;
            double x = p.func_177958_n(), y = p.func_177956_o(), z = p.func_177952_p();
            // Generous margin covers rotated standing signs and overflowing sign text.
            minX = x - 0.5D; minY = y - 0.25D; minZ = z - 0.5D;
            maxX = x + 1.5D; maxY = y + 1.5D;  maxZ = z + 1.5D;
        } else if (cls == TileEntityBanner.class) {
            BlockPos p = cachedPos != null ? cachedPos : te.func_174877_v();
            if (p == null) return -1;
            double x = p.func_177958_n(), y = p.func_177956_o(), z = p.func_177952_p();
            // Covers both 2-block standing banners and hanging wall banners with cloth sway.
            minX = x - 0.25D; minY = y - 1.0D;  minZ = z - 0.25D;
            maxX = x + 1.25D; maxY = y + 2.25D; maxZ = z + 1.25D;
        } else if (cls == TileEntitySkull.class) {
            BlockPos p = cachedPos != null ? cachedPos : te.func_174877_v();
            if (p == null) return -1;
            double x = p.func_177958_n(), y = p.func_177956_o(), z = p.func_177952_p();
            minX = x - 0.1D; minY = y - 0.1D; minZ = z - 0.1D;
            maxX = x + 1.1D; maxY = y + 1.1D; maxZ = z + 1.1D;
        } else if (cls == TileEntityEnchantmentTable.class) {
            BlockPos p = cachedPos != null ? cachedPos : te.func_174877_v();
            if (p == null) return -1;
            double x = p.func_177958_n(), y = p.func_177956_o(), z = p.func_177952_p();
            // Covers floating rotating book above the table.
            minX = x - 0.1D; minY = y - 0.1D;  minZ = z - 0.1D;
            maxX = x + 1.1D; maxY = y + 1.75D; maxZ = z + 1.1D;
        } else if (cls == TileEntityChest.class) {
            BlockPos p = cachedPos != null ? cachedPos : te.func_174877_v();
            if (p == null) return -1;
            double x = p.func_177958_n(), y = p.func_177956_o(), z = p.func_177952_p();
            // Covers double chests and open lids (matches Forge's [x-1..x+2, y..y+2, z-1..z+2]).
            minX = x - 1.0D; minY = y - 0.1D; minZ = z - 1.0D;
            maxX = x + 2.0D; maxY = y + 2.0D; maxZ = z + 2.0D;
        } else if (cls == TileEntityEnderChest.class) {
            BlockPos p = cachedPos != null ? cachedPos : te.func_174877_v();
            if (p == null) return -1;
            double x = p.func_177958_n(), y = p.func_177956_o(), z = p.func_177952_p();
            minX = x - 0.1D; minY = y - 0.1D; minZ = z - 0.1D;
            maxX = x + 1.1D; maxY = y + 1.5D; maxZ = z + 1.1D;
        } else if (cls == TileEntityEndPortal.class) {
            BlockPos p = cachedPos != null ? cachedPos : te.func_174877_v();
            if (p == null) return -1;
            double x = p.func_177958_n(), y = p.func_177956_o(), z = p.func_177952_p();
            minX = x;        minY = y;        minZ = z;
            maxX = x + 1.0D; maxY = y + 1.0D; maxZ = z + 1.0D;
        } else {
            AxisAlignedBB bb = tileRenderBoxOf(te);
            if (bb == null || bb == INFINITE_AABB) return -1;
            if (!isFiniteBox(bb.field_72340_a, bb.field_72338_b, bb.field_72339_c,
                    bb.field_72336_d, bb.field_72337_e, bb.field_72334_f)) {
                return -1;
            }
            minX = bb.field_72340_a - 0.25D; minY = bb.field_72338_b - 0.1D; minZ = bb.field_72339_c - 0.25D;
            maxX = bb.field_72336_d + 0.25D; maxY = bb.field_72337_e + 0.5D; maxZ = bb.field_72334_f + 0.25D;
        }

        int off = boxIndex * 6;
        float[] boxes = boxesArr;
        boxes[off] = (float) ((minX + maxX) * 0.5D - camX);
        boxes[off + 1] = (float) ((minY + maxY) * 0.5D - camY);
        boxes[off + 2] = (float) ((minZ + maxZ) * 0.5D - camZ);
        boxes[off + 3] = (float) ((maxX - minX) * 0.5D);
        boxes[off + 4] = (float) ((maxY - minY) * 0.5D);
        boxes[off + 5] = (float) ((maxZ - minZ) * 0.5D);
        flagsArr[boxIndex] = ignoreFrustum ? (byte) (FLAG_ALLOW_WALL | FLAG_IGNORE_FRUSTUM) : FLAG_ALLOW_WALL;

        if (auditing) {
            auditBoxes[off] = minX;
            auditBoxes[off + 1] = minY;
            auditBoxes[off + 2] = minZ;
            auditBoxes[off + 3] = maxX;
            auditBoxes[off + 4] = maxY;
            auditBoxes[off + 5] = maxZ;
        }
        return boxIndex;
    }

    /**
     * Replacement for CompiledChunk.getTileEntities().iterator() inside the
     * block-entities loop of RenderGlobal.func_180446_a.
     */
    public static Iterator<?> tileIterator(List<?> list) {
        if (tilePassActive && tileSecCursor < tileSurvivingSecCount
                && tileSurvivingLists[tileSecCursor] == list) {
            int start = tileSurvivingStarts[tileSecCursor];
            int end = tileSurvivingEnds[tileSecCursor];
            tileSecCursor++;
            tileIter.reset(tileSurvivors, start, end);
            return tileIter;
        }
        return list.iterator();
    }

    /** Clears per-pass references at every exit of RenderGlobal.func_180446_a. */
    public static void finish() {
        resetEntityPass();
        resetTilePass();
    }

    private static void clearStaging(int candCount, int secCount) {
        if (candCount > 0) Arrays.fill(candItems, 0, candCount, null);
        if (secCount > 0) {
            Arrays.fill(secInfos, 0, secCount, null);
            Arrays.fill(secSources, 0, secCount, null);
        }
    }

    private static void resetEntityPass() {
        entityPassActive = false;
        entitySecCursor = 0;
        if (entitySurvivingCount > 0) {
            Arrays.fill(entitySurvivors, 0, entitySurvivingCount, null);
            entitySurvivingCount = 0;
        }
        if (entitySurvivingSecCount > 0) {
            Arrays.fill(entitySurvivingMaps, 0, entitySurvivingSecCount, null);
            entitySurvivingSecCount = 0;
        }
        filteredEntitySections.clear();
        entityIter.clear();
    }

    private static void resetTilePass() {
        tilePassActive = false;
        tileSecCursor = 0;
        if (tileSurvivingCount > 0) {
            Arrays.fill(tileSurvivors, 0, tileSurvivingCount, null);
            tileSurvivingCount = 0;
        }
        if (tileSurvivingSecCount > 0) {
            Arrays.fill(tileSurvivingLists, 0, tileSurvivingSecCount, null);
            tileSurvivingSecCount = 0;
        }
        filteredTileSections.clear();
        tileIter.clear();
    }

    static void clear() {
        finish();
    }

    static void report() {
        if (tested + sectionInsideSkipped != 0) {
            System.out.println("[Native Terrain] entity cull tested=" + tested
                    + " frustum=" + frustumCulled + " wall=" + wallCulled
                    + " (entities=" + entityTested + "/" + entityFrustum + "/" + entityWall
                    + " tiles=" + tileTested + "/" + tileFrustum + "/" + tileWall
                    + " secInside=" + sectionInsideSkipped + " secOutside=" + sectionOutsideDropped
                    + (sectionAudited != 0 ? " secAudited=" + sectionAudited : "") + ")");
        }
        tested = frustumCulled = wallCulled = 0;
        entityTested = entityFrustum = entityWall = 0;
        tileTested = tileFrustum = tileWall = 0;
        sectionInsideSkipped = sectionOutsideDropped = sectionAudited = 0;
    }

    static long testedCount() { return tested; }
    static long frustumCulledCount() { return frustumCulled; }
    static long wallCulledCount() { return wallCulled; }
    static long sectionInsideSkippedCount() { return sectionInsideSkipped; }
    static long sectionOutsideDroppedCount() { return sectionOutsideDropped; }

    private static final class SliceIterator implements Iterator<Object> {
        private Object[] data;
        private int cursor, end;

        void reset(Object[] array, int start, int stop) {
            this.data = array;
            this.cursor = start;
            this.end = stop;
        }

        void clear() {
            this.data = null;
            this.cursor = 0;
            this.end = 0;
        }

        @Override public boolean hasNext() {
            return cursor < end;
        }

        @Override public Object next() {
            if (cursor >= end) throw new NoSuchElementException();
            return data[cursor++];
        }
    }
}
