package terrain.launch;

import net.minecraft.launchwrapper.IClassTransformer;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Version-specific substitutions confined to the world renderer and its section records. */
public final class TerrainTransformer implements IClassTransformer, Opcodes {
    private static final boolean VULKAN = Boolean.getBoolean("nativeterrain.vulkan");
    private static final String RENDER = "net/minecraft/client/renderer/";
    private static final String SECTION = RENDER + "chunk/RenderChunk";
    private static final String VBO = RENDER + "vertex/VertexBuffer";
    private static final String FORMAT = "L" + RENDER + "vertex/VertexFormat;";
    private static final String BUFFER = "terrain/client/TerrainBuffer";
    private static final String LIST = "terrain/client/TerrainList";

    /** Classes whose draws and resource calls the Vulkan hooks route. */
    static boolean intercepts(String mappedName) {
        return VULKAN && mappedName != null && (mappedName.startsWith("net.minecraft.client.")
                || mappedName.equals("net.minecraft.util.ScreenShotHelper")
                || mappedName.startsWith("net.minecraftforge.client.") || mappedName.startsWith("net.minecraftforge.fml.client.Gui"));
    }

    @Override public byte[] transform(String name, String mappedName, byte[] bytes) {
        // The state shadow follows every class that can reach OpenGL, not only the game's.
        return ShadowHooks.apply(mappedName, game(mappedName, bytes), intercepts(mappedName));
    }

    private byte[] game(String mappedName, byte[] bytes) {
        if (bytes == null) return null;
        boolean sky = "net.minecraftforge.client.ForgeHooksClient".equals(mappedName)
                && !Boolean.getBoolean("nativeterrain.noSkyCache") && !Boolean.getBoolean("nativeterrain.disable");
        boolean section = "net.minecraft.client.renderer.chunk.RenderChunk".equals(mappedName);
        boolean info = "net.minecraft.client.renderer.RenderGlobal$ContainerLocalRenderInformation".equals(mappedName);
        boolean global = "net.minecraft.client.renderer.RenderGlobal".equals(mappedName);
        boolean intercept = intercepts(mappedName);
        boolean occupancy = VULKAN && "net.minecraft.util.ClassInheritanceMultiMap".equals(mappedName)
                && !Boolean.getBoolean("nativeterrain.liveEntities");
        boolean watcher = VULKAN && "net.minecraft.entity.DataWatcher".equals(mappedName)
                && !Boolean.getBoolean("nativeterrain.noWatcherMirror");
        boolean world = "net.minecraft.world.World".equals(mappedName);
        boolean centers = VULKAN && world && !Boolean.getBoolean("nativeterrain.noCenters");
        boolean light = VULKAN && world && !Boolean.getBoolean("nativeterrain.noLightPath");
        boolean tile = VULKAN && TileHooks.targets(mappedName);
        boolean debox = VULKAN && OptiFineSupport.installed()
                && !Boolean.getBoolean("nativeterrain.noOptiFineDebox");
        boolean optifine = debox && OptiFineHooks.targets(mappedName);
        boolean tick = !Boolean.getBoolean("nativeterrain.disable") && TickHooks.targets(mappedName);
        boolean spike = !Boolean.getBoolean("nativeterrain.noSpikeHooks") && SpikeHooks.targets(mappedName);
        // Independent of the renderer in use. Skipped entirely on request.
        boolean memory = "net.minecraft.client.Minecraft".equals(mappedName)
                && !Boolean.getBoolean("nativeterrain.keepWorldGc");
        if (!section && !info && !global && !intercept && !sky && !occupancy && !watcher && !centers && !light && !memory && !tile && !optifine && !tick && !spike)
            return bytes;
        if (OptiFineSupport.installed() && !OptiFineSupport.compatible()) {
            if (!spike) return bytes;
            ClassNode spikeOnly = new ClassNode(ASM5);
            new ClassReader(bytes).accept(spikeOnly, 0);
            return SpikeHooks.patch(spikeOnly) ? write(spikeOnly) : bytes;
        }

        ClassNode type = new ClassNode(ASM5);
        new ClassReader(bytes).accept(type, 0);
        if (optifine) return OptiFineHooks.patch(type) ? write(type) : bytes;
        if (world) {
            boolean changed = centers && VisibilityHooks.centers(type);
            if (light && !refersTo(type, "combinedLight")) changed |= VulkanHooks.worldLight(type);
            if (tick && TickHooks.patch(type)) changed = true;
            return changed ? write(type) : bytes;
        }
        if (occupancy) return VisibilityHooks.occupancy(type) ? write(type) : bytes;
        if (watcher) return WatcherHooks.patch(type) ? write(type) : bytes;
        boolean vulkan = intercept && VulkanHooks.patch(type);
        if (intercept && EntityHooks.patch(type)) vulkan = true;
        if (tile && TileHooks.patch(type)) vulkan = true;
        if (intercept && OptiFineSupport.installed() && !Boolean.getBoolean("nativeterrain.noDirectCalls")
                && DirectCalls.patch(type)) vulkan = true;
        if (memory && MemoryHooks.patch(type)) vulkan = true;
        if (tick && TickHooks.patch(type)) vulkan = true;
        if (spike && !global && SpikeHooks.patch(type)) vulkan = true;
        boolean skyChanged = sky && SkyHooks.patch(type);
        if (!global && !section && !info) return vulkan || skyChanged ? write(type) : bytes;
        boolean m5 = VULKAN && OptiFineSupport.installed() && !Boolean.getBoolean("nativeterrain.noM5Walk");
        if (info) {
            if (!VisibilityHooks.INFO.equals(type.name)
                    || !(m5 ? M5Hooks.info(type) : VisibilityHooks.accessor(type))) return bytes;
            return write(type);
        }
        if (!(section ? SECTION : RENDER + "RenderGlobal").equals(type.name)) return bytes;
        int invalidations = 0;
        int changes = 0;
        boolean releaseHook = false;
        for (Object entry : type.methods) {
            MethodNode method = (MethodNode) entry;
            if (!section) {
                CloudHooks.patch(method);
                if (m5) M5Hooks.patch(type, method);
                else VisibilityHooks.search(method, VULKAN);
                VisibilityHooks.filter(method);
                VisibilityHooks.camera(method);
                if (VULKAN) CullHooks.patch(method);
                if ("func_72712_a".equals(method.name)) {
                    for (AbstractInsnNode n : method.instructions.toArray()) {
                        if (n.getOpcode() != INVOKEVIRTUAL) continue;
                        MethodInsnNode call = (MethodInsnNode) n;
                        if ((RENDER + "ViewFrustum").equals(call.owner) && "func_178160_a".equals(call.name)
                                && "()V".equals(call.desc))
                            method.instructions.insert(call, new MethodInsnNode(INVOKESTATIC,
                                    "terrain/client/NativeTerrain", "releaseCaches", "()V", false));
                    }
                }
            }
            if (section && ("func_178580_a".equals(method.name) || "func_178585_h".equals(method.name)))
                invalidations += VisibilityHooks.compiled(method);
            if ("<init>".equals(method.name) || (!section && "func_72712_a".equals(method.name))) {
                changes += substitute(method, section);
            }
            if (section && "func_178576_a".equals(method.name)
                    && "(Lnet/minecraft/util/BlockPos;)V".equals(method.desc)) {
                // RenderChunk objects move as the camera crosses the view-frustum grid.
                InsnList hook = new InsnList();
                hook.add(new VarInsnNode(ALOAD, 0));
                hook.add(new MethodInsnNode(INVOKESTATIC, BUFFER, "onMove", "(L" + SECTION + ";)V", false));
                method.instructions.insert(hook);
                releaseHook = true;
            }
        }
        // Unknown shape or already transformed. Never install a partial edit of a class.
        if (changes != (section ? 1 : 2) || (section && (!releaseHook || invalidations != 2))) return bytes;
        if (section && VULKAN && !Boolean.getBoolean("nativeterrain.objectStamps"))
            VisibilityHooks.stamps(type);
        if (section && m5) M5Hooks.section(type);
        if (section && debox) OptiFineHooks.patchSection(type);
        if (!section && spike) SpikeHooks.patch(type);
        return write(type);
    }

