package terrain.launch;

import java.io.PrintWriter;
import java.io.StringWriter;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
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
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicVerifier;
import org.objectweb.asm.util.CheckClassAdapter;

/** Verify OptiFineHooks and M5Hooks ASM transforms, idempotency, and bytecode frames. */
public final class OptiFineHooksTest implements Opcodes {
    private static final String REFLECTOR = "net/optifine/reflect/Reflector";
    private static final String RM = "Lnet/optifine/reflect/ReflectorMethod;";
    private static final String RF = "Lnet/optifine/reflect/ReflectorField;";
    private static final String BLOCK = "net/minecraft/block/Block";
    private static final String STATE = "net/minecraft/block/state/IBlockState";
    private static final String LAYER = "Lnet/minecraft/util/EnumWorldBlockLayer;";
    private static final String CHUNK = "Lnet/minecraft/world/chunk/Chunk;";
    private static final String SECTION = "net/minecraft/client/renderer/chunk/RenderChunk";
    private static final String COMPILED = "net/minecraft/client/renderer/chunk/CompiledChunk";
    private static final String GLOBAL = "net/minecraft/client/renderer/RenderGlobal";
    private static final String INFO = GLOBAL + "$ContainerLocalRenderInformation";

    private static void verify(ClassNode type, MethodNode method) {
        method.maxStack = 16;
        method.maxLocals = 48;
        try {
            new Analyzer(new BasicVerifier()).analyze(type.name, method);
        } catch (AnalyzerException e) {
            throw new AssertionError(type.name + "." + method.name + " invalid bytecode: " + e.getMessage(), e);
        }
    }

    private static int countCalls(MethodNode m, String owner, String name) {
        int count = 0;
        for (AbstractInsnNode n : m.instructions.toArray()) {
            if (n instanceof MethodInsnNode) {
                MethodInsnNode call = (MethodInsnNode) n;
                if (owner.equals(call.owner) && name.equals(call.name)) count++;
            }
        }
        return count;
    }

    private static int countOps(MethodNode m, int opcode) {
        int count = 0;
        for (AbstractInsnNode n : m.instructions.toArray())
            if (n.getOpcode() == opcode) count++;
        return count;
    }

    @SuppressWarnings("unchecked")
    private static void testReflectorForge() {
        ClassNode type = new ClassNode(ASM5);
        type.name = "net/optifine/reflect/ReflectorForge";
        MethodNode m = new MethodNode(ACC_PUBLIC | ACC_STATIC, "blockHasTileEntity",
                "(L" + STATE + ";)Z", null, null);
        LabelNode forge = new LabelNode();
        InsnList c = m.instructions;
        c.add(new VarInsnNode(ALOAD, 0));
        c.add(new MethodInsnNode(INVOKEINTERFACE, STATE, "func_177230_c", "()L" + BLOCK + ";", true));
        c.add(new VarInsnNode(ASTORE, 1));
        c.add(new FieldInsnNode(GETSTATIC, REFLECTOR, "ForgeBlock_hasTileEntity", RM));
        c.add(new MethodInsnNode(INVOKEVIRTUAL, "net/optifine/reflect/ReflectorMethod", "exists", "()Z", false));
        c.add(new JumpInsnNode(IFNE, forge));
        c.add(new VarInsnNode(ALOAD, 1));
        c.add(new MethodInsnNode(INVOKEVIRTUAL, BLOCK, "func_149716_u", "()Z", false));
        c.add(new InsnNode(IRETURN));
        c.add(forge);
        c.add(new FrameNode(F_APPEND, 1, new Object[]{BLOCK}, 0, null));
        c.add(new VarInsnNode(ALOAD, 1));
        c.add(new FieldInsnNode(GETSTATIC, REFLECTOR, "ForgeBlock_hasTileEntity", RM));
        c.add(new InsnNode(ICONST_1));
        c.add(new TypeInsnNode(ANEWARRAY, "java/lang/Object"));
        c.add(new InsnNode(DUP));
        c.add(new InsnNode(ICONST_0));
        c.add(new VarInsnNode(ALOAD, 0));
        c.add(new InsnNode(AASTORE));
        c.add(new MethodInsnNode(INVOKESTATIC, REFLECTOR, "callBoolean",
                "(Ljava/lang/Object;" + RM + "[Ljava/lang/Object;)Z", false));
        c.add(new InsnNode(IRETURN));
        type.methods.add(m);

        if (!OptiFineHooks.targets("net.optifine.reflect.ReflectorForge"))
            throw new AssertionError("ReflectorForge not targeted");
        if (!OptiFineHooks.patch(type))
            throw new AssertionError("ReflectorForge.blockHasTileEntity not patched");
        if (OptiFineHooks.patch(type))
            throw new AssertionError("ReflectorForge.blockHasTileEntity not idempotent");
        if (countCalls(m, REFLECTOR, "callBoolean") != 0 || countOps(m, ANEWARRAY) != 0)
            throw new AssertionError("Reflective allocation left in ReflectorForge.blockHasTileEntity");
        if (countCalls(m, BLOCK, "hasTileEntity") != 1 || countCalls(m, BLOCK, "func_149716_u") != 1)
            throw new AssertionError("Expected direct Block.hasTileEntity + vanilla fallback");
        verify(type, m);
    }

