package terrain.vulkan;

import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.ARBMultitexture;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;

/**
 * The fixed-function matrix stacks, kept in Java. Every operation repeats
 * Mesa's single-precision arithmetic in the same order, so a stack top equals
 * what glGetFloat would return, without the query.
 *
 * Each level carries a stamp. A push copies it and any change takes a new
 * one, so two equal stamps always name the same matrix.
 *
 * OpenGL receives the same calls unless Shadow.skip is set. While it is, the
 * stacks record which of their levels OpenGL no longer has, and syncToGL
 * replays exactly those.
 */
public final class Matrices {
    public static final int GL_MODELVIEW = 0x1700, GL_PROJECTION = 0x1701, GL_TEXTURE = 0x1702;
    public static final int MODELVIEW_DEPTH = 32, PROJECTION_DEPTH = 8, TEXTURE_DEPTH = 8;
    /** Texture units with a shadowed matrix stack. Others stay in OpenGL. */
    public static final int UNITS = 2;
    private static final int GL_TEXTURE0 = 0x84c0;
    private static final int MODELVIEW_MATRIX = 0x0ba6, PROJECTION_MATRIX = 0x0ba7, TEXTURE_MATRIX = 0x0ba8;
    private static final int CLEAN = Integer.MAX_VALUE;

    private static int stamps;
    private static boolean dirty = true;

    private static int nextStamp() {
        int s = ++stamps;
        return s != 0 ? s : ++stamps;
    }

    static final class Stack {
        final int mode, unit, matrixName, depthName, limitName;
        float[] m;
        int[] stamp;
        /** Levels OpenGL accepts, and the index of the current one. */
        int limit, top;
        /** Levels below this were never seen here. Only OpenGL has them. */
        int floor;
        /** OpenGL's own level, and its lowest level that differs from this stack. */
        int glTop, low = CLEAN;
        /** Stamp last copied into the state block. */
        int flushed;

        Stack(int mode, int unit, int matrixName, int depthName, int limitName, int limit) {
            this.mode = mode;
            this.unit = unit;
            this.matrixName = matrixName;
            this.depthName = depthName;
            this.limitName = limitName;
            resize(limit);
            identity(m, 0);
            stamp[0] = nextStamp();
        }

        void resize(int levels) {
            limit = levels;
            if (m != null && m.length >= levels * 16) return;
            float[] values = new float[levels * 16];
            int[] marks = new int[levels];
            if (m != null) {
                System.arraycopy(m, 0, values, 0, m.length);
                System.arraycopy(stamp, 0, marks, 0, stamp.length);
            }
            m = values;
            stamp = marks;
        }

        /** The current level changed. */
        void touch() {
            stamp[top] = nextStamp();
            dirty = true;
            if (Shadow.skip && low > top) low = top;
        }

        boolean push() {
            if (top + 1 >= limit) return false;
            System.arraycopy(m, top * 16, m, top * 16 + 16, 16);
            stamp[top + 1] = stamp[top];
            ++top;
            if (!Shadow.skip) glTop = top;
            else if (top <= glTop && low > top) low = top;
            return true;
        }

        void read() {
            scratch.clear();
            GL11.glGetFloat(matrixName, scratch);
            scratch.get(m, top * 16, 16);
            stamp[top] = nextStamp();
            dirty = true;
        }

        /** Leave OpenGL with the same levels as this stack, issuing only the calls that differ. */
        void sync() {
            if (low == CLEAN && glTop == top) return;
            select(this);
            replay(OPENGL);
        }

        void replay(Sink out) {
            // Levels below this one exist on both sides and agree.
            int first = Math.min(low, Math.min(top, glTop) + 1);
            if (first > top) {
                for (; glTop > top; --glTop) out.pop();
            } else {
                for (; glTop > first; --glTop) out.pop();
                if (glTop < first) {
                    out.push();
                    ++glTop;
                    if (stamp[first] != stamp[first - 1]) out.load(m, first * 16);
                } else out.load(m, first * 16);
                for (int level = first + 1; level <= top; ++level) {
                    out.push();
                    ++glTop;
                    if (stamp[level] != stamp[level - 1]) out.load(m, level * 16);
                }
            }
            low = CLEAN;
        }

