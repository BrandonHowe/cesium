package terrain.vulkan;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.JarURLConnection;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import terrain.launch.ShadowHooks;
import terrain.launch.TerrainTransformer;

/**
 * The Java copy of OpenGL's matrix stacks and fixed-function state, with no
 * OpenGL context: the matrix arithmetic against a double-precision
 * reference, the packed state block, the attribute stack, the replay that
 * brings OpenGL up to date, and the bytecode redirection that feeds it all.
 */
public final class ShadowTest implements Opcodes {
    private static final int MODELVIEW = 0x1700, PROJECTION = 0x1701, TEXTURE = 0x1702;
    private static final int TEXTURE0 = 0x84c0, TEXTURE1 = 0x84c1;
    private static final String GL11 = "org/lwjgl/opengl/GL11", GL13 = "org/lwjgl/opengl/GL13";
    private static final String SHADOW = "terrain/vulkan/Shadow", MATRICES = "terrain/vulkan/Matrices";
    private static final String VULKAN = "terrain/vulkan/Vulkan";

    private static int checks;

    private static void require(boolean ok, String what) {
        ++checks;
        if (!ok) throw new AssertionError(what);
    }

    private static void same(int expected, int actual, String what) {
        ++checks;
        if (expected != actual) throw new AssertionError(what + " expected " + expected + " but was " + actual);
    }

    private static void near(double expected, float actual, String what) {
        ++checks;
        if (!(Math.abs(expected - actual) <= 1e-5 * Math.max(1, Math.abs(expected))))
            throw new AssertionError(what + " expected " + expected + " but was " + actual);
    }

    // ---- A double-precision model of the fixed-function matrix calls ----

    private static double[] identity() {
        double[] m = new double[16];
        m[0] = m[5] = m[10] = m[15] = 1;
        return m;
    }

    /** Column-major a times b, as glMultMatrix composes. */
    private static double[] times(double[] a, double[] b) {
        double[] out = new double[16];
        for (int column = 0; column < 4; ++column)
            for (int row = 0; row < 4; ++row) {
                double sum = 0;
                for (int k = 0; k < 4; ++k) sum += a[k * 4 + row] * b[column * 4 + k];
                out[column * 4 + row] = sum;
            }
        return out;
    }

    private static double[] translation(double x, double y, double z) {
        double[] m = identity();
        m[12] = x;
        m[13] = y;
        m[14] = z;
        return m;
    }

    private static double[] scaling(double x, double y, double z) {
        double[] m = identity();
        m[0] = x;
        m[5] = y;
        m[10] = z;
        return m;
    }

    private static double[] rotation(double angle, double x, double y, double z) {
        double length = Math.sqrt(x * x + y * y + z * z);
        x /= length;
        y /= length;
        z /= length;
        double s = Math.sin(Math.toRadians(angle)), c = Math.cos(Math.toRadians(angle)), t = 1 - c;
        double[] m = identity();
        m[0] = t * x * x + c;
        m[1] = t * x * y + s * z;
        m[2] = t * x * z - s * y;
        m[4] = t * x * y - s * z;
        m[5] = t * y * y + c;
        m[6] = t * y * z + s * x;
        m[8] = t * x * z + s * y;
        m[9] = t * y * z - s * x;
        m[10] = t * z * z + c;
        return m;
    }

    private static double[] orthographic(double l, double r, double b, double t, double n, double f) {
        double[] m = identity();
        m[0] = 2 / (r - l);
        m[5] = 2 / (t - b);
        m[10] = -2 / (f - n);
        m[12] = -(r + l) / (r - l);
        m[13] = -(t + b) / (t - b);
        m[14] = -(f + n) / (f - n);
        return m;
    }

    private static double[] frustum(double l, double r, double b, double t, double n, double f) {
        double[] m = new double[16];
        m[0] = 2 * n / (r - l);
        m[5] = 2 * n / (t - b);
        m[8] = (r + l) / (r - l);
        m[9] = (t + b) / (t - b);
        m[10] = -(f + n) / (f - n);
        m[11] = -1;
        m[14] = -2 * f * n / (f - n);
        return m;
    }

    private static double[] perspective(double fovy, double aspect, double n, double f) {
        double cotangent = 1 / Math.tan(Math.toRadians(fovy / 2));
        double[] m = new double[16];
        m[0] = cotangent / aspect;
        m[5] = cotangent;
        m[10] = -(f + n) / (f - n);
        m[11] = -1;
        m[14] = -2 * n * f / (f - n);
        return m;
    }

    private static final float[] got = new float[16];

    private static float[] modelView() {
        Matrices.modelView(got);
        return got.clone();
    }

    private static float[] projection() {
        Matrices.projection(got);
        return got.clone();
    }

    private static float[] texture(int unit) {
        Matrices.texture(unit, got);
        return got.clone();
    }

    private static void matches(double[] expected, float[] actual, String what) {
        for (int i = 0; i < 16; ++i) near(expected[i], actual[i], what + "[" + i + "]");
    }

