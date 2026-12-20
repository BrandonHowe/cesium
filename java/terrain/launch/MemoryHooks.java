package terrain.launch;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Route the collection request Minecraft makes on each world change through
 * a check for repeats. Only loadWorld and launchIntegratedServer change, and
 * only when each holds the single request the stock method has. The requests
 * in the out-of-memory handler and the shutdown path stay direct.
 */
final class MemoryHooks implements Opcodes {
    static final String TARGET = "terrain/client/WorldMemory";
    private static final String LOAD = "(Lnet/minecraft/client/multiplayer/WorldClient;Ljava/lang/String;)V";
    private static final String START = "(Ljava/lang/String;Ljava/lang/String;Lnet/minecraft/world/WorldSettings;)V";

    private MemoryHooks() {}

    static boolean patch(ClassNode type) {
        if (!"net/minecraft/client/Minecraft".equals(type.name)) return false;
        boolean changed = false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!("func_71353_a".equals(method.name) && LOAD.equals(method.desc))
                    && !("func_71371_a".equals(method.name) && START.equals(method.desc))) continue;
            MethodInsnNode request = null;
            int requests = 0;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (n.getOpcode() != INVOKESTATIC) continue;
                MethodInsnNode call = (MethodInsnNode) n;
                if ("java/lang/System".equals(call.owner) && "gc".equals(call.name) && "()V".equals(call.desc)) {
                    request = call;
                    requests++;
                }
            }
            if (requests != 1) continue;
            // loadWorld(null, ...) also runs on disconnect. Pass the argument
            // only to the opt-in G1 path so it can tell loads from unloads.
            if (LOAD.equals(method.desc) && Boolean.getBoolean("nativeterrain.g1WorldLoads")) {
                if ((method.access & ACC_STATIC) != 0) continue;
                method.instructions.insertBefore(request, new VarInsnNode(ALOAD, 1));
                request.desc = "(Ljava/lang/Object;)V";
            }
            request.owner = TARGET;
            request.name = "worldChanged";
            changed = true;
        }
        return changed;
    }
}