        /** Take the current level from OpenGL. Lower levels survive only if nothing else could have moved them. */
        void pull(boolean keepLower) {
            int levels = GL11.glGetInteger(limitName);
            if (levels > 0) resize(Math.max(levels, top + 1));
            int depth = GL11.glGetInteger(depthName) - 1;
            if (depth < 0 || depth >= limit) depth = 0;
            if (!keepLower || depth != top || floor > top) floor = depth;
            top = glTop = depth;
            low = CLEAN;
            flushed = 0;
            read();
        }
    }

    private static final FloatBuffer scratch = BufferUtils.createFloatBuffer(16);

    /** The three calls that rebuild a stack in OpenGL. */
    interface Sink {
        void push();
        void pop();
        void load(float[] m, int at);
    }

    private static final Sink OPENGL = new Sink() {
        @Override public void push() { GL11.glPushMatrix(); }
        @Override public void pop() { GL11.glPopMatrix(); }
        @Override public void load(float[] m, int at) {
            scratch.clear();
            scratch.put(m, at, 16).flip();
            GL11.glLoadMatrix(scratch);
        }
    };
    private static final float[] product = new float[16], operand = new float[16];
    static final Stack modelView = new Stack(GL_MODELVIEW, 0, MODELVIEW_MATRIX, 0x0ba3, 0x0d36, MODELVIEW_DEPTH);
    static final Stack projection = new Stack(GL_PROJECTION, 0, PROJECTION_MATRIX, 0x0ba4, 0x0d38, PROJECTION_DEPTH);
    static final Stack[] texture = new Stack[UNITS];
    static {
        for (int unit = 0; unit < UNITS; ++unit)
            texture[unit] = new Stack(GL_TEXTURE, unit, TEXTURE_MATRIX, 0x0ba5, 0x0d39, TEXTURE_DEPTH);
    }

    /** Selectors as the game set them, and as OpenGL last received them. */
    static int mode = GL_MODELVIEW, unit, glMode = GL_MODELVIEW, glUnit;
    /** The stack the selectors name, or null for one that only OpenGL holds. */
    private static Stack current = modelView;

    private Matrices() {}

    private static void identity(float[] m, int at) {
        for (int i = 0; i < 16; ++i) m[at + i] = (i & 3) == i >> 2 ? 1 : 0;
    }

    static void reselect() {
        current = mode == GL_MODELVIEW ? modelView : mode == GL_PROJECTION ? projection
                : mode == GL_TEXTURE && unit >= 0 && unit < UNITS ? texture[unit] : null;
    }

    /** Point OpenGL at one stack. */
    private static void select(Stack stack) {
        if (stack.mode == GL_TEXTURE && glUnit != stack.unit) GL13.glActiveTexture(GL_TEXTURE0 + (glUnit = stack.unit));
        if (glMode != stack.mode) GL11.glMatrixMode(glMode = stack.mode);
    }

    /** Give OpenGL the selectors the game last chose. */
    static void syncSelectors() {
        if (Shadow.headless) return;
        if (glMode != mode) GL11.glMatrixMode(glMode = mode);
        if (glUnit != unit) GL13.glActiveTexture(GL_TEXTURE0 + (glUnit = unit));
    }

    /** Bring OpenGL's matrix mode, active texture and all four stacks up to date. */
    static void syncToGL() {
        if (Shadow.headless) return;
        modelView.sync();
        projection.sync();
        for (Stack stack : texture) stack.sync();
        syncSelectors();
    }

    /**
     * A matrix call for a stack only OpenGL holds, such as the texture
     * matrix of a third unit, is about to be forwarded.
     */
    private static boolean foreign() {
        if (Shadow.headless) return false;
        if (Shadow.skip) syncSelectors();
        return true;
    }

