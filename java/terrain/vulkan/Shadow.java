package terrain.vulkan;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.BitSet;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.ARBMultitexture;
import org.lwjgl.opengl.EXTBlendFuncSeparate;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GLContext;

/**
 * A Java copy of the fixed-function state the Vulkan renderer draws with.
 *
 * The transformer sends every state call of the game, Forge, OptiFine and
 * other mods here. Each one updates the state block below and, unless
 * {@link #skip} is set, makes the same OpenGL call. The block is a direct
 * buffer in native byte order with a fixed layout, so the native renderer
 * can read it through GetDirectBufferAddress.
 *
 * State block layout. Every field is four bytes, an int or a float, at the
 * byte offset given by the constant of the same name:
 *
 * <pre>
 *   0 MAGIC                 int       0x4e545331, changes with the layout
 *   4 SIZE                  int       STATE_BYTES
 *   8 VALID                 int       VALID_* bits
 *  12 ENABLE                int       ENABLE_* bits
 *  16 ALPHA_FUNC            int       GL_NEVER .. GL_ALWAYS
 *  20 ALPHA_REF             float     clamped to 0..1
 *  24 DEPTH_FUNC            int
 *  28 DEPTH_MASK            int       0 or 1
 *  32 CULL_MODE             int       GL_FRONT, GL_BACK or GL_FRONT_AND_BACK
 *  36 FRONT_FACE            int       GL_CW or GL_CCW
 *  40 COLOR_MASK            int       bit 0 red, 1 green, 2 blue, 3 alpha
 *  44 BLEND_SRC             int       color source factor
 *  48 BLEND_DST             int       color destination factor
 *  52 BLEND_SRC_A           int       alpha source factor
 *  56 BLEND_DST_A           int       alpha destination factor
 *  60 POLYGON_OFFSET_FACTOR float
 *  64 POLYGON_OFFSET_UNITS  float
 *  68 LINE_WIDTH            float
 *  72 COLOR                 float[4]  current color
 *  88 NORMAL                float[3]  current normal
 * 100 LIGHT_TEX_COORD       float[2]  current s, t of texture unit 1
 * 108 FOG_MODE              int       GL_LINEAR, GL_EXP or GL_EXP2
 * 112 FOG_COLOR             float[4]  clamped to 0..1
 * 128 FOG_PARAMS            float[4]  start, end, density, 1 for radial distance
 * 144 AMBIENT               float[4]  light model ambient
 * 160 LIGHT0                float[4]  x, y, z unit direction in eye space, w diffuse red
 * 176 LIGHT1                float[4]  the same for GL_LIGHT1
 * 192 TEX_ENV_MODE          int       GL_TEXTURE_ENV_MODE of unit 1
 * 196 TEX_ENV_COLOR         float[4]  GL_TEXTURE_ENV_COLOR of unit 1, clamped to 0..1
 * 212 BOUND_TEX0            int       GL_TEXTURE_2D binding of unit 0
 * 216 BOUND_TEX1            int       GL_TEXTURE_2D binding of unit 1
 * 220 VIEWPORT              int[4]    x, y, width, height
 * 236 SCISSOR               int[4]    x, y, width, height
 * 252 MODEL_VIEW            float[16] column-major, as glGetFloat returns it
 * 316 PROJECTION            float[16]
 * 380 TEX_MATRIX0           float[16] texture matrix of unit 0
 * 444 TEX_MATRIX1           float[16] texture matrix of unit 1
 * 508 MODEL_VIEW_STAMP      int       changes whenever MODEL_VIEW does
 * 512 PROJECTION_STAMP      int
 * 516 TEX_MATRIX0_STAMP     int
 * 520 TEX_MATRIX1_STAMP     int
 * 524 MATRIX_MODE           int       GL_MODELVIEW, GL_PROJECTION or GL_TEXTURE
 * 528 ACTIVE_TEXTURE        int       unit index, from zero
 * 532 TEX_ENV_COMBINE_RGB   int       GL_COMBINE_RGB of unit 1
 * 536 SHADE_MODEL           int       GL_FLAT or GL_SMOOTH
 * 540 LOGIC_OP              int       GL_LOGIC_OP_MODE
 * 544 COLOR_MATERIAL_FACE   int
 * 548 COLOR_MATERIAL_MODE   int
 * 552 TEXGEN_MODE           int[4]    GL_TEXTURE_GEN_MODE of S, T, R, Q on unit 0
 * 568 TEXGEN_PLANE          float[16] active plane (4x4) of S, T, R, Q on unit 0
 * 632 STATE_BYTES
 * </pre>
 *
 * Fields up to SCISSOR and from TEX_ENV_COMBINE_RGB on are written by the
 * setter that changes them. The matrices, their stamps, MATRIX_MODE and
 * ACTIVE_TEXTURE are written by {@link #flush()}, which a reader calls first.
 * A light is stored whether or not it is enabled. ENABLE_LIGHT0 and
 * ENABLE_LIGHT1 say which ones apply.
 *
 * A cleared VALID_COLOR, VALID_NORMAL or VALID_LIGHT_COORD bit means an
 * OpenGL draw the shadow could not follow left that value in OpenGL only.
 * flush() reads it back and sets the bit again.
 */
public final class Shadow {
    public static final int MAGIC = 0, SIZE = 4, VALID = 8, ENABLE = 12, ALPHA_FUNC = 16, ALPHA_REF = 20,
            DEPTH_FUNC = 24, DEPTH_MASK = 28, CULL_MODE = 32, FRONT_FACE = 36, COLOR_MASK = 40,
            BLEND_SRC = 44, BLEND_DST = 48, BLEND_SRC_A = 52, BLEND_DST_A = 56,
            POLYGON_OFFSET_FACTOR = 60, POLYGON_OFFSET_UNITS = 64, LINE_WIDTH = 68,
            COLOR = 72, NORMAL = 88, LIGHT_TEX_COORD = 100, FOG_MODE = 108, FOG_COLOR = 112, FOG_PARAMS = 128,
            AMBIENT = 144, LIGHT0 = 160, LIGHT1 = 176, TEX_ENV_MODE = 192, TEX_ENV_COLOR = 196,
            BOUND_TEX0 = 212, BOUND_TEX1 = 216, VIEWPORT = 220, SCISSOR = 236,
            MODEL_VIEW = 252, PROJECTION = 316, TEX_MATRIX0 = 380, TEX_MATRIX1 = 444,
            MODEL_VIEW_STAMP = 508, PROJECTION_STAMP = 512, TEX_MATRIX0_STAMP = 516, TEX_MATRIX1_STAMP = 520,
            MATRIX_MODE = 524, ACTIVE_TEXTURE = 528, TEX_ENV_COMBINE_RGB = 532, SHADE_MODEL = 536,
            LOGIC_OP = 540, COLOR_MATERIAL_FACE = 544, COLOR_MATERIAL_MODE = 548,
            TEXGEN_MODE = 552, TEXGEN_PLANE = 568, STATE_BYTES = 632;
    public static final int LAYOUT = 0x4e545332;

    public static final int VALID_LIVE = 1, VALID_COLOR = 2, VALID_NORMAL = 4, VALID_LIGHT_COORD = 8,
            VALID_TEXGEN = 16;
    private static final int VALID_CURRENT = VALID_COLOR | VALID_NORMAL | VALID_LIGHT_COORD;

    public static final int ENABLE_CULL_FACE = 1, ENABLE_TEXTURE0 = 1 << 1, ENABLE_TEXTURE1 = 1 << 2,
            ENABLE_LIGHTING = 1 << 3, ENABLE_LIGHT0 = 1 << 4, ENABLE_LIGHT1 = 1 << 5, ENABLE_ALPHA_TEST = 1 << 6,
            ENABLE_DEPTH_TEST = 1 << 7, ENABLE_BLEND = 1 << 8, ENABLE_FOG = 1 << 9, ENABLE_COLOR_MATERIAL = 1 << 10,
            ENABLE_RESCALE_NORMAL = 1 << 11, ENABLE_NORMALIZE = 1 << 12, ENABLE_POLYGON_OFFSET_FILL = 1 << 13,
            ENABLE_SCISSOR_TEST = 1 << 14, ENABLE_TEX_GEN_S = 1 << 15, ENABLE_TEX_GEN_T = 1 << 16,
            ENABLE_TEX_GEN_R = 1 << 17, ENABLE_TEX_GEN_Q = 1 << 18, ENABLE_COLOR_LOGIC_OP = 1 << 19;
    private static final int ENABLE_TEX_GEN = ENABLE_TEX_GEN_S | ENABLE_TEX_GEN_T | ENABLE_TEX_GEN_R | ENABLE_TEX_GEN_Q;
    private static final int ENABLE_UNIT0 = ENABLE_TEXTURE0 | ENABLE_TEX_GEN, ENABLE_UNIT1 = ENABLE_TEXTURE1;

    /** Largest difference accepted between a float here and the same float in OpenGL. */
    static final float EPSILON = 1e-4f;

    private static final boolean DISABLED = Boolean.getBoolean("nativeterrain.noShadowState");
    private static final boolean SKIP_GL = Boolean.parseBoolean(System.getProperty("nativeterrain.skipGL", "true"));
    private static final boolean VERIFY_ALWAYS = Boolean.getBoolean("nativeterrain.shadowVerify");
    private static final boolean SAMPLER_DEDUPE = !Boolean.getBoolean("nativeterrain.noSamplerDedupe");
    private static final boolean SHADOW_TEXGEN = !Boolean.getBoolean("nativeterrain.noShadowTexGen");

    private static final ByteBuffer state = ByteBuffer.allocateDirect(STATE_BYTES).order(ByteOrder.nativeOrder());

    /** The thread whose OpenGL context this mirrors. */
    private static Thread thread;
    /** The whole block has been read from OpenGL at least once. */
    private static boolean live;
    private static boolean stopped;
    /**
     * Shadowed setters leave OpenGL alone and syncToGL catches it up on
     * demand. False by default: the native renderer still reads OpenGL.
     */
    static boolean skip;
    /** Compare with OpenGL at every draw. */
    static boolean verify;
    /** For tests: there is no OpenGL context, so nothing may reach it. */
    static boolean headless;

    private static int enable, valid, glEnable;
    private static int flushedMode = -1, flushedUnit = -1;
    private static final int[] bound = new int[Matrices.UNITS], glBound = new int[Matrices.UNITS];
    /** Eye-space position and diffuse color of GL_LIGHT0 and GL_LIGHT1, as OpenGL stores them. */
    private static final float[] lightEye = new float[8], lightDiffuse = new float[8];
    /** Texture coordinate generation state of unit 0 (S, T, R, Q). */
    private static final int[] texGenMode = new int[4];
    private static final float[] texGenObjPlane = new float[16], texGenEyePlane = new float[16];
    private static final float[] texGenMv = new float[16];
    private static final double[] texGenInv = new double[16];
    private static boolean fogDistance = true;
    private static int fogDistanceMode = 0x855c;
    private static int maxViewportWidth = Integer.MAX_VALUE, maxViewportHeight = Integer.MAX_VALUE;

    // Groups whose OpenGL copy is stale while calls are skipped.
    private static final int D_ALPHA = 1, D_DEPTH = 2, D_CULL = 4, D_COLOR_MASK = 8, D_BLEND = 16,
            D_POLYGON_OFFSET = 32, D_LINE = 64, D_COLOR = 128, D_NORMAL = 256, D_LIGHT_COORD = 512, D_FOG = 1024,
            D_LIGHTS = 2048, D_TEX_ENV = 4096, D_VIEWPORT = 8192, D_SCISSOR = 16384, D_MISC = 32768,
            D_TEXGEN = 65536, D_ALL = 131071;
    private static int glDirty;

    // Fine-grained dirty bits consumed by CommandRing (independent of skip/glDirty).
    static final int R_ENABLE = 1 << 0, R_COLOR = 1 << 1, R_LIGHT_COORD = 1 << 2, R_NORMAL = 1 << 3,
            R_TEX0 = 1 << 4, R_TEX1 = 1 << 5, R_ALPHA = 1 << 6, R_DEPTH = 1 << 7, R_CULL = 1 << 8,
            R_BLEND = 1 << 9, R_COLOR_MASK = 1 << 10, R_TEX_ENV = 1 << 11, R_LIGHTS = 1 << 12,
            R_FOG = 1 << 13, R_VIEWPORT = 1 << 14, R_TEXGEN = 1 << 15, R_ALL = (1 << 16) - 1;
    private static int ringDirty = R_ALL;

    static int takeRingDirty() { int d = ringDirty; ringDirty = 0; return d; }
    static void markRingAll() { ringDirty = R_ALL; }
    static int enableBits() { return enable; }
    static int boundTex(int unit) { return bound[unit]; }
    static void ensureCurrent() { if ((valid & VALID_CURRENT) != VALID_CURRENT) pullCurrent(); }
    static float lightTexCoordS() { ensureCurrent(); return state.getFloat(LIGHT_TEX_COORD); }
    static float lightTexCoordT() { ensureCurrent(); return state.getFloat(LIGHT_TEX_COORD + 4); }
    static int packTexGenModes() {
        int packed = 0;
        for (int i = 0; i < 4; ++i) {
            int m = texGenMode[i];
            int code = m == 0x2401 ? 1 : m == 0x2400 ? 2 : 0;
            packed |= code << (i * 8);
        }
        return packed;
    }

