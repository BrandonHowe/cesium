package terrain.launch;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Bytecode hooks for Wave 6A + Wave 8B:
 * - World.func_72903_x + WorldClient.func_147456_g active-chunk cache & resumable iterator (-Dnativeterrain.noActiveChunkCache=true)
 * - World.func_72945_a zero-alloc entity collision scan (-Dnativeterrain.noFastCollision=true)
 * - EffectRenderer.func_178925_a O(N) in-place particle compaction (-Dnativeterrain.noFastParticleTick=true)
 * - FontRenderer.func_78255_a zero-alloc § format code lookup (-Dnativeterrain.noFontAllocFix=true)
 * - WorldRenderer.func_181674_a zero-box stable primitive sort (-Dnativeterrain.noFastQuadSort=true)
 * - EntityArmorStand.func_70071_h_ stationary client stand fast-path (-Dnativeterrain.noStandTickFast=true)
 */
final class TickHooks implements Opcodes {
    private static final String OPT = "terrain/client/TickOpt";
    private static final String WORLD = "net/minecraft/world/World";
    private static final String WORLD_CLIENT = "net/minecraft/client/multiplayer/WorldClient";
    private static final String EFFECT_RENDERER = "net/minecraft/client/particle/EffectRenderer";
    private static final String ENTITY_FX = "net/minecraft/client/particle/EntityFX";
    private static final String GUI_NEW_CHAT = "net/minecraft/client/gui/GuiNewChat";
    private static final String CHAT_LINE = "net/minecraft/client/gui/ChatLine";
    private static final String CHAT_COMPONENT = "net/minecraft/util/IChatComponent";
    private static final String GUI_INGAME = "net/minecraft/client/gui/GuiIngame";
    private static final String BOSS_STATUS = "net/minecraft/entity/boss/BossStatus";
    private static final String BOSS_DISPLAY = "net/minecraft/entity/boss/IBossDisplayData";
    private static final String ENTITY = "net/minecraft/entity/Entity";
    private static final String AABB = "net/minecraft/util/AxisAlignedBB";
    private static final String FONT = "net/minecraft/client/gui/FontRenderer";
    private static final String WORLD_RENDERER = "net/minecraft/client/renderer/WorldRenderer";
    private static final String ARMOR_STAND = "net/minecraft/entity/item/EntityArmorStand";
    private static final String LIVING = "net/minecraft/entity/EntityLivingBase";
    private static final String PROFILER = "net/minecraft/profiler/Profiler";
    private static final String FORMAT_CODES = "0123456789abcdefklmnor";
    private static final String SPRITES = "[Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;";

    private TickHooks() {}

