package terrain.vulkan;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import terrain.client.SpikeProf;

/**
 * Direct ByteBuffer binary command ring that batches hot draw and state-delta
 * commands in Java and submits them to the native Vulkan renderer in bulk,
 * collapsing thousands of per-draw JNI crossings per frame into a handful of
 * {@code submitRing} calls.
 */
final class CommandRing {
    static final int CAPACITY = 512 * 1024;
    static final int MAX_INLINE_QUADS = 49152;

    static final int FLUSH_OTHER  = SpikeProf.FLUSH_OTHER;
    static final int FLUSH_RING   = SpikeProf.FLUSH_RING;
    static final int FLUSH_MESH   = SpikeProf.FLUSH_MESH;
    static final int FLUSH_DRAW   = SpikeProf.FLUSH_DRAW;
    static final int FLUSH_TEX    = SpikeProf.FLUSH_TEX;
    static final int FLUSH_LIST   = SpikeProf.FLUSH_LIST;
    static final int FLUSH_FRAME  = SpikeProf.FLUSH_FRAME;
    static final int FLUSH_SHADOW = SpikeProf.FLUSH_SHADOW;
    static final int FLUSH_COUNT  = SpikeProf.FLUSH_COUNT;

    static final int OP_STATE_DELTA = 1;
    static final int OP_MV_PARENT   = 2;
    static final int OP_POSE        = 3;
    static final int OP_PLAY        = 4;
    static final int OP_PLATE       = 5;
    static final int OP_FILTERS     = 6;
    static final int OP_QUADS       = 7;

    static final int SD_ENABLE      = Shadow.R_ENABLE;
    static final int SD_COLOR       = Shadow.R_COLOR;
    static final int SD_LIGHT_COORD = Shadow.R_LIGHT_COORD;
    static final int SD_NORMAL      = Shadow.R_NORMAL;
    static final int SD_TEX0        = Shadow.R_TEX0;
    static final int SD_TEX1        = Shadow.R_TEX1;
    static final int SD_ALPHA       = Shadow.R_ALPHA;
    static final int SD_DEPTH       = Shadow.R_DEPTH;
    static final int SD_CULL        = Shadow.R_CULL;
    static final int SD_BLEND       = Shadow.R_BLEND;
    static final int SD_COLOR_MASK  = Shadow.R_COLOR_MASK;
    static final int SD_TEX_ENV     = Shadow.R_TEX_ENV;
    static final int SD_LIGHTS      = Shadow.R_LIGHTS;
    static final int SD_FOG         = Shadow.R_FOG;
    static final int SD_VIEWPORT    = Shadow.R_VIEWPORT;
    static final int SD_TEXGEN      = Shadow.R_TEXGEN;
    static final int SD_PROJECTION  = 1 << 16;
    static final int SD_TEX_MAT0    = 1 << 17;
    static final int SD_TEX_MAT1    = 1 << 18;
    static final int SD_ALL         = (1 << 19) - 1;

    // 4 (header) + 4+16+8+12+4+4+8+8+8+20+4+24+48+36+44+68+64+64+64 = 512 bytes.
    static final int MAX_STATE_DELTA_BYTES = 512;
    private static final int MV_PARENT_BYTES = 68;
    private static final int POSE_BYTES = 32;
    private static final int PLAY_BYTES = 8;
    private static final int PLATE_BYTES = 20;
    private static final int FILTERS_BYTES = 16;

    static final boolean DISABLED = Boolean.getBoolean("nativeterrain.noCommandRing");
    static final boolean ASYNC_POSE = !Boolean.getBoolean("nativeterrain.noAsyncPose");

    interface Sink {
        void submit(ByteBuffer buffer, int bytes);
    }

    private static final Sink NATIVE_SINK = new Sink() {
        @Override public void submit(ByteBuffer buffer, int bytes) {
            Vulkan.submitRing(bytes);
        }
    };