    private static long verifies, mismatches, servedReads, filterDedupes, filterChecks, samplerDedupes, samplerChecks,
            pulls, syncs;

    private Shadow() {}

    /** The state block. Do not change its position, limit or byte order. */
    public static ByteBuffer buffer() { return state; }

    private static void defaults() {
        for (int i = 0; i < STATE_BYTES; i += 4) state.putInt(i, 0);
        state.putInt(MAGIC, LAYOUT);
        state.putInt(SIZE, STATE_BYTES);
        state.putInt(ALPHA_FUNC, 0x0207);
        state.putInt(DEPTH_FUNC, 0x0201);
        state.putInt(DEPTH_MASK, 1);
        state.putInt(CULL_MODE, 0x0405);
        state.putInt(FRONT_FACE, 0x0901);
        state.putInt(COLOR_MASK, 15);
        state.putInt(BLEND_SRC, 1);
        state.putInt(BLEND_SRC_A, 1);
        state.putFloat(LINE_WIDTH, 1);
        for (int i = 0; i < 4; ++i) state.putFloat(COLOR + i * 4, 1);
        state.putFloat(NORMAL + 8, 1);
        state.putInt(FOG_MODE, 0x0800);
        state.putFloat(FOG_PARAMS + 4, 1);
        state.putFloat(FOG_PARAMS + 8, 1);
        for (int i = 0; i < 3; ++i) state.putFloat(AMBIENT + i * 4, .2f);
        state.putFloat(AMBIENT + 12, 1);
        state.putInt(TEX_ENV_MODE, 0x2100);
        state.putInt(TEX_ENV_COMBINE_RGB, 0x2100);
        state.putInt(SHADE_MODEL, 0x1d01);
        state.putInt(LOGIC_OP, 0x1503);
        state.putInt(COLOR_MATERIAL_FACE, 0x0408);
        state.putInt(COLOR_MATERIAL_MODE, 0x1602);
        state.putInt(MATRIX_MODE, Matrices.GL_MODELVIEW);
        java.util.Arrays.fill(lightEye, 0);
        java.util.Arrays.fill(lightDiffuse, 0);
        lightEye[2] = lightEye[6] = 1;
        for (int i = 0; i < 4; ++i) lightDiffuse[i] = 1;
        lightDiffuse[7] = 1;
        storeLight(0);
        storeLight(1);
        java.util.Arrays.fill(texGenMode, 0x2400);
        java.util.Arrays.fill(texGenObjPlane, 0);
        java.util.Arrays.fill(texGenEyePlane, 0);
        texGenObjPlane[0] = texGenObjPlane[5] = 1;
        texGenEyePlane[0] = texGenEyePlane[5] = 1;
        for (int i = 0; i < 4; ++i) storeTexGen(i);
        enable = glEnable = 0;
        valid = VALID_CURRENT | (SHADOW_TEXGEN ? VALID_TEXGEN : 0);
        state.putInt(VALID, valid);
        bound[0] = bound[1] = glBound[0] = glBound[1] = 0;
        fogDistanceMode = 0x855c;
        glDirty = 0;
        ringDirty = R_ALL;
        attribDepth = 0;
        filters = new int[0];
        glFilters = new int[0];
        wraps = new int[0];
        filtersDeferred = false;
        lastTexParamNoOp = false;
        tainted.clear();
        compiling = immediate = false;
        flushedMode = flushedUnit = -1;
        Matrices.invalidateFlush();
    }

    // ---- Ownership ----

    /**
     * True when a call must go straight to OpenGL: another thread's context,
     * the kill switch, or a display list that is being compiled.
     */
    static boolean off() {
        if (Thread.currentThread() == thread) return compiling && compiled();
        return adopt();
    }

    private static boolean adopt() {
        if (thread != null || DISABLED || stopped) return true;
        thread = Thread.currentThread(); // The first caller holds the context until the renderer starts.
        return false;
    }

    private static boolean compiled() {
        tainted.set(compilingList);
        return true;
    }

    /** The shadow answers for the calling thread's context. */
    public static boolean live() { return live && Thread.currentThread() == thread; }
    public static boolean skipping() { return skip; }
    static boolean verifying() { return verify; }
    static boolean hasTexGen() { return (enable & ENABLE_TEX_GEN) != 0; }
    static boolean shadowTexGen() { return SHADOW_TEXGEN; }

    /** The renderer took over this thread's context. Read everything once. */
    static void start(boolean audit) {
        if (DISABLED) return;
        stopped = false;
        thread = Thread.currentThread();
        compiling = immediate = false;
        skip = false;
        attribDepth = -1; // Unknown, so that every group already pushed is read back when popped.
        pull(false);
        verify = audit || VERIFY_ALWAYS;
        skip = SKIP_GL && !audit;
        if (skip) System.out.println("[Native Terrain] shadow state defers OpenGL calls");
    }

    /** The renderer is not going to start. Stop mirroring for nothing. */
    static void idle() {
        if (!live && !stopped) stop();
    }

    /** Hand the context back with OpenGL holding every value. */
    static void stop() {
        if (thread == Thread.currentThread() && live) syncToGL();
        valid &= ~VALID_LIVE;
        state.putInt(VALID, valid);
        skip = live = verify = headless = false;
        lastTexParamNoOp = false;
        stopped = true;
        thread = null;
    }

    static void report() {
        if (verifies + servedReads + filterDedupes + samplerDedupes + pulls + syncs == 0) return;
        System.out.println("[Native Terrain] shadow state verifies=" + verifies + " mismatches=" + mismatches
                + " matrix error="
                + Matrices.worst + " served reads=" + servedReads + " filter dedupes=" + filterDedupes
                + " filter checks=" + filterChecks + " sampler dedupes=" + samplerDedupes
                + " sampler checks=" + samplerChecks + " pulls=" + pulls + " syncs=" + syncs);
    }

    /** For tests: no OpenGL at all, starting from the initial state. */
    static void headless() {
        thread = Thread.currentThread();
        stopped = false;
        defaults();
        Matrices.reset();
        live = true;
        skip = headless = true;
        verify = false;
        valid |= VALID_LIVE;
        state.putInt(VALID, valid);
    }

    // ---- Capabilities ----

    private static int bit(int cap) {
        switch (cap) {
            case 0x0b44: return ENABLE_CULL_FACE;
            case 0x0de1: return Matrices.unit == 0 ? ENABLE_TEXTURE0 : Matrices.unit == 1 ? ENABLE_TEXTURE1 : 0;
            case 0x0b50: return ENABLE_LIGHTING;
            case 0x4000: return ENABLE_LIGHT0;
            case 0x4001: return ENABLE_LIGHT1;
            case 0x0bc0: return ENABLE_ALPHA_TEST;
            case 0x0b71: return ENABLE_DEPTH_TEST;
            case 0x0be2: return ENABLE_BLEND;
            case 0x0b60: return ENABLE_FOG;
            case 0x0b57: return ENABLE_COLOR_MATERIAL;
            case 0x803a: return ENABLE_RESCALE_NORMAL;
            case 0x0ba1: return ENABLE_NORMALIZE;
            case 0x8037: return ENABLE_POLYGON_OFFSET_FILL;
            case 0x0c11: return ENABLE_SCISSOR_TEST;
            case 0x0c60: case 0x0c61: case 0x0c62: case 0x0c63:
                return Matrices.unit == 0 ? ENABLE_TEX_GEN_S << (cap - 0x0c60) : 0;
            case 0x0bf2: return ENABLE_COLOR_LOGIC_OP;
            default: return 0;
        }
    }

    /**
     * A call for state that only OpenGL holds is about to be forwarded.
     * It may address the active texture unit, so that has to be current.
     */
    private static boolean owned() {
        if (headless) return false;
        if (skip) Matrices.syncSelectors();
        return true;
    }

    private static void enables(int bits) {
        if (bits != enable) ringDirty |= R_ENABLE;
        enable = bits;
        state.putInt(ENABLE, bits);
        if (!skip) glEnable = bits;
    }

    public static void glEnable(int cap) {
        if (off()) {
            GL11.glEnable(cap);
            return;
        }
        int bit = bit(cap);
        if (bit == 0) {
            if (owned()) GL11.glEnable(cap);
            return;
        }
        if (!skip) GL11.glEnable(cap);
        enables(enable | bit);
    }

    public static void glDisable(int cap) {
        if (off()) {
            GL11.glDisable(cap);
            return;
        }
        int bit = bit(cap);
        if (bit == 0) {
            if (owned()) GL11.glDisable(cap);
            return;
        }
        if (!skip) GL11.glDisable(cap);
        enables(enable & ~bit);
    }

    public static boolean glIsEnabled(int cap) {
        if (live()) {
            int bit = bit(cap);
            if (bit != 0) return (enable & bit) != 0;
            if (skip) syncToGL();
        }
        return GL11.glIsEnabled(cap);
    }

    public static boolean enabled(int bits) { return (enable & bits) == bits; }

    // ---- Fragment tests, blending and rasterization ----

    private static boolean comparison(int func) { return func >= 0x0200 && func <= 0x0207; }
    private static float clamp(float v) { return v < 0 ? 0 : v > 1 ? 1 : v; }

    public static void glAlphaFunc(int func, float ref) {
        if (off()) {
            GL11.glAlphaFunc(func, ref);
            return;
        }
        if (skip) glDirty |= D_ALPHA;
        else GL11.glAlphaFunc(func, ref);
        if (!comparison(func)) return;
        state.putInt(ALPHA_FUNC, func);
        state.putFloat(ALPHA_REF, clamp(ref));
        ringDirty |= R_ALPHA;
    }

    public static void glDepthFunc(int func) {
        if (off()) {
            GL11.glDepthFunc(func);
            return;
        }
        if (skip) glDirty |= D_DEPTH;
        else GL11.glDepthFunc(func);
        if (comparison(func)) {
            state.putInt(DEPTH_FUNC, func);
            ringDirty |= R_DEPTH;
        }
    }

    public static void glDepthMask(boolean flag) {
        if (off()) {
            GL11.glDepthMask(flag);
            return;
        }
        if (skip) glDirty |= D_DEPTH;
        else GL11.glDepthMask(flag);
        state.putInt(DEPTH_MASK, flag ? 1 : 0);
        ringDirty |= R_DEPTH;
    }

    public static void glCullFace(int mode) {
        if (off()) {
            GL11.glCullFace(mode);
            return;
        }
        if (skip) glDirty |= D_CULL;
        else GL11.glCullFace(mode);
        if (mode == 0x0404 || mode == 0x0405 || mode == 0x0408) {
            state.putInt(CULL_MODE, mode);
            ringDirty |= R_CULL;
        }
    }

    public static void glFrontFace(int mode) {
        if (off()) {
            GL11.glFrontFace(mode);
            return;
        }
        if (skip) glDirty |= D_CULL;
        else GL11.glFrontFace(mode);
        if (mode == 0x0900 || mode == 0x0901) {
            state.putInt(FRONT_FACE, mode);
            ringDirty |= R_CULL;
        }
    }

    public static void glColorMask(boolean red, boolean green, boolean blue, boolean alpha) {
        if (off()) {
            GL11.glColorMask(red, green, blue, alpha);
            return;
        }
        if (skip) glDirty |= D_COLOR_MASK;
        else GL11.glColorMask(red, green, blue, alpha);
        state.putInt(COLOR_MASK, (red ? 1 : 0) | (green ? 2 : 0) | (blue ? 4 : 0) | (alpha ? 8 : 0));
        ringDirty |= R_COLOR_MASK;
    }

    private static void blend(int src, int dst, int srcAlpha, int dstAlpha) {
        state.putInt(BLEND_SRC, src);
        state.putInt(BLEND_DST, dst);
        state.putInt(BLEND_SRC_A, srcAlpha);
        state.putInt(BLEND_DST_A, dstAlpha);
        ringDirty |= R_BLEND;
    }

    public static void glBlendFunc(int src, int dst) {
        if (off()) {
            GL11.glBlendFunc(src, dst);
            return;
        }
        if (skip) glDirty |= D_BLEND;
        else GL11.glBlendFunc(src, dst);
        blend(src, dst, src, dst);
    }

    public static void glBlendFuncSeparate(int src, int dst, int srcAlpha, int dstAlpha) {
        if (off()) {
            GL14.glBlendFuncSeparate(src, dst, srcAlpha, dstAlpha);
            return;
        }
        if (skip) glDirty |= D_BLEND;
        else GL14.glBlendFuncSeparate(src, dst, srcAlpha, dstAlpha);
        blend(src, dst, srcAlpha, dstAlpha);
    }