    static boolean targets(String mappedName) {
        if ("net.minecraft.world.World".equals(mappedName))
            return !Boolean.getBoolean("nativeterrain.noActiveChunkCache")
                    || !Boolean.getBoolean("nativeterrain.noFastCollision");
        if ("net.minecraft.client.multiplayer.WorldClient".equals(mappedName))
            return !Boolean.getBoolean("nativeterrain.noActiveChunkCache");
        if ("net.minecraft.client.particle.EffectRenderer".equals(mappedName))
            return !Boolean.getBoolean("nativeterrain.noFastParticleTick");
        if ("net.minecraft.client.particle.EntityFX".equals(mappedName))
            return !Boolean.getBoolean("nativeterrain.noFastParticleLight");
        if ("net.minecraft.client.gui.GuiNewChat".equals(mappedName))
            return !Boolean.getBoolean("nativeterrain.noChatTextCache");
        if ("net.minecraft.client.gui.GuiIngame".equals(mappedName))
            return !Boolean.getBoolean("nativeterrain.noFastScoreboard");
        if ("net.minecraft.entity.boss.BossStatus".equals(mappedName))
            return !Boolean.getBoolean("nativeterrain.noBossNameCache");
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
            boolean changed = false;
            if (!Boolean.getBoolean("nativeterrain.noActiveChunkCache")) changed |= patchWorldActiveChunks(type);
            if (!Boolean.getBoolean("nativeterrain.noFastCollision")) changed |= patchWorldCollisions(type);
            return changed;
        }
        if (WORLD_CLIENT.equals(type.name)) {
            if (Boolean.getBoolean("nativeterrain.noActiveChunkCache")) return false;
            boolean changed = patchWorldClientRetain(type);
            changed |= patchWorldClientIterator(type);
            return changed;
        }
        if (EFFECT_RENDERER.equals(type.name)) {
            return !Boolean.getBoolean("nativeterrain.noFastParticleTick") && patchEffectRendererLayer(type);
        }
        if (ENTITY_FX.equals(type.name)) {
            return !Boolean.getBoolean("nativeterrain.noFastParticleLight") && patchParticleLight(type);
        }
        if (GUI_NEW_CHAT.equals(type.name)) {
            return !Boolean.getBoolean("nativeterrain.noChatTextCache") && patchGuiNewChat(type);
        }
        if (GUI_INGAME.equals(type.name)) {
            return !Boolean.getBoolean("nativeterrain.noFastScoreboard") && patchGuiIngameScoreboard(type);
        }
        if (BOSS_STATUS.equals(type.name)) {
            return !Boolean.getBoolean("nativeterrain.noBossNameCache") && patchBossStatus(type);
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

    static boolean patchWorldClientIterator(ClassNode type) {
        if (!WORLD_CLIENT.equals(type.name)) return false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_147456_g".equals(method.name) || !"()V".equals(method.desc)) continue;
            if (callsOpt(method, "activeChunkIterator")) return false;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (!isCall(n, INVOKEINTERFACE, "java/util/Set", "iterator", "()Ljava/util/Iterator;")) continue;
                AbstractInsnNode m1 = step(n, -1);
                AbstractInsnNode m2 = step(n, -2);
                AbstractInsnNode m3 = step(n, -3);
                AbstractInsnNode m4 = step(n, -4);
                if (!(m1 instanceof FieldInsnNode) || m1.getOpcode() != GETFIELD
                        || !isLocal(m2, ALOAD, 0)
                        || m3 == null || m3.getOpcode() != ISTORE
                        || m4 == null || m4.getOpcode() != ICONST_0) continue;
                FieldInsnNode activeField = (FieldInsnNode) m1;
                if (!"field_72993_I".equals(activeField.name) || !"Ljava/util/Set;".equals(activeField.desc)
                        || (!WORLD_CLIENT.equals(activeField.owner) && !WORLD.equals(activeField.owner))) continue;

                InsnList extra = new InsnList();
                extra.add(new VarInsnNode(ALOAD, 0));
                extra.add(new FieldInsnNode(GETFIELD, WORLD_CLIENT, "field_73038_N", "Ljava/util/Set;"));
                extra.add(new VarInsnNode(ALOAD, 0));
                method.instructions.insertBefore(n, extra);
                method.instructions.set(n, new MethodInsnNode(INVOKESTATIC, OPT, "activeChunkIterator",
                        "(Ljava/util/Set;Ljava/util/Set;L" + WORLD_CLIENT + ";)Ljava/util/Iterator;", false));
                return true;
            }
        }
        return false;
    }

    // ---- 1C. World.func_72945_a (getCollidingBoundingBoxes) ----

    static boolean patchWorldCollisions(ClassNode type) {
        if (!WORLD.equals(type.name)) return false;
        String desc = "(L" + ENTITY + ";L" + AABB + ";)Ljava/util/List;";
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_72945_a".equals(method.name) || !desc.equals(method.desc)) continue;
            if (callsOpt(method, "appendEntityCollisionBoxes")) return false;
            if (method.tryCatchBlocks != null && !method.tryCatchBlocks.isEmpty()) return false;

            AbstractInsnNode tailStart = null;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (!(n instanceof LdcInsnNode) || !Double.valueOf(0.25D).equals(((LdcInsnNode) n).cst)) continue;
                AbstractInsnNode n1 = step(n, 1);
                if (!(n1 instanceof VarInsnNode) || n1.getOpcode() != DSTORE) continue;
                int dVar = ((VarInsnNode) n1).var;
                if (!isLocal(step(n, 2), ALOAD, 0)
                        || !isLocal(step(n, 3), ALOAD, 1)
                        || !isLocal(step(n, 4), ALOAD, 2)
                        || !isLocal(step(n, 5), DLOAD, dVar)
                        || !isLocal(step(n, 6), DLOAD, dVar)
                        || !isLocal(step(n, 7), DLOAD, dVar)
                        || !isCall(step(n, 8), INVOKEVIRTUAL, AABB, "func_72314_b", "(DDD)L" + AABB + ";")
                        || !isCall(step(n, 9), INVOKEVIRTUAL, WORLD, "func_72839_b",
                                "(L" + ENTITY + ";L" + AABB + ";)Ljava/util/List;")
                        || step(n, 10) == null || step(n, 10).getOpcode() != ASTORE) continue;
                tailStart = n;
                break;
            }
            if (tailStart == null) return false;

            // Ensure tail ends cleanly with ALOAD 3; ARETURN and no early returns exist in the tail.
            AbstractInsnNode lastOp = null;
            AbstractInsnNode prevOp = null;
            int returns = 0;
            for (AbstractInsnNode n = tailStart; n != null; n = n.getNext()) {
                int op = n.getOpcode();
                if (op >= 0) {
                    prevOp = lastOp;
                    lastOp = n;
                    if (op == ARETURN || op == RETURN || op == ATHROW) returns++;
                }
            }
            if (returns != 1 || lastOp == null || lastOp.getOpcode() != ARETURN || !isLocal(prevOp, ALOAD, 3)) {
                return false;
            }

            InsnList replacement = new InsnList();
            replacement.add(new VarInsnNode(ALOAD, 0));
            replacement.add(new VarInsnNode(ALOAD, 1));
            replacement.add(new VarInsnNode(ALOAD, 2));
            replacement.add(new VarInsnNode(ALOAD, 3));
            replacement.add(new MethodInsnNode(INVOKESTATIC, OPT, "appendEntityCollisionBoxes",
                    "(L" + WORLD + ";L" + ENTITY + ";L" + AABB + ";Ljava/util/List;)V", false));
            replacement.add(new VarInsnNode(ALOAD, 3));
            replacement.add(new InsnNode(ARETURN));

            method.instructions.insertBefore(tailStart, replacement);
            AbstractInsnNode cur = tailStart;
            while (cur != null) {
                AbstractInsnNode next = cur.getNext();
                method.instructions.remove(cur);
                cur = next;
            }
            if (method.localVariables != null) method.localVariables.clear();
            return true;
        }
        return false;
    }

    // ---- 1D. EffectRenderer.func_178925_a (updateEffectAlphaLayer) ----

    static boolean patchEffectRendererLayer(ClassNode type) {
        if (!EFFECT_RENDERER.equals(type.name)) return false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_178925_a".equals(method.name) || !"(Ljava/util/List;)V".equals(method.desc)) continue;
            if (callsOpt(method, "compactDeadParticles")) return false;

            boolean callsTick = false;
            boolean callsRemoveAll = false;
            boolean readsIsDead = false;
            boolean hasTimeout = false;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (isCall(n, INVOKESPECIAL, EFFECT_RENDERER, "func_178923_d", "(L" + ENTITY_FX + ";)V"))
                    callsTick = true;
                if (isCall(n, INVOKEINTERFACE, "java/util/List", "removeAll", "(Ljava/util/Collection;)Z"))
                    callsRemoveAll = true;
                if (isField(n, GETFIELD, ENTITY_FX, "field_70128_L", "Z"))
                    readsIsDead = true;
                if (isCall(n, INVOKESTATIC, "java/lang/System", "currentTimeMillis", "()J"))
                    hasTimeout = true;
            }
            if (!callsTick || !callsRemoveAll || !readsIsDead) return false;

            InsnList code = new InsnList();
            if (!hasTimeout) {
                // Vanilla shape: zero-alloc loop + single O(N) in-place compaction when any particle died.
                LabelNode nonEmpty = new LabelNode();
                LabelNode loop = new LabelNode();
                LabelNode next = new LabelNode();
                LabelNode afterLoop = new LabelNode();
                LabelNode done = new LabelNode();

                code.add(new VarInsnNode(ALOAD, 1));
                code.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/List", "isEmpty", "()Z", true));
                code.add(new JumpInsnNode(IFEQ, nonEmpty));
                code.add(new InsnNode(RETURN));

                code.add(nonEmpty);
                code.add(new FrameNode(F_SAME, 0, null, 0, null));
                code.add(new InsnNode(ICONST_0));
                code.add(new VarInsnNode(ISTORE, 2)); // anyDead = false
                code.add(new InsnNode(ICONST_0));
                code.add(new VarInsnNode(ISTORE, 3)); // i = 0

                code.add(loop);
                code.add(new FrameNode(F_APPEND, 2, new Object[] {INTEGER, INTEGER}, 0, null));
                code.add(new VarInsnNode(ILOAD, 3));
                code.add(new VarInsnNode(ALOAD, 1));
                code.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/List", "size", "()I", true));
                code.add(new JumpInsnNode(IF_ICMPGE, afterLoop));
                code.add(new VarInsnNode(ALOAD, 1));
                code.add(new VarInsnNode(ILOAD, 3));
                code.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/List", "get", "(I)Ljava/lang/Object;", true));
                code.add(new TypeInsnNode(CHECKCAST, ENTITY_FX));
                code.add(new VarInsnNode(ASTORE, 4));
                code.add(new VarInsnNode(ALOAD, 0));
                code.add(new VarInsnNode(ALOAD, 4));
                code.add(new MethodInsnNode(INVOKESPECIAL, EFFECT_RENDERER, "func_178923_d",
                        "(L" + ENTITY_FX + ";)V", false));
                code.add(new VarInsnNode(ALOAD, 4));
                code.add(new FieldInsnNode(GETFIELD, ENTITY_FX, "field_70128_L", "Z"));
                code.add(new JumpInsnNode(IFEQ, next));
                code.add(new InsnNode(ICONST_1));
                code.add(new VarInsnNode(ISTORE, 2));

                code.add(next);
                code.add(new FrameNode(F_SAME, 0, null, 0, null));
                code.add(new IincInsnNode(3, 1));
                code.add(new JumpInsnNode(GOTO, loop));

                code.add(afterLoop);
                code.add(new FrameNode(F_CHOP, 1, null, 0, null));
                code.add(new VarInsnNode(ILOAD, 2));
                code.add(new JumpInsnNode(IFEQ, done));
                code.add(new VarInsnNode(ALOAD, 1));
                code.add(new MethodInsnNode(INVOKESTATIC, OPT, "compactDeadParticles", "(Ljava/util/List;)V", false));

                code.add(done);
                code.add(new FrameNode(F_SAME, 0, null, 0, null));
                code.add(new InsnNode(RETURN));
            } else {
                // OptiFine M5 shape: preserves 20ms safety budget (checked every 64 particles instead of every particle)
                // and replaces dead-list + removeAll with single O(N) compaction.
                LabelNode nonEmpty = new LabelNode();
                LabelNode loop = new LabelNode();
                LabelNode checkTime = new LabelNode();
                LabelNode next = new LabelNode();
                LabelNode afterLoop = new LabelNode();
                LabelNode compact = new LabelNode();
                LabelNode done = new LabelNode();

                code.add(new VarInsnNode(ALOAD, 1));
                code.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/List", "size", "()I", true));
                code.add(new VarInsnNode(ISTORE, 2)); // remaining
                code.add(new VarInsnNode(ILOAD, 2));
                code.add(new JumpInsnNode(IFNE, nonEmpty));
                code.add(new InsnNode(RETURN));

                code.add(nonEmpty);
                code.add(new FrameNode(F_APPEND, 1, new Object[] {INTEGER}, 0, null));
                code.add(new InsnNode(ICONST_0));
                code.add(new VarInsnNode(ISTORE, 3)); // anyDead
                code.add(new MethodInsnNode(INVOKESTATIC, "java/lang/System", "currentTimeMillis", "()J", false));
                code.add(new LdcInsnNode(Long.valueOf(20L)));
                code.add(new InsnNode(LADD));
                code.add(new VarInsnNode(LSTORE, 4)); // deadline (slots 4-5)
                code.add(new InsnNode(ICONST_0));
                code.add(new VarInsnNode(ISTORE, 6)); // i

                code.add(loop);
                code.add(new FrameNode(F_APPEND, 3, new Object[] {INTEGER, LONG, INTEGER}, 0, null));
                code.add(new VarInsnNode(ILOAD, 6));
                code.add(new VarInsnNode(ALOAD, 1));
                code.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/List", "size", "()I", true));
                code.add(new JumpInsnNode(IF_ICMPGE, afterLoop));
                code.add(new VarInsnNode(ALOAD, 1));
                code.add(new VarInsnNode(ILOAD, 6));
                code.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/List", "get", "(I)Ljava/lang/Object;", true));
                code.add(new TypeInsnNode(CHECKCAST, ENTITY_FX));
                code.add(new VarInsnNode(ASTORE, 7));
                code.add(new VarInsnNode(ALOAD, 0));
                code.add(new VarInsnNode(ALOAD, 7));
                code.add(new MethodInsnNode(INVOKESPECIAL, EFFECT_RENDERER, "func_178923_d",
                        "(L" + ENTITY_FX + ";)V", false));
                code.add(new VarInsnNode(ALOAD, 7));
                code.add(new FieldInsnNode(GETFIELD, ENTITY_FX, "field_70128_L", "Z"));
                code.add(new JumpInsnNode(IFEQ, checkTime));
                code.add(new InsnNode(ICONST_1));
                code.add(new VarInsnNode(ISTORE, 3));

                code.add(checkTime);
                code.add(new FrameNode(F_SAME, 0, null, 0, null));
                code.add(new IincInsnNode(2, -1));
                code.add(new VarInsnNode(ILOAD, 6));
                code.add(new IntInsnNode(BIPUSH, 63));
                code.add(new InsnNode(IAND));
                code.add(new IntInsnNode(BIPUSH, 63));
                code.add(new JumpInsnNode(IF_ICMPNE, next));
                code.add(new MethodInsnNode(INVOKESTATIC, "java/lang/System", "currentTimeMillis", "()J", false));
                code.add(new VarInsnNode(LLOAD, 4));
                code.add(new InsnNode(LCMP));
                code.add(new JumpInsnNode(IFGT, afterLoop));

                code.add(next);
                code.add(new FrameNode(F_SAME, 0, null, 0, null));
                code.add(new IincInsnNode(6, 1));
                code.add(new JumpInsnNode(GOTO, loop));

                code.add(afterLoop);
                code.add(new FrameNode(F_CHOP, 2, null, 0, null));
                code.add(new VarInsnNode(ILOAD, 2));
                code.add(new JumpInsnNode(IFLE, compact));
                code.add(new VarInsnNode(ALOAD, 1));
                code.add(new VarInsnNode(ILOAD, 2));
                code.add(new MethodInsnNode(INVOKESTATIC, OPT, "expireOldestParticles",
                        "(Ljava/util/List;I)V", false));
                code.add(new InsnNode(ICONST_1));
                code.add(new VarInsnNode(ISTORE, 3));

                code.add(compact);
                code.add(new FrameNode(F_SAME, 0, null, 0, null));
                code.add(new VarInsnNode(ILOAD, 3));
                code.add(new JumpInsnNode(IFEQ, done));
                code.add(new VarInsnNode(ALOAD, 1));
                code.add(new MethodInsnNode(INVOKESTATIC, OPT, "compactDeadParticles", "(Ljava/util/List;)V", false));

                code.add(done);
                code.add(new FrameNode(F_SAME, 0, null, 0, null));
                code.add(new InsnNode(RETURN));
            }

            method.instructions.clear();
            method.instructions.add(code);
            if (method.tryCatchBlocks != null) method.tryCatchBlocks.clear();
            if (method.localVariables != null) method.localVariables.clear();
            return true;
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

    // ---- 5. EntityFX.func_180434_a (renderParticle zero-alloc brightness) ----

    static boolean patchParticleLight(ClassNode type) {
        if (!ENTITY_FX.equals(type.name)) return false;
        String desc = "(L" + WORLD_RENDERER + ";L" + ENTITY + ";FFFFFF)V";
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_180434_a".equals(method.name) || !desc.equals(method.desc)) continue;
            if (callsOpt(method, "particleBrightness")) return false;
            boolean changed = false;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (n.getOpcode() != INVOKEVIRTUAL) continue;
                MethodInsnNode call = (MethodInsnNode) n;
                if ("func_70070_b".equals(call.name) && "(F)I".equals(call.desc)
                        && (ENTITY_FX.equals(call.owner) || ENTITY.equals(call.owner))) {
                    method.instructions.set(n, new MethodInsnNode(INVOKESTATIC, OPT, "particleBrightness",
                            "(L" + ENTITY_FX + ";F)I", false));
                    changed = true;
                }
            }
            if (changed) return true;
        }
        return false;
    }

    // ---- 6. GuiNewChat.func_146230_a (drawChat cached formatted text) ----

    static boolean patchGuiNewChat(ClassNode type) {
        if (!GUI_NEW_CHAT.equals(type.name)) return false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_146230_a".equals(method.name) || !"(I)V".equals(method.desc)) continue;
            if (callsOpt(method, "cachedChatText")) return false;
            boolean changed = false;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (!isCall(n, INVOKEVIRTUAL, CHAT_LINE, "func_151461_a", "()L" + CHAT_COMPONENT + ";")) continue;
                AbstractInsnNode next = nextStraightOp(n);
                if (!isCall(next, INVOKEINTERFACE, CHAT_COMPONENT, "func_150254_d", "()Ljava/lang/String;")) continue;
                method.instructions.set(next, new MethodInsnNode(INVOKESTATIC, OPT, "cachedChatText",
                        "(L" + CHAT_COMPONENT + ";)Ljava/lang/String;", false));
                changed = true;
            }
            if (changed) return true;
        }
        return false;
    }

    // ---- 7. BossStatus.func_82824_a (setBossStatus cached display name) ----

    static boolean patchBossStatus(ClassNode type) {
        if (!BOSS_STATUS.equals(type.name)) return false;
        String desc = "(L" + BOSS_DISPLAY + ";Z)V";
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_82824_a".equals(method.name) || !desc.equals(method.desc)) continue;
            if (callsOpt(method, "bossDisplayName")) return false;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (!isCall(n, INVOKEINTERFACE, BOSS_DISPLAY, "func_145748_c_", "()L" + CHAT_COMPONENT + ";"))
                    continue;
                AbstractInsnNode next = nextStraightOp(n);
                if (!isCall(next, INVOKEINTERFACE, CHAT_COMPONENT, "func_150254_d", "()Ljava/lang/String;"))
                    continue;
                method.instructions.remove(next);
                method.instructions.set(n, new MethodInsnNode(INVOKESTATIC, OPT, "bossDisplayName",
                        "(L" + BOSS_DISPLAY + ";)Ljava/lang/String;", false));
                return true;
            }
        }
        return false;
    }

    // ---- 8. GuiIngame.func_180475_a (renderScoreboard zero-alloc path) ----

    static boolean patchGuiIngameScoreboard(ClassNode type) {
        if (!GUI_INGAME.equals(type.name)) return false;
        String desc = "(Lnet/minecraft/scoreboard/ScoreObjective;Lnet/minecraft/client/gui/ScaledResolution;)V";
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_180475_a".equals(method.name) || !desc.equals(method.desc)) continue;
            if (callsOpt(method, "renderScoreboard")) return false;
            boolean hasFilter = false, hasFormatTeam = false, hasDrawRect = false;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (isCall(n, INVOKESTATIC, "com/google/common/collect/Iterables", "filter",
                        "(Ljava/lang/Iterable;Lcom/google/common/base/Predicate;)Ljava/lang/Iterable;"))
                    hasFilter = true;
                if (isCall(n, INVOKESTATIC, "net/minecraft/scoreboard/ScorePlayerTeam", "func_96667_a",
                        "(Lnet/minecraft/scoreboard/Team;Ljava/lang/String;)Ljava/lang/String;"))
                    hasFormatTeam = true;
                if (isCall(n, INVOKESTATIC, GUI_INGAME, "func_73734_a", "(IIIII)V")
                        || isCall(n, INVOKESTATIC, "net/minecraft/client/gui/Gui", "func_73734_a", "(IIIII)V"))
                    hasDrawRect = true;
            }
            if (!hasFilter || !hasFormatTeam || !hasDrawRect) return false;

            LabelNode fallback = new LabelNode();
            InsnList hook = new InsnList();
            hook.add(new VarInsnNode(ALOAD, 0));
            hook.add(new VarInsnNode(ALOAD, 1));
            hook.add(new VarInsnNode(ALOAD, 2));
            hook.add(new MethodInsnNode(INVOKESTATIC, OPT, "renderScoreboard",
                    "(L" + GUI_INGAME + ";" + desc.substring(1, desc.length() - 1) + "Z", false));
            hook.add(new JumpInsnNode(IFEQ, fallback));
            hook.add(new InsnNode(RETURN));
            hook.add(fallback);
            hook.add(new FrameNode(F_SAME, 0, null, 0, null));
            method.instructions.insert(hook);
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
