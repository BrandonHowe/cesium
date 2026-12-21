package terrain.vulkan;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.Random;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ActiveRenderInfo;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.tileentity.TileEntityEndPortalRenderer;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.tileentity.TileEntityEndPortal;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.Vec3;
import net.minecraftforge.client.MinecraftForgeClient;

/**
 * Layer-batched renderer for stock {@link TileEntityEndPortal} blocks.
 *
 * <p>Vanilla {@link TileEntityEndPortalRenderer} executes a 16-layer parallax
 * loop per block (4,320 draws for a 270-block lobby portal). All portals at the
 * same {@code y} share the exact same per-layer modelview translation,
 * {@code GL_EYE_PLANE} Q coordinate, {@code GL_TEXTURE} matrix, blend mode,
 * texture, and layer color. Grouping queued portals by exact {@code y} bits and
 * emitting one batched quad draw per layer collapses {@code 16 * N} draws down
 * to {@code 16 * K} draws (typically {@code K = 1}) with pixel-exact output.
 *
 * <p>Kill-switch: {@code -Dnativeterrain.noEndPortalBatch=true}.
 */
public final class EndPortals {
    static final boolean DISABLED = Boolean.getBoolean("nativeterrain.noEndPortalBatch");

    private static final ResourceLocation END_SKY_TEXTURE =
            new ResourceLocation("textures/environment/end_sky.png");
    private static final ResourceLocation END_PORTAL_TEXTURE =
            new ResourceLocation("textures/entity/end_portal.png");
    private static final Random RANDOM = new Random(31100L);

    // Stay strictly within CommandRing.MAX_INLINE_QUADS (49152 bytes):
    // stride 16 (POSITION_COLOR): 768 quads * 4 verts * 16B = 49152B.
    // stride 28 (PARTICLE_POSITION_TEX_COLOR_LMAP): 438 quads * 4 verts * 28B = 49056B.
    static final int MAX_PLAIN_CHUNK = 768;
    static final int MAX_LIT_CHUNK = 438;

    private static final MethodHandle IS_SHADERS;
    private static final MethodHandle IS_EMISSIVE;
    static {
        MethodHandle shaders = null, emissive = null;
        ClassLoader loader = EndPortals.class.getClassLoader();
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        try {
            Class<?> config = Class.forName("Config", false, loader);
            Method m = config.getMethod("isShaders");
            shaders = lookup.unreflect(m).asType(MethodType.methodType(boolean.class));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            shaders = null;
        }
        try {
            Class<?> em = Class.forName("net.optifine.EmissiveTextures", false, loader);
            Method m = em.getMethod("isActive");
            emissive = lookup.unreflect(m).asType(MethodType.methodType(boolean.class));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            emissive = null;
        }
        IS_SHADERS = shaders;
        IS_EMISSIVE = emissive;
    }

    private static boolean shadersActive() {
        if (IS_SHADERS == null) return false;
        try {
            return (boolean) IS_SHADERS.invokeExact();
        } catch (Throwable e) {
            return false;
        }
    }

    private static boolean emissiveActive() {
        if (IS_EMISSIVE == null) return false;
        try {
            return (boolean) IS_EMISSIVE.invokeExact();
        } catch (Throwable e) {
            return false;
        }
    }

    private static boolean passActive;
    private static TileEntityEndPortalRenderer activeRenderer;

    private static double[] xs = new double[64];
    private static double[] ys = new double[64];
    private static double[] zs = new double[64];
    private static float[] lmS = new float[64];
    private static float[] lmT = new float[64];
    private static int[] nextInGroup = new int[64];
    private static int count;
    private static boolean singleY;
    private static long firstYBits;
    private static boolean singleLight;
    private static int firstLmSBits, firstLmTBits;

    private static long[] groupYBits = new long[16];
    private static double[] groupYVal = new double[16];
    private static int[] groupHead = new int[16];
    private static int[] groupTail = new int[16];
    private static int[] groupSize = new int[16];

    private static final FloatBuffer planeBuf =
            ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();

    private static long batchedPortals, batchedGroups, batchedDraws;

    private EndPortals() {}

