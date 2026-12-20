package terrain.launch;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Adds a 32-slot mirror array to net.minecraft.entity.DataWatcher, updated
 * under the existing write lock with volatile publication, so render-thread
 * reads through func_75691_i bypass ReentrantReadWriteLock and HashMap lookup.
 */
final class WatcherHooks implements Opcodes {
    private static final String WATCHER = "net/minecraft/entity/DataWatcher";
    private static final String WATCHABLE = WATCHER + "$WatchableObject";
    private static final String WATCHABLE_DESC = "L" + WATCHABLE + ";";
    private static final String ARRAY_DESC = "[" + WATCHABLE_DESC;
    private static final String MIRROR = "terrain$mirror";
    private static final String STAMP = "terrain$stamp";
    private static final String MIRROR_PUT = "terrain$mirrorPut";
    private static final String LOCKED_GET = "terrain$getLocked";
    private static final String VULKAN = "terrain/vulkan/Vulkan";

    private WatcherHooks() {}

    @SuppressWarnings("unchecked")
    static boolean patch(ClassNode type) {
        if (!WATCHER.equals(type.name)) return false;
        for (Object raw : type.fields) {
            if (MIRROR.equals(((FieldNode) raw).name)) return false;
        }

        MethodNode init = null, addObj = null, addByType = null, updateObj = null, updateList = null, getObj = null;
        for (Object raw : type.methods) {
            MethodNode m = (MethodNode) raw;
            if ("<init>".equals(m.name) && "(Lnet/minecraft/entity/Entity;)V".equals(m.desc)) init = m;
            else if ("func_75682_a".equals(m.name) && "(ILjava/lang/Object;)V".equals(m.desc)) addObj = m;
            else if ("func_82709_a".equals(m.name) && "(II)V".equals(m.desc)) addByType = m;
            else if ("func_75692_b".equals(m.name) && "(ILjava/lang/Object;)V".equals(m.desc)) updateObj = m;
            else if ("func_75687_a".equals(m.name) && "(Ljava/util/List;)V".equals(m.desc)) updateList = m;
            else if ("func_75691_i".equals(m.name) && ("(I)" + WATCHABLE_DESC).equals(m.desc)) getObj = m;
        }
        if (init == null || addObj == null || addByType == null || updateObj == null
                || updateList == null || getObj == null) return false;

        AbstractInsnNode superCall = findSuperInit(init);
        AbstractInsnNode addObjPut = findMapPutPop(addObj);
        int addObjVar = findWatchableLocal(addObj);
        AbstractInsnNode addByTypePut = findMapPutPop(addByType);
        int addByTypeVar = findWatchableLocal(addByType);
        AbstractInsnNode updateObjSet = findSetObjectCall(updateObj);
        AbstractInsnNode updateListSet = findSetObjectCall(updateList);
        if (superCall == null || addObjPut == null || addObjVar < 0
                || addByTypePut == null || addByTypeVar < 0
                || updateObjSet == null || updateListSet == null) return false;

        type.fields.add(new FieldNode(ACC_PRIVATE | ACC_FINAL | ACC_SYNTHETIC, MIRROR, ARRAY_DESC, null, null));
        type.fields.add(new FieldNode(ACC_PRIVATE | ACC_VOLATILE | ACC_SYNTHETIC, STAMP, "I", null, null));

        // Initialize 32-slot mirror array in constructor.
        InsnList initMirror = new InsnList();
        initMirror.add(new VarInsnNode(ALOAD, 0));
        initMirror.add(new IntInsnNode(BIPUSH, 32));
        initMirror.add(new TypeInsnNode(ANEWARRAY, WATCHABLE));
        initMirror.add(new FieldInsnNode(PUTFIELD, WATCHER, MIRROR, ARRAY_DESC));
        init.instructions.insert(superCall, initMirror);

        // Mirror updates under write lock in addObject and addObjectByDataType.
        insertMirrorPut(addObj, addObjPut, addObjVar);
        insertMirrorPut(addByType, addByTypePut, addByTypeVar);

        // Volatile release fence after mutating WatchableObject value.
        insertStampBump(updateObj, updateObjSet);
        insertStampBump(updateList, updateListSet);

        // Helper: private void terrain$mirrorPut(int id, WatchableObject obj)
        MethodNode putHelper = new MethodNode(ACC_PRIVATE | ACC_SYNTHETIC, MIRROR_PUT,
                "(I" + WATCHABLE_DESC + ")V", null, null);
        LabelNode putDone = new LabelNode();
        InsnList putCode = putHelper.instructions;
        putCode.add(new VarInsnNode(ILOAD, 1));
        putCode.add(new IntInsnNode(BIPUSH, -32));
        putCode.add(new InsnNode(IAND));
        putCode.add(new JumpInsnNode(IFNE, putDone));
        putCode.add(new VarInsnNode(ALOAD, 0));
        putCode.add(new FieldInsnNode(GETFIELD, WATCHER, MIRROR, ARRAY_DESC));
        putCode.add(new VarInsnNode(ILOAD, 1));
        putCode.add(new VarInsnNode(ALOAD, 2));
        putCode.add(new InsnNode(AASTORE));
        putCode.add(new VarInsnNode(ALOAD, 0));
        putCode.add(new InsnNode(DUP));
        putCode.add(new FieldInsnNode(GETFIELD, WATCHER, STAMP, "I"));
        putCode.add(new InsnNode(ICONST_1));
        putCode.add(new InsnNode(IADD));
        putCode.add(new FieldInsnNode(PUTFIELD, WATCHER, STAMP, "I"));
        putCode.add(putDone);
        putCode.add(new FrameNode(F_SAME, 0, null, 0, null));
        putCode.add(new InsnNode(RETURN));
        type.methods.add(putHelper);

        // Rename original locked lookup and install lock-free render-thread wrapper.
        getObj.name = LOCKED_GET;
        MethodNode fastGet = new MethodNode(ACC_PRIVATE, "func_75691_i", "(I)" + WATCHABLE_DESC, null, null);
        LabelNode auditPath = new LabelNode();
        LabelNode fallback = new LabelNode();
        InsnList getCode = fastGet.instructions;
        getCode.add(new VarInsnNode(ILOAD, 1));
        getCode.add(new IntInsnNode(BIPUSH, -32));
        getCode.add(new InsnNode(IAND));
        getCode.add(new JumpInsnNode(IFNE, fallback));
        getCode.add(new MethodInsnNode(INVOKESTATIC, VULKAN, "active", "()Z", false));
        getCode.add(new JumpInsnNode(IFEQ, fallback));
        // Volatile acquire load establishes happens-before with writer stamp bumps.
        getCode.add(new VarInsnNode(ALOAD, 0));
        getCode.add(new FieldInsnNode(GETFIELD, WATCHER, STAMP, "I"));
        getCode.add(new InsnNode(POP));
        getCode.add(new VarInsnNode(ALOAD, 0));
        getCode.add(new FieldInsnNode(GETFIELD, WATCHER, MIRROR, ARRAY_DESC));
        getCode.add(new VarInsnNode(ILOAD, 1));
        getCode.add(new InsnNode(AALOAD));
        getCode.add(new VarInsnNode(ASTORE, 2));
        getCode.add(new MethodInsnNode(INVOKESTATIC, VULKAN, "audit", "()Z", false));
        getCode.add(new JumpInsnNode(IFNE, auditPath));
        getCode.add(new VarInsnNode(ALOAD, 2));
        getCode.add(new JumpInsnNode(IFNULL, fallback));
        getCode.add(new VarInsnNode(ALOAD, 2));
        getCode.add(new InsnNode(ARETURN));

        getCode.add(auditPath);
        getCode.add(new FrameNode(F_FULL, 3, new Object[]{WATCHER, INTEGER, WATCHABLE}, 0, new Object[0]));
        getCode.add(new VarInsnNode(ALOAD, 0));
        getCode.add(new VarInsnNode(ILOAD, 1));
        getCode.add(new MethodInsnNode(INVOKESPECIAL, WATCHER, LOCKED_GET, "(I)" + WATCHABLE_DESC, false));
        getCode.add(new VarInsnNode(ASTORE, 3));
        getCode.add(new VarInsnNode(ALOAD, 2));
        getCode.add(new VarInsnNode(ALOAD, 3));
        getCode.add(new VarInsnNode(ILOAD, 1));
        getCode.add(new MethodInsnNode(INVOKESTATIC, VULKAN, "auditWatcher",
                "(Ljava/lang/Object;Ljava/lang/Object;I)V", false));
        getCode.add(new VarInsnNode(ALOAD, 3));
        getCode.add(new InsnNode(ARETURN));

        getCode.add(fallback);
        getCode.add(new FrameNode(F_FULL, 2, new Object[]{WATCHER, INTEGER}, 0, new Object[0]));
        getCode.add(new VarInsnNode(ALOAD, 0));
        getCode.add(new VarInsnNode(ILOAD, 1));
        getCode.add(new MethodInsnNode(INVOKESPECIAL, WATCHER, LOCKED_GET, "(I)" + WATCHABLE_DESC, false));
        getCode.add(new InsnNode(ARETURN));
        type.methods.add(fastGet);
        return true;
    }