    public static void glBlendFuncSeparateEXT(int src, int dst, int srcAlpha, int dstAlpha) {
        if (off()) {
            EXTBlendFuncSeparate.glBlendFuncSeparateEXT(src, dst, srcAlpha, dstAlpha);
            return;
        }
        if (skip) glDirty |= D_BLEND;
        else EXTBlendFuncSeparate.glBlendFuncSeparateEXT(src, dst, srcAlpha, dstAlpha);
        blend(src, dst, srcAlpha, dstAlpha);
    }

    public static void glPolygonOffset(float factor, float units) {
        if (off()) {
            GL11.glPolygonOffset(factor, units);
            return;
        }
        if (skip) glDirty |= D_POLYGON_OFFSET;
        else GL11.glPolygonOffset(factor, units);
        state.putFloat(POLYGON_OFFSET_FACTOR, factor);
        state.putFloat(POLYGON_OFFSET_UNITS, units);
        ringDirty |= R_VIEWPORT;
    }

    public static void glLineWidth(float width) {
        if (off()) {
            GL11.glLineWidth(width);
            return;
        }
        if (skip) glDirty |= D_LINE;
        else GL11.glLineWidth(width);
        if (width > 0) {
            state.putFloat(LINE_WIDTH, width);
            ringDirty |= R_VIEWPORT;
        }
    }

    public static void glShadeModel(int mode) {
        if (off()) {
            GL11.glShadeModel(mode);
            return;
        }
        if (skip) glDirty |= D_MISC;
        else GL11.glShadeModel(mode);
        if (mode == 0x1d00 || mode == 0x1d01) state.putInt(SHADE_MODEL, mode);
    }

    public static void glLogicOp(int op) {
        if (off()) {
            GL11.glLogicOp(op);
            return;
        }
        if (skip) glDirty |= D_MISC;
        else GL11.glLogicOp(op);
        if (op >= 0x1500 && op <= 0x150f) {
            state.putInt(LOGIC_OP, op);
            ringDirty |= R_BLEND;
        }
    }

    public static void glColorMaterial(int face, int mode) {
        if (off()) {
            GL11.glColorMaterial(face, mode);
            return;
        }
        if (skip) glDirty |= D_MISC;
        else GL11.glColorMaterial(face, mode);
        if (face != 0x0404 && face != 0x0405 && face != 0x0408) return;
        if (mode != 0x1600 && mode != 0x1200 && mode != 0x1201 && mode != 0x1202 && mode != 0x1602) return;
        state.putInt(COLOR_MATERIAL_FACE, face);
        state.putInt(COLOR_MATERIAL_MODE, mode);
    }

    public static void glViewport(int x, int y, int width, int height) {
        if (off()) {
            GL11.glViewport(x, y, width, height);
            return;
        }
        if (skip) glDirty |= D_VIEWPORT;
        else GL11.glViewport(x, y, width, height);
        if (width < 0 || height < 0) return;
        state.putInt(VIEWPORT, x);
        state.putInt(VIEWPORT + 4, y);
        state.putInt(VIEWPORT + 8, Math.min(width, maxViewportWidth));
        state.putInt(VIEWPORT + 12, Math.min(height, maxViewportHeight));
        ringDirty |= R_VIEWPORT;
    }

    public static void glScissor(int x, int y, int width, int height) {
        if (off()) {
            GL11.glScissor(x, y, width, height);
            return;
        }
        if (skip) glDirty |= D_SCISSOR;
        else GL11.glScissor(x, y, width, height);
        if (width < 0 || height < 0) return;
        state.putInt(SCISSOR, x);
        state.putInt(SCISSOR + 4, y);
        state.putInt(SCISSOR + 8, width);
        state.putInt(SCISSOR + 12, height);
        ringDirty |= R_VIEWPORT;
    }

    // ---- Current vertex attributes ----

    private static void color(float r, float g, float b, float a) {
        state.putFloat(COLOR, r);
        state.putFloat(COLOR + 4, g);
        state.putFloat(COLOR + 8, b);
        state.putFloat(COLOR + 12, a);
        ringDirty |= R_COLOR;
        if ((valid & VALID_COLOR) == 0) state.putInt(VALID, valid |= VALID_COLOR);
    }

    /** Between glBegin and glEnd OpenGL needs each attribute as it is set. */
    private static boolean deferCurrent(int group) {
        if (!skip || immediate) return false;
        glDirty |= group;
        return true;
    }

    public static void glColor4f(float r, float g, float b, float a) {
        if (off()) {
            GL11.glColor4f(r, g, b, a);
            return;
        }
        if (!deferCurrent(D_COLOR)) GL11.glColor4f(r, g, b, a);
        color(r, g, b, a);
    }

    public static void glColor3f(float r, float g, float b) {
        if (off()) {
            GL11.glColor3f(r, g, b);
            return;
        }
        if (!deferCurrent(D_COLOR)) GL11.glColor3f(r, g, b);
        color(r, g, b, 1);
    }

    public static void glColor4d(double r, double g, double b, double a) {
        if (off()) {
            GL11.glColor4d(r, g, b, a);
            return;
        }
        if (!deferCurrent(D_COLOR)) GL11.glColor4d(r, g, b, a);
        color((float) r, (float) g, (float) b, (float) a);
    }

    public static void glColor3d(double r, double g, double b) {
        if (off()) {
            GL11.glColor3d(r, g, b);
            return;
        }
        if (!deferCurrent(D_COLOR)) GL11.glColor3d(r, g, b);
        color((float) r, (float) g, (float) b, 1);
    }

    public static void glColor4ub(byte r, byte g, byte b, byte a) {
        if (off()) {
            GL11.glColor4ub(r, g, b, a);
            return;
        }
        if (!deferCurrent(D_COLOR)) GL11.glColor4ub(r, g, b, a);
        color((r & 255) / 255f, (g & 255) / 255f, (b & 255) / 255f, (a & 255) / 255f);
    }

    public static void glColor3ub(byte r, byte g, byte b) {
        if (off()) {
            GL11.glColor3ub(r, g, b);
            return;
        }
        if (!deferCurrent(D_COLOR)) GL11.glColor3ub(r, g, b);
        color((r & 255) / 255f, (g & 255) / 255f, (b & 255) / 255f, 1);
    }

    public static void glNormal3f(float x, float y, float z) {
        if (off()) {
            GL11.glNormal3f(x, y, z);
            return;
        }
        if (!deferCurrent(D_NORMAL)) GL11.glNormal3f(x, y, z);
        state.putFloat(NORMAL, x);
        state.putFloat(NORMAL + 4, y);
        state.putFloat(NORMAL + 8, z);
        ringDirty |= R_NORMAL;
        if ((valid & VALID_NORMAL) == 0) state.putInt(VALID, valid |= VALID_NORMAL);
    }

    private static boolean lightCoord(int target, float s, float t) {
        if (target != 0x84c1) return false; // Other units keep their coordinates in OpenGL.
        state.putFloat(LIGHT_TEX_COORD, s);
        state.putFloat(LIGHT_TEX_COORD + 4, t);
        ringDirty |= R_LIGHT_COORD;
        if ((valid & VALID_LIGHT_COORD) == 0) state.putInt(VALID, valid |= VALID_LIGHT_COORD);
        return true;
    }

    public static void glMultiTexCoord2f(int target, float s, float t) {
        if (off()) {
            GL13.glMultiTexCoord2f(target, s, t);
            return;
        }
        if (lightCoord(target, s, t) ? !deferCurrent(D_LIGHT_COORD) : !headless) GL13.glMultiTexCoord2f(target, s, t);
    }

    public static void glMultiTexCoord2fARB(int target, float s, float t) {
        if (off()) {
            ARBMultitexture.glMultiTexCoord2fARB(target, s, t);
            return;
        }
        if (lightCoord(target, s, t) ? !deferCurrent(D_LIGHT_COORD) : !headless)
            ARBMultitexture.glMultiTexCoord2fARB(target, s, t);
    }

    /** An OpenGL draw from arrays or a list may have replaced the current color, normal and coordinates. */
    public static void drew() {
        // A draw stored in a display list does not run until the list is called.
        if (Thread.currentThread() != thread || compiling || (valid & VALID_CURRENT) == 0) return;
        state.putInt(VALID, valid &= ~VALID_CURRENT);
        glDirty &= ~(D_COLOR | D_NORMAL | D_LIGHT_COORD); // OpenGL now holds the only copy.
    }

    private static final FloatBuffer floats = BufferUtils.createFloatBuffer(16);
    private static final IntBuffer ints = BufferUtils.createIntBuffer(16);
    private static final ByteBuffer bytes = BufferUtils.createByteBuffer(16);

    private static void readFloats(int name, int at, int count) {
        floats.clear();
        GL11.glGetFloat(name, floats);
        for (int i = 0; i < count; ++i) state.putFloat(at + i * 4, floats.get(i));
    }

    /** Read back whichever current attributes only OpenGL knows. */
    private static void pullCurrent() {
        if (headless || compiling) return; // A list being compiled would swallow the unit switch.
        if ((valid & VALID_COLOR) == 0) { readFloats(0x0b00, COLOR, 4); ringDirty |= R_COLOR; }
        if ((valid & VALID_NORMAL) == 0) { readFloats(0x0b02, NORMAL, 3); ringDirty |= R_NORMAL; }
        if ((valid & VALID_LIGHT_COORD) == 0) {
            if (Matrices.glUnit != 1) GL13.glActiveTexture(0x84c0 + (Matrices.glUnit = 1));
            readFloats(0x0b03, LIGHT_TEX_COORD, 2);
            ringDirty |= R_LIGHT_COORD;
            if (!skip) Matrices.syncSelectors();
        }
        state.putInt(VALID, valid |= VALID_CURRENT);
    }

    /** The current color as four floats at the start of the buffer, without an OpenGL query when it is known. */
    static void currentColor(FloatBuffer out) {
        if (!live()) {
            GL11.glGetFloat(0x0b00, out);
            return;
        }
        if ((valid & VALID_COLOR) == 0) {
            if (compiling) {
                GL11.glGetFloat(0x0b00, out);
                return;
            }
            pullCurrent();
        } else ++servedReads;
        for (int i = 0; i < 4; ++i) out.put(i, state.getFloat(COLOR + i * 4));
    }

    /** The GL_TEXTURE_2D binding of the active unit. */
    static int boundTexture() {
        int unit = Matrices.unit;
        if (live() && unit >= 0 && unit < Matrices.UNITS) {
            ++servedReads;
            return bound[unit];
        }
        if (live() && skip) syncTextureToGL();
        return GL11.glGetInteger(0x8069);
    }

    // ---- Fog ----

    private static void fog(int name, float value) {
        if (name == 0x0b63) state.putFloat(FOG_PARAMS, value);
        else if (name == 0x0b64) state.putFloat(FOG_PARAMS + 4, value);
        else if (value >= 0) state.putFloat(FOG_PARAMS + 8, value);
        ringDirty |= R_FOG;
    }

    private static boolean fogMode(int name, int value) {
        if (name == 0x0b65) {
            if (value == 0x2601 || value == 0x0800 || value == 0x0801) {
                state.putInt(FOG_MODE, value);
                ringDirty |= R_FOG;
            }
            return true;
        }
        if (name == 0x855a) {
            // NV_fog_distance. Without the extension OpenGL rejects the call.
            if (fogDistance && (value == 0x855b || value == 0x855c || value == 0x2502)) {
                fogDistanceMode = value;
                state.putFloat(FOG_PARAMS + 12, value == 0x855b ? 1 : 0);
                ringDirty |= R_FOG;
            }
            return true;
        }
        return false;
    }

    public static void glFogi(int name, int value) {
        if (off()) {
            GL11.glFogi(name, value);
            return;
        }
        boolean scalar = name == 0x0b62 || name == 0x0b63 || name == 0x0b64;
        if (!scalar && !fogMode(name, value)) {
            if (!headless) GL11.glFogi(name, value); // A parameter this renderer does not use.
            return;
        }
        if (scalar) fog(name, value);
        if (skip) glDirty |= D_FOG;
        else GL11.glFogi(name, value);
    }

    public static void glFogf(int name, float value) {
        if (off()) {
            GL11.glFogf(name, value);
            return;
        }
        boolean scalar = name == 0x0b62 || name == 0x0b63 || name == 0x0b64;
        if (!scalar && !fogMode(name, (int) value)) {
            if (!headless) GL11.glFogf(name, value);
            return;
        }
        if (scalar) fog(name, value);
        if (skip) glDirty |= D_FOG;
        else GL11.glFogf(name, value);
    }

    public static void glFog(int name, FloatBuffer values) {
        if (off()) {
            GL11.glFog(name, values);
            return;
        }
        int at = values.position();
        if (name == 0x0b66 && values.remaining() >= 4) {
            for (int i = 0; i < 4; ++i) state.putFloat(FOG_COLOR + i * 4, clamp(values.get(at + i)));
            ringDirty |= R_FOG;
        } else if ((name == 0x0b62 || name == 0x0b63 || name == 0x0b64) && values.remaining() >= 4) {
            fog(name, values.get(at));
        } else if (values.remaining() < 4 || !fogMode(name, (int) values.get(at))) {
            if (!headless) GL11.glFog(name, values);
            return;
        }
        if (skip) glDirty |= D_FOG;
        else GL11.glFog(name, values);
    }

