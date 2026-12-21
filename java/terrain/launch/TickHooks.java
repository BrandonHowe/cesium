package terrain.launch;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Bytecode hooks for Wave 6A:
 * - World.func_72903_x + WorldClient.func_147456_g active-chunk cache (-Dnativeterrain.noActiveChunkCache=true)
 * - FontRenderer.func_78255_a zero-alloc § format code lookup (-Dnativeterrain.noFontAllocFix=true)
 * - WorldRenderer.func_181674_a zero-box stable primitive sort (-Dnativeterrain.noFastQuadSort=true)
 * - EntityArmorStand.func_70071_h_ stationary client hologram fast-path (-Dnativeterrain.noStandTickFast=true)
 */
final class TickHooks implements Opcodes {
    private static final String OPT = "terrain/client/TickOpt";
    private static final String WORLD = "net/minecraft/world/World";
    private static final String WORLD_CLIENT = "net/minecraft/client/multiplayer/WorldClient";
    private static final String FONT = "net/minecraft/client/gui/FontRenderer";
    private static final String WORLD_RENDERER = "net/minecraft/client/renderer/WorldRenderer";
    private static final String ARMOR_STAND = "net/minecraft/entity/item/EntityArmorStand";
    private static final String LIVING = "net/minecraft/entity/EntityLivingBase";
    private static final String PROFILER = "net/minecraft/profiler/Profiler";
    private static final String FORMAT_CODES = "0123456789abcdefklmnor";
    private static final String SPRITES = "[Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;";

    private TickHooks() {}

    static boolean targets(String mappedName) {
        if ("net.minecraft.world.World".equals(mappedName)
                || "net.minecraft.client.multiplayer.WorldClient".equals(mappedName))
            return !Boolean.getBoolean("nativeterrain.noActiveChunkCache");
        if ("net.minecraft.client.gui.FontRenderer".equals(mappedName))
            return !Boolean.getBoolean("nativeterrain.noFontAllocFix");
        if ("net.minecraft.client.renderer.WorldRenderer".equals(mappedName))
            return !Boolean.getBoolean("nativeterrain.noFastQuadSort");
        if ("net.minecraft.entity.item.EntityArmorStand".equals(mappedName))
            return !Boolean.getBoolean("nativeterrain.noStandTickFast");
        return false;
    }

    static boolean patch(ClassNode type) {
        if (WORLD.equals(type.name)) {
            return !Boolean.getBoolean("nativeterrain.noActiveChunkCache") && patchWorldActiveChunks(type);
        }
        if (WORLD_CLIENT.equals(type.name)) {
            return !Boolean.getBoolean("nativeterrain.noActiveChunkCache") && patchWorldClientRetain(type);
        }
        if (FONT.equals(type.name)) {
            return !Boolean.getBoolean("nativeterrain.noFontAllocFix") && patchFontFormatLookup(type);
        }
        if (WORLD_RENDERER.equals(type.name)) {
            return !Boolean.getBoolean("nativeterrain.noFastQuadSort") && patchWorldRendererSort(type);
        }
        if (ARMOR_STAND.equals(type.name)) {
            return !Boolean.getBoolean("nativeterrain.noStandTickFast") && patchArmorStandTick(type);
        }
        return false;
    }

    // ---- 1A. World.func_72903_x (setActivePlayerChunksAndCheckLight) ----

