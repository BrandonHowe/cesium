package terrain.launch;

import java.util.HashMap;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Send OpenGL state and matrix calls through the Java shadow, in every class
 * the launch class loader defines: the game, Forge, OptiFine and other mods.
 *
 * A call the shadow models changes owner and nothing else. A call it does
 * not model stays with LWJGL and gets a hook beside it, chosen by what the
 * call reads or writes, so that OpenGL is brought up to date first and the
 * shadow is refreshed afterwards where that is needed.
 */
public final class ShadowHooks implements Opcodes {
    static final boolean ENABLED = Boolean.getBoolean("nativeterrain.vulkan")
            && !Boolean.getBoolean("nativeterrain.noShadowState");
    private static final String SHADOW = "terrain/vulkan/Shadow", MATRICES = "terrain/vulkan/Matrices";
    private static final String VULKAN = "terrain/vulkan/Vulkan";
    private static final String GL = "org/lwjgl/opengl/", GLU = "org/lwjgl/util/glu/";
    private static final byte[] LWJGL = "org/lwjgl/".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    private static final byte[] OPENGL = "opengl/".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    private static final byte[] UTIL_GLU = "util/glu/".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    /** Calls with an exact counterpart of the same name and descriptor. */
    private static final Map<String, String> MIRROR = new HashMap<>();
    static {
        for (String call : new String[] {
                "glMatrixMode(I)V", "glActiveTexture(I)V", "glActiveTextureARB(I)V", "glPushMatrix()V",
                "glPopMatrix()V", "glLoadIdentity()V", "glLoadMatrix(Ljava/nio/FloatBuffer;)V",
                "glLoadMatrix(Ljava/nio/DoubleBuffer;)V", "glMultMatrix(Ljava/nio/FloatBuffer;)V",
                "glMultMatrix(Ljava/nio/DoubleBuffer;)V", "glTranslatef(FFF)V", "glTranslated(DDD)V",
                "glScalef(FFF)V", "glScaled(DDD)V", "glRotatef(FFFF)V", "glRotated(DDDD)V",
                "glOrtho(DDDDDD)V", "glFrustum(DDDDDD)V", "gluPerspective(FFFF)V"})
            MIRROR.put(call, MATRICES);
        for (String call : new String[] {
                "glEnable(I)V", "glDisable(I)V", "glIsEnabled(I)Z", "glAlphaFunc(IF)V", "glDepthFunc(I)V",
                "glDepthMask(Z)V", "glCullFace(I)V", "glFrontFace(I)V", "glColorMask(ZZZZ)V", "glBlendFunc(II)V",
                "glBlendFuncSeparate(IIII)V", "glBlendFuncSeparateEXT(IIII)V", "glPolygonOffset(FF)V",
                "glLineWidth(F)V", "glShadeModel(I)V", "glLogicOp(I)V", "glColorMaterial(II)V",
                "glViewport(IIII)V", "glScissor(IIII)V", "glColor4f(FFFF)V", "glColor3f(FFF)V",
                "glColor4d(DDDD)V", "glColor3d(DDD)V", "glColor4ub(BBBB)V", "glColor3ub(BBB)V",
                "glNormal3f(FFF)V", "glMultiTexCoord2f(IFF)V", "glMultiTexCoord2fARB(IFF)V", "glFogi(II)V",
                "glFogf(IF)V", "glFog(ILjava/nio/FloatBuffer;)V", "glLight(IILjava/nio/FloatBuffer;)V",
                "glLightModel(ILjava/nio/FloatBuffer;)V", "glTexEnvi(III)V", "glTexEnvf(IIF)V",
                "glTexEnv(IILjava/nio/FloatBuffer;)V", "glBindTexture(II)V", "glDeleteTextures(I)V",
                "glDeleteTextures(Ljava/nio/IntBuffer;)V", "glTexParameteri(III)V", "glTexParameterf(IIF)V",
                "glTexParameter(IILjava/nio/FloatBuffer;)V", "glTexParameter(IILjava/nio/IntBuffer;)V",
                "glPushAttrib(I)V", "glPopAttrib()V", "glGetFloat(ILjava/nio/FloatBuffer;)V",
                "glGetInteger(ILjava/nio/IntBuffer;)V", "glGetInteger(I)I", "glNewList(II)V", "glEndList()V",
                "glCallList(I)V"})
            MIRROR.put(call, SHADOW);
        if (!Boolean.getBoolean("nativeterrain.noShadowTexGen")) {
            MIRROR.put("glTexGeni(III)V", SHADOW);
            MIRROR.put("glTexGen(IILjava/nio/FloatBuffer;)V", SHADOW);
        }
    }