    @SuppressWarnings("unchecked")
    private static void testChunkUtils() {
        ClassNode type = new ClassNode(ASM5);
        type.name = "net/optifine/util/ChunkUtils";
        MethodNode m = new MethodNode(ACC_PUBLIC | ACC_STATIC, "hasEntities", "(" + CHUNK + ")Z", null, null);
        InsnList c = m.instructions;
        c.add(new VarInsnNode(ALOAD, 0));
        c.add(new FieldInsnNode(GETSTATIC, "net/optifine/util/ChunkUtils", "fieldHasEntities", RF));
        c.add(new InsnNode(ICONST_1));
        c.add(new MethodInsnNode(INVOKESTATIC, REFLECTOR, "getFieldValueBoolean",
                "(Ljava/lang/Object;" + RF + "Z)Z", false));
        c.add(new InsnNode(IRETURN));
        type.methods.add(m);

        if (!OptiFineHooks.targets("net.optifine.util.ChunkUtils"))
            throw new AssertionError("ChunkUtils not targeted");
        if (!OptiFineHooks.patch(type))
            throw new AssertionError("ChunkUtils.hasEntities not patched");
        if (OptiFineHooks.patch(type))
            throw new AssertionError("ChunkUtils.hasEntities not idempotent");
        if (countCalls(m, REFLECTOR, "getFieldValueBoolean") != 0)
            throw new AssertionError("Reflector left in ChunkUtils.hasEntities");
        if (countCalls(m, "terrain/client/M5Queue", "chunkHasEntities") != 1)
            throw new AssertionError("Missing direct M5Queue.chunkHasEntities call");
        verify(type, m);
    }