    // ---- Lighting ----

    /** Write one light as the renderer consumes it: a unit direction and the diffuse red. */
    private static void storeLight(int index) {
        int from = index * 4, at = index == 0 ? LIGHT0 : LIGHT1;
        float x = lightEye[from], y = lightEye[from + 1], z = lightEye[from + 2];
        float length = (float) Math.sqrt(x * x + y * y + z * z);
        if (length > 0) {
            x /= length;
            y /= length;
            z /= length;
        }
        state.putFloat(at, x);
        state.putFloat(at + 4, y);
        state.putFloat(at + 8, z);
        state.putFloat(at + 12, lightDiffuse[from]);
        ringDirty |= R_LIGHTS;
    }

    private static final float[] eye = new float[4];

    public static void glLight(int light, int name, FloatBuffer values) {
        if (off()) {
            GL11.glLight(light, name, values);
            return;
        }
        int index = light - 0x4000, at = values.position();
        boolean position = name == 0x1203;
        if (index < 0 || index > 1 || (!position && name != 0x1201) || values.remaining() < 4) {
            if (headless) return;
            if (skip) Matrices.syncToGL(); // Positions and directions take the current model-view matrix.
            GL11.glLight(light, name, values);
            return;
        }
        if (position) {
            Matrices.toEye(values.get(at), values.get(at + 1), values.get(at + 2), values.get(at + 3), eye);
            System.arraycopy(eye, 0, lightEye, index * 4, 4);
        } else {
            for (int i = 0; i < 4; ++i) lightDiffuse[index * 4 + i] = values.get(at + i);
        }
        storeLight(index);
        if (skip) glDirty |= D_LIGHTS;
        else GL11.glLight(light, name, values);
    }

    public static void glLightModel(int name, FloatBuffer values) {
        if (off()) {
            GL11.glLightModel(name, values);
            return;
        }
        if (name != 0x0b53 || values.remaining() < 4) {
            if (!headless) GL11.glLightModel(name, values);
            return;
        }
        int at = values.position();
        for (int i = 0; i < 4; ++i) state.putFloat(AMBIENT + i * 4, values.get(at + i));
        ringDirty |= R_LIGHTS;
        if (skip) glDirty |= D_LIGHTS;
        else GL11.glLightModel(name, values);
    }

    // ---- Textures ----

    private static boolean envMode(int mode) {
        return mode == 0x2100 || mode == 0x2101 || mode == 0x0be2 || mode == 0x1e01 || mode == 0x0104 || mode == 0x8570;
    }

    /** Only the lightmap unit's mode, RGB combine function and constant color are shadowed. */
    private static boolean env(int target, int name, int value) {
        if (target != 0x2300 || Matrices.unit != 1) return false;
        if (name == 0x2200) {
            if (envMode(value)) {
                state.putInt(TEX_ENV_MODE, value);
                ringDirty |= R_TEX_ENV;
            }
            return true;
        }
        if (name == 0x8571) {
            state.putInt(TEX_ENV_COMBINE_RGB, value);
            ringDirty |= R_TEX_ENV;
            return true;
        }
        return false;
    }

    public static void glTexEnvi(int target, int name, int value) {
        if (off()) {
            GL11.glTexEnvi(target, name, value);
            return;
        }
        if (!env(target, name, value)) {
            if (owned()) GL11.glTexEnvi(target, name, value);
        } else if (skip) glDirty |= D_TEX_ENV;
        else GL11.glTexEnvi(target, name, value);
    }

    public static void glTexEnvf(int target, int name, float value) {
        if (off()) {
            GL11.glTexEnvf(target, name, value);
            return;
        }
        if (!env(target, name, (int) value)) {
            if (owned()) GL11.glTexEnvf(target, name, value);
        } else if (skip) glDirty |= D_TEX_ENV;
        else GL11.glTexEnvf(target, name, value);
    }

    public static void glTexEnv(int target, int name, FloatBuffer values) {
        if (off()) {
            GL11.glTexEnv(target, name, values);
            return;
        }
        int at = values.position();
        boolean shadowed = target == 0x2300 && Matrices.unit == 1 && values.remaining() >= 4;
        if (shadowed && name == 0x2201) {
            for (int i = 0; i < 4; ++i) state.putFloat(TEX_ENV_COLOR + i * 4, clamp(values.get(at + i)));
            ringDirty |= R_TEX_ENV;
        } else if (!shadowed || !env(target, name, (int) values.get(at))) {
            if (owned()) GL11.glTexEnv(target, name, values);
            return;
        }
        if (skip) glDirty |= D_TEX_ENV;
        else GL11.glTexEnv(target, name, values);
    }

    private static boolean validTexGenMode(int coordIdx, int mode) {
        if (mode == 0x2400 || mode == 0x2401) return true; // GL_EYE_LINEAR, GL_OBJECT_LINEAR
        if (mode == 0x2402) return coordIdx <= 1; // GL_SPHERE_MAP (S, T)
        return (mode == 0x8511 || mode == 0x8512) && coordIdx <= 2; // GL_NORMAL_MAP, GL_REFLECTION_MAP (S, T, R)
    }

    private static void storeTexGen(int c) {
        int mode = texGenMode[c];
        state.putInt(TEXGEN_MODE + c * 4, mode);
        float[] src = mode == 0x2401 ? texGenObjPlane : texGenEyePlane;
        int at = TEXGEN_PLANE + c * 16, off = c * 4;
        for (int j = 0; j < 4; ++j) state.putFloat(at + j * 4, src[off + j]);
        ringDirty |= R_TEXGEN;
    }

    /** Invert a column-major 4x4 matrix in double precision. Returns false if singular. */
    static boolean invert4x4(float[] src, double[] inv) {
        double m0 = src[0],  m1 = src[1],  m2 = src[2],  m3 = src[3];
        double m4 = src[4],  m5 = src[5],  m6 = src[6],  m7 = src[7];
        double m8 = src[8],  m9 = src[9],  m10 = src[10], m11 = src[11];
        double m12 = src[12], m13 = src[13], m14 = src[14], m15 = src[15];

        inv[0] = m5 * m10 * m15 - m5 * m11 * m14 - m9 * m6 * m15
                + m9 * m7 * m14 + m13 * m6 * m11 - m13 * m7 * m10;
        inv[4] = -m4 * m10 * m15 + m4 * m11 * m14 + m8 * m6 * m15
                - m8 * m7 * m14 - m12 * m6 * m11 + m12 * m7 * m10;
        inv[8] = m4 * m9 * m15 - m4 * m11 * m13 - m8 * m5 * m15
                + m8 * m7 * m13 + m12 * m5 * m11 - m12 * m7 * m9;
        inv[12] = -m4 * m9 * m14 + m4 * m10 * m13 + m8 * m5 * m14
                - m8 * m6 * m13 - m12 * m5 * m10 + m12 * m6 * m9;

        inv[1] = -m1 * m10 * m15 + m1 * m11 * m14 + m9 * m2 * m15
                - m9 * m3 * m14 - m13 * m2 * m11 + m13 * m3 * m10;
        inv[5] = m0 * m10 * m15 - m0 * m11 * m14 - m8 * m2 * m15
                + m8 * m3 * m14 + m12 * m2 * m11 - m12 * m3 * m10;
        inv[9] = -m0 * m9 * m15 + m0 * m11 * m13 + m8 * m1 * m15
                - m8 * m3 * m13 - m12 * m1 * m11 + m12 * m3 * m9;
        inv[13] = m0 * m9 * m14 - m0 * m10 * m13 - m8 * m1 * m14
                + m8 * m2 * m13 + m12 * m1 * m10 - m12 * m2 * m9;

        inv[2] = m1 * m6 * m15 - m1 * m7 * m14 - m5 * m2 * m15
                + m5 * m3 * m14 + m13 * m2 * m7 - m13 * m3 * m6;
        inv[6] = -m0 * m6 * m15 + m0 * m7 * m14 + m4 * m2 * m15
                - m4 * m3 * m14 - m12 * m2 * m7 + m12 * m3 * m6;
        inv[10] = m0 * m5 * m15 - m0 * m7 * m13 - m4 * m1 * m15
                + m4 * m3 * m13 + m12 * m1 * m7 - m12 * m3 * m5;
        inv[14] = -m0 * m5 * m14 + m0 * m6 * m13 + m4 * m1 * m14
                - m4 * m2 * m13 - m12 * m1 * m6 + m12 * m2 * m5;

        inv[3] = -m1 * m6 * m11 + m1 * m7 * m10 + m5 * m2 * m11
                - m5 * m3 * m10 - m9 * m2 * m7 + m9 * m3 * m6;
        inv[7] = m0 * m6 * m11 - m0 * m7 * m10 - m4 * m2 * m11
                + m4 * m3 * m10 + m8 * m2 * m7 - m8 * m3 * m6;
        inv[11] = -m0 * m5 * m11 + m0 * m7 * m9 + m4 * m1 * m11
                - m4 * m3 * m9 - m8 * m1 * m7 + m8 * m3 * m5;
        inv[15] = m0 * m5 * m10 - m0 * m6 * m9 - m4 * m1 * m10
                + m4 * m2 * m9 + m8 * m1 * m6 - m8 * m2 * m5;

        double det = m0 * inv[0] + m1 * inv[4] + m2 * inv[8] + m3 * inv[12];
        if (!Double.isFinite(det) || Math.abs(det) <= 1e-30) return false;
        double scale = 1.0 / det;
        for (int i = 0; i < 16; ++i) inv[i] *= scale;
        return true;
    }

    /** Transform a GL_EYE_PLANE row vector p by M^{-1}: p_eye = p * M^{-1}. */
    private static boolean transformEyePlane(float[] mv, float p0, float p1, float p2, float p3,
                                             float[] out, int outOff) {
        if (!invert4x4(mv, texGenInv)) return false;
        double[] inv = texGenInv;
        out[outOff]     = (float) (p0 * inv[0]  + p1 * inv[1]  + p2 * inv[2]  + p3 * inv[3]);
        out[outOff + 1] = (float) (p0 * inv[4]  + p1 * inv[5]  + p2 * inv[6]  + p3 * inv[7]);
        out[outOff + 2] = (float) (p0 * inv[8]  + p1 * inv[9]  + p2 * inv[10] + p3 * inv[11]);
        out[outOff + 3] = (float) (p0 * inv[12] + p1 * inv[13] + p2 * inv[14] + p3 * inv[15]);
        return true;
    }

    public static void glTexGeni(int coord, int pname, int param) {
        if (off()) {
            GL11.glTexGeni(coord, pname, param);
            return;
        }
        int c = coord - 0x2000;
        if (!SHADOW_TEXGEN || Matrices.unit != 0 || c < 0 || c > 3 || pname != 0x2500) {
            if (owned()) GL11.glTexGeni(coord, pname, param);
            return;
        }
        if (!validTexGenMode(c, param)) {
            if (!skip && !headless) GL11.glTexGeni(coord, pname, param);
            return;
        }
        if (texGenMode[c] != param) {
            texGenMode[c] = param;
            storeTexGen(c);
        }
        if (skip) glDirty |= D_TEXGEN;
        else if (!headless) GL11.glTexGeni(coord, pname, param);
    }

    public static void glTexGen(int coord, int pname, FloatBuffer params) {
        if (off()) {
            GL11.glTexGen(coord, pname, params);
            return;
        }
        int c = coord - 0x2000;
        if (!SHADOW_TEXGEN || Matrices.unit != 0 || c < 0 || c > 3 || params == null) {
            if (owned()) {
                if (skip && pname == 0x2502) Matrices.syncToGL();
                GL11.glTexGen(coord, pname, params);
            }
            return;
        }
        int at = params.position();
        if (pname == 0x2500) {
            if (params.remaining() < 1) {
                if (owned()) GL11.glTexGen(coord, pname, params);
                return;
            }
            int mode = (int) params.get(at);
            if (validTexGenMode(c, mode)) {
                if (texGenMode[c] != mode) {
                    texGenMode[c] = mode;
                    storeTexGen(c);
                }
                if (skip) glDirty |= D_TEXGEN;
                else if (!headless) GL11.glTexGen(coord, pname, params);
            } else if (!skip && !headless) {
                GL11.glTexGen(coord, pname, params);
            }
            return;
        }
        if ((pname != 0x2501 && pname != 0x2502) || params.remaining() < 4) {
            if (owned()) GL11.glTexGen(coord, pname, params);
            return;
        }
        float p0 = params.get(at), p1 = params.get(at + 1), p2 = params.get(at + 2), p3 = params.get(at + 3);
        if (pname == 0x2501) {
            int off = c * 4;
            texGenObjPlane[off] = p0;
            texGenObjPlane[off + 1] = p1;
            texGenObjPlane[off + 2] = p2;
            texGenObjPlane[off + 3] = p3;
            if (texGenMode[c] == 0x2401) storeTexGen(c);
            if (skip) glDirty |= D_TEXGEN;
            else if (!headless) GL11.glTexGen(coord, pname, params);
            return;
        }
        Matrices.modelView(texGenMv);
        if (!transformEyePlane(texGenMv, p0, p1, p2, p3, texGenEyePlane, c * 4)) {
            if (!headless) {
                if (skip) syncToGL();
                GL11.glTexGen(coord, pname, params);
                floats.clear();
                GL11.glGetTexGen(coord, 0x2502, floats);
                floats.get(texGenEyePlane, c * 4, 4);
                if (texGenMode[c] == 0x2400) storeTexGen(c);
            }
            return;
        }
        if (texGenMode[c] == 0x2400) storeTexGen(c);
        if (skip) glDirty |= D_TEXGEN;
        else if (!headless) GL11.glTexGen(coord, pname, params);
    }

