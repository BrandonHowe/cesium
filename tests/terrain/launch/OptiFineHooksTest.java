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
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicVerifier;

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

    public static void run() {
        testReflectorForge();
        testChunkUtils();
        testRenderChunkRebuild();
        testM5SectionHooks();
        testM5RenderGlobalHooks();
        System.out.println("PASS OptiFineHooks deboxing & M5Hooks bulk-drain bytecode tests");
    }

    private OptiFineHooksTest() {}
}