    private static final ByteBuffer buf = ByteBuffer.allocateDirect(CAPACITY).order(ByteOrder.nativeOrder());
    private static Sink sink = NATIVE_SINK;
    private static int capacity = CAPACITY;
    private static int pos;
    private static boolean ready;
    private static boolean synced;
    private static boolean texGenSynced;
    private static int lastMvStamp, lastProjStamp, lastTex0Stamp, lastTex1Stamp;

    // Zero-allocation linear-probing open-addressed cache of nameplates whose
    // combined MeshSlice has already been verified and uploaded in native Vulkan.
    // 0 = empty, -1 = tombstone.
    private static final int PLATE_SLOTS = 4096;
    private static final int PLATE_MASK = PLATE_SLOTS - 1;
    private static final int PLATE_PROBES = 16;
    private static final int PLATE_TEX_CAP = 8;
    private static final int[] plateDim = new int[PLATE_SLOTS];
    private static final int[] plateBright = new int[PLATE_SLOTS];
    private static final int[] plateTex = new int[PLATE_SLOTS];
    private static final int[] plateHalfY = new int[PLATE_SLOTS];
    private static final int[] plateTexIds = new int[PLATE_TEX_CAP];
    private static final int[] plateTexRefs = new int[PLATE_TEX_CAP];
    private static int plateCount;
    private static int plateTexCount;
    private static boolean plateTexOverflow;
    private static long plateTexScans;

    private CommandRing() {}

    static ByteBuffer buffer() { return buf; }

    static boolean isReady() { return ready; }

    static int position() { return pos; }

    static void start() {
        if (DISABLED) return;
        sink = NATIVE_SINK;
        capacity = CAPACITY;
        pos = 0;
        synced = false;
        texGenSynced = false;
        lastMvStamp = lastProjStamp = lastTex0Stamp = lastTex1Stamp = 0;
        clearPlates();
        Shadow.markRingAll();
        Vulkan.initRing(buf, ASYNC_POSE);
        ready = true;
    }

    static void stop() {
        if (ready) flush(FLUSH_FRAME);
        ready = false;
        synced = false;
        texGenSynced = false;
        pos = 0;
        lastMvStamp = lastProjStamp = lastTex0Stamp = lastTex1Stamp = 0;
        clearPlates();
    }

    /** For headless unit tests: route encoded batches to a custom sink and optional small capacity. */
    static void startTest(Sink testSink, int testCapacity) {
        if (testCapacity < MAX_STATE_DELTA_BYTES + MV_PARENT_BYTES + 256 || testCapacity > CAPACITY)
            throw new IllegalArgumentException("Invalid test ring capacity: " + testCapacity);
        sink = testSink;
        capacity = testCapacity;
        pos = 0;
        synced = false;
        texGenSynced = false;
        lastMvStamp = lastProjStamp = lastTex0Stamp = lastTex1Stamp = 0;
        clearPlates();
        Shadow.markRingAll();
        ready = true;
    }

    static void stopTest() {
        ready = false;
        synced = false;
        texGenSynced = false;
        pos = 0;
        capacity = CAPACITY;
        sink = NATIVE_SINK;
        clearPlates();
    }

    static void flush() {
        flush(FLUSH_OTHER);
    }

    static void flush(int reason) {
        int written = pos;
        if (written == 0) return;
        pos = 0;
        if (!SpikeProf.enabled) {
            sink.submit(buf, written);
            return;
        }
        long t0 = System.nanoTime();
        try {
            sink.submit(buf, written);
        } finally {
            SpikeProf.recordFlush(System.nanoTime() - t0, reason);
        }
    }

    private static void ensureSpace(int needed) {
        if (pos + needed > capacity) flush(FLUSH_RING);
    }

