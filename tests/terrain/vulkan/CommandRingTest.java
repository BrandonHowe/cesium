package terrain.vulkan;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import terrain.client.SpikeProf;

/**
 * Headless unit tests for CommandRing binary encoding, fine-grained state deltas,
 * modelview parent deduplication, overflow flushing, command ordering, inline quads,
 * filters, and warm plate cache invalidation.
 */
public final class CommandRingTest {
    private static int checks;

    private static void require(boolean ok, String what) {
        ++checks;
        if (!ok) throw new AssertionError(what);
    }

    private static void same(int expected, int actual, String what) {
        ++checks;
        if (expected != actual) throw new AssertionError(what + " expected " + expected + " but was " + actual);
    }

    private static void near(float expected, float actual, String what) {
        ++checks;
        if (!(Math.abs(expected - actual) <= 1e-5f))
            throw new AssertionError(what + " expected " + expected + " but was " + actual);
    }

    private static final class RecordedOp {
        final int opcode;
        final int arg;
        final byte[] payload;
        RecordedOp(int opcode, int arg, byte[] payload) {
            this.opcode = opcode;
            this.arg = arg;
            this.payload = payload;
        }
    }

    private static final class RecordingSink implements CommandRing.Sink {
        int flushes;
        final List<RecordedOp> ops = new ArrayList<RecordedOp>();

        @Override
        public void submit(ByteBuffer buf, int bytes) {
            require(bytes > 0 && (bytes & 3) == 0, "Aligned non-empty submission");
            ++flushes;
            int p = 0;
            while (p < bytes) {
                int hdr = buf.getInt(p);
                p += 4;
                int op = hdr & 0xFF;
                int arg = hdr >>> 8;
                int len;
                switch (op) {
                    case CommandRing.OP_STATE_DELTA:
                        len = stateDeltaBytes(arg);
                        break;
                    case CommandRing.OP_MV_PARENT:
                        len = 64;
                        break;
                    case CommandRing.OP_POSE:
                        len = 28;
                        break;
                    case CommandRing.OP_PLAY:
                        len = 4;
                        break;
                    case CommandRing.OP_PLATE:
                        len = 16;
                        break;
                    case CommandRing.OP_FILTERS:
                        len = 12;
                        break;
                    case CommandRing.OP_QUADS: {
                        int fmt = arg & 7;
                        int stride = fmt == 5 ? 24 : 12 + (fmt << 2);
                        int count = arg >>> 3;
                        len = stride * count;
                        break;
                    }
                    default:
                        throw new AssertionError("Unknown opcode " + op);
                }
                require(p + len <= bytes, "Payload fits in submission for op " + op);
                byte[] copy = new byte[len];
                for (int i = 0; i < len; ++i) copy[i] = buf.get(p + i);
                ops.add(new RecordedOp(op, arg, copy));
                p += len;
            }
            same(bytes, p, "Exact decode end");
        }

        void clear() {
            flushes = 0;
            ops.clear();
        }
    }

    private static int stateDeltaBytes(int mask) {
        int n = 0;
        if ((mask & CommandRing.SD_ENABLE) != 0) n += 4;
        if ((mask & CommandRing.SD_COLOR) != 0) n += 16;
        if ((mask & CommandRing.SD_LIGHT_COORD) != 0) n += 8;
        if ((mask & CommandRing.SD_NORMAL) != 0) n += 12;
        if ((mask & CommandRing.SD_TEX0) != 0) n += 4;
        if ((mask & CommandRing.SD_TEX1) != 0) n += 4;
        if ((mask & CommandRing.SD_ALPHA) != 0) n += 8;
        if ((mask & CommandRing.SD_DEPTH) != 0) n += 8;
        if ((mask & CommandRing.SD_CULL) != 0) n += 8;
        if ((mask & CommandRing.SD_BLEND) != 0) n += 20;
        if ((mask & CommandRing.SD_COLOR_MASK) != 0) n += 4;
        if ((mask & CommandRing.SD_TEX_ENV) != 0) n += 24;
        if ((mask & CommandRing.SD_LIGHTS) != 0) n += 48;
        if ((mask & CommandRing.SD_FOG) != 0) n += 36;
        if ((mask & CommandRing.SD_VIEWPORT) != 0) n += 44;
        if ((mask & CommandRing.SD_TEXGEN) != 0) n += 68;
        if ((mask & CommandRing.SD_PROJECTION) != 0) n += 64;
        if ((mask & CommandRing.SD_TEX_MAT0) != 0) n += 64;
        if ((mask & CommandRing.SD_TEX_MAT1) != 0) n += 64;
        return n;
    }

    private static ByteBuffer wrap(byte[] data) {
        return ByteBuffer.wrap(data).order(ByteOrder.nativeOrder());
    }