    static boolean patchWorldActiveChunks(ClassNode type) {
        if (!WORLD.equals(type.name)) return false;
        if (!hasField(type, "field_72995_K", "Z")
                || !hasField(type, "field_72993_I", "Ljava/util/Set;")
                || !hasField(type, "field_72990_M", "I")) return false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_72903_x".equals(method.name) || !"()V".equals(method.desc)) continue;
            if (callsOpt(method, "reuseActiveChunks")) return false;

            AbstractInsnNode first = firstOp(method);
            if (!isLocal(first, ALOAD, 0)) return false;
            AbstractInsnNode op1 = step(first, 1);
            AbstractInsnNode op2 = step(first, 2);
            AbstractInsnNode op3 = step(first, 3);
            AbstractInsnNode op4 = step(first, 4);
            AbstractInsnNode op5 = step(first, 5);
            AbstractInsnNode op6 = step(first, 6);
            if (!isField(op1, GETFIELD, WORLD, "field_72993_I", "Ljava/util/Set;")
                    || !isCall(op2, INVOKEINTERFACE, "java/util/Set", "clear", "()V")
                    || !isLocal(op3, ALOAD, 0)
                    || !isField(op4, GETFIELD, WORLD, "field_72984_F", "L" + PROFILER + ";")
                    || !(op5 instanceof LdcInsnNode) || !"buildList".equals(((LdcInsnNode) op5).cst)
                    || !isCall(op6, INVOKEVIRTUAL, PROFILER, "func_76320_a", "(Ljava/lang/String;)V"))
                return false;

            // Locate the exact start of ambientTickCountdown (immediately after endSection()).
            AbstractInsnNode ambientStart = null;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (!isField(n, GETFIELD, WORLD, "field_72990_M", "I")) continue;
                AbstractInsnNode load = step(n, -1);
                AbstractInsnNode prev = step(n, -2);
                if (isLocal(load, ALOAD, 0) && isCall(prev, INVOKEVIRTUAL, PROFILER, "func_76319_b", "()V")) {
                    ambientStart = load;
                    break;
                }
            }
            if (ambientStart == null) return false;

            LabelNode build = new LabelNode();
            LabelNode skipBuild = new LabelNode();

            InsnList entry = new InsnList();
            entry.add(new VarInsnNode(ALOAD, 0));
            entry.add(new FieldInsnNode(GETFIELD, WORLD, "field_72995_K", "Z"));
            entry.add(new JumpInsnNode(IFEQ, build));
            entry.add(new VarInsnNode(ALOAD, 0));
            entry.add(new VarInsnNode(ALOAD, 0));
            entry.add(new FieldInsnNode(GETFIELD, WORLD, "field_72993_I", "Ljava/util/Set;"));
            entry.add(new VarInsnNode(ALOAD, 0));
            entry.add(new MethodInsnNode(INVOKEVIRTUAL, WORLD, "func_152379_p", "()I", false));
            entry.add(new MethodInsnNode(INVOKESTATIC, OPT, "reuseActiveChunks",
                    "(L" + WORLD + ";Ljava/util/Set;I)Z", false));
            entry.add(new JumpInsnNode(IFNE, skipBuild));
            entry.add(build);
            entry.add(new FrameNode(F_SAME, 0, null, 0, null));

            InsnList afterBuild = new InsnList();
            afterBuild.add(new VarInsnNode(ALOAD, 0));
            afterBuild.add(new FieldInsnNode(GETFIELD, WORLD, "field_72995_K", "Z"));
            afterBuild.add(new JumpInsnNode(IFEQ, skipBuild));
            afterBuild.add(new VarInsnNode(ALOAD, 0));
            afterBuild.add(new VarInsnNode(ALOAD, 0));
            afterBuild.add(new FieldInsnNode(GETFIELD, WORLD, "field_72993_I", "Ljava/util/Set;"));
            afterBuild.add(new VarInsnNode(ALOAD, 0));
            afterBuild.add(new MethodInsnNode(INVOKEVIRTUAL, WORLD, "func_152379_p", "()I", false));
            afterBuild.add(new MethodInsnNode(INVOKESTATIC, OPT, "recordActiveChunks",
                    "(L" + WORLD + ";Ljava/util/Set;I)V", false));
            afterBuild.add(skipBuild);
            afterBuild.add(new FrameNode(F_SAME, 0, null, 0, null));

