package terrain.launch;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicVerifier;

/** Call shapes as OptiFine M5 emits them, and shapes that must stay reflective. */
public final class DirectTest implements Opcodes {
    private static final String R = "net/optifine/reflect/Reflector";
    private static final String M = "Lnet/optifine/reflect/ReflectorMethod;";
    private static final String C = "Lnet/optifine/reflect/ReflectorConstructor;";
    private static final String BOOL = "(Ljava/lang/Object;" + M + "[Ljava/lang/Object;)Z";

    private static final String D = "(Ljava/lang/Object;IDLjava/lang/Object;)V";

    @SuppressWarnings("unchecked")
    private static MethodNode method(ClassNode type, String name) {
        MethodNode m = new MethodNode(ACC_STATIC, name, D, null, null);
        m.maxStack = 16;
        m.maxLocals = 5;
        type.methods.add(m);
        return m;
    }

    // A is a reference, I an int and D a double, each loaded from a local
    // variable and boxed as javac does. F is a value read from a field.
    private static void array(MethodNode m, String values) {
        m.instructions.add(new InsnNode(ICONST_0 + values.length()));
        m.instructions.add(new TypeInsnNode(ANEWARRAY, "java/lang/Object"));
        for (int i = 0; i < values.length(); i++) {
            m.instructions.add(new InsnNode(DUP));
            m.instructions.add(new InsnNode(ICONST_0 + i));
            char kind = values.charAt(i);
            if (kind == 'A') {
                m.instructions.add(new VarInsnNode(ALOAD, i % 2 == 0 ? 0 : 4));
            } else if (kind == 'I') {
                m.instructions.add(new VarInsnNode(ILOAD, 1));
                m.instructions.add(new MethodInsnNode(INVOKESTATIC, "java/lang/Integer", "valueOf",
                        "(I)Ljava/lang/Integer;", false));
            } else if (kind == 'D') {
                m.instructions.add(new VarInsnNode(DLOAD, 2));
                m.instructions.add(new MethodInsnNode(INVOKESTATIC, "java/lang/Double", "valueOf",
                        "(D)Ljava/lang/Double;", false));
            } else {
                m.instructions.add(new FieldInsnNode(GETSTATIC, "example/Holder", "value", "Ljava/lang/Object;"));
            }
            m.instructions.add(new InsnNode(AASTORE));
        }
    }

    private static void finish(MethodNode m, String desc) {
        if (!desc.endsWith(")V")) m.instructions.add(new InsnNode(POP));
        m.instructions.add(new InsnNode(RETURN));
    }

    private static MethodNode site(ClassNode type, String constant, String call, String desc, String values) {
        MethodNode m = method(type, constant + "_" + call + "_" + values);
        boolean target = desc.startsWith("(Ljava/lang/Object;");
        if (target) m.instructions.add(new VarInsnNode(ALOAD, 0));
        m.instructions.add(new FieldInsnNode(GETSTATIC, R, constant, desc.startsWith("(" + C) ? C : M));
        array(m, values);
        m.instructions.add(new MethodInsnNode(INVOKESTATIC, R, call, desc, false));
        finish(m, desc);
        return m;
    }

    private static String target(MethodNode m) {
        for (AbstractInsnNode n : m.instructions.toArray()) {
            if (!(n instanceof MethodInsnNode) || n.getOpcode() != INVOKESTATIC) continue;
            MethodInsnNode call = (MethodInsnNode) n;
            if (call.owner.equals("java/lang/Integer") || call.owner.equals("java/lang/Double")) continue;
            return call.owner + "." + call.name + call.desc;
        }
        throw new AssertionError("No call in " + m.name);
    }

    private static int count(MethodNode m, int opcode) {
        int count = 0;
        for (AbstractInsnNode n : m.instructions.toArray()) if (n.getOpcode() == opcode) count++;
        return count;
    }

    // The values must still reach the call in order, with the stack the
    // new descriptor expects. A site that lost its array has no box left.
    private static void expect(MethodNode m, String name, String desc, boolean unpacked) {
        String wanted = name == null ? null : "terrain/vulkan/ForgeCalls." + name + desc;
        String actual = target(m);
        if (wanted == null ? !actual.startsWith(R + ".") : !actual.equals(wanted))
            throw new AssertionError(m.name + " became " + actual);
        if (wanted != null && (unpacked != (count(m, ANEWARRAY) == 0)) || (unpacked && count(m, AASTORE) + count(m, DUP) != 0)
                || (unpacked && count(m, INVOKESTATIC) != 1))
            throw new AssertionError(m.name + " kept or lost its argument array");
        try {
            new Analyzer(new BasicVerifier()).analyze("example/Sites", m);
        } catch (AnalyzerException e) {
            throw new AssertionError(m.name + " is no longer valid: " + e.getMessage());
        }
    }