    private static void testInitialAndDedup() {
        Shadow.headless();
        RecordingSink sink = new RecordingSink();
        CommandRing.startTest(sink, 64 * 1024);
        try {
            // First pose emits full SD_ALL delta + OP_MV_PARENT + OP_POSE.
            CommandRing.enqueuePose(42, 1.5f, -2.5f, 3.0f, 0.1f, 0.2f, 0.3f);
            // Second & third sibling poses with unchanged state and MV emit ONLY OP_POSE!
            CommandRing.enqueuePose(43, 0f, 0f, 0f, 0.4f, 0.5f, 0.6f);
            CommandRing.enqueuePose(44, 2f, 4f, 6f, 0f, 0f, 0f);
            same(0, sink.flushes, "No premature flush");
            CommandRing.flush();
            same(1, sink.flushes, "Single flush");
            same(5, sink.ops.size(), "Initial full delta + MV + 3 poses");
            same(CommandRing.OP_STATE_DELTA, sink.ops.get(0).opcode, "Op 0 is STATE_DELTA");
            same(CommandRing.SD_ALL & ~CommandRing.SD_TEXGEN, sink.ops.get(0).arg, "Op 0 omits SD_TEXGEN when disabled");
            same(CommandRing.MAX_STATE_DELTA_BYTES - 4 - 68, sink.ops.get(0).payload.length, "Initial delta payload length");
            same(CommandRing.OP_MV_PARENT, sink.ops.get(1).opcode, "Op 1 is MV_PARENT");
            same(CommandRing.OP_POSE, sink.ops.get(2).opcode, "Op 2 is POSE");
            same(CommandRing.OP_POSE, sink.ops.get(3).opcode, "Op 3 is POSE (no delta/MV)");
            same(CommandRing.OP_POSE, sink.ops.get(4).opcode, "Op 4 is POSE (no delta/MV)");

            ByteBuffer p0 = wrap(sink.ops.get(2).payload);
            same(42, p0.getInt(0), "Pose 0 id");
            near(1.5f, p0.getFloat(4), "Pose 0 x");
            near(-2.5f, p0.getFloat(8), "Pose 0 y");
            near(3.0f, p0.getFloat(12), "Pose 0 z");
            near(0.1f, p0.getFloat(16), "Pose 0 pitch");
            near(0.2f, p0.getFloat(20), "Pose 0 yaw");
            near(0.3f, p0.getFloat(24), "Pose 0 roll");
        } finally {
            CommandRing.stopTest();
        }
    }

