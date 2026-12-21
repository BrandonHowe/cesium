package terrain.launch;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Point OptiFine's reflective calls of a few per-object Forge hooks at direct
 * equivalents. Only the final call changes, and only where the method constant
 * and a plain argument array are loaded straight before it. The replacement
 * receives the same values and can still defer to the original.
 *
 * Where every element of that array is a plain load, the array and the boxes
 * around its numbers are removed as well and the values are passed as they
 * are. The replacement builds the array itself on the rare path that still
 * needs the original call.
 */
final class DirectCalls implements Opcodes {
    private static final String REFLECT = "net/optifine/reflect/", REFLECTOR = REFLECT + "Reflector";
    private static final String METHOD = "L" + REFLECT + "ReflectorMethod;";
    private static final String CONSTRUCTOR = "L" + REFLECT + "ReflectorConstructor;";
    private static final String TARGET = "terrain/vulkan/ForgeCalls";
    private static final String ARGS = "[Ljava/lang/Object;)";
    private static final String OBJECT = "Ljava/lang/Object;";
    private static final boolean UNPACK = !Boolean.getBoolean("nativeterrain.noUnpackedCalls");

    private DirectCalls() {}

    private static String replacement(String call, String desc, String constant) {
        if (desc.equals("(Ljava/lang/Object;" + METHOD + ARGS + "Z") && call.equals("callBoolean")) {
            if (constant.equals("ForgeEntity_shouldRenderInPass")) return "entityPass";
            if (constant.equals("ForgeTileEntity_shouldRenderInPass")) return "tilePass";
            if (constant.equals("ForgeTileEntity_hasFastRenderer")) return "tileFast";
        } else if (desc.equals("(Ljava/lang/Object;" + METHOD + ARGS + "Ljava/lang/Object;") && call.equals("call")) {
            if (constant.equals("ForgeTileEntity_getRenderBoundingBox")) return "tileBox";
            if (constant.equals("ForgeItem_getModel")) return "itemModel";
        } else if (desc.equals("(" + METHOD + ARGS + "Ljava/lang/Object;") && call.equals("call")) {
            if (constant.equals("ForgeHooksClient_handleCameraTransforms")) return "cameraTransforms";
        } else if (desc.equals("(Ljava/lang/Object;" + METHOD + ARGS + "V") && call.equals("callVoid")) {
            if (constant.equals("ForgeVertexFormatElementEnumUseage_preDraw")) return "preDraw";
            if (constant.equals("ForgeVertexFormatElementEnumUseage_postDraw")) return "postDraw";
        } else if (desc.equals("(" + CONSTRUCTOR + ARGS + "Z") && call.equals("postForgeBusEvent")) {
            if (constant.equals("RenderLivingEvent_Pre_Constructor")) return "livingPre";
            if (constant.equals("RenderLivingEvent_Post_Constructor")) return "livingPost";
            if (constant.equals("RenderLivingEvent_Specials_Pre_Constructor")) return "specialsPre";
            if (constant.equals("RenderLivingEvent_Specials_Post_Constructor")) return "specialsPost";
        }
        return null;
    }

    // The values each hook takes once its array is gone. Any other shape
    // at the call site keeps the array.
    private static String values(String name) {
        switch (name) {
            case "entityPass": case "tilePass": return "I";
            case "tileFast": case "tileBox": return "";
            case "preDraw": case "postDraw": return OBJECT + "II" + OBJECT;
            case "livingPre": case "livingPost": case "specialsPre": case "specialsPost":
                return OBJECT + OBJECT + "DDD";
            case "armorTexture": return OBJECT + OBJECT + OBJECT + "I" + OBJECT;
            case "itemModel": return OBJECT + OBJECT + "I";
            case "cameraTransforms": return OBJECT + OBJECT;
            default: return null;
        }
    }

    private static String unboxed(MethodInsnNode call) {
        if (call.getOpcode() != INVOKESTATIC || !"valueOf".equals(call.name)) return null;
        switch (call.owner + call.desc) {
            case "java/lang/Integer(I)Ljava/lang/Integer;": return "I";
            case "java/lang/Double(D)Ljava/lang/Double;": return "D";
            case "java/lang/Float(F)Ljava/lang/Float;": return "F";
            case "java/lang/Boolean(Z)Ljava/lang/Boolean;": return "Z";
            default: return null;
        }
    }