    public static void beginPass() {
        count = 0;
        activeRenderer = null;
        passActive = !DISABLED && Vulkan.active() && Shadow.live()
                && MinecraftForgeClient.getRenderPass() == 0
                && !shadersActive() && !emissiveActive();
    }

    /** For headless unit tests without a live Vulkan context. */
    static void beginPassForTest() {
        count = 0;
        activeRenderer = null;
        passActive = !DISABLED;
    }

    static boolean isPassActive() { return passActive; }
    static int queuedCount() { return count; }
    static boolean isSingleY() { return singleY; }
    static boolean isSingleLight() { return singleLight; }
    static long batchedPortalsCount() { return batchedPortals; }
    static long batchedGroupsCount() { return batchedGroups; }
    static long batchedDrawsCount() { return batchedDraws; }

    public static boolean enqueue(TileEntityEndPortalRenderer renderer, TileEntityEndPortal te,
                                  double x, double y, double z, int destroyStage) {
        if (!passActive || destroyStage >= 0 || renderer == null || te == null
                || renderer.getClass() != TileEntityEndPortalRenderer.class
                || te.getClass() != TileEntityEndPortal.class) {
            return false;
        }
        if (activeRenderer == null) {
            activeRenderer = renderer;
        } else if (activeRenderer != renderer) {
            return false;
        }
        float s = Shadow.lightTexCoordS();
        float t = Shadow.lightTexCoordT();
        append(x, y, z, s, t);
        return true;
    }

    private static void append(double x, double y, double z, float s, float t) {
        int idx = count;
        if (idx >= xs.length) {
            int cap = xs.length * 2;
            xs = Arrays.copyOf(xs, cap);
            ys = Arrays.copyOf(ys, cap);
            zs = Arrays.copyOf(zs, cap);
            lmS = Arrays.copyOf(lmS, cap);
            lmT = Arrays.copyOf(lmT, cap);
            nextInGroup = Arrays.copyOf(nextInGroup, cap);
        }
        xs[idx] = x;
        ys[idx] = y;
        zs[idx] = z;
        lmS[idx] = s;
        lmT[idx] = t;
        long yBits = Double.doubleToRawLongBits(y);
        int sBits = Float.floatToRawIntBits(s);
        int tBits = Float.floatToRawIntBits(t);
        if (idx == 0) {
            singleY = true;
            firstYBits = yBits;
            singleLight = true;
            firstLmSBits = sBits;
            firstLmTBits = tBits;
        } else {
            if (singleY && yBits != firstYBits) singleY = false;
            if (singleLight && (sBits != firstLmSBits || tBits != firstLmTBits)) singleLight = false;
        }
        count = idx + 1;
    }

    /** Group queued portals into Y buckets; returns number of distinct Y groups. */
    static int buildYGroups(int n) {
        int numGroups = 0;
        for (int idx = 0; idx < n; ++idx) {
            long yb = Double.doubleToRawLongBits(ys[idx]);
            int g = -1;
            for (int k = 0; k < numGroups; ++k) {
                if (groupYBits[k] == yb) {
                    g = k;
                    break;
                }
            }
            if (g < 0) {
                if (numGroups >= groupYBits.length) {
                    int cap = groupYBits.length * 2;
                    groupYBits = Arrays.copyOf(groupYBits, cap);
                    groupYVal = Arrays.copyOf(groupYVal, cap);
                    groupHead = Arrays.copyOf(groupHead, cap);
                    groupTail = Arrays.copyOf(groupTail, cap);
                    groupSize = Arrays.copyOf(groupSize, cap);
                }
                g = numGroups++;
                groupYBits[g] = yb;
                groupYVal[g] = ys[idx];
                groupHead[g] = idx;
                groupTail[g] = idx;
                groupSize[g] = 1;
            } else {
                nextInGroup[groupTail[g]] = idx;
                groupTail[g] = idx;
                groupSize[g]++;
            }
            nextInGroup[idx] = -1;
        }
        return numGroups;
    }