    private static AbstractInsnNode findSuperInit(MethodNode init) {
        for (AbstractInsnNode n = init.instructions.getFirst(); n != null; n = n.getNext()) {
            if (n.getOpcode() == INVOKESPECIAL) {
                MethodInsnNode m = (MethodInsnNode) n;
                if ("java/lang/Object".equals(m.owner) && "<init>".equals(m.name) && "()V".equals(m.desc)) return n;
            }
        }
        return null;
    }

    private static AbstractInsnNode findMapPutPop(MethodNode method) {
        for (AbstractInsnNode n = method.instructions.getFirst(); n != null; n = n.getNext()) {
            if (n.getOpcode() == INVOKEINTERFACE) {
                MethodInsnNode m = (MethodInsnNode) n;
                if ("java/util/Map".equals(m.owner) && "put".equals(m.name)
                        && "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;".equals(m.desc)) {
                    AbstractInsnNode next = n.getNext();
                    while (next != null && next.getOpcode() < 0) next = next.getNext();
                    if (next != null && next.getOpcode() == POP) return next;
                }
            }
        }
        return null;
    }

    private static int findWatchableLocal(MethodNode method) {
        for (AbstractInsnNode n = method.instructions.getFirst(); n != null; n = n.getNext()) {
            if (n.getOpcode() == INVOKESPECIAL) {
                MethodInsnNode m = (MethodInsnNode) n;
                if (WATCHABLE.equals(m.owner) && "<init>".equals(m.name) && "(IILjava/lang/Object;)V".equals(m.desc)) {
                    AbstractInsnNode next = n.getNext();
                    while (next != null && next.getOpcode() < 0) next = next.getNext();
                    if (next != null && next.getOpcode() == ASTORE) return ((VarInsnNode) next).var;
                }
            }
        }
        return -1;
    }

