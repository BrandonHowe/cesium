package terrain.vulkan;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityOtherPlayerMP;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.model.ModelBiped;
import net.minecraft.client.model.ModelRenderer;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms.TransformType;
import net.minecraft.client.renderer.entity.RenderPlayer;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.client.renderer.entity.layers.LayerArmorBase;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.client.resources.model.IBakedModel;
import net.minecraft.client.shader.Framebuffer;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EnumPlayerModelParts;
import net.minecraft.item.ItemArmor;
import net.minecraft.item.ItemStack;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.World;
import net.minecraft.world.WorldType;
import net.minecraft.world.chunk.Chunk;
import org.lwjgl.BufferUtils;
import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.GL11;
import terrain.client.NativeBridge;
import terrain.client.SpikeProf;

/**
 * The normal game still maintains OpenGL-compatible resource and fixed-function
 * state. Once activated, geometry and presentation go to the Vulkan renderer.
 * The audit flag deliberately submits the reference GL draws as well.
 */
public final class Vulkan {
    private static final boolean AUDIT = Boolean.getBoolean("nativeterrain.audit");
    private static boolean armed, attempted;
    private static volatile Thread owner;
    private static long window;
    private static LinuxWindow display;
    private static int frames, dirty = -1;
    private static final boolean CACHE = !Boolean.getBoolean("nativeterrain.noStateCache");
    private static final boolean DIRECT_TEX_INIT = !Boolean.getBoolean("nativeterrain.noDirectTexInit");
    private static final boolean FLUSH_BEFORE_CULL = Boolean.getBoolean("nativeterrain.flushBeforeCull");
    // These bits correspond to the inexpensive per-model updates in state.cpp.
    // All other changes invalidate the complete snapshot.
    private static final boolean HINTS = !Boolean.getBoolean("nativeterrain.noStateHints");
    // Values written by this thread since the preceding draw. Invalidated
    // on a full state change and never carried over to a later model.
    private static int bound, light, white;
    public static void changed() { dirty = -1; activeUnit = -1; bound = light = white = 0; Tiles.invalidateLighting(); }
    // The model matrix is supplied per object, but consecutive glint passes
    // also change the texture matrix without switching back to model view.
    private static int matrixMode = GL11.GL_MODELVIEW;
    public static void glMatrixMode(int mode) {
        Matrices.glMatrixMode(mode);
        matrixMode = mode;
    }
    public static void matrixChanged() {
        if (matrixMode == GL11.GL_TEXTURE) dirty |= 512;
        else if (matrixMode == GL11.GL_MODELVIEW) dirty |= 2048;
        else dirty |= 1024;
    }
    public static void colorChanged() { dirty |= 1; white = 0; }
    private static void lightHint(int unit, float x, float y) {
        int u = (int) x, v = (int) y;
        light = unit == 0x84c1 && x == u && y == v && ((u | v) & ~255) == 0
                ? (1 << 16) | (u << 8) | v : 0;
        dirty |= 2;
    }
    public static void glMultiTexCoord2f(int unit, float x, float y) {
        Shadow.glMultiTexCoord2f(unit, x, y);
        lightHint(unit, x, y);
    }
    public static void glMultiTexCoord2fARB(int unit, float x, float y) {
        Shadow.glMultiTexCoord2fARB(unit, x, y);
        lightHint(unit, x, y);
    }
    public static void glBindTexture(int target, int id) {
        Shadow.glBindTexture(target, id);
        textureChanged();
        if (target == GL11.GL_TEXTURE_2D && activeUnit == 0x84c0) bound = id;
    }
    public static void lightChanged() { dirty |= 2; light = 0; }
    public static void normalChanged() { dirty |= 4; }
    // Changing a capability does not modify its parameters. The upper
    // flags invalidate those parameters even if the test is disabled.
    public static void cullChanged() { dirty |= 8 | (8 << 10); }

