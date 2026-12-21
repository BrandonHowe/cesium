package terrain.launch;

import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;
import org.objectweb.asm.util.CheckClassAdapter;

/**
 * Bytecode verification tests for Wave 6A TickHooks:
 * - Real 1.8.9 Forge classes (World, WorldClient, FontRenderer, WorldRenderer, EntityArmorStand)
 * - Idempotency, BasicVerifier, CheckClassAdapter frame verification
 * - OptiFine M5 quadSprites shape for WorldRenderer.func_181674_a
 * - All four kill-switches
 */
public final class TickHooksTest implements Opcodes {
    private static final String OPT = "terrain/client/TickOpt";
    private static final String SPRITES = "[Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;";
    private static final TerrainTransformer TRANSFORMER = new TerrainTransformer();

    private TickHooksTest() {}

    private static byte[] readClass(String internalName) throws Exception {
        try (InputStream in = TickHooksTest.class.getResourceAsStream("/" + internalName + ".class")) {
            if (in == null) throw new AssertionError("Missing class resource " + internalName);
            ClassReader r = new ClassReader(in);
            ClassWriter w = new ClassWriter(0);
            r.accept(w, 0);
            return w.toByteArray();
        }
    }

    private static ClassNode verifyAndRead(byte[] bytes) throws Exception {
        ClassNode node = new ClassNode(ASM5);
        new ClassReader(bytes).accept(node, 0);
        for (Object raw : node.methods) {
            MethodNode m = (MethodNode) raw;
            if (m.instructions.size() != 0) new Analyzer(new BasicVerifier()).analyze(node.name, m);
        }
        StringWriter sw = new StringWriter();
        CheckClassAdapter.verify(new ClassReader(bytes), TickHooksTest.class.getClassLoader(), false,
                new PrintWriter(sw));
        String report = sw.toString();
        if (!report.isEmpty()) {
            throw new AssertionError("CheckClassAdapter verification failed for " + node.name + ":\n" + report);
        }
        return node;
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

    private static byte[] transformAndCheckIdempotent(String internalName, byte[] raw) {
        String mapped = internalName.replace('/', '.');
        byte[] patched = TRANSFORMER.transform(mapped, mapped, raw);
        if (patched == raw) throw new AssertionError("Class not patched: " + mapped);
        if (TRANSFORMER.transform(mapped, mapped, patched) != patched)
            throw new AssertionError("Class not idempotent: " + mapped);
        return patched;
    }

    private static void testRealForgeClasses() throws Exception {
        // 1. World.func_72903_x: keeps VisibilityHooks.centers AND adds TickOpt reuseActiveChunks + recordActiveChunks
        byte[] worldRaw = readClass("net/minecraft/world/World");
        byte[] worldPatched = transformAndCheckIdempotent("net/minecraft/world/World", worldRaw);
        ClassNode worldNode = verifyAndRead(worldPatched);
        MethodNode activeChunks = findMethod(worldNode, "func_72903_x", "()V");
        if (countCall(activeChunks, OPT, "reuseActiveChunks") != 1
                || countCall(activeChunks, OPT, "recordActiveChunks") != 1)
            throw new AssertionError("Missing TickOpt active-chunk hooks in World.func_72903_x");
        if (Boolean.getBoolean("nativeterrain.vulkan")
                && countCall(activeChunks, "terrain/vulkan/Vulkan", "clientRadius") != 1)
            throw new AssertionError("VisibilityHooks.centers broken in World.func_72903_x");

        // 2. WorldClient.func_147456_g: retainAll routed to TickOpt.retainActiveChunks
        byte[] worldClientRaw = readClass("net/minecraft/client/multiplayer/WorldClient");
        byte[] worldClientPatched = transformAndCheckIdempotent("net/minecraft/client/multiplayer/WorldClient",
                worldClientRaw);
        ClassNode worldClientNode = verifyAndRead(worldClientPatched);
        MethodNode updateBlocks = findMethod(worldClientNode, "func_147456_g", "()V");
        if (countCall(updateBlocks, OPT, "retainActiveChunks") != 1)
            throw new AssertionError("Missing TickOpt.retainActiveChunks in WorldClient.func_147456_g");
        if (countCall(updateBlocks, "java/util/Set", "retainAll") != 0)
            throw new AssertionError("Unrouted Set.retainAll remained in WorldClient.func_147456_g");

        // 3. FontRenderer.func_78255_a: zero-alloc § format lookup
        byte[] fontRaw = readClass("net/minecraft/client/gui/FontRenderer");
        byte[] fontPatched = transformAndCheckIdempotent("net/minecraft/client/gui/FontRenderer", fontRaw);
        ClassNode fontNode = verifyAndRead(fontPatched);
        MethodNode renderStr = findMethod(fontNode, "func_78255_a", "(Ljava/lang/String;Z)V");
        if (countCall(renderStr, OPT, "formatCodeIndex") != 1)
            throw new AssertionError("Missing TickOpt.formatCodeIndex in FontRenderer.func_78255_a");
        if (countCall(renderStr, "java/lang/String", "toLowerCase") != 0)
            throw new AssertionError("String.toLowerCase remained in FontRenderer.func_78255_a");

        // 4. WorldRenderer.func_181674_a: zero-box stable primitive sort (vanilla: quadSprites=null)
        byte[] wrRaw = readClass("net/minecraft/client/renderer/WorldRenderer");
        byte[] wrPatched = transformAndCheckIdempotent("net/minecraft/client/renderer/WorldRenderer", wrRaw);
        ClassNode wrNode = verifyAndRead(wrPatched);
        MethodNode sortMethod = findMethod(wrNode, "func_181674_a", "(FFF)V");
        if (countCall(sortMethod, OPT, "sortVertexData") != 1)
            throw new AssertionError("Missing TickOpt.sortVertexData in WorldRenderer.func_181674_a");
        for (AbstractInsnNode n : sortMethod.instructions.toArray()) {
            if (n.getOpcode() == ANEWARRAY && "java/lang/Integer".equals(((TypeInsnNode) n).desc))
                throw new AssertionError("Integer[] allocation remained in WorldRenderer.func_181674_a");
            if (n instanceof MethodInsnNode && "java/util/Arrays".equals(((MethodInsnNode) n).owner))
                throw new AssertionError("Arrays.sort remained in WorldRenderer.func_181674_a");
        }

        // 5. EntityArmorStand.func_70071_h_: stationary hologram fast-path
        byte[] standRaw = readClass("net/minecraft/entity/item/EntityArmorStand");
        byte[] standPatched = transformAndCheckIdempotent("net/minecraft/entity/item/EntityArmorStand", standRaw);
        ClassNode standNode = verifyAndRead(standPatched);
        MethodNode standTick = findMethod(standNode, "func_70071_h_", "()V");
        if (countCall(standTick, OPT, "fastArmorStandBaseTick") != 1)
            throw new AssertionError("Missing TickOpt.fastArmorStandBaseTick in EntityArmorStand.func_70071_h_");
        if (countCall(standTick, "net/minecraft/entity/EntityLivingBase", "func_70071_h_") != 1)
            throw new AssertionError("Fallback super.onUpdate missing in EntityArmorStand.func_70071_h_");
    }

    @SuppressWarnings("unchecked")
    private static void testOptiFineWorldRendererQuadSprites() throws Exception {
        byte[] wrRaw = readClass("net/minecraft/client/renderer/WorldRenderer");
        ClassNode node = new ClassNode(ASM5);
        new ClassReader(wrRaw).accept(node, 0);
        // Simulate OptiFine M5's quadSprites field on WorldRenderer
        node.fields.add(new FieldNode(ACC_PRIVATE, "quadSprites", SPRITES, null, null));
        if (!TickHooks.patchWorldRendererSort(node))
            throw new AssertionError("OptiFine WorldRenderer not patched");
        if (TickHooks.patchWorldRendererSort(node))
            throw new AssertionError("OptiFine WorldRenderer not idempotent");
        MethodNode sortMethod = findMethod(node, "func_181674_a", "(FFF)V");
        boolean readsQuadSprites = false;
        for (AbstractInsnNode n : sortMethod.instructions.toArray()) {
            if (n instanceof FieldInsnNode && n.getOpcode() == GETFIELD
                    && "quadSprites".equals(((FieldInsnNode) n).name)
                    && SPRITES.equals(((FieldInsnNode) n).desc)) {
                readsQuadSprites = true;
            }
            if (n instanceof InsnNode && n.getOpcode() == ACONST_NULL) {
                throw new AssertionError("OptiFine WorldRenderer passed null instead of quadSprites");
            }
        }
        if (!readsQuadSprites) throw new AssertionError("OptiFine WorldRenderer missing quadSprites GETFIELD");
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(cw);
        verifyAndRead(cw.toByteArray());
    }

    private static void testKillSwitches() throws Exception {
        // 1. noActiveChunkCache
        System.setProperty("nativeterrain.noActiveChunkCache", "true");
        try {
            if (TickHooks.targets("net.minecraft.world.World")
                    || TickHooks.targets("net.minecraft.client.multiplayer.WorldClient"))
                throw new AssertionError("noActiveChunkCache failed to disable targets");
            ClassNode world = new ClassNode(ASM5);
            new ClassReader(readClass("net/minecraft/world/World")).accept(world, 0);
            if (TickHooks.patch(world)) throw new AssertionError("World patched despite noActiveChunkCache");
            ClassNode wc = new ClassNode(ASM5);
            new ClassReader(readClass("net/minecraft/client/multiplayer/WorldClient")).accept(wc, 0);
            if (TickHooks.patch(wc)) throw new AssertionError("WorldClient patched despite noActiveChunkCache");
        } finally {
            System.clearProperty("nativeterrain.noActiveChunkCache");
        }

        // 2. noFontAllocFix
        System.setProperty("nativeterrain.noFontAllocFix", "true");
        try {
            if (TickHooks.targets("net.minecraft.client.gui.FontRenderer"))
                throw new AssertionError("noFontAllocFix failed to disable target");
            ClassNode font = new ClassNode(ASM5);
            new ClassReader(readClass("net/minecraft/client/gui/FontRenderer")).accept(font, 0);
            if (TickHooks.patch(font)) throw new AssertionError("FontRenderer patched despite noFontAllocFix");
        } finally {
            System.clearProperty("nativeterrain.noFontAllocFix");
        }

        // 3. noFastQuadSort
        System.setProperty("nativeterrain.noFastQuadSort", "true");
        try {
            if (TickHooks.targets("net.minecraft.client.renderer.WorldRenderer"))
                throw new AssertionError("noFastQuadSort failed to disable target");
            ClassNode wr = new ClassNode(ASM5);
            new ClassReader(readClass("net/minecraft/client/renderer/WorldRenderer")).accept(wr, 0);
            if (TickHooks.patch(wr)) throw new AssertionError("WorldRenderer patched despite noFastQuadSort");
        } finally {
            System.clearProperty("nativeterrain.noFastQuadSort");
        }

        // 4. noStandTickFast
        System.setProperty("nativeterrain.noStandTickFast", "true");
        try {
            if (TickHooks.targets("net.minecraft.entity.item.EntityArmorStand"))
                throw new AssertionError("noStandTickFast failed to disable target");
            ClassNode stand = new ClassNode(ASM5);
            new ClassReader(readClass("net/minecraft/entity/item/EntityArmorStand")).accept(stand, 0);
            if (TickHooks.patch(stand)) throw new AssertionError("EntityArmorStand patched despite noStandTickFast");
        } finally {
            System.clearProperty("nativeterrain.noStandTickFast");
        }
    }

    public static void run() {
        try {
            testRealForgeClasses();
            testOptiFineWorldRendererQuadSprites();
            testKillSwitches();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        System.out.println("PASS Wave 6A TickHooks (World, WorldClient, FontRenderer, WorldRenderer, EntityArmorStand)");
    }
}