    private static FloatBuffer floats(float... values) {
        FloatBuffer out = ByteBuffer.allocateDirect(values.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        out.put(values).flip();
        return out;
    }

    private static FloatBuffer floats(double[] values) {
        float[] out = new float[values.length];
        for (int i = 0; i < out.length; ++i) out[i] = (float) values[i];
        return floats(out);
    }

    private static DoubleBuffer doubles(double[] values) {
        DoubleBuffer out = ByteBuffer.allocateDirect(values.length * 8).order(ByteOrder.nativeOrder()).asDoubleBuffer();
        out.put(values).flip();
        return out;
    }

    // ---- Matrices ----

    private static void matrixMath() {
        Shadow.headless();
        same(MODELVIEW, Matrices.matrixMode(), "initial matrix mode");
        same(0, Matrices.activeTexture(), "initial active texture");
        matches(identity(), modelView(), "initial model view");
        matches(identity(), projection(), "initial projection");
        matches(identity(), texture(0), "initial texture 0");
        matches(identity(), texture(1), "initial texture 1");
        for (int mode : new int[] {MODELVIEW, PROJECTION, TEXTURE}) same(1, Matrices.depth(mode), "initial depth");

        // Translation fills the last column and nothing else, exactly.
        Matrices.glTranslatef(1, 2, 3);
        float[] m = modelView();
        require(m[12] == 1 && m[13] == 2 && m[14] == 3 && m[15] == 1 && m[0] == 1 && m[5] == 1 && m[10] == 1,
                "translate");
        // A later call applies first: scale, then translate, moves by the scaled offset.
        Matrices.glLoadIdentity();
        Matrices.glScalef(2, 3, 4);
        Matrices.glTranslatef(1, 1, 1);
        m = modelView();
        require(m[0] == 2 && m[5] == 3 && m[10] == 4 && m[12] == 2 && m[13] == 3 && m[14] == 4, "scale then translate");

        double[] expected = identity();
        Matrices.glLoadIdentity();
        Matrices.glTranslatef(.5f, -64.25f, 1000.125f);
        expected = times(expected, translation(.5, -64.25, 1000.125));
        Matrices.glRotatef(37.5f, 0, 1, 0);
        expected = times(expected, rotation(37.5, 0, 1, 0));
        Matrices.glRotatef(-112, 1, 0, 0);
        expected = times(expected, rotation(-112, 1, 0, 0));
        Matrices.glRotatef(90, 0, 0, 1);
        expected = times(expected, rotation(90, 0, 0, 1));
        Matrices.glRotatef(23, 1, -2, 3.5f); // An axis that is neither aligned nor normalized.
        expected = times(expected, rotation(23, 1, -2, 3.5));
        Matrices.glRotatef(180, 0, -1, 0);
        expected = times(expected, rotation(180, 0, -1, 0));
        Matrices.glScalef(-1, .0625f, 3);
        expected = times(expected, scaling(-1, .0625, 3));
        Matrices.glTranslated(8.5, -3.25, .001);
        expected = times(expected, translation(8.5, -3.25, .001));
        Matrices.glScaled(1.5, 1.5, -2);
        expected = times(expected, scaling(1.5, 1.5, -2));
        Matrices.glRotated(61, 0, 0, -1);
        expected = times(expected, rotation(61, 0, 0, -1));
        matches(expected, modelView(), "composed model view");

        // An axis too short to normalize leaves the matrix alone.
        float[] before = modelView();
        Matrices.glRotatef(45, 0, 0, 0);
        require(java.util.Arrays.equals(before, modelView()), "rotation about a zero axis");

        // A quarter turn about each axis sends the other two onto each other.
        Matrices.glLoadIdentity();
        Matrices.glRotatef(90, 0, 0, 1);
        m = modelView();
        near(0, m[0], "z turn");
        near(1, m[1], "z turn");
        near(-1, m[4], "z turn");
        near(0, m[5], "z turn");
        near(1, m[10], "z turn");

        double[] general = {.5, 2, -1, 0, 3, .25, 1, 0, -2, 1, 4, 0, 7, -8, 9, 1};
        Matrices.glLoadMatrix(floats(general));
        matches(general, modelView(), "load matrix");
        Matrices.glMultMatrix(floats(rotation(40, 1, 1, 0)));
        matches(times(general, rotation(40, 1, 1, 0)), modelView(), "mult matrix");
        Matrices.glLoadMatrix(doubles(general));
        matches(general, modelView(), "load double matrix");
        Matrices.glMultMatrix(doubles(translation(1, 2, 3)));
        matches(times(general, translation(1, 2, 3)), modelView(), "mult double matrix");
        // The buffer's position and limit are the caller's.
        FloatBuffer padded = floats(new float[20]);
        for (int i = 0; i < 16; ++i) padded.put(i + 3, (float) general[i]);
        padded.position(3);
        Matrices.glLoadMatrix(padded);
        matches(general, modelView(), "load matrix from an offset");
        same(3, padded.position(), "buffer position after load");
        // Multiplying by the identity keeps every element bit for bit.
        before = modelView();
        Matrices.glMultMatrix(floats(identity()));
        require(java.util.Arrays.equals(before, modelView()), "mult by identity");

        Matrices.glMatrixMode(PROJECTION);
        same(PROJECTION, Matrices.matrixMode(), "matrix mode");
        Matrices.glLoadIdentity();
        Matrices.glOrtho(0, 854, 480, 0, 1000, 3000);
        matches(orthographic(0, 854, 480, 0, 1000, 3000), projection(), "ortho");
        before = projection();
        Matrices.glOrtho(1, 1, 0, 1, 0, 1); // GL_INVALID_VALUE
        Matrices.glFrustum(-1, 1, -1, 1, 0, 10); // GL_INVALID_VALUE
        Matrices.glFrustum(-1, 1, -1, 1, 5, 5); // GL_INVALID_VALUE
        require(java.util.Arrays.equals(before, projection()), "invalid projections");
        Matrices.glLoadIdentity();
        Matrices.glFrustum(-.1, .2, -.05, .07, .05, 512);
        matches(frustum(-.1, .2, -.05, .07, .05, 512), projection(), "frustum");
        Matrices.glLoadIdentity();
        Matrices.gluPerspective(70, 854f / 480, .05f, 256 * 1.4142135f);
        matches(perspective(70, 854.0 / 480, .05, 256 * 1.4142135), projection(), "perspective");
        Matrices.glTranslatef(.1f, 0, 0);
        matches(times(perspective(70, 854.0 / 480, .05, 256 * 1.4142135), translation(.1, 0, 0)), projection(),
                "perspective then translate");
        before = projection();
        Matrices.gluPerspective(70, 0, .05f, 100);
        Matrices.gluPerspective(70, 1, 5, 5);
        Matrices.gluPerspective(0, 1, 1, 5);
        require(java.util.Arrays.equals(before, projection()), "degenerate perspective");
        // The model-view stack was not the target of any of that.
        matches(general, modelView(), "model view while projecting");
    }

    private static void stacks() {
        Shadow.headless();
        int first = Matrices.modelViewStamp();
        Matrices.glPushMatrix();
        same(2, Matrices.depth(MODELVIEW), "depth after push");
        same(first, Matrices.modelViewStamp(), "a push keeps the stamp of the copy");
        Matrices.glTranslatef(1, 0, 0);
        int moved = Matrices.modelViewStamp();
        require(moved != first, "a change takes a fresh stamp");
        Matrices.glTranslatef(1, 0, 0);
        int again = Matrices.modelViewStamp();
        require(again != moved && again != first, "every change takes a fresh stamp");
        Matrices.glPushMatrix();
        Matrices.glLoadIdentity();
        require(Matrices.modelViewStamp() != again, "load identity takes a fresh stamp");
        Matrices.glPopMatrix();
        same(again, Matrices.modelViewStamp(), "a pop returns to the stamp below");
        require(modelView()[12] == 2, "a pop returns to the matrix below");
        Matrices.glPopMatrix();
        same(first, Matrices.modelViewStamp(), "the first stamp survives");
        matches(identity(), modelView(), "the first matrix survives");
        same(1, Matrices.depth(MODELVIEW), "depth after pops");

        // Stamps never repeat: a matrix restored by value is still a new one.
        Set<Integer> seen = new HashSet<>();
        int last = Matrices.modelViewStamp();
        seen.add(last);
        for (int i = 0; i < 100; ++i) {
            switch (i % 5) {
                case 0: Matrices.glTranslatef(i, 0, 0); break;
                case 1: Matrices.glScalef(2, 2, 2); break;
                case 2: Matrices.glRotatef(i, 0, 1, 0); break;
                case 3: Matrices.glMultMatrix(floats(translation(1, 1, 1))); break;
                default: Matrices.glLoadIdentity();
            }
            int stamp = Matrices.modelViewStamp();
            require(stamp > last && seen.add(stamp), "monotonic stamps");
            last = stamp;
        }

        // Each stack has its own depth, and a full or empty one ignores the call.
        int[][] limits = {{MODELVIEW, 32}, {PROJECTION, 8}, {TEXTURE, 8}};
        for (int[] limit : limits) {
            Shadow.headless();
            Matrices.glMatrixMode(limit[0]);
            for (int level = 1; level < limit[1]; ++level) {
                Matrices.glPushMatrix();
                Matrices.glTranslatef(1, 0, 0);
                same(level + 1, Matrices.depth(limit[0]), "depth while pushing");
            }
            float[] top = current(limit[0]);
            require(top[12] == limit[1] - 1, "deepest matrix");
            for (int extra = 0; extra < 3; ++extra) Matrices.glPushMatrix();
            same(limit[1], Matrices.depth(limit[0]), "overflow ignored");
            require(java.util.Arrays.equals(top, current(limit[0])), "overflow keeps the matrix");
            for (int level = limit[1] - 1; level >= 1; --level) {
                Matrices.glPopMatrix();
                same(level, Matrices.depth(limit[0]), "depth while popping");
                require(current(limit[0])[12] == level - 1, "matrix while popping");
            }
            Matrices.glTranslatef(0, 5, 0);
            top = current(limit[0]);
            for (int extra = 0; extra < 3; ++extra) Matrices.glPopMatrix();
            same(1, Matrices.depth(limit[0]), "underflow ignored");
            require(java.util.Arrays.equals(top, current(limit[0])), "underflow keeps the matrix");
        }
        same(32, Matrices.MODELVIEW_DEPTH, "model-view depth");
        same(8, Matrices.PROJECTION_DEPTH, "projection depth");
        same(8, Matrices.TEXTURE_DEPTH, "texture depth");

        // The texture matrix belongs to the active unit.
        Shadow.headless();
        Matrices.glMatrixMode(TEXTURE);
        Matrices.glActiveTexture(TEXTURE1);
        same(1, Matrices.activeTexture(), "active texture");
        Matrices.glScalef(1 / 256f, 1 / 256f, 1 / 256f);
        Matrices.glTranslatef(8, 8, 8);
        Matrices.glActiveTextureARB(TEXTURE0);
        same(0, Matrices.activeTexture(), "active texture");
        Matrices.glTranslatef(.5f, 0, 0);
        matches(times(scaling(1 / 256.0, 1 / 256.0, 1 / 256.0), translation(8, 8, 8)), texture(1), "lightmap matrix");
        matches(translation(.5, 0, 0), texture(0), "unit 0 texture matrix");
        matches(identity(), modelView(), "model view under texture mode");
        // A third unit's matrix lives only in OpenGL. Nothing here may move.
        Matrices.glActiveTexture(TEXTURE0 + 2);
        int stamp0 = Matrices.textureStamp(0), stamp1 = Matrices.textureStamp(1);
        Matrices.glPushMatrix();
        Matrices.glLoadIdentity();
        Matrices.glTranslatef(1, 2, 3);
        Matrices.glMultMatrix(floats(scaling(2, 2, 2)));
        Matrices.glPopMatrix();
        require(Matrices.textureStamp(0) == stamp0 && Matrices.textureStamp(1) == stamp1, "foreign unit");
        Matrices.glMatrixMode(MODELVIEW);
        Matrices.glActiveTexture(TEXTURE0);
        Matrices.glTranslatef(1, 0, 0);
        require(modelView()[12] == 1 && Matrices.textureStamp(0) == stamp0, "back to model view");
    }

    private static float[] current(int mode) {
        return mode == MODELVIEW ? modelView() : mode == PROJECTION ? projection() : texture(Matrices.activeTexture());
    }

    /** OpenGL's side of one matrix stack. */
    private static final class Remote implements Matrices.Sink {
        final List<float[]> levels = new ArrayList<>();
        final int limit;
        int calls;

        Remote(int limit) {
            this.limit = limit;
            float[] first = new float[16];
            first[0] = first[5] = first[10] = first[15] = 1;
            levels.add(first);
        }

        @Override public void push() {
            ++calls;
            if (levels.size() >= limit) throw new AssertionError("Replay overflows OpenGL's stack");
            levels.add(levels.get(levels.size() - 1).clone());
        }

        @Override public void pop() {
            ++calls;
            if (levels.size() == 1) throw new AssertionError("Replay underflows OpenGL's stack");
            levels.remove(levels.size() - 1);
        }

        @Override public void load(float[] m, int at) {
            ++calls;
            System.arraycopy(m, at, levels.get(levels.size() - 1), 0, 16);
        }
    }

    private static void agrees(Matrices.Stack stack, Remote remote, String what) {
        same(stack.top + 1, remote.levels.size(), what + " depth");
        for (int level = 0; level <= stack.top; ++level)
            for (int i = 0; i < 16; ++i)
                if (stack.m[level * 16 + i] != remote.levels.get(level)[i])
                    throw new AssertionError(what + " level " + level + " element " + i);
        ++checks;
    }

    /**
     * While OpenGL calls are deferred the stacks run ahead of it. The
     * catch-up must rebuild every level, not just the current one: the game
     * pops back to them later.
     */
    private static void replay() {
        Shadow.headless();
        Matrices.Stack stack = Matrices.modelView;
        Remote remote = new Remote(32);
        stack.replay(remote);
        same(0, remote.calls, "nothing to replay at the start");
        Matrices.glTranslatef(1, 2, 3);
        stack.replay(remote);
        same(1, remote.calls, "one load for one changed level");
        agrees(stack, remote, "after a change");
        stack.replay(remote);
        same(1, remote.calls, "nothing to replay twice");
        // A push and pop pair that changes nothing costs nothing.
        Matrices.glPushMatrix();
        Matrices.glRotatef(30, 0, 1, 0);
        Matrices.glPopMatrix();
        stack.replay(remote);
        same(1, remote.calls, "balanced work never reaches OpenGL");
        // A plain push needs no load: OpenGL copies the level itself.
        Matrices.glPushMatrix();
        stack.replay(remote);
        same(2, remote.calls, "a push is one call");
        agrees(stack, remote, "after a push");
        // Popping to a level changed while OpenGL was deeper.
        Matrices.glPopMatrix();
        Matrices.glScalef(2, 2, 2);
        Matrices.glPushMatrix();
        Matrices.glPushMatrix();
        Matrices.glTranslatef(0, 1, 0);
        stack.replay(remote);
        agrees(stack, remote, "after rewriting a lower level");

        Random random = new Random(189);
        for (int round = 0; round < 400; ++round) {
            int steps = 1 + random.nextInt(12);
            for (int step = 0; step < steps; ++step) {
                switch (random.nextInt(8)) {
                    case 0: case 1: Matrices.glPushMatrix(); break;
                    case 2: case 3: Matrices.glPopMatrix(); break;
                    case 4: Matrices.glTranslatef(random.nextInt(9) - 4, random.nextInt(3), 1); break;
                    case 5: Matrices.glScalef(1 + random.nextInt(2), 1, 1); break;
                    case 6: Matrices.glLoadIdentity(); break;
                    default: Matrices.glRotatef(90 * random.nextInt(4), 0, 1, 0);
                }
            }
            stack.replay(remote);
            agrees(stack, remote, "random round " + round);
        }
        // Every stack keeps its own record.
        Remote projection = new Remote(8), lightmap = new Remote(8);
        Matrices.glMatrixMode(PROJECTION);
        Matrices.glPushMatrix();
        Matrices.glOrtho(0, 1, 0, 1, -1, 1);
        Matrices.glMatrixMode(TEXTURE);
        Matrices.glActiveTexture(TEXTURE1);
        Matrices.glScalef(.5f, .5f, .5f);
        Matrices.projection.replay(projection);
        Matrices.texture[1].replay(lightmap);
        agrees(Matrices.projection, projection, "projection");
        agrees(Matrices.texture[1], lightmap, "lightmap");
        same(2, projection.calls, "projection calls");
        same(1, lightmap.calls, "lightmap calls");
    }

    // ---- Shadow ----

    private static ByteBuffer block() { return Shadow.buffer(); }

    private static void floatsAt(int at, String what, float... expected) {
        for (int i = 0; i < expected.length; ++i)
            near(expected[i], block().getFloat(at + i * 4), what + "[" + i + "]");
    }

    private static void intsAt(int at, String what, int... expected) {
        for (int i = 0; i < expected.length; ++i) same(expected[i], block().getInt(at + i * 4), what + "[" + i + "]");
    }

    private static void layout() {
        // The native renderer reads these offsets. Changing one is an ABI break.
        int[][] offsets = {
                {Shadow.MAGIC, 0}, {Shadow.SIZE, 4}, {Shadow.VALID, 8}, {Shadow.ENABLE, 12},
                {Shadow.ALPHA_FUNC, 16}, {Shadow.ALPHA_REF, 20}, {Shadow.DEPTH_FUNC, 24}, {Shadow.DEPTH_MASK, 28},
                {Shadow.CULL_MODE, 32}, {Shadow.FRONT_FACE, 36}, {Shadow.COLOR_MASK, 40}, {Shadow.BLEND_SRC, 44},
                {Shadow.BLEND_DST, 48}, {Shadow.BLEND_SRC_A, 52}, {Shadow.BLEND_DST_A, 56},
                {Shadow.POLYGON_OFFSET_FACTOR, 60}, {Shadow.POLYGON_OFFSET_UNITS, 64}, {Shadow.LINE_WIDTH, 68},
                {Shadow.COLOR, 72}, {Shadow.NORMAL, 88}, {Shadow.LIGHT_TEX_COORD, 100}, {Shadow.FOG_MODE, 108},
                {Shadow.FOG_COLOR, 112}, {Shadow.FOG_PARAMS, 128}, {Shadow.AMBIENT, 144}, {Shadow.LIGHT0, 160},
                {Shadow.LIGHT1, 176}, {Shadow.TEX_ENV_MODE, 192}, {Shadow.TEX_ENV_COLOR, 196},
                {Shadow.BOUND_TEX0, 212}, {Shadow.BOUND_TEX1, 216}, {Shadow.VIEWPORT, 220}, {Shadow.SCISSOR, 236},
                {Shadow.MODEL_VIEW, 252}, {Shadow.PROJECTION, 316}, {Shadow.TEX_MATRIX0, 380},
                {Shadow.TEX_MATRIX1, 444}, {Shadow.MODEL_VIEW_STAMP, 508}, {Shadow.PROJECTION_STAMP, 512},
                {Shadow.TEX_MATRIX0_STAMP, 516}, {Shadow.TEX_MATRIX1_STAMP, 520}, {Shadow.MATRIX_MODE, 524},
                {Shadow.ACTIVE_TEXTURE, 528}, {Shadow.TEX_ENV_COMBINE_RGB, 532}, {Shadow.SHADE_MODEL, 536},
                {Shadow.LOGIC_OP, 540}, {Shadow.COLOR_MATERIAL_FACE, 544}, {Shadow.COLOR_MATERIAL_MODE, 548},
                {Shadow.TEXGEN_MODE, 552}, {Shadow.TEXGEN_PLANE, 568}, {Shadow.STATE_BYTES, 632}};
        for (int[] offset : offsets) same(offset[1], offset[0], "state block offset");
        int[][] bits = {
                {Shadow.ENABLE_CULL_FACE, 0}, {Shadow.ENABLE_TEXTURE0, 1}, {Shadow.ENABLE_TEXTURE1, 2},
                {Shadow.ENABLE_LIGHTING, 3}, {Shadow.ENABLE_LIGHT0, 4}, {Shadow.ENABLE_LIGHT1, 5},
                {Shadow.ENABLE_ALPHA_TEST, 6}, {Shadow.ENABLE_DEPTH_TEST, 7}, {Shadow.ENABLE_BLEND, 8},
                {Shadow.ENABLE_FOG, 9}, {Shadow.ENABLE_COLOR_MATERIAL, 10}, {Shadow.ENABLE_RESCALE_NORMAL, 11},
                {Shadow.ENABLE_NORMALIZE, 12}, {Shadow.ENABLE_POLYGON_OFFSET_FILL, 13},
                {Shadow.ENABLE_SCISSOR_TEST, 14}, {Shadow.ENABLE_TEX_GEN_S, 15}, {Shadow.ENABLE_TEX_GEN_T, 16},
                {Shadow.ENABLE_TEX_GEN_R, 17}, {Shadow.ENABLE_TEX_GEN_Q, 18}, {Shadow.ENABLE_COLOR_LOGIC_OP, 19}};
        for (int[] bit : bits) same(1 << bit[1], bit[0], "enable bit");
        same(1, Shadow.VALID_LIVE, "valid bit");
        same(2, Shadow.VALID_COLOR, "valid bit");
        same(4, Shadow.VALID_NORMAL, "valid bit");
        same(8, Shadow.VALID_LIGHT_COORD, "valid bit");
        same(16, Shadow.VALID_TEXGEN, "valid bit");

        Shadow.headless();
        ByteBuffer state = block();
        require(state.isDirect() && state.order() == ByteOrder.nativeOrder(), "direct native-order block");
        same(Shadow.STATE_BYTES, state.capacity(), "block size");
        require(state == Shadow.buffer(), "one block for the life of the process");
        same(0x4e545332, state.getInt(Shadow.MAGIC), "magic");
        same(Shadow.STATE_BYTES, state.getInt(Shadow.SIZE), "recorded size");
        same(Shadow.shadowTexGen() ? 31 : 15, state.getInt(Shadow.VALID), "everything valid at the start");
        // OpenGL's initial state.
        same(0, state.getInt(Shadow.ENABLE), "initial enables");
        same(0x0207, state.getInt(Shadow.ALPHA_FUNC), "initial alpha func");
        same(0x0201, state.getInt(Shadow.DEPTH_FUNC), "initial depth func");
        same(1, state.getInt(Shadow.DEPTH_MASK), "initial depth mask");
        same(0x0405, state.getInt(Shadow.CULL_MODE), "initial cull mode");
        same(0x0901, state.getInt(Shadow.FRONT_FACE), "initial front face");
        same(15, state.getInt(Shadow.COLOR_MASK), "initial color mask");
        intsAt(Shadow.BLEND_SRC, "initial blend", 1, 0, 1, 0);
        floatsAt(Shadow.LINE_WIDTH, "initial line width", 1);
        floatsAt(Shadow.COLOR, "initial color", 1, 1, 1, 1);
        floatsAt(Shadow.NORMAL, "initial normal", 0, 0, 1);
        floatsAt(Shadow.LIGHT_TEX_COORD, "initial light coordinate", 0, 0);
        same(0x0800, state.getInt(Shadow.FOG_MODE), "initial fog mode");
        floatsAt(Shadow.FOG_PARAMS, "initial fog", 0, 1, 1, 0);
        floatsAt(Shadow.AMBIENT, "initial ambient", .2f, .2f, .2f, 1);
        floatsAt(Shadow.LIGHT0, "initial light 0", 0, 0, 1, 1);
        floatsAt(Shadow.LIGHT1, "initial light 1", 0, 0, 1, 0);
        same(0x2100, state.getInt(Shadow.TEX_ENV_MODE), "initial env mode");
        same(0x1d01, state.getInt(Shadow.SHADE_MODEL), "initial shade model");
        intsAt(Shadow.TEXGEN_MODE, "initial texgen modes", 0x2400, 0x2400, 0x2400, 0x2400);
        floatsAt(Shadow.TEXGEN_PLANE, "initial texgen S plane", 1, 0, 0, 0);
        floatsAt(Shadow.TEXGEN_PLANE + 16, "initial texgen T plane", 0, 1, 0, 0);
        floatsAt(Shadow.TEXGEN_PLANE + 32, "initial texgen R plane", 0, 0, 0, 0);
        floatsAt(Shadow.TEXGEN_PLANE + 48, "initial texgen Q plane", 0, 0, 0, 0);
    }

    private static void texGen() {
        Shadow.headless();
        ByteBuffer state = block();

        // End portal setup: S/T/R OBJECT_LINEAR, Q EYE_LINEAR under translated modelview.
        Matrices.glLoadIdentity();
        Matrices.glTranslatef(12.5f, -4.25f, 7.75f);
        Shadow.glTexGeni(0x2000, 0x2500, 0x2401);
        Shadow.glTexGeni(0x2001, 0x2500, 0x2401);
        Shadow.glTexGeni(0x2002, 0x2500, 0x2401);
        Shadow.glTexGeni(0x2003, 0x2500, 0x2400);
        Shadow.glTexGen(0x2000, 0x2501, floats(1, 0, 0, 0));
        Shadow.glTexGen(0x2001, 0x2501, floats(0, 0, 1, 0));
        Shadow.glTexGen(0x2002, 0x2501, floats(0, 0, 0, 1));
        Shadow.glTexGen(0x2003, 0x2502, floats(0, 1, 0, 0));

        intsAt(Shadow.TEXGEN_MODE, "end portal texgen modes", 0x2401, 0x2401, 0x2401, 0x2400);
        same(0x02010101, Shadow.packTexGenModes(), "packed end portal texgen modes");
        floatsAt(Shadow.TEXGEN_PLANE, "S object plane", 1, 0, 0, 0);
        floatsAt(Shadow.TEXGEN_PLANE + 16, "T object plane", 0, 0, 1, 0);
        floatsAt(Shadow.TEXGEN_PLANE + 32, "R object plane", 0, 0, 0, 1);
        // Under T(12.5, -4.25, 7.75), p_eye = (0,1,0,0) * T^{-1} = (0, 1, 0, +4.25).
        floatsAt(Shadow.TEXGEN_PLANE + 48, "Q eye plane under translation", 0, 1, 0, 4.25f);

        // General composed modelview (translate + rotate + non-uniform scale):
        // Verify dot(p_eye, M * v) == dot(p, v) for arbitrary vectors v.
        Matrices.glLoadIdentity();
        Matrices.glTranslatef(3.5f, -7.25f, 11.0f);
        Matrices.glRotatef(37.5f, 1f, -2f, 0.5f);
        Matrices.glScalef(2.0f, 0.5f, -1.5f);
        float[] p = {0.75f, -1.25f, 2.5f, -0.5f};
        Shadow.glTexGen(0x2003, 0x2502, floats(p[0], p[1], p[2], p[3]));
        float[] mv = modelView();
        float pe0 = state.getFloat(Shadow.TEXGEN_PLANE + 48);
        float pe1 = state.getFloat(Shadow.TEXGEN_PLANE + 52);
        float pe2 = state.getFloat(Shadow.TEXGEN_PLANE + 56);
        float pe3 = state.getFloat(Shadow.TEXGEN_PLANE + 60);
        float[][] verts = {{0, 0, 0, 1}, {1, 2, 3, 1}, {-5.5f, 4.25f, -1.75f, 1}, {10, -20, 30, 1}};
        for (float[] v : verts) {
            double vx = mv[0] * v[0] + mv[4] * v[1] + mv[8] * v[2] + mv[12] * v[3];
            double vy = mv[1] * v[0] + mv[5] * v[1] + mv[9] * v[2] + mv[13] * v[3];
            double vz = mv[2] * v[0] + mv[6] * v[1] + mv[10] * v[2] + mv[14] * v[3];
            double vw = mv[3] * v[0] + mv[7] * v[1] + mv[11] * v[2] + mv[15] * v[3];
            double lhs = pe0 * vx + pe1 * vy + pe2 * vz + pe3 * vw;
            double rhs = p[0] * v[0] + p[1] * v[1] + p[2] * v[2] + p[3] * v[3];
            near(rhs, (float) lhs, "dot(p_eye, M*v) == dot(p, v)");
        }

        // Switching mode swaps active plane in block without losing the other plane.
        Shadow.glTexGen(0x2003, 0x2501, floats(4, 5, 6, 7));
        floatsAt(Shadow.TEXGEN_PLANE + 48, "Q still eye plane while mode=EYE_LINEAR", pe0, pe1, pe2, pe3);
        Shadow.glTexGeni(0x2003, 0x2500, 0x2401);
        floatsAt(Shadow.TEXGEN_PLANE + 48, "Q switched to object plane", 4, 5, 6, 7);
        Shadow.glTexGeni(0x2003, 0x2500, 0x2400);
        floatsAt(Shadow.TEXGEN_PLANE + 48, "Q restored eye plane", pe0, pe1, pe2, pe3);

        // GL_LIGHTING_BIT push/pop must NOT clobber texgen state.
        Shadow.glPushAttrib(0x40);
        Shadow.glTexGeni(0x2000, 0x2500, 0x2400);
        Shadow.glPopAttrib();
        same(0x2400, state.getInt(Shadow.TEXGEN_MODE), "LIGHTING_BIT pop preserves texgen mode");

        // GL_TEXTURE_BIT push/pop saves and restores texgen modes and planes.
        Shadow.glTexGeni(0x2000, 0x2500, 0x2401);
        Shadow.glTexGen(0x2000, 0x2501, floats(1, 2, 3, 4));
        Shadow.glPushAttrib(0x40000);
        Shadow.glTexGeni(0x2000, 0x2500, 0x2400);
        Shadow.glTexGen(0x2000, 0x2501, floats(9, 9, 9, 9));
        Shadow.glTexGen(0x2003, 0x2502, floats(0, 0, 0, 1));
        Shadow.glPopAttrib();
        same(0x2401, state.getInt(Shadow.TEXGEN_MODE), "TEXTURE_BIT restores S mode");
        floatsAt(Shadow.TEXGEN_PLANE, "TEXTURE_BIT restores S object plane", 1, 2, 3, 4);
        floatsAt(Shadow.TEXGEN_PLANE + 48, "TEXTURE_BIT restores Q eye plane", pe0, pe1, pe2, pe3);
    }

    private static void packing() {
        Shadow.headless();
        ByteBuffer state = block();

        Shadow.glEnable(0x0b44);
        Shadow.glEnable(0x0b71);
        Shadow.glEnable(0x0be2);
        same(Shadow.ENABLE_CULL_FACE | Shadow.ENABLE_DEPTH_TEST | Shadow.ENABLE_BLEND, state.getInt(Shadow.ENABLE),
                "enable bits");
        require(Shadow.glIsEnabled(0x0b44) && !Shadow.glIsEnabled(0x0b50), "glIsEnabled");
        require(Shadow.enabled(Shadow.ENABLE_CULL_FACE | Shadow.ENABLE_BLEND)
                && !Shadow.enabled(Shadow.ENABLE_CULL_FACE | Shadow.ENABLE_FOG), "enabled");
        Shadow.glDisable(0x0b44);
        Shadow.glDisable(0x0b44);
        same(Shadow.ENABLE_DEPTH_TEST | Shadow.ENABLE_BLEND, state.getInt(Shadow.ENABLE), "disable");
        int[][] caps = {{0x0b50, Shadow.ENABLE_LIGHTING}, {0x4000, Shadow.ENABLE_LIGHT0}, {0x4001, Shadow.ENABLE_LIGHT1},
                {0x0bc0, Shadow.ENABLE_ALPHA_TEST}, {0x0b60, Shadow.ENABLE_FOG}, {0x0b57, Shadow.ENABLE_COLOR_MATERIAL},
                {0x803a, Shadow.ENABLE_RESCALE_NORMAL}, {0x0ba1, Shadow.ENABLE_NORMALIZE},
                {0x8037, Shadow.ENABLE_POLYGON_OFFSET_FILL}, {0x0c11, Shadow.ENABLE_SCISSOR_TEST},
                {0x0bf2, Shadow.ENABLE_COLOR_LOGIC_OP}, {0x0c60, Shadow.ENABLE_TEX_GEN_S},
                {0x0c61, Shadow.ENABLE_TEX_GEN_T}, {0x0c62, Shadow.ENABLE_TEX_GEN_R}, {0x0c63, Shadow.ENABLE_TEX_GEN_Q}};
        for (int[] cap : caps) {
            int was = state.getInt(Shadow.ENABLE);
            Shadow.glEnable(cap[0]);
            same(was | cap[1], state.getInt(Shadow.ENABLE), "capability 0x" + Integer.toHexString(cap[0]));
            Shadow.glDisable(cap[0]);
            same(was, state.getInt(Shadow.ENABLE), "capability 0x" + Integer.toHexString(cap[0]));
        }
        // GL_TEXTURE_2D is per unit. A capability outside the block sets no bit.
        int was = state.getInt(Shadow.ENABLE);
        Shadow.glEnable(0x0de1);
        Matrices.glActiveTexture(TEXTURE1);
        require(!Shadow.glIsEnabled(0x0de1), "unit 1 texturing starts off");
        Shadow.glEnable(0x0de1);
        Shadow.glEnable(0x0c60); // Texture generation is tracked for unit 0 only.
        Matrices.glActiveTexture(TEXTURE0);
        same(was | Shadow.ENABLE_TEXTURE0 | Shadow.ENABLE_TEXTURE1, state.getInt(Shadow.ENABLE), "texture units");
        Shadow.glDisable(0x0de1);
        same(was | Shadow.ENABLE_TEXTURE1, state.getInt(Shadow.ENABLE), "unit 0 off");
        Shadow.glEnable(0x0b90); // GL_STENCIL_TEST
        same(was | Shadow.ENABLE_TEXTURE1, state.getInt(Shadow.ENABLE), "unshadowed capability");

        Shadow.glAlphaFunc(0x0204, .1f);
        same(0x0204, state.getInt(Shadow.ALPHA_FUNC), "alpha func");
        floatsAt(Shadow.ALPHA_REF, "alpha ref", .1f);
        Shadow.glAlphaFunc(0x0206, 7); // OpenGL clamps the reference.
        floatsAt(Shadow.ALPHA_REF, "clamped alpha ref", 1);
        Shadow.glAlphaFunc(0x1234, .5f); // GL_INVALID_ENUM
        same(0x0206, state.getInt(Shadow.ALPHA_FUNC), "invalid alpha func");
        Shadow.glDepthFunc(0x0203);
        Shadow.glDepthMask(false);
        intsAt(Shadow.DEPTH_FUNC, "depth", 0x0203, 0);
        Shadow.glDepthMask(true);
        same(1, state.getInt(Shadow.DEPTH_MASK), "depth mask");
        Shadow.glCullFace(0x0404);
        Shadow.glFrontFace(0x0900);
        intsAt(Shadow.CULL_MODE, "cull", 0x0404, 0x0900);
        Shadow.glColorMask(true, false, true, false);
        same(5, state.getInt(Shadow.COLOR_MASK), "color mask");
        Shadow.glColorMask(false, true, false, true);
        same(10, state.getInt(Shadow.COLOR_MASK), "color mask");
        Shadow.glBlendFunc(0x0302, 0x0303);
        intsAt(Shadow.BLEND_SRC, "blend", 0x0302, 0x0303, 0x0302, 0x0303);
        Shadow.glBlendFuncSeparate(0x0302, 0x0303, 1, 0);
        intsAt(Shadow.BLEND_SRC, "separate blend", 0x0302, 0x0303, 1, 0);
        Shadow.glBlendFuncSeparateEXT(0x0306, 0, 0x0304, 0x0305);
        intsAt(Shadow.BLEND_SRC, "EXT separate blend", 0x0306, 0, 0x0304, 0x0305);
        Shadow.glPolygonOffset(-3, -3.5f);
        floatsAt(Shadow.POLYGON_OFFSET_FACTOR, "polygon offset", -3, -3.5f);
        Shadow.glLineWidth(2.5f);
        floatsAt(Shadow.LINE_WIDTH, "line width", 2.5f);
        Shadow.glShadeModel(0x1d00);
        Shadow.glLogicOp(0x150e);
        Shadow.glColorMaterial(0x0404, 0x1200);
        intsAt(Shadow.SHADE_MODEL, "shade model, logic op, color material", 0x1d00, 0x150e, 0x0404, 0x1200);
        Shadow.glViewport(1, 2, 854, 480);
        Shadow.glScissor(3, 4, 100, 50);
        intsAt(Shadow.VIEWPORT, "viewport", 1, 2, 854, 480);
        intsAt(Shadow.SCISSOR, "scissor", 3, 4, 100, 50);
        Shadow.glViewport(0, 0, -1, 5); // GL_INVALID_VALUE
        Shadow.glScissor(0, 0, 5, -1);
        intsAt(Shadow.VIEWPORT, "invalid viewport", 1, 2, 854, 480);
        intsAt(Shadow.SCISSOR, "invalid scissor", 3, 4, 100, 50);
        IntBuffer viewport = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asIntBuffer();
        Shadow.glGetInteger(0x0ba2, viewport);
        require(viewport.get(0) == 1 && viewport.get(1) == 2 && viewport.get(2) == 854 && viewport.get(3) == 480
                && viewport.position() == 0, "viewport query");

        Shadow.glColor4f(.25f, .5f, .75f, .125f);
        floatsAt(Shadow.COLOR, "color", .25f, .5f, .75f, .125f);
        Shadow.glColor3f(.1f, .2f, .3f);
        floatsAt(Shadow.COLOR, "color3f", .1f, .2f, .3f, 1);
        Shadow.glColor4d(.5, .25, 1, 0);
        floatsAt(Shadow.COLOR, "color4d", .5f, .25f, 1, 0);
        Shadow.glColor3d(0, 1, .5);
        floatsAt(Shadow.COLOR, "color3d", 0, 1, .5f, 1);
        Shadow.glColor4ub((byte) 255, (byte) 0, (byte) 51, (byte) 128);
        floatsAt(Shadow.COLOR, "color4ub", 1, 0, .2f, 128 / 255f);
        Shadow.glColor3ub((byte) 102, (byte) -1, (byte) 0);
        floatsAt(Shadow.COLOR, "color3ub", .4f, 1, 0, 1);
        FloatBuffer color = floats(new float[16]);
        Shadow.currentColor(color);
        require(color.get(0) == .4f && color.get(1) == 1 && color.get(2) == 0 && color.get(3) == 1, "current color");
        Shadow.glNormal3f(0, -1, 0);
        floatsAt(Shadow.NORMAL, "normal", 0, -1, 0);
        Shadow.glMultiTexCoord2f(TEXTURE1, 240, 160);
        floatsAt(Shadow.LIGHT_TEX_COORD, "light coordinate", 240, 160);
        Shadow.glMultiTexCoord2fARB(TEXTURE1, 15, 208);
        floatsAt(Shadow.LIGHT_TEX_COORD, "ARB light coordinate", 15, 208);
        Shadow.glMultiTexCoord2f(TEXTURE0, .5f, .5f); // Only the lightmap unit's coordinate is kept.
        floatsAt(Shadow.LIGHT_TEX_COORD, "unit 0 coordinate", 15, 208);

        // A draw from arrays leaves the current attributes to OpenGL until they are set again.
        int baseValid = Shadow.VALID_LIVE | (Shadow.shadowTexGen() ? Shadow.VALID_TEXGEN : 0);
        same(baseValid | 14, state.getInt(Shadow.VALID), "valid before a draw");
        Shadow.drew();
        same(baseValid, state.getInt(Shadow.VALID), "valid after a draw");
        Shadow.glColor4f(1, 1, 1, 1);
        same(baseValid | Shadow.VALID_COLOR, state.getInt(Shadow.VALID), "color set again");
        Shadow.glNormal3f(0, 1, 0);
        Shadow.glMultiTexCoord2f(TEXTURE1, 0, 240);
        same(baseValid | 14, state.getInt(Shadow.VALID), "everything set again");

        Shadow.glFogi(0x0b65, 0x2601);
        same(0x2601, state.getInt(Shadow.FOG_MODE), "fog mode");
        Shadow.glFogf(0x0b63, 12.5f);
        Shadow.glFogf(0x0b64, 192);
        Shadow.glFogf(0x0b62, .03f);
        floatsAt(Shadow.FOG_PARAMS, "fog", 12.5f, 192, .03f, 0);
        Shadow.glFogf(0x0b62, -1); // GL_INVALID_VALUE
        floatsAt(Shadow.FOG_PARAMS, "negative density", 12.5f, 192, .03f, 0);
        Shadow.glFogi(0x0b64, 64);
        floatsAt(Shadow.FOG_PARAMS, "integer fog end", 12.5f, 64, .03f, 0);
        Shadow.glFogi(0x855a, 0x855b); // GL_FOG_DISTANCE_MODE_NV, GL_EYE_RADIAL_NV
        floatsAt(Shadow.FOG_PARAMS, "radial fog", 12.5f, 64, .03f, 1);
        Shadow.glFogi(0x855a, 0x855c);
        floatsAt(Shadow.FOG_PARAMS, "planar fog", 12.5f, 64, .03f, 0);
        Shadow.glFog(0x0b66, floats(.5f, 2, -1, 1)); // The color is clamped.
        floatsAt(Shadow.FOG_COLOR, "fog color", .5f, 1, 0, 1);
        Shadow.glFogi(0x0b65, 0x0801);
        Shadow.glFogi(0x0b65, 77); // GL_INVALID_ENUM
        same(0x0801, state.getInt(Shadow.FOG_MODE), "invalid fog mode");

        Shadow.glLightModel(0x0b53, floats(.4f, .4f, .4f, 1));
        floatsAt(Shadow.AMBIENT, "ambient", .4f, .4f, .4f, 1);
        // A light is stored in eye space, as OpenGL transforms it when it is set.
        Matrices.glMatrixMode(MODELVIEW);
        Matrices.glLoadIdentity();
        Shadow.glLight(0x4000, 0x1203, floats(0, 2, 0, 0));
        floatsAt(Shadow.LIGHT0, "normalized light direction", 0, 1, 0);
        Matrices.glRotatef(90, 0, 1, 0);
        Shadow.glLight(0x4001, 0x1203, floats(0, 0, 1, 0));
        floatsAt(Shadow.LIGHT1, "rotated light direction", 1, 0, 0);
        Matrices.glTranslatef(5, 6, 7); // A direction has w of zero, so the translation does not move it.
        Shadow.glLight(0x4001, 0x1203, floats(.2f, 1, -.7f, 0));
        double length = Math.sqrt(.2 * .2 + 1 + .7 * .7);
        floatsAt(Shadow.LIGHT1, "standard item light", (float) (-.7 / length), (float) (1 / length),
                (float) (-.2 / length));
        Matrices.glLoadIdentity();
        floatsAt(Shadow.LIGHT1, "a light does not follow later matrices", (float) (-.7 / length),
                (float) (1 / length), (float) (-.2 / length));
        Shadow.glLight(0x4000, 0x1201, floats(.6f, .6f, .6f, 1));
        Shadow.glLight(0x4001, 0x1201, floats(.3f, .6f, .6f, 1));
        near(.6f, state.getFloat(Shadow.LIGHT0 + 12), "light 0 diffuse");
        near(.3f, state.getFloat(Shadow.LIGHT1 + 12), "light 1 diffuse");
        floatsAt(Shadow.LIGHT0, "diffuse leaves the direction", 0, 1, 0);

        // Texture bindings are per unit. The environment is the lightmap unit's.
        Shadow.glBindTexture(0x0de1, 7);
        Shadow.glTexEnvi(0x2300, 0x2200, 0x0104); // Unit 0: not shadowed.
        Matrices.glActiveTexture(TEXTURE1);
        Shadow.glBindTexture(0x0de1, 9);
        same(9, Shadow.boundTexture(), "bound texture of the active unit");
        same(9, Shadow.glGetInteger(0x8069), "texture binding query");
        same(0x2100, state.getInt(Shadow.TEX_ENV_MODE), "unit 0 environment ignored");
        Shadow.glTexEnvi(0x2300, 0x2200, 0x8570);
        Shadow.glTexEnvi(0x2300, 0x8571, 0x8575);
        Shadow.glTexEnv(0x2300, 0x2201, floats(.5f, 1.5f, -2, 1));
        same(0x8570, state.getInt(Shadow.TEX_ENV_MODE), "env mode");
        same(0x8575, state.getInt(Shadow.TEX_ENV_COMBINE_RGB), "env combine");
        floatsAt(Shadow.TEX_ENV_COLOR, "env color", .5f, 1, 0, 1);
        Shadow.glTexEnvf(0x2300, 0x2200, 0x2100);
        same(0x2100, state.getInt(Shadow.TEX_ENV_MODE), "env mode as a float");
        Shadow.glBindTexture(0x0de0, 44); // GL_TEXTURE_1D
        Matrices.glActiveTexture(TEXTURE0);
        intsAt(Shadow.BOUND_TEX0, "bound textures", 7, 9);
        same(7, Shadow.boundTexture(), "bound texture of unit 0");
        same(TEXTURE0, Shadow.glGetInteger(0x84e0), "active texture query");
        same(MODELVIEW, Shadow.glGetInteger(0x0ba0), "matrix mode query");
        same(0x0404, Shadow.glGetInteger(0x0b45), "cull mode query");
        same(0x0900, Shadow.glGetInteger(0x0b46), "front face query");
        // Deleting a texture unbinds it everywhere.
        Shadow.glDeleteTextures(9);
        intsAt(Shadow.BOUND_TEX0, "after delete", 7, 0);
        IntBuffer ids = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).asIntBuffer();
        ids.put(0, 3).put(1, 7);
        Shadow.glDeleteTextures(ids);
        intsAt(Shadow.BOUND_TEX0, "after deleting several", 0, 0);

        // The matrices reach the block when it is flushed, with their stamps.
        Matrices.glLoadIdentity();
        Matrices.glTranslatef(1, 2, 3);
        Matrices.glMatrixMode(PROJECTION);
        Matrices.glOrtho(0, 2, 0, 2, -1, 1);
        Matrices.glMatrixMode(TEXTURE);
        Matrices.glActiveTexture(TEXTURE1);
        Matrices.glScalef(.25f, .25f, .25f);
        Shadow.flush();
        floatsAt(Shadow.MODEL_VIEW + 48, "flushed model view", 1, 2, 3, 1);
        floatsAt(Shadow.PROJECTION, "flushed projection", 1, 0, 0, 0);
        floatsAt(Shadow.PROJECTION + 48, "flushed projection", -1, -1, 0, 1);
        floatsAt(Shadow.TEX_MATRIX0, "flushed texture 0", 1, 0, 0, 0, 0, 1);
        floatsAt(Shadow.TEX_MATRIX1, "flushed texture 1", .25f, 0, 0, 0, 0, .25f);
        same(Matrices.modelViewStamp(), state.getInt(Shadow.MODEL_VIEW_STAMP), "model-view stamp");
        same(Matrices.projectionStamp(), state.getInt(Shadow.PROJECTION_STAMP), "projection stamp");
        same(Matrices.textureStamp(0), state.getInt(Shadow.TEX_MATRIX0_STAMP), "texture 0 stamp");
        same(Matrices.textureStamp(1), state.getInt(Shadow.TEX_MATRIX1_STAMP), "texture 1 stamp");
        same(TEXTURE, state.getInt(Shadow.MATRIX_MODE), "flushed matrix mode");
        same(1, state.getInt(Shadow.ACTIVE_TEXTURE), "flushed active unit");
        // A matrix query is answered from the same copy, into the caller's buffer.
        FloatBuffer out = floats(new float[20]);
        out.position(2);
        Shadow.glGetFloat(0x0ba6, out);
        require(out.get(2) == 1 && out.get(14) == 1 && out.get(15) == 2 && out.get(16) == 3 && out.get(17) == 1
                && out.position() == 2 && out.get(0) == 0, "model-view query");
        out.position(0);
        Shadow.glGetFloat(0x0ba7, out);
        require(out.get(12) == -1 && out.get(13) == -1 && out.get(0) == 1, "projection query");
        Shadow.glGetFloat(0x0ba8, out);
        require(out.get(0) == .25f && out.get(5) == .25f, "texture query for the active unit");
        Matrices.glActiveTexture(TEXTURE0);
        Shadow.glGetFloat(0x0ba8, out);
        require(out.get(0) == 1 && out.get(5) == 1, "texture query for unit 0");
        Matrices.glMatrixMode(MODELVIEW);
        float[] saved = new float[16];
        Matrices.modelView(saved);
        require(Matrices.sameModelView(saved), "same model view");
        Matrices.glTranslatef(0, .5f, 0);
        require(!Matrices.sameModelView(saved), "moved model view");
    }