    private static boolean refersTo(ClassNode type, String bridge) {
        for (Object raw : type.methods)
            for (AbstractInsnNode n : ((MethodNode) raw).instructions.toArray())
                if (n instanceof MethodInsnNode && "terrain/vulkan/Vulkan".equals(((MethodInsnNode) n).owner)
                        && bridge.equals(((MethodInsnNode) n).name)) return true;
        return false;
    }

    private static byte[] write(ClassNode type) {
        ClassWriter out = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(out);
        return out.toByteArray();
    }

    private static int substitute(MethodNode method, boolean section) {
        String from = section ? VBO : RENDER + "VboRenderList";
        String to = section ? BUFFER : LIST;
        int changed = 0;
        for (AbstractInsnNode n = method.instructions.getFirst(); n != null; n = n.getNext()) {
            if (n.getOpcode() != NEW || !from.equals(((TypeInsnNode) n).desc)) continue;
            AbstractInsnNode dup = nextInstruction(n);
            if (dup == null || dup.getOpcode() != DUP) continue;
            AbstractInsnNode init = nextInstruction(dup);
            if (section) {
                if (init == null || init.getOpcode() != GETSTATIC) continue;
                init = nextInstruction(init);
            }
            if (init == null || init.getOpcode() != INVOKESPECIAL) continue;
            MethodInsnNode call = (MethodInsnNode) init;
            if (!from.equals(call.owner) || !"<init>".equals(call.name)
                    || !(section ? "(" + FORMAT + ")V" : "()V").equals(call.desc)) continue;

            ((TypeInsnNode) n).desc = to;
            call.owner = to;
            if (section) {
                method.instructions.insertBefore(init, new VarInsnNode(ALOAD, 0));
                call.desc = "(" + FORMAT + "L" + SECTION + ";)V";
            }
            changed++;
        }
        return changed;
    }

    private static AbstractInsnNode nextInstruction(AbstractInsnNode n) {
        do { n = n.getNext(); } while (n != null && n.getOpcode() < 0);
        return n;
    }
}
