package terrain.launch;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Bytecode hook for bulk native SSE2 frustum + wall-occlusion culling in
 * RenderGlobal.renderEntities (func_180446_a) for both plain Forge and
 * OptiFine M5.
 */
final class CullHooks implements Opcodes {
    private static final String GLOBAL = "net/minecraft/client/renderer/RenderGlobal";
    private static final String WORLD = "Lnet/minecraft/client/multiplayer/WorldClient;";
    private static final String CAMERA = "Lnet/minecraft/client/renderer/culling/ICamera;";
    private static final String ENTITY = "Lnet/minecraft/entity/Entity;";
    private static final String LIST = "Ljava/util/List;";
    private static final String ITER = "Ljava/util/Iterator;";
    private static final String MULTI_MAP = "net/minecraft/util/ClassInheritanceMultiMap";
    private static final String COMPILED = "net/minecraft/client/renderer/chunk/CompiledChunk";
    private static final String VISIBILITY = "terrain/client/Visibility";
    private static final String TARGET = "terrain/vulkan/EntityCull";
    private static final String RENDER_ENTITIES_DESC = "(" + ENTITY + CAMERA + "F)V";
    private static final boolean DISABLED = Boolean.getBoolean("nativeterrain.noEntityCull");

    private CullHooks() {}

    static boolean patch(MethodNode method) {
        if (DISABLED) return false;
        if (!"func_180446_a".equals(method.name) || !RENDER_ENTITIES_DESC.equals(method.desc)
                || (method.access & ACC_STATIC) != 0) {
            return false;
        }
        // Idempotency guard.
        for (AbstractInsnNode n = method.instructions.getFirst(); n != null; n = n.getNext()) {
            if (n instanceof MethodInsnNode && TARGET.equals(((MethodInsnNode) n).owner)) return false;
        }

        // Locate the four exact sites:
        // 1. entitiesOuter: List.iterator() for field_72755_R / Visibility.entities / renderInfosEntities
        // 2. entitiesInner: ClassInheritanceMultiMap.iterator()
        // 3. tilesOuter:    List.iterator() for field_72755_R / Visibility.tiles / renderInfosTileEntities
        // 4. tilesInner:    List.iterator() after CompiledChunk.func_178485_b()
        MethodInsnNode entitiesOuter = null;
        MethodInsnNode entitiesInner = null;
        MethodInsnNode tilesOuter = null;
        MethodInsnNode tilesInner = null;

        int section = 0; // 0 = before entities, 1 = entities, 2 = blockentities, 3 = after chunk-local tiles
        boolean sawCompiledTiles = false;

        for (AbstractInsnNode n : method.instructions.toArray()) {
            if (n instanceof LdcInsnNode) {
                Object cst = ((LdcInsnNode) n).cst;
                if ("entities".equals(cst) && section == 0) {
                    section = 1;
                } else if ("blockentities".equals(cst) && section == 1) {
                    section = 2;
                }
                continue;
            }
            if (section == 2 && n.getOpcode() == GETFIELD) {
                FieldInsnNode f = (FieldInsnNode) n;
                if (GLOBAL.equals(f.owner) && "field_181024_n".equals(f.name)) {
                    section = 3;
                    continue;
                }
            }
            if (!(n instanceof MethodInsnNode)) continue;
            MethodInsnNode call = (MethodInsnNode) n;

            if (section == 1) {
                if (call.getOpcode() == INVOKEINTERFACE && "java/util/List".equals(call.owner)
                        && "iterator".equals(call.name) && ("()" + ITER).equals(call.desc)) {
                    if (!isEntitySectionSource(prevOp(call))) return false;
                    if (entitiesOuter != null) return false;
                    entitiesOuter = call;
                } else if (call.getOpcode() == INVOKEVIRTUAL && MULTI_MAP.equals(call.owner)
                        && "iterator".equals(call.name) && ("()" + ITER).equals(call.desc)) {
                    if (entitiesInner != null) return false;
                    entitiesInner = call;
                }
            } else if (section == 2) {
                if (call.getOpcode() == INVOKEVIRTUAL && COMPILED.equals(call.owner)
                        && "func_178485_b".equals(call.name) && ("()" + LIST).equals(call.desc)) {
                    sawCompiledTiles = true;
                } else if (call.getOpcode() == INVOKEINTERFACE && "java/util/List".equals(call.owner)
                        && "iterator".equals(call.name) && ("()" + ITER).equals(call.desc)) {
                    if (!sawCompiledTiles) {
                        if (!isTileSectionSource(prevOp(call))) return false;
                        if (tilesOuter != null) return false;
                        tilesOuter = call;
                    } else {
                        if (tilesInner != null) return false;
                        tilesInner = call;
                    }
                }
            }
        }

        if (entitiesOuter == null || entitiesInner == null || tilesOuter == null || tilesInner == null) {
            return false;
        }

        // 1. Insert EntityCull.prepareEntities(sections, this.theWorld, camera, viewEntity, partialTicks) before entitiesOuter.
        InsnList prepEnt = new InsnList();
        prepEnt.add(new VarInsnNode(ALOAD, 0));
        prepEnt.add(new FieldInsnNode(GETFIELD, GLOBAL, "field_72769_h", WORLD));
        prepEnt.add(new VarInsnNode(ALOAD, 2));
        prepEnt.add(new VarInsnNode(ALOAD, 1));
        prepEnt.add(new VarInsnNode(FLOAD, 3));
        prepEnt.add(new MethodInsnNode(INVOKESTATIC, TARGET, "prepareEntities",
                "(" + LIST + WORLD + CAMERA + ENTITY + "F)" + LIST, false));
        method.instructions.insertBefore(entitiesOuter, prepEnt);

        // 2. Replace ClassInheritanceMultiMap.iterator() with EntityCull.entityIterator(map).
        method.instructions.set(entitiesInner, new MethodInsnNode(INVOKESTATIC, TARGET, "entityIterator",
                "(L" + MULTI_MAP + ";)" + ITER, false));

        // 3. Insert EntityCull.prepareTiles(sections, camera, viewEntity, partialTicks) before tilesOuter.
        InsnList prepTile = new InsnList();
        prepTile.add(new VarInsnNode(ALOAD, 2));
        prepTile.add(new VarInsnNode(ALOAD, 1));
        prepTile.add(new VarInsnNode(FLOAD, 3));
        prepTile.add(new MethodInsnNode(INVOKESTATIC, TARGET, "prepareTiles",
                "(" + LIST + CAMERA + ENTITY + "F)" + LIST, false));
        method.instructions.insertBefore(tilesOuter, prepTile);

        // 4. Replace tileList.iterator() with EntityCull.tileIterator(list).
        method.instructions.set(tilesInner, new MethodInsnNode(INVOKESTATIC, TARGET, "tileIterator",
                "(" + LIST + ")" + ITER, false));

        // 5. Clear per-pass state on every normal return.
        for (AbstractInsnNode n : method.instructions.toArray()) {
            if (n.getOpcode() == RETURN) {
                method.instructions.insertBefore(n,
                        new MethodInsnNode(INVOKESTATIC, TARGET, "finish", "()V", false));
            }
        }
        return true;
    }