    /** Light positions are stored in eye space, so OpenGL takes them under an identity matrix. */
    static void identityForLights() {
        select(modelView);
        GL11.glLoadIdentity();
        if (modelView.low > modelView.glTop) modelView.low = modelView.glTop;
    }

    /** Capture the selectors and current matrices from OpenGL. */
    static void pullFromGL(boolean keepLower) {
        mode = glMode = GL11.glGetInteger(0x0ba0);
        unit = glUnit = GL11.glGetInteger(0x84e0) - GL_TEXTURE0;
        modelView.pull(keepLower);
        projection.pull(keepLower);
        for (Stack stack : texture) {
            if (glUnit != stack.unit) GL13.glActiveTexture(GL_TEXTURE0 + (glUnit = stack.unit));
            stack.pull(keepLower);
        }
        if (glUnit != unit) GL13.glActiveTexture(GL_TEXTURE0 + (glUnit = unit));
        reselect();
    }

    /** Start again from the initial OpenGL state. For tests. */
    static void reset() {
        mode = glMode = GL_MODELVIEW;
        unit = glUnit = 0;
        for (Stack stack : new Stack[] {modelView, projection, texture[0], texture[1]}) {
            stack.resize(stack.mode == GL_MODELVIEW ? MODELVIEW_DEPTH : stack.mode == GL_PROJECTION
                    ? PROJECTION_DEPTH : TEXTURE_DEPTH);
            stack.top = stack.floor = stack.glTop = 0;
            stack.low = CLEAN;
            stack.flushed = 0;
            identity(stack.m, 0);
            stack.stamp[0] = nextStamp();
        }
        dirty = true;
        reselect();
    }

    /** Force the next flush() to rewrite every matrix into the state block. */
    static void invalidateFlush() {
        modelView.flushed = 0;
        projection.flushed = 0;
        texture[0].flushed = 0;
        texture[1].flushed = 0;
        dirty = true;
    }

    public static int matrixMode() { return mode; }
    /** Index of the active texture unit, from zero. */
    public static int activeTexture() { return unit; }
    public static int modelViewStamp() { return modelView.stamp[modelView.top]; }
    public static int projectionStamp() { return projection.stamp[projection.top]; }
    public static int textureStamp(int unit) { return texture[unit].stamp[texture[unit].top]; }
    public static int depth(int mode) {
        return mode == GL_MODELVIEW ? modelView.top + 1 : mode == GL_PROJECTION ? projection.top + 1
                : unit >= 0 && unit < UNITS ? texture[unit].top + 1 : 0;
    }

    /** Copy the current model-view matrix, column-major, into sixteen floats. */
    public static void modelView(float[] out) { System.arraycopy(modelView.m, modelView.top * 16, out, 0, 16); }
    public static void projection(float[] out) { System.arraycopy(projection.m, projection.top * 16, out, 0, 16); }
    public static void texture(int unit, float[] out) {
        System.arraycopy(texture[unit].m, texture[unit].top * 16, out, 0, 16);
    }

    /** Bitwise comparison of the current model-view matrix with an earlier copy. */
    static boolean sameModelView(float[] saved) {
        float[] m = modelView.m;
        int at = modelView.top * 16;
        for (int i = 0; i < 16; ++i)
            if (Float.floatToRawIntBits(m[at + i]) != Float.floatToRawIntBits(saved[i])) return false;
        return true;
    }

    /** As OpenGL transforms a light position when it is specified. */
    static void toEye(float x, float y, float z, float w, float[] out) {
        float[] m = modelView.m;
        int at = modelView.top * 16;
        out[0] = m[at] * x + m[at + 4] * y + m[at + 8] * z + m[at + 12] * w;
        out[1] = m[at + 1] * x + m[at + 5] * y + m[at + 9] * z + m[at + 13] * w;
        out[2] = m[at + 2] * x + m[at + 6] * y + m[at + 10] * z + m[at + 14] * w;
        out[3] = m[at + 3] * x + m[at + 7] * y + m[at + 11] * z + m[at + 15] * w;
    }

