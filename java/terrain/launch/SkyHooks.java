package terrain.launch;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Repair Forge 2318's sky cache key without replacing its biome averaging. */
final class SkyHooks implements Opcodes {
    private static final String OWNER = "terrain/client/SkyBlend";
    private static final String KEY = "Lnet/minecraft/world/World;Lnet/minecraft/util/BlockPos;";
    private static final String BIOME = "net/minecraft/world/biome/BiomeGenBase";
    private SkyHooks() {}

    static boolean patch(ClassNode type) {
        for (Object obj : type.methods) {
            MethodNode method = (MethodNode) obj;
            if (!"getSkyBlendColour".equals(method.name) || !method.desc.equals("(" + KEY + ")I")) continue;
            MethodInsnNode lookup = null, save = null;
            FieldInsnNode ready = null, result = null;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (n instanceof MethodInsnNode && OWNER.equals(((MethodInsnNode) n).owner)) return false;
                if (!(n instanceof FieldInsnNode)) continue;
                FieldInsnNode field = (FieldInsnNode) n;
                if (!type.name.equals(field.owner)) continue;
                if (n.getOpcode() == GETSTATIC && "skyInit".equals(field.name)) ready = field;
                if (n.getOpcode() == PUTSTATIC && "skyRGBMultiplier".equals(field.name)) result = field;
                if (!"skyZ".equals(field.name) || !"I".equals(field.desc)) continue;
                AbstractInsnNode prior = n.getPrevious();
                if (!(prior instanceof MethodInsnNode) || prior.getOpcode() != INVOKEVIRTUAL) return false;
                MethodInsnNode getter = (MethodInsnNode) prior;
                if (!"net/minecraft/util/BlockPos".equals(getter.owner) || !"()I".equals(getter.desc)) return false;
                if (n.getOpcode() == GETSTATIC) lookup = getter;
                if (n.getOpcode() == PUTSTATIC) save = getter;
            }
            if (ready == null || result == null || save == null || lookup == null || save.name.equals(lookup.name))
                return false;
            // Forge tests Z, but writes Y to the same field. Reuse its actual
            // getter so the substitution works before and after SRG remapping.
            save.name = lookup.name;
            method.instructions.insert(ready, hook("valid", "(Z" + KEY + ")Z"));
            method.instructions.insert(result, hook("remember", "(" + KEY + ")V"));
            if (!Boolean.getBoolean("nativeterrain.noTemperature")) {
                for (AbstractInsnNode n : method.instructions.toArray()) {
                    if (n.getOpcode() != INVOKEVIRTUAL) continue;
                    MethodInsnNode call = (MethodInsnNode) n;
                    if (BIOME.equals(call.owner) && "func_180626_a".equals(call.name)
                            && "(Lnet/minecraft/util/BlockPos;)F".equals(call.desc))
                        method.instructions.set(call, new MethodInsnNode(INVOKESTATIC, OWNER, "temperature",
                                "(L" + BIOME + ";" + call.desc.substring(1), false));
                }
            }
            return true;
        }
        return false;
    }

    private static InsnList hook(String name, String descriptor) {
        InsnList code = new InsnList();
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new VarInsnNode(ALOAD, 1));
        code.add(new MethodInsnNode(INVOKESTATIC, OWNER, name, descriptor, false));
        return code;
    }
}