    public static void glBindTexture(int target, int id) {
        lastTexParamNoOp = false;
        if (off()) {
            GL11.glBindTexture(target, id);
            return;
        }
        int unit = Matrices.unit;
        if (target != 0x0de1 || unit < 0 || unit >= Matrices.UNITS) {
            if (owned()) GL11.glBindTexture(target, id);
            return;
        }
        if (bound[unit] != id) ringDirty |= (unit == 0 ? R_TEX0 : R_TEX1);
        bound[unit] = id;
        state.putInt(unit == 0 ? BOUND_TEX0 : BOUND_TEX1, id);
        if (!skip) {
            GL11.glBindTexture(target, id);
            glBound[unit] = id;
        }
    }

    private static void deleted(int id) {
        for (int unit = 0; unit < Matrices.UNITS; ++unit) {
            if (bound[unit] == id) {
                bound[unit] = 0;
                state.putInt(unit == 0 ? BOUND_TEX0 : BOUND_TEX1, 0);
                ringDirty |= (unit == 0 ? R_TEX0 : R_TEX1);
            }
            if (glBound[unit] == id) glBound[unit] = 0;
        }
        if (id >= 0 && id < filters.length) filters[id] = 0;
        if (id >= 0 && id < glFilters.length) glFilters[id] = 0;
        if (id >= 0 && id < wraps.length) wraps[id] = 0;
        lastTexParamNoOp = false;
    }

    /** OpenGL unbinds a deleted texture from every unit of the current context. */
    public static void glDeleteTextures(int id) {
        if (Thread.currentThread() == thread && id != 0) deleted(id);
        if (!headless) GL11.glDeleteTextures(id);
    }

    public static void glDeleteTextures(IntBuffer ids) {
        if (Thread.currentThread() == thread)
            for (int i = ids.position(); i < ids.limit(); ++i) if (ids.get(i) != 0) deleted(ids.get(i));
        if (!headless) GL11.glDeleteTextures(ids);
    }

    // Minification and magnification filters (min << 16 | mag) and wrap modes
    // (wrapS << 16 | wrapT), by texture name. Zero in a 16-bit half means unknown.
    private static int[] filters = new int[0], glFilters = new int[0], wraps = new int[0];
    private static boolean filtersDeferred;
    private static boolean lastTexParamNoOp;
    private static final int MAX_FILTERED = 1 << 20;

    private static int filteredTexture() {
        int unit = Matrices.unit;
        return live() && unit >= 0 && unit < Matrices.UNITS ? bound[unit] : 0;
    }

    private static boolean validTexParam(int name, int value) {
        switch (name) {
            case 0x2800: // GL_TEXTURE_MAG_FILTER
                return value == 0x2600 || value == 0x2601;
            case 0x2801: // GL_TEXTURE_MIN_FILTER
                return value == 0x2600 || value == 0x2601 || (value >= 0x2700 && value <= 0x2703);
            case 0x2802: // GL_TEXTURE_WRAP_S
            case 0x2803: // GL_TEXTURE_WRAP_T
                return value == 0x2900 || value == 0x2901 || value == 0x812d || value == 0x812f || value == 0x8370;
            default:
                return false;
        }
    }

    private static int cachedTexParam(int id, int name) {
        switch (name) {
            case 0x2800: return id < filters.length ? (filters[id] & 0xFFFF) : 0;
            case 0x2801: return id < filters.length ? (filters[id] >>> 16) : 0;
            case 0x2802: return id < wraps.length ? (wraps[id] >>> 16) : 0;
            case 0x2803: return id < wraps.length ? (wraps[id] & 0xFFFF) : 0;
            default: return 0;
        }
    }

    private static void recordTexParam(int id, int name, int value) {
        if (name == 0x2800 || name == 0x2801) {
            if (id >= filters.length) filters = java.util.Arrays.copyOf(filters, Math.max(id + 1, filters.length * 2));
            if (id >= glFilters.length) glFilters = java.util.Arrays.copyOf(glFilters, filters.length);
            int cur = filters[id];
            int next = name == 0x2801 ? ((value << 16) | (cur & 0xFFFF)) : ((cur & 0xFFFF0000) | value);
            filters[id] = next;
            glFilters[id] = next;
        } else {
            if (id >= wraps.length) wraps = java.util.Arrays.copyOf(wraps, Math.max(id + 1, wraps.length * 2));
            int cur = wraps[id];
            wraps[id] = name == 0x2802 ? ((value << 16) | (cur & 0xFFFF)) : ((cur & 0xFFFF0000) | value);
        }
    }

    static boolean consumeTexParamNoOp() {
        boolean v = lastTexParamNoOp;
        lastTexParamNoOp = false;
        return v;
    }

    static long samplerDedupes() { return samplerDedupes; }

    /** The bound texture already has exactly these filters, by this class's own record. */
    static boolean sameFilters(int min, int mag) {
        int id = filteredTexture();
        if (id <= 0 || id >= filters.length || filters[id] != (min << 16 | mag)) return false;
        ++filterDedupes;
        if (verify) {
            if (skip) syncTextureToGL();
            int realMin = GL11.glGetTexParameteri(0x0de1, 0x2801), realMag = GL11.glGetTexParameteri(0x0de1, 0x2800);
            if (realMin != min || realMag != mag)
                throw new AssertionError("Shadow filters of texture " + id + " " + min + "/" + mag + " != "
                        + realMin + "/" + realMag);
            ++filterChecks;
        }
        return true;
    }

    static void filtersSet(int min, int mag) { filtersSet(min, mag, true); }

    static void filtersSet(int min, int mag, boolean glSynced) {
        lastTexParamNoOp = false;
        int id = filteredTexture();
        if (id <= 0 || id >= MAX_FILTERED) return;
        if (id >= filters.length) filters = java.util.Arrays.copyOf(filters, Math.max(id + 1, filters.length * 2));
        int packed = min << 16 | mag;
        filters[id] = packed;
        if (glSynced) {
            if (id >= glFilters.length) glFilters = java.util.Arrays.copyOf(glFilters, filters.length);
            glFilters[id] = packed;
        } else {
            filtersDeferred = true;
        }
    }

    private static void filtersChanged(int target) {
        if (target != 0x0de1) return;
        int unit = Matrices.unit;
        if (unit < 0 || unit >= Matrices.UNITS) {
            java.util.Arrays.fill(filters, 0);
            java.util.Arrays.fill(glFilters, 0);
            java.util.Arrays.fill(wraps, 0);
            filtersDeferred = false;
        } else {
            int id = bound[unit];
            if (id > 0 && id < filters.length) filters[id] = 0;
            if (id > 0 && id < glFilters.length) glFilters[id] = 0;
            if (id > 0 && id < wraps.length) wraps[id] = 0;
        }
    }

    // Sampler state stays in OpenGL; cache MIN/MAG/WRAP_S/WRAP_T to skip no-op calls.
    public static void glTexParameteri(int target, int name, int value) {
        lastTexParamNoOp = false;
        if (!off()) {
            int id = target == 0x0de1 ? filteredTexture() : 0;
            boolean tracked = SAMPLER_DEDUPE && id > 0 && id < MAX_FILTERED && validTexParam(name, value);
            if (tracked && cachedTexParam(id, name) == value) {
                if (verify || Vulkan.audit()) {
                    if (!headless) {
                        if (skip) syncTextureToGL();
                        int real = GL11.glGetTexParameteri(0x0de1, name);
                        if (real != value)
                            throw new AssertionError("Shadow texParam 0x" + Integer.toHexString(name)
                                    + " of texture " + id + " " + value + " != " + real);
                        ++samplerChecks;
                    }
                }
                if (!Vulkan.audit()) {
                    ++samplerDedupes;
                    lastTexParamNoOp = true;
                    return;
                }
            }
            CommandRing.flush(CommandRing.FLUSH_SHADOW);
            syncTextureToGL();
            if (tracked) {
                recordTexParam(id, name, value);
            } else {
                filtersChanged(target);
            }
        }
        if (!headless) GL11.glTexParameteri(target, name, value);
    }

    public static void glTexParameterf(int target, int name, float value) {
        lastTexParamNoOp = false;
        if (!off()) {
            CommandRing.flush(CommandRing.FLUSH_SHADOW);
            syncTextureToGL();
            filtersChanged(target);
        }
        if (!headless) GL11.glTexParameterf(target, name, value);
    }

    public static void glTexParameter(int target, int name, FloatBuffer values) {
        lastTexParamNoOp = false;
        if (!off()) {
            CommandRing.flush(CommandRing.FLUSH_SHADOW);
            syncTextureToGL();
            filtersChanged(target);
        }
        if (!headless) GL11.glTexParameter(target, name, values);
    }

    public static void glTexParameter(int target, int name, IntBuffer values) {
        lastTexParamNoOp = false;
        if (!off()) {
            CommandRing.flush(CommandRing.FLUSH_SHADOW);
            syncTextureToGL();
            filtersChanged(target);
        }
        if (!headless) GL11.glTexParameter(target, name, values);
    }

    // ---- Attribute stack ----

    private static final int CURRENT_BIT = 0x1, LIGHTING_BIT = 0x40, DEPTH_BUFFER_BIT = 0x100, VIEWPORT_BIT = 0x800,
            TRANSFORM_BIT = 0x1000, ENABLE_BIT = 0x2000, COLOR_BUFFER_BIT = 0x4000, TEXTURE_BIT = 0x40000;
    // Line, polygon, fog and scissor groups also hold shadowed state, but
    // nothing in the game saves them. They take the OpenGL round trip.
    private static final int UNSUPPORTED_BITS = 0x4 | 0x8 | 0x80 | 0x80000;
    private static final int FALLBACK = -1;
    private static final int ATTRIB_FLOATS = 16;
    private static final int ATTRIB_TEXGEN_FLOATS = 32;
    private static int attribLimit = 16, attribDepth;
    private static int[] attribMask = new int[16], attribInts = new int[16 * 8];
    private static int[] attribTexGenModes = new int[16 * 4];
    private static byte[] attribState = new byte[16 * STATE_BYTES];
    private static float[] attribLights = new float[16 * ATTRIB_FLOATS];
    private static float[] attribTexGenPlanes = new float[16 * ATTRIB_TEXGEN_FLOATS];

    private static void attribCapacity(int levels) {
        if (attribMask.length >= levels) return;
        attribMask = java.util.Arrays.copyOf(attribMask, levels);
        attribInts = java.util.Arrays.copyOf(attribInts, levels * 8);
        attribTexGenModes = java.util.Arrays.copyOf(attribTexGenModes, levels * 4);
        attribState = java.util.Arrays.copyOf(attribState, levels * STATE_BYTES);
        attribLights = java.util.Arrays.copyOf(attribLights, levels * ATTRIB_FLOATS);
        attribTexGenPlanes = java.util.Arrays.copyOf(attribTexGenPlanes, levels * ATTRIB_TEXGEN_FLOATS);
    }

    public static void glPushAttrib(int mask) {
        if (off()) {
            GL11.glPushAttrib(mask);
            return;
        }
        boolean native_ = (mask & UNSUPPORTED_BITS) == 0;
        // OpenGL keeps its own copy too: state outside this class is saved only there.
        if (skip && !native_) syncToGL();
        if (!headless) GL11.glPushAttrib(mask);
        if (attribDepth >= attribLimit) return; // GL_STACK_OVERFLOW leaves the stack alone.
        int level = attribDepth++;
        attribMask[level] = native_ ? mask : FALLBACK;
        if (!native_) return;
        for (int i = 0; i < STATE_BYTES; ++i) attribState[level * STATE_BYTES + i] = state.get(i);
        System.arraycopy(lightEye, 0, attribLights, level * ATTRIB_FLOATS, 8);
        System.arraycopy(lightDiffuse, 0, attribLights, level * ATTRIB_FLOATS + 8, 8);
        System.arraycopy(texGenMode, 0, attribTexGenModes, level * 4, 4);
        System.arraycopy(texGenObjPlane, 0, attribTexGenPlanes, level * ATTRIB_TEXGEN_FLOATS, 16);
        System.arraycopy(texGenEyePlane, 0, attribTexGenPlanes, level * ATTRIB_TEXGEN_FLOATS + 16, 16);
        int at = level * 8;
        attribInts[at] = enable;
        attribInts[at + 1] = valid;
        attribInts[at + 2] = bound[0];
        attribInts[at + 3] = bound[1];
        attribInts[at + 4] = Matrices.mode;
        attribInts[at + 5] = Matrices.unit;
    }

