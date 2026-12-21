package terrain.launch;

import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.BasicVerifier;
import org.objectweb.asm.tree.analysis.SimpleVerifier;
import org.objectweb.asm.util.CheckClassAdapter;

/**
 * Bytecode verification tests for Wave 7C SpikeHooks:
 * - Real Forge 1.8.9 SRG classes (Minecraft, RenderGlobal, GuiIngameForge)
 * - Idempotency, BasicVerifier, and CheckClassAdapter frame verification
 * - Kill-switch (-Dnativeterrain.noSpikeHooks=true)
 * - Multi-exit / OptiFine-style RenderGlobal method shapes
 */
public final class SpikeHooksTest implements Opcodes {
    private static final String PROF = SpikeHooks.TARGET;
    private static final TerrainTransformer TRANSFORMER = new TerrainTransformer();

    private SpikeHooksTest() {}

    private static byte[] readClass(String internalName) throws Exception {
        try (InputStream in = SpikeHooksTest.class.getResourceAsStream("/" + internalName + ".class")) {
            if (in == null) throw new AssertionError("Missing class resource " + internalName);
            ClassReader r = new ClassReader(in);
            ClassWriter w = new ClassWriter(0);
            r.accept(w, 0);
            return w.toByteArray();
        }
    }

    private static ClassNode verifyAndRead(byte[] bytes, boolean fullVerify) throws Exception {
        // 1. CheckClassAdapter structural, opcode, descriptor, and frame checks across the entire class.
        new ClassReader(bytes).accept(new CheckClassAdapter(new ClassWriter(0), true), 0);

        // 2. BasicVerifier dataflow + stack verification across every method in the class.
        ClassNode node = new ClassNode(ASM5);
        new ClassReader(bytes).accept(node, 0);
        for (Object raw : node.methods) {
            MethodNode m = (MethodNode) raw;
            if (m.instructions.size() != 0) new Analyzer(new BasicVerifier()).analyze(node.name, m);
        }

        // 3. Full CheckClassAdapter.verify when all referenced runtime libs are on the test classpath.
        if (fullVerify) {
            StringWriter sw = new StringWriter();
            CheckClassAdapter.verify(new ClassReader(bytes), SpikeHooksTest.class.getClassLoader(), false,
                    new PrintWriter(sw));
            String report = sw.toString();
            if (!report.isEmpty()) {
                throw new AssertionError("CheckClassAdapter verification failed for " + node.name + ":\n" + report);
            }
        }
        return node;
    }

    /** Run SimpleVerifier on a specific patched method even when unrelated runtime-only libs (gson/twitch) are absent. */
    private static void verifyMethodTypes(ClassNode owner, MethodNode method) throws Exception {
        Type self = Type.getObjectType(owner.name);
        Type superType = owner.superName != null ? Type.getObjectType(owner.superName) : null;
        SimpleVerifier verifier = new SimpleVerifier(self, superType, false) {
            @Override protected boolean isInterface(Type t) {
                try {
                    return super.isInterface(t);
                } catch (RuntimeException | LinkageError ignored) {
                    return false;
                }
            }

            @Override protected Type getSuperClass(Type t) {
                try {
                    return super.getSuperClass(t);
                } catch (RuntimeException | LinkageError ignored) {
                    return Type.getObjectType("java/lang/Object");
                }
            }

            @Override protected boolean isAssignableFrom(Type t, Type u) {
                try {
                    return super.isAssignableFrom(t, u);
                } catch (RuntimeException | LinkageError ignored) {
                    return true;
                }
            }

            @Override protected boolean isSubTypeOf(BasicValue value, BasicValue expected) {
                try {
                    return super.isSubTypeOf(value, expected);
                } catch (RuntimeException | LinkageError ignored) {
                    return true;
                }
            }
        };
        verifier.setClassLoader(SpikeHooksTest.class.getClassLoader());
        new Analyzer(verifier).analyze(owner.name, method);
    }

    private static MethodNode findMethod(ClassNode node, String name, String desc) {
        for (Object raw : node.methods) {
            MethodNode m = (MethodNode) raw;
            if (name.equals(m.name) && desc.equals(m.desc)) return m;
        }
        throw new AssertionError("Missing method " + node.name + "." + name + desc);
    }