    /** Write each matrix that changed since the last call into the state block. */
    static void flush(ByteBuffer state) {
        if (!dirty) return;
        dirty = false;
        flush(state, modelView, Shadow.MODEL_VIEW, Shadow.MODEL_VIEW_STAMP);
        flush(state, projection, Shadow.PROJECTION, Shadow.PROJECTION_STAMP);
        flush(state, texture[0], Shadow.TEX_MATRIX0, Shadow.TEX_MATRIX0_STAMP);
        flush(state, texture[1], Shadow.TEX_MATRIX1, Shadow.TEX_MATRIX1_STAMP);
    }

    private static void flush(ByteBuffer state, Stack stack, int at, int stampAt) {
        int stamp = stack.stamp[stack.top];
        if (stack.flushed == stamp) return;
        stack.flushed = stamp;
        int from = stack.top * 16;
        for (int i = 0; i < 16; ++i) state.putFloat(at + i * 4, stack.m[from + i]);
        state.putInt(stampAt, stamp);
    }

    static void writeModelView(ByteBuffer dst, int pos) { writeMatrix(modelView, dst, pos); }
    static void writeProjection(ByteBuffer dst, int pos) { writeMatrix(projection, dst, pos); }
    static void writeTexture(int unit, ByteBuffer dst, int pos) { writeMatrix(texture[unit], dst, pos); }

    private static void writeMatrix(Stack stack, ByteBuffer dst, int pos) {
        float[] m = stack.m;
        int from = stack.top * 16;
        for (int i = 0; i < 16; ++i) dst.putFloat(pos + i * 4, m[from + i]);
    }

    // ---- Selectors ----

    public static void glMatrixMode(int value) {
        if (Shadow.off()) {
            GL11.glMatrixMode(value);
            return;
        }
        mode = value;
        reselect();
        if (!Shadow.skip) GL11.glMatrixMode(glMode = value);
    }

    public static void glActiveTexture(int texture) {
        if (Shadow.off()) {
            GL13.glActiveTexture(texture);
            return;
        }
        unit = texture - GL_TEXTURE0;
        reselect();
        if (!Shadow.skip) {
            GL13.glActiveTexture(texture);
            glUnit = unit;
        }
    }

    public static void glActiveTextureARB(int texture) {
        if (Shadow.off()) {
            ARBMultitexture.glActiveTextureARB(texture);
            return;
        }
        unit = texture - GL_TEXTURE0;
        reselect();
        if (!Shadow.skip) {
            ARBMultitexture.glActiveTextureARB(texture);
            glUnit = unit;
        }
    }

    // ---- Stack operations ----

    public static void glPushMatrix() {
        if (Shadow.off()) {
            GL11.glPushMatrix();
            return;
        }
        Stack s = current;
        if (s == null) {
            if (foreign()) GL11.glPushMatrix();
            return;
        }
        if (!Shadow.skip) GL11.glPushMatrix();
        s.push(); // A full stack ignores the push, as OpenGL does.
    }

    public static void glPopMatrix() {
        if (Shadow.off()) {
            GL11.glPopMatrix();
            return;
        }
        Stack s = current;
        if (s == null) {
            if (foreign()) GL11.glPopMatrix();
            return;
        }
        if (s.top == 0) { // Underflow leaves the stack alone.
            if (!Shadow.skip) GL11.glPopMatrix();
            return;
        }
        --s.top;
        dirty = true;
        if (s.top < s.floor) {
            // This level was pushed before the stack was first read.
            if (Shadow.skip) {
                select(s);
                for (; s.glTop > s.top; --s.glTop) GL11.glPopMatrix();
                s.low = CLEAN;
            } else {
                GL11.glPopMatrix();
                s.glTop = s.top;
            }
            s.floor = s.top;
            s.read();
            if (Shadow.skip) syncSelectors();
            return;
        }
        if (!Shadow.skip) {
            GL11.glPopMatrix();
            s.glTop = s.top;
        }
    }

