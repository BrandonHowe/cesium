package terrain.launch;

import java.io.InputStream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;

/** Bytecode tests for the RenderPlayer event, item frame holder and entity light hooks. */
public final class PlayerFramesHookTest implements Opcodes {
    private static final String PLAYER = "net/minecraft/client/renderer/entity/RenderPlayer";
    private static final String FRAME = "net/minecraft/client/renderer/tileentity/RenderItemFrame";
    private static final String ITEM = "net/minecraft/entity/item/EntityItem";
    private static final String BUS = "net/minecraftforge/fml/common/eventhandler/EventBus";

    private static ClassNode type(String name) {
        ClassNode type = new ClassNode(ASM5);
        type.version = V1_8;
        type.access = ACC_PUBLIC;
        type.name = name;
        type.superName = "java/lang/Object";
        return type;
    }

    private static ClassNode verified(ClassNode type) throws Exception {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(writer);
        ClassNode check = new ClassNode(ASM5);
        new ClassReader(writer.toByteArray()).accept(check, 0);
        for (Object raw : check.methods) {
            MethodNode method = (MethodNode) raw;
            if (method.instructions.size() != 0) new Analyzer(new BasicVerifier()).analyze(check.name, method);
        }
        return check;
    }

    private static int count(MethodNode method, int opcode, String owner, String name) {
        int count = 0;
        for (AbstractInsnNode n : method.instructions.toArray()) {
            if (n.getOpcode() != opcode) continue;
            if (n instanceof TypeInsnNode && owner.equals(((TypeInsnNode) n).desc)) ++count;
            if (n instanceof MethodInsnNode && owner.equals(((MethodInsnNode) n).owner)
                    && name.equals(((MethodInsnNode) n).name)) ++count;
        }
        return count;
    }

    private static MethodNode method(ClassNode type, String name) {
        for (Object raw : type.methods)
            if (name.equals(((MethodNode) raw).name)) return (MethodNode) raw;
        throw new AssertionError("Missing " + name);
    }

    // The site as Forge and OptiFine M5 both compile it. A different float local makes it a foreign shape.
    private static void playerSite(InsnList code, String event, int ticks) {
        code.add(new FieldInsnNode(GETSTATIC, "net/minecraftforge/common/MinecraftForge", "EVENT_BUS",
                "L" + BUS + ";"));
        code.add(new TypeInsnNode(NEW, event));
        code.add(new InsnNode(DUP));
        code.add(new VarInsnNode(ALOAD, 1));
        code.add(new VarInsnNode(ALOAD, 0));
        if (ticks >= 0) code.add(new VarInsnNode(FLOAD, ticks));
        else code.add(new InsnNode(FCONST_1));
        code.add(new VarInsnNode(DLOAD, 2));
        code.add(new VarInsnNode(DLOAD, 4));
        code.add(new VarInsnNode(DLOAD, 6));
        code.add(new MethodInsnNode(INVOKESPECIAL, event, "<init>",
                "(Lnet/minecraft/entity/player/EntityPlayer;L" + PLAYER + ";FDDD)V", false));
        code.add(new MethodInsnNode(INVOKEVIRTUAL, BUS, "post",
                "(Lnet/minecraftforge/fml/common/eventhandler/Event;)Z", false));
    }