    private static final String OBJECT = "(Ljava/lang/Object;" + M + "[Ljava/lang/Object;)Ljava/lang/Object;";
    private static final String STATIC_OBJECT = "(" + M + "[Ljava/lang/Object;)Ljava/lang/Object;";
    private static final String NONE = "(Ljava/lang/Object;" + M + "[Ljava/lang/Object;)V";
    private static final String POST = "(" + C + "[Ljava/lang/Object;)Z";
    private static final String TEXT = "(" + M + "[Ljava/lang/Object;)Ljava/lang/String;";

    private static void sites(boolean unpack) {
        ClassNode type = new ClassNode(ASM5);
        type.name = "net/minecraft/client/renderer/Example";
        String packed = "(Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;)";
        String open = "(Ljava/lang/Object;Ljava/lang/Object;";
        String living = unpack ? "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;DDD)Z"
                : "(Ljava/lang/Object;[Ljava/lang/Object;)Z";
        String draw = unpack ? open + "Ljava/lang/Object;IILjava/lang/Object;)V" : packed + "V";
        MethodNode entity = site(type, "ForgeEntity_shouldRenderInPass", "callBoolean", BOOL, "I");
        MethodNode tile = site(type, "ForgeTileEntity_shouldRenderInPass", "callBoolean", BOOL, "I");
        MethodNode fast = site(type, "ForgeTileEntity_hasFastRenderer", "callBoolean", BOOL, "");
        MethodNode box = site(type, "ForgeTileEntity_getRenderBoundingBox", "call", OBJECT, "");
        MethodNode before = site(type, "ForgeVertexFormatElementEnumUseage_preDraw", "callVoid", NONE, "AIIA");
        MethodNode after = site(type, "ForgeVertexFormatElementEnumUseage_postDraw", "callVoid", NONE, "AIIA");
        MethodNode pre = site(type, "RenderLivingEvent_Pre_Constructor", "postForgeBusEvent", POST, "AADDD");
        MethodNode done = site(type, "RenderLivingEvent_Post_Constructor", "postForgeBusEvent", POST, "AADDD");
        MethodNode name = site(type, "RenderLivingEvent_Specials_Pre_Constructor", "postForgeBusEvent", POST, "AADDD");
        MethodNode special = site(type, "RenderLivingEvent_Specials_Post_Constructor", "postForgeBusEvent", POST,
                "AADDD");
        MethodNode armor = site(type, "ForgeHooksClient_getArmorTexture", "callString", TEXT, "AAAIA");
        MethodNode itemModel = site(type, "ForgeItem_getModel", "call", OBJECT, "AAI");
        MethodNode camTransforms = site(type, "ForgeHooksClient_handleCameraTransforms", "call", STATIC_OBJECT, "AA");
        // The right hook with values of another kind, or with a value that
        // is not a plain local variable, keeps its array.
        MethodNode ints = site(type, "ForgeVertexFormatElementEnumUseage_preDraw", "callVoid", NONE, "IIII");
        MethodNode field = site(type, "ForgeEntity_shouldRenderInPass", "callBoolean", BOOL, "F");
        MethodNode wide = site(type, "ForgeEntity_shouldRenderInPass", "callBoolean", BOOL, "D");
        MethodNode short5 = site(type, "RenderLivingEvent_Pre_Constructor", "postForgeBusEvent", POST, "AADD");
        // The armor hook has no array form, so those stay with OptiFine.
        MethodNode plain = site(type, "ForgeHooksClient_getArmorTexture", "callString", TEXT, "AAAFA");
        MethodNode boxed = site(type, "ForgeHooksClient_getArmorTexture", "callString", TEXT, "AAAAA");
        // Another hook, or the right hook through another call, is not ours.
        MethodNode other = site(type, "ForgeTileEntity_canRenderBreaking", "callBoolean", BOOL, "");
        MethodNode wrong = site(type, "ForgeEntity_shouldRenderInPass", "call", OBJECT, "I");
        MethodNode event = site(type, "RenderItemInFrameEvent_Constructor", "postForgeBusEvent", POST, "AA");
        MethodNode otherItem = site(type, "ForgeItem_shouldCauseReequipAnimation", "call", OBJECT, "AAA");
        // An existing array, a branch between the two loads, and a selected
        // constant all leave the method constant unproven.
        MethodNode local = method(type, "local");
        local.instructions.add(new VarInsnNode(ALOAD, 0));
        local.instructions.add(new FieldInsnNode(GETSTATIC, R, "ForgeEntity_shouldRenderInPass", M));
        local.instructions.add(new VarInsnNode(ALOAD, 0));
        local.instructions.add(new TypeInsnNode(CHECKCAST, "[Ljava/lang/Object;"));
        local.instructions.add(new MethodInsnNode(INVOKESTATIC, R, "callBoolean", BOOL, false));
        finish(local, BOOL);
        MethodNode branch = method(type, "branch");
        LabelNode join = new LabelNode();
        branch.instructions.add(new VarInsnNode(ALOAD, 0));
        branch.instructions.add(new FieldInsnNode(GETSTATIC, R, "ForgeEntity_shouldRenderInPass", M));
        branch.instructions.add(new VarInsnNode(ILOAD, 1));
        branch.instructions.add(new JumpInsnNode(IFEQ, join));
        branch.instructions.add(join);
        branch.instructions.add(new FrameNode(F_SAME, 0, null, 0, null));
        array(branch, "I");
        branch.instructions.add(new MethodInsnNode(INVOKESTATIC, R, "callBoolean", BOOL, false));
        finish(branch, BOOL);
        MethodNode nested = method(type, "nested");
        nested.instructions.add(new VarInsnNode(ALOAD, 0));
        nested.instructions.add(new FieldInsnNode(GETSTATIC, R, "ForgeEntity_shouldRenderInPass", M));
        nested.instructions.add(new InsnNode(ICONST_1));
        nested.instructions.add(new TypeInsnNode(ANEWARRAY, "java/lang/Object"));
        nested.instructions.add(new InsnNode(DUP));
        nested.instructions.add(new InsnNode(ICONST_0));
        nested.instructions.add(new FieldInsnNode(GETSTATIC, R, "ForgeTileEntity_hasFastRenderer", M));
        nested.instructions.add(new InsnNode(AASTORE));
        nested.instructions.add(new MethodInsnNode(INVOKESTATIC, R, "callBoolean", BOOL, false));
        finish(nested, BOOL);

        if (!DirectCalls.patch(type, unpack)) throw new AssertionError("No reflective call replaced");
        expect(entity, "entityPass", unpack ? open + "I)Z" : packed + "Z", unpack);
        expect(tile, "tilePass", unpack ? open + "I)Z" : packed + "Z", unpack);
        expect(fast, "tileFast", unpack ? open + ")Z" : packed + "Z", unpack);
        expect(box, "tileBox", unpack ? open + ")Ljava/lang/Object;" : packed + "Ljava/lang/Object;", unpack);
        expect(before, "preDraw", draw, unpack);
        expect(after, "postDraw", draw, unpack);
        expect(pre, "livingPre", living, unpack);
        expect(done, "livingPost", living, unpack);
        expect(name, "specialsPre", living, unpack);
        expect(special, "specialsPost", living, unpack);
        if (unpack) expect(armor, "armorTexture", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                + "Ljava/lang/Object;ILjava/lang/Object;)Ljava/lang/String;", true);
        else expect(armor, null, null, false);
        expect(itemModel, "itemModel",
                unpack ? open + "Ljava/lang/Object;Ljava/lang/Object;I)Ljava/lang/Object;" : packed + "Ljava/lang/Object;",
                unpack);
        expect(camTransforms, "cameraTransforms",
                unpack ? "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                        : "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
                unpack);
        expect(ints, "preDraw", packed + "V", false);
        expect(field, "entityPass", packed + "Z", false);
        expect(wide, "entityPass", packed + "Z", false);
        expect(short5, "livingPre", "(Ljava/lang/Object;[Ljava/lang/Object;)Z", false);
        for (MethodNode kept : new MethodNode[]{plain, boxed, other, wrong, event, otherItem, local, branch, nested})
            expect(kept, null, null, false);
        if (DirectCalls.patch(type, unpack)) throw new AssertionError("Second pass changed a call");
    }

    public static void run() {
        sites(true);
        sites(false);
        OptiFineHooksTest.run();
        SpikeHooksTest.run();
        System.out.println("PASS direct Forge call sites");
    }

    private DirectTest() {}
}