    private static void restore(int level, int from, int to) {
        for (int i = from; i < to; ++i) state.put(i, attribState[level * STATE_BYTES + i]);
    }

    public static void glPopAttrib() {
        if (off()) {
            GL11.glPopAttrib();
            return;
        }
        if (attribDepth <= 0) { // GL_STACK_UNDERFLOW changes nothing.
            if (!skip) GL11.glPopAttrib();
            return;
        }
        int level = --attribDepth, mask = attribMask[level];
        if (mask == FALLBACK) {
            if (headless) return;
            syncToGL();
            GL11.glPopAttrib();
            pull(true);
            return;
        }
        if (!headless) GL11.glPopAttrib();
        int at = level * 8, saved = attribInts[at], bits = 0;
        if ((mask & CURRENT_BIT) != 0) {
            restore(level, COLOR, FOG_MODE);
            valid = (valid & ~VALID_CURRENT) | (attribInts[at + 1] & VALID_CURRENT);
            state.putInt(VALID, valid);
        }
        if ((mask & LIGHTING_BIT) != 0) {
            bits |= ENABLE_LIGHTING | ENABLE_LIGHT0 | ENABLE_LIGHT1 | ENABLE_COLOR_MATERIAL;
            restore(level, AMBIENT, TEX_ENV_MODE);
            restore(level, SHADE_MODEL, LOGIC_OP);
            restore(level, COLOR_MATERIAL_FACE, TEXGEN_MODE);
            System.arraycopy(attribLights, level * ATTRIB_FLOATS, lightEye, 0, 8);
            System.arraycopy(attribLights, level * ATTRIB_FLOATS + 8, lightDiffuse, 0, 8);
        }
        if ((mask & DEPTH_BUFFER_BIT) != 0) {
            bits |= ENABLE_DEPTH_TEST;
            restore(level, DEPTH_FUNC, CULL_MODE);
        }
        if ((mask & VIEWPORT_BIT) != 0) restore(level, VIEWPORT, SCISSOR);
        if ((mask & TRANSFORM_BIT) != 0) {
            bits |= ENABLE_NORMALIZE | ENABLE_RESCALE_NORMAL;
            Matrices.mode = attribInts[at + 4];
        }
        if ((mask & COLOR_BUFFER_BIT) != 0) {
            bits |= ENABLE_ALPHA_TEST | ENABLE_BLEND | ENABLE_COLOR_LOGIC_OP;
            restore(level, ALPHA_FUNC, DEPTH_FUNC);
            restore(level, COLOR_MASK, POLYGON_OFFSET_FACTOR);
            restore(level, LOGIC_OP, COLOR_MATERIAL_FACE);
        }
        if ((mask & TEXTURE_BIT) != 0) {
            bits |= ENABLE_UNIT0 | ENABLE_UNIT1;
            restore(level, TEX_ENV_MODE, VIEWPORT);
            restore(level, TEX_ENV_COMBINE_RGB, SHADE_MODEL);
            System.arraycopy(attribTexGenModes, level * 4, texGenMode, 0, 4);
            System.arraycopy(attribTexGenPlanes, level * ATTRIB_TEXGEN_FLOATS, texGenObjPlane, 0, 16);
            System.arraycopy(attribTexGenPlanes, level * ATTRIB_TEXGEN_FLOATS + 16, texGenEyePlane, 0, 16);
            for (int i = 0; i < 4; ++i) storeTexGen(i);
            bound[0] = attribInts[at + 2];
            bound[1] = attribInts[at + 3];
            Matrices.unit = attribInts[at + 5];
            java.util.Arrays.fill(filters, 0); // The bound textures get their old parameters back.
            java.util.Arrays.fill(glFilters, 0);
            java.util.Arrays.fill(wraps, 0);
            filtersDeferred = false;
            lastTexParamNoOp = false;
        }
        if ((mask & ENABLE_BIT) != 0) bits = -1;
        enable = (enable & ~bits) | (saved & bits);
        state.putInt(ENABLE, enable);
        ringDirty = R_ALL;
        Matrices.reselect();
        if (skip) {
            // OpenGL went back to whatever it held at the push, which this class no longer tracks.
            glDirty = D_ALL;
            glEnable = ~enable;
            glBound[0] = glBound[1] = -1;
            Matrices.glMode = Matrices.glUnit = -1;
        } else {
            glEnable = enable;
            glBound[0] = bound[0];
            glBound[1] = bound[1];
            Matrices.glMode = Matrices.mode;
            Matrices.glUnit = Matrices.unit;
        }
    }

    static int attribDepth() { return attribDepth; }
    /** True when no untracked glPushAttrib is active on OpenGL's stack. */
    static boolean clearShadowValid() { return live() && GL11.glGetInteger(0x0bb0) == attribDepth; }
    /** Whether a mask is restored from the shadow's own copy rather than read back from OpenGL. */
    static boolean attribShadowed(int mask) { return (mask & UNSUPPORTED_BITS) == 0; }

    // ---- Display lists and draws that stay in OpenGL ----

    private static final BitSet tainted = new BitSet();
    private static boolean compiling, immediate;
    private static int compilingList;

    /**
     * OpenGL began compiling a list. State calls are stored in it rather
     * than applied, so the shadow ignores them and remembers that playing
     * the list changes state.
     */
    static void listBegin(int id, int mode) {
        if (Thread.currentThread() != thread || id < 0) return;
        tainted.clear(id);
        compilingList = id;
        if (mode == 0x1300) compiling = true;
        else tainted.set(id);
    }

    static boolean listChangesState(int id) { return id >= 0 && tainted.get(id); }

    static void listEnd() {
        if (Thread.currentThread() == thread) compiling = false;
    }

    static void listsDeleted(int id, int count) {
        if (Thread.currentThread() == thread && id >= 0 && count > 0) tainted.clear(id, id + count);
    }

    /** OpenGL played a list. */
    static void called(int id) {
        if (Thread.currentThread() != thread || compiling) return;
        if (id >= 0 && tainted.get(id)) pullFromGL();
        else drew();
    }

    public static void glNewList(int id, int mode) {
        syncToGL(); // Nothing can be caught up once OpenGL starts storing calls.
        GL11.glNewList(id, mode);
        listBegin(id, mode);
    }

    public static void glEndList() {
        GL11.glEndList();
        listEnd();
    }

    public static void glCallList(int id) {
        if (off()) {
            GL11.glCallList(id);
            return;
        }
        syncToGL();
        GL11.glCallList(id);
        called(id);
    }

    /** Before an OpenGL glBegin: its vertices take every attribute as it is set. */
    public static void beginImmediate() {
        if (Thread.currentThread() != thread) return;
        syncToGL();
        immediate = true;
    }

    public static void endImmediate() {
        if (Thread.currentThread() == thread) immediate = false;
    }

    // ---- Queries ----

    private static final FloatBuffer check = BufferUtils.createFloatBuffer(16);

    public static void glGetFloat(int name, FloatBuffer out) {
        if (live()) {
            if (Matrices.get(name, out)) {
                ++servedReads;
                if (!verify) return;
                if (skip) syncToGL();
                check.clear();
                GL11.glGetFloat(name, check);
                for (int i = 0; i < 16; ++i) {
                    float mine = out.get(out.position() + i), error = Math.abs(mine - check.get(i));
                    if (error > Matrices.worst) Matrices.worst = error;
                    if (!(error <= EPSILON))
                        throw new AssertionError("Shadow matrix 0x" + Integer.toHexString(name) + "[" + i + "] "
                                + mine + " != " + check.get(i));
                }
                return;
            }
            if (skip) syncToGL();
        }
        GL11.glGetFloat(name, out);
    }

    public static void glGetInteger(int name, IntBuffer out) {
        if (live()) {
            if (name == 0x0ba2 && out.remaining() >= 4) {
                for (int i = 0; i < 4; ++i) out.put(out.position() + i, state.getInt(VIEWPORT + i * 4));
                ++servedReads;
                if (!verify) return;
                if (skip) syncToGL();
                ints.clear();
                GL11.glGetInteger(name, ints);
                for (int i = 0; i < 4; ++i)
                    if (ints.get(i) != out.get(out.position() + i))
                        throw new AssertionError("Shadow viewport[" + i + "] " + out.get(out.position() + i)
                                + " != " + ints.get(i));
                return;
            }
            if (skip) syncToGL();
        }
        GL11.glGetInteger(name, out);
    }

    public static int glGetInteger(int name) {
        if (live()) {
            int unit = Matrices.unit;
            if (name == 0x8069 && unit >= 0 && unit < Matrices.UNITS) return bound[unit];
            if (name == 0x0ba0) return Matrices.mode;
            if (name == 0x84e0) return 0x84c0 + unit;
            if (name == 0x0b45) return state.getInt(CULL_MODE);
            if (name == 0x0b46) return state.getInt(FRONT_FACE);
            if (skip) syncToGL();
        }
        return GL11.glGetInteger(name);
    }

    // ---- OpenGL catch-up ----

    private static void put(int at, int count) {
        floats.clear();
        for (int i = 0; i < count; ++i) floats.put(state.getFloat(at + i * 4));
        while (floats.position() < 4) floats.put(0);
        floats.flip();
    }

    private static void syncEnables() {
        int changed = enable ^ glEnable;
        for (int bits = changed & ~(ENABLE_UNIT0 | ENABLE_UNIT1); bits != 0; bits &= bits - 1)
            toggle(Integer.lowestOneBit(bits));
        for (int unit = 0; unit < Matrices.UNITS; ++unit) {
            int bits = changed & (unit == 0 ? ENABLE_UNIT0 : ENABLE_UNIT1);
            if (bits == 0) continue;
            if (Matrices.glUnit != unit) GL13.glActiveTexture(0x84c0 + (Matrices.glUnit = unit));
            for (; bits != 0; bits &= bits - 1) toggle(Integer.lowestOneBit(bits));
        }
        glEnable = enable;
    }

    private static void toggle(int bit) {
        int cap;
        switch (bit) {
            case ENABLE_CULL_FACE: cap = 0x0b44; break;
            case ENABLE_TEXTURE0: case ENABLE_TEXTURE1: cap = 0x0de1; break;
            case ENABLE_LIGHTING: cap = 0x0b50; break;
            case ENABLE_LIGHT0: cap = 0x4000; break;
            case ENABLE_LIGHT1: cap = 0x4001; break;
            case ENABLE_ALPHA_TEST: cap = 0x0bc0; break;
            case ENABLE_DEPTH_TEST: cap = 0x0b71; break;
            case ENABLE_BLEND: cap = 0x0be2; break;
            case ENABLE_FOG: cap = 0x0b60; break;
            case ENABLE_COLOR_MATERIAL: cap = 0x0b57; break;
            case ENABLE_RESCALE_NORMAL: cap = 0x803a; break;
            case ENABLE_NORMALIZE: cap = 0x0ba1; break;
            case ENABLE_POLYGON_OFFSET_FILL: cap = 0x8037; break;
            case ENABLE_SCISSOR_TEST: cap = 0x0c11; break;
            case ENABLE_TEX_GEN_S: cap = 0x0c60; break;
            case ENABLE_TEX_GEN_T: cap = 0x0c61; break;
            case ENABLE_TEX_GEN_R: cap = 0x0c62; break;
            case ENABLE_TEX_GEN_Q: cap = 0x0c63; break;
            case ENABLE_COLOR_LOGIC_OP: cap = 0x0bf2; break;
            default: return;
        }
        if ((enable & bit) != 0) GL11.glEnable(cap);
        else GL11.glDisable(cap);
    }