    private static void emitStateAndMv(boolean needMv) {
        Shadow.ensureCurrent();
        int mask;
        if (!synced) {
            boolean wantTexGen = Shadow.hasTexGen();
            mask = wantTexGen ? SD_ALL : (SD_ALL & ~SD_TEXGEN);
            Shadow.takeRingDirty();
            texGenSynced = wantTexGen;
            lastProjStamp = Matrices.projectionStamp();
            lastTex0Stamp = Matrices.textureStamp(0);
            lastTex1Stamp = Matrices.textureStamp(1);
            synced = true;
        } else {
            mask = Shadow.takeRingDirty();
            if ((mask & SD_TEXGEN) != 0) {
                texGenSynced = false;
                mask &= ~SD_TEXGEN;
            }
            if (!texGenSynced && Shadow.hasTexGen()) {
                mask |= SD_TEXGEN;
                texGenSynced = true;
            }
            int ps = Matrices.projectionStamp();
            if (ps != lastProjStamp) {
                mask |= SD_PROJECTION;
                lastProjStamp = ps;
            }
            int t0 = Matrices.textureStamp(0);
            if (t0 != lastTex0Stamp) {
                mask |= SD_TEX_MAT0;
                lastTex0Stamp = t0;
            }
            int t1 = Matrices.textureStamp(1);
            if (t1 != lastTex1Stamp) {
                mask |= SD_TEX_MAT1;
                lastTex1Stamp = t1;
            }
        }

        int p = pos;
        if (mask != 0) {
            p = writeStateDelta(p, mask);
        }

        if (needMv) {
            int mvs = Matrices.modelViewStamp();
            if (mvs != lastMvStamp) {
                lastMvStamp = mvs;
                buf.putInt(p, OP_MV_PARENT);
                p += 4;
                Matrices.writeModelView(buf, p);
                p += 64;
            }
        }
        pos = p;
    }