    static int groupSizeAt(int g) { return groupSize[g]; }
    static double groupYAt(int g) { return groupYVal[g]; }
    static int groupHeadAt(int g) { return groupHead[g]; }
    static int nextIndexOf(int idx) { return nextInGroup[idx]; }

    public static void flush() {
        int n = count;
        if (n == 0) return;
        count = 0;
        activeRenderer = null;

        TileEntityRendererDispatcher dispatcher = TileEntityRendererDispatcher.field_147556_a;
        if (dispatcher == null) return;

        float savedLmS = Shadow.lightTexCoordS();
        float savedLmT = Shadow.lightTexCoordT();
        float camX = (float) dispatcher.field_147560_j;
        float camY = (float) dispatcher.field_147561_k;
        float camZ = (float) dispatcher.field_147558_l;
        Vec3 activePos = ActiveRenderInfo.func_178804_a();
        float activeX = (float) activePos.field_72450_a;
        float activeY = (float) activePos.field_72448_b;
        float activeZ = (float) activePos.field_72449_c;

        GlStateManager.func_179140_f(); // disableLighting
        try {
            if (singleY) {
                renderRangeGroup(dispatcher, n, ys[0], singleLight, camX, camY, camZ, activeX, activeY, activeZ);
                batchedGroups++;
            } else {
                int numGroups = buildYGroups(n);
                for (int g = 0; g < numGroups; ++g) {
                    renderLinkedGroup(dispatcher, groupHead[g], groupYVal[g],
                            camX, camY, camZ, activeX, activeY, activeZ);
                }
                batchedGroups += numGroups;
            }
            batchedPortals += n;
        } finally {
            GlStateManager.func_179084_k(); // disableBlend
            GlStateManager.func_179100_b(GlStateManager.TexGen.S);
            GlStateManager.func_179100_b(GlStateManager.TexGen.T);
            GlStateManager.func_179100_b(GlStateManager.TexGen.R);
            GlStateManager.func_179100_b(GlStateManager.TexGen.Q);
            GlStateManager.func_179145_e(); // enableLighting
            OpenGlHelper.func_77475_a(OpenGlHelper.field_77476_b, savedLmS, savedLmT);
            GlStateManager.func_179131_c(1.0F, 1.0F, 1.0F, 1.0F);
        }
    }

    public static void endPass() {
        passActive = false;
        count = 0;
        activeRenderer = null;
    }

    static void clear() {
        passActive = false;
        count = 0;
        activeRenderer = null;
    }

    static void report() {
        if (batchedPortals != 0) {
            System.out.println("[Native Terrain] end portals batched=" + batchedPortals
                    + " groups=" + batchedGroups + " draws=" + batchedDraws);
        }
        batchedPortals = batchedGroups = batchedDraws = 0;
    }

    private static void bindTexture(TileEntityRendererDispatcher dispatcher, ResourceLocation loc) {
        TextureManager mgr = dispatcher.field_147553_e;
        if (mgr != null) mgr.func_110577_a(loc);
    }

    private static FloatBuffer plane(float a, float b, float c, float d) {
        planeBuf.clear();
        planeBuf.put(a).put(b).put(c).put(d);
        planeBuf.flip();
        return planeBuf;
    }

    private static boolean isValidLightShort(float v) {
        int iv = (int) v;
        return v == (float) iv && iv >= 0 && iv <= 32767;
    }

