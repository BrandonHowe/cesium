package terrain.launch;

import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;

final class VisibilityHooks implements Opcodes {
    private static final String GLOBAL = "net/minecraft/client/renderer/RenderGlobal";
    static final String INFO = GLOBAL + "$ContainerLocalRenderInformation";
    private static final String SECTION = "Lnet/minecraft/client/renderer/chunk/RenderChunk;";
    private static final String WORLD = "Lnet/minecraft/client/multiplayer/WorldClient;";
    private static final String LAYER = "Lnet/minecraft/util/EnumWorldBlockLayer;";
    private static final String LIST = "Ljava/util/List;";
    private static final String ACCESS = "terrain/client/SectionInfo";
    private static final String CACHE = "terrain/client/Visibility";
    private static final String SEARCH = "terrain/client/SectionSearch";
    private static final String FACING = "Lnet/minecraft/util/EnumFacing;";
    private static final String POS = "Lnet/minecraft/util/BlockPos;";
    private static final String VIEW = "Lnet/minecraft/client/renderer/ViewFrustum;";
    private static final String CAMERA = "Lnet/minecraft/client/renderer/culling/ICamera;";

    private VisibilityHooks() {}

    @SuppressWarnings("unchecked") // ASM 5 exposes raw lists
    static boolean accessor(ClassNode type) {
        if (type.interfaces.contains(ACCESS)) return false;
        String global = "L" + GLOBAL + ";";
        String arguments = SECTION + FACING + "I";
        String constructor = "(" + global + arguments + ")V";
        boolean found = false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if ("<init>".equals(method.name) && constructor.equals(method.desc)) found = true;
        }
        // Forge preserves the compiler's synthetic outer field at runtime.
        String owner = has(type, "this$0", global) ? "this$0" : "field_178033_e";
        if (!found || !has(type, owner, global) || !has(type, "field_178036_a", SECTION)
                || !has(type, "field_178035_c", "Ljava/util/Set;")) return false;
        type.interfaces.add(ACCESS);
        type.methods.add(getter("nt$section", "field_178036_a", SECTION));
        type.methods.add(getter("nt$path", "field_178035_c", "Ljava/util/Set;"));
        MethodNode create = new MethodNode(ACC_PUBLIC | ACC_FINAL | ACC_SYNTHETIC, "nt$next",
                "(" + arguments + ")L" + ACCESS + ";", null, null);
        InsnList code = create.instructions;
        code.add(new TypeInsnNode(NEW, INFO));
        code.add(new InsnNode(DUP));
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new FieldInsnNode(GETFIELD, INFO, owner, global));
        code.add(new VarInsnNode(ALOAD, 1));
        code.add(new VarInsnNode(ALOAD, 2));
        code.add(new VarInsnNode(ILOAD, 3));
        code.add(new MethodInsnNode(INVOKESPECIAL, INFO, "<init>", constructor, false));
        code.add(new InsnNode(ARETURN));
        type.methods.add(create);
        return true;
    }

    private static boolean has(ClassNode type, String name, String desc) {
        for (Object raw : type.fields) {
            org.objectweb.asm.tree.FieldNode field = (org.objectweb.asm.tree.FieldNode) raw;
            if (name.equals(field.name) && desc.equals(field.desc)) return true;
        }
        return false;
    }

    private static MethodNode getter(String name, String field, String desc) {
        MethodNode method = new MethodNode(ACC_PUBLIC | ACC_FINAL | ACC_SYNTHETIC, name, "()" + desc, null, null);
        method.instructions.add(new VarInsnNode(ALOAD, 0));
        method.instructions.add(new FieldInsnNode(GETFIELD, INFO, field, desc));
        method.instructions.add(new InsnNode(ARETURN));
        return method;
    }

    private static AbstractInsnNode step(AbstractInsnNode n, int count) {
        for (int i = 0; i < Math.abs(count) && n != null; i++) {
            do { n = count < 0 ? n.getPrevious() : n.getNext(); } while (n != null && n.getOpcode() < 0);
        }
        return n;
    }

    // The setup method assigns a fresh, private List before collecting roots.
    // Only replace the no-argument factory for that particular field.
    private static void storage(MethodNode method) {
        for (AbstractInsnNode n : method.instructions.toArray()) {
            if (n.getOpcode() != INVOKESTATIC) continue;
            MethodInsnNode call = (MethodInsnNode) n;
            if (!"com/google/common/collect/Lists".equals(call.owner) || !"newArrayList".equals(call.name)
                    || !"()Ljava/util/ArrayList;".equals(call.desc)) continue;
            AbstractInsnNode next = step(n, 1);
            if (next == null || next.getOpcode() != PUTFIELD) continue;
            FieldInsnNode field = (FieldInsnNode) next;
            if (!GLOBAL.equals(field.owner) || !"field_72755_R".equals(field.name) || !LIST.equals(field.desc))
                continue;
            method.instructions.insertBefore(call, new InsnNode(DUP));
            method.instructions.insertBefore(call, new FieldInsnNode(GETFIELD, GLOBAL, field.name, LIST));
            method.instructions.set(call, new MethodInsnNode(INVOKESTATIC, SEARCH, "storage",
                    "(" + LIST + ")" + LIST, false));
            return;
        }
    }

    static void search(MethodNode method, boolean recycle) {
        if (!"func_174970_a".equals(method.name)
                || !("(Lnet/minecraft/entity/Entity;D" + CAMERA + "IZ)V").equals(method.desc)) return;
        MethodInsnNode loop = null;
        int origin = -1, smart = -1;
        for (AbstractInsnNode n : method.instructions.toArray()) {
            if (!(n instanceof MethodInsnNode)) continue;
            MethodInsnNode call = (MethodInsnNode) n;
            if ("java/util/Queue".equals(call.owner) && "isEmpty".equals(call.name)) {
                if (loop != null) return;
                loop = call;
            }
            if (GLOBAL.equals(call.owner) && "func_181562_a".equals(call.name)
                    && ("(" + POS + SECTION + FACING + ")" + SECTION).equals(call.desc)) {
                AbstractInsnNode anchor = step(n, -3), flag = step(n, 2);
                if (anchor == null || anchor.getOpcode() != ALOAD || flag == null || flag.getOpcode() != ILOAD) return;
                origin = ((VarInsnNode) anchor).var;
                smart = ((VarInsnNode) flag).var;
            }
        }
        if (loop == null || origin < 0 || smart < 0 || step(loop, 1).getOpcode() != IFNE) return;
        InsnList code = new InsnList();
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new FieldInsnNode(GETFIELD, GLOBAL, "field_72755_R", LIST));
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new FieldInsnNode(GETFIELD, GLOBAL, "field_175008_n", VIEW));
        code.add(new VarInsnNode(ALOAD, origin));
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new FieldInsnNode(GETFIELD, GLOBAL, "field_72739_F", "I"));
        code.add(new VarInsnNode(ALOAD, 4));
        code.add(new VarInsnNode(ILOAD, 5));
        code.add(new VarInsnNode(ILOAD, smart));
        code.add(new MethodInsnNode(INVOKESTATIC, SEARCH, "drained",
                "(Ljava/util/Queue;" + LIST + VIEW + POS + "I" + CAMERA + "IZ)Z", false));
        method.instructions.insertBefore(loop, code);
        method.instructions.remove(loop);
        if (recycle && !Boolean.getBoolean("nativeterrain.noPositionCache")) {
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (n.getOpcode() != INVOKEVIRTUAL) continue;
                MethodInsnNode move = (MethodInsnNode) n;
                if ("net/minecraft/client/renderer/ViewFrustum".equals(move.owner)
                        && "func_178163_a".equals(move.name) && "(DD)V".equals(move.desc))
                    method.instructions.set(move, new MethodInsnNode(INVOKESTATIC, SEARCH, "reposition",
                            "(" + VIEW + "DD)V", false));
            }
        }
        if (recycle && !Boolean.getBoolean("nativeterrain.freshLists")) storage(method);
        if (recycle && !Boolean.getBoolean("nativeterrain.noRebuildCache")) updates(method);
        method.instructions.insert(new MethodInsnNode(INVOKESTATIC, SEARCH, "begin", "()V", false));
        for (AbstractInsnNode n : method.instructions.toArray())
            if (n.getOpcode() == RETURN)
                method.instructions.insertBefore(n, new MethodInsnNode(INVOKESTATIC, SEARCH, "end", "()V", false));
    }

    // Match the section iterator following the exact handover of the
    // previous rebuild set. Preserve queue clearing and scheduling order.
    private static void updates(MethodNode method) {
        int[] pattern = {ALOAD, GETFIELD, ASTORE, ALOAD, INVOKESTATIC, PUTFIELD, ALOAD, GETFIELD, INVOKEINTERFACE};
        for (AbstractInsnNode n : method.instructions.toArray()) {
            if (n.getOpcode() != INVOKEINTERFACE || !"iterator".equals(((MethodInsnNode) n).name)) continue;
            AbstractInsnNode first = step(n, 1-pattern.length);
            if (first == null) continue;
            if (!matches(first, pattern) || local(first, ALOAD) != 0
                    || local(step(first, 3), ALOAD) != 0 || local(step(first, 6), ALOAD) != 0) continue;
            int pending = local(step(first, 2), ASTORE);
            AbstractInsnNode slot = step(n, 1);
            if (!matches(slot, ASTORE, ALOAD, INVOKEINTERFACE, IFEQ, ALOAD, INVOKEINTERFACE,
                    CHECKCAST, ASTORE, ALOAD, GETFIELD, ASTORE, ALOAD, INVOKEVIRTUAL, IFNE,
                    ALOAD, ALOAD, INVOKEINTERFACE, IFEQ)
                    || local(step(slot, 14), ALOAD) != pending
                    || !"func_178569_m".equals(((MethodInsnNode) step(slot, 12)).name)
                    || !"contains".equals(((MethodInsnNode) step(slot, 16)).name)) continue;
            FieldInsnNode old = (FieldInsnNode) step(first, 1);
            FieldInsnNode next = (FieldInsnNode) step(first, 5);
            FieldInsnNode list = (FieldInsnNode) step(first, 7);
            if (!GLOBAL.equals(old.owner) || !GLOBAL.equals(next.owner) || !GLOBAL.equals(list.owner)
                    || !"field_175009_l".equals(old.name) || !old.name.equals(next.name)
                    || !"field_72755_R".equals(list.name) || !LIST.equals(list.desc)
                    || !"Ljava/util/Set;".equals(old.desc) || !old.desc.equals(next.desc)
                    || !"newLinkedHashSet".equals(((MethodInsnNode) step(first, 4)).name)) continue;
            InsnList filter = new InsnList();
            filter.add(new VarInsnNode(ALOAD, pending));
            filter.add(new MethodInsnNode(INVOKESTATIC, SEARCH, "rebuilds",
                    "(" + LIST + "Ljava/util/Set;)" + LIST, false));
            method.instructions.insertBefore(n, filter);
            return;
        }
    }

    private static boolean matches(AbstractInsnNode first, int... opcodes) {
        for (int opcode : opcodes) {
            if (first == null || first.getOpcode() != opcode) return false;
            first = step(first, 1);
        }
        return true;
    }

    // The shortcut relies on an ordinary field getter and a single setter.
    // Any other writer after construction leaves the scan intact.
    @SuppressWarnings("unchecked")
    private static void trackUpdates(ClassNode type) {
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
                        && "()Z".equals(method.desc) && local(step(n, -1), ALOAD) == 0
                        && step(n, -2) == null && matches(step(n, 1), IRETURN)) readsFlag = true;
                if (n.getOpcode() != PUTFIELD) continue;
                if (store != null || !"func_178575_a".equals(method.name) || !"(Z)V".equals(method.desc)
                        || local(step(n, -2), ALOAD) != 0 || local(step(n, -1), ILOAD) != 1
                        || step(n, -3) != null || !matches(step(n, 1), RETURN)) return;
                store = n;
                setter = method;
            }
        }
        if (!readsFlag || store == null) return;
        type.interfaces.add("terrain/client/SectionStamp$Updates");
        InsnList signal = new InsnList();
        signal.add(new VarInsnNode(ILOAD, 1));
        signal.add(new MethodInsnNode(INVOKESTATIC, SEARCH, "updateFlag", "(Z)V", false));
        setter.instructions.insert(store, signal);
    }

    private static MethodInsnNode call(String name, String descriptor) {
        return new MethodInsnNode(INVOKESTATIC, CACHE, name, descriptor, false);
    }

    // Only replace the exact compare-and-store operation. The original code
    // continues to handle standalone chunks, other renderers and startup.
    @SuppressWarnings("unchecked")
    static void stamps(ClassNode type) {
        String api = "terrain/client/SectionStamp";
        if (type.interfaces.contains(api)) return;
        MethodNode mark = null;
        int[] shape = {ALOAD, GETFIELD, ILOAD, IF_ICMPNE, ICONST_0, IRETURN,
                ALOAD, ILOAD, PUTFIELD, ICONST_1, IRETURN};
        for (Object raw : type.methods) {
            MethodNode m = (MethodNode) raw;
            if (!"func_178577_a".equals(m.name) || !"(I)Z".equals(m.desc)) continue;
            int index = 0;
            for (AbstractInsnNode n : m.instructions.toArray()) {
                if (n.getOpcode() < 0) continue;
                if (index == shape.length || shape[index++] != n.getOpcode()) return;
                if (n instanceof FieldInsnNode) {
                    FieldInsnNode field = (FieldInsnNode) n;
                    if (!type.name.equals(field.owner) || !"field_178595_m".equals(field.name)
                            || !"I".equals(field.desc)) return;
                }
            }
            if (index != shape.length) return;
            mark = m;
        }
        if (mark == null) return;
        if (!Boolean.getBoolean("nativeterrain.noRebuildCache")) trackUpdates(type);
        type.interfaces.add(api);
        type.fields.add(new FieldNode(ACC_PRIVATE | ACC_SYNTHETIC, "nt$stamps", "[I", null, null));
        type.fields.add(new FieldNode(ACC_PRIVATE | ACC_SYNTHETIC, "nt$slot", "I", null, null));
        MethodNode slot = new MethodNode(ACC_PUBLIC | ACC_FINAL | ACC_SYNTHETIC, "nt$slot", "()I", null, null);
        readField(slot.instructions, type, "nt$slot", "I");
        slot.instructions.add(new InsnNode(IRETURN));
        type.methods.add(slot);
        MethodNode attach = new MethodNode(ACC_PUBLIC | ACC_FINAL | ACC_SYNTHETIC, "nt$attach",
                "([II)V", null, null);
        InsnList init = attach.instructions;
        init.add(new VarInsnNode(ALOAD, 1));
        init.add(new VarInsnNode(ILOAD, 2));
        readField(init, type, "nt$stamps", "[I");
        readField(init, type, "nt$slot", "I");
        readField(init, type, "field_178595_m", "I");
        init.add(new MethodInsnNode(INVOKESTATIC, SEARCH, "previous", "([III)I", false));
        init.add(new InsnNode(IASTORE));
        init.add(new VarInsnNode(ALOAD, 0));
        init.add(new VarInsnNode(ALOAD, 1));
        init.add(new FieldInsnNode(PUTFIELD, type.name, "nt$stamps", "[I"));
        init.add(new VarInsnNode(ALOAD, 0));
        init.add(new VarInsnNode(ILOAD, 2));
        init.add(new FieldInsnNode(PUTFIELD, type.name, "nt$slot", "I"));
        init.add(new InsnNode(RETURN));
        type.methods.add(attach);

        InsnList fast = new InsnList();
        LabelNode original = new LabelNode();
        readField(fast, type, "nt$stamps", "[I");
        fast.add(new JumpInsnNode(IFNULL, original));
        readField(fast, type, "nt$stamps", "[I");
        readField(fast, type, "nt$slot", "I");
        fast.add(new VarInsnNode(ILOAD, 1));
        fast.add(new MethodInsnNode(INVOKESTATIC, SEARCH, "mark", "([III)Z", false));
        fast.add(new InsnNode(IRETURN));
        fast.add(original);
        fast.add(new FrameNode(F_SAME, 0, null, 0, null));
        mark.instructions.insert(fast);
    }

    private static void readField(InsnList code, ClassNode type, String name, String desc) {
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new FieldInsnNode(GETFIELD, type.name, name, desc));
    }

    // Only match the stock pair of loops adding chunk coordinates to the
    // active set. Keep their original bounds, order and every other tick
    // operation. An already covered square can use the empty range [1,-1].
    static boolean centers(ClassNode type) {
        if (!"net/minecraft/world/World".equals(type.name)) return false;
        for (Object o : type.methods) {
            MethodNode method = (MethodNode) o;
            if (!"func_72903_x".equals(method.name) || !"()V".equals(method.desc)) continue;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (n.getOpcode() != INVOKEVIRTUAL || !"func_152379_p".equals(((MethodInsnNode) n).name)
                        || !"()I".equals(((MethodInsnNode) n).desc) || local(step(n, -2), ISTORE) != 4
                        || local(step(n, -8), ISTORE) != 3 || local(step(n, 1), ISTORE) != 5) continue;
                int[] loop = {ISTORE, ILOAD, INEG, ISTORE, ILOAD, ILOAD, IF_ICMPGT, ILOAD, INEG, ISTORE,
                        ILOAD, ILOAD, IF_ICMPGT, ALOAD, GETFIELD, NEW, DUP, ILOAD, ILOAD, IADD, ILOAD, ILOAD,
                        IADD, INVOKESPECIAL, INVOKEINTERFACE, POP, IINC, GOTO, IINC, GOTO, IINC};
                AbstractInsnNode current = n;
                for (int opcode : loop) {
                    current = step(current, 1);
                    if (current == null || current.getOpcode() != opcode) return false;
                }
                FieldInsnNode set = (FieldInsnNode) step(n, 15);
                if (!"field_72993_I".equals(set.name) || !"Ljava/util/Set;".equals(set.desc)
                        || !"net/minecraft/world/ChunkCoordIntPair".equals(((TypeInsnNode) step(n, 16)).desc)
                        || !"add".equals(((MethodInsnNode) step(n, 25)).name)
                        || local(step(n, 19), ILOAD) != 3 || local(step(n, 22), ILOAD) != 4
                        || ((IincInsnNode) current).var != 1) return false;
                InsnList filter = new InsnList();
                filter.add(new VarInsnNode(ALOAD, 0));
                readField(filter, type, set.name, set.desc);
                filter.add(new VarInsnNode(ILOAD, 1));
                filter.add(new VarInsnNode(ILOAD, 3));
                filter.add(new VarInsnNode(ILOAD, 4));
                filter.add(new MethodInsnNode(INVOKESTATIC, "terrain/vulkan/Vulkan", "clientRadius",
                        "(ILnet/minecraft/world/World;Ljava/util/Set;III)I", false));
                method.instructions.insert(n, filter);
                return true;
            }
        }
        return false;
    }

    static boolean occupancy(ClassNode type) {
        if (!"net/minecraft/util/ClassInheritanceMultiMap".equals(type.name)) return false;
        String owner = "terrain/client/SectionOccupancy";
        for (Object item : type.methods) {
            MethodNode method = (MethodNode) item;
            if (!"add".equals(method.name) || !"(Ljava/lang/Object;)Z".equals(method.desc)) continue;
            AbstractInsnNode exit = null;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (n instanceof MethodInsnNode && owner.equals(((MethodInsnNode) n).owner)) return false;
                if (n.getOpcode() != IRETURN) continue;
                if (exit != null) return false;
                exit = n;
            }
            if (exit == null) return false;
            InsnList notify = new InsnList();
            notify.add(new VarInsnNode(ALOAD, 0));
            notify.add(new MethodInsnNode(INVOKESTATIC, owner, "added", "(Ljava/util/Collection;)V", false));
            method.instructions.insertBefore(exit, notify);
            return true;
        }
        return false;
    }

    static int compiled(MethodNode method) {
        int changes = 0;
        for (AbstractInsnNode n : method.instructions.toArray()) {
            if (n.getOpcode() == PUTFIELD && "field_178590_b".equals(((FieldInsnNode) n).name)) {
                method.instructions.insert(n, call("changed", "(" + SECTION + ")V"));
                method.instructions.insert(n, new VarInsnNode(ALOAD, 0));
                changes++;
            }
        }
        return changes;
    }

    static void camera(MethodNode method) {
        String pos = "Lnet/minecraft/util/BlockPos;";
        String set = "Ljava/util/Set;";
        String cache = "terrain/client/CameraFaces";
        if (!"func_174978_c".equals(method.name) || !("(" + pos + ")" + set).equals(method.desc)) return;
        AbstractInsnNode exit = null;
        for (AbstractInsnNode n : method.instructions.toArray()) {
            if (n.getOpcode() == ARETURN) {
                if (exit != null) return;
                exit = n;
            }
        }
        if (exit == null) return;
        InsnList save = cameraArguments();
        save.add(new MethodInsnNode(INVOKESTATIC, cache, "remember", "(" + set + WORLD + pos + ")" + set, false));
        method.instructions.insertBefore(exit, save);

        InsnList read = cameraArguments();
        LabelNode miss = new LabelNode();
        read.add(new MethodInsnNode(INVOKESTATIC, cache, "lookup", "(" + WORLD + pos + ")" + set, false));
        read.add(new InsnNode(DUP));
        read.add(new JumpInsnNode(IFNULL, miss));
        read.add(new InsnNode(ARETURN));
        read.add(miss);
        read.add(new FrameNode(F_SAME1, 0, null, 1, new Object[] {"java/util/Set"}));
        read.add(new InsnNode(POP));
        method.instructions.insert(read);
    }

    private static InsnList cameraArguments() {
        InsnList args = new InsnList();
        args.add(new VarInsnNode(ALOAD, 0));
        args.add(new FieldInsnNode(GETFIELD, GLOBAL, "field_72769_h", WORLD));
        args.add(new VarInsnNode(ALOAD, 1));
        return args;
    }

    static void filter(MethodNode method) {
        boolean layer = "func_174977_a".equals(method.name) && method.desc.startsWith("(" + LAYER);
        boolean entity = "func_180446_a".equals(method.name);
        if (!layer && !entity) return;
        List<FieldInsnNode> reads = new ArrayList<>();
        boolean filtering = entity;
        for (AbstractInsnNode n : method.instructions.toArray()) {
            if (n instanceof LdcInsnNode && "filterempty".equals(((LdcInsnNode) n).cst)) filtering = true;
            if (!filtering || n.getOpcode() != GETFIELD) continue;
            FieldInsnNode field = (FieldInsnNode) n;
            if (GLOBAL.equals(field.owner) && "field_72755_R".equals(field.name) && LIST.equals(field.desc))
                reads.add(field);
        }
        if (layer && reads.size() == 3 && follows(reads, "size", "size", "get")) {
            // Leave the translucency re-sort scan alone: it tests layer-started, not layer-empty.
            // Forge can remap locals, even in a stock game. Match the count
            // initialization and increment, loop index and limit by data flow.
            AbstractInsnNode bound = reads.get(1).getNext();
            int accepted = local(step(bound, -24), ISTORE);
            int end = local(step(bound, 1), ISTORE);
            int index = local(step(bound, 9), ISTORE);
            AbstractInsnNode increment = step(bound, 25);
            if (increment != null && increment.getOpcode() == GOTO) increment = step(increment, 1);
            if (accepted >= 6 && end >= 6 && index >= 6 && accepted != index && accepted != end && index != end
                    && step(bound, -25) != null && step(bound, -25).getOpcode() == ICONST_0
                    && local(step(bound, 10), ILOAD) == index && local(step(bound, 11), ILOAD) == end
                    && local(step(reads.get(2), 1), ILOAD) == index && increment instanceof IincInsnNode
                    && ((IincInsnNode) increment).var == accepted && ((IincInsnNode) increment).incr == 1) {
                String container = "Lnet/minecraft/client/renderer/ChunkRenderContainer;";
                InsnList bulk = new InsnList();
                bulk.add(new InsnNode(DUP));
                bulk.add(new VarInsnNode(ALOAD, 0));
                bulk.add(new FieldInsnNode(GETFIELD, GLOBAL, "field_174996_N", container));
                bulk.add(new VarInsnNode(ALOAD, 1));
                bulk.add(call("enqueue", "(I" + container + LAYER + ")I"));
                bulk.add(new InsnNode(DUP));
                bulk.add(new VarInsnNode(ISTORE, accepted));
                bulk.add(new InsnNode(ISUB));
                method.instructions.insert(bound, bulk);
            }
            for (int i = 0; i < 2; i++) {
                InsnList hook = new InsnList();
                hook.add(new VarInsnNode(ALOAD, 1));
                hook.add(call("select", "(" + LIST + LAYER + ")" + LIST));
                method.instructions.insert(reads.get(i), hook);
            }
            method.instructions.insert(reads.get(2), call("selected", "(" + LIST + ")" + LIST));
        } else if (entity && reads.size() == 2 && follows(reads, "iterator", "iterator")) {
            InsnList hook = new InsnList();
            hook.add(new VarInsnNode(ALOAD, 0));
            hook.add(new FieldInsnNode(GETFIELD, GLOBAL, "field_72769_h", WORLD));
            hook.add(call("entities", "(" + LIST + WORLD + ")" + LIST));
            method.instructions.insert(reads.get(0), hook);
            method.instructions.insert(reads.get(1), call("tiles", "(" + LIST + ")" + LIST));
        }
    }

    private static int local(AbstractInsnNode node, int opcode) {
        return node instanceof VarInsnNode && node.getOpcode() == opcode ? ((VarInsnNode) node).var : -1;
    }

    private static boolean follows(List<FieldInsnNode> reads, String... calls) {
        for (int i = 0; i < calls.length; i++) {
            AbstractInsnNode n = reads.get(i).getNext();
            if ("get".equals(calls[i]) && n.getOpcode() == ILOAD) n = n.getNext();
            if (!(n instanceof MethodInsnNode) || !calls[i].equals(((MethodInsnNode) n).name)) return false;
        }
        return true;
    }
}
