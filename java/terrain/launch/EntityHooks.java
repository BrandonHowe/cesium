package terrain.launch;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Bytecode hooks for Wave 1A entity optimizations:
 * - Per-frame Events latch at EntityRenderer.func_181560_a
 * - Plain-Forge RenderLivingEvent skip in RendererLivingEntity
 * - Hologram armor stand fast-path in RenderManager.func_147939_a
 * - Zero-allocation frustum check in Render.func_177071_a
 */
final class EntityHooks implements Opcodes {
    private static final String EVENTS = "terrain/vulkan/Events";
    private static final String HOLOGRAMS = "terrain/vulkan/Holograms";
    private static final String OUTLINES = HOLOGRAMS + "$Outlines";
    private static final String ENTITY_RENDERER = "net/minecraft/client/renderer/EntityRenderer";
    private static final String LIVING_RENDERER = "net/minecraft/client/renderer/entity/RendererLivingEntity";
    private static final String RENDER_MANAGER = "net/minecraft/client/renderer/entity/RenderManager";
    private static final String RENDER = "net/minecraft/client/renderer/entity/Render";
    private static final String FORGE_BUS = "net/minecraftforge/common/MinecraftForge";
    private static final String EVENT_BUS = "net/minecraftforge/fml/common/eventhandler/EventBus";
    private static final String LIVING_INIT =
            "(Lnet/minecraft/entity/EntityLivingBase;Lnet/minecraft/client/renderer/entity/RendererLivingEntity;DDD)V";
    private static final String LIVING_POST_DESC =
            "(Lnet/minecraft/entity/EntityLivingBase;Lnet/minecraft/client/renderer/entity/RendererLivingEntity;DDD)Z";

    private static final boolean NO_HOLOGRAMS = Boolean.getBoolean("nativeterrain.noHolograms");
    private static final boolean NO_EVENTS = Boolean.getBoolean("nativeterrain.noEventSkip");

    private EntityHooks() {}

    static boolean patch(ClassNode type) {
        if (ENTITY_RENDERER.equals(type.name)) return !NO_EVENTS && patchEntityRenderer(type);
        if (LIVING_RENDERER.equals(type.name)) return !NO_EVENTS && patchLivingEvents(type);
        if (RENDER_MANAGER.equals(type.name)) return !NO_HOLOGRAMS && patchRenderManager(type);
        if (RENDER.equals(type.name)) return !NO_HOLOGRAMS && patchRender(type);
        return false;
    }

    private static boolean calls(MethodNode method, String owner, String name) {
        for (AbstractInsnNode n = method.instructions.getFirst(); n != null; n = n.getNext()) {
            if (n instanceof MethodInsnNode) {
                MethodInsnNode m = (MethodInsnNode) n;
                if (owner.equals(m.owner) && name.equals(m.name)) return true;
            }
        }
        return false;
    }