    private static void beginLayer(TileEntityRendererDispatcher dispatcher, int i, double groupY,
                                   float camX, float camY, float camZ,
                                   float activeX, float activeY, float activeZ,
                                   float f4, float f5, float f7, float f8) {
        GlStateManager.func_179094_E(); // pushMatrix (MODELVIEW)
        if (i == 0) {
            bindTexture(dispatcher, END_SKY_TEXTURE);
            GlStateManager.func_179147_l(); // enableBlend
            GlStateManager.func_179112_b(770, 771); // GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA
        } else if (i == 1) {
            bindTexture(dispatcher, END_PORTAL_TEXTURE);
            GlStateManager.func_179147_l(); // enableBlend
            GlStateManager.func_179112_b(1, 1); // GL_ONE, GL_ONE
        }
        float f9 = f7 + f4 + activeY;
        float f10 = f8 / f9;
        f10 = (float) (groupY + 0.75D) + f10;
        GlStateManager.func_179109_b(camX, f10, camZ);
        if (i == 0) {
            GlStateManager.func_179149_a(GlStateManager.TexGen.S, 9217);
            GlStateManager.func_179149_a(GlStateManager.TexGen.T, 9217);
            GlStateManager.func_179149_a(GlStateManager.TexGen.R, 9217);
            GlStateManager.func_179149_a(GlStateManager.TexGen.Q, 9216);
            GlStateManager.func_179105_a(GlStateManager.TexGen.S, 9473, plane(1.0F, 0.0F, 0.0F, 0.0F));
            GlStateManager.func_179105_a(GlStateManager.TexGen.T, 9473, plane(0.0F, 0.0F, 1.0F, 0.0F));
            GlStateManager.func_179105_a(GlStateManager.TexGen.R, 9473, plane(0.0F, 0.0F, 0.0F, 1.0F));
            GlStateManager.func_179105_a(GlStateManager.TexGen.Q, 9474, plane(0.0F, 1.0F, 0.0F, 0.0F));
            GlStateManager.func_179087_a(GlStateManager.TexGen.S);
            GlStateManager.func_179087_a(GlStateManager.TexGen.T);
            GlStateManager.func_179087_a(GlStateManager.TexGen.R);
            GlStateManager.func_179087_a(GlStateManager.TexGen.Q);
        } else {
            GlStateManager.func_179105_a(GlStateManager.TexGen.Q, 9474, plane(0.0F, 1.0F, 0.0F, 0.0F));
        }
        GlStateManager.func_179121_F(); // popMatrix (MODELVIEW)
        GlStateManager.func_179128_n(5890); // GL_TEXTURE
        GlStateManager.func_179094_E(); // pushMatrix (TEXTURE)
        GlStateManager.func_179096_D(); // loadIdentity
        GlStateManager.func_179109_b(0.0F, (float) (Minecraft.func_71386_F() % 700000L) / 700000.0F, 0.0F);
        GlStateManager.func_179152_a(f5, f5, f5);
        GlStateManager.func_179109_b(0.5F, 0.5F, 0.0F);
        GlStateManager.func_179114_b((float) (i * i * 4321 + i * 9) * 2.0F, 0.0F, 0.0F, 1.0F);
        GlStateManager.func_179109_b(-0.5F, -0.5F, 0.0F);
        GlStateManager.func_179109_b(-camX, -camZ, -camY);
        GlStateManager.func_179109_b(activeX * f4 / f8, activeZ * f4 / f8, -camY);
    }

    private static void endLayer() {
        GlStateManager.func_179121_F(); // popMatrix (TEXTURE)
        GlStateManager.func_179128_n(5888); // GL_MODELVIEW
    }

    private static void emitPlainQuad(WorldRenderer wr, double x, double topY, double z,
                                      float r, float g, float b) {
        wr.func_181662_b(x, topY, z).func_181666_a(r, g, b, 1.0F).func_181675_d();
        wr.func_181662_b(x, topY, z + 1.0D).func_181666_a(r, g, b, 1.0F).func_181675_d();
        wr.func_181662_b(x + 1.0D, topY, z + 1.0D).func_181666_a(r, g, b, 1.0F).func_181675_d();
        wr.func_181662_b(x + 1.0D, topY, z).func_181666_a(r, g, b, 1.0F).func_181675_d();
    }

    private static void emitLitQuad(WorldRenderer wr, double x, double topY, double z,
                                    float r, float g, float b, int sky, int block) {
        wr.func_181662_b(x, topY, z).func_181673_a(0.0D, 0.0D)
                .func_181666_a(r, g, b, 1.0F).func_181671_a(sky, block).func_181675_d();
        wr.func_181662_b(x, topY, z + 1.0D).func_181673_a(0.0D, 0.0D)
                .func_181666_a(r, g, b, 1.0F).func_181671_a(sky, block).func_181675_d();
        wr.func_181662_b(x + 1.0D, topY, z + 1.0D).func_181673_a(0.0D, 0.0D)
                .func_181666_a(r, g, b, 1.0F).func_181671_a(sky, block).func_181675_d();
        wr.func_181662_b(x + 1.0D, topY, z).func_181673_a(0.0D, 0.0D)
                .func_181666_a(r, g, b, 1.0F).func_181671_a(sky, block).func_181675_d();
    }