    // A bind or enable applies to only one unit. In particular, changing
    // a player's skin cannot affect the lightmap or its combine settings.
    private static int activeUnit = -1;
    public static void activeTexture(int unit) { activeUnit = unit; }
    public static void textureChanged() {
        bound = 0;
        dirty |= activeUnit == 0x84c0 ? 16 : activeUnit == 0x84c1 ? 4096 : 16 | 4096;
    }
    public static void setFilters(int t, int p, int min, int u, int q, int mag) {
        if (active() && t == GL11.GL_TEXTURE_2D && t == u && p == GL11.GL_TEXTURE_MIN_FILTER
                && q == GL11.GL_TEXTURE_MAG_FILTER && (mag == GL11.GL_NEAREST || mag == GL11.GL_LINEAR)
                && (min == mag || min == GL11.GL_NEAREST_MIPMAP_LINEAR || min == GL11.GL_LINEAR_MIPMAP_LINEAR)) {
            // RenderItem switches the block atlas to blurred and back for each held item.
            if (Shadow.sameFilters(min, mag)) return;
            int id = Shadow.boundTexture();
            if (canRing() && !AUDIT) {
                if (!Shadow.skipping()) {
                    GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, min);
                    GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, mag);
                    Shadow.filtersSet(min, mag, true);
                } else {
                    Shadow.filtersSet(min, mag, false);
                }
                CommandRing.enqueueFilters(id, min, mag);
                return;
            }
            CommandRing.flush(CommandRing.FLUSH_TEX);
            Shadow.syncTextureToGL();
            filters(id, min, mag, AUDIT);
            Shadow.filtersSet(min, mag, true);
            return;
        }
        Shadow.glTexParameteri(t, p, min);
        samplerChanged();
        Shadow.glTexParameteri(u, q, mag);
        samplerChanged();
    }
    private static native void filters(int id, int min, int mag, boolean audit);
    public static void samplerChanged() {
        if (!active() || Shadow.consumeTexParamNoOp()) return;
        CommandRing.flush(CommandRing.FLUSH_TEX);
        int id = Shadow.boundTexture();
        CommandRing.invalidatePlateTexture(id);
        resetSampler(id);
        dirty |= 16 | 4096; // The same object can be sampled on both units.
    }
    public static void lightingChanged() { dirty |= 32 | (32 << 10); Tiles.invalidateLighting(); }
    public static void alphaChanged() { dirty |= 64 | (64 << 10); }
    public static void depthChanged() { dirty |= 128 | (128 << 10); }
    public static void blendChanged() { dirty |= 256 | (256 << 10); }

    private static void capability(int cap) {
        switch (cap) {
            case GL11.GL_CULL_FACE: dirty |= 8; break;
            case GL11.GL_TEXTURE_2D: textureChanged(); break;
            case GL11.GL_LIGHTING: dirty |= 32; Tiles.invalidateLighting(); break;
            case GL11.GL_LIGHT0: case GL11.GL_LIGHT1: lightingChanged(); break;
            case GL11.GL_ALPHA_TEST: dirty |= 64; break;
            case GL11.GL_DEPTH_TEST: dirty |= 128; break;
            case GL11.GL_BLEND: dirty |= 256; break;
            case GL11.GL_NORMALIZE: case 0x803a: break; // Shader normalizes transformed normals.
            default: changed();
        }
    }
    public static void glEnable(int cap) { flushText(); Shadow.glEnable(cap); capability(cap); }
    public static void glDisable(int cap) { flushText(); Shadow.glDisable(cap); capability(cap); }
    // Every draw passes through here just before the native renderer reads
    // the shadow block (or OpenGL when shadow is disabled).
    private static int state() {
        CommandRing.flush(CommandRing.FLUSH_DRAW);
        if (Shadow.verify) Shadow.verifyAgainstGL();
        else if (Shadow.live()) {
            Shadow.flush();
            if (Shadow.skip && (activeProgram != 0 || (Shadow.hasTexGen() && !Shadow.shadowTexGen()))) Shadow.syncToGL();
        }
        int changes = dirty;
        bound = light = white = 0;
        dirty = 0;
        return CACHE ? changes : -1;
    }
    private static boolean canRing() {
        return CommandRing.isReady() && activeProgram == 0 && !gameList
                && (!Shadow.hasTexGen() || Shadow.shadowTexGen()) && Shadow.live();
    }
    private static void consumeRingState() {
        if (Shadow.verify) Shadow.verifyAgainstGL();
        bound = light = white = 0;
        dirty = 0;
    }
    private static int activeProgram;
    private static boolean inSky;
    private static boolean synchronizedDisplay;
    private Vulkan() {}

    public static void arm() { armed = true; }

    public static boolean active() { return owner != null && owner == Thread.currentThread(); }
    public static boolean audit() { return active() && AUDIT; }
    public static boolean direct() { return active() && !AUDIT; }
    static int frameCount() { return frames; }
    private static final boolean TIMING = Boolean.getBoolean("nativeterrain.timings");
    private static final boolean NO_FBO = Boolean.getBoolean("nativeterrain.noFramebuffers");
    private static int primary, boundTarget;
    private static boolean presenting, referenceDraw, optimizedDraw, layers;
    private static int terrainMiB = 384;
    public static int terrainCacheMiB() { return terrainMiB; }

    public static void reference(boolean enabled) { referenceDraw = enabled; }
    public static void optimized(boolean enabled) { optimizedDraw = enabled; }
    public static boolean framebuffers(boolean normal) { return normal && !(active() && NO_FBO); }
    public static boolean renderRegions(boolean enabled) { return enabled && owner == null; }

    public static boolean requiresOpenGL(Enum<?> option, float value) {
        if (!active() || option == null || value < 2) return false;
        String name = option.name();
        if (!"AF_LEVEL".equals(name) && !"AA_LEVEL".equals(name)) return false;
        Minecraft mc = Minecraft.func_71410_x();
        mc.func_147108_a(new net.minecraftforge.fml.client.config.GuiMessageDialog(mc.field_71462_r,
                "OptiFine quality settings", new net.minecraft.util.ChatComponentText(
                        "Restart without -Dnativeterrain.vulkan=true to use OptiFine antialiasing "
                        + "or anisotropic filtering."), "gui.done"));
        return true;
    }

    // The full-size Minecraft framebuffer uses the frame's existing Vulkan
    // attachments. An auxiliary framebuffer owns a distinct sampled image.
    public static void bindFramebuffer(Framebuffer buffer) {
        if (!active() || !OpenGlHelper.func_148822_b() || buffer.field_147617_g <= 0) return;
        boolean main = buffer == Minecraft.func_71410_x().func_147110_a();
        int id = main ? 0 : buffer.field_147617_g;
        if (main && primary != buffer.field_147617_g) {
            CommandRing.flush(CommandRing.FLUSH_FRAME);
            primary = buffer.field_147617_g;
            primaryTexture(primary);
        }
        if (id == boundTarget) return;
        CommandRing.flush(CommandRing.FLUSH_FRAME);
        target(id, buffer.field_147622_a, buffer.field_147620_b, buffer.field_147619_e);
        boundTarget = id;
        changed();
    }

    public static void unbindFramebuffer() {
        if (!active() || boundTarget == 0) return;
        CommandRing.flush(CommandRing.FLUSH_FRAME);
        target(0, 0, 0, false);
        boundTarget = 0;
        changed();
    }

    public static void screen(Framebuffer buffer, int width, int height) {
        boolean skip = active() && buffer == Minecraft.func_71410_x().func_147110_a()
                && width == buffer.field_147621_c && height == buffer.field_147618_d;
        // Match the legacy state changes but avoid sampling our own attachments.
        presenting = skip;
        try {
            buffer.func_147615_c(width, height);
        } finally {
            presenting = false;
        }
    }
    private static native void primaryTexture(int texture);
    private static native void target(int texture, int width, int height, boolean depth);

    public static void start() {
        if (!armed || attempted) {
            if (!attempted) Shadow.idle(); // OpenGL keeps the frame, with nothing left to mirror.
            return;
        }
        attempted = true;
        if (!NativeBridge.loadVulkan()) {
            System.err.println("[Native Terrain] Vulkan library unavailable. Keeping OpenGL.");
            Shadow.stop();
            return;
        }
        try {
            display = new LinuxWindow();
            window = display.handle();
            long connection = display.display();
            if (connection == 0 || window == 0) throw new IllegalStateException("Missing X11 window");
            synchronizedDisplay = Minecraft.func_71410_x().field_71474_y.field_74352_v;
            GL11.glFinish();
            String device = open(connection, window, synchronizedDisplay,
                    !Boolean.getBoolean("nativeterrain.serial"), TIMING, !Boolean.getBoolean("nativeterrain.offscreen"),
                    Boolean.parseBoolean(System.getProperty("nativeterrain.compact", "true")),
                    Boolean.parseBoolean(System.getProperty("nativeterrain.asyncSubmit", "true")),
                    Boolean.parseBoolean(System.getProperty("nativeterrain.hostDraws", "true")),
                    !Boolean.getBoolean("nativeterrain.noStreamTuning"),
                    !Boolean.getBoolean("nativeterrain.noMaterials"), !Boolean.getBoolean("nativeterrain.noOcclusion"));
            layers = !Boolean.getBoolean("nativeterrain.perPage") && supportsLayers();
            if (!AUDIT) terrainMiB = defaultTerrainMiB();
            owner = Thread.currentThread();
            activeProgram = 0;
            // Whatever ran before this point may have used another context.
            Shadow.start(AUDIT);
            if (Shadow.live()) {
                initShadow(Shadow.buffer(), AUDIT);
                CommandRing.start();
            }
            Events.beginFrame();
            System.out.println("[Native Terrain] Vulkan active " + device + (AUDIT ? " (audit)" : ""));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            System.err.println("[Native Terrain] Vulkan startup failed, keeping OpenGL. " + e);
            if (owner == null) Shadow.stop();
        }
    }

    public static void update() {
        if (!active()) {
            Display.update();
            return;
        }
        try {
            if (Shadow.verify) Shadow.verifyAgainstGL();
            lastVisual = null;
            Events.beginFrame();
            Tiles.invalidateLighting();
            long nextWindow = display.handle();
            boolean vsync = Minecraft.func_71410_x().field_71474_y.field_74352_v;
            if (nextWindow != window || synchronizedDisplay != vsync) {
                CommandRing.flush(CommandRing.FLUSH_FRAME);
                reconfigure(display.display(), nextWindow, vsync);
                window = nextWindow;
                synchronizedDisplay = vsync;
            }
            // Minecraft dispatches screenshot keys in the next tick. Retain
            // the presented image while input remains queued, including a
            // quick press and release entirely between ticks.
            display.poll();
            CommandRing.flush(CommandRing.FLUSH_FRAME);
            present(Keyboard.isCreated() && Keyboard.getNumKeyboardEvents() > 0);
            if (++frames == 1) System.out.println("[Native Terrain] Vulkan presented first frame");
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot follow LWJGL display changes", e);
        }
    }

    public static void destroy() {
        if (AUDIT && duplicateChecks != 0)
            System.out.println("[Native Terrain] duplicate region checks=" + duplicateChecks);
        if (AUDIT && lightChecks != 0) System.out.println("[Native Terrain] player light checks=" + lightChecks);
        if (AUDIT && worldLightChecks != 0)
            System.out.println("[Native Terrain] world light checks=" + worldLightChecks + " neighbor="
                    + neighborLightChecks);
        if (AUDIT && plainUploads + litUploads != 0)
            System.out.println("[Native Terrain] direct quad uploads=" + plainUploads + " lit=" + litUploads);
        if (AUDIT && watcherAuditChecks != 0)
            System.out.println("[Native Terrain] watcher mirror checks=" + watcherAuditChecks);
        if (TRACE_CACHES || AUDIT) {
            ForgeCalls.report();
            Events.report();
            Holograms.report();
            Armor.report();
            Tiles.report();
            Signs.report();
            Skulls.report();
            EndPortals.report();
            EntityCull.report();
        }
        Shadow.report();
        if (active()) {
            if (TRACE_CACHES || AUDIT) {
                System.out.println("[Native Terrain] textures directInit=" + directTexInits()
                        + " glReadbacks=" + glTexReadbacks());
                if (display != null) display.report();
            }
            clearItems();
            lastVisual = null;
            activeProgram = 0;
            inSky = false;
            Tiles.invalidateLighting();
            CommandRing.stop();
            Shadow.stop();
            owner = null;
            close();
            System.out.println("[Native Terrain] Vulkan closed after " + frames + " frames");
        }
        Display.destroy();
    }

    private static final boolean LATE_SKY = !Boolean.getBoolean("nativeterrain.earlySky");
    private static final boolean KEEP_TERRAIN = !Boolean.getBoolean("nativeterrain.noTerrainReuse");
    public static void beginSky() {
        if (!LATE_SKY || !active()) return;
        CommandRing.flush(CommandRing.FLUSH_FRAME);
        inSky = true;
        sky(true, KEEP_TERRAIN);
    }
    public static void endSky() {
        if (!LATE_SKY || !active()) return;
        CommandRing.flush(CommandRing.FLUSH_FRAME);
        inSky = false;
        sky(false, KEEP_TERRAIN);
    }
    private static native void sky(boolean begin, boolean reuse);
    public static native long terrainRestores();

    public static void glClear(int mask) {
        if (active()) {
            CommandRing.flush(CommandRing.FLUSH_FRAME);
            boolean shadowed = Shadow.clearShadowValid();
            if (shadowed && Shadow.verify) Shadow.verifyAgainstGL();
            clear(mask, shadowed);
        }
        if (!active() || AUDIT) GL11.glClear(mask);
    }

    public interface VisualVersion {
        int terrain$visualVersion();
    }

    // One render-thread entry, valid at most through this frame. Both the
    // watcher update methods notify the player after writing a new value.
    private static Entity lastVisual;
    private static int lastStamp, partMask;
    private static boolean hasPose, hasParts, crouching;

    private static boolean flags(Entity entity) {
        if (entity.getClass() != EntityOtherPlayerMP.class || !(entity instanceof VisualVersion) || !active())
            return false;
        int stamp = ((VisualVersion) entity).terrain$visualVersion();
        if (lastVisual != entity || lastStamp != stamp) {
            lastVisual = entity;
            lastStamp = stamp;
            hasPose = hasParts = false;
        }
        return true;
    }

    public static boolean crouched(Entity entity) {
        if (!flags(entity)) return entity.func_70093_af();
        if (!hasPose) {
            crouching = entity.func_70093_af();
            hasPose = true;
        }
        if (AUDIT && crouching != entity.func_70093_af()) throw new AssertionError("Stale player pose");
        return crouching;
    }

    public static boolean visiblePart(EntityPlayer player, EnumPlayerModelParts part) {
        if (!flags(player)) return player.func_175148_a(part);
        if (!hasParts) {
            partMask = player.func_70096_w().func_75683_a(10);
            hasParts = true;
        }
        int bit = part.func_179327_a();
        boolean visible = (partMask & bit) == bit;
        if (AUDIT && visible != player.func_175148_a(part)) throw new AssertionError("Stale player skin");
        return visible;
    }

    // The upside-down model check runs even for unformatted player names.
    // A format code must begin with a section sign. Keep the original
    // matcher for names that contain one, including malformed codes.
    public static String plainName(String name) {
        return name == null || name.indexOf('\u00a7') < 0 ? name
                : net.minecraft.util.EnumChatFormatting.func_110646_a(name);
    }

    public static String formattedName(EntityLivingBase entity) {
        if (!active()) return entity.func_145748_c_().func_150254_d();
        return entity.getClass() == EntityOtherPlayerMP.class ? PlayerNames.get(entity) : Names.get(entity);
    }

    public static Object[] armorArgs(int size) {
        return active() ? ArmorNames.arguments(size) : new Object[size];
    }

    public static String armorName(String pattern, Object[] args) {
        return active() ? ArmorNames.consume(pattern, args) : String.format(pattern, args);
    }

    public static ResourceLocation armorResource(LayerArmorBase<?> layer, Entity entity, ItemStack stack, int slot,
                                                 String type) {
        return Armor.resource(layer, entity, stack, slot, type);
    }

    public static int armorColor(ItemArmor item, ItemStack stack) {
        return Armor.color(item, stack);
    }

    public static void beginArmorLayer(LayerArmorBase<?> layer, Entity entity,
                                       float limbSwing, float limbSwingAmount, float ageInTicks,
                                       float netHeadYaw, float headPitch, float scale) {
        Armor.beginLayer(layer, entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
    }

    public static void endArmorLayer() {
        Armor.endLayer();
    }

    public static boolean skipArmorAngles(ModelBiped model, float limbSwing, float limbSwingAmount, float ageInTicks,
                                          float netHeadYaw, float headPitch, float scale, Entity entity) {
        return Armor.skipAngles(model, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale, entity);
    }

    private static long watcherAuditChecks;

    public static void auditWatcher(Object mirrored, Object locked, int id) {
        if (mirrored != locked)
            throw new AssertionError("DataWatcher mirror diverged for id " + id
                    + " (mirror=" + mirrored + ", locked=" + locked + ")");
        ++watcherAuditChecks;
    }

    // In the stock player renderer, only the constant-zero color multiplier
    // consumes this value. The actual lightmap and hurt tint stay untouched.
    public static float tintBrightness(EntityLivingBase entity, float ticks, RendererLivingEntity<?> renderer) {
        if (active() && renderer.getClass() == RenderPlayer.class && entity.getClass() == EntityOtherPlayerMP.class)
            return 0;
        return entity.func_70013_c(ticks);
    }

    private static final ChunkCenters centers = new ChunkCenters();
    private static int duplicateChecks;

    public static int clientRadius(int radius, World world, Set<?> set, int index, int x, int z) {
        if (!world.field_72995_K || !active() || world.getClass() != WorldClient.class
                || set.getClass() != HashSet.class || !centers.duplicate(index, x, z, radius)) return radius;
        if (AUDIT && duplicateChecks < 256) {
            for (int i = -radius; i <= radius; i++)
                for (int j = -radius; j <= radius; j++)
                    if (!set.contains(new ChunkCoordIntPair(x + i, z + j)))
                        throw new AssertionError("Missing client chunk in duplicate region");
            duplicateChecks++;
        }
        return -1;
    }

    // Remote players inherit Entity's eye-light query. In a normal block
    // both sky and block light come from the same chunk, at the same cell.
    // Keep the original world query for stairs, slabs and custom providers.
    private static long lightChecks;
    public static int playerLight(Entity entity, float partial) {
        if (active() && entity.getClass() == EntityOtherPlayerMP.class) {
            World world = entity.field_70170_p;
            if (world.getClass() == WorldClient.class && world.func_175624_G() != WorldType.field_180272_g) {
                BlockPos eye = new BlockPos(entity.field_70165_t, entity.field_70163_u + entity.func_70047_e(),
                        entity.field_70161_v);
                if (world.func_175667_e(eye)) {
                    Chunk chunk = world.func_175726_f(eye);
                    if (chunk.getClass() == Chunk.class && !chunk.func_177428_a(eye).func_149710_n()) {
                        int sky = world.field_73011_w.func_177495_o() ? 0 : chunk.func_177413_a(EnumSkyBlock.SKY, eye);
                        int light = sky << 20 | chunk.func_177413_a(EnumSkyBlock.BLOCK, eye) << 4;
                        if (AUDIT) {
                            if (light != entity.func_70070_b(partial))
                                throw new AssertionError("Player light differs at " + eye);
                            lightChecks++;
                        }
                        return light;
                    }
                }
            }
        }
        return entity.func_70070_b(partial);
    }

    // Block entities and plain entities ask the world for the same pair of
    // values. In a normal block both come from one chunk, at the same cell.
    // A block that lets light through, such as a sign, skull, banner or
    // chest, takes the brightest of the cell above and its four sides. Each
    // of those goes through the world's own single-cell query, with one
    // reused position in place of five new ones for each light type.
    // Other worlds and threads, unloaded or out-of-range positions and
    // custom chunks keep the original neighbor query. OptiFine adds its
    // dynamic lights in a subclass, after this returns.
    private static final boolean WORLD_LIGHT = !Boolean.getBoolean("nativeterrain.noLightPath");
    private static final boolean NEIGHBOR_LIGHT = !Boolean.getBoolean("nativeterrain.noNeighborLight");
    private static final BlockPos.MutableBlockPos beside = new BlockPos.MutableBlockPos();
    private static long worldLightChecks, neighborLightChecks;

    private static int brightest(World world, EnumSkyBlock type, int x, int y, int z) {
        int light = world.func_175642_b(type, beside.func_181079_c(x, y + 1, z));
        int next = world.func_175642_b(type, beside.func_181079_c(x + 1, y, z));
        if (next > light) light = next;
        next = world.func_175642_b(type, beside.func_181079_c(x - 1, y, z));
        if (next > light) light = next;
        next = world.func_175642_b(type, beside.func_181079_c(x, y, z + 1));
        if (next > light) light = next;
        next = world.func_175642_b(type, beside.func_181079_c(x, y, z - 1));
        return next > light ? next : light;
    }

    public static int combinedLight(World world, BlockPos pos, int minimum) {
        if (!WORLD_LIGHT || world.getClass() != WorldClient.class || !active()
                || world.func_175624_G() == WorldType.field_180272_g || !world.func_175667_e(pos)) return -1;
        Chunk chunk = world.func_175726_f(pos);
        if (chunk.getClass() != Chunk.class) return -1;
        boolean dark = world.field_73011_w.func_177495_o();
        int sky, block;
        if (chunk.func_177428_a(pos).func_149710_n()) {
            if (!NEIGHBOR_LIGHT) return -1;
            int x = pos.func_177958_n(), y = pos.func_177956_o(), z = pos.func_177952_p();
            sky = dark ? 0 : brightest(world, EnumSkyBlock.SKY, x, y, z);
            block = brightest(world, EnumSkyBlock.BLOCK, x, y, z);
            if (AUDIT) neighborLightChecks++;
        } else {
            sky = dark ? 0 : chunk.func_177413_a(EnumSkyBlock.SKY, pos);
            block = chunk.func_177413_a(EnumSkyBlock.BLOCK, pos);
        }
        if (AUDIT) {
            if (sky != world.func_175705_a(EnumSkyBlock.SKY, pos) || block != world.func_175705_a(EnumSkyBlock.BLOCK, pos))
                throw new AssertionError("World light differs at " + pos);
            worldLightChecks++;
        }
        if (block < minimum) block = minimum;
        return sky << 20 | block << 4;
    }

    private static final boolean POSE = !Boolean.getBoolean("nativeterrain.noPoses");
    private static int referencePart, auditPoses;

    // A leaf consumes its local transform before returning to its parent.
    // Compute it once without touching the GL matrix stack. Nested models
    // still use the stack so that child renderers inherit the parent pose.
    public static boolean modelPart(ModelRenderer model, int id, float scale) {
        int mode = Shadow.live() ? Matrices.matrixMode() : matrixMode;
        if (!POSE || !active() || mode != GL11.GL_MODELVIEW || model.field_78805_m != null
                || model.field_82906_o != 0 || model.field_82908_p != 0 || model.field_82907_q != 0)
            return false;
        if (model.field_78807_k || !model.field_78806_j) return true;
        if (canRing()) {
            consumeRingState();
            CommandRing.enqueuePose(id, model.field_78800_c * scale, model.field_78797_d * scale,
                    model.field_78798_e * scale, model.field_78795_f, model.field_78796_g, model.field_78808_h);
        } else {
            pose(id, model.field_78800_c * scale, model.field_78797_d * scale, model.field_78798_e * scale,
                    model.field_78795_f, model.field_78796_g, model.field_78808_h,
                    HINTS && activeUnit == 0x84c0 ? bound : 0,
                    HINTS ? light | white | (AUDIT ? 1 << 18 : 0) : 0, state());
        }
        if (!AUDIT) return true;
        // Let vanilla execute the independent GL reference transform.
        ++auditPoses;
        referencePart = id;
        return false;
    }

    public static IBakedModel itemView(IBakedModel model, TransformType view) {
        return active() ? ItemMeshes.view(model, view) : null;
    }

    public static boolean beginItem(IBakedModel model, int color, ItemStack stack) {
        return active() && ItemMeshes.begin(model, color, stack);
    }

    public static void endItem() { if (active()) ItemMeshes.finish(); }

    static final boolean TRACE_CACHES = Boolean.getBoolean("nativeterrain.traceCaches");
    private static boolean gameList;

    public static boolean beginModel(IBakedModel model, float brightness, float red, float green, float blue) {
        return active() && !gameList && !presenting && !referenceDraw && !Labels.reference && !Holograms.auditing
                && !ItemMeshes.recording() && ModelMeshes.begin(model, brightness, red, green, blue);
    }

    public static void endModel() { if (active()) ModelMeshes.finish(); }
    static void beginMesh(int id) { CommandRing.flush(CommandRing.FLUSH_MESH); CommandRing.invalidatePlateList(id); listBegin(id); }
    static void endMesh() { CommandRing.flush(CommandRing.FLUSH_MESH); listEnd(); }
    static void recordMesh(int mode, int first, int count) {
        CommandRing.flush(CommandRing.FLUSH_MESH);
        arrays(mode, first, count, 0);
    }

    public static void clearItems() {
        if (!active()) return;
        CommandRing.clearPlates();
        ItemMeshes.clear();
        ModelMeshes.clear();
        Sprites.clear();
        Names.clear();
        Labels.clear();
        PlayerNames.clear();
        Holograms.clear();
        Armor.clear();
        Signs.clear();
        Skulls.clear();
        Tiles.clear();
        EndPortals.clear();
        EntityCull.clear();
        terrain.client.TickOpt.clearVisualCaches();
    }
    static void recordItem(int id, int mode, int count) {
        CommandRing.flush(CommandRing.FLUSH_MESH);
        CommandRing.invalidatePlateList(id);
        listBegin(id);
        try {
            arrays(mode, 0, count, 0);
        } finally {
            listEnd();
        }
    }
    static void playMesh(int id) {
        if (canRing()) {
            consumeRingState();
            CommandRing.enqueuePlay(id);
        } else {
            CommandRing.flush(CommandRing.FLUSH_LIST);
            listPlay(id, state());
        }
    }
    static void releaseLabels(int id, int count) {
        CommandRing.flush(CommandRing.FLUSH_MESH);
        CommandRing.invalidatePlateRange(id, count);
        listDelete(id, count);
    }
    static void deleteItems(int count) {
        CommandRing.flush(CommandRing.FLUSH_MESH);
        CommandRing.invalidatePlateRange(-count, count);
        listDelete(-count, count);
    }

    private static boolean referenceUpload;
    private static long plainUploads, litUploads;

    public static boolean uploadDraw(WorldRenderer w) {
        if (!active() || presenting || referenceDraw || Labels.reference || Signs.reference || Holograms.auditing
                || ItemMeshes.recording() || ModelMeshes.busy()
                || w.getClass() != WorldRenderer.class || w.func_178979_i() != GL11.GL_QUADS) return false;
        VertexFormat f = w.func_178973_g();
        int stride, elems, lastOffset;
        boolean hasColor = false, lit = false;
        if (f == DefaultVertexFormats.field_181709_i) {
            stride = 24; elems = 3; lastOffset = 20; hasColor = true;
            if (f.func_177338_f() != 24 || f.func_177345_h() != 3
                    || f.func_181720_d(0) != 0 || f.func_181720_d(1) != 12 || f.func_181720_d(2) != 20
                    || f.func_177348_c(0) != DefaultVertexFormats.field_181713_m
                    || f.func_177348_c(1) != DefaultVertexFormats.field_181715_o
                    || f.func_177348_c(2) != DefaultVertexFormats.field_181714_n) return false;
        } else if (f == DefaultVertexFormats.field_181704_d) {
            stride = 28; elems = 4; lastOffset = 24; hasColor = true; lit = true;
            if (f.func_177338_f() != 28 || f.func_177345_h() != 4
                    || f.func_181720_d(0) != 0 || f.func_181720_d(1) != 12
                    || f.func_181720_d(2) != 20 || f.func_181720_d(3) != 24
                    || f.func_177348_c(0) != DefaultVertexFormats.field_181713_m
                    || f.func_177348_c(1) != DefaultVertexFormats.field_181715_o
                    || f.func_177348_c(2) != DefaultVertexFormats.field_181714_n
                    || f.func_177348_c(3) != DefaultVertexFormats.field_181716_p) return false;
        } else if (f == DefaultVertexFormats.field_181707_g) {
            stride = 20; elems = 2; lastOffset = 12;
            if (f.func_177338_f() != 20 || f.func_177345_h() != 2
                    || f.func_181720_d(0) != 0 || f.func_181720_d(1) != 12
                    || f.func_177348_c(0) != DefaultVertexFormats.field_181713_m
                    || f.func_177348_c(1) != DefaultVertexFormats.field_181715_o) return false;
        } else if (f == DefaultVertexFormats.field_181705_e) {
            stride = 12; elems = 1; lastOffset = 0;
            if (f.func_177338_f() != 12 || f.func_177345_h() != 1
                    || f.func_181720_d(0) != 0
                    || f.func_177348_c(0) != DefaultVertexFormats.field_181713_m) return false;
        } else if (f == DefaultVertexFormats.field_181706_f) {
            stride = 16; elems = 2; lastOffset = 12; hasColor = true;
            if (f.func_177338_f() != 16 || f.func_177345_h() != 2
                    || f.func_181720_d(0) != 0 || f.func_181720_d(1) != 12
                    || f.func_177348_c(0) != DefaultVertexFormats.field_181713_m
                    || f.func_177348_c(1) != DefaultVertexFormats.field_181714_n) return false;
        } else return false;
        int count = w.func_178989_h();
        if (count < 4 || count > 65536 || (count & 3) != 0 || elems <= 0) return false;
        ByteBuffer src = w.func_178966_f();
        if (!src.isDirect() || src.limit() < count * stride) return false;
        if (canRing() && count * stride <= CommandRing.MAX_INLINE_QUADS) {
            consumeRingState();
            CommandRing.enqueueQuads(src, stride, count);
        } else {
            int mask = state();
            if (!quads(src, stride, count, mask)) {
                dirty |= mask;
                return false;
            }
        }
        if (AUDIT) {
            if (lit) litUploads++;
            else plainUploads++;
            referenceUpload = true;
            return false;
        }
        src.position(lastOffset);
        if (hasColor) net.minecraft.client.renderer.GlStateManager.func_179117_G();
        w.func_178965_a();
        return true;
    }
    private static native boolean quads(ByteBuffer src, int stride, int count, int mask);
    public static void glDrawArrays(int mode, int first, int count) {
        if (referenceUpload) referenceUpload = false;
        else if (active() && !presenting && !referenceDraw && !Labels.reference && !Signs.reference && !Holograms.auditing
                && !ModelMeshes.draw(mode, first, count) && !ItemMeshes.draw(mode, first, count))
            arrays(mode, first, count, state());
        if (!active() || (AUDIT && !optimizedDraw)) {
            GL11.glDrawArrays(mode, first, count);
            Shadow.drew();
        }
    }

    public static boolean nameplate(FontRenderer font, String name, int half, int y) {
        return active() && !Holograms.auditing && Labels.nameplate(font, name, half, y);
    }

    public static void endNameplate() { Labels.reference = false; }
    static boolean plate(int dim, int bright, int texture, int half, int y) {
        if (canRing() && boundTarget == 0 && !inSky && half >= 0 && half <= 8192 && (y == 0 || y == -10)
                && CommandRing.isPlateWarm(dim, bright, texture, half, y)) {
            int en = Shadow.enableBits();
            if ((en & (Shadow.ENABLE_TEXTURE0 | Shadow.ENABLE_LIGHTING | Shadow.ENABLE_DEPTH_TEST)) == 0
                    && (en & Shadow.ENABLE_ALPHA_TEST) != 0) {
                consumeRingState();
                CommandRing.enqueuePlate(dim, bright, texture, half, y);
                return true;
            }
        }
        boolean ok = replayPlate(dim, bright, texture, half, y, state());
        if (ok && CommandRing.isReady()) CommandRing.markPlateWarm(dim, bright, texture, half, y);
        return ok;
    }
    private static native boolean replayPlate(int dim, int bright, int texture, int half, int y, int mask);

    public static int labelWidth(FontRenderer font, String name) {
        return active() ? Labels.width(font, name) : font.func_78256_a(name);
    }

    public static int drawLabel(FontRenderer font, String name, int x, int y, int color) {
        return active() ? Labels.draw(font, name, x, y, color) : font.func_78276_b(name, x, y, color);
    }

    // FontRenderer emits one four-vertex strip per glyph. Store the color
    // with the vertices so that formatting codes can share a single draw.
    private static final int IMMEDIATE_BYTES = 24;
    private static final int GLYPH_BYTES = 4 * IMMEDIATE_BYTES;
    private static final FloatBuffer initialColor = BufferUtils.createFloatBuffer(16);
    private static int rgba;
    private static int channel(float f) { return Math.min(255, Math.max(0, (int) (f * 255 + .5f))); }
    private static int pack(float r, float g, float b, float a) {
        return channel(r) | (channel(g) << 8) | (channel(b) << 16) | (channel(a) << 24);
    }

    public static void glColor4f(float r, float g, float b, float a) {
        if (text && active()) rgba = pack(r, g, b, a);
        Shadow.glColor4f(r, g, b, a);
        white = r == 1 && g == 1 && b == 1 && a == 1 ? 1 << 17 : 0;
        dirty |= 1;
    }
    private static final ByteBuffer strip = BufferUtils.createByteBuffer(256 * GLYPH_BYTES);
    private static float u, v;
    private static int primitive, glyphStart;
    private static boolean text;
    public static void beginText() {
        if (!active()) return;
        flushText();
        strip.clear();
        Shadow.currentColor(initialColor);
        rgba = pack(initialColor.get(0), initialColor.get(1), initialColor.get(2), initialColor.get(3));
        text = true;
    }

    public static void flushText() {
        if (!text || strip.position() == 0 || !active()) return;
        int id = Labels.capture();
        if (id == 0) id = Signs.capture();
        if (id != 0) {
            CommandRing.flush(CommandRing.FLUSH_MESH);
            CommandRing.invalidatePlateList(id);
            listBegin(id);
        }
        try {
            if (!Labels.reference && !Signs.reference && !Holograms.auditing) {
                int count = strip.position() / IMMEDIATE_BYTES;
                if (id == 0 && canRing() && (count & 3) == 0 && count >= 4
                        && count * IMMEDIATE_BYTES <= CommandRing.MAX_INLINE_QUADS) {
                    consumeRingState();
                    CommandRing.enqueueFontQuads(strip, count);
                } else {
                    if (id == 0) CommandRing.flush(CommandRing.FLUSH_DRAW);
                    immediate(GL11.GL_QUADS, strip, count, id != 0 ? 0 : state(), true);
                }
            }
        } finally {
            if (id != 0) listEnd();
            strip.clear();
        }
        if (id != 0) playMesh(id);
    }

    public static void endText() {
        if (!active()) return;
        flushText();
        text = false;
    }

    public static void glBegin(int mode) {
        if (active()) {
            primitive = mode;
            if (!text) strip.clear();
            else if (strip.remaining() < GLYPH_BYTES) flushText();
            glyphStart = strip.position();
        }
        if (!active() || AUDIT) GL11.glBegin(mode);
    }

    public static void glVertex3f(float x, float y, float z) {
        boolean draw = active();
        if (draw) strip.putFloat(x).putFloat(y).putFloat(z).putInt(rgba).putFloat(u).putFloat(v);
        if (!draw || AUDIT) GL11.glVertex3f(x, y, z);
    }

    public static void glTexCoord2f(float x, float y) {
        boolean draw = active();
        if (draw) {
            u = x;
            v = y;
        }
        if (!draw || AUDIT) GL11.glTexCoord2f(x, y);
    }

    public static void glEnd() {
        if (!active() || AUDIT) GL11.glEnd();
        if (!active()) return;
        if (!text) {
            if (!Holograms.auditing) immediate(primitive, strip, strip.position() / IMMEDIATE_BYTES, state(), false);
        } else if (primitive != GL11.GL_TRIANGLE_STRIP || strip.position() - glyphStart != GLYPH_BYTES)
            throw new IllegalStateException("Unexpected FontRenderer geometry");
    }

    public static void glNewList(int id, int mode) {
        if (active()) {
            CommandRing.flush(CommandRing.FLUSH_LIST);
            CommandRing.invalidatePlateList(id);
            listBegin(id);
            gameList = true;
        }
        if (!active() || AUDIT) {
            Shadow.syncToGL();
            GL11.glNewList(id, mode);
            Shadow.listBegin(id, mode);
        }
    }
    public static void glEndList() {
        if (active()) {
            CommandRing.flush(CommandRing.FLUSH_LIST);
            gameList = false;
            listEnd();
        }
        if (!active() || AUDIT) {
            GL11.glEndList();
            Shadow.listEnd();
        }
    }
    public static void glCallList(int id) {
        if (active() && !Holograms.auditing) {
            if (AUDIT && referencePart == id) referencePart = 0;
            else playMesh(id);
        }
        if (!active() || AUDIT) {
            Shadow.syncToGL();
            GL11.glCallList(id);
            Shadow.called(id);
        }
    }
    public static void glDeleteLists(int id, int count) {
        if (active()) {
            CommandRing.flush(CommandRing.FLUSH_LIST);
            CommandRing.invalidatePlateRange(id, count);
            listDelete(id, count);
        }
        GL11.glDeleteLists(id, count);
        Shadow.listsDeleted(id, count);
    }

    public static void vboChanged() {
        if (active()) {
            CommandRing.flush(CommandRing.FLUSH_OTHER);
            forgetBuffer(0);
        }
    }
    public static void vboDeleted(int id) {
        if (active() && id != 0) {
            CommandRing.flush(CommandRing.FLUSH_OTHER);
            forgetBuffer(id);
        }
    }
    private static native void forgetBuffer(int id);

    public static void glDeleteTextures(int id) {
        if (active()) {
            CommandRing.flush(CommandRing.FLUSH_TEX);
            if (id == boundTarget) unbindFramebuffer();
            if (id == primary) {
                primary = 0;
                primaryTexture(0);
            }
            Signs.onTextureDeleted(id);
            CommandRing.invalidatePlateTexture(id);
            forget(id);
        }
        Shadow.glDeleteTextures(id);
    }

    public static void glTexImage2D(int target, int level, int internal, int width, int height, int border,
                                    int format, int type, IntBuffer data) {
        if (active()) CommandRing.flush(CommandRing.FLUSH_TEX);
        long t0 = SpikeProf.enabled ? System.nanoTime() : 0L;
        try {
            Shadow.syncTextureToGL();
            GL11.glTexImage2D(target, level, internal, width, height, border, format, type, data);
            if (active() && target == GL11.GL_TEXTURE_2D) {
                int id = Shadow.boundTexture();
                CommandRing.invalidatePlateTexture(id);
                if (DIRECT_TEX_INIT && (data == null || data.isDirect())) {
                    int byteOffset = data == null ? 0 : data.position() * 4;
                    int availBytes = data == null ? 0 : data.remaining() * 4;
                    texImage2D(id, level, internal, width, height, border, format, type, data, byteOffset, availBytes, 4);
                } else {
                    forget(id);
                }
            }
        } finally {
            if (t0 != 0L) SpikeProf.recordTex(System.nanoTime() - t0);
        }
    }

    public static void glTexImage2D(int target, int level, int internal, int width, int height, int border,
                                    int format, int type, ByteBuffer data) {
        if (active()) CommandRing.flush(CommandRing.FLUSH_TEX);
        long t0 = SpikeProf.enabled ? System.nanoTime() : 0L;
        try {
            Shadow.syncTextureToGL();
            GL11.glTexImage2D(target, level, internal, width, height, border, format, type, data);
            if (active() && target == GL11.GL_TEXTURE_2D) {
                int id = Shadow.boundTexture();
                CommandRing.invalidatePlateTexture(id);
                if (DIRECT_TEX_INIT && (data == null || data.isDirect())) {
                    int byteOffset = data == null ? 0 : data.position();
                    int availBytes = data == null ? 0 : data.remaining();
                    texImage2D(id, level, internal, width, height, border, format, type, data, byteOffset, availBytes, 1);
                } else {
                    forget(id);
                }
            }
        } finally {
            if (t0 != 0L) SpikeProf.recordTex(System.nanoTime() - t0);
        }
    }

    public static void glTexSubImage2D(int target, int level, int x, int y, int width, int height,
                                       int format, int type, IntBuffer data) {
        if (active()) CommandRing.flush(CommandRing.FLUSH_TEX);
        long t0 = SpikeProf.enabled ? System.nanoTime() : 0L;
        try {
            Shadow.syncTextureToGL();
            GL11.glTexSubImage2D(target, level, x, y, width, height, format, type, data);
            if (active() && target == GL11.GL_TEXTURE_2D) {
                int id = Shadow.boundTexture();
                if (data != null && data.isDirect()) {
                    subImage(id, level, x, y, width, height, format, type, data, data.position());
                } else {
                    forget(id);
                }
            }
        } finally {
            if (t0 != 0L) SpikeProf.recordTex(System.nanoTime() - t0);
        }
    }

    public static void glCopyTexSubImage2D(int target, int level, int xOffset, int yOffset,
                                           int x, int y, int width, int height) {
        if (active()) CommandRing.flush(CommandRing.FLUSH_TEX);
        long t0 = SpikeProf.enabled ? System.nanoTime() : 0L;
        try {
            if (active()) {
                Shadow.syncTextureToGL();
                copyImage(Shadow.boundTexture(), level, xOffset, yOffset, x, y, width, height);
            }
            if (!active() || AUDIT) GL11.glCopyTexSubImage2D(target, level, xOffset, yOffset, x, y, width, height);
        } finally {
            if (t0 != 0L) SpikeProf.recordTex(System.nanoTime() - t0);
        }
    }

    public static void glGetTexImage(int target, int level, int format, int type, IntBuffer out) {
        if (active() && primary != 0 && target == GL11.GL_TEXTURE_2D && level == 0
                && Shadow.boundTexture() == primary) {
            Framebuffer buffer = Minecraft.func_71410_x().func_147110_a();
            glReadPixels(0, 0, buffer.field_147622_a, buffer.field_147620_b, format, type, out);
        } else {
            Shadow.syncTextureToGL();
            GL11.glGetTexImage(target, level, format, type, out);
        }
    }

    public static void glReadPixels(int x, int y, int width, int height, int format, int type, IntBuffer data) {
        if (!active()) {
            GL11.glReadPixels(x, y, width, height, format, type, data);
            return;
        }
        ByteBuffer temporary = BufferUtils.createByteBuffer(Math.multiplyExact(Math.multiplyExact(width, height), 4));
        read(x, y, width, height, format, temporary);
        data.duplicate().put(temporary.asIntBuffer());
    }

    public static void useProgram(int id) {
        if (active()) {
            CommandRing.flush(CommandRing.FLUSH_OTHER);
            activeProgram = id;
            changed();
            PostEffects.use(id);
        }
    }
    public static void deleteProgram(int id) {
        if (active()) {
            CommandRing.flush(CommandRing.FLUSH_OTHER);
            if (activeProgram == id) activeProgram = 0;
            PostEffects.delete(id);
        }
    }
    static native void compiler(String path);
    static native void compile(int id, String vertex, String fragment, int[] locations, int[] samplers);
    static native void program(int id);
    static native void releaseProgram(int id);

    public static String timings() { return TIMING && active() ? timing(false) : ""; }

    public static String stages() { return TIMING && active() ? timing(true) : ""; }
    public static void stage(int id) { if (TIMING && active()) { CommandRing.flush(CommandRing.FLUSH_OTHER); mark(id); } }
    private static native String timing(boolean details);
    private static native void mark(int stage);
    private static native String open(long display, long window, boolean vsync, boolean threaded, boolean timed,
                                      boolean swap, boolean compact, boolean submit, boolean hostDraws, boolean tune,
                                      boolean materials, boolean occlusion);
    private static native void initShadow(ByteBuffer stateBuf, boolean audit);
    static native void initRing(ByteBuffer ringBuf, boolean asyncPose);
    static native void submitRing(int bytes);
    private static native void reconfigure(long display, long window, boolean vsync);
    private static native void close();
    private static native void present(boolean retain);
    public static void drain() { CommandRing.flush(CommandRing.FLUSH_FRAME); nativeDrain(); }
    private static native void nativeDrain();
    private static native void clear(int mask, boolean shadowed);
    private static native void arrays(int mode, int first, int count, int changes);
    private static native void immediate(int mode, ByteBuffer data, int count, int changes, boolean colored);
    private static native void listBegin(int id);
    private static native void listEnd();
    private static native void pose(int id, float x, float y, float z, float pitch, float yaw, float roll,
                                    int texture, int hints, int changes);
    private static native void listPlay(int id, int changes);
    private static native void listDelete(int id, int count);
    private static native void forget(int texture);
    private static native void texImage2D(int id, int level, int internal, int width, int height, int border,
                                          int format, int type, Buffer data, int byteOffset, int availBytes,
                                          int elemBytes);
    private static native long directTexInits();
    private static native long glTexReadbacks();
    private static native void resetSampler(int id);
    private static native void subImage(int id, int level, int x, int y, int w, int h, int format, int type,
                                        IntBuffer data, int position);
    private static native void copyImage(int id, int level, int dx, int dy, int x, int y, int width, int height);
    public static void read(int x, int y, int width, int height, int format, ByteBuffer result) {
        CommandRing.flush(CommandRing.FLUSH_FRAME);
        nativeRead(x, y, width, height, format, result);
    }
    private static native void nativeRead(int x, int y, int width, int height, int format, ByteBuffer result);
    public static boolean upload(int id, int capacity, int offset, ByteBuffer source, int size, long budget, int coverage) {
        CommandRing.flush(CommandRing.FLUSH_OTHER);
        return nativeUpload(id, capacity, offset, source, size, budget, coverage);
    }
    private static native boolean nativeUpload(int id, int capacity, int offset, ByteBuffer source, int size, long budget, int coverage);
    public static boolean uploadFallbackBuffer(int id, ByteBuffer source, int bytes) {
        if (!active() || id == 0 || source == null || bytes <= 0) return false;
        CommandRing.flush(CommandRing.FLUSH_MESH);
        return nativeUploadFallback(id, source, bytes);
    }
    public static boolean drawFallbackBuffer(int id) {
        if (!active() || id == 0 || presenting || referenceDraw || Labels.reference
                || Signs.reference || Holograms.auditing) return false;
        if (!nativeDrawFallback(id, state())) return false;
        if (AUDIT && !optimizedDraw) {
            referenceUpload = true;
            return false;
        }
        return true;
    }
    public static void discardFallbackBuffer(int id) {
        if (!active() || id == 0) return;
        CommandRing.flush(CommandRing.FLUSH_MESH);
        nativeDiscardFallback(id);
    }
    private static native boolean nativeUploadFallback(int id, ByteBuffer source, int bytes);
    private static native boolean nativeDrawFallback(int id, int changes);
    private static native void nativeDiscardFallback(int id);
    private static native boolean supportsLayers();
    private static native int defaultTerrainMiB();
    public static boolean layers() { return layers && active(); }
    public static void layer(IntBuffer pages) { layer(pages, false); }
    public static void layer(IntBuffer pages, boolean ordered) {
        if (pages.position() != 0) drawLayer(pages, pages.position(), ordered, state());
        pages.clear();
    }
    private static native void drawLayer(IntBuffer pages, int words, boolean ordered, int changes);
    public static void discard(int id) { CommandRing.flush(CommandRing.FLUSH_OTHER); nativeDiscard(id); }
    private static native void nativeDiscard(int id);
    public static void draw(int id, int[] ranges, int count) { drawPage(id, ranges, count, state()); }
    private static native void drawPage(int id, int[] ranges, int count, int changes);
    public static void cullBoxes(FloatBuffer boxes, ByteBuffer flags, ByteBuffer outVis,
                                 int count, float[] viewProj16) {
        if (FLUSH_BEFORE_CULL) CommandRing.flush(CommandRing.FLUSH_OTHER);
        nativeCullBoxes(boxes, flags, outVis, count, viewProj16);
    }
    private static native void nativeCullBoxes(FloatBuffer boxes, ByteBuffer flags, ByteBuffer outVis,
                                               int count, float[] viewProj16);
}