    public static void glLoadIdentity() {
        if (Shadow.off()) {
            GL11.glLoadIdentity();
            return;
        }
        Stack s = current;
        if (s == null) {
            if (foreign()) GL11.glLoadIdentity();
            return;
        }
        if (!Shadow.skip) GL11.glLoadIdentity();
        identity(s.m, s.top * 16);
        s.touch();
    }

    public static void glLoadMatrix(FloatBuffer matrix) {
        if (Shadow.off()) {
            GL11.glLoadMatrix(matrix);
            return;
        }
        Stack s = current;
        if (s == null || matrix.remaining() < 16) {
            if (foreign()) GL11.glLoadMatrix(matrix);
            return;
        }
        if (!Shadow.skip) GL11.glLoadMatrix(matrix);
        int at = s.top * 16, from = matrix.position();
        for (int i = 0; i < 16; ++i) s.m[at + i] = matrix.get(from + i);
        s.touch();
    }

    public static void glLoadMatrix(DoubleBuffer matrix) {
        if (Shadow.off()) {
            GL11.glLoadMatrix(matrix);
            return;
        }
        Stack s = current;
        if (s == null || matrix.remaining() < 16) {
            if (foreign()) GL11.glLoadMatrix(matrix);
            return;
        }
        if (!Shadow.skip) GL11.glLoadMatrix(matrix);
        int at = s.top * 16, from = matrix.position();
        for (int i = 0; i < 16; ++i) s.m[at + i] = (float) matrix.get(from + i);
        s.touch();
    }

    public static void glMultMatrix(FloatBuffer matrix) {
        if (Shadow.off()) {
            GL11.glMultMatrix(matrix);
            return;
        }
        Stack s = current;
        if (s == null || matrix.remaining() < 16) {
            if (foreign()) GL11.glMultMatrix(matrix);
            return;
        }
        if (!Shadow.skip) GL11.glMultMatrix(matrix);
        int from = matrix.position();
        for (int i = 0; i < 16; ++i) operand[i] = matrix.get(from + i);
        multiplyGeneral(s);
    }

    public static void glMultMatrix(DoubleBuffer matrix) {
        if (Shadow.off()) {
            GL11.glMultMatrix(matrix);
            return;
        }
        Stack s = current;
        if (s == null || matrix.remaining() < 16) {
            if (foreign()) GL11.glMultMatrix(matrix);
            return;
        }
        if (!Shadow.skip) GL11.glMultMatrix(matrix);
        int from = matrix.position();
        for (int i = 0; i < 16; ++i) operand[i] = (float) matrix.get(from + i);
        multiplyGeneral(s);
    }

    /** Mesa returns early for an identity operand and leaves the matrix untouched. */
    private static void multiplyGeneral(Stack s) {
        float[] b = operand;
        if (b[0] == 1 && b[1] == 0 && b[2] == 0 && b[3] == 0 && b[4] == 0 && b[5] == 1 && b[6] == 0 && b[7] == 0
                && b[8] == 0 && b[9] == 0 && b[10] == 1 && b[11] == 0 && b[12] == 0 && b[13] == 0 && b[14] == 0
                && b[15] == 1) return;
        multiply(s);
    }

    /** top = top * operand, one row at a time and left to right, as in Mesa's matmul4. */
    private static void multiply(Stack s) {
        float[] a = s.m, b = operand, p = product;
        int at = s.top * 16;
        for (int i = 0; i < 4; ++i) {
            float ai0 = a[at + i], ai1 = a[at + 4 + i], ai2 = a[at + 8 + i], ai3 = a[at + 12 + i];
            p[i] = ai0 * b[0] + ai1 * b[1] + ai2 * b[2] + ai3 * b[3];
            p[4 + i] = ai0 * b[4] + ai1 * b[5] + ai2 * b[6] + ai3 * b[7];
            p[8 + i] = ai0 * b[8] + ai1 * b[9] + ai2 * b[10] + ai3 * b[11];
            p[12 + i] = ai0 * b[12] + ai1 * b[13] + ai2 * b[14] + ai3 * b[15];
        }
        System.arraycopy(p, 0, a, at, 16);
        s.touch();
    }