    @SuppressWarnings("unchecked")
    private static void testPlayerEvents() throws Exception {
        String pre = "net/minecraftforge/client/event/RenderPlayerEvent$Pre";
        String post = "net/minecraftforge/client/event/RenderPlayerEvent$Post";
        ClassNode type = type(PLAYER);
        MethodNode render = new MethodNode(ACC_PUBLIC, "func_76986_a",
                "(Lnet/minecraft/client/entity/AbstractClientPlayer;DDDFF)V", null, null);
        LabelNode drawn = new LabelNode();
        playerSite(render.instructions, pre, 9);
        render.instructions.add(new JumpInsnNode(IFEQ, drawn));
        render.instructions.add(new InsnNode(RETURN));
        render.instructions.add(drawn);
        playerSite(render.instructions, post, 9);
        render.instructions.add(new InsnNode(POP));
        render.instructions.add(new InsnNode(RETURN));
        type.methods.add(render);
        // A constant where the game loads a local is not the game's site and stays as it is.
        MethodNode foreign = new MethodNode(ACC_PUBLIC, "foreign",
                "(Lnet/minecraft/client/entity/AbstractClientPlayer;DDDFF)V", null, null);
        playerSite(foreign.instructions, pre, -1);
        foreign.instructions.add(new InsnNode(POP));
        foreign.instructions.add(new InsnNode(RETURN));
        type.methods.add(foreign);

        if (!EntityHooks.patchPlayerEvents(type)) throw new AssertionError("RenderPlayerEvent sites not patched");
        if (EntityHooks.patchPlayerEvents(type)) throw new AssertionError("RenderPlayerEvent sites patched twice");
        ClassNode check = verified(type);
        MethodNode patched = method(check, "func_76986_a");
        if (count(patched, NEW, pre, "") + count(patched, NEW, post, "") != 0
                || count(patched, INVOKEVIRTUAL, BUS, "post") != 0)
            throw new AssertionError("RenderPlayerEvent allocation remained");
        if (count(patched, INVOKESTATIC, "terrain/vulkan/Events", "postPlayerPre") != 1
                || count(patched, INVOKESTATIC, "terrain/vulkan/Events", "postPlayerPost") != 1)
            throw new AssertionError("Missing Events.postPlayerPre or postPlayerPost");
        for (AbstractInsnNode n : patched.instructions.toArray())
            if (n instanceof MethodInsnNode && "terrain/vulkan/Events".equals(((MethodInsnNode) n).owner)
                    && !("(Lnet/minecraft/entity/player/EntityPlayer;L" + PLAYER + ";FDDD)Z")
                            .equals(((MethodInsnNode) n).desc))
                throw new AssertionError("Player event bridge descriptor");
        MethodNode kept = method(check, "foreign");
        if (count(kept, NEW, pre, "") != 1 || count(kept, INVOKEVIRTUAL, BUS, "post") != 1)
            throw new AssertionError("Foreign RenderPlayerEvent site was rewritten");
    }

    private static final int PLAIN = 0, REUSED_SLOT = 1, ESCAPES = 2, LOOPS = 3, STORED_AGAIN = 4;

    // RenderItemFrame.func_82402_b reduced to what the holder analysis reads.
    @SuppressWarnings("unchecked")
    private static ClassNode frame(int shape) {
        ClassNode type = type(FRAME);
        MethodNode render = new MethodNode(ACC_PRIVATE, "func_82402_b",
                "(Lnet/minecraft/entity/item/EntityItemFrame;)V", null, null);
        InsnList code = render.instructions;
        LabelNode top = new LabelNode();
        code.add(new VarInsnNode(ALOAD, 1));
        code.add(new MethodInsnNode(INVOKEVIRTUAL, "net/minecraft/entity/item/EntityItemFrame", "func_82335_i",
                "()Lnet/minecraft/item/ItemStack;", false));
        code.add(new VarInsnNode(ASTORE, 2));
        if (shape == REUSED_SLOT) {
            // OptiFine's distance check keeps the player in the slot the holder takes later.
            code.add(new VarInsnNode(ALOAD, 1));
            code.add(new VarInsnNode(ASTORE, 3));
            code.add(new VarInsnNode(ALOAD, 3));
            code.add(new MethodInsnNode(INVOKEVIRTUAL, "java/lang/Object", "hashCode", "()I", false));
            code.add(new InsnNode(POP));
        }
        code.add(top);
        code.add(new TypeInsnNode(NEW, ITEM));
        code.add(new InsnNode(DUP));
        code.add(new VarInsnNode(ALOAD, 1));
        code.add(new FieldInsnNode(GETFIELD, "net/minecraft/entity/item/EntityItemFrame", "field_70170_p",
                "Lnet/minecraft/world/World;"));
        code.add(new InsnNode(DCONST_0));
        code.add(new InsnNode(DCONST_0));
        code.add(new InsnNode(DCONST_0));
        code.add(new VarInsnNode(ALOAD, 2));
        code.add(new MethodInsnNode(INVOKESPECIAL, ITEM, "<init>",
                "(Lnet/minecraft/world/World;DDDLnet/minecraft/item/ItemStack;)V", false));
        code.add(new VarInsnNode(ASTORE, 3));
        code.add(new VarInsnNode(ALOAD, 3));
        code.add(new MethodInsnNode(INVOKEVIRTUAL, ITEM, "func_92059_d", "()Lnet/minecraft/item/ItemStack;", false));
        code.add(new InsnNode(POP));
        code.add(new VarInsnNode(ALOAD, 3));
        code.add(new InsnNode(FCONST_0));
        code.add(new FieldInsnNode(PUTFIELD, ITEM, "field_70290_d", "F"));
        if (shape == ESCAPES) {
            code.add(new VarInsnNode(ALOAD, 3));
            code.add(new MethodInsnNode(INVOKEVIRTUAL, "java/lang/Object", "hashCode", "()I", false));
            code.add(new InsnNode(POP));
        }
        if (shape == STORED_AGAIN) {
            code.add(new InsnNode(ACONST_NULL));
            code.add(new VarInsnNode(ASTORE, 3));
        }
        if (shape == LOOPS) {
            code.add(new VarInsnNode(ALOAD, 2));
            code.add(new JumpInsnNode(IFNULL, top));
        }
        code.add(new InsnNode(RETURN));
        type.methods.add(render);
        return type;
    }

