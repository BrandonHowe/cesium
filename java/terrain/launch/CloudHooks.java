package terrain.launch;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Validate the two nested tile loops and insert a cache check after their color mask. */
final class CloudHooks implements Opcodes {
    private static final String RENDER = "net/minecraft/client/renderer/";
    private static final String BATCH = "terrain/client/CloudBatch";
    private CloudHooks() {}

    private static AbstractInsnNode prev(AbstractInsnNode n) {
        do n = n.getPrevious(); while (n != null && n.getOpcode() < 0);
        return n;
    }

    static void patch(MethodNode method) {
        if (!"func_180445_c".equals(method.name) || !"(FI)V".equals(method.desc)) return;
        VarInsnNode first = null;
        JumpInsnNode exit = null;
        MethodInsnNode begin = null, draw = null;
        int loops = 0, values = 0;
        for (AbstractInsnNode n : method.instructions.toArray()) {
            if (n.getOpcode() == FSTORE) {
                int slot = ((VarInsnNode) n).var;
                if (slot == 14 || slot >= 18 && slot <= 20 || slot >= 31 && slot <= 34) values |= 1 << (slot - 14);
            }
            if (n.getOpcode() == ISTORE && ((VarInsnNode) n).var == 39) {
                if (first != null || !(prev(n) instanceof IntInsnNode) || ((IntInsnNode) prev(n)).operand != -3) return;
                first = (VarInsnNode) n;
            }
            if (n.getOpcode() == IF_ICMPGT && prev(n).getOpcode() == ICONST_4) {
                AbstractInsnNode counter = prev(prev(n));
                if (!(counter instanceof VarInsnNode) || ((VarInsnNode) counter).var != 39 + loops) return;
                if (loops++ == 0) exit = (JumpInsnNode) n;
            }
            if (n.getOpcode() != INVOKEVIRTUAL) continue;
            MethodInsnNode call = (MethodInsnNode) n;
            if ((RENDER + "WorldRenderer").equals(call.owner) && "func_181668_a".equals(call.name)
                    && ("(IL" + RENDER + "vertex/VertexFormat;)V").equals(call.desc)) {
                if (begin != null) return;
                begin = call;
            } else if ((RENDER + "Tessellator").equals(call.owner)
                    && "func_78381_a".equals(call.name) && "()V".equals(call.desc)) {
                if (draw != null) return;
                draw = call;
            }
        }
        if (Integer.bitCount(values) != 8 || first == null || loops != 2 || begin == null || draw == null) return;
        InsnList gate = new InsnList();
        for (int slot : new int[] {14, 18, 19, 20, 31, 32, 33, 34}) gate.add(new VarInsnNode(FLOAD, slot));
        gate.add(new MethodInsnNode(INVOKESTATIC, BATCH, "reuse", "(FFFFFFFF)Z", false));
        gate.add(new JumpInsnNode(IFNE, exit.label));
        method.instructions.insert(first, gate);
        method.instructions.set(begin, new MethodInsnNode(INVOKESTATIC, BATCH, "begin",
                "(L" + RENDER + "WorldRenderer;" + begin.desc.substring(1), false));
        method.instructions.set(draw, new MethodInsnNode(INVOKESTATIC, BATCH, "draw",
                "(L" + RENDER + "Tessellator;)V", false));
    }
}