    private static void filters() {
        Shadow.headless();
        Shadow.glBindTexture(0x0de1, 5);
        require(!Shadow.sameFilters(0x2601, 0x2600), "unknown filters");
        Shadow.filtersSet(0x2601, 0x2600);
        require(Shadow.sameFilters(0x2601, 0x2600), "repeated filters");
        require(!Shadow.sameFilters(0x2600, 0x2600) && !Shadow.sameFilters(0x2601, 0x2601), "different filters");
        Shadow.glBindTexture(0x0de1, 6);
        require(!Shadow.sameFilters(0x2601, 0x2600), "filters are per texture");
        Shadow.filtersSet(0x2703, 0x2601);
        Shadow.glBindTexture(0x0de1, 5);
        require(Shadow.sameFilters(0x2601, 0x2600), "first texture kept its filters");
        // The other unit sees the same textures.
        Matrices.glActiveTexture(TEXTURE1);
        require(!Shadow.sameFilters(0x2703, 0x2601), "nothing bound on unit 1");
        Shadow.glBindTexture(0x0de1, 6);
        require(Shadow.sameFilters(0x2703, 0x2601), "second texture on unit 1");
        // Any direct parameter call makes the record unknown again.
        Shadow.glTexParameteri(0x0de1, 0x2801, 0x2600);
        require(!Shadow.sameFilters(0x2703, 0x2601), "parameter set behind the record");
        Shadow.filtersSet(0x2703, 0x2601);
        Shadow.glTexParameterf(0x0de1, 0x84fe, 4);
        require(!Shadow.sameFilters(0x2703, 0x2601), "float parameter set behind the record");
        Matrices.glActiveTexture(TEXTURE0);
        require(Shadow.sameFilters(0x2601, 0x2600), "the other texture is untouched");
        Shadow.glTexParameteri(0x8513, 0x2801, 0x2600); // A cube map is not the 2D texture.
        require(Shadow.sameFilters(0x2601, 0x2600), "another target");
        // A deleted name may come back as a new texture with default filters.
        Shadow.glDeleteTextures(5);
        Shadow.glBindTexture(0x0de1, 5);
        require(!Shadow.sameFilters(0x2601, 0x2600), "deleted texture");
        Shadow.glBindTexture(0x0de1, 0);
        Shadow.filtersSet(0x2601, 0x2600);
        require(!Shadow.sameFilters(0x2601, 0x2600), "texture zero is never deduplicated");
    }

