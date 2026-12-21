package terrain.launch;

import java.io.InputStream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;

/**
 * Bytecode tests for entity layer hooks:
 * - LayerArmorBase -> Armor.renderLayer (placed before Vulkan.beginArmorLayer)
 * - LayerHeldItem -> ItemMeshes.renderHeldItem
 * - RendererLivingEntity -> Players$Brightness + Players.renderLayers
 * - RenderPlayer -> Players.belowNameLabel
 * - RenderGlobal -> EntityLight.entityBlockLoaded
 * - DirectCalls -> OptiFine M5 RenderItem ForgeItem_getModel (with getter unboxing)
 *   and ForgeHooksClient_handleCameraTransforms (local + TransformType enum constant)
 */
public final class EntityLayerHookTest implements Opcodes {
    private static final TerrainTransformer TRANSFORMER = new TerrainTransformer();

    private static byte[] readClass(String internalName) throws Exception {
        try (InputStream in = EntityLayerHookTest.class.getResourceAsStream("/" + internalName + ".class")) {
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
        return node;
    }

    private static MethodNode findMethod(ClassNode node, String name, String desc) {
        for (Object raw : node.methods) {
            MethodNode m = (MethodNode) raw;
            if (name.equals(m.name) && (desc == null || desc.equals(m.desc))) return m;
        }
        throw new AssertionError("Missing method " + node.name + "." + name);
    }

    private static int countCall(MethodNode method, String owner, String name) {
        int n = 0;
        for (AbstractInsnNode insn : method.instructions.toArray()) {
            if (insn instanceof MethodInsnNode) {
                MethodInsnNode call = (MethodInsnNode) insn;
                if (owner.equals(call.owner) && name.equals(call.name)) ++n;
            }
        }
        return n;
    }

    private static void testRealGameClasses() throws Exception {
        // 1. LayerArmorBase: Armor.renderLayer must precede Vulkan.beginArmorLayer
        String armorName = "net/minecraft/client/renderer/entity/layers/LayerArmorBase";
        byte[] armorRaw = readClass(armorName);
        byte[] armorPatched = TRANSFORMER.transform(armorName.replace('/', '.'), armorName.replace('/', '.'), armorRaw);
        if (armorPatched == armorRaw) throw new AssertionError("LayerArmorBase not patched");
        if (TRANSFORMER.transform(armorName.replace('/', '.'), armorName.replace('/', '.'), armorPatched) != armorPatched)
            throw new AssertionError("LayerArmorBase double transform");
        ClassNode armorNode = verifyAndRead(armorPatched);
        MethodNode doRenderArmor = findMethod(armorNode, "func_177141_a",
                "(Lnet/minecraft/entity/EntityLivingBase;FFFFFFF)V");
        if (countCall(doRenderArmor, "terrain/vulkan/Armor", "renderLayer") != 1)
            throw new AssertionError("Missing Armor.renderLayer in LayerArmorBase");
        int fastIdx = -1, beginIdx = -1, idx = 0;
        for (AbstractInsnNode n : doRenderArmor.instructions.toArray()) {
            if (n instanceof MethodInsnNode) {
                MethodInsnNode c = (MethodInsnNode) n;
                if ("terrain/vulkan/Armor".equals(c.owner) && "renderLayer".equals(c.name)) fastIdx = idx;
                if ("terrain/vulkan/Vulkan".equals(c.owner) && "beginArmorLayer".equals(c.name)) beginIdx = idx;
            }
            ++idx;
        }
        if (fastIdx < 0 || beginIdx < 0 || fastIdx >= beginIdx)
            throw new AssertionError("Armor.renderLayer must come before Vulkan.beginArmorLayer");

        // 2. LayerHeldItem: ItemMeshes.renderHeldItem
        String heldName = "net/minecraft/client/renderer/entity/layers/LayerHeldItem";
        byte[] heldRaw = readClass(heldName);
        byte[] heldPatched = TRANSFORMER.transform(heldName.replace('/', '.'), heldName.replace('/', '.'), heldRaw);
        if (heldPatched == heldRaw) throw new AssertionError("LayerHeldItem not patched");
        if (TRANSFORMER.transform(heldName.replace('/', '.'), heldName.replace('/', '.'), heldPatched) != heldPatched)
            throw new AssertionError("LayerHeldItem double transform");
        ClassNode heldNode = verifyAndRead(heldPatched);
        MethodNode doRenderHeld = findMethod(heldNode, "func_177141_a",
                "(Lnet/minecraft/entity/EntityLivingBase;FFFFFFF)V");
        if (countCall(doRenderHeld, "terrain/vulkan/ItemMeshes", "renderHeldItem") != 1)
            throw new AssertionError("Missing ItemMeshes.renderHeldItem in LayerHeldItem");

        // 3. RendererLivingEntity: Players$Brightness + Players.renderLayers
        String livingName = "net/minecraft/client/renderer/entity/RendererLivingEntity";
        byte[] livingRaw = readClass(livingName);
        byte[] livingPatched = TRANSFORMER.transform(livingName.replace('/', '.'), livingName.replace('/', '.'), livingRaw);
        if (livingPatched == livingRaw) throw new AssertionError("RendererLivingEntity not patched");
        if (TRANSFORMER.transform(livingName.replace('/', '.'), livingName.replace('/', '.'), livingPatched) != livingPatched)
            throw new AssertionError("RendererLivingEntity double transform");
        ClassNode livingNode = verifyAndRead(livingPatched);
        if (!livingNode.interfaces.contains("terrain/vulkan/Players$Brightness"))
            throw new AssertionError("Missing Players$Brightness interface on RendererLivingEntity");
        findMethod(livingNode, "terrain$setBrightness", "(Lnet/minecraft/entity/EntityLivingBase;FZ)Z");
        findMethod(livingNode, "terrain$unsetBrightness", "()V");
        findMethod(livingNode, "terrain$layers", "()Ljava/util/List;");
        MethodNode renderLayers = findMethod(livingNode, "func_177093_a",
                "(Lnet/minecraft/entity/EntityLivingBase;FFFFFFF)V");
        if (countCall(renderLayers, "terrain/vulkan/Players", "renderLayers") != 1)
            throw new AssertionError("Missing Players.renderLayers in RendererLivingEntity");

        // 4. RenderPlayer: below-name score StringBuilder replaced by Players.belowNameLabel
        String playerName = "net/minecraft/client/renderer/entity/RenderPlayer";
        byte[] playerRaw = readClass(playerName);
        byte[] playerPatched = TRANSFORMER.transform(playerName.replace('/', '.'), playerName.replace('/', '.'), playerRaw);
        if (playerPatched == playerRaw) throw new AssertionError("RenderPlayer not patched");
        if (TRANSFORMER.transform(playerName.replace('/', '.'), playerName.replace('/', '.'), playerPatched) != playerPatched)
            throw new AssertionError("RenderPlayer double transform");
        ClassNode playerNode = verifyAndRead(playerPatched);
        MethodNode belowName = findMethod(playerNode, "func_177069_a",
                "(Lnet/minecraft/client/entity/AbstractClientPlayer;DDDLjava/lang/String;FD)V");
        if (countCall(belowName, "terrain/vulkan/Players", "belowNameLabel") != 1)
            throw new AssertionError("Missing Players.belowNameLabel in RenderPlayer");
        for (AbstractInsnNode n : belowName.instructions.toArray()) {
            if (n.getOpcode() == NEW && "java/lang/StringBuilder".equals(((TypeInsnNode) n).desc))
                throw new AssertionError("StringBuilder allocation remained in RenderPlayer.func_177069_a");
        }

        // 5. RenderGlobal: new BlockPos(entity) replaced by EntityLight.entityBlockLoaded
        String globalName = "net/minecraft/client/renderer/RenderGlobal";
        byte[] globalRaw = readClass(globalName);
        byte[] globalPatched = TRANSFORMER.transform(globalName.replace('/', '.'), globalName.replace('/', '.'), globalRaw);
        if (globalPatched == globalRaw) throw new AssertionError("RenderGlobal not patched");
        if (TRANSFORMER.transform(globalName.replace('/', '.'), globalName.replace('/', '.'), globalPatched) != globalPatched)
            throw new AssertionError("RenderGlobal double transform");
        ClassNode globalNode = verifyAndRead(globalPatched);
        MethodNode renderEntities = findMethod(globalNode, "func_180446_a",
                "(Lnet/minecraft/entity/Entity;Lnet/minecraft/client/renderer/culling/ICamera;F)V");
        if (countCall(renderEntities, "terrain/vulkan/EntityLight", "entityBlockLoaded") != 1)
            throw new AssertionError("Missing EntityLight.entityBlockLoaded in RenderGlobal");
    }

    @SuppressWarnings("unchecked")
    private static void testOptiFineRenderItemDirectCalls() throws Exception {
        String r = "net/optifine/reflect/Reflector";
        String m = "Lnet/optifine/reflect/ReflectorMethod;";
        String tt = "Lnet/minecraft/client/renderer/block/model/ItemCameraTransforms$TransformType;";

        ClassNode type = new ClassNode(ASM5);
        type.version = V1_8;
        type.access = ACC_PUBLIC;
        type.name = "net/minecraft/client/renderer/entity/RenderItem";
        type.superName = "java/lang/Object";

        // Shape 1: OptiFine M5 ForgeItem_getModel with player.func_71052_bv() boxed into Object[3]
        MethodNode getModel = new MethodNode(ACC_PUBLIC, "testGetModel",
                "(Lnet/minecraft/item/Item;Lnet/minecraft/item/ItemStack;Lnet/minecraft/entity/player/EntityPlayer;)Ljava/lang/Object;",
                null, null);
        getModel.instructions.add(new VarInsnNode(ALOAD, 1));
        getModel.instructions.add(new FieldInsnNode(GETSTATIC, r, "ForgeItem_getModel", m));
        getModel.instructions.add(new InsnNode(ICONST_3));
        getModel.instructions.add(new TypeInsnNode(ANEWARRAY, "java/lang/Object"));
        getModel.instructions.add(new InsnNode(DUP));
        getModel.instructions.add(new InsnNode(ICONST_0));
        getModel.instructions.add(new VarInsnNode(ALOAD, 2));
        getModel.instructions.add(new InsnNode(AASTORE));
        getModel.instructions.add(new InsnNode(DUP));
        getModel.instructions.add(new InsnNode(ICONST_1));
        getModel.instructions.add(new VarInsnNode(ALOAD, 3));
        getModel.instructions.add(new InsnNode(AASTORE));
        getModel.instructions.add(new InsnNode(DUP));
        getModel.instructions.add(new InsnNode(ICONST_2));
        getModel.instructions.add(new VarInsnNode(ALOAD, 3));
        getModel.instructions.add(new MethodInsnNode(INVOKEVIRTUAL, "net/minecraft/entity/player/EntityPlayer",
                "func_71052_bv", "()I", false));
        getModel.instructions.add(new MethodInsnNode(INVOKESTATIC, "java/lang/Integer", "valueOf",
                "(I)Ljava/lang/Integer;", false));
        getModel.instructions.add(new InsnNode(AASTORE));
        getModel.instructions.add(new MethodInsnNode(INVOKESTATIC, r, "call",
                "(Ljava/lang/Object;" + m + "[Ljava/lang/Object;)Ljava/lang/Object;", false));
        getModel.instructions.add(new InsnNode(ARETURN));
        type.methods.add(getModel);

        // Shape 2: OptiFine M5 ForgeHooksClient_handleCameraTransforms with TransformType.GUI constant
        MethodNode camGui = new MethodNode(ACC_PUBLIC, "testCamGui",
                "(Lnet/minecraft/client/resources/model/IBakedModel;)Ljava/lang/Object;", null, null);
        camGui.instructions.add(new FieldInsnNode(GETSTATIC, r, "ForgeHooksClient_handleCameraTransforms", m));
        camGui.instructions.add(new InsnNode(ICONST_2));
        camGui.instructions.add(new TypeInsnNode(ANEWARRAY, "java/lang/Object"));
        camGui.instructions.add(new InsnNode(DUP));
        camGui.instructions.add(new InsnNode(ICONST_0));
        camGui.instructions.add(new VarInsnNode(ALOAD, 1));
        camGui.instructions.add(new InsnNode(AASTORE));
        camGui.instructions.add(new InsnNode(DUP));
        camGui.instructions.add(new InsnNode(ICONST_1));
        camGui.instructions.add(new FieldInsnNode(GETSTATIC,
                "net/minecraft/client/renderer/block/model/ItemCameraTransforms$TransformType", "GUI", tt));
        camGui.instructions.add(new InsnNode(AASTORE));
        camGui.instructions.add(new MethodInsnNode(INVOKESTATIC, r, "call",
                "(" + m + "[Ljava/lang/Object;)Ljava/lang/Object;", false));
        camGui.instructions.add(new InsnNode(ARETURN));
        type.methods.add(camGui);

        if (!DirectCalls.patch(type, true)) throw new AssertionError("DirectCalls did not patch RenderItem shapes");
        if (DirectCalls.patch(type, true)) throw new AssertionError("DirectCalls patched RenderItem twice");

        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(cw);
        ClassNode checked = verifyAndRead(cw.toByteArray());
        MethodNode m1 = findMethod(checked, "testGetModel", null);
        MethodNode m2 = findMethod(checked, "testCamGui", null);
        if (countCall(m1, "terrain/vulkan/ForgeCalls", "itemModel") != 1)
            throw new AssertionError("Expected unpacked ForgeCalls.itemModel");
        if (countCall(m2, "terrain/vulkan/ForgeCalls", "cameraTransforms") != 1)
            throw new AssertionError("Expected unpacked ForgeCalls.cameraTransforms");
        for (MethodNode mn : new MethodNode[]{m1, m2}) {
            for (AbstractInsnNode n : mn.instructions.toArray()) {
                if (n.getOpcode() == ANEWARRAY)
                    throw new AssertionError("Object[] allocation remained in " + mn.name);
                if (n instanceof MethodInsnNode && "java/lang/Integer".equals(((MethodInsnNode) n).owner))
                    throw new AssertionError("Integer.valueOf boxing remained in " + mn.name);
            }
        }
    }

    public static void run() throws Exception {
        testRealGameClasses();
        testOptiFineRenderItemDirectCalls();
        System.out.println("PASS entity layer bytecode tests (armor/held/layers/below-name/BlockPos/RenderItem direct calls)");
    }

    private EntityLayerHookTest() {}
}
