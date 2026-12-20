package terrain.launch;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Replace only straight-line vertex chains from the stock particle and shadow methods. */
final class VertexHooks implements Opcodes {
    static final String WRITER = "net/minecraft/client/renderer/WorldRenderer";
    private static final String HELPER = "terrain/vulkan/Vertices";
    private static final String LAYOUT = HELPER + "$Layout";

    private VertexHooks() {}

    @SuppressWarnings("unchecked")
    static boolean patchWriter(ClassNode t) {
        if (t.interfaces.contains(LAYOUT)) return false;
        String[] fields = {"field_179004_l", "field_179005_m", "field_179002_n", "field_181678_g", "field_78939_q"};
        String types = "DDDIZ";
        MethodNode m = new MethodNode(ACC_PUBLIC | ACC_SYNTHETIC, "terrain$plain", "()Z", null, null);
        for (int i = 0; i < fields.length; ++i) {
            String desc = types.substring(i, i + 1);
            boolean found = false;
            for (Object value : t.fields) {
                FieldNode f = (FieldNode) value;
                if (fields[i].equals(f.name) && desc.equals(f.desc) && (f.access & ACC_STATIC) == 0) found = true;
            }
            if (!found) return false;
            m.instructions.add(new VarInsnNode(ALOAD, 0));
            m.instructions.add(new FieldInsnNode(GETFIELD, t.name, fields[i], desc));
        }
        m.instructions.add(new MethodInsnNode(INVOKESTATIC, HELPER, "plain", "(" + types + ")Z", false));
        m.instructions.add(new InsnNode(IRETURN));
        t.interfaces.add(LAYOUT);
        t.methods.add(m);
        return true;
    }

    static boolean fuse(String owner, MethodNode m) {
        boolean particle = "net/minecraft/client/particle/EntityFX".equals(owner) && "func_180434_a".equals(m.name);
        if (!particle && !("net/minecraft/client/renderer/entity/Render".equals(owner)
                && "func_180549_a".equals(m.name))) return false;
        String result = "L" + WRITER + ";";
        String[] chain = {"func_181662_b", "func_181673_a", "func_181666_a", "func_181671_a", "func_181675_d"};
        String[] sig = {"(DDD)" + result, "(DD)" + result, "(FFFF)" + result, "(II)" + result, "()V"};
        MethodInsnNode[] seq = new MethodInsnNode[chain.length];
        int index = 0;
        boolean changed = false;
        for (AbstractInsnNode n : m.instructions.toArray()) {
            int op = n.getOpcode();
            if (op == INVOKEVIRTUAL) {
                MethodInsnNode call = (MethodInsnNode) n;
                if (WRITER.equals(call.owner) && chain[index].equals(call.name) && sig[index].equals(call.desc)) {
                    seq[index++] = call;
                    if (!particle && index == 3) index++;
                    if (index == chain.length) {
                        String params = "(" + result + "DDDDDFFFF" + (particle ? "II" : "") + ")V";
                        m.instructions.set(call, new MethodInsnNode(INVOKESTATIC, HELPER,
                                particle ? "particle" : "shadow", params, false));
                        for (int i = 0; i < (particle ? 4 : 3); ++i) m.instructions.remove(seq[i]);
                        index = 0;
                        changed = true;
                    }
                    continue;
                }
            }
            if (op != FLOAD && op != DLOAD && op != ALOAD && op != ILOAD && op != F2D && op != D2F && op != GETFIELD
                    && op != FCONST_1 && !(n instanceof LineNumberNode)) index = 0;
        }
        return changed;
    }
}