            method.instructions.insertBefore(ambientStart, afterBuild);
            method.instructions.insert(entry);
            return true;
        }
        return false;
    }

    // ---- 1B. WorldClient.func_147456_g (updateBlocks) ----

    static boolean patchWorldClientRetain(ClassNode type) {
        if (!WORLD_CLIENT.equals(type.name)) return false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_147456_g".equals(method.name) || !"()V".equals(method.desc)) continue;
            if (callsOpt(method, "retainActiveChunks")) return false;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (!isCall(n, INVOKEINTERFACE, "java/util/Set", "retainAll", "(Ljava/util/Collection;)Z")) continue;
                AbstractInsnNode m1 = step(n, -1);
                AbstractInsnNode m2 = step(n, -2);
                AbstractInsnNode m3 = step(n, -3);
                AbstractInsnNode m4 = step(n, -4);
                AbstractInsnNode m5 = step(n, -5);
                if (!isCall(m5, INVOKESPECIAL, WORLD, "func_147456_g", "()V")
                        || !isLocal(m4, ALOAD, 0)
                        || !isField(m3, GETFIELD, WORLD_CLIENT, "field_73038_N", "Ljava/util/Set;")
                        || !isLocal(m2, ALOAD, 0)
                        || !(m1 instanceof FieldInsnNode) || m1.getOpcode() != GETFIELD) continue;
                FieldInsnNode activeField = (FieldInsnNode) m1;
                if (!"field_72993_I".equals(activeField.name) || !"Ljava/util/Set;".equals(activeField.desc)
                        || (!WORLD_CLIENT.equals(activeField.owner) && !WORLD.equals(activeField.owner))) continue;

                method.instructions.insertBefore(n, new VarInsnNode(ALOAD, 0));
                method.instructions.set(n, new MethodInsnNode(INVOKESTATIC, OPT, "retainActiveChunks",
                        "(Ljava/util/Set;Ljava/util/Set;L" + WORLD_CLIENT + ";)Z", false));
                return true;
            }
        }
        return false;
    }

    // ---- 2. FontRenderer.func_78255_a (renderStringAtPos) ----

    static boolean patchFontFormatLookup(ClassNode type) {
        if (!FONT.equals(type.name)) return false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_78255_a".equals(method.name) || !"(Ljava/lang/String;Z)V".equals(method.desc)) continue;
            if (callsOpt(method, "formatCodeIndex")) return false;
            boolean changed = false;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (!(n instanceof LdcInsnNode) || !FORMAT_CODES.equals(((LdcInsnNode) n).cst)) continue;
                AbstractInsnNode n1 = nextStraightOp(n);
                AbstractInsnNode n2 = nextStraightOp(n1);
                AbstractInsnNode n3 = nextStraightOp(n2);
                AbstractInsnNode n4 = nextStraightOp(n3);
                AbstractInsnNode n5 = nextStraightOp(n4);
                AbstractInsnNode n6 = nextStraightOp(n5);
                AbstractInsnNode n7 = nextStraightOp(n6);
                AbstractInsnNode n8 = nextStraightOp(n7);
                if (n1 == null || n1.getOpcode() != ALOAD
                        || !isField(n2, GETSTATIC, "java/util/Locale", "ENGLISH", "Ljava/util/Locale;")
                        || !isCall(n3, INVOKEVIRTUAL, "java/lang/String", "toLowerCase",
                                "(Ljava/util/Locale;)Ljava/lang/String;")
                        || n4 == null || n4.getOpcode() != ILOAD
                        || n5 == null || n5.getOpcode() != ICONST_1
                        || n6 == null || n6.getOpcode() != IADD
                        || !isCall(n7, INVOKEVIRTUAL, "java/lang/String", "charAt", "(I)C")
                        || !isCall(n8, INVOKEVIRTUAL, "java/lang/String", "indexOf", "(I)I")) continue;

                method.instructions.remove(n);
                method.instructions.remove(n2);
                method.instructions.remove(n3);
                method.instructions.remove(n7);
                method.instructions.set(n8, new MethodInsnNode(INVOKESTATIC, OPT, "formatCodeIndex",
                        "(Ljava/lang/String;I)I", false));
                changed = true;
            }
            if (changed) return true;
        }
        return false;
    }

    // ---- 3. WorldRenderer.func_181674_a (sortVertexData) ----

    static boolean patchWorldRendererSort(ClassNode type) {
        if (!WORLD_RENDERER.equals(type.name)) return false;
        if (!hasField(type, "field_178997_d", "I")
                || !hasField(type, "field_179000_c", "Ljava/nio/FloatBuffer;")
                || !hasField(type, "field_178999_b", "Ljava/nio/IntBuffer;")
                || !hasField(type, "field_179004_l", "D")
                || !hasField(type, "field_179005_m", "D")
                || !hasField(type, "field_179002_n", "D")
                || !hasField(type, "field_179011_q", "Lnet/minecraft/client/renderer/vertex/VertexFormat;"))
            return false;
        boolean hasQuadSprites = hasField(type, "quadSprites", SPRITES);
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_181674_a".equals(method.name) || !"(FFF)V".equals(method.desc)) continue;
            if (callsOpt(method, "sortVertexData")) return false;
            boolean hasIntegerArray = false;
            boolean hasArraysSort = false;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (n.getOpcode() == ANEWARRAY && "java/lang/Integer".equals(((TypeInsnNode) n).desc))
                    hasIntegerArray = true;
                if (isCall(n, INVOKESTATIC, "java/util/Arrays", "sort",
                        "([Ljava/lang/Object;Ljava/util/Comparator;)V"))
                    hasArraysSort = true;
            }
            if (!hasIntegerArray || !hasArraysSort) return false;

            InsnList code = new InsnList();
            code.add(new VarInsnNode(ALOAD, 0));
            code.add(new FieldInsnNode(GETFIELD, WORLD_RENDERER, "field_178997_d", "I"));
            code.add(new VarInsnNode(ALOAD, 0));
            code.add(new FieldInsnNode(GETFIELD, WORLD_RENDERER, "field_179000_c", "Ljava/nio/FloatBuffer;"));
            code.add(new VarInsnNode(ALOAD, 0));
            code.add(new FieldInsnNode(GETFIELD, WORLD_RENDERER, "field_178999_b", "Ljava/nio/IntBuffer;"));
            code.add(new VarInsnNode(ALOAD, 0));
            code.add(new FieldInsnNode(GETFIELD, WORLD_RENDERER, "field_179004_l", "D"));
            code.add(new VarInsnNode(ALOAD, 0));
            code.add(new FieldInsnNode(GETFIELD, WORLD_RENDERER, "field_179005_m", "D"));
            code.add(new VarInsnNode(ALOAD, 0));
            code.add(new FieldInsnNode(GETFIELD, WORLD_RENDERER, "field_179002_n", "D"));
            code.add(new VarInsnNode(ALOAD, 0));
            code.add(new FieldInsnNode(GETFIELD, WORLD_RENDERER, "field_179011_q",
                    "Lnet/minecraft/client/renderer/vertex/VertexFormat;"));
            code.add(new VarInsnNode(FLOAD, 1));
            code.add(new VarInsnNode(FLOAD, 2));
            code.add(new VarInsnNode(FLOAD, 3));
            if (hasQuadSprites) {
                code.add(new VarInsnNode(ALOAD, 0));
                code.add(new FieldInsnNode(GETFIELD, WORLD_RENDERER, "quadSprites", SPRITES));
            } else {
                code.add(new InsnNode(ACONST_NULL));
            }
            code.add(new MethodInsnNode(INVOKESTATIC, OPT, "sortVertexData",
                    "(ILjava/nio/FloatBuffer;Ljava/nio/IntBuffer;DDDLnet/minecraft/client/renderer/vertex/VertexFormat;FFF"
                            + SPRITES + ")V",
                    false));
            code.add(new InsnNode(RETURN));

            method.instructions.clear();
            method.instructions.add(code);
            if (method.tryCatchBlocks != null) method.tryCatchBlocks.clear();
            if (method.localVariables != null) method.localVariables.clear();
            return true;
        }
        return false;
    }

    // ---- 4. EntityArmorStand.func_70071_h_ (onUpdate) ----

    static boolean patchArmorStandTick(ClassNode type) {
        if (!ARMOR_STAND.equals(type.name)) return false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_70071_h_".equals(method.name) || !"()V".equals(method.desc)) continue;
            if (callsOpt(method, "fastArmorStandBaseTick")) return false;
            AbstractInsnNode op0 = firstOp(method);
            AbstractInsnNode op1 = nextStraightOp(op0);
            if (!isLocal(op0, ALOAD, 0) || !isCall(op1, INVOKESPECIAL, LIVING, "func_70071_h_", "()V"))
                return false;

            LabelNode afterSuper = new LabelNode();
            InsnList guard = new InsnList();
            guard.add(new VarInsnNode(ALOAD, 0));
            addField(guard, ARMOR_STAND, "field_70148_d", "Z");
            addField(guard, ARMOR_STAND, "field_70716_bi", "I");
            addField(guard, ARMOR_STAND, "field_70703_bu", "Z");
            addField(guard, ARMOR_STAND, "field_70718_bc", "I");
            addField(guard, ARMOR_STAND, "field_110154_aX", "F");
            addField(guard, ARMOR_STAND, "field_70768_au", "F");
            addField(guard, ARMOR_STAND, "field_70764_aw", "F");
            addField(guard, ARMOR_STAND, "field_70763_ax", "F");
            guard.add(new MethodInsnNode(INVOKESTATIC, OPT, "fastArmorStandBaseTick",
                    "(L" + ARMOR_STAND + ";ZIZIFFFF)Z", false));
            guard.add(new JumpInsnNode(IFNE, afterSuper));

            InsnList join = new InsnList();
            join.add(afterSuper);
            join.add(new FrameNode(F_SAME, 0, null, 0, null));

            method.instructions.insertBefore(op0, guard);
            method.instructions.insert(op1, join);
            return true;
        }
        return false;
    }

    // ---- helpers ----

    private static void addField(InsnList code, String owner, String name, String desc) {
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new FieldInsnNode(GETFIELD, owner, name, desc));
    }

    private static boolean callsOpt(MethodNode method, String name) {
        for (AbstractInsnNode n : method.instructions.toArray()) {
            if (n instanceof MethodInsnNode) {
                MethodInsnNode call = (MethodInsnNode) n;
                if (OPT.equals(call.owner) && name.equals(call.name)) return true;
            }
        }
        return false;
    }

    private static boolean hasField(ClassNode type, String name, String desc) {
        for (Object raw : type.fields) {
            FieldNode f = (FieldNode) raw;
            if (name.equals(f.name) && desc.equals(f.desc) && (f.access & ACC_STATIC) == 0) return true;
        }
        return false;
    }

    private static AbstractInsnNode firstOp(MethodNode method) {
        for (AbstractInsnNode n = method.instructions.getFirst(); n != null; n = n.getNext()) {
            if (n.getOpcode() >= 0) return n;
        }
        return null;
    }

    private static AbstractInsnNode step(AbstractInsnNode n, int count) {
        for (int i = 0; i < Math.abs(count) && n != null; i++) {
            do {
                n = count < 0 ? n.getPrevious() : n.getNext();
            } while (n != null && n.getOpcode() < 0);
        }
        return n;
    }

    private static AbstractInsnNode nextStraightOp(AbstractInsnNode n) {
        if (n == null) return null;
        for (n = n.getNext(); n != null; n = n.getNext()) {
            if (n instanceof LineNumberNode) continue;
            if (n instanceof LabelNode || n instanceof FrameNode) return null;
            if (n.getOpcode() >= 0) return n;
        }
        return null;
    }

    private static boolean isLocal(AbstractInsnNode n, int op, int var) {
        return n instanceof VarInsnNode && n.getOpcode() == op && ((VarInsnNode) n).var == var;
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
}