    private static int writeStateDelta(int p, int mask) {
        ByteBuffer dst = buf;
        ByteBuffer src = Shadow.buffer();
        dst.putInt(p, OP_STATE_DELTA | (mask << 8));
        p += 4;
        if ((mask & SD_ENABLE) != 0) {
            dst.putInt(p, Shadow.enableBits());
            p += 4;
        }
        if ((mask & SD_COLOR) != 0) {
            dst.putInt(p, src.getInt(Shadow.COLOR));
            dst.putInt(p + 4, src.getInt(Shadow.COLOR + 4));
            dst.putInt(p + 8, src.getInt(Shadow.COLOR + 8));
            dst.putInt(p + 12, src.getInt(Shadow.COLOR + 12));
            p += 16;
        }
        if ((mask & SD_LIGHT_COORD) != 0) {
            dst.putInt(p, src.getInt(Shadow.LIGHT_TEX_COORD));
            dst.putInt(p + 4, src.getInt(Shadow.LIGHT_TEX_COORD + 4));
            p += 8;
        }
        if ((mask & SD_NORMAL) != 0) {
            dst.putInt(p, src.getInt(Shadow.NORMAL));
            dst.putInt(p + 4, src.getInt(Shadow.NORMAL + 4));
            dst.putInt(p + 8, src.getInt(Shadow.NORMAL + 8));
            p += 12;
        }
        if ((mask & SD_TEX0) != 0) {
            dst.putInt(p, Shadow.boundTex(0));
            p += 4;
        }
        if ((mask & SD_TEX1) != 0) {
            dst.putInt(p, Shadow.boundTex(1));
            p += 4;
        }
        if ((mask & SD_ALPHA) != 0) {
            dst.putInt(p, src.getInt(Shadow.ALPHA_FUNC));
            dst.putInt(p + 4, src.getInt(Shadow.ALPHA_REF));
            p += 8;
        }
        if ((mask & SD_DEPTH) != 0) {
            dst.putInt(p, src.getInt(Shadow.DEPTH_FUNC));
            dst.putInt(p + 4, src.getInt(Shadow.DEPTH_MASK));
            p += 8;
        }
        if ((mask & SD_CULL) != 0) {
            dst.putInt(p, src.getInt(Shadow.CULL_MODE));
            dst.putInt(p + 4, src.getInt(Shadow.FRONT_FACE));
            p += 8;
        }
        if ((mask & SD_BLEND) != 0) {
            dst.putInt(p, src.getInt(Shadow.BLEND_SRC));
            dst.putInt(p + 4, src.getInt(Shadow.BLEND_DST));
            dst.putInt(p + 8, src.getInt(Shadow.BLEND_SRC_A));
            dst.putInt(p + 12, src.getInt(Shadow.BLEND_DST_A));
            dst.putInt(p + 16, src.getInt(Shadow.LOGIC_OP));
            p += 20;
        }
        if ((mask & SD_COLOR_MASK) != 0) {
            dst.putInt(p, src.getInt(Shadow.COLOR_MASK));
            p += 4;
        }
        if ((mask & SD_TEX_ENV) != 0) {
            dst.putInt(p, src.getInt(Shadow.TEX_ENV_MODE));
            dst.putInt(p + 4, src.getInt(Shadow.TEX_ENV_COMBINE_RGB));
            dst.putInt(p + 8, src.getInt(Shadow.TEX_ENV_COLOR));
            dst.putInt(p + 12, src.getInt(Shadow.TEX_ENV_COLOR + 4));
            dst.putInt(p + 16, src.getInt(Shadow.TEX_ENV_COLOR + 8));
            dst.putInt(p + 20, src.getInt(Shadow.TEX_ENV_COLOR + 12));
            p += 24;
        }
        if ((mask & SD_LIGHTS) != 0) {
            for (int i = 0; i < 12; ++i) dst.putInt(p + i * 4, src.getInt(Shadow.AMBIENT + i * 4));
            p += 48;
        }
        if ((mask & SD_FOG) != 0) {
            for (int i = 0; i < 9; ++i) dst.putInt(p + i * 4, src.getInt(Shadow.FOG_MODE + i * 4));
            p += 36;
        }
        if ((mask & SD_VIEWPORT) != 0) {
            for (int i = 0; i < 8; ++i) dst.putInt(p + i * 4, src.getInt(Shadow.VIEWPORT + i * 4));
            dst.putInt(p + 32, src.getInt(Shadow.LINE_WIDTH));
            dst.putInt(p + 36, src.getInt(Shadow.POLYGON_OFFSET_FACTOR));
            dst.putInt(p + 40, src.getInt(Shadow.POLYGON_OFFSET_UNITS));
            p += 44;
        }
        if ((mask & SD_TEXGEN) != 0) {
            dst.putInt(p, Shadow.packTexGenModes());
            p += 4;
            for (int i = 0; i < 16; ++i) dst.putInt(p + i * 4, src.getInt(Shadow.TEXGEN_PLANE + i * 4));
            p += 64;
        }
        if ((mask & SD_PROJECTION) != 0) {
            Matrices.writeProjection(dst, p);
            p += 64;
        }
        if ((mask & SD_TEX_MAT0) != 0) {
            Matrices.writeTexture(0, dst, p);
            p += 64;
        }
        if ((mask & SD_TEX_MAT1) != 0) {
            Matrices.writeTexture(1, dst, p);
            p += 64;
        }
        return p;
    }

    static void enqueuePose(int id, float x, float y, float z, float pitch, float yaw, float roll) {
        ensureSpace(MAX_STATE_DELTA_BYTES + MV_PARENT_BYTES + POSE_BYTES);
        emitStateAndMv(true);
        int p = pos;
        buf.putInt(p, OP_POSE);
        buf.putInt(p + 4, id);
        buf.putFloat(p + 8, x);
        buf.putFloat(p + 12, y);
        buf.putFloat(p + 16, z);
        buf.putFloat(p + 20, pitch);
        buf.putFloat(p + 24, yaw);
        buf.putFloat(p + 28, roll);
        pos = p + POSE_BYTES;
    }

    static void enqueuePlay(int id) {
        ensureSpace(MAX_STATE_DELTA_BYTES + MV_PARENT_BYTES + PLAY_BYTES);
        emitStateAndMv(true);
        int p = pos;
        buf.putInt(p, OP_PLAY);
        buf.putInt(p + 4, id);
        pos = p + PLAY_BYTES;
    }