    /**
     * Each element must be stored as DUP, its index, one local variable load,
     * an optional box, AASTORE. Returns the instructions to delete and appends
     * the element types, or returns null for anything else.
     */
    private static List<AbstractInsnNode> scaffolding(FieldInsnNode field, MethodInsnNode call, StringBuilder types) {
        List<AbstractInsnNode> remove = new ArrayList<>();
        AbstractInsnNode size = step(field, true), array = step(size, true);
        int count = size.getOpcode() - ICONST_0;
        remove.add(size);
        remove.add(array);
        AbstractInsnNode n = step(array, true);
        for (int i = 0; i < count; i++) {
            if (n == null || n.getOpcode() != DUP) return null;
            AbstractInsnNode index = step(n, true);
            if (index == null || index.getOpcode() != ICONST_0 + i) return null;
            AbstractInsnNode load = step(index, true);
            if (load == null) return null;
            AbstractInsnNode next;
            String type = OBJECT;
            if (load.getOpcode() == GETSTATIC
                    && "Lnet/minecraft/client/renderer/block/model/ItemCameraTransforms$TransformType;".equals(
                            ((FieldInsnNode) load).desc)) {
                next = step(load, true);
            } else if (load instanceof VarInsnNode && load.getOpcode() >= ILOAD && load.getOpcode() <= ALOAD) {
                next = step(load, true);
                if (load.getOpcode() == ALOAD && next instanceof MethodInsnNode
                        && next.getOpcode() == INVOKEVIRTUAL && "()I".equals(((MethodInsnNode) next).desc)) {
                    AbstractInsnNode box = step(next, true);
                    if (!(box instanceof MethodInsnNode) || !"I".equals(unboxed((MethodInsnNode) box))) return null;
                    type = "I";
                    remove.add(box);
                    next = step(box, true);
                } else if (next instanceof MethodInsnNode) {
                    type = unboxed((MethodInsnNode) next);
                    if (type == null || load.getOpcode() != ("I".equals(type) || "Z".equals(type) ? ILOAD
                            : "D".equals(type) ? DLOAD : FLOAD)) return null;
                    remove.add(next);
                    next = step(next, true);
                } else if (load.getOpcode() != ALOAD) return null;
            } else {
                return null;
            }
            if (next == null || next.getOpcode() != AASTORE) return null;
            remove.add(n);
            remove.add(index);
            remove.add(next);
            types.append(type);
            n = step(next, true);
        }
        return n == call ? remove : null;
    }

    private static AbstractInsnNode step(AbstractInsnNode n, boolean forward) {
        do {
            n = forward ? n.getNext() : n.getPrevious();
        } while (n != null && n.getOpcode() < 0 && !(n instanceof FrameNode));
        return n;
    }

    // The constant must be followed by one new Object array that is still
    // being filled when the call is reached, with no branch in between.
    private static FieldInsnNode constant(MethodInsnNode call) {
        AbstractInsnNode last = step(call, false);
        if (last == null || (last.getOpcode() != AASTORE && last.getOpcode() != ANEWARRAY)) return null;
        int arrays = 0;
        for (AbstractInsnNode n = last; n != null; n = step(n, false)) {
            if (n instanceof FrameNode || n instanceof JumpInsnNode) return null;
            int op = n.getOpcode();
            if (op == TABLESWITCH || op == LOOKUPSWITCH || op == ATHROW || (op >= IRETURN && op <= RETURN)) return null;
            if (op == ANEWARRAY && "java/lang/Object".equals(((TypeInsnNode) n).desc)) arrays++;
            if (n instanceof MethodInsnNode && ((MethodInsnNode) n).owner.startsWith(REFLECT)) return null;
            if (!(n instanceof FieldInsnNode)) continue;
            FieldInsnNode field = (FieldInsnNode) n;
            if (!field.owner.startsWith(REFLECT)) continue;
            if (op != GETSTATIC || !REFLECTOR.equals(field.owner) || arrays != 1) return null;
            AbstractInsnNode size = step(n, true), array = size == null ? null : step(size, true);
            if (array == null || array.getOpcode() != ANEWARRAY
                    || !(size.getOpcode() >= ICONST_0 && size.getOpcode() <= ICONST_5)) return null;
            return field;
        }
        return null;
    }

    static boolean patch(ClassNode type) {
        return patch(type, UNPACK);
    }

    static boolean patch(ClassNode type, boolean unpack) {
        boolean changed = false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (n.getOpcode() != INVOKESTATIC) continue;
                MethodInsnNode call = (MethodInsnNode) n;
                if (!REFLECTOR.equals(call.owner)) continue;
                FieldInsnNode field = constant(call);
                if (field == null) continue;
                boolean event = call.desc.startsWith("(" + CONSTRUCTOR);
                if (!field.desc.equals(event ? CONSTRUCTOR : METHOD)) continue;
                String name = replacement(call.name, call.desc, field.name);
                // Forge's static armor texture hook has no array form here.
                boolean armor = name == null && call.name.equals("callString") && field.name.equals(
                        "ForgeHooksClient_getArmorTexture") && call.desc.equals("(" + METHOD + ARGS + "Ljava/lang/String;");
                if (armor) name = "armorTexture";
                if (name == null) continue;
                StringBuilder types = new StringBuilder();
                List<AbstractInsnNode> remove = unpack ? scaffolding(field, call, types) : null;
                if (remove != null && types.toString().equals(values(name))) {
                    for (AbstractInsnNode part : remove) method.instructions.remove(part);
                    call.desc = call.desc.replace(event ? CONSTRUCTOR : METHOD, OBJECT)
                            .replace("[Ljava/lang/Object;", types);
                } else if (armor) {
                    continue;
                } else {
                    call.desc = call.desc.replace(event ? CONSTRUCTOR : METHOD, OBJECT);
                }
                call.owner = TARGET;
                call.name = name;
                changed = true;
            }
        }
        return changed;
    }
}