    private static AbstractInsnNode prevOp(AbstractInsnNode n) {
        do {
            n = n.getPrevious();
        } while (n != null && n.getOpcode() < 0);
        return n;
    }

    private static boolean isEntitySectionSource(AbstractInsnNode n) {
        if (n == null) return false;
        if (n.getOpcode() == GETFIELD) {
            FieldInsnNode f = (FieldInsnNode) n;
            return GLOBAL.equals(f.owner) && LIST.equals(f.desc)
                    && ("field_72755_R".equals(f.name) || "renderInfosEntities".equals(f.name));
        }
        if (n.getOpcode() == INVOKESTATIC) {
            MethodInsnNode m = (MethodInsnNode) n;
            return VISIBILITY.equals(m.owner) && "entities".equals(m.name);
        }
        return false;
    }

    private static boolean isTileSectionSource(AbstractInsnNode n) {
        if (n == null) return false;
        if (n.getOpcode() == GETFIELD) {
            FieldInsnNode f = (FieldInsnNode) n;
            return GLOBAL.equals(f.owner) && LIST.equals(f.desc)
                    && ("field_72755_R".equals(f.name) || "renderInfosTileEntities".equals(f.name));
        }
        if (n.getOpcode() == INVOKESTATIC) {
            MethodInsnNode m = (MethodInsnNode) n;
            return VISIBILITY.equals(m.owner) && "tiles".equals(m.name);
        }
        return false;
    }
}