    static void enqueuePlate(int dim, int bright, int texId, int half, int y) {
        ensureSpace(MAX_STATE_DELTA_BYTES + MV_PARENT_BYTES + PLATE_BYTES);
        emitStateAndMv(true);
        int p = pos;
        buf.putInt(p, OP_PLATE);
        buf.putInt(p + 4, dim);
        buf.putInt(p + 8, bright);
        buf.putInt(p + 12, texId);
        buf.putInt(p + 16, (half & 0xFFFF) | (y << 16));
        pos = p + PLATE_BYTES;
    }

    static void enqueueFilters(int texId, int min, int mag) {
        ensureSpace(FILTERS_BYTES);
        int p = pos;
        buf.putInt(p, OP_FILTERS);
        buf.putInt(p + 4, texId);
        buf.putInt(p + 8, min);
        buf.putInt(p + 12, mag);
        pos = p + FILTERS_BYTES;
    }

    static void enqueueQuads(ByteBuffer src, int stride, int count) {
        int fmt = (stride - 12) >>> 2; // 12->0, 16->1, 20->2, 24->3, 28->4
        enqueueQuadPayload(src, fmt, stride, count);
    }

    static void enqueueFontQuads(ByteBuffer src, int count) {
        enqueueQuadPayload(src, 5, 24, count);
    }

    private static void enqueueQuadPayload(ByteBuffer src, int fmt, int stride, int count) {
        int payload = count * stride;
        ensureSpace(MAX_STATE_DELTA_BYTES + MV_PARENT_BYTES + 4 + payload);
        emitStateAndMv(true);
        int p = pos;
        int hdr = OP_QUADS | (fmt << 8) | (count << 11);
        buf.putInt(p, hdr);
        p += 4;
        // Zero-allocation bulk native memcpy between direct ByteBuffers.
        int oldPos = src.position(), oldLim = src.limit();
        src.limit(payload).position(0);
        buf.limit(p + payload).position(p);
        buf.put(src);
        buf.clear();
        src.limit(oldLim).position(oldPos);
        pos = p + payload;
    }

    // ---- Warm plate tracking ----

    private static void addPlateTex(int texId) {
        if (texId == 0 || plateTexOverflow) return;
        for (int i = 0; i < plateTexCount; ++i) {
            if (plateTexIds[i] == texId) {
                ++plateTexRefs[i];
                return;
            }
        }
        if (plateTexCount < PLATE_TEX_CAP) {
            plateTexIds[plateTexCount] = texId;
            plateTexRefs[plateTexCount] = 1;
            ++plateTexCount;
        } else {
            plateTexOverflow = true;
        }
    }

    private static void removePlateTex(int texId) {
        if (texId == 0 || plateTexOverflow) return;
        for (int i = 0; i < plateTexCount; ++i) {
            if (plateTexIds[i] == texId) {
                if (--plateTexRefs[i] <= 0) {
                    --plateTexCount;
                    plateTexIds[i] = plateTexIds[plateTexCount];
                    plateTexRefs[i] = plateTexRefs[plateTexCount];
                }
                return;
            }
        }
    }

    private static boolean hasPlateTex(int texId) {
        if (plateTexOverflow) return true;
        for (int i = 0; i < plateTexCount; ++i) {
            if (plateTexIds[i] == texId) return true;
        }
        return false;
    }

    private static void clearPlateTex() {
        plateTexCount = 0;
        plateTexOverflow = false;
    }

    static long plateTexScans() { return plateTexScans; }
    static boolean plateTexOverflowed() { return plateTexOverflow; }

    private static int plateHash(int dim, int bright) {
        int h = (dim * 0x9e3779b9) ^ (bright * 0x85ebca6b);
        return (h ^ (h >>> 16)) & PLATE_MASK;
    }