    @SuppressWarnings("unchecked")
    private static void testRenderChunkRebuild() {
        ClassNode type = new ClassNode(ASM5);
        type.name = SECTION;
        MethodNode m = new MethodNode(ACC_PUBLIC, "func_178581_b",
                "(FFFLnet/minecraft/client/renderer/chunk/ChunkCompileTaskGenerator;)V", null, null);
        InsnList c = m.instructions;
        // Local 19 = Block, local 22 = EnumWorldBlockLayer
        c.add(new InsnNode(ACONST_NULL));
        c.add(new TypeInsnNode(CHECKCAST, BLOCK));
        c.add(new VarInsnNode(ASTORE, 19));
        c.add(new InsnNode(ACONST_NULL));
        c.add(new TypeInsnNode(CHECKCAST, "net/minecraft/util/EnumWorldBlockLayer"));
        c.add(new VarInsnNode(ASTORE, 22));
        // Site 1: Reflector.callBoolean(block, ForgeBlock_canRenderInLayer, new Object[]{layer})
        c.add(new VarInsnNode(ALOAD, 19));
        c.add(new FieldInsnNode(GETSTATIC, REFLECTOR, "ForgeBlock_canRenderInLayer", RM));
        c.add(new InsnNode(ICONST_1));
        c.add(new TypeInsnNode(ANEWARRAY, "java/lang/Object"));
        c.add(new InsnNode(DUP));
        c.add(new InsnNode(ICONST_0));
        c.add(new VarInsnNode(ALOAD, 22));
        c.add(new InsnNode(AASTORE));
        c.add(new MethodInsnNode(INVOKESTATIC, REFLECTOR, "callBoolean",
                "(Ljava/lang/Object;" + RM + "[Ljava/lang/Object;)Z", false));
        c.add(new InsnNode(POP));
        // Site 2: Reflector.callVoid(ForgeHooksClient_setRenderLayer, new Object[]{layer})
        c.add(new FieldInsnNode(GETSTATIC, REFLECTOR, "ForgeHooksClient_setRenderLayer", RM));
        c.add(new InsnNode(ICONST_1));
        c.add(new TypeInsnNode(ANEWARRAY, "java/lang/Object"));
        c.add(new InsnNode(DUP));
        c.add(new InsnNode(ICONST_0));
        c.add(new VarInsnNode(ALOAD, 22));
        c.add(new InsnNode(AASTORE));
        c.add(new MethodInsnNode(INVOKESTATIC, REFLECTOR, "callVoid",
                "(" + RM + "[Ljava/lang/Object;)V", false));
        // Site 3: Reflector.callVoid(ForgeHooksClient_setRenderLayer, new Object[]{(Object) null})
        c.add(new FieldInsnNode(GETSTATIC, REFLECTOR, "ForgeHooksClient_setRenderLayer", RM));
        c.add(new InsnNode(ICONST_1));
        c.add(new TypeInsnNode(ANEWARRAY, "java/lang/Object"));
        c.add(new InsnNode(DUP));
        c.add(new InsnNode(ICONST_0));
        c.add(new InsnNode(ACONST_NULL));
        c.add(new TypeInsnNode(CHECKCAST, "java/lang/Object"));
        c.add(new InsnNode(AASTORE));
        c.add(new MethodInsnNode(INVOKESTATIC, REFLECTOR, "callVoid",
                "(" + RM + "[Ljava/lang/Object;)V", false));
        c.add(new InsnNode(RETURN));
        type.methods.add(m);

        if (!OptiFineHooks.patchSection(type))
            throw new AssertionError("RenderChunk.func_178581_b not patched");
        if (OptiFineHooks.patchSection(type))
            throw new AssertionError("RenderChunk.func_178581_b not idempotent");
        if (countOps(m, ANEWARRAY) != 0 || countCalls(m, REFLECTOR, "callBoolean") != 0
                || countCalls(m, REFLECTOR, "callVoid") != 0)
            throw new AssertionError("Reflective calls or arrays left in RenderChunk.func_178581_b");
        if (countCalls(m, BLOCK, "canRenderInLayer") != 1
                || countCalls(m, "net/minecraftforge/client/ForgeHooksClient", "setRenderLayer") != 2)
            throw new AssertionError("Expected 1 canRenderInLayer + 2 setRenderLayer direct calls");
        verify(type, m);
    }

    @SuppressWarnings("unchecked")
    private static void testM5SectionHooks() {
        ClassNode type = new ClassNode(ASM5);
        type.name = SECTION;
        type.fields.add(new FieldNode(ACC_PRIVATE, "renderInfo", "L" + INFO + ";", null, null));
        type.fields.add(new FieldNode(ACC_PRIVATE, "field_178593_n", "Z", null, null));
        type.fields.add(new FieldNode(ACC_PRIVATE, "playerUpdate", "Z", null, null));

        MethodNode getChunk = new MethodNode(ACC_PUBLIC, "getChunk", "()" + CHUNK, null, null);
        getChunk.instructions.add(new InsnNode(ACONST_NULL));
        getChunk.instructions.add(new InsnNode(ARETURN));
        type.methods.add(getChunk);

        MethodNode isNeedsUpdate = new MethodNode(ACC_PUBLIC, "func_178569_m", "()Z", null, null);
        isNeedsUpdate.instructions.add(new VarInsnNode(ALOAD, 0));
        isNeedsUpdate.instructions.add(new FieldInsnNode(GETFIELD, SECTION, "field_178593_n", "Z"));
        isNeedsUpdate.instructions.add(new InsnNode(IRETURN));
        type.methods.add(isNeedsUpdate);

        MethodNode setNeedsUpdate = new MethodNode(ACC_PUBLIC, "func_178575_a", "(Z)V", null, null);
        LabelNode clear = new LabelNode(), done = new LabelNode();
        setNeedsUpdate.instructions.add(new VarInsnNode(ALOAD, 0));
        setNeedsUpdate.instructions.add(new VarInsnNode(ILOAD, 1));
        setNeedsUpdate.instructions.add(new FieldInsnNode(PUTFIELD, SECTION, "field_178593_n", "Z"));
        setNeedsUpdate.instructions.add(new VarInsnNode(ILOAD, 1));
        setNeedsUpdate.instructions.add(new JumpInsnNode(IFEQ, clear));
        setNeedsUpdate.instructions.add(new VarInsnNode(ALOAD, 0));
        setNeedsUpdate.instructions.add(new InsnNode(ICONST_1));
        setNeedsUpdate.instructions.add(new FieldInsnNode(PUTFIELD, SECTION, "playerUpdate", "Z"));
        setNeedsUpdate.instructions.add(new JumpInsnNode(GOTO, done));
        setNeedsUpdate.instructions.add(clear);
        setNeedsUpdate.instructions.add(new FrameNode(F_SAME, 0, null, 0, null));
        setNeedsUpdate.instructions.add(new VarInsnNode(ALOAD, 0));
        setNeedsUpdate.instructions.add(new InsnNode(ICONST_0));
        setNeedsUpdate.instructions.add(new FieldInsnNode(PUTFIELD, SECTION, "playerUpdate", "Z"));
        setNeedsUpdate.instructions.add(done);
        setNeedsUpdate.instructions.add(new FrameNode(F_SAME, 0, null, 0, null));
        setNeedsUpdate.instructions.add(new InsnNode(RETURN));
        type.methods.add(setNeedsUpdate);

        M5Hooks.section(type);
        if (!type.interfaces.contains("terrain/client/M5Queue$Node")
                || !type.interfaces.contains("terrain/client/SectionStamp$Updates"))
            throw new AssertionError("Missing M5 Node or Updates interface: " + type.interfaces);
        if (countCalls(setNeedsUpdate, "terrain/client/SectionSearch", "updateFlag") != 1)
            throw new AssertionError("Missing M5 SectionSearch.updateFlag hook");
        // Idempotency
        int methodsBefore = type.methods.size();
        M5Hooks.section(type);
        if (type.methods.size() != methodsBefore
                || countCalls(setNeedsUpdate, "terrain/client/SectionSearch", "updateFlag") != 1)
            throw new AssertionError("M5Hooks.section not idempotent");
        for (Object raw : type.methods) verify(type, (MethodNode) raw);
    }

