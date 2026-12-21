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
    }

    private static void testKillSwitch() throws Exception {
        System.setProperty("nativeterrain.noSpikeHooks", "true");
        try {
            if (SpikeHooks.targets("net.minecraft.client.Minecraft")
                    || SpikeHooks.targets("net.minecraft.client.renderer.RenderGlobal")
                    || SpikeHooks.targets("net.minecraftforge.client.GuiIngameForge")) {
                throw new AssertionError("noSpikeHooks failed to disable targets");
            }
            for (String internal : new String[] {
                    "net/minecraft/client/Minecraft",
                    "net/minecraft/client/renderer/RenderGlobal",
                    "net/minecraftforge/client/GuiIngameForge"
            }) {
                byte[] raw = readClass(internal);
                ClassNode direct = new ClassNode(ASM5);
                new ClassReader(raw).accept(direct, 0);
                if (SpikeHooks.patch(direct)) throw new AssertionError("Patched despite noSpikeHooks: " + internal);

                String mapped = internal.replace('/', '.');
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
