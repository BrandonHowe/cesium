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
    private static final String SECTION_TYPE = "net/minecraft/client/renderer/chunk/RenderChunk";
    private static final String SECTION = "L" + SECTION_TYPE + ";";
    private static final String COMPILED_TYPE = "net/minecraft/client/renderer/chunk/CompiledChunk";
    private static final String COMPILED = "L" + COMPILED_TYPE + ";";
    private static final String CHUNK = "Lnet/minecraft/world/chunk/Chunk;";
    private static final String FACE = "Lnet/minecraft/util/EnumFacing;";
    private static final String VIEW = "Lnet/minecraft/client/renderer/ViewFrustum;";
    private static final String CAMERA = "Lnet/minecraft/client/renderer/culling/ICamera;";
    private static final String DEQUE = "Ljava/util/Deque;";
    private static final String LIST = "Ljava/util/List;";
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

    private static boolean hasMethod(ClassNode type, String name, String desc) {
        for (Object raw : type.methods) {
            MethodNode m = (MethodNode) raw;
            if (name.equals(m.name) && desc.equals(m.desc) && (m.access & ACC_STATIC) == 0) return true;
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
        if (!type.interfaces.contains(API + "$Node") && field(type, "renderInfo", info)
                && hasMethod(type, "getChunk", "()" + CHUNK)) {
            type.interfaces.add(API + "$Node");
            InsnList code = add(type, "nt$info", "()Ljava/lang/Object;").instructions;
            code.add(new FieldInsnNode(GETFIELD, type.name, "renderInfo", info));
            code.add(new InsnNode(ARETURN));
            InsnList chunk = add(type, "nt$chunk", "()" + CHUNK).instructions;
            chunk.add(new MethodInsnNode(INVOKEVIRTUAL, type.name, "getChunk", "()" + CHUNK, false));
            chunk.add(new InsnNode(ARETURN));
        }
        if (!Boolean.getBoolean("nativeterrain.noRebuildCache")) trackUpdates(type);
    }

    private static AbstractInsnNode step(AbstractInsnNode n, int count) {
        for (int i = 0; i < Math.abs(count) && n != null; i++) {
            do { n = count < 0 ? n.getPrevious() : n.getNext(); } while (n != null && n.getOpcode() < 0);
        }
        return n;
    }

    // OptiFine M5 appends playerUpdate bookkeeping after PUTFIELD field_178593_n
    // in func_178575_a(Z)V. Track dirty writes as long as that is the sole writer.
    @SuppressWarnings("unchecked")
    private static void trackUpdates(ClassNode type) {
        String marker = "terrain/client/SectionStamp$Updates";
        if (type.interfaces.contains(marker)) return;
        AbstractInsnNode store = null;
        MethodNode setter = null;
        boolean readsFlag = false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (!(n instanceof FieldInsnNode)) continue;
                FieldInsnNode field = (FieldInsnNode) n;
                if (!type.name.equals(field.owner) || !"field_178593_n".equals(field.name)
                        || !"Z".equals(field.desc) || "<init>".equals(method.name)) continue;
                if (n.getOpcode() == GETFIELD && "func_178569_m".equals(method.name)
                        && "()Z".equals(method.desc) && local(step(n, -1), ALOAD, 0)
                        && step(n, -2) == null && step(n, 1) != null && step(n, 1).getOpcode() == IRETURN) {
                    readsFlag = true;
                }
                if (n.getOpcode() != PUTFIELD) continue;
                if (store != null || !"func_178575_a".equals(method.name) || !"(Z)V".equals(method.desc)
                        || !local(step(n, -2), ALOAD, 0) || !local(step(n, -1), ILOAD, 1)
                        || step(n, -3) != null) return;
                store = n;
                setter = method;
            }
        }
        if (!readsFlag || store == null) return;
        type.interfaces.add(marker);
        InsnList signal = new InsnList();
        signal.add(new VarInsnNode(ILOAD, 1));
        signal.add(new MethodInsnNode(INVOKESTATIC, "terrain/client/SectionSearch", "updateFlag", "(Z)V", false));
        setter.instructions.insert(store, signal);
    }

    private static boolean local(AbstractInsnNode node, int op, int var) {
        return node != null && node.getOpcode() == op && ((VarInsnNode) node).var == var;
    }

    private static boolean call(AbstractInsnNode node, String name, String desc) {
        if (!(node instanceof MethodInsnNode)) return false;
        MethodInsnNode m = (MethodInsnNode) node;
        return name.equals(m.name) && desc.equals(m.desc);
    }

    private static boolean call(AbstractInsnNode node, int op, String owner, String name, String desc) {
        if (!(node instanceof MethodInsnNode) || node.getOpcode() != op) return false;
        MethodInsnNode m = (MethodInsnNode) node;
        return owner.equals(m.owner) && name.equals(m.name) && desc.equals(m.desc);
    }

    private static boolean fieldRead(AbstractInsnNode node, String owner, String name, String desc) {
        if (!(node instanceof FieldInsnNode) || node.getOpcode() != GETFIELD) return false;
        FieldInsnNode f = (FieldInsnNode) node;
        return owner.equals(f.owner) && name.equals(f.name) && desc.equals(f.desc);
    }

    private static void member(InsnList code, String name, String desc) {
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new FieldInsnNode(GETFIELD, GLOBAL, name, desc));
    }

    private static boolean bulkBodyMatches(List<AbstractInsnNode> ops, int start, int expand) {
        if (expand != start + 51) return false;
        return local(ops.get(start + 9), ALOAD, 29)
                && fieldRead(ops.get(start + 10), VisibilityHooks.INFO, "field_178036_a", SECTION)
                && local(ops.get(start + 11), ASTORE, 30)
                && local(ops.get(start + 12), ALOAD, 29)
                && fieldRead(ops.get(start + 13), VisibilityHooks.INFO, "field_178034_b", FACE)
                && local(ops.get(start + 14), ASTORE, 31)
                && local(ops.get(start + 15), ALOAD, 30)
                && fieldRead(ops.get(start + 16), SECTION_TYPE, "field_178590_b", COMPILED)
                && local(ops.get(start + 17), ASTORE, 32)
                && local(ops.get(start + 18), ALOAD, 32)
                && call(ops.get(start + 19), INVOKEVIRTUAL, COMPILED_TYPE, "func_178489_a", "()Z")
                && ops.get(start + 20).getOpcode() == IFEQ
                && local(ops.get(start + 21), ALOAD, 30)
                && call(ops.get(start + 22), INVOKEVIRTUAL, SECTION_TYPE, "func_178569_m", "()Z")
                && ops.get(start + 23).getOpcode() == IFEQ
                && local(ops.get(start + 24), ALOAD, 0)
                && fieldRead(ops.get(start + 25), GLOBAL, "field_72755_R", LIST)
                && local(ops.get(start + 26), ALOAD, 29)
                && call(ops.get(start + 27), INVOKEINTERFACE, "java/util/List", "add", "(Ljava/lang/Object;)Z")
                && ops.get(start + 28).getOpcode() == POP
                && local(ops.get(start + 29), ALOAD, 30)
                && call(ops.get(start + 30), INVOKEVIRTUAL, SECTION_TYPE, "getChunk", "()" + CHUNK)
                && call(ops.get(start + 31), INVOKESTATIC, "net/optifine/util/ChunkUtils", "hasEntities", "(" + CHUNK + ")Z")
                && ops.get(start + 32).getOpcode() == IFEQ
                && local(ops.get(start + 33), ALOAD, 0)
                && fieldRead(ops.get(start + 34), GLOBAL, "renderInfosEntities", LIST)
                && local(ops.get(start + 35), ALOAD, 29)
                && call(ops.get(start + 36), INVOKEINTERFACE, "java/util/List", "add", "(Ljava/lang/Object;)Z")
                && ops.get(start + 37).getOpcode() == POP
                && local(ops.get(start + 38), ALOAD, 32)
                && call(ops.get(start + 39), INVOKEVIRTUAL, COMPILED_TYPE, "func_178485_b", "()" + LIST)
                && call(ops.get(start + 40), INVOKEINTERFACE, "java/util/List", "size", "()I")
                && ops.get(start + 41).getOpcode() == IFLE
                && local(ops.get(start + 42), ALOAD, 0)
                && fieldRead(ops.get(start + 43), GLOBAL, "renderInfosTileEntities", LIST)
                && local(ops.get(start + 44), ALOAD, 29)
                && call(ops.get(start + 45), INVOKEINTERFACE, "java/util/List", "add", "(Ljava/lang/Object;)Z")
                && ops.get(start + 46).getOpcode() == POP;
    }

    static void patch(ClassNode type, MethodNode method) {
        patch(type, method, !Boolean.getBoolean("nativeterrain.noM5Bulk"),
                Boolean.getBoolean("nativeterrain.audit") || Boolean.getBoolean("nativeterrain.verifyWalk"));
    }

    static void patch(ClassNode type, MethodNode method, boolean enableBulk, boolean auditMode) {
        if ("clearRenderInfos".equals(method.name) && "()V".equals(method.desc)) {
            AbstractInsnNode first = method.instructions.getFirst();
            while (first != null && first.getOpcode() < 0) first = first.getNext();
            if (call(first, INVOKESTATIC, API, "reset", "()V")) return;
            method.instructions.insert(new MethodInsnNode(INVOKESTATIC, API, "reset", "()V", false));
            return;
        }
        if (!"func_174970_a".equals(method.name)
                || !("(Lnet/minecraft/entity/Entity;D" + CAMERA + "IZ)V").equals(method.desc)
                || !field(type, "field_175008_n", VIEW) || !field(type, "field_72739_F", "I")
                || !field(type, "renderDistanceSq", "I") || !field(type, "field_72755_R", LIST)) return;
        List<AbstractInsnNode> ops = new ArrayList<>();
        for (AbstractInsnNode insn : method.instructions.toArray()) {
            if (insn instanceof MethodInsnNode && API.equals(((MethodInsnNode) insn).owner)) return;
            if (insn.getOpcode() >= 0) ops.add(insn);
        }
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

        boolean bulk = enableBulk
                && field(type, "renderInfosEntities", LIST)
                && field(type, "renderInfosTileEntities", LIST)
                && bulkBodyMatches(ops, start, expand);

        InsnList before = new InsnList();
        before.add(new VarInsnNode(ALOAD, 26));
        member(before, "field_175008_n", VIEW);
        before.add(new VarInsnNode(ALOAD, 19));
        member(before, "field_72739_F", "I");
        before.add(new VarInsnNode(ALOAD, 4));
        for (int var : new int[]{5, 27, 28, 24}) before.add(new VarInsnNode(ILOAD, var));
        member(before, "renderDistanceSq", "I");
        member(before, "field_72755_R", LIST);
        before.add(new MethodInsnNode(INVOKESTATIC, API, "prepare", "(" + DEQUE + VIEW
                + "Lnet/minecraft/util/BlockPos;I" + CAMERA + "IZZIILjava/util/List;)" + DEQUE, false));
        before.add(new VarInsnNode(ASTORE, 26));
        if (bulk) {
            before.add(new VarInsnNode(ALOAD, 26));
            member(before, "field_72755_R", LIST);
            member(before, "renderInfosEntities", LIST);
            member(before, "renderInfosTileEntities", LIST);
            before.add(new MethodInsnNode(INVOKESTATIC, API, "drain",
                    "(" + DEQUE + LIST + LIST + LIST + ")Z", false));
            before.add(new JumpInsnNode(IFNE, done.label));
        }
        method.instructions.insert(ops.get(start + 1), before);
        InsnList skip = new InsnList();
        skip.add(new VarInsnNode(ALOAD, 26));
        skip.add(new TypeInsnNode(INSTANCEOF, API));
        skip.add(new JumpInsnNode(IFNE, loop.label));
        method.instructions.insertBefore(ops.get(expand - 4), skip);
        if (auditMode) {
            InsnList check = new InsnList();
            check.add(new InsnNode(DUP));
            check.add(new MethodInsnNode(INVOKESTATIC, API, "check", "(Ljava/lang/Object;)V", false));
            method.instructions.insert(ops.get(start + 7), check);
            if (bulk) {
                InsnList finish = new InsnList();
                member(finish, "field_72755_R", LIST);
                member(finish, "renderInfosEntities", LIST);
                member(finish, "renderInfosTileEntities", LIST);
                finish.add(new MethodInsnNode(INVOKESTATIC, API, "finish",
                        "(" + LIST + LIST + LIST + ")V", false));
                method.instructions.insertBefore(ops.get(back + 1), finish);
            } else {
                method.instructions.insertBefore(ops.get(back + 1),
                        new MethodInsnNode(INVOKESTATIC, API, "finish", "()V", false));
            }
        }
        if (!Boolean.getBoolean("nativeterrain.noM5Reposition")
                && !Boolean.getBoolean("nativeterrain.noPositionCache")) {
            patchReposition(method);
        }
        if (!Boolean.getBoolean("nativeterrain.noM5RebuildSkip")
                && !Boolean.getBoolean("nativeterrain.noRebuildCache")) {
            patchRebuilds(method);
        }
    }

    private static void patchReposition(MethodNode method) {
        for (AbstractInsnNode n : method.instructions.toArray()) {
            if (n.getOpcode() != INVOKEVIRTUAL) continue;
            MethodInsnNode move = (MethodInsnNode) n;
            if ("net/minecraft/client/renderer/ViewFrustum".equals(move.owner)
                    && "func_178163_a".equals(move.name) && "(DD)V".equals(move.desc)) {
                method.instructions.set(move, new MethodInsnNode(INVOKESTATIC, API, "reposition",
                        "(" + VIEW + "DD)V", false));
            }
        }
    }

    // Match OptiFine M5's rebuildNear loop after Lagometer.timerChunkUpdate.start()
    // and replace this.renderInfos.iterator() with M5Queue.rebuilds(this.renderInfos, set).iterator().
    private static void patchRebuilds(MethodNode method) {
        for (AbstractInsnNode n : method.instructions.toArray()) {
            if (!call(n, INVOKEINTERFACE, "java/util/List", "iterator", "()Ljava/util/Iterator;")) continue;
            AbstractInsnNode m1 = step(n, -1);
            AbstractInsnNode m2 = step(n, -2);
            if (!fieldRead(m1, GLOBAL, "field_72755_R", LIST) || !local(m2, ALOAD, 0)) continue;
            // Verify previous handover: this.chunksToUpdate = Sets.newLinkedHashSet() after saving old set
            AbstractInsnNode m3 = step(n, -3);
            AbstractInsnNode m4 = step(n, -4);
            AbstractInsnNode m5 = step(n, -5);
            AbstractInsnNode m6 = step(n, -6);
            AbstractInsnNode m7 = step(n, -7);
            AbstractInsnNode m8 = step(n, -8);
            AbstractInsnNode m9 = step(n, -9);
            AbstractInsnNode m10 = step(n, -10);
            if (m10 == null) continue;
            // Allow optional Lagometer.timerChunkUpdate.start() (2 ops: GETSTATIC + INVOKEVIRTUAL)
            AbstractInsnNode putSet = m5;
            AbstractInsnNode newSet = m6;
            AbstractInsnNode loadThis2 = m7;
            AbstractInsnNode storePrior = m8;
            AbstractInsnNode getSet = m9;
            AbstractInsnNode loadThis1 = m10;
            if (!call(m3, INVOKEVIRTUAL, "net/optifine/Lagometer$TimerNano", "start", "()V")
                    || m4.getOpcode() != GETSTATIC) {
                putSet = m3;
                newSet = m4;
                loadThis2 = m5;
                storePrior = m6;
                getSet = m7;
                loadThis1 = m8;
            }
            if (putSet == null || putSet.getOpcode() != PUTFIELD
                    || !GLOBAL.equals(((FieldInsnNode) putSet).owner)
                    || !"field_175009_l".equals(((FieldInsnNode) putSet).name)
                    || !call(newSet, INVOKESTATIC, "com/google/common/collect/Sets", "newLinkedHashSet",
                            "()Ljava/util/LinkedHashSet;")
                    || !local(loadThis2, ALOAD, 0)
                    || storePrior == null || storePrior.getOpcode() != ASTORE
                    || !fieldRead(getSet, GLOBAL, "field_175009_l", "Ljava/util/Set;")
                    || !local(loadThis1, ALOAD, 0)) continue;
            int priorVar = ((VarInsnNode) storePrior).var;
            // Verify loop body checks renderChunk.isNeedsUpdate() || prior.contains(renderChunk)
            AbstractInsnNode a1 = step(n, 1);   // ASTORE iter
            AbstractInsnNode a13 = step(n, 13); // INVOKEVIRTUAL RenderChunk.func_178569_m
            AbstractInsnNode a15 = step(n, 15); // ALOAD prior
            AbstractInsnNode a17 = step(n, 17); // INVOKEINTERFACE Set.contains
            if (a1 == null || a1.getOpcode() != ASTORE
                    || !call(a13, INVOKEVIRTUAL, SECTION_TYPE, "func_178569_m", "()Z")
                    || !local(a15, ALOAD, priorVar)
                    || !call(a17, INVOKEINTERFACE, "java/util/Set", "contains", "(Ljava/lang/Object;)Z")) continue;

            InsnList filter = new InsnList();
            filter.add(new VarInsnNode(ALOAD, priorVar));
            filter.add(new MethodInsnNode(INVOKESTATIC, API, "rebuilds",
                    "(" + LIST + "Ljava/util/Set;)" + LIST, false));
            method.instructions.insertBefore(n, filter);
            return;
        }
    }
}