    @SuppressWarnings("unchecked")
    private static ClassNode buildM5RenderGlobal(boolean includeExtraOp) {
        ClassNode type = new ClassNode(ASM5);
        type.name = GLOBAL;
        type.fields.add(new FieldNode(ACC_PRIVATE, "field_175008_n", "Lnet/minecraft/client/renderer/ViewFrustum;", null, null));
        type.fields.add(new FieldNode(ACC_PRIVATE, "field_72739_F", "I", null, null));
        type.fields.add(new FieldNode(ACC_PRIVATE, "renderDistanceSq", "I", null, null));
        type.fields.add(new FieldNode(ACC_PRIVATE, "field_72755_R", "Ljava/util/List;", null, null));
        type.fields.add(new FieldNode(ACC_PRIVATE, "renderInfosEntities", "Ljava/util/List;", null, null));
        type.fields.add(new FieldNode(ACC_PRIVATE, "renderInfosTileEntities", "Ljava/util/List;", null, null));

        MethodNode m = new MethodNode(ACC_PUBLIC, "func_174970_a",
                "(Lnet/minecraft/entity/Entity;DLnet/minecraft/client/renderer/culling/ICamera;IZ)V", null, null);
        InsnList c = m.instructions;
        // Initialize locals 19 (BlockPos), 24 (maxY), 26 (Deque), 27 (smart)
        c.add(new InsnNode(ACONST_NULL));
        c.add(new TypeInsnNode(CHECKCAST, "net/minecraft/util/BlockPos"));
        c.add(new VarInsnNode(ASTORE, 19));
        c.add(new InsnNode(ICONST_0));
        c.add(new VarInsnNode(ISTORE, 24));
        c.add(new InsnNode(ACONST_NULL));
        c.add(new TypeInsnNode(CHECKCAST, "java/util/Deque"));
        c.add(new VarInsnNode(ASTORE, 26));
        c.add(new InsnNode(ICONST_1));
        c.add(new VarInsnNode(ISTORE, 27));

        c.add(new MethodInsnNode(INVOKESTATIC, "net/minecraft/src/Config", "isFogOn", "()Z", false));
        c.add(new VarInsnNode(ISTORE, 28));
        LabelNode loopHead = new LabelNode(), done = new LabelNode();
        LabelNode addInfo = new LabelNode(), checkEnt = new LabelNode(), checkTile = new LabelNode();
        LabelNode expand = new LabelNode(), fallbackFaces = new LabelNode(), haveFaces = new LabelNode();

        c.add(loopHead);
        c.add(new VarInsnNode(ALOAD, 26));
        c.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/Queue", "isEmpty", "()Z", true));
        c.add(new JumpInsnNode(IFNE, done));
        c.add(new VarInsnNode(ALOAD, 26));
        c.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/Deque", "poll", "()Ljava/lang/Object;", true));
        c.add(new TypeInsnNode(CHECKCAST, INFO));
        c.add(new VarInsnNode(ASTORE, 29));

        c.add(new VarInsnNode(ALOAD, 29));
        c.add(new FieldInsnNode(GETFIELD, INFO, "field_178036_a", "L" + SECTION + ";"));
        c.add(new VarInsnNode(ASTORE, 30));
        c.add(new VarInsnNode(ALOAD, 29));
        c.add(new FieldInsnNode(GETFIELD, INFO, "field_178034_b", "Lnet/minecraft/util/EnumFacing;"));
        c.add(new VarInsnNode(ASTORE, 31));
        c.add(new VarInsnNode(ALOAD, 30));
        c.add(new FieldInsnNode(GETFIELD, SECTION, "field_178590_b", "L" + COMPILED + ";"));
        c.add(new VarInsnNode(ASTORE, 32));

        c.add(new VarInsnNode(ALOAD, 32));
        c.add(new MethodInsnNode(INVOKEVIRTUAL, COMPILED, "func_178489_a", "()Z", false));
        c.add(new JumpInsnNode(IFEQ, addInfo));
        c.add(new VarInsnNode(ALOAD, 30));
        c.add(new MethodInsnNode(INVOKEVIRTUAL, SECTION, "func_178569_m", "()Z", false));
        c.add(new JumpInsnNode(IFEQ, checkEnt));
        c.add(addInfo);
        c.add(new VarInsnNode(ALOAD, 0));
        c.add(new FieldInsnNode(GETFIELD, GLOBAL, "field_72755_R", "Ljava/util/List;"));
        c.add(new VarInsnNode(ALOAD, 29));
        c.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/List", "add", "(Ljava/lang/Object;)Z", true));
        c.add(new InsnNode(POP));

        c.add(checkEnt);
        c.add(new VarInsnNode(ALOAD, 30));
        c.add(new MethodInsnNode(INVOKEVIRTUAL, SECTION, "getChunk", "()" + CHUNK, false));
        c.add(new MethodInsnNode(INVOKESTATIC, "net/optifine/util/ChunkUtils", "hasEntities", "(" + CHUNK + ")Z", false));
        c.add(new JumpInsnNode(IFEQ, checkTile));
        c.add(new VarInsnNode(ALOAD, 0));
        c.add(new FieldInsnNode(GETFIELD, GLOBAL, "renderInfosEntities", "Ljava/util/List;"));
        c.add(new VarInsnNode(ALOAD, 29));
        c.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/List", "add", "(Ljava/lang/Object;)Z", true));
        c.add(new InsnNode(POP));

        c.add(checkTile);
        c.add(new VarInsnNode(ALOAD, 32));
        c.add(new MethodInsnNode(INVOKEVIRTUAL, COMPILED, "func_178485_b", "()Ljava/util/List;", false));
        c.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/List", "size", "()I", true));
        c.add(new JumpInsnNode(IFLE, expand));
        c.add(new VarInsnNode(ALOAD, 0));
        c.add(new FieldInsnNode(GETFIELD, GLOBAL, "renderInfosTileEntities", "Ljava/util/List;"));
        c.add(new VarInsnNode(ALOAD, 29));
        c.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/List", "add", "(Ljava/lang/Object;)Z", true));
        c.add(new InsnNode(POP));

        if (includeExtraOp) c.add(new InsnNode(NOP));

        c.add(expand);
        c.add(new VarInsnNode(ILOAD, 27));
        c.add(new JumpInsnNode(IFEQ, fallbackFaces));
        c.add(new VarInsnNode(ALOAD, 29));
        c.add(new FieldInsnNode(GETFIELD, INFO, "c", "I"));
        c.add(new MethodInsnNode(INVOKESTATIC, "net/optifine/render/ChunkVisibility", "getFacingsNotOpposite",
                "(I)[Lnet/minecraft/util/EnumFacing;", false));
        c.add(new JumpInsnNode(GOTO, haveFaces));
        c.add(fallbackFaces);
        c.add(new FieldInsnNode(GETSTATIC, "net/minecraft/util/EnumFacing", "field_82609_l",
                "[Lnet/minecraft/util/EnumFacing;"));
        c.add(haveFaces);
        c.add(new InsnNode(POP));
        // Minimal BFS marker calls expected by M5Hooks
        c.add(new VarInsnNode(ALOAD, 0));
        c.add(new MethodInsnNode(INVOKESPECIAL, GLOBAL, "getRenderChunkOffset", "()V", false));
        c.add(new VarInsnNode(ALOAD, 30));
        c.add(new VarInsnNode(ILOAD, 5));
        c.add(new MethodInsnNode(INVOKEVIRTUAL, SECTION, "func_178577_a", "(I)Z", false));
        c.add(new InsnNode(POP));
        c.add(new VarInsnNode(ALOAD, 30));
        c.add(new VarInsnNode(ALOAD, 4));
        c.add(new VarInsnNode(ILOAD, 5));
        c.add(new MethodInsnNode(INVOKEVIRTUAL, SECTION, "isBoundingBoxInFrustum",
                "(Lnet/minecraft/client/renderer/culling/ICamera;I)Z", false));
        c.add(new InsnNode(POP));
        c.add(new JumpInsnNode(GOTO, loopHead));

        c.add(done);
        c.add(new InsnNode(RETURN));
        type.methods.add(m);
        return type;
    }