    public static void glTranslatef(float x, float y, float z) {
        if (Shadow.off()) {
            GL11.glTranslatef(x, y, z);
            return;
        }
        Stack s = current;
        if (s == null) {
            if (foreign()) GL11.glTranslatef(x, y, z);
            return;
        }
        if (!Shadow.skip) GL11.glTranslatef(x, y, z);
        translate(s, x, y, z);
    }

    public static void glTranslated(double x, double y, double z) {
        if (Shadow.off()) {
            GL11.glTranslated(x, y, z);
            return;
        }
        Stack s = current;
        if (s == null) {
            if (foreign()) GL11.glTranslated(x, y, z);
            return;
        }
        if (!Shadow.skip) GL11.glTranslated(x, y, z);
        translate(s, (float) x, (float) y, (float) z);
    }

    private static void translate(Stack s, float x, float y, float z) {
        float[] m = s.m;
        int at = s.top * 16;
        m[at + 12] = m[at] * x + m[at + 4] * y + m[at + 8] * z + m[at + 12];
        m[at + 13] = m[at + 1] * x + m[at + 5] * y + m[at + 9] * z + m[at + 13];
        m[at + 14] = m[at + 2] * x + m[at + 6] * y + m[at + 10] * z + m[at + 14];
        m[at + 15] = m[at + 3] * x + m[at + 7] * y + m[at + 11] * z + m[at + 15];
        s.touch();
    }

    public static void glScalef(float x, float y, float z) {
        if (Shadow.off()) {
            GL11.glScalef(x, y, z);
            return;
        }
        Stack s = current;
        if (s == null) {
            if (foreign()) GL11.glScalef(x, y, z);
            return;
        }
        if (!Shadow.skip) GL11.glScalef(x, y, z);
        scale(s, x, y, z);
    }

    public static void glScaled(double x, double y, double z) {
        if (Shadow.off()) {
            GL11.glScaled(x, y, z);
            return;
        }
        Stack s = current;
        if (s == null) {
            if (foreign()) GL11.glScaled(x, y, z);
            return;
        }
        if (!Shadow.skip) GL11.glScaled(x, y, z);
        scale(s, (float) x, (float) y, (float) z);
    }

    private static void scale(Stack s, float x, float y, float z) {
        float[] m = s.m;
        int at = s.top * 16;
        for (int i = 0; i < 4; ++i) {
            m[at + i] *= x;
            m[at + 4 + i] *= y;
            m[at + 8 + i] *= z;
        }
        s.touch();
    }

    public static void glRotatef(float angle, float x, float y, float z) {
        if (Shadow.off()) {
            GL11.glRotatef(angle, x, y, z);
            return;
        }
        Stack s = current;
        if (s == null) {
            if (foreign()) GL11.glRotatef(angle, x, y, z);
            return;
        }
        if (!Shadow.skip) GL11.glRotatef(angle, x, y, z);
        rotate(s, angle, x, y, z);
    }

    public static void glRotated(double angle, double x, double y, double z) {
        if (Shadow.off()) {
            GL11.glRotated(angle, x, y, z);
            return;
        }
        Stack s = current;
        if (s == null) {
            if (foreign()) GL11.glRotated(angle, x, y, z);
            return;
        }
        if (!Shadow.skip) GL11.glRotated(angle, x, y, z);
        rotate(s, (float) angle, (float) x, (float) y, (float) z);
    }