    private static AbstractInsnNode findSetObjectCall(MethodNode method) {
        for (AbstractInsnNode n = method.instructions.getFirst(); n != null; n = n.getNext()) {
            if (n.getOpcode() == INVOKEVIRTUAL) {
                MethodInsnNode m = (MethodInsnNode) n;
                if (WATCHABLE.equals(m.owner) && "func_75673_a".equals(m.name)
                        && "(Ljava/lang/Object;)V".equals(m.desc)) return n;
            }
        }
        return null;
    }

    private static void insertMirrorPut(MethodNode method, AbstractInsnNode after, int watchableSlot) {
        InsnList code = new InsnList();
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new VarInsnNode(ILOAD, 1));
        code.add(new VarInsnNode(ALOAD, watchableSlot));
        code.add(new MethodInsnNode(INVOKESPECIAL, WATCHER, MIRROR_PUT, "(I" + WATCHABLE_DESC + ")V", false));
        method.instructions.insert(after, code);
    }

    private static void insertStampBump(MethodNode method, AbstractInsnNode after) {
        InsnList code = new InsnList();
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new InsnNode(DUP));
        code.add(new FieldInsnNode(GETFIELD, WATCHER, STAMP, "I"));
        code.add(new InsnNode(ICONST_1));
        code.add(new InsnNode(IADD));
        code.add(new FieldInsnNode(PUTFIELD, WATCHER, STAMP, "I"));
        method.instructions.insert(after, code);
    }
}