    private static void renderRangeGroup(TileEntityRendererDispatcher dispatcher, int n, double groupY,
                                         boolean uniformLight,
                                         float camX, float camY, float camZ,
                                         float activeX, float activeY, float activeZ) {
        boolean perVertexLight = false;
        if (uniformLight) {
            OpenGlHelper.func_77475_a(OpenGlHelper.field_77476_b, lmS[0], lmT[0]);
        } else {
            perVertexLight = true;
            for (int k = 0; k < n; ++k) {
                if (!isValidLightShort(lmS[k]) || !isValidLightShort(lmT[k])) {
                    perVertexLight = false;
                    break;
                }
            }
        }

        Tessellator tess = Tessellator.func_178181_a();
        WorldRenderer wr = tess.func_178180_c();
        double topY = groupY + 0.75D;
        float f7 = (float) (-topY);
        float f8 = f7 + activeY;
        RANDOM.setSeed(31100L);

        for (int i = 0; i < 16; ++i) {
            float f4 = (float) (16 - i);
            float f5 = 0.0625F;
            float f6 = 1.0F / (f4 + 1.0F);
            if (i == 0) {
                f6 = 0.1F;
                f4 = 65.0F;
                f5 = 0.125F;
            } else if (i == 1) {
                f5 = 0.5F;
            }

            beginLayer(dispatcher, i, groupY, camX, camY, camZ, activeX, activeY, activeZ, f4, f5, f7, f8);

            float r = (RANDOM.nextFloat() * 0.5F + 0.1F) * f6;
            float g = (RANDOM.nextFloat() * 0.5F + 0.4F) * f6;
            float b = (RANDOM.nextFloat() * 0.5F + 0.5F) * f6;
            if (i == 0) {
                r = g = b = 1.0F * f6;
            }

            if (uniformLight) {
                for (int off = 0; off < n; off += MAX_PLAIN_CHUNK) {
                    int end = Math.min(off + MAX_PLAIN_CHUNK, n);
                    wr.func_181668_a(7, DefaultVertexFormats.field_181706_f);
                    for (int k = off; k < end; ++k) {
                        emitPlainQuad(wr, xs[k], topY, zs[k], r, g, b);
                    }
                    tess.func_78381_a();
                    batchedDraws++;
                }
            } else if (perVertexLight) {
                for (int off = 0; off < n; off += MAX_LIT_CHUNK) {
                    int end = Math.min(off + MAX_LIT_CHUNK, n);
                    wr.func_181668_a(7, DefaultVertexFormats.field_181704_d);
                    for (int k = off; k < end; ++k) {
                        emitLitQuad(wr, xs[k], topY, zs[k], r, g, b, (int) lmT[k], (int) lmS[k]);
                    }
                    tess.func_78381_a();
                    batchedDraws++;
                }
            } else {
                int k = 0;
                while (k < n) {
                    float curS = lmS[k], curT = lmT[k];
                    int sBits = Float.floatToRawIntBits(curS), tBits = Float.floatToRawIntBits(curT);
                    OpenGlHelper.func_77475_a(OpenGlHelper.field_77476_b, curS, curT);
                    wr.func_181668_a(7, DefaultVertexFormats.field_181706_f);
                    int drawn = 0;
                    while (k < n && drawn < MAX_PLAIN_CHUNK
                            && Float.floatToRawIntBits(lmS[k]) == sBits
                            && Float.floatToRawIntBits(lmT[k]) == tBits) {
                        emitPlainQuad(wr, xs[k], topY, zs[k], r, g, b);
                        ++k;
                        ++drawn;
                    }
                    tess.func_78381_a();
                    batchedDraws++;
                }
            }

            endLayer();
        }
        bindTexture(dispatcher, END_SKY_TEXTURE);
    }