    private static void testFineGrainedDeltasAndMatrices() {
        Shadow.headless();
        RecordingSink sink = new RecordingSink();
        CommandRing.startTest(sink, 64 * 1024);
        try {
            // Prime initial state.
            CommandRing.enqueuePlay(1);
            CommandRing.flush();
            sink.clear();

            // 1. Color only.
            Shadow.glColor4f(0.25f, 0.5f, 0.75f, 0.9f);
            CommandRing.enqueuePlay(2);
            // 2. Bind texture 77, then re-bind same texture 77 (no-op on second draw).
            Shadow.glBindTexture(0x0de1, 77);
            CommandRing.enqueuePlay(3);
            Shadow.glBindTexture(0x0de1, 77);
            CommandRing.enqueuePlay(4);
            // 3. Enable GL_BLEND (change), then enable GL_BLEND again (no-op).
            Shadow.glEnable(0x0be2);
            CommandRing.enqueuePlay(5);
            Shadow.glEnable(0x0be2);
            CommandRing.enqueuePlay(6);
            // 4. Translate modelview -> emits OP_MV_PARENT only (no STATE_DELTA).
            Matrices.glTranslatef(10f, 20f, 30f);
            CommandRing.enqueuePlay(7);
            // 5. Modify projection matrix -> emits SD_PROJECTION only.
            Matrices.glMatrixMode(Matrices.GL_PROJECTION);
            Matrices.glScalef(2f, 3f, 4f);
            Matrices.glMatrixMode(Matrices.GL_MODELVIEW);
            CommandRing.enqueuePlay(8);
            // 6. Modify texture matrix 0 and 1.
            Matrices.glMatrixMode(Matrices.GL_TEXTURE);
            Matrices.glTranslatef(0.5f, 0.25f, 0f);
            Matrices.glActiveTexture(0x84c1);
            Matrices.glScalef(0.5f, 0.5f, 1f);
            Matrices.glActiveTexture(0x84c0);
            Matrices.glMatrixMode(Matrices.GL_MODELVIEW);
            CommandRing.enqueuePlay(9);

            CommandRing.flush();
            same(1, sink.flushes, "All batched in 1 flush");

            int idx = 0;
            // Color delta + play(2)
            same(CommandRing.OP_STATE_DELTA, sink.ops.get(idx).opcode, "Color delta op");
            same(CommandRing.SD_COLOR, sink.ops.get(idx).arg, "Only SD_COLOR set");
            ByteBuffer col = wrap(sink.ops.get(idx++).payload);
            near(0.25f, col.getFloat(0), "r");
            near(0.5f, col.getFloat(4), "g");
            near(0.75f, col.getFloat(8), "b");
            near(0.9f, col.getFloat(12), "a");
            same(CommandRing.OP_PLAY, sink.ops.get(idx).opcode, "Play 2");
            same(2, wrap(sink.ops.get(idx++).payload).getInt(0), "Play 2 id");

            // Tex0 delta + play(3)
            same(CommandRing.OP_STATE_DELTA, sink.ops.get(idx).opcode, "Tex0 delta op");
            same(CommandRing.SD_TEX0, sink.ops.get(idx).arg, "Only SD_TEX0 set");
            same(77, wrap(sink.ops.get(idx++).payload).getInt(0), "Tex0 id 77");
            same(CommandRing.OP_PLAY, sink.ops.get(idx++).opcode, "Play 3");
            // Redundant bind 77 emitted NO delta -> directly play(4)!
            same(CommandRing.OP_PLAY, sink.ops.get(idx).opcode, "Play 4 without delta");
            same(4, wrap(sink.ops.get(idx++).payload).getInt(0), "Play 4 id");

            // Enable delta + play(5)
            same(CommandRing.OP_STATE_DELTA, sink.ops.get(idx).opcode, "Enable delta op");
            same(CommandRing.SD_ENABLE, sink.ops.get(idx++).arg, "Only SD_ENABLE set");
            same(CommandRing.OP_PLAY, sink.ops.get(idx++).opcode, "Play 5");
            // Redundant enable emitted NO delta -> directly play(6)!
            same(CommandRing.OP_PLAY, sink.ops.get(idx++).opcode, "Play 6 without delta");

            // MV_PARENT + play(7)
            same(CommandRing.OP_MV_PARENT, sink.ops.get(idx).opcode, "MV_PARENT after translate");
            ByteBuffer mv = wrap(sink.ops.get(idx++).payload);
            near(10f, mv.getFloat(12 * 4), "mv tx");
            near(20f, mv.getFloat(13 * 4), "mv ty");
            near(30f, mv.getFloat(14 * 4), "mv tz");
            same(CommandRing.OP_PLAY, sink.ops.get(idx++).opcode, "Play 7");

            // Projection delta + play(8)
            same(CommandRing.OP_STATE_DELTA, sink.ops.get(idx).opcode, "Proj delta");
            same(CommandRing.SD_PROJECTION, sink.ops.get(idx).arg, "Only SD_PROJECTION");
            ByteBuffer proj = wrap(sink.ops.get(idx++).payload);
            near(2f, proj.getFloat(0), "proj sx");
            near(3f, proj.getFloat(5 * 4), "proj sy");
            near(4f, proj.getFloat(10 * 4), "proj sz");
            same(CommandRing.OP_PLAY, sink.ops.get(idx++).opcode, "Play 8");

            // TexMat0 + TexMat1 delta + play(9)
            same(CommandRing.OP_STATE_DELTA, sink.ops.get(idx).opcode, "TexMat delta");
            same(CommandRing.SD_TEX_MAT0 | CommandRing.SD_TEX_MAT1, sink.ops.get(idx++).arg, "SD_TEX_MAT0|1");
            same(CommandRing.OP_PLAY, sink.ops.get(idx++).opcode, "Play 9");
            same(sink.ops.size(), idx, "All ops consumed");
        } finally {
            CommandRing.stopTest();
        }
    }