    private static boolean patchEntityRenderer(ClassNode type) {
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_181560_a".equals(method.name) || !"(FJ)V".equals(method.desc)
                    || (method.access & ACC_STATIC) != 0) continue;
            if (calls(method, EVENTS, "beginFrame")) return false;
            method.instructions.insert(new MethodInsnNode(INVOKESTATIC, EVENTS, "beginFrame", "()V", false));
            return true;
        }
        return false;
    }

    private static String eventTarget(String internalName) {
        switch (internalName) {
            case "net/minecraftforge/client/event/RenderLivingEvent$Pre": return "postLivingPre";
            case "net/minecraftforge/client/event/RenderLivingEvent$Post": return "postLivingPost";
            case "net/minecraftforge/client/event/RenderLivingEvent$Specials$Pre": return "postSpecialsPre";
            case "net/minecraftforge/client/event/RenderLivingEvent$Specials$Post": return "postSpecialsPost";
            default: return null;
        }
    }

    private static AbstractInsnNode nextOp(AbstractInsnNode n) {
        do {
            n = n.getNext();
        } while (n != null && n.getOpcode() < 0 && !(n instanceof FrameNode));
        return n;
    }

    /**
     * Replace plain-Forge sites of:
     *   GETSTATIC MinecraftForge.EVENT_BUS
     *   NEW RenderLivingEvent$<Kind>
     *   DUP
     *   ALOAD entity; ALOAD this; DLOAD x; DLOAD y; DLOAD z
     *   INVOKESPECIAL RenderLivingEvent$<Kind>.<init>(EntityLivingBase, RendererLivingEntity, D, D, D)V
     *   INVOKEVIRTUAL EventBus.post(Event)Z
     * with INVOKESTATIC Events.post<Kind>(EntityLivingBase, RendererLivingEntity, D, D, D)Z.
     */
    static boolean patchLivingEvents(ClassNode type) {
        boolean changed = false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (n.getOpcode() != GETSTATIC) continue;
                FieldInsnNode bus = (FieldInsnNode) n;
                if (!FORGE_BUS.equals(bus.owner) || !"EVENT_BUS".equals(bus.name)
                        || !("L" + EVENT_BUS + ";").equals(bus.desc)) continue;
                AbstractInsnNode alloc = nextOp(bus);
                if (alloc == null || alloc.getOpcode() != NEW) continue;
                String eventType = ((TypeInsnNode) alloc).desc;
                String target = eventTarget(eventType);
                if (target == null) continue;
                AbstractInsnNode dup = nextOp(alloc);
                if (dup == null || dup.getOpcode() != DUP) continue;
                AbstractInsnNode a1 = nextOp(dup);
                AbstractInsnNode a2 = a1 == null ? null : nextOp(a1);
                AbstractInsnNode d1 = a2 == null ? null : nextOp(a2);
                AbstractInsnNode d2 = d1 == null ? null : nextOp(d1);
                AbstractInsnNode d3 = d2 == null ? null : nextOp(d2);
                AbstractInsnNode init = d3 == null ? null : nextOp(d3);
                AbstractInsnNode post = init == null ? null : nextOp(init);
                if (a1 == null || a1.getOpcode() != ALOAD || a2 == null || a2.getOpcode() != ALOAD
                        || d1 == null || d1.getOpcode() != DLOAD || d2 == null || d2.getOpcode() != DLOAD
                        || d3 == null || d3.getOpcode() != DLOAD) continue;
                if (init == null || init.getOpcode() != INVOKESPECIAL || post == null
                        || post.getOpcode() != INVOKEVIRTUAL) continue;
                MethodInsnNode ctor = (MethodInsnNode) init;
                MethodInsnNode postCall = (MethodInsnNode) post;
                if (!eventType.equals(ctor.owner) || !"<init>".equals(ctor.name)
                        || !LIVING_INIT.equals(ctor.desc)) continue;
                if (!EVENT_BUS.equals(postCall.owner) || !"post".equals(postCall.name)
                        || !"(Lnet/minecraftforge/fml/common/eventhandler/Event;)Z".equals(postCall.desc)) continue;

                method.instructions.remove(bus);
                method.instructions.remove(alloc);
                method.instructions.remove(dup);
                method.instructions.remove(init);
                method.instructions.set(postCall, new MethodInsnNode(INVOKESTATIC, EVENTS, target,
                        LIVING_POST_DESC, false));
                changed = true;
            }
        }
        return changed;
    }

    @SuppressWarnings("unchecked")
    private static boolean patchRenderManager(ClassNode type) {
        if (type.interfaces.contains(OUTLINES)) return false;
        MethodNode doRender = null;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if ("func_147939_a".equals(method.name) && "(Lnet/minecraft/entity/Entity;DDDFFZ)Z".equals(method.desc)
                    && (method.access & ACC_STATIC) == 0) {
                if (calls(method, HOLOGRAMS, "render")) return false;
                doRender = method;
                break;
            }
        }
        if (doRender == null) return false;

        type.interfaces.add(OUTLINES);
        MethodNode outlines = new MethodNode(ACC_PUBLIC | ACC_FINAL | ACC_SYNTHETIC,
                "terrain$renderOutlines", "()Z", null, null);
        outlines.instructions.add(new VarInsnNode(ALOAD, 0));
        outlines.instructions.add(new FieldInsnNode(GETFIELD, type.name, "field_178639_r", "Z"));
        outlines.instructions.add(new InsnNode(IRETURN));
        type.methods.add(outlines);

        LabelNode original = new LabelNode();
        InsnList hook = new InsnList();
        hook.add(new VarInsnNode(ALOAD, 0));
        hook.add(new VarInsnNode(ALOAD, 1));
        hook.add(new VarInsnNode(DLOAD, 2));
        hook.add(new VarInsnNode(DLOAD, 4));
        hook.add(new VarInsnNode(DLOAD, 6));
        hook.add(new VarInsnNode(FLOAD, 9));
        hook.add(new MethodInsnNode(INVOKESTATIC, HOLOGRAMS, "render",
                "(Lnet/minecraft/client/renderer/entity/RenderManager;Lnet/minecraft/entity/Entity;DDDF)Z", false));
        hook.add(new JumpInsnNode(IFEQ, original));
        hook.add(new InsnNode(ICONST_1));
        hook.add(new InsnNode(IRETURN));
        hook.add(original);
        hook.add(new FrameNode(F_SAME, 0, null, 0, null));
        doRender.instructions.insert(hook);
        return true;
    }

    private static boolean patchRender(ClassNode type) {
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_177071_a".equals(method.name)
                    || !"(Lnet/minecraft/entity/Entity;Lnet/minecraft/client/renderer/culling/ICamera;DDD)Z".equals(method.desc)
                    || (method.access & ACC_STATIC) != 0) continue;
            if (calls(method, HOLOGRAMS, "shouldRender")) return false;
            LabelNode original = new LabelNode();
            InsnList hook = new InsnList();
            hook.add(new VarInsnNode(ALOAD, 1));
            hook.add(new VarInsnNode(ALOAD, 2));
            hook.add(new VarInsnNode(DLOAD, 3));
            hook.add(new VarInsnNode(DLOAD, 5));
            hook.add(new VarInsnNode(DLOAD, 7));
            hook.add(new MethodInsnNode(INVOKESTATIC, HOLOGRAMS, "shouldRender",
                    "(Lnet/minecraft/entity/Entity;Lnet/minecraft/client/renderer/culling/ICamera;DDD)I", false));
            hook.add(new InsnNode(DUP));
            hook.add(new JumpInsnNode(IFLT, original));
            hook.add(new InsnNode(IRETURN));
            hook.add(original);
            hook.add(new FrameNode(F_SAME1, 0, null, 1, new Object[]{INTEGER}));
            hook.add(new InsnNode(POP));
            method.instructions.insert(hook);
            return true;
        }
        return false;
    }
}
