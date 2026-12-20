package terrain.launch;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.List;
import net.minecraft.entity.DataWatcher;
import net.minecraft.entity.Entity;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;
import terrain.vulkan.Vulkan;

/** Bytecode and runtime execution tests for WatcherHooks, EntityHooks and Armor hooks. */
public final class WatcherTest implements Opcodes {
    private static final class IsolatedLoader extends ClassLoader {
        private final String targetName;
        private final byte[] targetBytes;

        IsolatedLoader(String targetName, byte[] targetBytes) {
            super(WatcherTest.class.getClassLoader());
            this.targetName = targetName;
            this.targetBytes = targetBytes;
        }

        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (targetName.equals(name)) {
                Class<?> c = findLoadedClass(name);
                if (c == null) c = defineClass(name, targetBytes, 0, targetBytes.length);
                if (resolve) resolveClass(c);
                return c;
            }
            return super.loadClass(name, resolve);
        }
    }

    private static byte[] readResource(String path) throws Exception {
        try (InputStream in = WatcherTest.class.getResourceAsStream(path)) {
            if (in == null) throw new AssertionError("Missing resource " + path);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static void verifyAll(ClassNode type) throws Exception {
        for (Object raw : type.methods) {
            MethodNode m = (MethodNode) raw;
            if (m.instructions.size() == 0) continue;
            new Analyzer(new BasicVerifier()).analyze(type.name, m);
        }
    }

    private static final class DummyEntity extends Entity {
        DummyEntity() { super(null); }
        @Override protected void func_70088_a() {}
        @Override protected void func_70037_a(net.minecraft.nbt.NBTTagCompound tag) {}
        @Override protected void func_70014_b(net.minecraft.nbt.NBTTagCompound tag) {}
    }

    private static void testWatcherMirror() throws Exception {
        byte[] raw = readResource("/net/minecraft/entity/DataWatcher.class");
        ClassNode type = new ClassNode(ASM5);
        new ClassReader(raw).accept(type, 0);
        if (!WatcherHooks.patch(type)) throw new AssertionError("WatcherHooks did not patch DataWatcher");
        if (WatcherHooks.patch(type)) throw new AssertionError("WatcherHooks patched DataWatcher twice");
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(writer);
        byte[] patched = writer.toByteArray();

        ClassNode check = new ClassNode(ASM5);
        new ClassReader(patched).accept(check, 0);
        verifyAll(check);

        // Load and execute the transformed DataWatcher in an isolated ClassLoader.
        // Use MethodHandles so unrelated PacketBuffer methods don't require Netty on test_cp.
        IsolatedLoader loader = new IsolatedLoader("net.minecraft.entity.DataWatcher", patched);
        Class<?> dwClass = loader.loadClass("net.minecraft.entity.DataWatcher");
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        MethodHandle ctor = lookup.findConstructor(dwClass, MethodType.methodType(void.class, Entity.class));
        Object dw;
        try {
            dw = ctor.invoke((Entity) null);
        } catch (Throwable t) {
            throw new AssertionError("Failed to instantiate transformed DataWatcher", t);
        }
        MethodHandle addObj = lookup.findVirtual(dwClass, "func_75682_a",
                MethodType.methodType(void.class, int.class, Object.class));
        MethodHandle addByType = lookup.findVirtual(dwClass, "func_82709_a",
                MethodType.methodType(void.class, int.class, int.class));
        MethodHandle updateObj = lookup.findVirtual(dwClass, "func_75692_b",
                MethodType.methodType(void.class, int.class, Object.class));
        MethodHandle updateList = lookup.findVirtual(dwClass, "func_75687_a",
                MethodType.methodType(void.class, List.class));
        MethodHandle getByte = lookup.findVirtual(dwClass, "func_75683_a",
                MethodType.methodType(byte.class, int.class));
        MethodHandle getInt = lookup.findVirtual(dwClass, "func_75679_c",
                MethodType.methodType(int.class, int.class));
        MethodHandle getString = lookup.findVirtual(dwClass, "func_75681_e",
                MethodType.methodType(String.class, int.class));
        MethodHandle getFloat = lookup.findVirtual(dwClass, "func_111145_d",
                MethodType.methodType(float.class, int.class));

        try {
            addObj.invoke(dw, 0, Byte.valueOf((byte) 0x20));
            addObj.invoke(dw, 2, "Hello");
            addObj.invoke(dw, 6, Float.valueOf(20.0F));
            addObj.invoke(dw, 31, Integer.valueOf(99));
            addByType.invoke(dw, 5, 4);

            Field ownerField = Vulkan.class.getDeclaredField("owner");
            ownerField.setAccessible(true);
            Object prevOwner = ownerField.get(null);
            // Locked path (Vulkan inactive).
            ownerField.set(null, null);
            if ((byte) getByte.invoke(dw, 0) != (byte) 0x20
                    || !"Hello".equals(getString.invoke(dw, 2))
                    || (float) getFloat.invoke(dw, 6) != 20.0F
                    || (int) getInt.invoke(dw, 31) != 99) {
                throw new AssertionError("Locked DataWatcher path failed");
            }

            // Lock-free mirror path (Vulkan active on render thread).
            ownerField.set(null, Thread.currentThread());
            try {
                if ((byte) getByte.invoke(dw, 0) != (byte) 0x20
                        || !"Hello".equals(getString.invoke(dw, 2))
                        || (float) getFloat.invoke(dw, 6) != 20.0F
                        || (int) getInt.invoke(dw, 31) != 99) {
                    throw new AssertionError("Mirrored DataWatcher read mismatch");
                }
                // Verify mirror is populated in terrain$mirror array.
                Field mirrorField = dwClass.getDeclaredField("terrain$mirror");
                mirrorField.setAccessible(true);
                Object[] mirror = (Object[]) mirrorField.get(dw);
                if (mirror.length != 32 || mirror[0] == null || mirror[2] == null
                        || mirror[5] == null || mirror[31] == null)
                    throw new AssertionError("terrain$mirror missing entries");

                // Update via updateObject and updateWatchedObjectsFromList and verify mirror visibility.
                DataWatcher.WatchableObject incoming = new DataWatcher.WatchableObject(4, 2, "Updated");
                Field entityField = dwClass.getDeclaredField("field_151511_a");
                entityField.setAccessible(true);
                entityField.set(dw, new DummyEntity());
                updateObj.invoke(dw, 0, Byte.valueOf((byte) 0x21));
                updateList.invoke(dw, Collections.singletonList(incoming));
                if ((byte) getByte.invoke(dw, 0) != (byte) 0x21 || !"Updated".equals(getString.invoke(dw, 2)))
                    throw new AssertionError("Updated values not visible via mirror");
            } finally {
                ownerField.set(null, prevOwner);
            }
        } catch (AssertionError e) {
            throw e;
        } catch (Throwable t) {
            throw new AssertionError("Transformed DataWatcher invocation failed", t);
        }
    }

    @SuppressWarnings("unchecked")
    private static void testPlainForgeLivingEvents() throws Exception {
        ClassNode type = new ClassNode(ASM5);
        type.version = V1_8;
        type.access = ACC_PUBLIC;
        type.name = "net/minecraft/client/renderer/entity/RendererLivingEntity";
        type.superName = "java/lang/Object";

        String[] events = {
            "net/minecraftforge/client/event/RenderLivingEvent$Pre",
            "net/minecraftforge/client/event/RenderLivingEvent$Post",
            "net/minecraftforge/client/event/RenderLivingEvent$Specials$Pre",
            "net/minecraftforge/client/event/RenderLivingEvent$Specials$Post"
        };
        String[] expected = {"postLivingPre", "postLivingPost", "postSpecialsPre", "postSpecialsPost"};
        String initDesc =
                "(Lnet/minecraft/entity/EntityLivingBase;Lnet/minecraft/client/renderer/entity/RendererLivingEntity;DDD)V";

        for (int i = 0; i < events.length; ++i) {
            MethodNode m = new MethodNode(ACC_PUBLIC, "site" + i,
                    "(Lnet/minecraft/entity/EntityLivingBase;DDD)Z", null, null);
            m.instructions.add(new FieldInsnNode(GETSTATIC, "net/minecraftforge/common/MinecraftForge",
                    "EVENT_BUS", "Lnet/minecraftforge/fml/common/eventhandler/EventBus;"));
            m.instructions.add(new TypeInsnNode(NEW, events[i]));
            m.instructions.add(new InsnNode(DUP));
            m.instructions.add(new VarInsnNode(ALOAD, 1));
            m.instructions.add(new VarInsnNode(ALOAD, 0));
            m.instructions.add(new VarInsnNode(DLOAD, 2));
            m.instructions.add(new VarInsnNode(DLOAD, 4));
            m.instructions.add(new VarInsnNode(DLOAD, 6));
            m.instructions.add(new MethodInsnNode(INVOKESPECIAL, events[i], "<init>", initDesc, false));
            m.instructions.add(new MethodInsnNode(INVOKEVIRTUAL, "net/minecraftforge/fml/common/eventhandler/EventBus",
                    "post", "(Lnet/minecraftforge/fml/common/eventhandler/Event;)Z", false));
            m.instructions.add(new InsnNode(IRETURN));
            type.methods.add(m);
        }

        if (!EntityHooks.patchLivingEvents(type))
            throw new AssertionError("EntityHooks did not patch plain-Forge RenderLivingEvent sites");
        if (EntityHooks.patchLivingEvents(type))
            throw new AssertionError("EntityHooks patched RenderLivingEvent sites twice");

        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(cw);
        ClassNode verified = new ClassNode(ASM5);
        new ClassReader(cw.toByteArray()).accept(verified, 0);
        verifyAll(verified);

        for (int i = 0; i < events.length; ++i) {
            MethodNode m = (MethodNode) verified.methods.get(i);
            boolean found = false;
            for (AbstractInsnNode n : m.instructions.toArray()) {
                if (n.getOpcode() == NEW) throw new AssertionError("Event allocation remained in site" + i);
                if (n instanceof MethodInsnNode) {
                    MethodInsnNode call = (MethodInsnNode) n;
                    if ("terrain/vulkan/Events".equals(call.owner) && expected[i].equals(call.name)) found = true;
                }
            }
            if (!found) throw new AssertionError("Missing Events." + expected[i] + " in site" + i);
        }
    }

    @SuppressWarnings("unchecked")
    private static void testForgeArmorResourceHook() throws Exception {
        ClassNode type = new ClassNode(ASM5);
        type.version = V1_8;
        type.access = ACC_PUBLIC;
        type.name = "net/minecraft/client/renderer/entity/layers/LayerArmorBase";
        type.superName = "java/lang/Object";

        MethodNode m = new MethodNode(ACC_PUBLIC, "getArmorResource",
                "(Lnet/minecraft/entity/Entity;Lnet/minecraft/item/ItemStack;ILjava/lang/String;)Lnet/minecraft/util/ResourceLocation;",
                null, null);
        m.instructions.add(new InsnNode(ACONST_NULL));
        m.instructions.add(new InsnNode(ARETURN));
        type.methods.add(m);

        if (!VulkanHooks.patch(type)) throw new AssertionError("VulkanHooks did not patch getArmorResource");
        if (VulkanHooks.patch(type)) throw new AssertionError("VulkanHooks patched getArmorResource twice");

        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(cw);
        ClassNode verified = new ClassNode(ASM5);
        new ClassReader(cw.toByteArray()).accept(verified, 0);
        verifyAll(verified);
    }

    public static void run() throws Exception {
        testWatcherMirror();
        testPlainForgeLivingEvents();
        testForgeArmorResourceHook();
        System.out.println("PASS Wave 1A bytecode & DataWatcher mirror tests");
    }

    private WatcherTest() {}
}