    private static void testM5RenderGlobalHooks() {
        // 1. Standard M5 production mode -> emits prepare + drain
        ClassNode prod = buildM5RenderGlobal(false);
        MethodNode pm = (MethodNode) prod.methods.get(0);
        M5Hooks.patch(prod, pm, true, false);
        if (countCalls(pm, "terrain/client/M5Queue", "prepare") != 1
                || countCalls(pm, "terrain/client/M5Queue", "drain") != 1
                || countCalls(pm, "terrain/client/M5Queue", "finish") != 0)
            throw new AssertionError("Expected M5Queue.prepare + M5Queue.drain in production mode");
        // Idempotent
        M5Hooks.patch(prod, pm, true, false);
        if (countCalls(pm, "terrain/client/M5Queue", "drain") != 1)
            throw new AssertionError("M5Hooks.patch not idempotent");
        verify(prod, pm);

        // 2. Audit mode -> emits prepare + drain + check + 3-arg finish
        ClassNode audit = buildM5RenderGlobal(false);
        MethodNode am = (MethodNode) audit.methods.get(0);
        M5Hooks.patch(audit, am, true, true);
        if (countCalls(am, "terrain/client/M5Queue", "drain") != 1
                || countCalls(am, "terrain/client/M5Queue", "check") != 1
                || countCalls(am, "terrain/client/M5Queue", "finish") != 1)
            throw new AssertionError("Expected drain + check + finish in audit mode");
        verify(audit, am);

        // 3. Disabled bulk flag -> omits drain, keeps prepare
        ClassNode noBulk = buildM5RenderGlobal(false);
        MethodNode nm = (MethodNode) noBulk.methods.get(0);
        M5Hooks.patch(noBulk, nm, false, false);
        if (countCalls(nm, "terrain/client/M5Queue", "prepare") != 1
                || countCalls(nm, "terrain/client/M5Queue", "drain") != 0)
            throw new AssertionError("Expected no drain when disabled");
        verify(noBulk, nm);

        // 4. Unrecognized loop body (extra NOP) -> cleanly falls back to M5Queue.poll() without drain
        ClassNode custom = buildM5RenderGlobal(true);
        MethodNode cm = (MethodNode) custom.methods.get(0);
        M5Hooks.patch(custom, cm, true, false);
        if (countCalls(cm, "terrain/client/M5Queue", "prepare") != 1
                || countCalls(cm, "terrain/client/M5Queue", "drain") != 0)
            throw new AssertionError("Unrecognized M5 loop body must fall back without bulk drain");
        verify(custom, cm);
    }