    /** Mesa's _math_matrix_rotate, including its single-axis cases and its minimum axis length. */
    private static void rotate(Stack s, float angle, float x, float y, float z) {
        if (angle == 0) return;
        float radians = (float) (angle * Math.PI / 180.0);
        float sin = (float) Math.sin(radians), cos = (float) Math.cos(radians);
        float[] r = operand;
        identity(r, 0);
        boolean axis = false;
        if (x == 0) {
            if (y == 0) {
                if (z != 0) {
                    axis = true;
                    r[0] = cos;
                    r[5] = cos;
                    if (z < 0) {
                        r[4] = sin;
                        r[1] = -sin;
                    } else {
                        r[4] = -sin;
                        r[1] = sin;
                    }
                }
            } else if (z == 0) {
                axis = true;
                r[0] = cos;
                r[10] = cos;
                if (y < 0) {
                    r[8] = -sin;
                    r[2] = sin;
                } else {
                    r[8] = sin;
                    r[2] = -sin;
                }
            }
        } else if (y == 0 && z == 0) {
            axis = true;
            r[5] = cos;
            r[10] = cos;
            if (x < 0) {
                r[9] = sin;
                r[6] = -sin;
            } else {
                r[9] = -sin;
                r[6] = sin;
            }
        }
        if (!axis) {
            float length = (float) Math.sqrt(x * x + y * y + z * z);
            if (length <= 1.0e-4f) return;
            x /= length;
            y /= length;
            z /= length;
            float xx = x * x, yy = y * y, zz = z * z, xy = x * y, yz = y * z, zx = z * x;
            float xs = x * sin, ys = y * sin, zs = z * sin, rest = 1 - cos;
            r[0] = (rest * xx) + cos;
            r[4] = (rest * xy) - zs;
            r[8] = (rest * zx) + ys;
            r[1] = (rest * xy) + zs;
            r[5] = (rest * yy) + cos;
            r[9] = (rest * yz) - xs;
            r[2] = (rest * zx) - ys;
            r[6] = (rest * yz) + xs;
            r[10] = (rest * zz) + cos;
        }
        multiply(s);
    }

    public static void glOrtho(double left, double right, double bottom, double top, double near, double far) {
        if (Shadow.off()) {
            GL11.glOrtho(left, right, bottom, top, near, far);
            return;
        }
        Stack s = current;
        if (s == null) {
            if (foreign()) GL11.glOrtho(left, right, bottom, top, near, far);
            return;
        }
        if (!Shadow.skip) GL11.glOrtho(left, right, bottom, top, near, far);
        if (left == right || bottom == top || near == far) return; // GL_INVALID_VALUE
        float l = (float) left, r = (float) right, b = (float) bottom, t = (float) top;
        float n = (float) near, f = (float) far;
        float[] o = operand;
        identity(o, 0);
        o[0] = 2 / (r - l);
        o[12] = -(r + l) / (r - l);
        o[5] = 2 / (t - b);
        o[13] = -(t + b) / (t - b);
        o[10] = -2 / (f - n);
        o[14] = -(f + n) / (f - n);
        multiply(s);
    }

    public static void glFrustum(double left, double right, double bottom, double top, double near, double far) {
        if (Shadow.off()) {
            GL11.glFrustum(left, right, bottom, top, near, far);
            return;
        }
        Stack s = current;
        if (s == null) {
            if (foreign()) GL11.glFrustum(left, right, bottom, top, near, far);
            return;
        }
        if (!Shadow.skip) GL11.glFrustum(left, right, bottom, top, near, far);
        if (near <= 0 || far <= 0 || near == far || left == right || top == bottom) return; // GL_INVALID_VALUE
        float l = (float) left, r = (float) right, b = (float) bottom, t = (float) top;
        float n = (float) near, f = (float) far;
        float[] o = operand;
        identity(o, 0);
        o[0] = (2 * n) / (r - l);
        o[5] = (2 * n) / (t - b);
        o[8] = (r + l) / (r - l);
        o[9] = (t + b) / (t - b);
        o[10] = -(f + n) / (f - n);
        o[11] = -1;
        o[14] = -(2 * f * n) / (f - n);
        o[15] = 0;
        multiply(s);
    }