    private static void samplerDedupe() {
        Shadow.headless();
        Shadow.glBindTexture(0x0de1, 12);
        long dedupes = Shadow.samplerDedupes();

        // First set of all 4 tracked parameters records them without skipping.
        Shadow.glTexParameteri(0x0de1, 0x2801, 0x2601); // MIN = LINEAR
        require(!Shadow.consumeTexParamNoOp(), "first MIN_FILTER");
        Shadow.glTexParameteri(0x0de1, 0x2800, 0x2601); // MAG = LINEAR
        require(!Shadow.consumeTexParamNoOp(), "first MAG_FILTER");
        Shadow.glTexParameteri(0x0de1, 0x2802, 0x2900); // WRAP_S = CLAMP
        require(!Shadow.consumeTexParamNoOp(), "first WRAP_S");
        Shadow.glTexParameteri(0x0de1, 0x2803, 0x2900); // WRAP_T = CLAMP
        require(!Shadow.consumeTexParamNoOp(), "first WRAP_T");
        require(Shadow.sameFilters(0x2601, 0x2601), "glTexParameteri populated filters[]");

        // Exact repeat of all 4 (like EntityRenderer.enableLightmap) dedupes every call.
        Shadow.glTexParameteri(0x0de1, 0x2801, 0x2601);
        require(Shadow.consumeTexParamNoOp(), "repeat MIN_FILTER deduped");
        Shadow.glTexParameteri(0x0de1, 0x2800, 0x2601);
        require(Shadow.consumeTexParamNoOp(), "repeat MAG_FILTER deduped");
        Shadow.glTexParameteri(0x0de1, 0x2802, 0x2900);
        require(Shadow.consumeTexParamNoOp(), "repeat WRAP_S deduped");
        Shadow.glTexParameteri(0x0de1, 0x2803, 0x2900);
        require(Shadow.consumeTexParamNoOp(), "repeat WRAP_T deduped");
        same((int) (dedupes + 4), (int) Shadow.samplerDedupes(), "4 sampler dedupes counted");

        // consumeTexParamNoOp resets the flag on read.
        require(!Shadow.consumeTexParamNoOp(), "consume resets no-op flag");

        // Per-texture isolation: binding another texture does not hit tex 12's cache.
        Shadow.glBindTexture(0x0de1, 13);
        Shadow.glTexParameteri(0x0de1, 0x2802, 0x2900);
        require(!Shadow.consumeTexParamNoOp(), "tex 13 WRAP_S initially unknown");
        Shadow.glTexParameteri(0x0de1, 0x2802, 0x2900);
        require(Shadow.consumeTexParamNoOp(), "tex 13 WRAP_S repeat deduped");

        // Back to tex 12 on unit 1: still cached.
        Matrices.glActiveTexture(TEXTURE1);
        Shadow.glBindTexture(0x0de1, 12);
        Shadow.glTexParameteri(0x0de1, 0x2803, 0x2900);
        require(Shadow.consumeTexParamNoOp(), "tex 12 WRAP_T still cached on unit 1");
        Matrices.glActiveTexture(TEXTURE0);

        // Changing WRAP_S updates only WRAP_S, leaving MIN/MAG/WRAP_T cached.
        Shadow.glBindTexture(0x0de1, 12);
        Shadow.glTexParameteri(0x0de1, 0x2802, 0x812f); // CLAMP_TO_EDGE
        require(!Shadow.consumeTexParamNoOp(), "changed WRAP_S not deduped");
        Shadow.glTexParameteri(0x0de1, 0x2802, 0x812f);
        require(Shadow.consumeTexParamNoOp(), "repeat CLAMP_TO_EDGE deduped");
        Shadow.glTexParameteri(0x0de1, 0x2801, 0x2601);
        require(Shadow.consumeTexParamNoOp(), "MIN_FILTER survived WRAP_S change");

        // glDeleteTextures(int) invalidates all cached params for that ID.
        Shadow.glDeleteTextures(12);
        Shadow.glBindTexture(0x0de1, 12);
        Shadow.glTexParameteri(0x0de1, 0x2801, 0x2601);
        require(!Shadow.consumeTexParamNoOp(), "deleted tex 12 MIN_FILTER invalidated");
        Shadow.glTexParameteri(0x0de1, 0x2802, 0x812f);
        require(!Shadow.consumeTexParamNoOp(), "deleted tex 12 WRAP_S invalidated");

        // glDeleteTextures(IntBuffer) invalidates cached params.
        IntBuffer del = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).asIntBuffer();
        del.put(13).put(12).flip();
        Shadow.glDeleteTextures(del);
        Shadow.glBindTexture(0x0de1, 13);
        Shadow.glTexParameteri(0x0de1, 0x2802, 0x2900);
        require(!Shadow.consumeTexParamNoOp(), "IntBuffer-deleted tex 13 WRAP_S invalidated");

