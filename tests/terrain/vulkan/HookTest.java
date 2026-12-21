package terrain.vulkan;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.JarURLConnection;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import terrain.launch.TerrainTransformer;

/** Check the packaged transformer against real SRG game and Forge bytecode. */
public final class HookTest {
    private final TerrainTransformer transformer = new TerrainTransformer();
    private final Set<String> api = new HashSet<>();
    private final Set<String> covered = new HashSet<>();
    private int classes, calls, occupancyHooks, particles, shadows, layouts;
    private int dirtyWrites, rebuildFilters, viewUpdates, eventHooks, hologramHooks, lightHooks, frameHooks;
    private int armorFastHooks, heldFastHooks, headFastHooks, layerSkipHooks, belowNameHooks, endPortalHooks;

    private void inspect(String name, byte[] bytes) {
        String mapped = name.replace('/', '.');
        byte[] patched = transformer.transform(mapped, mapped, bytes);
        if (patched != bytes) {
            if (transformer.transform(mapped, mapped, patched) != patched)
                throw new AssertionError("Double transform " + mapped);
            classes++;
        }
        if ("net/minecraft/client/renderer/chunk/RenderChunk".equals(name)) StampTest.check(patched);
        ClassNode type = new ClassNode(Opcodes.ASM5);
        new ClassReader(patched).accept(type, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        for (Object o : type.methods) {
            for (AbstractInsnNode n : ((MethodNode) o).instructions.toArray()) {
                if (!(n instanceof MethodInsnNode)) continue;
                MethodInsnNode m = (MethodInsnNode) n;
                if ("terrain/client/SectionSearch".equals(m.owner)) {
                    if (m.name.equals("updateFlag") && name.endsWith("/RenderChunk")) dirtyWrites++;
                    if (m.name.equals("rebuilds") && name.endsWith("/RenderGlobal")) rebuildFilters++;
                    if (m.name.equals("reposition") && name.endsWith("/RenderGlobal")) viewUpdates++;
                }
                if ("terrain/vulkan/Vertices".equals(m.owner)) {
                    if (m.name.equals("plain") && name.endsWith("/WorldRenderer")) layouts++;
                    else if (m.name.equals("particle") && name.endsWith("/EntityFX")) particles++;
                    else if (m.name.equals("shadow") && name.endsWith("/Render")) shadows++;
                    else throw new AssertionError("Unexpected vertex writer");
                } else if ("terrain/client/SectionOccupancy".equals(m.owner)) {
                    if (!name.equals("net/minecraft/util/ClassInheritanceMultiMap")
                            || !"add".equals(((MethodNode) o).name) || !"added".equals(m.name)
                            || !"(Ljava/util/Collection;)V".equals(m.desc) || m.getOpcode() != Opcodes.INVOKESTATIC)
                        throw new AssertionError("Misplaced entity index notification");
                    occupancyHooks++;
                } else if ("terrain/vulkan/Events".equals(m.owner)) {
                    if ("beginFrame".equals(m.name) && name.endsWith("/EntityRenderer")) eventHooks++;
                } else if ("terrain/vulkan/Holograms".equals(m.owner)) {
                    if (("render".equals(m.name) && name.endsWith("/RenderManager"))
                            || ("shouldRender".equals(m.name) && name.endsWith("/Render"))) hologramHooks++;
                } else if ("terrain/vulkan/EntityLight".equals(m.owner)) {
                    if (("eye".equals(m.name) && name.endsWith("/RenderManager")
                            && "(Lnet/minecraft/entity/Entity;F)I".equals(m.desc))
                            || ("tint".equals(m.name) && name.endsWith("/RendererLivingEntity")
                            && "func_177092_a".equals(((MethodNode) o).name))
                            || ("entityBlockLoaded".equals(m.name) && name.endsWith("/RenderGlobal")
                            && "func_180446_a".equals(((MethodNode) o).name))) lightHooks++;
                    else throw new AssertionError("Misplaced entity light hook in " + mapped);
                } else if ("terrain/vulkan/Armor".equals(m.owner)) {
                    if (!"renderLayer".equals(m.name) || !name.endsWith("/LayerArmorBase")
                            || !"func_177141_a".equals(((MethodNode) o).name))
                        throw new AssertionError("Misplaced armor fast hook in " + mapped);
                    armorFastHooks++;
                } else if ("terrain/vulkan/ItemMeshes".equals(m.owner)) {
                    if ("renderHeldItem".equals(m.name) && name.endsWith("/LayerHeldItem")
                            && "func_177141_a".equals(((MethodNode) o).name)) {
                        heldFastHooks++;
                    } else if ("renderCustomHead".equals(m.name) && name.endsWith("/LayerCustomHead")
                            && "func_177141_a".equals(((MethodNode) o).name)) {
                        headFastHooks++;
                    } else {
                        throw new AssertionError("Misplaced item mesh hook in " + mapped + " " + m.name);
                    }
                } else if ("terrain/vulkan/Players".equals(m.owner)) {
                    if ("renderLayers".equals(m.name) && name.endsWith("/RendererLivingEntity")
                            && "func_177093_a".equals(((MethodNode) o).name)) layerSkipHooks++;
                    else if ("belowNameLabel".equals(m.name) && name.endsWith("/RenderPlayer")
                            && "func_177069_a".equals(((MethodNode) o).name)) belowNameHooks++;
                    else throw new AssertionError("Misplaced Players hook in " + mapped);
                } else if ("terrain/vulkan/Frames".equals(m.owner)) {
                    if (!"holder".equals(m.name) || !name.endsWith("/RenderItemFrame")
                            || !"func_82402_b".equals(((MethodNode) o).name))
                        throw new AssertionError("Misplaced item frame holder in " + mapped);
                    frameHooks++;
                } else if ("terrain/vulkan/EndPortals".equals(m.owner)) {
                    if (("enqueue".equals(m.name) && name.endsWith("/TileEntityEndPortalRenderer")
                            && "func_180535_a".equals(((MethodNode) o).name))
                            || (("beginPass".equals(m.name) || "flush".equals(m.name) || "endPass".equals(m.name))
                            && name.endsWith("/RenderGlobal")
                            && "func_180446_a".equals(((MethodNode) o).name))) {
                        endPortalHooks++;
                    } else {
                        throw new AssertionError("Misplaced EndPortals hook in " + mapped + " " + m.name);
                    }
                } else if ("terrain/vulkan/Vulkan".equals(m.owner)) {
                    if (!api.contains(m.name + m.desc))
                        throw new AssertionError("Invalid bridge " + m.name + m.desc);
                    calls++;
                    covered.add(m.name);
                } else if (m.owner.startsWith("org/lwjgl/opengl/") &&
                        (m.name.startsWith("glDraw") || m.name.startsWith("glCallList")
                        || m.name.equals("glBegin") || m.name.equals("glClear")
                        || m.name.equals("glReadPixels") || m.name.equals("glGetTexImage")
                        || (m.owner.endsWith("/Display") && (m.name.equals("update") || m.name.equals("swapBuffers"))))) {
                    throw new AssertionError("Unrouted call in " + mapped + " " + m.name + m.desc);
                }
            }
        }
    }

    private void scan(String resource) throws Exception {
        JarURLConnection connection = (JarURLConnection) HookTest.class.getResource(resource).openConnection();
        try (JarFile jar = connection.getJarFile()) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String path = entry.getName();
                if (!path.endsWith(".class") || !(path.startsWith("net/minecraft/client/")
                        || path.equals("net/minecraft/entity/DataWatcher.class")
                        || path.equals("net/minecraft/world/World.class")
                        || path.equals("net/minecraft/util/ScreenShotHelper.class")
                        || path.equals("net/minecraft/util/ClassInheritanceMultiMap.class")
                        || path.startsWith("net/minecraftforge/client/")
                        || path.startsWith("net/minecraftforge/fml/client/Gui"))) continue;
                try (InputStream data = jar.getInputStream(entry)) {
                    ClassReader reader = new ClassReader(data);
                    ClassWriter plain = new ClassWriter(0);
                    reader.accept(plain, 0);
                    inspect(reader.getClassName(), plain.toByteArray());
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        HookTest test = new HookTest();
        CenterTest.run();
        terrain.launch.DirectTest.run();
        terrain.launch.WatcherTest.run();
        EntityRenderTest.run();
        EntityCullTest.run();
        terrain.launch.PlayerFramesHookTest.run();
        PlayerFramesTest.run();
        terrain.launch.EntityLayerHookTest.run();
        EntityFastPathTest.run();
        SamplerHeldItemTest.run();
        terrain.launch.TickHooksTest.run();
        LabelItemMeshTest.run();
        LinuxWindowTest.run();
        WindowsWindowTest.run();
        EndPortalsTest.run();
        // A stock entity only formats its own name. A player and a villager
        // build theirs from a team or a profession and keep the game's path.
        if (!Names.stock(net.minecraft.entity.item.EntityArmorStand.class)
                || !Names.stock(net.minecraft.entity.monster.EntityZombie.class)
                || Names.stock(net.minecraft.entity.passive.EntityVillager.class)
                || Names.stock(net.minecraft.client.entity.EntityOtherPlayerMP.class)
                || Names.stock(Object.class)) throw new AssertionError("Entity name ownership");
        for (Method method : Vulkan.class.getDeclaredMethods()) {
            int flags = method.getModifiers();
            if (Modifier.isPublic(flags) && Modifier.isStatic(flags))
                test.api.add(method.getName() + Type.getMethodDescriptor(method));
        }
        test.scan("/net/minecraft/client/Minecraft.class");
        test.scan("/net/minecraftforge/client/ForgeHooksClient.class");
        if (test.dirtyWrites != 1 || test.rebuildFilters != 1 || test.viewUpdates != 1)
            throw new AssertionError("Missing section and view hooks");
        if (test.occupancyHooks != 1) throw new AssertionError("Entity index notification count " + test.occupancyHooks);
        if (test.eventHooks != 1) throw new AssertionError("EntityRenderer event latch hook count " + test.eventHooks);
        if (test.hologramHooks != 2) throw new AssertionError("Hologram hooks count " + test.hologramHooks);
        // The brightness, eye light, and RenderGlobal entity block-loaded queries go through EntityLight.
        if (test.lightHooks != 4) throw new AssertionError("Entity light hooks count " + test.lightHooks);
        if (test.frameHooks != 1) throw new AssertionError("Item frame holder hooks count " + test.frameHooks);
        if (test.armorFastHooks != 1) throw new AssertionError("Armor fast hook count " + test.armorFastHooks);
        if (test.heldFastHooks != 1) throw new AssertionError("Held item fast hook count " + test.heldFastHooks);
        if (test.headFastHooks != 1) throw new AssertionError("Custom head fast hook count " + test.headFastHooks);
        if (test.layerSkipHooks != 1) throw new AssertionError("Player layer skip hook count " + test.layerSkipHooks);
        if (test.belowNameHooks != 1) throw new AssertionError("Below-name score hook count " + test.belowNameHooks);
        if (test.endPortalHooks < 6) throw new AssertionError("EndPortal hooks count " + test.endPortalHooks);
        for (String name : Arrays.asList("start", "update", "destroy", "activeTexture", "beginSky", "endSky", "glBegin", "glDrawArrays", "glColor4f",
                "clientRadius", "combinedLight", "armorArgs", "armorName", "armorColor", "beginArmorLayer", "endArmorLayer", "skipArmorAngles", "active", "audit", "auditWatcher", "formattedName", "uploadDraw", "nameplate", "endNameplate", "plainName", "crouched", "visiblePart", "labelWidth", "drawLabel", "modelPart", "itemView", "beginItem", "endItem", "beginModel", "endModel", "beginText", "endText", "flushText", "glCallList", "glMatrixMode", "matrixChanged", "glClear", "glReadPixels", "glGetTexImage", "glCopyTexSubImage2D",
                "samplerChanged", "setFilters", "glTexSubImage2D", "glNewList", "glDeleteLists", "vboChanged", "vboDeleted",
                "useProgram", "deleteProgram", "screen", "bindFramebuffer", "unbindFramebuffer"))
            if (!test.covered.contains(name)) throw new AssertionError("Missing " + name);
        for (Method m : net.minecraft.client.renderer.entity.RenderPlayer.class.getDeclaredMethods())
            if ("func_77030_a".equals(m.getName())) throw new AssertionError("Player tint override");
        Object[] outer = ArmorNames.arguments(4), suffix = ArmorNames.arguments(1);
        suffix[0] = "overlay";
        outer[0] = "example";
        outer[1] = "leather";
        outer[2] = 2;
        outer[3] = ArmorNames.consume("_%s", suffix);
        Object[] inner = ArmorNames.arguments(4);
        if (outer == inner) throw new AssertionError("Reentrant armor formatting");
        ArmorNames.consume("%s%s%s%s", inner);
        if (!ArmorNames.consume("%s/%s/%d%s", outer).equals("example/leather/2_overlay")
                || ArmorNames.arguments(4) != outer || outer[0] != null || suffix[0] != null)
            throw new AssertionError("Nested armor formatting or release");
        ArmorNames.consume("%s%s%s%s", outer);
        for (String domain : Arrays.asList("minecraft", "example")) {
            for (int i = 0; i < 200; ++i) {
                Object[] format = {domain, "steel" + i, i % 2 + 1, i % 4 == 0 ? "_overlay" : ""};
                String template = "%s:textures/models/armor/%s_layer_%d%s.png";
                String name = ArmorNames.format(template, format);
                if (!name.equals(String.format(template, format)) || name != ArmorNames.format(template, format))
                    throw new AssertionError("Stale armor texture name");
            }
        }
        if (test.particles != 4 || test.shadows != 4 || test.layouts != 1)
            throw new AssertionError("Vertex hooks " + test.particles + "/" + test.shadows + "/" + test.layouts);
        System.out.println("PASS Vulkan hooks in " + test.classes + " classes, " + test.calls + " call sites");
    }
}