    private static void syncGroups(int dirty) {
        if ((dirty & D_LIGHTS) != 0) {
            // Stored positions are already in eye space.
            Matrices.identityForLights();
            for (int index = 0; index < 2; ++index) {
                floats.clear();
                floats.put(lightEye, index * 4, 4).flip();
                GL11.glLight(0x4000 + index, 0x1203, floats);
                floats.clear();
                floats.put(lightDiffuse, index * 4, 4).flip();
                GL11.glLight(0x4000 + index, 0x1201, floats);
            }
            put(AMBIENT, 4);
            GL11.glLightModel(0x0b53, floats);
        }
        if ((dirty & D_ALPHA) != 0) GL11.glAlphaFunc(state.getInt(ALPHA_FUNC), state.getFloat(ALPHA_REF));
        if ((dirty & D_DEPTH) != 0) {
            GL11.glDepthFunc(state.getInt(DEPTH_FUNC));
            GL11.glDepthMask(state.getInt(DEPTH_MASK) != 0);
        }
        if ((dirty & D_CULL) != 0) {
            GL11.glCullFace(state.getInt(CULL_MODE));
            GL11.glFrontFace(state.getInt(FRONT_FACE));
        }
        if ((dirty & D_COLOR_MASK) != 0) {
            int mask = state.getInt(COLOR_MASK);
            GL11.glColorMask((mask & 1) != 0, (mask & 2) != 0, (mask & 4) != 0, (mask & 8) != 0);
        }
        if ((dirty & D_BLEND) != 0)
            GL14.glBlendFuncSeparate(state.getInt(BLEND_SRC), state.getInt(BLEND_DST), state.getInt(BLEND_SRC_A),
                    state.getInt(BLEND_DST_A));
        if ((dirty & D_POLYGON_OFFSET) != 0)
            GL11.glPolygonOffset(state.getFloat(POLYGON_OFFSET_FACTOR), state.getFloat(POLYGON_OFFSET_UNITS));
        if ((dirty & D_LINE) != 0) GL11.glLineWidth(state.getFloat(LINE_WIDTH));
        if ((dirty & D_COLOR) != 0)
            GL11.glColor4f(state.getFloat(COLOR), state.getFloat(COLOR + 4), state.getFloat(COLOR + 8),
                    state.getFloat(COLOR + 12));
        if ((dirty & D_NORMAL) != 0)
            GL11.glNormal3f(state.getFloat(NORMAL), state.getFloat(NORMAL + 4), state.getFloat(NORMAL + 8));
        if ((dirty & D_LIGHT_COORD) != 0)
            GL13.glMultiTexCoord2f(0x84c1, state.getFloat(LIGHT_TEX_COORD), state.getFloat(LIGHT_TEX_COORD + 4));
        if ((dirty & D_FOG) != 0) {
            GL11.glFogi(0x0b65, state.getInt(FOG_MODE));
            put(FOG_COLOR, 4);
            GL11.glFog(0x0b66, floats);
            GL11.glFogf(0x0b63, state.getFloat(FOG_PARAMS));
            GL11.glFogf(0x0b64, state.getFloat(FOG_PARAMS + 4));
            GL11.glFogf(0x0b62, state.getFloat(FOG_PARAMS + 8));
            if (fogDistance) GL11.glFogi(0x855a, fogDistanceMode);
        }
        if ((dirty & D_TEX_ENV) != 0) {
            if (Matrices.glUnit != 1) GL13.glActiveTexture(0x84c0 + (Matrices.glUnit = 1));
            GL11.glTexEnvi(0x2300, 0x2200, state.getInt(TEX_ENV_MODE));
            GL11.glTexEnvi(0x2300, 0x8571, state.getInt(TEX_ENV_COMBINE_RGB));
            put(TEX_ENV_COLOR, 4);
            GL11.glTexEnv(0x2300, 0x2201, floats);
        }
        if ((dirty & D_VIEWPORT) != 0)
            GL11.glViewport(state.getInt(VIEWPORT), state.getInt(VIEWPORT + 4), state.getInt(VIEWPORT + 8),
                    state.getInt(VIEWPORT + 12));
        if ((dirty & D_SCISSOR) != 0)
            GL11.glScissor(state.getInt(SCISSOR), state.getInt(SCISSOR + 4), state.getInt(SCISSOR + 8),
                    state.getInt(SCISSOR + 12));
        if ((dirty & D_MISC) != 0) {
            GL11.glShadeModel(state.getInt(SHADE_MODEL));
            GL11.glLogicOp(state.getInt(LOGIC_OP));
            GL11.glColorMaterial(state.getInt(COLOR_MATERIAL_FACE), state.getInt(COLOR_MATERIAL_MODE));
        }
        if ((dirty & D_TEXGEN) != 0 && SHADOW_TEXGEN) {
            if (Matrices.glUnit != 0) GL13.glActiveTexture(0x84c0 + (Matrices.glUnit = 0));
            // Stored eye planes are already transformed into eye space.
            Matrices.identityForLights();
            for (int i = 0; i < 4; ++i) {
                int coord = 0x2000 + i;
                GL11.glTexGeni(coord, 0x2500, texGenMode[i]);
                floats.clear();
                floats.put(texGenObjPlane, i * 4, 4).flip();
                GL11.glTexGen(coord, 0x2501, floats);
                floats.clear();
                floats.put(texGenEyePlane, i * 4, 4).flip();
                GL11.glTexGen(coord, 0x2502, floats);
            }
        }
    }

    /**
     * Give OpenGL every value it has not been sent. Called before anything
     * that makes OpenGL read state this class holds: a draw, a query, a
     * call outside the shadowed set. Free when nothing was skipped.
     */
    public static void syncToGL() {
        if (!skip || headless || compiling || Thread.currentThread() != thread) return;
        CommandRing.flush(CommandRing.FLUSH_SHADOW);
        ++syncs;
        int dirty = glDirty;
        glDirty = 0;
        if (dirty != 0) syncGroups(dirty);
        if (enable != glEnable) syncEnables();
        if (filtersDeferred) {
            if (glFilters.length < filters.length) glFilters = java.util.Arrays.copyOf(glFilters, filters.length);
            for (int id = 1; id < filters.length; ++id) {
                int packed = filters[id], glPacked = glFilters[id];
                if (packed == 0 || glPacked == packed) continue;
                int min = packed >>> 16, mag = packed & 0xFFFF;
                if (Matrices.glUnit != 0) GL13.glActiveTexture(0x84c0 + (Matrices.glUnit = 0));
                if (glBound[0] != id) GL11.glBindTexture(0x0de1, glBound[0] = id);
                if (min != 0 && min != (glPacked >>> 16)) GL11.glTexParameteri(0x0de1, 0x2801, min);
                if (mag != 0 && mag != (glPacked & 0xFFFF)) GL11.glTexParameteri(0x0de1, 0x2800, mag);
                glFilters[id] = packed;
            }
            filtersDeferred = false;
        }
        for (int unit = 0; unit < Matrices.UNITS; ++unit) {
            if (bound[unit] == glBound[unit]) continue;
            if (Matrices.glUnit != unit) GL13.glActiveTexture(0x84c0 + (Matrices.glUnit = unit));
            GL11.glBindTexture(0x0de1, glBound[unit] = bound[unit]);
        }
        Matrices.syncToGL();
    }

    /** The cheaper form for calls that only address the active unit's bound texture. */
    public static void syncTextureToGL() {
        if (!skip || headless || compiling || Thread.currentThread() != thread) return;
        Matrices.syncSelectors();
        int unit = Matrices.unit;
        if (unit >= 0 && unit < Matrices.UNITS && bound[unit] != glBound[unit])
            GL11.glBindTexture(0x0de1, glBound[unit] = bound[unit]);
        if (filtersDeferred && unit >= 0 && unit < Matrices.UNITS) {
            int id = bound[unit];
            if (id > 0 && id < filters.length && filters[id] != 0
                    && (id >= glFilters.length || glFilters[id] != filters[id])) {
                int packed = filters[id];
                int glPacked = id < glFilters.length ? glFilters[id] : 0;
                int min = packed >>> 16, mag = packed & 0xFFFF;
                if (min != 0 && min != (glPacked >>> 16)) GL11.glTexParameteri(0x0de1, 0x2801, min);
                if (mag != 0 && mag != (glPacked & 0xFFFF)) GL11.glTexParameteri(0x0de1, 0x2800, mag);
                if (id >= glFilters.length) glFilters = java.util.Arrays.copyOf(glFilters, filters.length);
                glFilters[id] = packed;
            }
        }
    }

    /** Copy the current matrices into the block and resolve any value left in OpenGL. */
    public static void flush() {
        if (!live()) return;
        if ((valid & VALID_CURRENT) != VALID_CURRENT) pullCurrent();
        Matrices.flush(state);
        if (flushedMode != Matrices.mode) state.putInt(MATRIX_MODE, flushedMode = Matrices.mode);
        if (flushedUnit != Matrices.unit) state.putInt(ACTIVE_TEXTURE, flushedUnit = Matrices.unit);
    }

    // ---- OpenGL read-back ----

    private static int integer(int name) { return GL11.glGetInteger(name); }

    private static void readInts(int name, int at, int count) {
        ints.clear();
        GL11.glGetInteger(name, ints);
        for (int i = 0; i < count; ++i) state.putInt(at + i * 4, ints.get(i));
    }

    private static int capabilities(int[] caps, int[] bits) {
        int result = 0;
        for (int i = 0; i < caps.length; ++i) if (GL11.glIsEnabled(caps[i])) result |= bits[i];
        return result;
    }

    private static final int[] GLOBAL_CAPS = {0x0b44, 0x0b50, 0x4000, 0x4001, 0x0bc0, 0x0b71, 0x0be2, 0x0b60,
            0x0b57, 0x803a, 0x0ba1, 0x8037, 0x0c11, 0x0bf2};
    private static final int[] GLOBAL_BITS = {ENABLE_CULL_FACE, ENABLE_LIGHTING, ENABLE_LIGHT0, ENABLE_LIGHT1,
            ENABLE_ALPHA_TEST, ENABLE_DEPTH_TEST, ENABLE_BLEND, ENABLE_FOG, ENABLE_COLOR_MATERIAL,
            ENABLE_RESCALE_NORMAL, ENABLE_NORMALIZE, ENABLE_POLYGON_OFFSET_FILL, ENABLE_SCISSOR_TEST,
            ENABLE_COLOR_LOGIC_OP};
    private static final int[] UNIT0_CAPS = {0x0de1, 0x0c60, 0x0c61, 0x0c62, 0x0c63};
    private static final int[] UNIT0_BITS = {ENABLE_TEXTURE0, ENABLE_TEX_GEN_S, ENABLE_TEX_GEN_T, ENABLE_TEX_GEN_R,
            ENABLE_TEX_GEN_Q};
    private static final int[] UNIT1_CAPS = {0x0de1}, UNIT1_BITS = {ENABLE_TEXTURE1};

    /**
     * Replace the whole shadow with what OpenGL holds. Used once when the
     * renderer starts and after any call whose effect is not modeled here.
     */
    public static void pullFromGL() {
        if (Thread.currentThread() != thread || compiling || headless) return;
        if (skip) syncToGL(); // Values OpenGL has not received yet would otherwise be lost.
        pull(true);
    }