    private static void testFrameShapes() throws Exception {
        for (int shape : new int[] {PLAIN, REUSED_SLOT}) {
            ClassNode type = frame(shape);
            if (!EntityHooks.patchItemFrame(type)) throw new AssertionError("Item frame shape " + shape + " not patched");
            if (EntityHooks.patchItemFrame(type)) throw new AssertionError("Item frame shape " + shape + " patched twice");
            MethodNode patched = method(verified(type), "func_82402_b");
            if (count(patched, NEW, ITEM, "") != 0 || count(patched, INVOKESPECIAL, ITEM, "<init>") != 0
                    || count(patched, INVOKESTATIC, "terrain/vulkan/Frames", "holder") != 1)
                throw new AssertionError("Item frame holder not installed in shape " + shape);
        }
        // A holder that leaves the method, is replaced or can be seen by earlier code stays a new entity.
        for (int shape : new int[] {ESCAPES, LOOPS, STORED_AGAIN}) {
            ClassNode type = frame(shape);
            if (EntityHooks.patchItemFrame(type)) throw new AssertionError("Unsafe item frame shape " + shape + " patched");
            MethodNode kept = method(verified(type), "func_82402_b");
            if (count(kept, NEW, ITEM, "") != 1 || count(kept, INVOKESTATIC, "terrain/vulkan/Frames", "holder") != 0)
                throw new AssertionError("Unsafe item frame shape " + shape + " changed");
        }
    }

    private static ClassNode game(String name) throws Exception {
        try (InputStream in = PlayerFramesHookTest.class.getResourceAsStream("/" + name + ".class")) {
            if (in == null) throw new AssertionError("Missing class resource " + name);
            ClassNode type = new ClassNode(ASM5);
            new ClassReader(in).accept(type, 0);
            return type;
        }
    }

    private static void testGameClasses() throws Exception {
        ClassNode frame = game(FRAME);
        if (!EntityHooks.patch(frame)) throw new AssertionError("Game RenderItemFrame not patched");
        if (EntityHooks.patch(frame)) throw new AssertionError("Game RenderItemFrame patched twice");
        MethodNode render = method(verified(frame), "func_82402_b");
        if (count(render, NEW, ITEM, "") != 0 || count(render, INVOKESTATIC, "terrain/vulkan/Frames", "holder") != 1)
            throw new AssertionError("Game RenderItemFrame holder hook");

        ClassNode manager = game("net/minecraft/client/renderer/entity/RenderManager");
        if (!VulkanHooks.patch(manager)) throw new AssertionError("Game RenderManager not patched");
        if (VulkanHooks.patch(manager)) throw new AssertionError("Game RenderManager patched twice");
        int eye = 0, stock = 0;
        for (Object raw : manager.methods) {
            eye += count((MethodNode) raw, INVOKESTATIC, "terrain/vulkan/EntityLight", "eye");
            stock += count((MethodNode) raw, INVOKEVIRTUAL, "net/minecraft/entity/Entity", "func_70070_b");
        }
        // RenderManager asks once in func_147936_a and once in func_178635_a.
        if (eye != 2 || stock != 0) throw new AssertionError("Entity light hook count " + eye + "/" + stock);

        ClassNode living = game("net/minecraft/client/renderer/entity/RendererLivingEntity");
        if (!VulkanHooks.patch(living)) throw new AssertionError("Game RendererLivingEntity not patched");
        if (VulkanHooks.patch(living)) throw new AssertionError("Game RendererLivingEntity patched twice");
        MethodNode tint = method(living, "func_177092_a");
        if (count(tint, INVOKESTATIC, "terrain/vulkan/EntityLight", "tint") != 1
                || count(tint, INVOKEVIRTUAL, "net/minecraft/entity/EntityLivingBase", "func_70013_c") != 0)
            throw new AssertionError("Brightness hook missing from func_177092_a");
    }

    public static void run() throws Exception {
        testPlayerEvents();
        testFrameShapes();
        testGameClasses();
        System.out.println("PASS player and item frame bytecode tests (player events, item frame holder, entity light)");
    }

    private PlayerFramesHookTest() {}
}
