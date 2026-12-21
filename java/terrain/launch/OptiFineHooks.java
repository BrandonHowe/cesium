package terrain.launch;

import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Replace OptiFine M5's hottest per-block and per-section reflective Forge
 * calls with direct bytecode invocations, eliminating Object[] varargs and
 * Boolean boxing allocations in Chunk Batcher threads and setupTerrain.
 */
final class OptiFineHooks implements Opcodes {
    private static final String REFLECTOR = "net/optifine/reflect/Reflector";
    private static final String REFLECTOR_METHOD = "Lnet/optifine/reflect/ReflectorMethod;";
    private static final String REFLECTOR_FIELD = "Lnet/optifine/reflect/ReflectorField;";
    private static final String REFLECTOR_FORGE = "net/optifine/reflect/ReflectorForge";
    private static final String CHUNK_UTILS = "net/optifine/util/ChunkUtils";
    private static final String DYNAMIC_LIGHTS_MAP = "net/optifine/DynamicLightsMap";
    private static final String DYNAMIC_LIGHT = "Lnet/optifine/DynamicLight;";
    private static final String RENDER_CHUNK = "net/minecraft/client/renderer/chunk/RenderChunk";
    private static final String BLOCK = "net/minecraft/block/Block";
    private static final String STATE = "net/minecraft/block/state/IBlockState";
    private static final String LAYER = "Lnet/minecraft/util/EnumWorldBlockLayer;";
    private static final String CHUNK = "Lnet/minecraft/world/chunk/Chunk;";
    private static final String FORGE_HOOKS = "net/minecraftforge/client/ForgeHooksClient";

    private OptiFineHooks() {}

    static boolean targets(String mappedName) {
        return "net.optifine.reflect.ReflectorForge".equals(mappedName)
                || "net.optifine.util.ChunkUtils".equals(mappedName)
                || ("net.optifine.DynamicLightsMap".equals(mappedName)
                        && !Boolean.getBoolean("nativeterrain.noDynamicLightsDebox"));
    }

    static boolean patch(ClassNode type) {
        if (REFLECTOR_FORGE.equals(type.name)) return patchReflectorForge(type);
        if (CHUNK_UTILS.equals(type.name)) return patchChunkUtils(type);
        if (DYNAMIC_LIGHTS_MAP.equals(type.name)) return patchDynamicLightsMap(type);
        return false;
    }

    private static List<AbstractInsnNode> opsOf(MethodNode method) {
        List<AbstractInsnNode> ops = new ArrayList<>();
        for (AbstractInsnNode n : method.instructions.toArray())
            if (n.getOpcode() >= 0) ops.add(n);
        return ops;
    }

    private static boolean isLocal(AbstractInsnNode n, int op, int var) {
        return n != null && n.getOpcode() == op && ((VarInsnNode) n).var == var;
    }

    private static boolean isField(AbstractInsnNode n, int op, String owner, String name, String desc) {
        if (!(n instanceof FieldInsnNode) || n.getOpcode() != op) return false;
        FieldInsnNode f = (FieldInsnNode) n;
        return owner.equals(f.owner) && name.equals(f.name) && desc.equals(f.desc);
    }

    private static boolean isCall(AbstractInsnNode n, int op, String owner, String name, String desc) {
        if (!(n instanceof MethodInsnNode) || n.getOpcode() != op) return false;
        MethodInsnNode m = (MethodInsnNode) n;
        return owner.equals(m.owner) && name.equals(m.name) && desc.equals(m.desc);
    }

    private static boolean isType(AbstractInsnNode n, int op, String desc) {
        return n instanceof TypeInsnNode && n.getOpcode() == op && desc.equals(((TypeInsnNode) n).desc);
    }