    @SuppressWarnings("unchecked")
    private static void testDynamicLightsMap() {
        String dlm = "net/optifine/DynamicLightsMap";
        String dl = "net/optifine/DynamicLight";
        ClassNode type = new ClassNode(ASM5);
        type.version = V1_6;
        type.access = ACC_PUBLIC;
        type.name = dlm;
        type.superName = "java/lang/Object";
        type.fields.add(new FieldNode(ACC_PRIVATE, "map", "Ljava/util/Map;", null, null));

        // get(int) -> DynamicLight
        MethodNode get = new MethodNode(ACC_PUBLIC, "get", "(I)L" + dl + ";", null, null);
        get.instructions.add(new VarInsnNode(ALOAD, 0));
        get.instructions.add(new FieldInsnNode(GETFIELD, dlm, "map", "Ljava/util/Map;"));
        get.instructions.add(new VarInsnNode(ILOAD, 1));
        get.instructions.add(new MethodInsnNode(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false));
        get.instructions.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true));
        get.instructions.add(new TypeInsnNode(CHECKCAST, dl));
        get.instructions.add(new InsnNode(ARETURN));
        type.methods.add(get);

        // remove(int) -> DynamicLight (with null branch and stack frame)
        MethodNode remove = new MethodNode(ACC_PUBLIC, "remove", "(I)L" + dl + ";", null, null);
        LabelNode done = new LabelNode();
        remove.instructions.add(new VarInsnNode(ALOAD, 0));
        remove.instructions.add(new FieldInsnNode(GETFIELD, dlm, "map", "Ljava/util/Map;"));
        remove.instructions.add(new VarInsnNode(ILOAD, 1));
        remove.instructions.add(new MethodInsnNode(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false));
        remove.instructions.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/Map", "remove", "(Ljava/lang/Object;)Ljava/lang/Object;", true));
        remove.instructions.add(new TypeInsnNode(CHECKCAST, dl));
        remove.instructions.add(new VarInsnNode(ASTORE, 2));
        remove.instructions.add(new VarInsnNode(ALOAD, 2));
        remove.instructions.add(new JumpInsnNode(IFNULL, done));
        remove.instructions.add(new VarInsnNode(ALOAD, 0));
        remove.instructions.add(new MethodInsnNode(INVOKESPECIAL, dlm, "setDirty", "()V", false));
        remove.instructions.add(done);
        remove.instructions.add(new FrameNode(F_APPEND, 1, new Object[]{dl}, 0, null));
        remove.instructions.add(new VarInsnNode(ALOAD, 2));
        remove.instructions.add(new InsnNode(ARETURN));
        type.methods.add(remove);

        // setDirty() helper so CheckClassAdapter is happy
        MethodNode setDirty = new MethodNode(ACC_PRIVATE, "setDirty", "()V", null, null);
        setDirty.instructions.add(new InsnNode(RETURN));
        type.methods.add(setDirty);

        if (!OptiFineHooks.targets("net.optifine.DynamicLightsMap"))
            throw new AssertionError("DynamicLightsMap not targeted");
        if (!OptiFineHooks.patch(type))
            throw new AssertionError("DynamicLightsMap not patched");
        if (OptiFineHooks.patch(type))
            throw new AssertionError("DynamicLightsMap patch not idempotent");
        if (countCalls(get, "java/util/Map", "isEmpty") != 1
                || countCalls(remove, "java/util/Map", "isEmpty") != 1)
            throw new AssertionError("Expected empty-map fast-path in both get and remove");
        verify(type, get);
        verify(type, remove);
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(cw);
        StringWriter sw = new StringWriter();
        CheckClassAdapter.verify(new ClassReader(cw.toByteArray()), OptiFineHooksTest.class.getClassLoader(), false,
                new PrintWriter(sw));
        if (!sw.toString().isEmpty())
            throw new AssertionError("DynamicLightsMap CheckClassAdapter failed:\n" + sw);

        // Kill-switch check
        System.setProperty("nativeterrain.noDynamicLightsDebox", "true");
        try {
            if (OptiFineHooks.targets("net.optifine.DynamicLightsMap"))
                throw new AssertionError("noDynamicLightsDebox failed to disable target");
        } finally {
            System.clearProperty("nativeterrain.noDynamicLightsDebox");
        }
    }

    @SuppressWarnings("unchecked")
    private static void testM5RepositionAndRebuildsHooks() {
        ClassNode type = buildM5RenderGlobal(false);
        type.fields.add(new FieldNode(ACC_PRIVATE, "field_175009_l", "Ljava/util/Set;", null, null));
        MethodNode m = (MethodNode) type.methods.get(0);
        // Prepend ViewFrustum.func_178163_a(DD)V call before setupTerrain loop
        InsnList repo = new InsnList();
        repo.add(new VarInsnNode(ALOAD, 0));
        repo.add(new FieldInsnNode(GETFIELD, GLOBAL, "field_175008_n", "Lnet/minecraft/client/renderer/ViewFrustum;"));
        repo.add(new InsnNode(DCONST_0));
        repo.add(new InsnNode(DCONST_0));
        repo.add(new MethodInsnNode(INVOKEVIRTUAL, "net/minecraft/client/renderer/ViewFrustum",
                "func_178163_a", "(DD)V", false));
        m.instructions.insert(repo);

        // Append M5 rebuildNear loop before final RETURN
        AbstractInsnNode ret = m.instructions.getLast();
        while (ret != null && ret.getOpcode() != RETURN) ret = ret.getPrevious();
        LabelNode rebLoop = new LabelNode(), rebBody = new LabelNode(), rebEnd = new LabelNode();
        InsnList reb = new InsnList();
        reb.add(new VarInsnNode(ALOAD, 0));
        reb.add(new FieldInsnNode(GETFIELD, GLOBAL, "field_175009_l", "Ljava/util/Set;"));
        reb.add(new VarInsnNode(ASTORE, 33));
        reb.add(new VarInsnNode(ALOAD, 0));
        reb.add(new MethodInsnNode(INVOKESTATIC, "com/google/common/collect/Sets", "newLinkedHashSet",
                "()Ljava/util/LinkedHashSet;", false));
        reb.add(new FieldInsnNode(PUTFIELD, GLOBAL, "field_175009_l", "Ljava/util/Set;"));
        reb.add(new FieldInsnNode(GETSTATIC, "net/optifine/Lagometer", "timerChunkUpdate",
                "Lnet/optifine/Lagometer$TimerNano;"));
        reb.add(new MethodInsnNode(INVOKEVIRTUAL, "net/optifine/Lagometer$TimerNano", "start", "()V", false));
        reb.add(new VarInsnNode(ALOAD, 0));
        reb.add(new FieldInsnNode(GETFIELD, GLOBAL, "field_72755_R", "Ljava/util/List;"));
        reb.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/List", "iterator", "()Ljava/util/Iterator;", true));
        reb.add(new VarInsnNode(ASTORE, 34));
        reb.add(rebLoop);
        reb.add(new VarInsnNode(ALOAD, 34));
        reb.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z", true));
        reb.add(new JumpInsnNode(IFEQ, rebEnd));
        reb.add(new VarInsnNode(ALOAD, 34));
        reb.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;", true));
        reb.add(new TypeInsnNode(CHECKCAST, INFO));
        reb.add(new VarInsnNode(ASTORE, 35));
        reb.add(new VarInsnNode(ALOAD, 35));
        reb.add(new FieldInsnNode(GETFIELD, INFO, "field_178036_a", "L" + SECTION + ";"));
        reb.add(new VarInsnNode(ASTORE, 36));
        reb.add(new VarInsnNode(ALOAD, 36));
        reb.add(new MethodInsnNode(INVOKEVIRTUAL, SECTION, "func_178569_m", "()Z", false));
        reb.add(new JumpInsnNode(IFNE, rebBody));
        reb.add(new VarInsnNode(ALOAD, 33));
        reb.add(new VarInsnNode(ALOAD, 36));
        reb.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/Set", "contains", "(Ljava/lang/Object;)Z", true));
        reb.add(new JumpInsnNode(IFEQ, rebLoop));
        reb.add(rebBody);
        reb.add(new JumpInsnNode(GOTO, rebLoop));
        reb.add(rebEnd);
        m.instructions.insertBefore(ret, reb);

        M5Hooks.patch(type, m, true, false);
        if (countCalls(m, "terrain/client/M5Queue", "reposition") != 1)
            throw new AssertionError("Expected M5Queue.reposition in setupTerrain");
        if (countCalls(m, "net/minecraft/client/renderer/ViewFrustum", "func_178163_a") != 0)
            throw new AssertionError("Unrouted ViewFrustum.func_178163_a remained");
        if (countCalls(m, "terrain/client/M5Queue", "rebuilds") != 1)
            throw new AssertionError("Expected M5Queue.rebuilds in setupTerrain rebuildNear loop");
        verify(type, m);
    }

    public static void run() {
        testReflectorForge();
        testChunkUtils();
        testDynamicLightsMap();
        testRenderChunkRebuild();
        testM5SectionHooks();
        testM5RenderGlobalHooks();
        testM5RepositionAndRebuildsHooks();
        System.out.println("PASS OptiFineHooks deboxing (incl. DynamicLightsMap) & M5Hooks bulk-drain/reposition/rebuilds bytecode tests");
    }

    private OptiFineHooksTest() {}
}
