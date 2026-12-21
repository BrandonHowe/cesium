package terrain.launch;

import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Coarse per-frame phase hooks for the toggleable {@code /ntspikes} profiler.
 *
 * <p>Transforms only vanilla/Forge classes ({@code Minecraft}, {@code RenderGlobal},
 * {@code GuiIngameForge}) using zero-branch, zero-local {@code INVOKESTATIC}
 * calls so stack map frames remain untouched and {@link org.objectweb.asm.ClassWriter#COMPUTE_MAXS}
 * produces verifier-clean bytecode on both plain Forge 1.8.9 and OptiFine M5.
 *
 * <p>Kill-switch: {@code -Dnativeterrain.noSpikeHooks=true}.
 */
final class SpikeHooks implements Opcodes {
    static final String TARGET = "terrain/client/SpikeProf";

    private static final String MINECRAFT = "net/minecraft/client/Minecraft";
    private static final String RENDER_GLOBAL = "net/minecraft/client/renderer/RenderGlobal";
    private static final String GUI_INGAME_FORGE = "net/minecraftforge/client/GuiIngameForge";
    private static final String PROFILER = "net/minecraft/profiler/Profiler";
    private static final String FRAME_TIMER = "net/minecraft/util/FrameTimer";
    private static final String UTIL = "net/minecraft/util/Util";
    private static final String RUN_TASK_DESC =
            "(Ljava/util/concurrent/FutureTask;Lorg/apache/logging/log4j/Logger;)Ljava/lang/Object;";

    private static final String SETUP_DESC =
            "(Lnet/minecraft/entity/Entity;DLnet/minecraft/client/renderer/culling/ICamera;IZ)V";
    private static final String UPLOAD_DESC = "(J)V";
    private static final String TERRAIN_DESC =
            "(Lnet/minecraft/util/EnumWorldBlockLayer;DILnet/minecraft/entity/Entity;)I";
    private static final String ENTITIES_DESC =
            "(Lnet/minecraft/entity/Entity;Lnet/minecraft/client/renderer/culling/ICamera;F)V";
    private static final String HUD_DESC = "(F)V";

    private SpikeHooks() {}

    static boolean disabled() {
        return Boolean.getBoolean("nativeterrain.noSpikeHooks");
    }

    static boolean targets(String mappedName) {
        if (mappedName == null || disabled()) return false;
        return "net.minecraft.client.Minecraft".equals(mappedName)
                || "net.minecraft.client.renderer.RenderGlobal".equals(mappedName)
                || "net.minecraftforge.client.GuiIngameForge".equals(mappedName);
    }

    static boolean patch(ClassNode type) {
        if (disabled() || type == null) return false;
        if (MINECRAFT.equals(type.name)) return patchMinecraft(type);
        if (RENDER_GLOBAL.equals(type.name)) return patchRenderGlobal(type);
        if (GUI_INGAME_FORGE.equals(type.name)) return patchGuiIngameForge(type);
        return false;
    }

    private static boolean patchMinecraft(ClassNode type) {
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_71411_J".equals(method.name) || !"()V".equals(method.desc)
                    || (method.access & ACC_STATIC) != 0) continue;
            if (alreadyPatched(method)) return false;

            MethodInsnNode packetsBegin = null;
            MethodInsnNode packetsEnd = null;
            MethodInsnNode scheduledTaskCall = null;
            List<AbstractInsnNode> packetsThrows = new ArrayList<>();
            MethodInsnNode runTickCall = null;
            MethodInsnNode updateDisplayCall = null;
            MethodInsnNode frameTimerCall = null;
            int runTickCount = 0;
            int updateDisplayCount = 0;
            int frameTimerCount = 0;
            boolean sawScheduledLabel = false;

            for (AbstractInsnNode n = method.instructions.getFirst(); n != null; n = n.getNext()) {
                if (!sawScheduledLabel && n instanceof LdcInsnNode
                        && "scheduledExecutables".equals(((LdcInsnNode) n).cst)) {
                    sawScheduledLabel = true;
                    continue;
                }
                if (packetsBegin != null && packetsEnd == null && n.getOpcode() == ATHROW) {
                    packetsThrows.add(n);
                    continue;
                }
                if (!(n instanceof MethodInsnNode)) continue;
                MethodInsnNode call = (MethodInsnNode) n;
                if (call.getOpcode() == INVOKESTATIC && packetsBegin != null && packetsEnd == null
                        && scheduledTaskCall == null
                        && UTIL.equals(call.owner) && "func_181617_a".equals(call.name)
                        && RUN_TASK_DESC.equals(call.desc)) {
                    scheduledTaskCall = call;
                    continue;
                }
                if (call.getOpcode() != INVOKEVIRTUAL) continue;

                if (sawScheduledLabel && packetsBegin == null
                        && PROFILER.equals(call.owner) && "func_76320_a".equals(call.name)
                        && "(Ljava/lang/String;)V".equals(call.desc)) {
                    packetsBegin = call;
                } else if (packetsBegin != null && packetsEnd == null
                        && PROFILER.equals(call.owner) && "func_76319_b".equals(call.name)
                        && "()V".equals(call.desc)) {
                    packetsEnd = call;
                } else if (MINECRAFT.equals(call.owner) && "func_71407_l".equals(call.name)
                        && "()V".equals(call.desc)) {
                    runTickCall = call;
                    runTickCount++;
                } else if (MINECRAFT.equals(call.owner) && "func_175601_h".equals(call.name)
                        && "()V".equals(call.desc)) {
                    updateDisplayCall = call;
                    updateDisplayCount++;
                } else if (FRAME_TIMER.equals(call.owner) && "func_181747_a".equals(call.name)
                        && "(J)V".equals(call.desc)) {
                    frameTimerCall = call;
                    frameTimerCount++;
                }
            }

            if (packetsBegin == null || packetsEnd == null || runTickCount != 1
                    || updateDisplayCount != 1 || frameTimerCount != 1) {
                return false;
            }

            method.instructions.insert(new MethodInsnNode(INVOKESTATIC, TARGET, "frameStart", "()V", false));
            method.instructions.insert(packetsBegin,
                    new MethodInsnNode(INVOKESTATIC, TARGET, "beginPackets", "()V", false));
            if (scheduledTaskCall != null) {
                method.instructions.set(scheduledTaskCall,
                        new MethodInsnNode(INVOKESTATIC, TARGET, "runScheduledTask", RUN_TASK_DESC, false));
            }
            method.instructions.insertBefore(packetsEnd,
                    new MethodInsnNode(INVOKESTATIC, TARGET, "endPackets", "()V", false));
            for (AbstractInsnNode thr : packetsThrows) {
                method.instructions.insertBefore(thr,
                        new MethodInsnNode(INVOKESTATIC, TARGET, "endPackets", "()V", false));
            }
            method.instructions.insertBefore(runTickCall,
                    new MethodInsnNode(INVOKESTATIC, TARGET, "beginTick", "()V", false));
            method.instructions.insert(runTickCall,
                    new MethodInsnNode(INVOKESTATIC, TARGET, "endTick", "()V", false));
            method.instructions.insertBefore(updateDisplayCall,
                    new MethodInsnNode(INVOKESTATIC, TARGET, "beginPresent", "()V", false));
            method.instructions.insert(updateDisplayCall,
                    new MethodInsnNode(INVOKESTATIC, TARGET, "endPresent", "()V", false));
            method.instructions.insertBefore(frameTimerCall,
                    new MethodInsnNode(INVOKESTATIC, TARGET, "frameEnd", "(J)J", false));
            return true;
        }
        return false;
    }

    private static boolean patchRenderGlobal(ClassNode type) {
        boolean changed = false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if ((method.access & ACC_STATIC) != 0) continue;
            if ("func_174970_a".equals(method.name) && SETUP_DESC.equals(method.desc)) {
                changed |= wrapMethod(method, "beginSetup", "endSetup");
            } else if ("func_174967_a".equals(method.name) && UPLOAD_DESC.equals(method.desc)) {
                changed |= wrapMethod(method, "beginUpload", "endUpload");
            } else if ("func_174977_a".equals(method.name) && TERRAIN_DESC.equals(method.desc)) {
                changed |= wrapMethod(method, "beginTerrain", "endTerrain");
            } else if ("func_180446_a".equals(method.name) && ENTITIES_DESC.equals(method.desc)) {
                changed |= wrapMethod(method, "beginEntities", "endEntities");
            }
        }
        return changed;
    }

    private static boolean patchGuiIngameForge(ClassNode type) {
        boolean changed = false;
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if ((method.access & ACC_STATIC) != 0) continue;
            if ("func_175180_a".equals(method.name) && HUD_DESC.equals(method.desc)) {
                changed |= wrapMethod(method, "beginHud", "endHud");
            }
        }
        return changed;
    }

    private static boolean wrapMethod(MethodNode method, String beginName, String endName) {
        if ((method.access & (ACC_ABSTRACT | ACC_NATIVE)) != 0 || method.instructions.size() == 0) return false;
        if (alreadyPatched(method)) return false;

        boolean hasExit = false;
        for (AbstractInsnNode n : method.instructions.toArray()) {
            int op = n.getOpcode();
            if (op == RETURN || op == IRETURN || op == LRETURN || op == FRETURN
                    || op == DRETURN || op == ARETURN || op == ATHROW) {
                method.instructions.insertBefore(n, new MethodInsnNode(INVOKESTATIC, TARGET, endName, "()V", false));
                hasExit = true;
            }
        }
        if (!hasExit) return false;
        method.instructions.insert(new MethodInsnNode(INVOKESTATIC, TARGET, beginName, "()V", false));
        return true;
    }

    private static boolean alreadyPatched(MethodNode method) {
        for (AbstractInsnNode n = method.instructions.getFirst(); n != null; n = n.getNext()) {
            if (n instanceof MethodInsnNode && TARGET.equals(((MethodInsnNode) n).owner)) return true;
        }
        return false;
    }
}