    /**
     * Rewrite ReflectorForge.blockHasTileEntity(IBlockState)Z to call
     * Block.hasTileEntity(IBlockState)Z directly when Forge is present,
     * preserving null safety and vanilla fallback when ForgeBlock_hasTileEntity
     * does not exist.
     */
    static boolean patchReflectorForge(ClassNode type) {
        if (!REFLECTOR_FORGE.equals(type.name)) return false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if ((method.access & ACC_STATIC) == 0 || !"blockHasTileEntity".equals(method.name)
                    || !("(L" + STATE + ";)Z").equals(method.desc)) continue;
            List<AbstractInsnNode> ops = opsOf(method);
            if (ops.size() != 19) return false;
            if (!isLocal(ops.get(0), ALOAD, 0)
                    || !isCall(ops.get(1), INVOKEINTERFACE, STATE, "func_177230_c", "()L" + BLOCK + ";")
                    || !isLocal(ops.get(2), ASTORE, 1)
                    || !isField(ops.get(3), GETSTATIC, REFLECTOR, "ForgeBlock_hasTileEntity", REFLECTOR_METHOD)
                    || !isCall(ops.get(4), INVOKEVIRTUAL, "net/optifine/reflect/ReflectorMethod", "exists", "()Z")
                    || ops.get(5).getOpcode() != IFNE
                    || !isLocal(ops.get(6), ALOAD, 1)
                    || !isCall(ops.get(7), INVOKEVIRTUAL, BLOCK, "func_149716_u", "()Z")
                    || ops.get(8).getOpcode() != IRETURN
                    || !isLocal(ops.get(9), ALOAD, 1)
                    || !isField(ops.get(10), GETSTATIC, REFLECTOR, "ForgeBlock_hasTileEntity", REFLECTOR_METHOD)
                    || ops.get(11).getOpcode() != ICONST_1
                    || !isType(ops.get(12), ANEWARRAY, "java/lang/Object")
                    || ops.get(13).getOpcode() != DUP
                    || ops.get(14).getOpcode() != ICONST_0
                    || !isLocal(ops.get(15), ALOAD, 0)
                    || ops.get(16).getOpcode() != AASTORE
                    || !isCall(ops.get(17), INVOKESTATIC, REFLECTOR, "callBoolean",
                            "(Ljava/lang/Object;" + REFLECTOR_METHOD + "[Ljava/lang/Object;)Z")
                    || ops.get(18).getOpcode() != IRETURN) return false;

            InsnList code = new InsnList();
            LabelNode nonNullState = new LabelNode();
            LabelNode nonNullBlock = new LabelNode();
            LabelNode forgeCall = new LabelNode();

            code.add(new VarInsnNode(ALOAD, 0));
            code.add(new JumpInsnNode(IFNONNULL, nonNullState));
            code.add(new InsnNode(ICONST_0));
            code.add(new InsnNode(IRETURN));

            code.add(nonNullState);
            code.add(new FrameNode(F_SAME, 0, null, 0, null));
            code.add(new VarInsnNode(ALOAD, 0));
            code.add(new MethodInsnNode(INVOKEINTERFACE, STATE, "func_177230_c", "()L" + BLOCK + ";", true));
            code.add(new VarInsnNode(ASTORE, 1));
            code.add(new VarInsnNode(ALOAD, 1));
            code.add(new JumpInsnNode(IFNONNULL, nonNullBlock));
            code.add(new InsnNode(ICONST_0));
            code.add(new InsnNode(IRETURN));

            code.add(nonNullBlock);
            code.add(new FrameNode(F_APPEND, 1, new Object[]{BLOCK}, 0, null));
            code.add(new FieldInsnNode(GETSTATIC, REFLECTOR, "ForgeBlock_hasTileEntity", REFLECTOR_METHOD));
            code.add(new MethodInsnNode(INVOKEVIRTUAL, "net/optifine/reflect/ReflectorMethod", "exists", "()Z", false));
            code.add(new JumpInsnNode(IFNE, forgeCall));
            code.add(new VarInsnNode(ALOAD, 1));
            code.add(new MethodInsnNode(INVOKEVIRTUAL, BLOCK, "func_149716_u", "()Z", false));
            code.add(new InsnNode(IRETURN));

            code.add(forgeCall);
            code.add(new FrameNode(F_SAME, 0, null, 0, null));
            code.add(new VarInsnNode(ALOAD, 1));
            code.add(new VarInsnNode(ALOAD, 0));
            code.add(new MethodInsnNode(INVOKEVIRTUAL, BLOCK, "hasTileEntity", "(L" + STATE + ";)Z", false));
            code.add(new InsnNode(IRETURN));

            method.instructions.clear();
            method.instructions.add(code);
            if (method.tryCatchBlocks != null) method.tryCatchBlocks.clear();
            if (method.localVariables != null) method.localVariables.clear();
            return true;
        }
        return false;
    }

    /**
     * Guard DynamicLightsMap.get(int) and remove(int) with an empty-map fast path
     * ({@code if (this.map.isEmpty()) return null;}) so DynamicLights.update does not
     * box Integer.valueOf(entityId) for hundreds of non-light entities when no dynamic
     * lights are active.
     */
    static boolean patchDynamicLightsMap(ClassNode type) {
        if (!DYNAMIC_LIGHTS_MAP.equals(type.name)) return false;
        String desc = "(I)" + DYNAMIC_LIGHT;
        boolean changed = false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if ((method.access & ACC_STATIC) != 0 || !desc.equals(method.desc)) continue;
            if (!"remove".equals(method.name) && !"get".equals(method.name)) continue;
            List<AbstractInsnNode> ops = opsOf(method);
            if (ops.size() < 4) continue;
            if (!isLocal(ops.get(0), ALOAD, 0)
                    || !isField(ops.get(1), GETFIELD, DYNAMIC_LIGHTS_MAP, "map", "Ljava/util/Map;")
                    || !isLocal(ops.get(2), ILOAD, 1)
                    || !isCall(ops.get(3), INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;")) {
                continue;
            }
            LabelNode nonEmpty = new LabelNode();
            InsnList guard = new InsnList();
            guard.add(new VarInsnNode(ALOAD, 0));
            guard.add(new FieldInsnNode(GETFIELD, DYNAMIC_LIGHTS_MAP, "map", "Ljava/util/Map;"));
            guard.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/Map", "isEmpty", "()Z", true));
            guard.add(new JumpInsnNode(IFEQ, nonEmpty));
            guard.add(new InsnNode(ACONST_NULL));
            guard.add(new InsnNode(ARETURN));
            guard.add(nonEmpty);
            guard.add(new FrameNode(F_SAME, 0, null, 0, null));
            method.instructions.insert(guard);
            changed = true;
        }
        return changed;
    }

    /**
     * Rewrite ChunkUtils.hasEntities(Chunk)Z to call M5Queue.chunkHasEntities(Chunk)Z
     * (direct static final MethodHandle read of Chunk.field_76644_m).
     */
    static boolean patchChunkUtils(ClassNode type) {
        if (!CHUNK_UTILS.equals(type.name)) return false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if ((method.access & ACC_STATIC) == 0 || !"hasEntities".equals(method.name)
                    || !("(" + CHUNK + ")Z").equals(method.desc)) continue;
            List<AbstractInsnNode> ops = opsOf(method);
            if (ops.size() != 5) return false;
            if (!isLocal(ops.get(0), ALOAD, 0)
                    || !isField(ops.get(1), GETSTATIC, CHUNK_UTILS, "fieldHasEntities", REFLECTOR_FIELD)
                    || ops.get(2).getOpcode() != ICONST_1
                    || !isCall(ops.get(3), INVOKESTATIC, REFLECTOR, "getFieldValueBoolean",
                            "(Ljava/lang/Object;" + REFLECTOR_FIELD + "Z)Z")
                    || ops.get(4).getOpcode() != IRETURN) return false;

            InsnList code = new InsnList();
            code.add(new VarInsnNode(ALOAD, 0));
            code.add(new MethodInsnNode(INVOKESTATIC, "terrain/client/M5Queue", "chunkHasEntities",
                    "(" + CHUNK + ")Z", false));
            code.add(new InsnNode(IRETURN));

            method.instructions.clear();
            method.instructions.add(code);
            if (method.tryCatchBlocks != null) method.tryCatchBlocks.clear();
            if (method.localVariables != null) method.localVariables.clear();
            return true;
        }
        return false;
    }

    // Advance to the next bytecode op, rejecting labels/frames inside a single
    // synthetic argument-array sequence so we never rewrite across a branch target.
    private static AbstractInsnNode nextOp(AbstractInsnNode n) {
        if (n == null) return null;
        for (n = n.getNext(); n != null; n = n.getNext()) {
            if (n instanceof LineNumberNode) continue;
            if (n instanceof LabelNode || n instanceof FrameNode) return null;
            if (n.getOpcode() >= 0) return n;
        }
        return null;
    }

    /**
     * Eliminate reflective varargs/boxing calls inside OptiFine M5's
     * RenderChunk.func_178581_b (rebuildChunk) 16x16x16 block loop:
     *   - Reflector.callBoolean(block, ForgeBlock_canRenderInLayer, layer)
     *       -> block.canRenderInLayer(layer)
     *   - Reflector.callVoid(ForgeHooksClient_setRenderLayer, layer / null)
     *       -> ForgeHooksClient.setRenderLayer(layer / null)
     */
    static boolean patchSection(ClassNode type) {
        if (!RENDER_CHUNK.equals(type.name)) return false;
        boolean changed = false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_178581_b".equals(method.name)
                    || !"(FFFLnet/minecraft/client/renderer/chunk/ChunkCompileTaskGenerator;)V".equals(method.desc))
                continue;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (!(n instanceof FieldInsnNode) || n.getOpcode() != GETSTATIC) continue;
                FieldInsnNode field = (FieldInsnNode) n;
                if (!REFLECTOR.equals(field.owner) || !REFLECTOR_METHOD.equals(field.desc)) continue;
                boolean canRender = "ForgeBlock_canRenderInLayer".equals(field.name);
                boolean setLayer = "ForgeHooksClient_setRenderLayer".equals(field.name);
                if (!canRender && !setLayer) continue;

                AbstractInsnNode i1 = nextOp(field);
                AbstractInsnNode arr = nextOp(i1);
                AbstractInsnNode dup = nextOp(arr);
                AbstractInsnNode i0 = nextOp(dup);
                AbstractInsnNode val = nextOp(i0);
                if (i1 == null || i1.getOpcode() != ICONST_1
                        || !isType(arr, ANEWARRAY, "java/lang/Object")
                        || dup == null || dup.getOpcode() != DUP
                        || i0 == null || i0.getOpcode() != ICONST_0
                        || val == null) continue;

                AbstractInsnNode cast = null;
                AbstractInsnNode store;
                if (val.getOpcode() == ALOAD) {
                    store = nextOp(val);
                } else if (setLayer && val.getOpcode() == ACONST_NULL) {
                    AbstractInsnNode afterVal = nextOp(val);
                    if (isType(afterVal, CHECKCAST, "java/lang/Object")) {
                        cast = afterVal;
                        store = nextOp(cast);
                    } else {
                        store = afterVal;
                    }
                } else {
                    continue;
                }
                AbstractInsnNode call = nextOp(store);
                if (store == null || store.getOpcode() != AASTORE) continue;
                if (canRender) {
                    if (!isCall(call, INVOKESTATIC, REFLECTOR, "callBoolean",
                            "(Ljava/lang/Object;" + REFLECTOR_METHOD + "[Ljava/lang/Object;)Z")) continue;
                } else {
                    if (!isCall(call, INVOKESTATIC, REFLECTOR, "callVoid",
                            "(" + REFLECTOR_METHOD + "[Ljava/lang/Object;)V")) continue;
                }

                // Remove the array scaffolding and ReflectorField load, keeping val on stack.
                method.instructions.remove(field);
                method.instructions.remove(i1);
                method.instructions.remove(arr);
                method.instructions.remove(dup);
                method.instructions.remove(i0);
                if (cast != null) method.instructions.remove(cast);
                method.instructions.remove(store);
                MethodInsnNode direct = canRender
                        ? new MethodInsnNode(INVOKEVIRTUAL, BLOCK, "canRenderInLayer", "(" + LAYER + ")Z", false)
                        : new MethodInsnNode(INVOKESTATIC, FORGE_HOOKS, "setRenderLayer", "(" + LAYER + ")V", false);
                method.instructions.set(call, direct);
                changed = true;
            }
        }
        return changed;
    }
}