        // glPopAttrib(GL_TEXTURE_BIT) invalidates cached wraps and filters.
        Shadow.glPushAttrib(0x40000);
        Shadow.glTexParameteri(0x0de1, 0x2802, 0x2900);
        require(Shadow.consumeTexParamNoOp(), "cached before pop");
        Shadow.glPopAttrib();
        Shadow.glTexParameteri(0x0de1, 0x2802, 0x2900);
        require(!Shadow.consumeTexParamNoOp(), "glPopAttrib(TEXTURE_BIT) invalidated WRAP_S");

        // Invalid enum value, unknown pname, non-2D target, and texture 0 are never deduplicated.
        Shadow.glTexParameteri(0x0de1, 0x2801, 12345);
        require(!Shadow.consumeTexParamNoOp(), "invalid enum not deduped 1");
        Shadow.glTexParameteri(0x0de1, 0x2801, 12345);
        require(!Shadow.consumeTexParamNoOp(), "invalid enum never cached");
        Shadow.glTexParameteri(0x0de1, 0x813d, 4); // GL_TEXTURE_MAX_LEVEL
        require(!Shadow.consumeTexParamNoOp(), "untracked pname not deduped");
        Shadow.glTexParameteri(0x8513, 0x2801, 0x2601); // cube map
        require(!Shadow.consumeTexParamNoOp(), "non-2D target not deduped");
        Shadow.glBindTexture(0x0de1, 0);
        Shadow.glTexParameteri(0x0de1, 0x2801, 0x2601);
        Shadow.glTexParameteri(0x0de1, 0x2801, 0x2601);
        require(!Shadow.consumeTexParamNoOp(), "texture 0 never deduped");