    /** What a call that stays with LWJGL needs from the shadow. */
    enum Kind {
        /** Touches nothing the shadow holds. */
        NONE,
        /** Addresses the active unit's bound texture. */
        TEXTURE,
        /** Reads state the shadow holds. */
        ALL,
        /** Reads it, and may leave a new current color, normal or texture coordinate behind. */
        DRAW,
        /** glBegin and glEnd: the vertices between them take each attribute as it is set. */
        BEGIN, END,
        /** Not classified. OpenGL is synchronized before and read back after. */
        UNKNOWN
    }

    // The first matching prefix decides, so a longer name precedes the shorter one it starts with.
    private static final Object[] KINDS = {
            Kind.NONE, new String[] {"glBeginQuery", "glEndQuery", "glBeginTransformFeedback",
                    "glEndTransformFeedback", "glBeginConditionalRender", "glEndConditionalRender"},
            Kind.TEXTURE, new String[] {"glGenerateMipmap", "glGetTexImage", "glGetCompressedTexImage",
                    "glGetTexLevelParameter", "glGetTexParameter", "glTexImage", "glTexSubImage", "glTexStorage",
                    "glCompressedTex", "glCopyTexImage", "glCopyTexSubImage", "gluBuild"},
            Kind.ALL, new String[] {"glIsEnabled", "glDrawPixels", "glLightf", "glLighti", "glLightModelf",
                    "glLightModeli", "glTexGen", "glMaterial", "glClipPlane", "glReadPixels", "glCopyPixels",
                    "glBitmap", "glRasterPos", "glWindowPos", "glAccum", "glBlitFramebuffer", "glRect"},
            Kind.NONE, new String[] {"glVertex", "glTexCoord", "glColorPointer", "glNormalPointer",
                    "glIndexPointer", "glEdgeFlag", "glFogCoord", "glSecondaryColor", "glInterleavedArrays",
                    "glEnableClientState", "glDisableClientState", "glClientActiveTexture",
                    "glEnableVertexAttribArray", "glDisableVertexAttribArray", "glGetError", "glGetString",
                    "glGen", "glIs", "glFlush", "glFinish", "glBindBuffer", "glBufferData", "glBufferSubData",
                    "glDeleteBuffers", "glMapBuffer", "glUnmapBuffer", "glGetBuffer", "glDeleteLists",
                    "glUniform", "glUseProgram", "glCreate", "glShaderSource", "glCompileShader", "glAttach",
                    "glDetach", "glLinkProgram", "glValidateProgram", "glDeleteProgram", "glDeleteShader",
                    "glDeleteObject", "glGetUniform", "glGetAttrib", "glGetShader", "glGetProgram",
                    "glGetObject", "glGetInfoLog", "glGetActive", "glGetHandle", "glBindAttribLocation",
                    "glBindFragDataLocation", "glProgramParameter", "glBindFramebuffer", "glBindRenderbuffer",
                    "glDeleteFramebuffers", "glDeleteRenderbuffers", "glFramebuffer", "glRenderbufferStorage",
                    "glCheckFramebufferStatus", "glPixelStore", "glClearColor", "glClearDepth", "glClearStencil",
                    "glStencil", "glReadBuffer", "glDrawBuffer", "glHint", "glDebugMessage", "glBlendEquation",
                    "glBlendColor", "glDeleteQueries", "glGetQuery", "glPolygonMode", "glPolygonStipple",
                    "glLineStipple", "glPointSize", "glPointParameter", "glDepthRange", "glSampleCoverage",
                    "glPushClientAttrib", "glPopClientAttrib", "glBindVertexArray", "glDeleteVertexArrays",
                    "glPrimitiveRestart", "gluErrorString", "gluProject", "gluUnProject", "gluGetString",
                    "gluCheckExtension"},
            Kind.DRAW, new String[] {"glDraw", "glMultiDraw", "glArrayElement", "glColor3", "glColor4", "glNormal3",
                    "glMultiTexCoord", "glEvalCoord", "glEvalPoint", "glEvalMesh"},
            Kind.ALL, new String[] {"glGet", "glClear"},
    };

    private ShadowHooks() {}

    static Kind kind(String name) {
        if (name.equals("glBegin")) return Kind.BEGIN;
        if (name.equals("glEnd")) return Kind.END;
        for (int i = 0; i < KINDS.length; i += 2)
            for (String prefix : (String[]) KINDS[i + 1])
                if (name.startsWith(prefix)) return (Kind) KINDS[i];
        return Kind.UNKNOWN;
    }

    /** Where a call goes: the shadow class that takes it over, or null if it stays with LWJGL. */
    public static String mirror(String owner, String name, String desc) {
        boolean glu = owner.startsWith(GLU);
        if (!glu && !owner.startsWith(GL)) return null;
        if (glu != name.startsWith("glu")) return null;
        return MIRROR.get(name + desc);
    }