    private static int countCall(MethodNode method, String owner, String name) {
        int count = 0;
        for (AbstractInsnNode n : method.instructions.toArray()) {
            if (n instanceof MethodInsnNode) {
                MethodInsnNode c = (MethodInsnNode) n;
                if (owner.equals(c.owner) && name.equals(c.name)) count++;
            }
        }
        return count;
    }

    private static int countAllSpikeCalls(ClassNode node) {
        int count = 0;
        for (Object raw : node.methods) {
            MethodNode m = (MethodNode) raw;
            for (AbstractInsnNode n : m.instructions.toArray()) {
                if (n instanceof MethodInsnNode && PROF.equals(((MethodInsnNode) n).owner)) count++;
            }
        }
        return count;
    }

    private static byte[] transformAndCheckIdempotent(String internalName, byte[] raw) {
        String mapped = internalName.replace('/', '.');
        byte[] patched = TRANSFORMER.transform(mapped, mapped, raw);
        if (patched == raw) throw new AssertionError("Class not patched: " + mapped);
        if (TRANSFORMER.transform(mapped, mapped, patched) != patched)
            throw new AssertionError("Class not idempotent: " + mapped);
        return patched;
    }

    private static void testRealForgeClasses() throws Exception {
        // 1. Minecraft.func_71411_J (runGameLoop)
        byte[] mcRaw = readClass("net/minecraft/client/Minecraft");
        byte[] mcPatched = transformAndCheckIdempotent("net/minecraft/client/Minecraft", mcRaw);
        ClassNode mcNode = verifyAndRead(mcPatched, false);
        MethodNode runLoop = findMethod(mcNode, "func_71411_J", "()V");
        verifyMethodTypes(mcNode, runLoop);
        if (countCall(runLoop, PROF, "frameStart") != 1)
            throw new AssertionError("Missing frameStart in Minecraft.func_71411_J");
        if (countCall(runLoop, PROF, "beginPackets") != 1 || countCall(runLoop, PROF, "endPackets") != 2)
            throw new AssertionError("Unexpected packets hooks in Minecraft.func_71411_J: begin="
                    + countCall(runLoop, PROF, "beginPackets") + " end=" + countCall(runLoop, PROF, "endPackets"));
        if (countCall(runLoop, PROF, "runScheduledTask") != 1)
            throw new AssertionError("Missing runScheduledTask hook in Minecraft.func_71411_J");
        if (countCall(runLoop, "net/minecraft/util/Util", "func_181617_a") != 0)
            throw new AssertionError("Unrouted Util.func_181617_a remained in Minecraft.func_71411_J");
        if (countCall(runLoop, PROF, "beginTick") != 1 || countCall(runLoop, PROF, "endTick") != 1)
            throw new AssertionError("Missing tick hooks in Minecraft.func_71411_J");
        if (countCall(runLoop, PROF, "beginPresent") != 1 || countCall(runLoop, PROF, "endPresent") != 1)
            throw new AssertionError("Missing present hooks in Minecraft.func_71411_J");
        if (countCall(runLoop, PROF, "frameEnd") != 1)
            throw new AssertionError("Missing frameEnd in Minecraft.func_71411_J");

        // Verify frameEnd(J)J sits directly before FrameTimer.func_181747_a(J)V.
        boolean frameEndBeforeTimer = false;
        for (AbstractInsnNode n : runLoop.instructions.toArray()) {
            if (n instanceof MethodInsnNode) {
                MethodInsnNode c = (MethodInsnNode) n;
                if ("net/minecraft/util/FrameTimer".equals(c.owner) && "func_181747_a".equals(c.name)) {
                    AbstractInsnNode prev = c.getPrevious();
                    if (prev instanceof MethodInsnNode && PROF.equals(((MethodInsnNode) prev).owner)
                            && "frameEnd".equals(((MethodInsnNode) prev).name)
                            && "(J)J".equals(((MethodInsnNode) prev).desc)) {
                        frameEndBeforeTimer = true;
                    }
                }
            }
        }
        if (!frameEndBeforeTimer) throw new AssertionError("frameEnd not positioned directly before FrameTimer.addFrame");

        // 2. RenderGlobal (setupTerrain, updateChunks, renderBlockLayer, renderEntities)
        byte[] rgRaw = readClass("net/minecraft/client/renderer/RenderGlobal");
        byte[] rgPatched = transformAndCheckIdempotent("net/minecraft/client/renderer/RenderGlobal", rgRaw);
        ClassNode rgNode = verifyAndRead(rgPatched, false);
        MethodNode setup = findMethod(rgNode, "func_174970_a",
                "(Lnet/minecraft/entity/Entity;DLnet/minecraft/client/renderer/culling/ICamera;IZ)V");
        MethodNode upload = findMethod(rgNode, "func_174967_a", "(J)V");
        MethodNode terrain = findMethod(rgNode, "func_174977_a",
                "(Lnet/minecraft/util/EnumWorldBlockLayer;DILnet/minecraft/entity/Entity;)I");
        MethodNode entities = findMethod(rgNode, "func_180446_a",
                "(Lnet/minecraft/entity/Entity;Lnet/minecraft/client/renderer/culling/ICamera;F)V");
        verifyMethodTypes(rgNode, setup);
        verifyMethodTypes(rgNode, upload);
        verifyMethodTypes(rgNode, terrain);
        verifyMethodTypes(rgNode, entities);

        if (countCall(setup, PROF, "beginSetup") != 1 || countCall(setup, PROF, "endSetup") != 1)
            throw new AssertionError("Unexpected setupTerrain hooks");
        if (countCall(upload, PROF, "beginUpload") != 1 || countCall(upload, PROF, "endUpload") != 1)
            throw new AssertionError("Unexpected updateChunks hooks");
        if (countCall(terrain, PROF, "beginTerrain") != 1 || countCall(terrain, PROF, "endTerrain") != 1)
            throw new AssertionError("Unexpected renderBlockLayer hooks");
        if (countCall(entities, PROF, "beginEntities") != 1 || countCall(entities, PROF, "endEntities") != 3)
            throw new AssertionError("Unexpected renderEntities hooks: end=" + countCall(entities, PROF, "endEntities"));
        MethodNode sky = findMethod(rgNode, "func_174976_a", "(FI)V");
        MethodNode clouds = findMethod(rgNode, "func_180447_b", "(FI)V");
        verifyMethodTypes(rgNode, sky);
        verifyMethodTypes(rgNode, clouds);
        if (countCall(sky, PROF, "beginSky") != 1 || countCall(sky, PROF, "endSky") != 3)
            throw new AssertionError("Unexpected renderSky hooks: end=" + countCall(sky, PROF, "endSky"));
        if (countCall(clouds, PROF, "beginSky") != 1 || countCall(clouds, PROF, "endSky") != 3)
            throw new AssertionError("Unexpected renderClouds hooks: end=" + countCall(clouds, PROF, "endSky"));
        if (SpikeHooks.patch(rgNode)) throw new AssertionError("SpikeHooks.patch not idempotent on RenderGlobal");

        // 3. GuiIngameForge.func_175180_a (renderGameOverlay)
        byte[] hudRaw = readClass("net/minecraftforge/client/GuiIngameForge");
        byte[] hudPatched = transformAndCheckIdempotent("net/minecraftforge/client/GuiIngameForge", hudRaw);
        ClassNode hudNode = verifyAndRead(hudPatched, true);
        MethodNode hud = findMethod(hudNode, "func_175180_a", "(F)V");
        verifyMethodTypes(hudNode, hud);
        if (countCall(hud, PROF, "beginHud") != 1 || countCall(hud, PROF, "endHud") != 2)
            throw new AssertionError("Unexpected GuiIngameForge hooks: begin="
                    + countCall(hud, PROF, "beginHud") + " end=" + countCall(hud, PROF, "endHud"));

        // 4. RenderManager.func_147937_a (renderEntitySimple)
        byte[] rmRaw = readClass("net/minecraft/client/renderer/entity/RenderManager");
        byte[] rmPatched = transformAndCheckIdempotent("net/minecraft/client/renderer/entity/RenderManager", rmRaw);
        ClassNode rmNode = verifyAndRead(rmPatched, false);
        MethodNode renderSimple = findMethod(rmNode, "func_147937_a", "(Lnet/minecraft/entity/Entity;F)Z");
        verifyMethodTypes(rmNode, renderSimple);
        if (countCall(renderSimple, PROF, "beginEntity") != 1 || countCall(renderSimple, PROF, "endEntity") != 1)
            throw new AssertionError("Unexpected RenderManager hooks");

        // 5. TileEntityRendererDispatcher.func_180546_a (renderTileEntity)
        byte[] teRaw = readClass("net/minecraft/client/renderer/tileentity/TileEntityRendererDispatcher");
        byte[] tePatched = transformAndCheckIdempotent(
                "net/minecraft/client/renderer/tileentity/TileEntityRendererDispatcher", teRaw);
        ClassNode teNode = verifyAndRead(tePatched, false);
        MethodNode renderTe = findMethod(teNode, "func_180546_a", "(Lnet/minecraft/tileentity/TileEntity;FI)V");
        verifyMethodTypes(teNode, renderTe);
        if (countCall(renderTe, PROF, "beginTileEntity") != 1 || countCall(renderTe, PROF, "endTileEntity") != 1)
            throw new AssertionError("Unexpected TileEntityRendererDispatcher hooks");

        // 6. EffectRenderer.func_78874_a & func_78872_b (renderParticles / renderLitParticles)
        byte[] fxRaw = readClass("net/minecraft/client/particle/EffectRenderer");
        byte[] fxPatched = transformAndCheckIdempotent("net/minecraft/client/particle/EffectRenderer", fxRaw);
        ClassNode fxNode = verifyAndRead(fxPatched, false);
        MethodNode part = findMethod(fxNode, "func_78874_a", "(Lnet/minecraft/entity/Entity;F)V");
        MethodNode litPart = findMethod(fxNode, "func_78872_b", "(Lnet/minecraft/entity/Entity;F)V");
        verifyMethodTypes(fxNode, part);
        verifyMethodTypes(fxNode, litPart);
        if (countCall(part, PROF, "beginParticles") != 1 || countCall(part, PROF, "endParticles") != 2)
            throw new AssertionError("Unexpected EffectRenderer.renderParticles hooks");
        if (countCall(litPart, PROF, "beginParticles") != 1 || countCall(litPart, PROF, "endParticles") != 1)
            throw new AssertionError("Unexpected EffectRenderer.renderLitParticles hooks");

        // 7. EntityRenderer (renderHand, updateLightmap, updateCameraAndRender drawScreen)
        byte[] erRaw = readClass("net/minecraft/client/renderer/EntityRenderer");
        byte[] erPatched = transformAndCheckIdempotent("net/minecraft/client/renderer/EntityRenderer", erRaw);
        ClassNode erNode = verifyAndRead(erPatched, false);
        MethodNode hand = findMethod(erNode, "func_78476_b", "(FI)V");
        MethodNode lmap = findMethod(erNode, "func_78472_g", "(F)V");
        MethodNode cam = findMethod(erNode, "func_181560_a", "(FJ)V");
        verifyMethodTypes(erNode, hand);
        verifyMethodTypes(erNode, lmap);
        verifyMethodTypes(erNode, cam);
        if (countCall(hand, PROF, "beginHand") != 1 || countCall(hand, PROF, "endHand") != 2)
            throw new AssertionError("Unexpected EntityRenderer.renderHand hooks");
        if (countCall(lmap, PROF, "beginLightmap") != 1 || countCall(lmap, PROF, "endLightmap") != 3)
            throw new AssertionError("Unexpected EntityRenderer.updateLightmap hooks");
        if (countCall(cam, PROF, "beginGui") != 1 || countCall(cam, PROF, "endGui") != 1)
            throw new AssertionError("Unexpected EntityRenderer.updateCameraAndRender gui hooks");

        // 8. ForgeHooksClient.drawScreen
        byte[] fhcRaw = readClass("net/minecraftforge/client/ForgeHooksClient");
        byte[] fhcPatched = transformAndCheckIdempotent("net/minecraftforge/client/ForgeHooksClient", fhcRaw);
        ClassNode fhcNode = verifyAndRead(fhcPatched, false);
        MethodNode drawScreen = findMethod(fhcNode, "drawScreen", "(Lnet/minecraft/client/gui/GuiScreen;IIF)V");
        verifyMethodTypes(fhcNode, drawScreen);
        if (countCall(drawScreen, PROF, "beginGui") != 1 || countCall(drawScreen, PROF, "endGui") != 1)
            throw new AssertionError("Unexpected ForgeHooksClient.drawScreen hooks");

        // 9. Framebuffer.func_147615_c (framebufferRender)
        byte[] fbRaw = readClass("net/minecraft/client/shader/Framebuffer");
        byte[] fbPatched = transformAndCheckIdempotent("net/minecraft/client/shader/Framebuffer", fbRaw);
        ClassNode fbNode = verifyAndRead(fbPatched, true);
        MethodNode fbRender = findMethod(fbNode, "func_147615_c", "(II)V");
        verifyMethodTypes(fbNode, fbRender);
        if (countCall(fbRender, PROF, "beginFb") != 1 || countCall(fbRender, PROF, "endFb") != 1)
            throw new AssertionError("Unexpected Framebuffer.framebufferRender hooks");
    }