    private static void renderLinkedGroup(TileEntityRendererDispatcher dispatcher, int head, double groupY,
                                          float camX, float camY, float camZ,
                                          float activeX, float activeY, float activeZ) {
        int refS = Float.floatToRawIntBits(lmS[head]);
        int refT = Float.floatToRawIntBits(lmT[head]);
        boolean uniformLight = true;
        boolean perVertexLight = true;
        for (int idx = head; idx >= 0; idx = nextInGroup[idx]) {
            if (Float.floatToRawIntBits(lmS[idx]) != refS || Float.floatToRawIntBits(lmT[idx]) != refT) {
                uniformLight = false;
            }
            if (!isValidLightShort(lmS[idx]) || !isValidLightShort(lmT[idx])) {
                perVertexLight = false;
            }
        }
        if (uniformLight) {
            OpenGlHelper.func_77475_a(OpenGlHelper.field_77476_b, lmS[head], lmT[head]);
        }

        Tessellator tess = Tessellator.func_178181_a();
        WorldRenderer wr = tess.func_178180_c();
        double topY = groupY + 0.75D;
        float f7 = (float) (-topY);
        float f8 = f7 + activeY;
        RANDOM.setSeed(31100L);

        for (int i = 0; i < 16; ++i) {
            float f4 = (float) (16 - i);
            float f5 = 0.0625F;
            float f6 = 1.0F / (f4 + 1.0F);
            if (i == 0) {
                f6 = 0.1F;
                f4 = 65.0F;
                f5 = 0.125F;
            } else if (i == 1) {
                f5 = 0.5F;
            }

            beginLayer(dispatcher, i, groupY, camX, camY, camZ, activeX, activeY, activeZ, f4, f5, f7, f8);

            float r = (RANDOM.nextFloat() * 0.5F + 0.1F) * f6;
            float g = (RANDOM.nextFloat() * 0.5F + 0.4F) * f6;
            float b = (RANDOM.nextFloat() * 0.5F + 0.5F) * f6;
            if (i == 0) {
                r = g = b = 1.0F * f6;
            }

            if (uniformLight) {
                int idx = head;
                while (idx >= 0) {
                    wr.func_181668_a(7, DefaultVertexFormats.field_181706_f);
                    for (int c = 0; c < MAX_PLAIN_CHUNK && idx >= 0; ++c, idx = nextInGroup[idx]) {
                        emitPlainQuad(wr, xs[idx], topY, zs[idx], r, g, b);
                    }
                    tess.func_78381_a();
                    batchedDraws++;
                }
            } else if (perVertexLight) {
                int idx = head;
                while (idx >= 0) {
                    wr.func_181668_a(7, DefaultVertexFormats.field_181704_d);
                    for (int c = 0; c < MAX_LIT_CHUNK && idx >= 0; ++c, idx = nextInGroup[idx]) {
                        emitLitQuad(wr, xs[idx], topY, zs[idx], r, g, b, (int) lmT[idx], (int) lmS[idx]);
                    }
                    tess.func_78381_a();
                    batchedDraws++;
                }
            } else {
                int idx = head;
                while (idx >= 0) {
                    float curS = lmS[idx], curT = lmT[idx];
                    int sBits = Float.floatToRawIntBits(curS), tBits = Float.floatToRawIntBits(curT);
                    OpenGlHelper.func_77475_a(OpenGlHelper.field_77476_b, curS, curT);
                    wr.func_181668_a(7, DefaultVertexFormats.field_181706_f);
                    int drawn = 0;
                    while (idx >= 0 && drawn < MAX_PLAIN_CHUNK
                            && Float.floatToRawIntBits(lmS[idx]) == sBits
                            && Float.floatToRawIntBits(lmT[idx]) == tBits) {
                        emitPlainQuad(wr, xs[idx], topY, zs[idx], r, g, b);
                        idx = nextInGroup[idx];
                        ++drawn;
                    }
                    tess.func_78381_a();
                    batchedDraws++;
                }
            }

            endLayer();
        }
        bindTexture(dispatcher, END_SKY_TEXTURE);
    }
}