    private static void testAllStateGroupsAndOpcodes() {
        Shadow.headless();
        RecordingSink sink = new RecordingSink();
        CommandRing.startTest(sink, 64 * 1024);
        try {
            CommandRing.enqueuePlay(1);
            CommandRing.flush();
            sink.clear();

            // Touch every remaining state group.
            Shadow.glMultiTexCoord2f(0x84c1, 240f, 16f);
            Shadow.glNormal3f(0f, 1f, 0f);
            Shadow.glAlphaFunc(0x0204, 0.5f);
            Shadow.glDepthFunc(0x0203);
            Shadow.glDepthMask(false);
            Shadow.glCullFace(0x0404);
            Shadow.glFrontFace(0x0900);
            Shadow.glBlendFuncSeparate(0x0302, 0x0303, 1, 0);
            Shadow.glLogicOp(0x1506);
            Shadow.glColorMask(true, false, true, false);
            Matrices.glActiveTexture(0x84c1);
            Shadow.glBindTexture(0x0de1, 99);
            Shadow.glTexEnvi(0x2300, 0x2200, 0x8570);
            Shadow.glTexEnvi(0x2300, 0x8571, 0x8575);
            FloatBuffer fb = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder()).asFloatBuffer();
            fb.put(new float[] {1f, 0f, 0f, 0.3f}).flip();
            Shadow.glTexEnv(0x2300, 0x2201, fb);
            Matrices.glActiveTexture(0x84c0);
            Shadow.glLightModel(0x0b53, fb);
            Shadow.glFogi(0x0b65, 0x2601);
            Shadow.glFogf(0x0b63, 10f);
            Shadow.glViewport(0, 0, 1920, 1080);
            Shadow.glScissor(10, 20, 300, 400);
            Shadow.glLineWidth(2.5f);
            Shadow.glPolygonOffset(-1f, -2f);

            // OP_PLATE with negative y = -10.
            CommandRing.enqueuePlate(100, 101, 55, 320, -10);
            // OP_FILTERS.
            CommandRing.enqueueFilters(55, 0x2600, 0x2601);
            // OP_QUADS (stride 28, 4 verts = 112 bytes).
            ByteBuffer qsrc = ByteBuffer.allocateDirect(256).order(ByteOrder.nativeOrder());
            for (int i = 0; i < 112; i += 4) qsrc.putInt(i, 0x10203000 + i);
            qsrc.position(12).limit(200);
            CommandRing.enqueueQuads(qsrc, 28, 4);
            same(12, qsrc.position(), "OP_QUADS preserves src position");
            same(200, qsrc.limit(), "OP_QUADS preserves src limit");

            CommandRing.flush();
            same(1, sink.flushes, "1 flush");
            same(4, sink.ops.size(), "STATE_DELTA + PLATE + FILTERS + QUADS");

            int expectedMask = CommandRing.SD_LIGHT_COORD | CommandRing.SD_NORMAL | CommandRing.SD_TEX1
                    | CommandRing.SD_ALPHA | CommandRing.SD_DEPTH | CommandRing.SD_CULL | CommandRing.SD_BLEND
                    | CommandRing.SD_COLOR_MASK | CommandRing.SD_TEX_ENV | CommandRing.SD_LIGHTS
                    | CommandRing.SD_FOG | CommandRing.SD_VIEWPORT;
            same(expectedMask, sink.ops.get(0).arg, "All touched delta bits present");

            same(CommandRing.OP_PLATE, sink.ops.get(1).opcode, "OP_PLATE");
            ByteBuffer plate = wrap(sink.ops.get(1).payload);
            same(100, plate.getInt(0), "plate dim");
            same(101, plate.getInt(4), "plate bright");
            same(55, plate.getInt(8), "plate tex");
            int packed = plate.getInt(12);
            same(320, (short) (packed & 0xFFFF), "plate half");
            same(-10, (short) (packed >> 16), "plate y (-10)");

            same(CommandRing.OP_FILTERS, sink.ops.get(2).opcode, "OP_FILTERS");
            ByteBuffer flt = wrap(sink.ops.get(2).payload);
            same(55, flt.getInt(0), "filters tex");
            same(0x2600, flt.getInt(4), "filters min");
            same(0x2601, flt.getInt(8), "filters mag");

            same(CommandRing.OP_QUADS, sink.ops.get(3).opcode, "OP_QUADS");
            same(4, sink.ops.get(3).arg & 7, "quads stride=28 fmt=4");
            same(4, sink.ops.get(3).arg >>> 3, "quads count=4");
            ByteBuffer qdst = wrap(sink.ops.get(3).payload);
            same(112, sink.ops.get(3).payload.length, "quads payload bytes");
            for (int i = 0; i < 112; i += 4) same(0x10203000 + i, qdst.getInt(i), "quad word " + i);
            // Also verify stride=12 (POSITION), stride=20 (POSITION_TEX), and font strip (fmt=5).
            sink.clear();
            CommandRing.enqueueQuads(qsrc, 12, 4);
            CommandRing.enqueueQuads(qsrc, 20, 4);
            CommandRing.enqueueFontQuads(qsrc, 4);
            CommandRing.flush();
            same(3, sink.ops.size(), "3 quad ops");
            same(0, sink.ops.get(0).arg & 7, "stride=12 fmt=0");
            same(48, sink.ops.get(0).payload.length, "stride=12 len=48");
            same(2, sink.ops.get(1).arg & 7, "stride=20 fmt=2");
            same(80, sink.ops.get(1).payload.length, "stride=20 len=80");
            same(5, sink.ops.get(2).arg & 7, "font strip fmt=5");
            same(96, sink.ops.get(2).payload.length, "font strip len=96");
        } finally {
            CommandRing.stopTest();
        }
    }

    private static void testOverflowAndOrdering() {
        Shadow.headless();
        RecordingSink sink = new RecordingSink();
        // Tiny capacity forces frequent automatic flushes mid-sequence.
        CommandRing.startTest(sink, 1024);
        try {
            int totalPoses = 150;
            for (int i = 0; i < totalPoses; ++i) {
                if ((i % 7) == 0) Shadow.glColor4f(i * 0.005f, 1f, 0f, 1f);
                if ((i % 11) == 0) Matrices.glTranslatef(1f, 0f, 0f);
                CommandRing.enqueuePose(1000 + i, i, -i, 0.5f, 0f, 0f, 0f);
            }
            CommandRing.flush();
            require(sink.flushes >= 4, "Overflow triggered multiple automatic flushes: " + sink.flushes);

            int seenPoses = 0;
            for (RecordedOp op : sink.ops) {
                if (op.opcode == CommandRing.OP_POSE) {
                    int id = wrap(op.payload).getInt(0);
                    same(1000 + seenPoses, id, "Strict pose ordering across flushes");
                    ++seenPoses;
                }
            }
            same(totalPoses, seenPoses, "Every pose delivered across overflow flushes");
        } finally {
            CommandRing.stopTest();
        }
    }

    private static void testWarmPlates() {
        CommandRing.clearPlates();
        require(!CommandRing.isPlateWarm(10, 11, 5, 40, 0), "Initially cold");
        CommandRing.markPlateWarm(10, 11, 5, 40, 0);
        CommandRing.markPlateWarm(20, 21, 5, 60, -10);
        CommandRing.markPlateWarm(30, 31, 9, 80, 0);
        require(CommandRing.isPlateWarm(10, 11, 5, 40, 0), "Warm hit 1");
        require(!CommandRing.isPlateWarm(10, 11, 5, 41, 0), "Mismatch half");
        require(!CommandRing.isPlateWarm(10, 11, 5, 40, -10), "Mismatch y");
        require(CommandRing.isPlateWarm(20, 21, 5, 60, -10), "Warm hit 2");

        CommandRing.invalidatePlateList(11);
        require(!CommandRing.isPlateWarm(10, 11, 5, 40, 0), "Invalidated by bright list");
        require(CommandRing.isPlateWarm(20, 21, 5, 60, -10), "Unaffected plate survives");

        CommandRing.invalidatePlateTexture(5);
        require(!CommandRing.isPlateWarm(20, 21, 5, 60, -10), "Invalidated by texture");
        require(CommandRing.isPlateWarm(30, 31, 9, 80, 0), "Other texture survives");

        CommandRing.invalidatePlateRange(28, 5);
        require(!CommandRing.isPlateWarm(30, 31, 9, 80, 0), "Invalidated by range delete");

        // Verify 400 dense sequential plates (like Hub) suffer zero collisions.
        CommandRing.clearPlates();
        for (int i = 0; i < 400; ++i) {
            int dim = 0x40000000 + i * 4;
            CommandRing.markPlateWarm(dim, dim + 2, 7, 30 + (i & 31), (i & 1) == 0 ? 0 : -10);
        }
        for (int i = 0; i < 400; ++i) {
            int dim = 0x40000000 + i * 4;
            require(CommandRing.isPlateWarm(dim, dim + 2, 7, 30 + (i & 31), (i & 1) == 0 ? 0 : -10),
                    "Dense plate " + i + " remains warm without collision");
        }

        // O(1) plate texture guard: non-plate textures (lightmap, beacon beam, etc.) do ZERO full scans.
        long scansBefore = CommandRing.plateTexScans();
        CommandRing.invalidatePlateTexture(1);
        CommandRing.invalidatePlateTexture(12);
        CommandRing.invalidatePlateTexture(999);
        same((int) scansBefore, (int) CommandRing.plateTexScans(), "Non-plate textures skip full scan");
        require(CommandRing.isPlateWarm(0x40000000, 0x40000002, 7, 30, 0), "Font plate still warm");

        // Present texture scans once, then subsequent invalidations of same tex do ZERO scans.
        CommandRing.invalidatePlateTexture(7);
        same((int) (scansBefore + 1), (int) CommandRing.plateTexScans(), "Present texture scanned once");
        require(!CommandRing.isPlateWarm(0x40000000, 0x40000002, 7, 30, 0), "Font plate invalidated");
        CommandRing.invalidatePlateTexture(7);
        same((int) (scansBefore + 1), (int) CommandRing.plateTexScans(), "Already-cleared texture skips scan");

        // Texture overwrite on existing (dim, bright) updates refcounts cleanly.
        CommandRing.clearPlates();
        CommandRing.markPlateWarm(100, 101, 41, 20, 0);
        CommandRing.markPlateWarm(100, 101, 42, 20, 0);
        long s2 = CommandRing.plateTexScans();
        CommandRing.invalidatePlateTexture(41);
        same((int) s2, (int) CommandRing.plateTexScans(), "Replaced texture no longer triggers scan");
        CommandRing.invalidatePlateTexture(42);
        same((int) (s2 + 1), (int) CommandRing.plateTexScans(), "New texture triggers scan and removes plate");
        require(!CommandRing.isPlateWarm(100, 101, 42, 20, 0), "Updated plate invalidated");

        // invalidatePlateList and invalidatePlateRange decrement texture refcounts cleanly.
        CommandRing.clearPlates();
        CommandRing.markPlateWarm(200, 201, 51, 10, 0);
        CommandRing.markPlateWarm(210, 211, 52, 10, 0);
        CommandRing.invalidatePlateList(200);
        long s3 = CommandRing.plateTexScans();
        CommandRing.invalidatePlateTexture(51);
        same((int) s3, (int) CommandRing.plateTexScans(), "List-invalidated texture skips scan");
        CommandRing.invalidatePlateRange(210, 2);
        CommandRing.invalidatePlateTexture(52);
        same((int) s3, (int) CommandRing.plateTexScans(), "Range-invalidated texture skips scan");

        // Overflow (>8 distinct textures) falls back safely with zero false negatives, then self-heals.
        CommandRing.clearPlates();
        for (int t = 1; t <= 10; ++t) {
            CommandRing.markPlateWarm(1000 + t * 2, 1001 + t * 2, 100 + t, 25, 0);
        }
        require(CommandRing.plateTexOverflowed(), "10 distinct textures set overflow flag");
        CommandRing.invalidatePlateTexture(101);
        require(!CommandRing.isPlateWarm(1002, 1003, 101, 25, 0), "Overflow invalidation removed tex 101");
        require(CommandRing.plateTexOverflowed(), "9 remaining textures still overflowed");
        CommandRing.invalidatePlateTexture(102);
        require(!CommandRing.isPlateWarm(1004, 1005, 102, 25, 0), "Overflow invalidation removed tex 102");
        require(!CommandRing.plateTexOverflowed(), "8 remaining textures self-healed out of overflow");
        long s4 = CommandRing.plateTexScans();
        CommandRing.invalidatePlateTexture(9999);
        same((int) s4, (int) CommandRing.plateTexScans(), "Self-healed table rejects non-plate texture in O(1)");
        for (int t = 3; t <= 10; ++t) {
            require(CommandRing.isPlateWarm(1000 + t * 2, 1001 + t * 2, 100 + t, 25, 0),
                    "Surviving plate for tex " + (100 + t) + " remains warm");
        }

        // Probe-limit eviction (17 keys hashing to bucket 0): evicted slot's tex refcount is decremented cleanly.
        CommandRing.clearPlates();
        int[] bucket0Dims = new int[18];
        int found = 0;
        for (int dim = 1; found < bucket0Dims.length; ++dim) {
            int bright = dim + 1;
            int h = (dim * 0x9e3779b9) ^ (bright * 0x85ebca6b);
            if (((h ^ (h >>> 16)) & 4095) == 0) bucket0Dims[found++] = dim;
        }
        // First slot at bucket 0 uses unique tex 700; next 15 fill probe window with tex 701; 17th evicts slot 0!
        CommandRing.markPlateWarm(bucket0Dims[0], bucket0Dims[0] + 1, 700, 16, 0);
        for (int i = 1; i < 16; ++i) {
            CommandRing.markPlateWarm(bucket0Dims[i], bucket0Dims[i] + 1, 701, 16, 0);
        }
        CommandRing.markPlateWarm(bucket0Dims[16], bucket0Dims[16] + 1, 702, 16, 0);
        require(!CommandRing.isPlateWarm(bucket0Dims[0], bucket0Dims[0] + 1, 700, 16, 0),
                "17th colliding key evicted base slot");
        require(CommandRing.isPlateWarm(bucket0Dims[16], bucket0Dims[16] + 1, 702, 16, 0),
                "Evicting key is warm");
        long s5 = CommandRing.plateTexScans();
        CommandRing.invalidatePlateTexture(700);
        same((int) s5, (int) CommandRing.plateTexScans(), "Evicted texture 700 no longer triggers scan");
        CommandRing.invalidatePlateTexture(702);
        same((int) (s5 + 1), (int) CommandRing.plateTexScans(), "Replacement texture 702 triggers scan");
        require(!CommandRing.isPlateWarm(bucket0Dims[16], bucket0Dims[16] + 1, 702, 16, 0),
                "Replacement texture 702 invalidated");
    }

    private static void testTexParamDedupeAvoidsRingFlush() {
        Shadow.headless();
        RecordingSink sink = new RecordingSink();
        CommandRing.startTest(sink, 64 * 1024);
        try {
            Matrices.glActiveTexture(0x84c1);
            Shadow.glBindTexture(0x0de1, 77);
            CommandRing.enqueuePlay(1);
            same(0, sink.flushes, "Buffered play before first glTexParameteri");

            // First enableLightmap pass: each unknown parameter flushes ring and records cached value.
            Shadow.glTexParameteri(0x0de1, 0x2801, 0x2601); // MIN_FILTER = LINEAR
            require(!Shadow.consumeTexParamNoOp(), "First MIN_FILTER is not no-op");
            same(1, sink.flushes, "First MIN_FILTER flushed ring");
            Shadow.glTexParameteri(0x0de1, 0x2800, 0x2601); // MAG_FILTER = LINEAR
            require(!Shadow.consumeTexParamNoOp(), "First MAG_FILTER is not no-op");
            Shadow.glTexParameteri(0x0de1, 0x2802, 0x2900); // WRAP_S = CLAMP
            require(!Shadow.consumeTexParamNoOp(), "First WRAP_S is not no-op");
            Shadow.glTexParameteri(0x0de1, 0x2803, 0x2900); // WRAP_T = CLAMP
            require(!Shadow.consumeTexParamNoOp(), "First WRAP_T is not no-op");

            // Buffer a draw, then repeat all four identical enableLightmap calls: ZERO flushes!
            CommandRing.enqueuePlay(2);
            int flushesBefore = sink.flushes;
            Shadow.glTexParameteri(0x0de1, 0x2801, 0x2601);
            require(Shadow.consumeTexParamNoOp(), "Repeated MIN_FILTER is no-op");
            Shadow.glTexParameteri(0x0de1, 0x2800, 0x2601);
            require(Shadow.consumeTexParamNoOp(), "Repeated MAG_FILTER is no-op");
            Shadow.glTexParameteri(0x0de1, 0x2802, 0x2900);
            require(Shadow.consumeTexParamNoOp(), "Repeated WRAP_S is no-op");
            Shadow.glTexParameteri(0x0de1, 0x2803, 0x2900);
            require(Shadow.consumeTexParamNoOp(), "Repeated WRAP_T is no-op");
            same(flushesBefore, sink.flushes, "Repeated glTexParameteri calls must not flush CommandRing");

            // Changing MIN_FILTER to NEAREST DOES flush CommandRing.
            Shadow.glTexParameteri(0x0de1, 0x2801, 0x2600);
            require(!Shadow.consumeTexParamNoOp(), "Changed MIN_FILTER is not no-op");
            same(flushesBefore + 1, sink.flushes, "Changed MIN_FILTER flushed CommandRing");
        } finally {
            CommandRing.stopTest();
        }
    }

    private static void testFlushReasonTagging() {
        File tempDir = null;
        try {
            tempDir = Files.createTempDirectory("nt-ring-flush-test").toFile();
            SpikeProf.setLogDirForTest(tempDir);
            SpikeProf.resetForTest();
            Shadow.headless();
            RecordingSink sink = new RecordingSink();
            CommandRing.startTest(sink, 1024);
            SpikeProf.start(0);
            SpikeProf.frameStart();
            // Empty flush must not count.
            CommandRing.flush(CommandRing.FLUSH_MESH);
            same(0, sink.flushes, "Empty tagged flush is a no-op");

            // Ring overflow -> FLUSH_RING.
            for (int i = 0; i < 40; ++i) {
                CommandRing.enqueuePose(i, 0f, 0f, 0f, 0f, 0f, 0f);
            }
            require(sink.flushes >= 1, "Expected ring overflow flush");
            int ringFlushes = sink.flushes;

            // Explicit tagged flushes.
            CommandRing.enqueuePlay(1);
            CommandRing.flush(CommandRing.FLUSH_MESH);
            CommandRing.enqueuePlay(2);
            CommandRing.flush(CommandRing.FLUSH_TEX);
            CommandRing.enqueuePlay(3);
            CommandRing.flush(); // FLUSH_OTHER

            SpikeProf.frameEnd(4_000_000L);
            String[] lines = SpikeProf.stop();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < lines.length; i++) sb.append(lines[i]).append('\n');
            String summary = sb.toString();
            String expected = "(" + (ringFlushes + 3) + ":ring=" + ringFlushes + ",mesh=1,tex=1,oth=1)";
            require(summary.contains(expected), "Missing tagged flush breakdown " + expected + " in:\n" + summary);
            SpikeProf.awaitFlush();
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            CommandRing.stopTest();
            SpikeProf.resetForTest();
            SpikeProf.setLogDirForTest(null);
            if (tempDir != null) {
                File[] files = tempDir.listFiles();
                if (files != null) {
                    for (File f : files) f.delete();
                }
                tempDir.delete();
            }
        }
    }

    private static void testTexGenDelta() {
        Shadow.headless();
        RecordingSink sink = new RecordingSink();
        CommandRing.startTest(sink, 64 * 1024);
        try {
            // Prime initial state with texgen enabled -> full SD_ALL including SD_TEXGEN.
            Shadow.glEnable(0x0c60);
            CommandRing.enqueuePlay(1);
            CommandRing.flush();
            same(CommandRing.SD_ALL, sink.ops.get(0).arg, "Initial delta with texgen enabled has full SD_ALL");
            same(CommandRing.MAX_STATE_DELTA_BYTES - 4, sink.ops.get(0).payload.length, "Full delta payload matches MAX");
            sink.clear();

            // Disable texgen and modify planes -> SD_TEXGEN must NOT be emitted while disabled.
            Shadow.glDisable(0x0c60);
            FloatBuffer fb = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder()).asFloatBuffer();
            Shadow.glTexGeni(0x2000, 0x2500, 0x2401);
            Shadow.glTexGeni(0x2001, 0x2500, 0x2401);
            Shadow.glTexGeni(0x2002, 0x2500, 0x2401);
            Shadow.glTexGeni(0x2003, 0x2500, 0x2400);
            fb.clear(); fb.put(new float[] {1, 0, 0, 0}).flip(); Shadow.glTexGen(0x2000, 0x2501, fb);
            fb.clear(); fb.put(new float[] {0, 0, 1, 0}).flip(); Shadow.glTexGen(0x2001, 0x2501, fb);
            fb.clear(); fb.put(new float[] {0, 0, 0, 1}).flip(); Shadow.glTexGen(0x2002, 0x2501, fb);
            Matrices.glLoadIdentity();
            Matrices.glTranslatef(0f, 5f, 0f);
            fb.clear(); fb.put(new float[] {0, 1, 0, 0}).flip(); Shadow.glTexGen(0x2003, 0x2502, fb);
            Matrices.glLoadIdentity();
            CommandRing.enqueuePlay(2);
            CommandRing.flush();
            same(CommandRing.OP_STATE_DELTA, sink.ops.get(0).opcode, "Disable delta");
            same(CommandRing.SD_ENABLE, sink.ops.get(0).arg, "No SD_TEXGEN while disabled");
            sink.clear();

            // Now enable texgen -> deferred SD_TEXGEN must be emitted along with SD_ENABLE!
            Shadow.glEnable(0x0c60);
            Shadow.glEnable(0x0c61);
            Shadow.glEnable(0x0c62);
            Shadow.glEnable(0x0c63);
            CommandRing.enqueuePlay(3);
            // Second draw with unchanged texgen -> NO delta!
            CommandRing.enqueuePlay(4);
            // Update Q eye plane under a new translation -> ONLY SD_TEXGEN emitted!
            Matrices.glPushMatrix();
            Matrices.glTranslatef(0f, -8f, 0f);
            fb.clear(); fb.put(new float[] {0, 1, 0, 0}).flip(); Shadow.glTexGen(0x2003, 0x2502, fb);
            Matrices.glPopMatrix();
            CommandRing.enqueuePlay(5);
            CommandRing.flush();

            same(CommandRing.OP_STATE_DELTA, sink.ops.get(0).opcode, "Enable+texgen delta");
            same(CommandRing.SD_ENABLE | CommandRing.SD_TEXGEN, sink.ops.get(0).arg, "SD_ENABLE|SD_TEXGEN");
            ByteBuffer d0 = wrap(sink.ops.get(0).payload);
            same(0x02010101, d0.getInt(4), "Packed modes S/T/R=OBJ, Q=EYE");
            near(1f, d0.getFloat(8), "S plane x");
            near(1f, d0.getFloat(8 + 16 + 8), "T plane z");
            near(1f, d0.getFloat(8 + 32 + 12), "R plane w");
            near(-5f, d0.getFloat(8 + 48 + 12), "Q eye plane w (-5)");
            same(CommandRing.OP_PLAY, sink.ops.get(1).opcode, "Play 3");
            same(CommandRing.OP_PLAY, sink.ops.get(2).opcode, "Play 4 without delta");
            same(CommandRing.OP_STATE_DELTA, sink.ops.get(3).opcode, "Q update delta");
            same(CommandRing.SD_TEXGEN, sink.ops.get(3).arg, "Only SD_TEXGEN on Q update");
            ByteBuffer d1 = wrap(sink.ops.get(3).payload);
            near(8f, d1.getFloat(4 + 48 + 12), "Updated Q eye plane w (+8)");
            same(CommandRing.OP_PLAY, sink.ops.get(4).opcode, "Play 5");
        } finally {
            CommandRing.stopTest();
        }
    }

    public static void main(String[] args) {
        testInitialAndDedup();
        testFineGrainedDeltasAndMatrices();
        testAllStateGroupsAndOpcodes();
        testOverflowAndOrdering();
        testWarmPlates();
        testTexParamDedupeAvoidsRingFlush();
        testTexGenDelta();
        testFlushReasonTagging();
        System.out.println("CommandRingTest: " + checks + " checks passed");
    }
}