    /** Every mirrored call as name and descriptor, with the class that takes it. */
    public static Map<String, String> mirrored() { return java.util.Collections.unmodifiableMap(MIRROR); }

    /** Our own classes route their calls by hand, and the JDK and LWJGL are not transformed at all. */
    public static boolean eligible(String name) {
        return name != null && !name.startsWith("terrain.") && !name.startsWith("org.lwjgl.")
                && !name.startsWith("java.") && !name.startsWith("sun.");
    }

    private static boolean at(byte[] bytes, int from, byte[] text) {
        if (from + text.length > bytes.length) return false;
        for (int i = 0; i < text.length; ++i) if (bytes[from + i] != text[i]) return false;
        return true;
    }

    /**
     * Whether the class file names an LWJGL OpenGL or GLU class. A class
     * that calls one has its internal name in the constant pool as plain
     * text, so no parsing is needed to rule the others out. Besides GL11
     * and Project this covers the ARB and EXT classes the game calls for
     * the active texture, lightmap coordinates and separate blending.
     */
    public static boolean mentionsGL(byte[] bytes) {
        int end = bytes.length - LWJGL.length - OPENGL.length;
        for (int i = 0; i <= end; ++i) {
            if (bytes[i] != 'o' || bytes[i + 4] != 'l' || !at(bytes, i, LWJGL)) continue;
            int next = i + LWJGL.length;
            if (at(bytes, next, OPENGL) || at(bytes, next, UTIL_GLU)) return true;
        }
        return false;
    }

    private static final class Renderer {
        // An OptiFine release this mod does not support keeps its classes untouched and stays on OpenGL.
        static final boolean usable = !OptiFineSupport.installed() || OptiFineSupport.compatible();
    }

    /**
     * Transform one class. Classes the Vulkan hooks already processed carry
     * their own draw routing and dirty flags. Every other class gets the
     * state part of that here.
     */
    static byte[] apply(String name, byte[] bytes, boolean intercepted) {
        if (!ENABLED || bytes == null || !eligible(name) || !mentionsGL(bytes) || !Renderer.usable) return bytes;
        try {
            ClassNode type = new ClassNode(ASM5);
            new ClassReader(bytes).accept(type, 0);
            if (!patch(type, intercepted)) return bytes;
            ClassWriter out = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            type.accept(out);
            return out.toByteArray();
        } catch (RuntimeException e) {
            // A class this cannot parse keeps working on OpenGL alone.
            System.err.println("[Native Terrain] shadow state skipped " + name + " " + e);
            return bytes;
        }
    }

    private static MethodInsnNode hook(String name) {
        return new MethodInsnNode(INVOKESTATIC, SHADOW, name, "()V", false);
    }

    public static boolean patch(ClassNode type, boolean intercepted) {
        for (Object raw : type.methods) {
            for (AbstractInsnNode n = ((MethodNode) raw).instructions.getFirst(); n != null; n = n.getNext()) {
                if (!(n instanceof MethodInsnNode)) continue;
                String owner = ((MethodInsnNode) n).owner;
                // Already transformed.
                if (SHADOW.equals(owner) || MATRICES.equals(owner) || (!intercepted && VULKAN.equals(owner)))
                    return false;
            }
        }
        boolean changed = false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (n.getOpcode() != INVOKESTATIC) continue;
                MethodInsnNode call = (MethodInsnNode) n;
                boolean glu = call.owner.startsWith(GLU);
                if (!glu && !call.owner.startsWith(GL)) continue;
                if (!call.name.startsWith(glu ? "glu" : "gl")) continue; // Display, GLContext and the like.
                if (!intercepted && !glu && VulkanHooks.route(method, call, false)) {
                    changed = true;
                    if (VULKAN.equals(call.owner)) continue;
                }
                String target = mirror(call.owner, call.name, call.desc);
                if (target != null) {
                    call.owner = target;
                    changed = true;
                    continue;
                }
                switch (kind(call.name)) {
                    case NONE: continue;
                    case TEXTURE:
                        method.instructions.insertBefore(call, hook("syncTextureToGL"));
                        break;
                    case ALL:
                        method.instructions.insertBefore(call, hook("syncToGL"));
                        break;
                    case DRAW:
                        method.instructions.insertBefore(call, hook("syncToGL"));
                        method.instructions.insert(call, hook("drew"));
                        break;
                    case BEGIN:
                        method.instructions.insertBefore(call, hook("beginImmediate"));
                        break;
                    case END:
                        method.instructions.insert(call, hook("endImmediate"));
                        break;
                    default:
                        method.instructions.insertBefore(call, hook("syncToGL"));
                        method.instructions.insert(call, hook("pullFromGL"));
                }
                changed = true;
            }
        }
        return changed;
    }
}