        // Deferred setFilters coordinates cleanly with glTexParameteri.
        Shadow.glBindTexture(0x0de1, 20);
        Shadow.filtersSet(0x2601, 0x2601, false);
        Shadow.glTexParameteri(0x0de1, 0x2801, 0x2601);
        require(Shadow.consumeTexParamNoOp(), "deferred setFilters MIN dedupes matching glTexParameteri");
        Shadow.glTexParameteri(0x0de1, 0x2800, 0x2601);
        require(Shadow.consumeTexParamNoOp(), "deferred setFilters MAG dedupes matching glTexParameteri");
        Shadow.glTexParameteri(0x0de1, 0x2801, 0x2600);
        require(!Shadow.consumeTexParamNoOp(), "glTexParameteri overriding deferred MIN is not no-op");
        require(!Shadow.sameFilters(0x2601, 0x2601), "overridden MIN no longer matches old filters");
        require(Shadow.sameFilters(0x2600, 0x2601), "overridden MIN updated filters[]");
    }

    private static void attributes() {
        Shadow.headless();
        ByteBuffer state = block();
        for (int mask : new int[] {0x2000, 0x2040, 0x1, 0x40, 0x100, 0x800, 0x1000, 0x4000, 0x40000, 0x4100,
                0x2000 | 0x40 | 0x1000 | 0x800 | 0x1 | 0x4000 | 0x100 | 0x40000})
            require(Shadow.attribShadowed(mask), "mask 0x" + Integer.toHexString(mask) + " is restored here");
        for (int mask : new int[] {0xfffff, 0x4, 0x8, 0x80, 0x80000, 0x2000 | 0x8, -1})
            require(!Shadow.attribShadowed(mask), "mask 0x" + Integer.toHexString(mask) + " takes OpenGL's copy");
        same(8256, 0x2040, "the mask the game uses for lighting");

        // GL_ENABLE_BIT | GL_LIGHTING_BIT, as RenderHelper and the item renderer use it.
        Shadow.glEnable(0x0b50);
        Shadow.glEnable(0x4000);
        Shadow.glEnable(0x0b71);
        Shadow.glLightModel(0x0b53, floats(.4f, .4f, .4f, 1));
        Shadow.glLight(0x4000, 0x1203, floats(0, 1, 0, 0));
        Shadow.glLight(0x4000, 0x1201, floats(.6f, .6f, .6f, 1));
        Shadow.glShadeModel(0x1d00);
        Shadow.glDepthFunc(0x0203);
        int enables = state.getInt(Shadow.ENABLE);
        Shadow.glPushAttrib(0x2040);
        same(1, Shadow.attribDepth(), "attribute depth");
        Shadow.glDisable(0x0b50);
        Shadow.glDisable(0x4000);
        Shadow.glDisable(0x0b71);
        Shadow.glEnable(0x0be2);
        Shadow.glEnable(0x0de1);
        Shadow.glLightModel(0x0b53, floats(1, 1, 1, 1));
        Shadow.glLight(0x4000, 0x1203, floats(1, 0, 0, 0));
        Shadow.glLight(0x4000, 0x1201, floats(.1f, .1f, .1f, 1));
        Shadow.glShadeModel(0x1d01);
        Shadow.glColorMaterial(0x0404, 0x1200);
        Shadow.glDepthFunc(0x0207);
        Shadow.glColor4f(.5f, .5f, .5f, .5f);
        Shadow.glPopAttrib();
        same(0, Shadow.attribDepth(), "attribute depth after pop");
        same(enables, state.getInt(Shadow.ENABLE), "enables restored");
        floatsAt(Shadow.AMBIENT, "ambient restored", .4f, .4f, .4f, 1);
        floatsAt(Shadow.LIGHT0, "light restored", 0, 1, 0, .6f);
        same(0x1d00, state.getInt(Shadow.SHADE_MODEL), "shade model restored");
        intsAt(Shadow.COLOR_MATERIAL_FACE, "color material restored", 0x0408, 0x1602);
        same(0x0207, state.getInt(Shadow.DEPTH_FUNC), "depth func is outside the mask");
        floatsAt(Shadow.COLOR, "current color is outside the mask", .5f, .5f, .5f, .5f);
        // The restored light keeps its full precision for the next push.
        Shadow.glPushAttrib(0x40);
        Shadow.glLight(0x4000, 0x1203, floats(0, 0, -3, 0));
        floatsAt(Shadow.LIGHT0, "light changed", 0, 0, -1, .6f);
        Shadow.glPopAttrib();
        floatsAt(Shadow.LIGHT0, "light restored again", 0, 1, 0, .6f);

        // GL_CURRENT_BIT
        Shadow.glNormal3f(0, 1, 0);
        Shadow.glMultiTexCoord2f(TEXTURE1, 240, 240);
        Shadow.glPushAttrib(0x1);
        Shadow.glColor4f(1, 0, 0, 1);
        Shadow.glNormal3f(1, 0, 0);
        Shadow.glMultiTexCoord2f(TEXTURE1, 0, 0);
        Shadow.glEnable(0x0b60);
        Shadow.glPopAttrib();
        floatsAt(Shadow.COLOR, "color restored", .5f, .5f, .5f, .5f);
        floatsAt(Shadow.NORMAL, "normal restored", 0, 1, 0);
        floatsAt(Shadow.LIGHT_TEX_COORD, "light coordinate restored", 240, 240);
        require(Shadow.glIsEnabled(0x0b60), "an enable is outside GL_CURRENT_BIT");
        Shadow.glDisable(0x0b60);
        // Values OpenGL alone held at the push are OpenGL's again after the pop.
        Shadow.drew();
        Shadow.glPushAttrib(0x1);
        Shadow.glColor4f(0, 1, 0, 1);
        int baseValid = Shadow.VALID_LIVE | (Shadow.shadowTexGen() ? Shadow.VALID_TEXGEN : 0);
        same(baseValid | Shadow.VALID_COLOR, state.getInt(Shadow.VALID), "color known inside the push");
        Shadow.glPopAttrib();
        same(baseValid, state.getInt(Shadow.VALID), "unknown again after the pop");
        Shadow.glColor4f(1, 1, 1, 1);
        Shadow.glNormal3f(0, 0, 1);
        Shadow.glMultiTexCoord2f(TEXTURE1, 0, 0);

        // GL_DEPTH_BUFFER_BIT and GL_COLOR_BUFFER_BIT
        Shadow.glDepthFunc(0x0203);
        Shadow.glDepthMask(true);
        Shadow.glEnable(0x0b71);
        Shadow.glAlphaFunc(0x0204, .1f);
        Shadow.glBlendFuncSeparate(0x0302, 0x0303, 1, 0);
        Shadow.glColorMask(true, true, true, false);
        Shadow.glLogicOp(0x1503);
        Shadow.glDisable(0x0be2);
        Shadow.glEnable(0x0bc0);
        Shadow.glCullFace(0x0405);
        Shadow.glPushAttrib(0x4100);
        Shadow.glDepthFunc(0x0207);
        Shadow.glDepthMask(false);
        Shadow.glDisable(0x0b71);
        Shadow.glAlphaFunc(0x0207, 0);
        Shadow.glBlendFunc(1, 1);
        Shadow.glColorMask(false, false, false, false);
        Shadow.glLogicOp(0x150a);
        Shadow.glEnable(0x0be2);
        Shadow.glDisable(0x0bc0);
        Shadow.glCullFace(0x0404);
        Shadow.glEnable(0x0b44);
        Shadow.glPopAttrib();
        intsAt(Shadow.DEPTH_FUNC, "depth restored", 0x0203, 1);
        same(0x0204, state.getInt(Shadow.ALPHA_FUNC), "alpha func restored");
        floatsAt(Shadow.ALPHA_REF, "alpha ref restored", .1f);
        intsAt(Shadow.BLEND_SRC, "blend restored", 0x0302, 0x0303, 1, 0);
        same(7, state.getInt(Shadow.COLOR_MASK), "color mask restored");
        same(0x1503, state.getInt(Shadow.LOGIC_OP), "logic op restored");
        require(Shadow.glIsEnabled(0x0b71) && !Shadow.glIsEnabled(0x0be2) && Shadow.glIsEnabled(0x0bc0),
                "buffer enables restored");
        same(0x0404, state.getInt(Shadow.CULL_MODE), "cull mode is outside the mask");
        require(Shadow.glIsEnabled(0x0b44), "cull enable is outside the mask");

        // GL_VIEWPORT_BIT and GL_TRANSFORM_BIT
        Shadow.glViewport(0, 0, 854, 480);
        Matrices.glMatrixMode(MODELVIEW);
        Shadow.glEnable(0x803a);
        Shadow.glPushAttrib(0x1800);
        Shadow.glViewport(0, 0, 16, 16);
        Shadow.glScissor(1, 1, 2, 2);
        Matrices.glMatrixMode(PROJECTION);
        Matrices.glTranslatef(1, 0, 0);
        Shadow.glDisable(0x803a);
        Shadow.glEnable(0x0ba1);
        Shadow.glPopAttrib();
        intsAt(Shadow.VIEWPORT, "viewport restored", 0, 0, 854, 480);
        intsAt(Shadow.SCISSOR, "scissor is outside the mask", 1, 1, 2, 2);
        same(MODELVIEW, Matrices.matrixMode(), "matrix mode restored");
        require(Shadow.glIsEnabled(0x803a) && !Shadow.glIsEnabled(0x0ba1), "normal scaling restored");
        require(projection()[12] == 1, "the attribute stack does not hold matrices");
        Matrices.glTranslatef(0, 1, 0);
        require(modelView()[13] == 1, "calls address the restored matrix mode");

        // GL_TEXTURE_BIT
        Matrices.glActiveTexture(TEXTURE0);
        Shadow.glBindTexture(0x0de1, 11);
        Shadow.glEnable(0x0de1);
        Shadow.filtersSet(0x2600, 0x2600);
        Matrices.glActiveTexture(TEXTURE1);
        Shadow.glBindTexture(0x0de1, 12);
        Shadow.glDisable(0x0de1);
        Shadow.glTexEnvi(0x2300, 0x2200, 0x2100);
        Shadow.glPushAttrib(0x40000);
        Shadow.glBindTexture(0x0de1, 21);
        Shadow.glEnable(0x0de1);
        Shadow.glTexEnvi(0x2300, 0x2200, 0x8570);
        Shadow.glTexEnv(0x2300, 0x2201, floats(1, 0, 0, 1));
        Matrices.glActiveTexture(TEXTURE0);
        Shadow.glBindTexture(0x0de1, 22);
        Shadow.glDisable(0x0de1);
        Shadow.glPopAttrib();
        intsAt(Shadow.BOUND_TEX0, "bindings restored", 11, 12);
        same(1, Matrices.activeTexture(), "active unit restored");
        same(12, Shadow.boundTexture(), "binding of the restored unit");
        same(0x2100, state.getInt(Shadow.TEX_ENV_MODE), "env mode restored");
        floatsAt(Shadow.TEX_ENV_COLOR, "env color restored", 0, 0, 0, 0);
        require(!Shadow.glIsEnabled(0x0de1), "unit 1 texturing restored");
        Matrices.glActiveTexture(TEXTURE0);
        require(Shadow.glIsEnabled(0x0de1), "unit 0 texturing restored");
        require(!Shadow.sameFilters(0x2600, 0x2600), "restored sampler parameters are unknown");

        // GL_ENABLE_BIT covers every capability, on both units.
        int before = state.getInt(Shadow.ENABLE);
        Shadow.glPushAttrib(0x2000);
        for (int cap : new int[] {0x0b44, 0x0de1, 0x0b50, 0x4001, 0x0bc0, 0x0b71, 0x0be2, 0x0b60, 0x0b57, 0x803a,
                0x0ba1, 0x8037, 0x0c11, 0x0c60, 0x0bf2}) {
            if (Shadow.glIsEnabled(cap)) Shadow.glDisable(cap);
            else Shadow.glEnable(cap);
        }
        Matrices.glActiveTexture(TEXTURE1);
        Shadow.glEnable(0x0de1);
        Matrices.glActiveTexture(TEXTURE0);
        require(state.getInt(Shadow.ENABLE) != before, "enables changed");
        Shadow.glPopAttrib();
        same(before, state.getInt(Shadow.ENABLE), "every enable restored");

        // Nested pushes unwind in order, and the stack ignores what does not fit.
        Shadow.glColor4f(.1f, 0, 0, 1);
        Shadow.glPushAttrib(0x1);
        Shadow.glColor4f(.2f, 0, 0, 1);
        Shadow.glPushAttrib(0x1);
        Shadow.glColor4f(.3f, 0, 0, 1);
        same(2, Shadow.attribDepth(), "nested depth");
        Shadow.glPopAttrib();
        floatsAt(Shadow.COLOR, "inner pop", .2f);
        Shadow.glPopAttrib();
        floatsAt(Shadow.COLOR, "outer pop", .1f);
        Shadow.glPopAttrib(); // GL_STACK_UNDERFLOW
        same(0, Shadow.attribDepth(), "underflow ignored");
        floatsAt(Shadow.COLOR, "underflow keeps the state", .1f);
        for (int i = 0; i < 16; ++i) {
            Shadow.glPushAttrib(0x1);
            Shadow.glColor4f(i, 0, 0, 1);
        }
        same(16, Shadow.attribDepth(), "full attribute stack");
        Shadow.glPushAttrib(0x1); // GL_STACK_OVERFLOW
        Shadow.glColor4f(99, 0, 0, 1);
        same(16, Shadow.attribDepth(), "overflow ignored");
        Shadow.glPopAttrib();
        floatsAt(Shadow.COLOR, "the overflowing push saved nothing", 14);
        for (int i = 14; i >= 0; --i) Shadow.glPopAttrib();
        same(0, Shadow.attribDepth(), "empty attribute stack");
        floatsAt(Shadow.COLOR, "first level restored", .1f);
    }

    // ---- Bytecode ----

    private static final String[][] SAMPLE = {
            // owner, name, descriptor, expected owner once every class is redirected
            {GL11, "glMatrixMode", "(I)V", MATRICES},
            {GL11, "glPushMatrix", "()V", MATRICES},
            {GL11, "glLoadIdentity", "()V", MATRICES},
            {GL11, "glTranslatef", "(FFF)V", MATRICES},
            {GL11, "glScalef", "(FFF)V", MATRICES},
            {GL11, "glRotatef", "(FFFF)V", MATRICES},
            {GL13, "glActiveTexture", "(I)V", MATRICES},
            {"org/lwjgl/opengl/ARBMultitexture", "glActiveTextureARB", "(I)V", MATRICES},
            {"org/lwjgl/util/glu/Project", "gluPerspective", "(FFFF)V", MATRICES},
            {GL11, "glEnable", "(I)V", SHADOW},
            {GL11, "glDisable", "(I)V", SHADOW},
            {GL11, "glColor4f", "(FFFF)V", SHADOW},
            {GL11, "glBlendFunc", "(II)V", SHADOW},
            {"org/lwjgl/opengl/GL14", "glBlendFuncSeparate", "(IIII)V", SHADOW},
            {"org/lwjgl/opengl/EXTBlendFuncSeparate", "glBlendFuncSeparateEXT", "(IIII)V", SHADOW},
            {GL11, "glDepthMask", "(Z)V", SHADOW},
            {GL11, "glBindTexture", "(II)V", SHADOW},
            {GL13, "glMultiTexCoord2f", "(IFF)V", SHADOW},
            {GL11, "glPushAttrib", "(I)V", SHADOW},
            {GL11, "glPopAttrib", "()V", SHADOW},
            {GL11, "glPopMatrix", "()V", MATRICES},
    };

    private static void push(MethodVisitor code, String desc) {
        for (Type type : Type.getArgumentTypes(desc)) {
            switch (type.getSort()) {
                case Type.FLOAT: code.visitInsn(FCONST_1); break;
                case Type.DOUBLE: code.visitInsn(DCONST_1); break;
                case Type.BOOLEAN: code.visitInsn(ICONST_0); break;
                case Type.INT: code.visitIntInsn(SIPUSH, 0x0be2); break;
                default: code.visitInsn(ACONST_NULL);
            }
        }
    }

    /** A class with one static method that makes each call in order. */
    private static byte[] classWith(String name, String[][] calls) {
        ClassWriter out = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        out.visit(V1_6, ACC_PUBLIC | ACC_SUPER, name, null, "java/lang/Object", null);
        MethodVisitor code = out.visitMethod(ACC_PUBLIC | ACC_STATIC, "run", "()V", null, null);
        code.visitCode();
        for (String[] call : calls) {
            push(code, call[2]);
            code.visitMethodInsn(INVOKESTATIC, call[0], call[1], call[2], false);
            Type result = Type.getReturnType(call[2]);
            if (result.getSize() == 1) code.visitInsn(POP);
            else if (result.getSize() == 2) code.visitInsn(POP2);
        }
        code.visitInsn(RETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
        out.visitEnd();
        return out.toByteArray();
    }

    private static List<MethodInsnNode> calls(byte[] bytes) {
        ClassNode type = new ClassNode(ASM5);
        new ClassReader(bytes).accept(type, 0);
        List<MethodInsnNode> out = new ArrayList<>();
        for (Object method : type.methods)
            for (AbstractInsnNode n : ((MethodNode) method).instructions.toArray())
                if (n instanceof MethodInsnNode) out.add((MethodInsnNode) n);
        return out;
    }

    private static String list(List<MethodInsnNode> calls) {
        StringBuilder out = new StringBuilder();
        for (MethodInsnNode call : calls)
            out.append(call.owner.substring(call.owner.lastIndexOf('/') + 1)).append('.').append(call.name).append(' ');
        return out.toString().trim();
    }

    private static Set<String> statics(Class<?> type) {
        Set<String> out = new HashSet<>();
        for (Method method : type.getDeclaredMethods()) {
            int flags = method.getModifiers();
            if (Modifier.isPublic(flags) && Modifier.isStatic(flags))
                out.add(method.getName() + Type.getMethodDescriptor(method));
        }
        return out;
    }

    private static final class Loader extends ClassLoader {
        Loader() { super(ShadowTest.class.getClassLoader()); }
        Class<?> define(String name, byte[] bytes) { return defineClass(name, bytes, 0, bytes.length); }
    }

    private static void scanFilter() {
        java.nio.charset.Charset ascii = java.nio.charset.StandardCharsets.US_ASCII;
        require(ShadowHooks.mentionsGL(classWith("a/A", new String[][] {{GL11, "glFlush", "()V"}})), "GL11");
        require(ShadowHooks.mentionsGL(classWith("a/A", new String[][] {{GL13, "glActiveTexture", "(I)V"}})), "GL13");
        require(ShadowHooks.mentionsGL(classWith("a/A",
                new String[][] {{"org/lwjgl/opengl/ARBMultitexture", "glActiveTextureARB", "(I)V"}})), "ARB");
        require(ShadowHooks.mentionsGL(classWith("a/A",
                new String[][] {{"org/lwjgl/util/glu/Project", "gluPerspective", "(FFFF)V"}})), "Project");
        require(ShadowHooks.mentionsGL(classWith("a/A",
                new String[][] {{"org/lwjgl/util/glu/GLU", "gluErrorString", "(I)Ljava/lang/String;"}})), "GLU");
        require(!ShadowHooks.mentionsGL(classWith("a/A", new String[0][])), "no calls");
        require(!ShadowHooks.mentionsGL(classWith("a/A",
                new String[][] {{"org/lwjgl/input/Keyboard", "isKeyDown", "(I)Z"}})), "input");
        require(!ShadowHooks.mentionsGL(classWith("a/A",
                new String[][] {{"org/lwjgl/Sys", "getTime", "()J"}, {"org/lwjgl/openal/AL10", "alGetError", "()I"},
                        {"org/lwjgl/util/vector/Matrix4f", "setIdentity", "()V"},
                        {"java/lang/System", "nanoTime", "()J"}})), "other LWJGL classes");
        require(!ShadowHooks.mentionsGL(new byte[0]) && !ShadowHooks.mentionsGL(new byte[5]), "tiny input");
        require(ShadowHooks.mentionsGL("org/lwjgl/opengl/".getBytes(ascii)), "exact text");
        require(ShadowHooks.mentionsGL("xxorg/lwjgl/util/glu/".getBytes(ascii)), "text at the end");
        require(!ShadowHooks.mentionsGL("org/lwjgl/opengl".getBytes(ascii)), "truncated text");
        require(!ShadowHooks.mentionsGL("org/lwjgl/org/lwjgl/openg".getBytes(ascii)), "truncated after a restart");
        require(ShadowHooks.mentionsGL("org/lwjgl/org/lwjgl/opengl/GL11".getBytes(ascii)), "restart");
        require(!ShadowHooks.mentionsGL("ORG/LWJGL/OPENGL/GL11 org.lwjgl.opengl.GL11".getBytes(ascii)), "other spellings");

        require(ShadowHooks.eligible("Config") && ShadowHooks.eligible("net.optifine.render.Blender")
                && ShadowHooks.eligible("shadersmod.client.Shaders") && ShadowHooks.eligible("com.example.mod.Hud")
                && ShadowHooks.eligible("net.minecraft.client.renderer.GlStateManager")
                && ShadowHooks.eligible("net.minecraftforge.fml.client.SplashProgress"), "eligible classes");
        require(!ShadowHooks.eligible(null) && !ShadowHooks.eligible("terrain.vulkan.Vulkan")
                && !ShadowHooks.eligible("terrain.client.TerrainList") && !ShadowHooks.eligible("org.lwjgl.opengl.GL11")
                && !ShadowHooks.eligible("java.lang.String") && !ShadowHooks.eligible("sun.misc.Unsafe"),
                "excluded classes");
    }

    private static void redirection() throws Exception {
        Set<String> shadow = statics(Shadow.class), matrices = statics(Matrices.class), vulkan = statics(Vulkan.class);
        // Every mirrored call lands on a public static method of the same name and descriptor.
        Map<String, String> mirrored = ShadowHooks.mirrored();
        require(mirrored.size() >= 60, "mirrored call table");
        for (Map.Entry<String, String> entry : mirrored.entrySet()) {
            Set<String> target = SHADOW.equals(entry.getValue()) ? shadow : MATRICES.equals(entry.getValue())
                    ? matrices : null;
            require(target != null && target.contains(entry.getKey()), "Missing mirror " + entry.getKey());
        }
        for (String hook : new String[] {"syncToGL()V", "syncTextureToGL()V", "pullFromGL()V", "drew()V",
                "beginImmediate()V", "endImmediate()V"})
            require(shadow.contains(hook), "Missing hook " + hook);
        // A GLU name on a GL class, or the reverse, is some other method.
        require(ShadowHooks.mirror(GL11, "glPushMatrix", "()V").equals(MATRICES)
                && ShadowHooks.mirror("org/lwjgl/util/glu/Project", "gluPerspective", "(FFFF)V").equals(MATRICES)
                && ShadowHooks.mirror(GL11, "glEnable", "(I)V").equals(SHADOW)
                && ShadowHooks.mirror(GL11, "glTexGeni", "(III)V").equals(SHADOW)
                && ShadowHooks.mirror(GL11, "glTexGen", "(IILjava/nio/FloatBuffer;)V").equals(SHADOW)
                && ShadowHooks.mirror("org/lwjgl/opengl/EXTBlendFuncSeparate", "glBlendFuncSeparateEXT", "(IIII)V")
                        .equals(SHADOW), "mirror targets");
        require(ShadowHooks.mirror(GL11, "gluPerspective", "(FFFF)V") == null
                && ShadowHooks.mirror("org/lwjgl/util/glu/GLU", "glEnable", "(I)V") == null
                && ShadowHooks.mirror("org/lwjgl/opengl/Display", "update", "()V") == null
                && ShadowHooks.mirror("com/example/GL11", "glEnable", "(I)V") == null
                && ShadowHooks.mirror(GL11, "glEnable", "(II)V") == null
                && ShadowHooks.mirror(GL11, "glDrawArrays", "(III)V") == null
                && ShadowHooks.mirror(GL11, "glStencilFunc", "(III)V") == null, "calls that stay with LWJGL");

        // With the whole class given to the shadow, a mirrored call changes owner and nothing else.
        byte[] plain = classWith("com/example/mod/Mirrored", SAMPLE);
        ClassNode type = new ClassNode(ASM5);
        new ClassReader(plain).accept(type, 0);
        require(ShadowHooks.patch(type, true), "mirrored class changes");
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(writer);
        byte[] patched = writer.toByteArray();
        List<MethodInsnNode> after = calls(patched);
        same(SAMPLE.length, after.size(), "owner swaps add no instructions");
        for (int i = 0; i < SAMPLE.length; ++i) {
            MethodInsnNode call = after.get(i);
            require(call.owner.equals(SAMPLE[i][3]) && call.name.equals(SAMPLE[i][1]) && call.desc.equals(SAMPLE[i][2])
                    && call.getOpcode() == INVOKESTATIC, "redirected " + SAMPLE[i][1] + " to " + call.owner);
        }
        ClassNode again = new ClassNode(ASM5);
        new ClassReader(patched).accept(again, 0);
        require(!ShadowHooks.patch(again, true) && !ShadowHooks.patch(again, false), "a patched class is left alone");

        // The redirected bytecode drives the shadow. Every argument is 1, 0x0be2 (GL_BLEND) or false.
        Shadow.headless();
        new Loader().define("com.example.mod.Mirrored", patched).getMethod("run").invoke(null);
        require(Shadow.glIsEnabled(0x0be2) == false && Matrices.depth(MODELVIEW) == 1 && Shadow.attribDepth() == 0,
                "balanced calls from redirected bytecode");
        same(0x0be2, Matrices.matrixMode(), "matrix mode from redirected bytecode");
        same(0x0be2, block().getInt(Shadow.BLEND_SRC), "blend from redirected bytecode");
        same(0, block().getInt(Shadow.DEPTH_MASK), "depth mask from redirected bytecode");
        floatsAt(Shadow.COLOR, "color from redirected bytecode", 1, 1, 1, 1);

        // Calls that stay with LWJGL get the hook their kind needs.
        String[][] kept = {
                {GL11, "glTexImage2D", "(IIIIIIIILjava/nio/ByteBuffer;)V"},
                {GL11, "glReadPixels", "(IIIIIILjava/nio/ByteBuffer;)V"},
                {"org/lwjgl/opengl/GL31", "glDrawArraysInstanced", "(IIII)V"},
                {GL11, "glBegin", "(I)V"},
                {GL11, "glVertex3f", "(FFF)V"},
                {GL11, "glEnd", "()V"},
                {GL11, "glStencilFunc", "(III)V"},
                {"org/lwjgl/opengl/GL20", "glUseProgram", "(I)V"},
                {GL11, "glPixelZoom", "(FF)V"},
                {GL11, "glColor4b", "(BBBB)V"},
                {"org/lwjgl/opengl/Display", "isActive", "()Z"},
                {"org/lwjgl/input/Mouse", "getX", "()I"},
        };
        type = new ClassNode(ASM5);
        new ClassReader(classWith("com/example/mod/Kept", kept)).accept(type, 0);
        require(ShadowHooks.patch(type, true), "hooked class changes");
        writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(writer);
        String hooked = list(calls(writer.toByteArray()));
        String expected = "Shadow.syncTextureToGL GL11.glTexImage2D Shadow.syncToGL GL11.glReadPixels "
                + "Shadow.syncToGL GL31.glDrawArraysInstanced Shadow.drew Shadow.beginImmediate GL11.glBegin "
                + "GL11.glVertex3f GL11.glEnd Shadow.endImmediate GL11.glStencilFunc GL20.glUseProgram "
                + "Shadow.syncToGL GL11.glPixelZoom Shadow.pullFromGL Shadow.syncToGL GL11.glColor4b Shadow.drew "
                + "Display.isActive Mouse.getX";
        require(hooked.equals(expected), "Hook placement: " + hooked);

        Object[][] kinds = {
                {"glBegin", "BEGIN"}, {"glEnd", "END"}, {"glBeginQuery", "NONE"}, {"glEndQuery", "NONE"},
                {"glTexImage2D", "TEXTURE"}, {"glTexSubImage2D", "TEXTURE"}, {"glCopyTexSubImage2D", "TEXTURE"},
                {"glGetTexImage", "TEXTURE"}, {"glGenerateMipmap", "TEXTURE"}, {"glGetTexLevelParameteri", "TEXTURE"},
                {"glGenTextures", "NONE"}, {"glGenLists", "NONE"}, {"glIsTexture", "NONE"},
                {"glDrawArrays", "DRAW"}, {"glDrawElements", "DRAW"}, {"glMultiDrawArrays", "DRAW"},
                {"glDrawBuffer", "NONE"}, {"glDrawBuffers", "NONE"}, {"glDrawPixels", "ALL"},
                {"glColorPointer", "NONE"}, {"glColor4b", "DRAW"}, {"glNormalPointer", "NONE"},
                {"glVertexPointer", "NONE"}, {"glTexCoordPointer", "NONE"}, {"glTexCoord2f", "NONE"},
                {"glEnableClientState", "NONE"}, {"glClientActiveTexture", "NONE"}, {"glBindBuffer", "NONE"},
                {"glUseProgram", "NONE"}, {"glUniform1i", "NONE"}, {"glBindFramebuffer", "NONE"},
                {"glStencilFunc", "NONE"}, {"glStencilMask", "NONE"}, {"glPixelStorei", "NONE"},
                {"glClearColor", "NONE"}, {"glClearDepth", "NONE"}, {"glClear", "ALL"}, {"glGetError", "NONE"},
                {"glGetString", "NONE"}, {"glGetBoolean", "ALL"}, {"glGetTexEnvi", "ALL"}, {"glReadPixels", "ALL"},
                {"glTexGeni", "ALL"}, {"glTexGen", "ALL"}, {"glLightf", "ALL"}, {"glMaterial", "ALL"},
                {"glDeleteLists", "NONE"}, {"glCallLists", "UNKNOWN"}, {"glPixelZoom", "UNKNOWN"},
                {"glSomethingNew", "UNKNOWN"}};
        for (Object[] kind : kinds) {
            Method classify = ShadowHooks.class.getDeclaredMethod("kind", String.class);
            classify.setAccessible(true);
            require(String.valueOf(classify.invoke(null, kind[0])).equals(kind[1]), "Kind of " + kind[0]);
        }

        // Through the packaged transformer: OptiFine, a root-package class and another mod's class.
        TerrainTransformer transformer = new TerrainTransformer();
        for (String name : new String[] {"Config", "net/optifine/render/Sample", "shadersmod/client/Sample",
                "com/example/mod/Hud"}) {
            String mapped = name.replace('/', '.');
            plain = classWith(name, SAMPLE);
            patched = transformer.transform(mapped, mapped, plain);
            require(patched != plain, mapped + " is transformed");
            require(transformer.transform(mapped, mapped, patched) == patched, "Double transform " + mapped);
            int redirected = 0;
            for (MethodInsnNode call : calls(patched)) {
                require(!call.owner.startsWith("org/lwjgl/"), mapped + " kept " + call.owner + "." + call.name);
                Set<String> target = SHADOW.equals(call.owner) ? shadow : MATRICES.equals(call.owner) ? matrices
                        : VULKAN.equals(call.owner) ? vulkan : null;
                require(target != null && target.contains(call.name + call.desc),
                        "Invalid target " + call.owner + "." + call.name + call.desc);
                if (!VULKAN.equals(call.owner)) ++redirected;
            }
            require(redirected >= SAMPLE.length - 6, mapped + " reaches the shadow");
        }
        // Our own classes and LWJGL's make their calls directly. A class with no OpenGL is not even parsed.
        for (String name : new String[] {"terrain/vulkan/Sample", "terrain/client/Sample", "org/lwjgl/opengl/Sample"}) {
            plain = classWith(name, SAMPLE);
            require(transformer.transform(name.replace('/', '.'), name.replace('/', '.'), plain) == plain,
                    name + " is left alone");
        }
        plain = classWith("com/example/mod/Plain", new String[][] {{"java/lang/System", "nanoTime", "()J"}});
        require(transformer.transform("com.example.mod.Plain", "com.example.mod.Plain", plain) == plain,
                "a class without OpenGL is returned as it came");
        byte[] broken = "org/lwjgl/opengl/GL11 is named here, but this is not a class file".getBytes(
                java.nio.charset.StandardCharsets.US_ASCII);
        java.io.PrintStream err = System.err;
        System.setErr(new java.io.PrintStream(new ByteArrayOutputStream()));
        try {
            require(transformer.transform("com.example.mod.Broken", "com.example.mod.Broken", broken) == broken,
                    "an unreadable class is returned as it came");
        } finally {
            System.setErr(err);
        }
    }

    private static int scanned, filtered, transformed, redirected, hooks;

    /** Run the packaged transformer over every class of a jar, as the launch class loader would. */
    private static void scan(Class<?> anchor, Set<String> shadow, Set<String> matrices, Set<String> vulkan,
            Set<String> unknown) throws Exception {
        String resource = "/" + anchor.getName().replace('.', '/') + ".class";
        JarURLConnection connection = (JarURLConnection) anchor.getResource(resource).openConnection();
        TerrainTransformer transformer = new TerrainTransformer();
        Method classify = ShadowHooks.class.getDeclaredMethod("kind", String.class);
        classify.setAccessible(true);
        byte[] chunk = new byte[1 << 16];
        try (JarFile jar = connection.getJarFile()) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String path = entry.getName();
                if (!path.endsWith(".class")) continue;
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                try (InputStream in = jar.getInputStream(entry)) {
                    for (int n; (n = in.read(chunk)) > 0;) data.write(chunk, 0, n);
                }
                byte[] plain = data.toByteArray();
                String mapped = path.substring(0, path.length() - 6).replace('/', '.');
                ++scanned;
                boolean mentions = ShadowHooks.mentionsGL(plain);
                boolean calls = false;
                for (MethodInsnNode call : calls(plain))
                    calls |= call.owner.startsWith("org/lwjgl/opengl/") || call.owner.startsWith("org/lwjgl/util/glu/");
                // The filter may pass a class that only names a type, but never drops one that makes a call.
                require(mentions || !calls, "Filter missed " + mapped);
                if (mentions) ++filtered;
                byte[] patched = transformer.transform(mapped, mapped, plain);
                if (patched == plain) continue;
                require(transformer.transform(mapped, mapped, patched) == patched, "Double transform " + mapped);
                if (!mentions) continue;
                ++transformed;
                for (MethodInsnNode call : calls(patched)) {
                    if (SHADOW.equals(call.owner) || MATRICES.equals(call.owner)) {
                        require((SHADOW.equals(call.owner) ? shadow : matrices).contains(call.name + call.desc),
                                "Invalid target " + call.owner + "." + call.name + call.desc + " in " + mapped);
                        if ("()V".equals(call.desc) && (call.name.startsWith("sync") || call.name.equals("drew")
                                || call.name.equals("pullFromGL") || call.name.endsWith("Immediate"))) ++hooks;
                        else ++redirected;
                    } else if (VULKAN.equals(call.owner)) {
                        require(vulkan.contains(call.name + call.desc), "Invalid bridge " + call.name + call.desc);
                    } else if (call.owner.startsWith("org/lwjgl/opengl/") || call.owner.startsWith("org/lwjgl/util/glu/")) {
                        require(ShadowHooks.mirror(call.owner, call.name, call.desc) == null,
                                "Unshadowed " + call.owner + "." + call.name + call.desc + " in " + mapped);
                        boolean gl = call.name.startsWith(call.owner.startsWith("org/lwjgl/util/glu/") ? "glu" : "gl");
                        if (gl && "UNKNOWN".equals(String.valueOf(classify.invoke(null, call.name))))
                            unknown.add(call.name);
                    }
                }
            }
        }
    }

    private static void game() throws Exception {
        Set<String> shadow = statics(Shadow.class), matrices = statics(Matrices.class), vulkan = statics(Vulkan.class);
        Set<String> unknown = new TreeSet<>();
        scan(net.minecraft.client.Minecraft.class, shadow, matrices, vulkan, unknown);
        scan(net.minecraftforge.client.ForgeHooksClient.class, shadow, matrices, vulkan, unknown);
        // Most of the game reaches OpenGL through GlStateManager, so few classes pass the scan.
        require(scanned > 3000 && filtered >= 40 && filtered < scanned / 4, "Filter passed " + filtered + " of "
                + scanned);
        require(transformed >= 30 && redirected >= 150 && hooks >= 10,
                "Redirected " + redirected + " calls and placed " + hooks + " hooks in " + transformed);
        // Every OpenGL entry point the game and Forge use has a deliberate classification.
        require(unknown.isEmpty(), "Unclassified OpenGL calls " + unknown);
    }

    public static void main(String[] args) throws Exception {
        if (!Boolean.getBoolean("nativeterrain.vulkan")) throw new AssertionError("Run with -Dnativeterrain.vulkan=true");
        layout();
        texGen();
        matrixMath();
        stacks();
        replay();
        packing();
        filters();
        samplerDedupe();
        attributes();
        scanFilter();
        redirection();
        game();
        System.out.println("PASS shadow state in " + checks + " checks, " + redirected + " redirected calls and "
                + hooks + " hooks in " + transformed + " of " + scanned + " classes (" + filtered
                + " passed the byte scan)");
    }
}