    static boolean isPlateWarm(int dim, int bright, int texId, int half, int y) {
        if (plateCount == 0 || dim == 0 || dim == -1) return false;
        int packed = (half & 0xFFFF) | (y << 16);
        int base = plateHash(dim, bright);
        for (int i = 0; i < PLATE_PROBES; ++i) {
            int s = (base + i) & PLATE_MASK;
            int d = plateDim[s];
            if (d == 0) return false;
            if (d == dim && plateBright[s] == bright && plateTex[s] == texId && plateHalfY[s] == packed)
                return true;
        }
        return false;
    }

    static void markPlateWarm(int dim, int bright, int texId, int half, int y) {
        if (dim == 0 || dim == -1) return;
        int packed = (half & 0xFFFF) | (y << 16);
        int base = plateHash(dim, bright);
        int freeSlot = -1;
        for (int i = 0; i < PLATE_PROBES; ++i) {
            int s = (base + i) & PLATE_MASK;
            int d = plateDim[s];
            if (d == dim && plateBright[s] == bright) {
                int oldTex = plateTex[s];
                if (oldTex != texId) {
                    removePlateTex(oldTex);
                    addPlateTex(texId);
                }
                plateTex[s] = texId;
                plateHalfY[s] = packed;
                return;
            }
            if (d == 0) {
                int dst = freeSlot >= 0 ? freeSlot : s;
                plateDim[dst] = dim;
                plateBright[dst] = bright;
                plateTex[dst] = texId;
                plateHalfY[dst] = packed;
                ++plateCount;
                addPlateTex(texId);
                return;
            }
            if (d == -1 && freeSlot < 0) freeSlot = s;
        }
        int dst = freeSlot >= 0 ? freeSlot : base;
        if (plateDim[dst] == -1) {
            ++plateCount;
            addPlateTex(texId);
        } else {
            int oldTex = plateTex[dst];
            if (oldTex != texId) {
                removePlateTex(oldTex);
                addPlateTex(texId);
            }
        }
        plateDim[dst] = dim;
        plateBright[dst] = bright;
        plateTex[dst] = texId;
        plateHalfY[dst] = packed;
    }

    static void invalidatePlateList(int id) {
        if (plateCount == 0 || id == 0) return;
        for (int i = 0; i < PLATE_SLOTS; ++i) {
            int d = plateDim[i];
            if (d != 0 && d != -1 && (d == id || plateBright[i] == id)) {
                removePlateTex(plateTex[i]);
                plateDim[i] = -1;
                --plateCount;
            }
        }
        if (plateCount == 0) {
            java.util.Arrays.fill(plateDim, 0);
            clearPlateTex();
        }
    }

    static void invalidatePlateRange(int id, int count) {
        if (plateCount == 0 || count <= 0) return;
        int end = id + count;
        for (int i = 0; i < PLATE_SLOTS; ++i) {
            int d = plateDim[i];
            if (d == 0 || d == -1) continue;
            int b = plateBright[i];
            if ((d >= id && d < end) || (b >= id && b < end)) {
                removePlateTex(plateTex[i]);
                plateDim[i] = -1;
                --plateCount;
            }
        }
        if (plateCount == 0) {
            java.util.Arrays.fill(plateDim, 0);
            clearPlateTex();
        }
    }

    static void invalidatePlateTexture(int texId) {
        if (plateCount == 0 || texId == 0 || !hasPlateTex(texId)) return;
        ++plateTexScans;
        boolean rebuild = plateTexOverflow;
        if (rebuild) clearPlateTex();
        for (int i = 0; i < PLATE_SLOTS; ++i) {
            int d = plateDim[i];
            if (d == 0 || d == -1) continue;
            int t = plateTex[i];
            if (t == texId) {
                plateDim[i] = -1;
                --plateCount;
                if (!rebuild) removePlateTex(t);
            } else if (rebuild) {
                addPlateTex(t);
            }
        }
        if (plateCount == 0) {
            java.util.Arrays.fill(plateDim, 0);
            clearPlateTex();
        }
    }

    static void clearPlates() {
        clearPlateTex();
        if (plateCount == 0) return;
        java.util.Arrays.fill(plateDim, 0);
        plateCount = 0;
    }
}
