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
import org.objectweb.asm.tree.LdcInsnNode;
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
    private static final String ARMOR = "terrain/vulkan/Armor";
    private static final String ITEM_MESHES = "terrain/vulkan/ItemMeshes";
    private static final String PLAYERS = "terrain/vulkan/Players";
    private static final String BRIGHTNESS = PLAYERS + "$Brightness";
    private static final String ENTITY_LIGHT = "terrain/vulkan/EntityLight";
    private static final String LAYER_ARMOR_BASE = "net/minecraft/client/renderer/entity/layers/LayerArmorBase";
    private static final String LAYER_HELD_ITEM = "net/minecraft/client/renderer/entity/layers/LayerHeldItem";
    private static final String RENDER_GLOBAL = "net/minecraft/client/renderer/RenderGlobal";
    private static final String BLOCK_POS = "net/minecraft/util/BlockPos";
    private static final String WORLD_CLIENT = "net/minecraft/client/multiplayer/WorldClient";
    private static final String LAYER_DESC = "(Lnet/minecraft/entity/EntityLivingBase;FFFFFFF)V";

    private static final boolean NO_HOLOGRAMS = Boolean.getBoolean("nativeterrain.noHolograms");
    private static final boolean NO_EVENTS = Boolean.getBoolean("nativeterrain.noEventSkip");
    private static final boolean NO_PLAYER_EVENTS = Boolean.getBoolean("nativeterrain.noPlayerEventSkip");
    private static final boolean NO_FRAME_HOLDER = Boolean.getBoolean("nativeterrain.noFrameHolder");
    private static final boolean NO_ARMOR_FAST = Boolean.getBoolean("nativeterrain.noArmorFast")
            || Boolean.getBoolean("nativeterrain.noArmorCache");
    private static final boolean NO_HELD_FAST = Boolean.getBoolean("nativeterrain.noHeldItemFast")
            || Boolean.getBoolean("nativeterrain.noItems");
    private static final boolean NO_LAYER_SKIP = Boolean.getBoolean("nativeterrain.noLayerSkip");
    private static final boolean NO_BELOW_NAME = Boolean.getBoolean("nativeterrain.noBelowNameCache");
    private static final boolean NO_ENTITY_BLOCK_POS = Boolean.getBoolean("nativeterrain.noEntityBlockPos");

    private EntityHooks() {}

    static boolean patch(ClassNode type) {
        if (ENTITY_RENDERER.equals(type.name)) return !NO_EVENTS && patchEntityRenderer(type);
        if (LIVING_RENDERER.equals(type.name)) {
            boolean changed = !NO_EVENTS && patchLivingEvents(type);
            if (!NO_LAYER_SKIP && patchLivingLayers(type)) changed = true;
            return changed;
        }
        if (RENDER_PLAYER.equals(type.name)) {
            boolean changed = !NO_EVENTS && !NO_PLAYER_EVENTS && patchPlayerEvents(type);
            if (!NO_BELOW_NAME && patchPlayerBelowName(type)) changed = true;
            return changed;
        }
        if (LAYER_ARMOR_BASE.equals(type.name)) return !NO_ARMOR_FAST && patchLayerArmorBase(type);
        if (LAYER_HELD_ITEM.equals(type.name)) return !NO_HELD_FAST && patchLayerHeldItem(type);
        if (RENDER_GLOBAL.equals(type.name)) return !NO_ENTITY_BLOCK_POS && patchRenderGlobal(type);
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

    /**
     * Hook LayerArmorBase.func_177141_a at entry to invoke Armor.renderLayer.
     * Installed after VulkanHooks.armorLayer so fast returns exit before
     * beginArmorLayer without leaving layerDepth unbalanced.
     */
    static boolean patchLayerArmorBase(ClassNode type) {
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_177141_a".equals(method.name) || !LAYER_DESC.equals(method.desc)
                    || (method.access & ACC_STATIC) != 0) continue;
            if (calls(method, ARMOR, "renderLayer")) return false;
            LabelNode original = new LabelNode();
            InsnList hook = new InsnList();
            hook.add(new VarInsnNode(ALOAD, 0));
            hook.add(new VarInsnNode(ALOAD, 1));
            for (int v = 2; v <= 8; ++v) hook.add(new VarInsnNode(FLOAD, v));
            hook.add(new MethodInsnNode(INVOKESTATIC, ARMOR, "renderLayer",
                    "(L" + LAYER_ARMOR_BASE + ";Lnet/minecraft/entity/EntityLivingBase;FFFFFFF)Z", false));
            hook.add(new JumpInsnNode(IFEQ, original));
            hook.add(new InsnNode(RETURN));
            hook.add(original);
            hook.add(new FrameNode(F_SAME, 0, null, 0, null));
            method.instructions.insert(hook);
            return true;
        }
        return false;
    }

    /**
     * Hook LayerHeldItem.func_177141_a at entry to invoke ItemMeshes.renderHeldItem.
     */
    static boolean patchLayerHeldItem(ClassNode type) {
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_177141_a".equals(method.name) || !LAYER_DESC.equals(method.desc)
                    || (method.access & ACC_STATIC) != 0) continue;
            if (calls(method, ITEM_MESHES, "renderHeldItem")) return false;
            LabelNode original = new LabelNode();
            InsnList hook = new InsnList();
            hook.add(new VarInsnNode(ALOAD, 0));
            hook.add(new VarInsnNode(ALOAD, 1));
            hook.add(new MethodInsnNode(INVOKESTATIC, ITEM_MESHES, "renderHeldItem",
                    "(L" + LAYER_HELD_ITEM + ";Lnet/minecraft/entity/EntityLivingBase;)Z", false));
            hook.add(new JumpInsnNode(IFEQ, original));
            hook.add(new InsnNode(RETURN));
            hook.add(original);
            hook.add(new FrameNode(F_SAME, 0, null, 0, null));
            method.instructions.insert(hook);
            return true;
        }
        return false;
    }

    /**
     * Implement Players$Brightness on RendererLivingEntity and hook
     * func_177093_a (renderLayers) to fast-skip inert stock layers.
     */
    @SuppressWarnings("unchecked")
    static boolean patchLivingLayers(ClassNode type) {
        if (type.interfaces.contains(BRIGHTNESS)) return false;
        MethodNode renderLayers = null;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if ("func_177093_a".equals(method.name) && LAYER_DESC.equals(method.desc)
                    && (method.access & ACC_STATIC) == 0) {
                if (calls(method, PLAYERS, "renderLayers")) return false;
                renderLayers = method;
                break;
            }
        }
        if (renderLayers == null) return false;

        type.interfaces.add(BRIGHTNESS);

        MethodNode setBright = new MethodNode(ACC_PUBLIC | ACC_FINAL | ACC_SYNTHETIC,
                "terrain$setBrightness", "(Lnet/minecraft/entity/EntityLivingBase;FZ)Z", null, null);
        setBright.instructions.add(new VarInsnNode(ALOAD, 0));
        setBright.instructions.add(new VarInsnNode(ALOAD, 1));
        setBright.instructions.add(new VarInsnNode(FLOAD, 2));
        setBright.instructions.add(new VarInsnNode(ILOAD, 3));
        setBright.instructions.add(new MethodInsnNode(INVOKEVIRTUAL, type.name, "func_177092_a",
                "(Lnet/minecraft/entity/EntityLivingBase;FZ)Z", false));
        setBright.instructions.add(new InsnNode(IRETURN));
        type.methods.add(setBright);

        MethodNode unsetBright = new MethodNode(ACC_PUBLIC | ACC_FINAL | ACC_SYNTHETIC,
                "terrain$unsetBrightness", "()V", null, null);
        unsetBright.instructions.add(new VarInsnNode(ALOAD, 0));
        unsetBright.instructions.add(new MethodInsnNode(INVOKEVIRTUAL, type.name, "func_177091_f", "()V", false));
        unsetBright.instructions.add(new InsnNode(RETURN));
        type.methods.add(unsetBright);

        MethodNode layers = new MethodNode(ACC_PUBLIC | ACC_FINAL | ACC_SYNTHETIC,
                "terrain$layers", "()Ljava/util/List;", null, null);
        layers.instructions.add(new VarInsnNode(ALOAD, 0));
        layers.instructions.add(new FieldInsnNode(GETFIELD, type.name, "field_177097_h", "Ljava/util/List;"));
        layers.instructions.add(new InsnNode(ARETURN));
        type.methods.add(layers);

        LabelNode original = new LabelNode();
        InsnList hook = new InsnList();
        hook.add(new VarInsnNode(ALOAD, 0));
        hook.add(new VarInsnNode(ALOAD, 1));
        for (int v = 2; v <= 8; ++v) hook.add(new VarInsnNode(FLOAD, v));
        hook.add(new MethodInsnNode(INVOKESTATIC, PLAYERS, "renderLayers",
                "(L" + LIVING_RENDERER + ";Lnet/minecraft/entity/EntityLivingBase;FFFFFFF)Z", false));
        hook.add(new JumpInsnNode(IFEQ, original));
        hook.add(new InsnNode(RETURN));
        hook.add(original);
        hook.add(new FrameNode(F_SAME, 0, null, 0, null));
        renderLayers.instructions.insert(hook);
        return true;
    }

    /**
     * Replace RenderPlayer.func_177069_a's StringBuilder formatting of
     * {@code score.func_96652_c() + " " + objective.func_96678_d()} with
     * {@code Players.belowNameLabel(score.func_96652_c(), objective.func_96678_d())}.
     */
    static boolean patchPlayerBelowName(ClassNode type) {
        boolean changed = false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_177069_a".equals(method.name)
                    || !"(Lnet/minecraft/client/entity/AbstractClientPlayer;DDDLjava/lang/String;FD)V".equals(method.desc)) {
                continue;
            }
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (n.getOpcode() != NEW || !"java/lang/StringBuilder".equals(((TypeInsnNode) n).desc)) continue;
                AbstractInsnNode dup = nextOp(n);
                AbstractInsnNode init = dup == null ? null : nextOp(dup);
                AbstractInsnNode loadScore = init == null ? null : nextOp(init);
                AbstractInsnNode getPoints = loadScore == null ? null : nextOp(loadScore);
                AbstractInsnNode appInt = getPoints == null ? null : nextOp(getPoints);
                AbstractInsnNode space = appInt == null ? null : nextOp(appInt);
                AbstractInsnNode appSpace = space == null ? null : nextOp(space);
                AbstractInsnNode loadObj = appSpace == null ? null : nextOp(appSpace);
                AbstractInsnNode getDisp = loadObj == null ? null : nextOp(loadObj);
                AbstractInsnNode appDisp = getDisp == null ? null : nextOp(getDisp);
                AbstractInsnNode toStr = appDisp == null ? null : nextOp(appDisp);
                if (dup == null || dup.getOpcode() != DUP
                        || init == null || init.getOpcode() != INVOKESPECIAL
                        || loadScore == null || loadScore.getOpcode() != ALOAD
                        || getPoints == null || getPoints.getOpcode() != INVOKEVIRTUAL
                        || appInt == null || appInt.getOpcode() != INVOKEVIRTUAL
                        || !(space instanceof LdcInsnNode) || !" ".equals(((LdcInsnNode) space).cst)
                        || appSpace == null || appSpace.getOpcode() != INVOKEVIRTUAL
                        || loadObj == null || loadObj.getOpcode() != ALOAD
                        || getDisp == null || getDisp.getOpcode() != INVOKEVIRTUAL
                        || appDisp == null || appDisp.getOpcode() != INVOKEVIRTUAL
                        || toStr == null || toStr.getOpcode() != INVOKEVIRTUAL) {
                    continue;
                }
                MethodInsnNode mInit = (MethodInsnNode) init;
                MethodInsnNode mPoints = (MethodInsnNode) getPoints;
                MethodInsnNode mAppInt = (MethodInsnNode) appInt;
                MethodInsnNode mAppSpace = (MethodInsnNode) appSpace;
                MethodInsnNode mDisp = (MethodInsnNode) getDisp;
                MethodInsnNode mAppDisp = (MethodInsnNode) appDisp;
                MethodInsnNode mToStr = (MethodInsnNode) toStr;
                if (!"java/lang/StringBuilder".equals(mInit.owner) || !"<init>".equals(mInit.name)
                        || !"()V".equals(mInit.desc)) continue;
                if (!"net/minecraft/scoreboard/Score".equals(mPoints.owner) || !"func_96652_c".equals(mPoints.name)
                        || !"()I".equals(mPoints.desc)) continue;
                if (!"java/lang/StringBuilder".equals(mAppInt.owner) || !"append".equals(mAppInt.name)
                        || !"(I)Ljava/lang/StringBuilder;".equals(mAppInt.desc)) continue;
                if (!"java/lang/StringBuilder".equals(mAppSpace.owner) || !"append".equals(mAppSpace.name)
                        || !"(Ljava/lang/String;)Ljava/lang/StringBuilder;".equals(mAppSpace.desc)) continue;
                if (!"net/minecraft/scoreboard/ScoreObjective".equals(mDisp.owner) || !"func_96678_d".equals(mDisp.name)
                        || !"()Ljava/lang/String;".equals(mDisp.desc)) continue;
                if (!"java/lang/StringBuilder".equals(mAppDisp.owner) || !"append".equals(mAppDisp.name)
                        || !"(Ljava/lang/String;)Ljava/lang/StringBuilder;".equals(mAppDisp.desc)) continue;
                if (!"java/lang/StringBuilder".equals(mToStr.owner) || !"toString".equals(mToStr.name)
                        || !"()Ljava/lang/String;".equals(mToStr.desc)) continue;

                method.instructions.remove(n);
                method.instructions.remove(dup);
                method.instructions.remove(init);
                method.instructions.remove(appInt);
                method.instructions.remove(space);
                method.instructions.remove(appSpace);
                method.instructions.remove(appDisp);
                method.instructions.set(toStr, new MethodInsnNode(INVOKESTATIC, PLAYERS, "belowNameLabel",
                        "(ILjava/lang/String;)Ljava/lang/String;", false));
                changed = true;
            }
        }
        return changed;
    }

    /**
     * Replace {@code this.theWorld.isBlockLoaded(new BlockPos(entity))} in
     * RenderGlobal.func_180446_a with {@code EntityLight.entityBlockLoaded(world, entity)},
     * eliminating one BlockPos allocation per rendered entity every frame.
     */
    static boolean patchRenderGlobal(ClassNode type) {
        boolean changed = false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_180446_a".equals(method.name)
                    || !"(Lnet/minecraft/entity/Entity;Lnet/minecraft/client/renderer/culling/ICamera;F)V".equals(method.desc)) {
                continue;
            }
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (n.getOpcode() != NEW || !BLOCK_POS.equals(((TypeInsnNode) n).desc)) continue;
                AbstractInsnNode dup = nextOp(n);
                AbstractInsnNode loadEntity = dup == null ? null : nextOp(dup);
                AbstractInsnNode init = loadEntity == null ? null : nextOp(loadEntity);
                AbstractInsnNode call = init == null ? null : nextOp(init);
                if (dup == null || dup.getOpcode() != DUP
                        || loadEntity == null || loadEntity.getOpcode() != ALOAD
                        || init == null || init.getOpcode() != INVOKESPECIAL
                        || call == null || call.getOpcode() != INVOKEVIRTUAL) {
                    continue;
                }
                MethodInsnNode mInit = (MethodInsnNode) init;
                MethodInsnNode mCall = (MethodInsnNode) call;
                if (!BLOCK_POS.equals(mInit.owner) || !"<init>".equals(mInit.name)
                        || !"(Lnet/minecraft/entity/Entity;)V".equals(mInit.desc)) continue;
                if (!WORLD_CLIENT.equals(mCall.owner) || !"func_175667_e".equals(mCall.name)
                        || !"(Lnet/minecraft/util/BlockPos;)Z".equals(mCall.desc)) continue;

                method.instructions.remove(n);
                method.instructions.remove(dup);
                method.instructions.remove(init);
                method.instructions.set(call, new MethodInsnNode(INVOKESTATIC, ENTITY_LIGHT, "entityBlockLoaded",
                        "(L" + WORLD_CLIENT + ";Lnet/minecraft/entity/Entity;)Z", false));
                changed = true;
            }
        }
        return changed;
    }
}