    @SuppressWarnings("unchecked")
    private static void testMultiExitSyntheticOptiFineShape() throws Exception {
        ClassNode type = new ClassNode(ASM5);
        type.version = V1_7;
        type.access = ACC_PUBLIC;
        type.name = "net/minecraft/client/renderer/RenderGlobal";
        type.superName = "java/lang/Object";

        MethodNode terrain = new MethodNode(ACC_PUBLIC, "func_174977_a",
                "(Lnet/minecraft/util/EnumWorldBlockLayer;DILnet/minecraft/entity/Entity;)I", null, null);
        LabelNode normal = new LabelNode();
        InsnList c = terrain.instructions;
        c.add(new VarInsnNode(ILOAD, 4));
        c.add(new JumpInsnNode(IFNE, normal));
        c.add(new InsnNode(ICONST_0));
        c.add(new InsnNode(IRETURN));
        c.add(normal);
        c.add(new FrameNode(F_SAME, 0, null, 0, null));
        c.add(new VarInsnNode(ILOAD, 4));
        c.add(new InsnNode(IRETURN));
        type.methods.add(terrain);

        if (!SpikeHooks.patch(type)) throw new AssertionError("Synthetic multi-exit RenderGlobal not patched");
        if (SpikeHooks.patch(type)) throw new AssertionError("Synthetic RenderGlobal not idempotent");
        if (countCall(terrain, PROF, "beginTerrain") != 1 || countCall(terrain, PROF, "endTerrain") != 2)
            throw new AssertionError("Multi-exit IRETURN wrapping mismatch");

        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(cw);
        verifyAndRead(cw.toByteArray(), true);

        // OptiFine M5 EntityRenderer shape: func_78476_b delegates to renderHand(FIZZZ)V.
        ClassNode ofEr = new ClassNode(ASM5);
        ofEr.version = V1_7;
        ofEr.access = ACC_PUBLIC;
        ofEr.name = "net/minecraft/client/renderer/EntityRenderer";
        ofEr.superName = "java/lang/Object";
        MethodNode ofHandWrap = new MethodNode(ACC_PRIVATE, "func_78476_b", "(FI)V", null, null);
        ofHandWrap.instructions.add(new VarInsnNode(ALOAD, 0));
        ofHandWrap.instructions.add(new VarInsnNode(FLOAD, 1));
        ofHandWrap.instructions.add(new VarInsnNode(ILOAD, 2));
        ofHandWrap.instructions.add(new InsnNode(ICONST_1));
        ofHandWrap.instructions.add(new InsnNode(ICONST_1));
        ofHandWrap.instructions.add(new InsnNode(ICONST_0));
        ofHandWrap.instructions.add(new MethodInsnNode(INVOKEVIRTUAL, ofEr.name, "renderHand", "(FIZZZ)V", false));
        ofHandWrap.instructions.add(new InsnNode(RETURN));
        ofEr.methods.add(ofHandWrap);
        MethodNode ofHandFull = new MethodNode(ACC_PUBLIC, "renderHand", "(FIZZZ)V", null, null);
        LabelNode ofHandDone = new LabelNode();
        ofHandFull.instructions.add(new VarInsnNode(ILOAD, 3));
        ofHandFull.instructions.add(new JumpInsnNode(IFNE, ofHandDone));
        ofHandFull.instructions.add(new InsnNode(RETURN));
        ofHandFull.instructions.add(ofHandDone);
        ofHandFull.instructions.add(new FrameNode(F_SAME, 0, null, 0, null));
        ofHandFull.instructions.add(new InsnNode(RETURN));
        ofEr.methods.add(ofHandFull);
        if (!SpikeHooks.patch(ofEr)) throw new AssertionError("Synthetic OptiFine EntityRenderer not patched");
        if (SpikeHooks.patch(ofEr)) throw new AssertionError("Synthetic OptiFine EntityRenderer not idempotent");
        if (countCall(ofHandWrap, PROF, "beginHand") != 1 || countCall(ofHandWrap, PROF, "endHand") != 1
                || countCall(ofHandFull, PROF, "beginHand") != 1 || countCall(ofHandFull, PROF, "endHand") != 2) {
            throw new AssertionError("Synthetic OptiFine renderHand hook counts wrong");
        }
        ClassWriter cwEr = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        ofEr.accept(cwEr);
        verifyAndRead(cwEr.toByteArray(), true);

        // OptiFine M5 TileEntityRendererDispatcher shape: 2 returns in func_180546_a.
        ClassNode ofTe = new ClassNode(ASM5);
        ofTe.version = V1_7;
        ofTe.access = ACC_PUBLIC;
        ofTe.name = "net/minecraft/client/renderer/tileentity/TileEntityRendererDispatcher";
        ofTe.superName = "java/lang/Object";
        MethodNode teMethod = new MethodNode(ACC_PUBLIC, "func_180546_a",
                "(Lnet/minecraft/tileentity/TileEntity;FI)V", null, null);
        LabelNode teCont = new LabelNode();
        teMethod.instructions.add(new VarInsnNode(ILOAD, 3));
        teMethod.instructions.add(new JumpInsnNode(IFGE, teCont));
        teMethod.instructions.add(new InsnNode(RETURN));
        teMethod.instructions.add(teCont);
        teMethod.instructions.add(new FrameNode(F_SAME, 0, null, 0, null));
        teMethod.instructions.add(new InsnNode(RETURN));
        ofTe.methods.add(teMethod);
        if (!SpikeHooks.patch(ofTe)) throw new AssertionError("Synthetic OptiFine TE dispatcher not patched");
        if (SpikeHooks.patch(ofTe)) throw new AssertionError("Synthetic OptiFine TE dispatcher not idempotent");
        if (countCall(teMethod, PROF, "beginTileEntity") != 1 || countCall(teMethod, PROF, "endTileEntity") != 2) {
            throw new AssertionError("Synthetic OptiFine TE dispatcher hook counts wrong");
        }
        ClassWriter cwTe = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        ofTe.accept(cwTe);
        verifyAndRead(cwTe.toByteArray(), true);
    }

