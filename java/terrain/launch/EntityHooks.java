package terrain.launch;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Bytecode hooks for Wave 1A entity optimizations:
 * - Per-frame Events latch at EntityRenderer.func_181560_a
 * - Plain-Forge RenderLivingEvent skip in RendererLivingEntity
 * - Hologram armor stand fast-path in RenderManager.func_147939_a
 * - Zero-allocation frustum check in Render.func_177071_a
 * - RenderPlayerEvent skip in RenderPlayer.func_76986_a
 * - Shared item holder in RenderItemFrame.func_82402_b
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

    private static final String RENDER_PLAYER = "net/minecraft/client/renderer/entity/RenderPlayer";
    private static final String PLAYER_INIT =
            "(Lnet/minecraft/entity/player/EntityPlayer;Lnet/minecraft/client/renderer/entity/RenderPlayer;FDDD)V";
    private static final String PLAYER_POST_DESC =
            "(Lnet/minecraft/entity/player/EntityPlayer;Lnet/minecraft/client/renderer/entity/RenderPlayer;FDDD)Z";
    private static final String ITEM_FRAME = "net/minecraft/client/renderer/tileentity/RenderItemFrame";
    private static final String ENTITY_ITEM = "net/minecraft/entity/item/EntityItem";
    private static final String ENTITY_ITEM_INIT = "(Lnet/minecraft/world/World;DDDLnet/minecraft/item/ItemStack;)V";
    private static final String FRAMES = "terrain/vulkan/Frames";

    private static final boolean NO_HOLOGRAMS = Boolean.getBoolean("nativeterrain.noHolograms");
    private static final boolean NO_EVENTS = Boolean.getBoolean("nativeterrain.noEventSkip");
    private static final boolean NO_PLAYER_EVENTS = Boolean.getBoolean("nativeterrain.noPlayerEventSkip");
    private static final boolean NO_FRAME_HOLDER = Boolean.getBoolean("nativeterrain.noFrameHolder");

    private EntityHooks() {}

    static boolean patch(ClassNode type) {
        if (ENTITY_RENDERER.equals(type.name)) return !NO_EVENTS && patchEntityRenderer(type);
        if (LIVING_RENDERER.equals(type.name)) return !NO_EVENTS && patchLivingEvents(type);
        if (RENDER_PLAYER.equals(type.name)) return !NO_EVENTS && !NO_PLAYER_EVENTS && patchPlayerEvents(type);
        if (ITEM_FRAME.equals(type.name)) return !NO_FRAME_HOLDER && patchItemFrame(type);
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

    /**
     * RenderPlayer.func_76986_a posts, on plain Forge and on OptiFine M5 alike:
     *   GETSTATIC MinecraftForge.EVENT_BUS
     *   NEW RenderPlayerEvent$Pre|Post
     *   DUP
     *   ALOAD player; ALOAD this; FLOAD partialTicks; DLOAD x; DLOAD y; DLOAD z
     *   INVOKESPECIAL <init>(EntityPlayer, RenderPlayer, F, D, D, D)V
     *   INVOKEVIRTUAL EventBus.post(Event)Z
     * The arguments stay on the stack and Events.postPlayerPre|Post takes them.
     */
    static boolean patchPlayerEvents(ClassNode type) {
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
                String target = "net/minecraftforge/client/event/RenderPlayerEvent$Pre".equals(eventType)
                        ? "postPlayerPre"
                        : "net/minecraftforge/client/event/RenderPlayerEvent$Post".equals(eventType)
                                ? "postPlayerPost" : null;
                if (target == null) continue;
                AbstractInsnNode dup = nextOp(alloc);
                if (dup == null || dup.getOpcode() != DUP) continue;
                int[] loads = {ALOAD, ALOAD, FLOAD, DLOAD, DLOAD, DLOAD};
                AbstractInsnNode at = dup;
                boolean plain = true;
                for (int load : loads) {
                    at = nextOp(at);
                    if (at == null || at.getOpcode() != load) {
                        plain = false;
                        break;
                    }
                }
                if (!plain) continue;
                AbstractInsnNode init = nextOp(at);
                AbstractInsnNode post = init == null ? null : nextOp(init);
                if (init == null || init.getOpcode() != INVOKESPECIAL || post == null
                        || post.getOpcode() != INVOKEVIRTUAL) continue;
                MethodInsnNode ctor = (MethodInsnNode) init;
                MethodInsnNode postCall = (MethodInsnNode) post;
                if (!eventType.equals(ctor.owner) || !"<init>".equals(ctor.name)
                        || !PLAYER_INIT.equals(ctor.desc)) continue;
                if (!EVENT_BUS.equals(postCall.owner) || !"post".equals(postCall.name)
                        || !"(Lnet/minecraftforge/fml/common/eventhandler/Event;)Z".equals(postCall.desc)) continue;

                method.instructions.remove(bus);
                method.instructions.remove(alloc);
                method.instructions.remove(dup);
                method.instructions.remove(init);
                method.instructions.set(postCall, new MethodInsnNode(INVOKESTATIC, EVENTS, target,
                        PLAYER_POST_DESC, false));
                changed = true;
            }
        }
        return changed;
    }

    /**
     * RenderItemFrame.func_82402_b wraps the framed stack in a new EntityItem
     * for every frame it draws, only to hand it to the item renderer:
     *   NEW EntityItem; DUP; world; DCONST_0 x3; stack
     *   INVOKESPECIAL EntityItem.<init>(World, D, D, D, ItemStack)V
     *   ASTORE holder
     * The holder may be shared between frames only while it stays inside this
     * method, read through func_92059_d and written through field_70290_d.
     * Any other use of the local leaves the method as it is.
     */
    static boolean patchItemFrame(ClassNode type) {
        boolean changed = false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_82402_b".equals(method.name)
                    || !"(Lnet/minecraft/entity/item/EntityItemFrame;)V".equals(method.desc)) continue;
            TypeInsnNode alloc = null;
            MethodInsnNode init = null;
            int allocations = 0;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (n.getOpcode() == NEW && ENTITY_ITEM.equals(((TypeInsnNode) n).desc)) {
                    alloc = (TypeInsnNode) n;
                    ++allocations;
                } else if (n.getOpcode() == INVOKESPECIAL) {
                    MethodInsnNode call = (MethodInsnNode) n;
                    if (ENTITY_ITEM.equals(call.owner) && "<init>".equals(call.name)) {
                        if (!ENTITY_ITEM_INIT.equals(call.desc)) return false;
                        init = call;
                    }
                }
            }
            if (allocations != 1 || init == null) continue;
            AbstractInsnNode dup = nextOp(alloc);
            AbstractInsnNode store = nextOp(init);
            if (dup == null || dup.getOpcode() != DUP || store == null || store.getOpcode() != ASTORE) continue;
            int local = ((VarInsnNode) store).var;
            if (!holderStaysLocal(method, local, store)) continue;
            method.instructions.remove(alloc);
            method.instructions.remove(dup);
            method.instructions.set(init, new MethodInsnNode(INVOKESTATIC, FRAMES, "holder",
                    "(Lnet/minecraft/world/World;DDDLnet/minecraft/item/ItemStack;)L" + ENTITY_ITEM + ";", false));
            changed = true;
        }
        return changed;
    }

    /**
     * True when every read of the local after the holder is stored is consumed
     * at once by EntityItem.func_92059_d() or, after one float constant, by a
     * write to EntityItem.field_70290_d, and nothing stores to it again. The
     * compiler gives the slot to other variables before the holder exists, so
     * earlier code counts only if a later jump or handler can reach back to it.
     */
    private static boolean holderStaysLocal(MethodNode method, int local, AbstractInsnNode store) {
        InsnList code = method.instructions;
        int from = code.indexOf(store);
        for (Object raw : method.tryCatchBlocks) {
            TryCatchBlockNode block = (TryCatchBlockNode) raw;
            if (code.indexOf(block.handler) < from && code.indexOf(block.end) > from) return false;
        }
        for (AbstractInsnNode n = store.getNext(); n != null; n = n.getNext()) {
            if (n instanceof JumpInsnNode && code.indexOf(((JumpInsnNode) n).label) < from) return false;
            if (n instanceof TableSwitchInsnNode || n instanceof LookupSwitchInsnNode) return false;
            if (n instanceof IincInsnNode && ((IincInsnNode) n).var == local) return false;
            if (!(n instanceof VarInsnNode) || ((VarInsnNode) n).var != local) continue;
            if (n.getOpcode() != ALOAD) return false;
            AbstractInsnNode use = nextOp(n);
            if (use == null) return false;
            if (use.getOpcode() == INVOKEVIRTUAL) {
                MethodInsnNode call = (MethodInsnNode) use;
                if (ENTITY_ITEM.equals(call.owner) && "func_92059_d".equals(call.name)
                        && "()Lnet/minecraft/item/ItemStack;".equals(call.desc)) continue;
                return false;
            }
            if (use.getOpcode() != FCONST_0 && use.getOpcode() != FCONST_1 && use.getOpcode() != FCONST_2
                    && use.getOpcode() != LDC) return false;
            AbstractInsnNode put = nextOp(use);
            if (put == null || put.getOpcode() != PUTFIELD) return false;
            FieldInsnNode field = (FieldInsnNode) put;
            if (!ENTITY_ITEM.equals(field.owner) || !"field_70290_d".equals(field.name)
                    || !"F".equals(field.desc)) return false;
        }
        return true;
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
