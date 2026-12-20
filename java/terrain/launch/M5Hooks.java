package terrain.launch;

import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/** The M5 queue, info layout and branching differ from Forge's. */
final class M5Hooks implements Opcodes {
    private static final String GLOBAL = "net/minecraft/client/renderer/RenderGlobal";
    private static final String SECTION = "Lnet/minecraft/client/renderer/chunk/RenderChunk;";
    private static final String FACE = "Lnet/minecraft/util/EnumFacing;";
    private static final String VIEW = "Lnet/minecraft/client/renderer/ViewFrustum;";
    private static final String CAMERA = "Lnet/minecraft/client/renderer/culling/ICamera;";
    private static final String DEQUE = "Ljava/util/Deque;";
    private static final String API = "terrain/client/M5Queue";
    private static final String INIT = "(" + FACE + "I)V";

    private M5Hooks() {}

    private static boolean field(ClassNode type, String name, String desc) {
        for (Object raw : type.fields) {
            FieldNode f = (FieldNode) raw;
            if (name.equals(f.name) && desc.equals(f.desc) && (f.access & ACC_STATIC) == 0) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static MethodNode add(ClassNode type, String name, String desc) {
        MethodNode method = new MethodNode(ACC_PUBLIC | ACC_FINAL | ACC_SYNTHETIC, name, desc, null, null);
        method.instructions.add(new VarInsnNode(ALOAD, 0));
        type.methods.add(method);
        return method;
    }

    private static void getter(ClassNode type, String name, String field, String desc) {
        MethodNode get = add(type, name, "()" + desc);
        get.instructions.add(new FieldInsnNode(GETFIELD, type.name, field, desc));
        get.instructions.add(new InsnNode("I".equals(desc) ? IRETURN : ARETURN));
    }

    @SuppressWarnings("unchecked")
    static boolean info(ClassNode type) {
        if (type.interfaces.contains(API + "$Info") || !field(type, "field_178036_a", SECTION)
                || !field(type, "field_178034_b", FACE) || !field(type, "c", "I")) return false;
        boolean init = false;
        for (Object raw : type.methods) {
            MethodNode m = (MethodNode) raw;
            if ("initialize".equals(m.name) && INIT.equals(m.desc) && (m.access & ACC_PRIVATE) != 0) init = true;
        }
        if (!init) return false;
        type.interfaces.add(API + "$Info");
        getter(type, "nt$section", "field_178036_a", SECTION);
        getter(type, "nt$face", "field_178034_b", FACE);
        getter(type, "nt$bits", "c", "I");
        InsnList code = add(type, "nt$initialize", INIT).instructions;
        code.add(new VarInsnNode(ALOAD, 1));
        code.add(new VarInsnNode(ILOAD, 2));
        code.add(new MethodInsnNode(INVOKESPECIAL, type.name, "initialize", INIT, false));
        code.add(new InsnNode(RETURN));
        return true;
    }

    @SuppressWarnings("unchecked")
    static void section(ClassNode type) {
        String info = "L" + VisibilityHooks.INFO + ";";
        if (type.interfaces.contains(API + "$Node") || !field(type, "renderInfo", info)) return;
        type.interfaces.add(API + "$Node");
        InsnList code = add(type, "nt$info", "()Ljava/lang/Object;").instructions;
        code.add(new FieldInsnNode(GETFIELD, type.name, "renderInfo", info));
        code.add(new InsnNode(ARETURN));
    }

    private static boolean local(AbstractInsnNode node, int op, int var) {
        return node.getOpcode() == op && ((VarInsnNode) node).var == var;
    }

    private static boolean call(AbstractInsnNode node, String name, String desc) {
        if (!(node instanceof MethodInsnNode)) return false;
        MethodInsnNode m = (MethodInsnNode) node;
        return name.equals(m.name) && desc.equals(m.desc);
    }

    private static void member(InsnList code, String name, String desc) {
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new FieldInsnNode(GETFIELD, GLOBAL, name, desc));
    }

    static void patch(ClassNode type, MethodNode method) {
        if ("clearRenderInfos".equals(method.name) && "()V".equals(method.desc)) {
            method.instructions.insert(new MethodInsnNode(INVOKESTATIC, API, "reset", "()V", false));
            return;
        }
        if (!"func_174970_a".equals(method.name)
                || !("(Lnet/minecraft/entity/Entity;D" + CAMERA + "IZ)V").equals(method.desc)
                || !field(type, "field_175008_n", VIEW) || !field(type, "field_72739_F", "I")
                || !field(type, "renderDistanceSq", "I") || !field(type, "field_72755_R", "Ljava/util/List;")) return;
        List<AbstractInsnNode> ops = new ArrayList<>();
        for (AbstractInsnNode insn : method.instructions.toArray())
            if (insn.getOpcode() >= 0) ops.add(insn);
        int start = -1, expand = -1;
        for (int i = 0; i < ops.size(); ++i) {
            if (call(ops.get(i), "isFogOn", "()Z")) {
                if (start != -1) return;
                start = i;
            }
            if (call(ops.get(i), "getFacingsNotOpposite", "(I)[" + FACE)) {
                if (expand != -1) return;
                expand = i;
            }
        }
        if (start < 0 || expand < start + 12
                || !local(ops.get(start + 1), ISTORE, 28) || !local(ops.get(start + 2), ALOAD, 26)
                || !call(ops.get(start + 3), "isEmpty", "()Z") || ops.get(start + 4).getOpcode() != IFNE
                || !local(ops.get(start + 5), ALOAD, 26) || !call(ops.get(start + 6), "poll", "()Ljava/lang/Object;")
                || ops.get(start + 7).getOpcode() != CHECKCAST
                || !VisibilityHooks.INFO.equals(((TypeInsnNode) ops.get(start + 7)).desc)
                || !local(ops.get(start + 8), ASTORE, 29) || !local(ops.get(expand - 4), ILOAD, 27)
                || ops.get(expand - 3).getOpcode() != IFEQ || !local(ops.get(expand - 2), ALOAD, 29)) return;
        JumpInsnNode done = (JumpInsnNode) ops.get(start + 4);
        int end = method.instructions.indexOf(done.label);
        int back = -1;
        boolean bounds = false, marker = false, clip = false;
        for (int i = expand; i < ops.size() && method.instructions.indexOf(ops.get(i)) < end; ++i) {
            AbstractInsnNode n = ops.get(i);
            if (n instanceof MethodInsnNode) {
                String name = ((MethodInsnNode) n).name;
                if ("getRenderChunkOffset".equals(name)) bounds = true;
                if ("func_178577_a".equals(name)) marker = true;
                if ("isBoundingBoxInFrustum".equals(name)) clip = true;
            }
            back = i;
        }
        if (!bounds || !marker || !clip || back == -1 || back + 1 >= ops.size()
                || ops.get(back).getOpcode() != GOTO) return;
        JumpInsnNode loop = (JumpInsnNode) ops.get(back);
        int head = method.instructions.indexOf(loop.label);
        if (head <= method.instructions.indexOf(ops.get(start + 1))
                || head >= method.instructions.indexOf(ops.get(start + 2))) return;

        InsnList before = new InsnList();
        before.add(new VarInsnNode(ALOAD, 26));
        member(before, "field_175008_n", VIEW);
        before.add(new VarInsnNode(ALOAD, 19));
        member(before, "field_72739_F", "I");
        before.add(new VarInsnNode(ALOAD, 4));
        for (int var : new int[]{5, 27, 28, 24}) before.add(new VarInsnNode(ILOAD, var));
        member(before, "renderDistanceSq", "I");
        member(before, "field_72755_R", "Ljava/util/List;");
        before.add(new MethodInsnNode(INVOKESTATIC, API, "prepare", "(" + DEQUE + VIEW
                + "Lnet/minecraft/util/BlockPos;I" + CAMERA + "IZZIILjava/util/List;)" + DEQUE, false));
        before.add(new VarInsnNode(ASTORE, 26));
        method.instructions.insert(ops.get(start + 1), before);
        InsnList skip = new InsnList();
        skip.add(new VarInsnNode(ALOAD, 26));
        skip.add(new TypeInsnNode(INSTANCEOF, API));
        skip.add(new JumpInsnNode(IFNE, loop.label));
        method.instructions.insertBefore(ops.get(expand - 4), skip);
        if (Boolean.getBoolean("nativeterrain.audit") || Boolean.getBoolean("nativeterrain.verifyWalk")) {
            InsnList check = new InsnList();
            check.add(new InsnNode(DUP));
            check.add(new MethodInsnNode(INVOKESTATIC, API, "check", "(Ljava/lang/Object;)V", false));
            method.instructions.insert(ops.get(start + 7), check);
            method.instructions.insertBefore(ops.get(back + 1),
                    new MethodInsnNode(INVOKESTATIC, API, "finish", "()V", false));
        }
    }
}