    private static void testKillSwitch() throws Exception {
        System.setProperty("nativeterrain.noSpikeHooks", "true");
        try {
            String[] internals = {
                    "net/minecraft/client/Minecraft",
                    "net/minecraft/client/renderer/RenderGlobal",
                    "net/minecraftforge/client/GuiIngameForge",
                    "net/minecraft/client/renderer/entity/RenderManager",
                    "net/minecraft/client/renderer/tileentity/TileEntityRendererDispatcher",
                    "net/minecraft/client/particle/EffectRenderer",
                    "net/minecraft/client/renderer/EntityRenderer",
                    "net/minecraftforge/client/ForgeHooksClient",
                    "net/minecraft/client/shader/Framebuffer"
            };
            for (String internal : internals) {
                String mapped = internal.replace('/', '.');
                if (SpikeHooks.targets(mapped)) {
                    throw new AssertionError("noSpikeHooks failed to disable target: " + mapped);
                }
                byte[] raw = readClass(internal);
                ClassNode direct = new ClassNode(ASM5);
                new ClassReader(raw).accept(direct, 0);
                if (SpikeHooks.patch(direct)) throw new AssertionError("Patched despite noSpikeHooks: " + internal);

                byte[] out = TRANSFORMER.transform(mapped, mapped, raw);
                ClassNode transformed = new ClassNode(ASM5);
                new ClassReader(out).accept(transformed, 0);
                if (countAllSpikeCalls(transformed) != 0)
                    throw new AssertionError("TerrainTransformer emitted SpikeProf calls despite noSpikeHooks: " + mapped);
            }
        } finally {
            System.clearProperty("nativeterrain.noSpikeHooks");
        }
    }

    public static void run() {
        try {
            testRealForgeClasses();
            testMultiExitSyntheticOptiFineShape();
            testKillSwitch();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        System.out.println("PASS Wave 7C SpikeHooks (Minecraft, RenderGlobal, GuiIngameForge, kill-switch)");
    }
}