    private static void pull(boolean keepLower) {
        ++pulls;
        Matrices.pullFromGL(keepLower);
        int unit = Matrices.unit;
        int bits = capabilities(GLOBAL_CAPS, GLOBAL_BITS);
        state.putInt(ALPHA_FUNC, integer(0x0bc1));
        state.putFloat(ALPHA_REF, GL11.glGetFloat(0x0bc2));
        state.putInt(DEPTH_FUNC, integer(0x0b74));
        state.putInt(DEPTH_MASK, GL11.glGetBoolean(0x0b72) ? 1 : 0);
        state.putInt(CULL_MODE, integer(0x0b45));
        state.putInt(FRONT_FACE, integer(0x0b46));
        bytes.clear();
        GL11.glGetBoolean(0x0c23, bytes);
        int mask = 0;
        for (int i = 0; i < 4; ++i) if (bytes.get(i) != 0) mask |= 1 << i;
        state.putInt(COLOR_MASK, mask);
        state.putInt(BLEND_SRC, integer(0x80c9));
        state.putInt(BLEND_DST, integer(0x80c8));
        state.putInt(BLEND_SRC_A, integer(0x80cb));
        state.putInt(BLEND_DST_A, integer(0x80ca));
        state.putFloat(POLYGON_OFFSET_FACTOR, GL11.glGetFloat(0x8038));
        state.putFloat(POLYGON_OFFSET_UNITS, GL11.glGetFloat(0x2a00));
        state.putFloat(LINE_WIDTH, GL11.glGetFloat(0x0b21));
        readFloats(0x0b00, COLOR, 4);
        readFloats(0x0b02, NORMAL, 3);
        state.putInt(FOG_MODE, integer(0x0b65));
        readFloats(0x0b66, FOG_COLOR, 4);
        state.putFloat(FOG_PARAMS, GL11.glGetFloat(0x0b63));
        state.putFloat(FOG_PARAMS + 4, GL11.glGetFloat(0x0b64));
        state.putFloat(FOG_PARAMS + 8, GL11.glGetFloat(0x0b62));
        fogDistance = GLContext.getCapabilities().GL_NV_fog_distance;
        fogDistanceMode = fogDistance ? integer(0x855a) : 0x855c;
        state.putFloat(FOG_PARAMS + 12, fogDistanceMode == 0x855b ? 1 : 0);
        readFloats(0x0b53, AMBIENT, 4);
        for (int index = 0; index < 2; ++index) {
            floats.clear();
            GL11.glGetLight(0x4000 + index, 0x1203, floats);
            floats.get(lightEye, index * 4, 4);
            floats.clear();
            GL11.glGetLight(0x4000 + index, 0x1201, floats);
            floats.get(lightDiffuse, index * 4, 4);
            storeLight(index);
        }
        readInts(0x0ba2, VIEWPORT, 4);
        readInts(0x0c10, SCISSOR, 4);
        ints.clear();
        GL11.glGetInteger(0x0d3a, ints);
        maxViewportWidth = ints.get(0);
        maxViewportHeight = ints.get(1);
        state.putInt(SHADE_MODEL, integer(0x0b54));
        state.putInt(LOGIC_OP, integer(0x0bf0));
        state.putInt(COLOR_MATERIAL_FACE, integer(0x0b55));
        state.putInt(COLOR_MATERIAL_MODE, integer(0x0b56));
        if (unit != 0) GL13.glActiveTexture(0x84c0);
        bits |= capabilities(UNIT0_CAPS, UNIT0_BITS);
        bound[0] = glBound[0] = integer(0x8069);
        for (int i = 0; i < 4; ++i) {
            int coord = 0x2000 + i;
            texGenMode[i] = GL11.glGetTexGeni(coord, 0x2500);
            floats.clear();
            GL11.glGetTexGen(coord, 0x2501, floats);
            floats.get(texGenObjPlane, i * 4, 4);
            floats.clear();
            GL11.glGetTexGen(coord, 0x2502, floats);
            floats.get(texGenEyePlane, i * 4, 4);
            storeTexGen(i);
        }
        GL13.glActiveTexture(0x84c1);
        bits |= capabilities(UNIT1_CAPS, UNIT1_BITS);
        bound[1] = glBound[1] = integer(0x8069);
        readFloats(0x0b03, LIGHT_TEX_COORD, 2);
        state.putInt(TEX_ENV_MODE, GL11.glGetTexEnvi(0x2300, 0x2200));
        state.putInt(TEX_ENV_COMBINE_RGB, GL11.glGetTexEnvi(0x2300, 0x8571));
        floats.clear();
        GL11.glGetTexEnv(0x2300, 0x2201, floats);
        for (int i = 0; i < 4; ++i) state.putFloat(TEX_ENV_COLOR + i * 4, floats.get(i));
        if (unit != 1) GL13.glActiveTexture(0x84c0 + unit);
        state.putInt(BOUND_TEX0, bound[0]);
        state.putInt(BOUND_TEX1, bound[1]);
        enable = glEnable = bits;
        state.putInt(ENABLE, bits);
        valid = VALID_LIVE | VALID_CURRENT | (SHADOW_TEXGEN ? VALID_TEXGEN : 0);
        state.putInt(VALID, valid);
        glDirty = 0;
        ringDirty = R_ALL;
        java.util.Arrays.fill(filters, 0);
        java.util.Arrays.fill(glFilters, 0);
        java.util.Arrays.fill(wraps, 0);
        filtersDeferred = false;
        lastTexParamNoOp = false;
        int limit = integer(0x0d35), depth = integer(0x0bb0);
        if (limit > 0) {
            attribLimit = limit;
            attribCapacity(limit);
        }
        if (depth != attribDepth) {
            // Groups pushed where the shadow could not see them come back through OpenGL.
            attribDepth = Math.min(depth, attribLimit);
            for (int i = 0; i < attribDepth; ++i) attribMask[i] = FALLBACK;
        }
        flushedMode = flushedUnit = -1;
        live = true;
        flush();
    }

    // ---- Audit ----

    private static void same(StringBuilder errors, String label, int mine, int theirs) {
        if (mine != theirs)
            errors.append(label).append(' ').append(mine).append(" != ").append(theirs).append("; ");
    }

    private static void same(StringBuilder errors, String label, int at, int name, int count) {
        ints.clear();
        GL11.glGetInteger(name, ints);
        for (int i = 0; i < count; ++i) same(errors, label + '[' + i + ']', state.getInt(at + i * 4), ints.get(i));
    }

    private static void near(StringBuilder errors, String label, float mine, float theirs) {
        if (!(Math.abs(mine - theirs) <= EPSILON))
            errors.append(label).append(' ').append(mine).append(" != ").append(theirs).append("; ");
    }

    private static void near(StringBuilder errors, String label, int at, int name, int count) {
        floats.clear();
        GL11.glGetFloat(name, floats);
        for (int i = 0; i < count; ++i) near(errors, label + '[' + i + ']', state.getFloat(at + i * 4), floats.get(i));
    }

    private static final StringBuilder errors = new StringBuilder();

    /**
     * Compare the complete shadow with OpenGL: integers, enables and
     * bindings exactly, floats within EPSILON. Any difference means a state
     * call reached OpenGL without passing through this class.
     */
    public static void verifyAgainstGL() {
        // OpenGL answers no queries inside glBegin, and stores selector changes while it compiles a list.
        if (!live() || compiling || immediate) return;
        flush(); // First: reading a current attribute back moves OpenGL's active unit.
        if (skip) syncToGL();
        StringBuilder e = errors;
        e.setLength(0);
        Matrices.verify(e);
        int unit = GL11.glGetInteger(0x84e0) - 0x84c0;
        int real = capabilities(GLOBAL_CAPS, GLOBAL_BITS);
        same(e, "alphaFunc", state.getInt(ALPHA_FUNC), integer(0x0bc1));
        near(e, "alphaRef", state.getFloat(ALPHA_REF), GL11.glGetFloat(0x0bc2));
        same(e, "depthFunc", state.getInt(DEPTH_FUNC), integer(0x0b74));
        same(e, "depthMask", state.getInt(DEPTH_MASK), GL11.glGetBoolean(0x0b72) ? 1 : 0);
        same(e, "cullMode", state.getInt(CULL_MODE), integer(0x0b45));
        same(e, "frontFace", state.getInt(FRONT_FACE), integer(0x0b46));
        bytes.clear();
        GL11.glGetBoolean(0x0c23, bytes);
        int mask = 0;
        for (int i = 0; i < 4; ++i) if (bytes.get(i) != 0) mask |= 1 << i;
        same(e, "colorMask", state.getInt(COLOR_MASK), mask);
        same(e, "blendSrc", state.getInt(BLEND_SRC), integer(0x80c9));
        same(e, "blendDst", state.getInt(BLEND_DST), integer(0x80c8));
        same(e, "blendSrcA", state.getInt(BLEND_SRC_A), integer(0x80cb));
        same(e, "blendDstA", state.getInt(BLEND_DST_A), integer(0x80ca));
        near(e, "polygonOffsetFactor", state.getFloat(POLYGON_OFFSET_FACTOR), GL11.glGetFloat(0x8038));
        near(e, "polygonOffsetUnits", state.getFloat(POLYGON_OFFSET_UNITS), GL11.glGetFloat(0x2a00));
        near(e, "lineWidth", state.getFloat(LINE_WIDTH), GL11.glGetFloat(0x0b21));
        near(e, "color", COLOR, 0x0b00, 4);
        near(e, "normal", NORMAL, 0x0b02, 3);
        same(e, "fogMode", state.getInt(FOG_MODE), integer(0x0b65));
        near(e, "fogColor", FOG_COLOR, 0x0b66, 4);
        near(e, "fogStart", state.getFloat(FOG_PARAMS), GL11.glGetFloat(0x0b63));
        near(e, "fogEnd", state.getFloat(FOG_PARAMS + 4), GL11.glGetFloat(0x0b64));
        near(e, "fogDensity", state.getFloat(FOG_PARAMS + 8), GL11.glGetFloat(0x0b62));
        same(e, "fogRadial", (int) state.getFloat(FOG_PARAMS + 12),
                fogDistance && integer(0x855a) == 0x855b ? 1 : 0);
        if (fogDistance) same(e, "fogDistanceMode", fogDistanceMode, integer(0x855a));
        near(e, "ambient", AMBIENT, 0x0b53, 4);
        for (int index = 0; index < 2; ++index) {
            int at = index == 0 ? LIGHT0 : LIGHT1;
            floats.clear();
            GL11.glGetLight(0x4000 + index, 0x1203, floats);
            float x = floats.get(0), y = floats.get(1), z = floats.get(2);
            for (int i = 0; i < 4; ++i)
                near(e, "light" + index + "Position[" + i + ']', lightEye[index * 4 + i], floats.get(i));
            float length = (float) Math.sqrt(x * x + y * y + z * z);
            if (length > 0) {
                near(e, "light" + index + ".x", state.getFloat(at), x / length);
                near(e, "light" + index + ".y", state.getFloat(at + 4), y / length);
                near(e, "light" + index + ".z", state.getFloat(at + 8), z / length);
            }
            floats.clear();
            GL11.glGetLight(0x4000 + index, 0x1201, floats);
            for (int i = 0; i < 4; ++i)
                near(e, "light" + index + "Diffuse[" + i + ']', lightDiffuse[index * 4 + i], floats.get(i));
            near(e, "light" + index + ".diffuse", state.getFloat(at + 12), floats.get(0));
        }
        same(e, "viewport", VIEWPORT, 0x0ba2, 4);
        same(e, "scissor", SCISSOR, 0x0c10, 4);
        same(e, "shadeModel", state.getInt(SHADE_MODEL), integer(0x0b54));
        same(e, "logicOp", state.getInt(LOGIC_OP), integer(0x0bf0));
        same(e, "colorMaterialFace", state.getInt(COLOR_MATERIAL_FACE), integer(0x0b55));
        same(e, "colorMaterialMode", state.getInt(COLOR_MATERIAL_MODE), integer(0x0b56));
        same(e, "attribDepth", attribDepth, integer(0x0bb0));
        if (unit != 0) GL13.glActiveTexture(0x84c0);
        real |= capabilities(UNIT0_CAPS, UNIT0_BITS);
        same(e, "boundTex0", state.getInt(BOUND_TEX0), integer(0x8069));
        if (SHADOW_TEXGEN) {
            for (int i = 0; i < 4; ++i) {
                int coord = 0x2000 + i;
                int realMode = GL11.glGetTexGeni(coord, 0x2500);
                same(e, "texGenMode[" + i + ']', texGenMode[i], realMode);
                same(e, "texGenModeBlock[" + i + ']', state.getInt(TEXGEN_MODE + i * 4), realMode);
                floats.clear();
                GL11.glGetTexGen(coord, 0x2501, floats);
                for (int j = 0; j < 4; ++j)
                    near(e, "texGenObjPlane[" + i + "][" + j + ']', texGenObjPlane[i * 4 + j], floats.get(j));
                floats.clear();
                GL11.glGetTexGen(coord, 0x2502, floats);
                for (int j = 0; j < 4; ++j)
                    near(e, "texGenEyePlane[" + i + "][" + j + ']', texGenEyePlane[i * 4 + j], floats.get(j));
                if (realMode == 0x2401 || realMode == 0x2400) {
                    floats.clear();
                    GL11.glGetTexGen(coord, realMode == 0x2401 ? 0x2501 : 0x2502, floats);
                    for (int j = 0; j < 4; ++j)
                        near(e, "texGenPlaneBlock[" + i + "][" + j + ']',
                                state.getFloat(TEXGEN_PLANE + (i * 4 + j) * 4), floats.get(j));
                }
            }
        }
        GL13.glActiveTexture(0x84c1);
        real |= capabilities(UNIT1_CAPS, UNIT1_BITS);
        same(e, "boundTex1", state.getInt(BOUND_TEX1), integer(0x8069));
        near(e, "lightTexCoord", LIGHT_TEX_COORD, 0x0b03, 2);
        same(e, "texEnvMode", state.getInt(TEX_ENV_MODE), GL11.glGetTexEnvi(0x2300, 0x2200));
        same(e, "texEnvCombineRgb", state.getInt(TEX_ENV_COMBINE_RGB), GL11.glGetTexEnvi(0x2300, 0x8571));
        floats.clear();
        GL11.glGetTexEnv(0x2300, 0x2201, floats);
        for (int i = 0; i < 4; ++i)
            near(e, "texEnvColor[" + i + ']', state.getFloat(TEX_ENV_COLOR + i * 4), floats.get(i));
        if (unit != 1) GL13.glActiveTexture(0x84c0 + unit);
        if (real != enable || state.getInt(ENABLE) != enable)
            e.append("enableBits 0x").append(Integer.toHexString(enable)).append(" != 0x")
                    .append(Integer.toHexString(real)).append("; ");
        same(e, "matrixMode block", state.getInt(MATRIX_MODE), Matrices.mode);
        float[] m = matrix;
        Matrices.modelView(m);
        for (int i = 0; i < 16; ++i)
            if (state.getFloat(MODEL_VIEW + i * 4) != m[i]) e.append("modelView block[").append(i).append("]; ");
        Matrices.projection(m);
        for (int i = 0; i < 16; ++i)
            if (state.getFloat(PROJECTION + i * 4) != m[i]) e.append("projection block[").append(i).append("]; ");
        if (e.length() != 0) {
            ++mismatches;
            throw new AssertionError("Shadow state differs from OpenGL: " + e);
        }
        ++verifies;
    }

    private static final float[] matrix = new float[16];

    // Last, so every field above has its initializer applied first.
    static {
        defaults();
    }
}
