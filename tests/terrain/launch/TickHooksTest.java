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
        // 1. World.func_72903_x + func_72945_a: keeps VisibilityHooks.centers AND adds TickOpt active-chunk + collision hooks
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
        MethodNode collisions = findMethod(worldNode, "func_72945_a",
                "(Lnet/minecraft/entity/Entity;Lnet/minecraft/util/AxisAlignedBB;)Ljava/util/List;");
        if (countCall(collisions, OPT, "appendEntityCollisionBoxes") != 1)
            throw new AssertionError("Missing TickOpt.appendEntityCollisionBoxes in World.func_72945_a");
        if (countCall(collisions, "net/minecraft/world/World", "func_72839_b") != 0)
            throw new AssertionError("Unrouted World.func_72839_b remained in World.func_72945_a");

        // 2. WorldClient.func_147456_g: retainAll + activeChunkSet.iterator routed to TickOpt
        byte[] worldClientRaw = readClass("net/minecraft/client/multiplayer/WorldClient");
        byte[] worldClientPatched = transformAndCheckIdempotent("net/minecraft/client/multiplayer/WorldClient",
                worldClientRaw);
        ClassNode worldClientNode = verifyAndRead(worldClientPatched);
        MethodNode updateBlocks = findMethod(worldClientNode, "func_147456_g", "()V");
        if (countCall(updateBlocks, OPT, "retainActiveChunks") != 1)
            throw new AssertionError("Missing TickOpt.retainActiveChunks in WorldClient.func_147456_g");
        if (countCall(updateBlocks, OPT, "activeChunkIterator") != 1)
            throw new AssertionError("Missing TickOpt.activeChunkIterator in WorldClient.func_147456_g");
        if (countCall(updateBlocks, "java/util/Set", "retainAll") != 0)
            throw new AssertionError("Unrouted Set.retainAll remained in WorldClient.func_147456_g");
        if (countCall(updateBlocks, "java/util/Set", "iterator") != 0)
            throw new AssertionError("Unrouted Set.iterator remained in WorldClient.func_147456_g");

        // 2b. EffectRenderer.func_178925_a: O(N) in-place particle compaction
        byte[] fxRaw = readClass("net/minecraft/client/particle/EffectRenderer");
        byte[] fxPatched = transformAndCheckIdempotent("net/minecraft/client/particle/EffectRenderer", fxRaw);
        ClassNode fxNode = verifyAndRead(fxPatched);
        MethodNode fxLayer = findMethod(fxNode, "func_178925_a", "(Ljava/util/List;)V");
        if (countCall(fxLayer, OPT, "compactDeadParticles") != 1)
            throw new AssertionError("Missing TickOpt.compactDeadParticles in EffectRenderer.func_178925_a");
        if (countCall(fxLayer, "java/util/List", "removeAll") != 0)
            throw new AssertionError("O(N*M) List.removeAll remained in EffectRenderer.func_178925_a");
        if (countCall(fxLayer, "net/minecraft/client/particle/EffectRenderer", "func_178923_d") != 1)
            throw new AssertionError("Missing tickParticle call in EffectRenderer.func_178925_a");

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

        // 6. EntityFX.func_180434_a: zero-alloc particle brightness
        byte[] efxRaw = readClass("net/minecraft/client/particle/EntityFX");
        byte[] efxPatched = transformAndCheckIdempotent("net/minecraft/client/particle/EntityFX", efxRaw);
        ClassNode efxNode = verifyAndRead(efxPatched);
        MethodNode efxRender = findMethod(efxNode, "func_180434_a",
                "(Lnet/minecraft/client/renderer/WorldRenderer;Lnet/minecraft/entity/Entity;FFFFFF)V");
        if (countCall(efxRender, OPT, "particleBrightness") != 1)
            throw new AssertionError("Missing TickOpt.particleBrightness in EntityFX.func_180434_a");
        if (countCall(efxRender, "net/minecraft/client/particle/EntityFX", "func_70070_b") != 0
                || countCall(efxRender, "net/minecraft/entity/Entity", "func_70070_b") != 0)
            throw new AssertionError("Unrouted func_70070_b remained in EntityFX.func_180434_a");

        // 7. GuiNewChat.func_146230_a: cached formatted chat text
        byte[] chatRaw = readClass("net/minecraft/client/gui/GuiNewChat");
        byte[] chatPatched = transformAndCheckIdempotent("net/minecraft/client/gui/GuiNewChat", chatRaw);
        ClassNode chatNode = verifyAndRead(chatPatched);
        MethodNode drawChat = findMethod(chatNode, "func_146230_a", "(I)V");
        if (countCall(drawChat, OPT, "cachedChatText") != 1)
            throw new AssertionError("Missing TickOpt.cachedChatText in GuiNewChat.func_146230_a");

        // 8. BossStatus.func_82824_a: cached boss display name
        byte[] bossRaw = readClass("net/minecraft/entity/boss/BossStatus");
        byte[] bossPatched = transformAndCheckIdempotent("net/minecraft/entity/boss/BossStatus", bossRaw);
        ClassNode bossNode = verifyAndRead(bossPatched);
        MethodNode setBoss = findMethod(bossNode, "func_82824_a",
                "(Lnet/minecraft/entity/boss/IBossDisplayData;Z)V");
        if (countCall(setBoss, OPT, "bossDisplayName") != 1)
            throw new AssertionError("Missing TickOpt.bossDisplayName in BossStatus.func_82824_a");

        // 9. GuiIngame.func_180475_a: zero-alloc scoreboard rendering
        byte[] ingameRaw = readClass("net/minecraft/client/gui/GuiIngame");
        byte[] ingamePatched = transformAndCheckIdempotent("net/minecraft/client/gui/GuiIngame", ingameRaw);
        ClassNode ingameNode = verifyAndRead(ingamePatched);
        MethodNode scoreboard = findMethod(ingameNode, "func_180475_a",
                "(Lnet/minecraft/scoreboard/ScoreObjective;Lnet/minecraft/client/gui/ScaledResolution;)V");
        if (countCall(scoreboard, OPT, "renderScoreboard") != 1)
            throw new AssertionError("Missing TickOpt.renderScoreboard in GuiIngame.func_180475_a");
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

    private static void testOptiFineEffectRendererTimeoutShape() throws Exception {
        byte[] fxRaw = readClass("net/minecraft/client/particle/EffectRenderer");
        ClassNode node = new ClassNode(ASM5);
        new ClassReader(fxRaw).accept(node, 0);
        MethodNode layer = findMethod(node, "func_178925_a", "(Ljava/util/List;)V");
        // Inject a synthetic System.currentTimeMillis() call so TickHooks detects OptiFine M5's 20ms timeout shape.
        layer.instructions.insert(new InsnNode(POP2));
        layer.instructions.insert(new MethodInsnNode(INVOKESTATIC, "java/lang/System", "currentTimeMillis", "()J", false));

        if (!TickHooks.patchEffectRendererLayer(node))
            throw new AssertionError("OptiFine EffectRenderer not patched");
        if (TickHooks.patchEffectRendererLayer(node))
            throw new AssertionError("OptiFine EffectRenderer not idempotent");
        if (countCall(layer, OPT, "compactDeadParticles") != 1
                || countCall(layer, OPT, "expireOldestParticles") != 1
                || countCall(layer, "java/lang/System", "currentTimeMillis") != 2) {
            throw new AssertionError("OptiFine EffectRenderer timeout shape missing expected calls");
        }
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(cw);
        verifyAndRead(cw.toByteArray());
    }

    private static void testKillSwitches() throws Exception {
        // 1. noActiveChunkCache (still allows World collision patch unless noFastCollision is also set)
        System.setProperty("nativeterrain.noActiveChunkCache", "true");
        System.setProperty("nativeterrain.noFastCollision", "true");
        try {
            if (TickHooks.targets("net.minecraft.world.World")
                    || TickHooks.targets("net.minecraft.client.multiplayer.WorldClient"))
                throw new AssertionError("noActiveChunkCache+noFastCollision failed to disable targets");
            ClassNode world = new ClassNode(ASM5);
            new ClassReader(readClass("net/minecraft/world/World")).accept(world, 0);
            if (TickHooks.patch(world)) throw new AssertionError("World patched despite noActiveChunkCache+noFastCollision");
            ClassNode wc = new ClassNode(ASM5);
            new ClassReader(readClass("net/minecraft/client/multiplayer/WorldClient")).accept(wc, 0);
            if (TickHooks.patch(wc)) throw new AssertionError("WorldClient patched despite noActiveChunkCache");
        } finally {
            System.clearProperty("nativeterrain.noActiveChunkCache");
            System.clearProperty("nativeterrain.noFastCollision");
        }

        // 1b. noFastParticleTick
        System.setProperty("nativeterrain.noFastParticleTick", "true");
        try {
            if (TickHooks.targets("net.minecraft.client.particle.EffectRenderer"))
                throw new AssertionError("noFastParticleTick failed to disable target");
            ClassNode fx = new ClassNode(ASM5);
            new ClassReader(readClass("net/minecraft/client/particle/EffectRenderer")).accept(fx, 0);
            if (TickHooks.patch(fx)) throw new AssertionError("EffectRenderer patched despite noFastParticleTick");
        } finally {
            System.clearProperty("nativeterrain.noFastParticleTick");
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

        // 5. noFastParticleLight
        System.setProperty("nativeterrain.noFastParticleLight", "true");
        try {
            if (TickHooks.targets("net.minecraft.client.particle.EntityFX"))
                throw new AssertionError("noFastParticleLight failed to disable target");
            ClassNode efx = new ClassNode(ASM5);
            new ClassReader(readClass("net/minecraft/client/particle/EntityFX")).accept(efx, 0);
            if (TickHooks.patch(efx)) throw new AssertionError("EntityFX patched despite noFastParticleLight");
        } finally {
            System.clearProperty("nativeterrain.noFastParticleLight");
        }

        // 6. noChatTextCache
        System.setProperty("nativeterrain.noChatTextCache", "true");
        try {
            if (TickHooks.targets("net.minecraft.client.gui.GuiNewChat"))
                throw new AssertionError("noChatTextCache failed to disable target");
            ClassNode chat = new ClassNode(ASM5);
            new ClassReader(readClass("net/minecraft/client/gui/GuiNewChat")).accept(chat, 0);
            if (TickHooks.patch(chat)) throw new AssertionError("GuiNewChat patched despite noChatTextCache");
        } finally {
            System.clearProperty("nativeterrain.noChatTextCache");
        }

        // 7. noBossNameCache
        System.setProperty("nativeterrain.noBossNameCache", "true");
        try {
            if (TickHooks.targets("net.minecraft.entity.boss.BossStatus"))
                throw new AssertionError("noBossNameCache failed to disable target");
            ClassNode boss = new ClassNode(ASM5);
            new ClassReader(readClass("net/minecraft/entity/boss/BossStatus")).accept(boss, 0);
            if (TickHooks.patch(boss)) throw new AssertionError("BossStatus patched despite noBossNameCache");
        } finally {
            System.clearProperty("nativeterrain.noBossNameCache");
        }

        // 8. noFastScoreboard
        System.setProperty("nativeterrain.noFastScoreboard", "true");
        try {
            if (TickHooks.targets("net.minecraft.client.gui.GuiIngame"))
                throw new AssertionError("noFastScoreboard failed to disable target");
            ClassNode ingame = new ClassNode(ASM5);
            new ClassReader(readClass("net/minecraft/client/gui/GuiIngame")).accept(ingame, 0);
            if (TickHooks.patch(ingame)) throw new AssertionError("GuiIngame patched despite noFastScoreboard");
        } finally {
            System.clearProperty("nativeterrain.noFastScoreboard");
        }
    }

    public static void run() {
        try {
            testRealForgeClasses();
            testOptiFineWorldRendererQuadSprites();
            testOptiFineEffectRendererTimeoutShape();
            testKillSwitches();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        System.out.println("PASS Wave 6A/8B/9B-2 TickHooks (World, WorldClient, EffectRenderer, EntityFX, GuiNewChat, BossStatus, GuiIngame, FontRenderer, WorldRenderer, EntityArmorStand)");
    }
}