    /**
     * LWJGL's Project.gluPerspective, which lives outside the transformed
     * class loader. It builds this matrix and passes it to glMultMatrix, so
     * OpenGL gets the same call from here.
     */
    public static void gluPerspective(float fovy, float aspect, float near, float far) {
        float radians = fovy / 2 * (float) Math.PI / 180;
        float delta = far - near;
        float sine = (float) Math.sin(radians);
        if (delta == 0 || sine == 0 || aspect == 0) return;
        float cotangent = (float) Math.cos(radians) / sine;
        boolean off = Shadow.off();
        // Another thread's context must not share this thread's scratch storage.
        float[] o = off ? new float[16] : operand;
        identity(o, 0);
        o[0] = cotangent / aspect;
        o[5] = cotangent;
        o[10] = -(far + near) / delta;
        o[11] = -1;
        o[14] = -2 * near * far / delta;
        o[15] = 0;
        Stack s = off ? null : current;
        if (off || (s == null ? foreign() : !Shadow.skip)) {
            FloatBuffer matrix = off ? BufferUtils.createFloatBuffer(16) : scratch;
            matrix.clear();
            matrix.put(o).flip();
            GL11.glMultMatrix(matrix);
        }
        if (s != null) multiplyGeneral(s);
    }

    // ---- Queries ----

    /** The current matrix for a GL_*_MATRIX name, or null when only OpenGL can answer. */
    private static Stack named(int name) {
        if (name == MODELVIEW_MATRIX) return modelView;
        if (name == PROJECTION_MATRIX) return projection;
        return name == TEXTURE_MATRIX && unit >= 0 && unit < UNITS ? texture[unit] : null;
    }

    /** Answer a matrix query from the shadow. False leaves the buffer alone. */
    static boolean get(int name, FloatBuffer out) {
        Stack s = named(name);
        if (s == null || out.remaining() < 16) return false;
        int at = s.top * 16, to = out.position();
        for (int i = 0; i < 16; ++i) out.put(to + i, s.m[at + i]);
        return true;
    }

    static boolean serves(int name) { return named(name) != null; }

    // ---- Audit ----

    private static final FloatBuffer check = BufferUtils.createFloatBuffer(16);
    static float worst;

    private static void compare(Stack s, String label, StringBuilder errors) {
        int depth = GL11.glGetInteger(s.depthName);
        if (depth != s.top + 1) errors.append(label).append(" depth ").append(s.top + 1).append(" != ").append(depth).append("; ");
        check.clear();
        GL11.glGetFloat(s.matrixName, check);
        int at = s.top * 16;
        for (int i = 0; i < 16; ++i) {
            float mine = s.m[at + i], theirs = check.get(i), error = Math.abs(mine - theirs);
            if (error > worst) worst = error;
            if (!(error <= Shadow.EPSILON)) {
                errors.append(label).append('[').append(i).append("] ").append(mine).append(" != ").append(theirs).append("; ");
                break;
            }
        }
    }

    /** Compare selectors, depths and every current matrix with OpenGL. */
    static void verify(StringBuilder errors) {
        int realMode = GL11.glGetInteger(0x0ba0), realUnit = GL11.glGetInteger(0x84e0) - GL_TEXTURE0;
        if (realMode != mode) errors.append("matrixMode ").append(mode).append(" != ").append(realMode).append("; ");
        if (realUnit != unit) errors.append("activeTexture ").append(unit).append(" != ").append(realUnit).append("; ");
        compare(modelView, "modelView", errors);
        compare(projection, "projection", errors);
        int selected = realUnit;
        for (Stack stack : texture) {
            if (selected != stack.unit) GL13.glActiveTexture(GL_TEXTURE0 + (selected = stack.unit));
            compare(stack, "texture" + stack.unit, errors);
        }
        if (selected != realUnit) GL13.glActiveTexture(GL_TEXTURE0 + realUnit);
    }
}
