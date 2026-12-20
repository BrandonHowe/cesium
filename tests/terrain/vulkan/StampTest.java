package terrain.vulkan;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicLong;
import terrain.client.SectionSearch;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;
import terrain.client.SectionStamp;

/** Exercise the actual edited methods at the original game class-file version. */
final class StampTest extends ClassLoader implements Opcodes {
    static void check(byte[] original) {
        ClassNode type = new ClassNode(ASM5);
        new ClassReader(original).accept(type, ClassReader.SKIP_DEBUG);
        if (!type.interfaces.contains("terrain/client/SectionStamp"))
            throw new AssertionError("Missing section stamps");
        if (!type.interfaces.contains("terrain/client/SectionStamp$Updates"))
            throw new AssertionError("Missing section rebuild hook");
        // Keep the class name so the field instructions are identical, but
        // construct without a live World or any OpenGL objects.
        ClassWriter writer = new ClassWriter(0);
        writer.visit(type.version, ACC_PUBLIC, type.name, null, "java/lang/Object",
                new String[] {"terrain/client/SectionStamp"});
        for (Object obj : type.fields) {
            FieldNode f = (FieldNode) obj;
            if (f.name.equals("field_178595_m") || f.name.equals("field_178593_n")
                    || f.name.startsWith("nt$")) f.accept(writer);
        }
        for (Object obj : type.methods) {
            MethodNode m = (MethodNode) obj;
            if (m.name.equals("func_178577_a") || m.name.equals("nt$attach")
                    || m.name.equals("func_178569_m") || m.name.equals("func_178575_a")) m.accept(writer);
        }
        MethodVisitor init = writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(ALOAD, 0);
        init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();
        writer.visitEnd();
        byte[] test = writer.toByteArray();
        Class<?> chunk = new StampTest().defineClass(null, test, 0, test.length);
        try {
            SectionStamp section = (SectionStamp) chunk.newInstance();
            Method change = chunk.getMethod("func_178575_a", boolean.class);
            Method asked = chunk.getMethod("func_178569_m");
            java.lang.reflect.Field stamp = SectionSearch.class.getDeclaredField("updateVersion");
            stamp.setAccessible(true);
            AtomicLong version = (AtomicLong) stamp.get(null);
            long expected = version.get();
            for (boolean requested : new boolean[] {false, true, true, false, true, false}) {
                change.invoke(section, requested);
                if (requested) expected++;
                if ((Boolean) asked.invoke(section) != requested || version.get() != expected)
                    throw new AssertionError("Missed section update");
            }
            Method set = chunk.getMethod("func_178577_a", int.class);
            if (!(Boolean) set.invoke(section, 123) || (Boolean) set.invoke(section, 123))
                throw new AssertionError("Unattached section");
            int[] a = {-1, -2}, b = {-3, -4};
            section.nt$attach(a, 1);
            if (a[0] != -1 || a[1] != 123 || (Boolean) set.invoke(section, 123))
                throw new AssertionError("Initial frame lost");
            a[1] = Integer.MAX_VALUE;
            if ((Boolean) set.invoke(section, Integer.MAX_VALUE) || !(Boolean) set.invoke(section, Integer.MIN_VALUE)
                    || a[1] != Integer.MIN_VALUE) throw new AssertionError("Shared section index");
            section.nt$attach(b, 0);
            if (b[0] != Integer.MIN_VALUE || !(Boolean) set.invoke(section, 77) || b[0] != 77
                    || b[1] != -4 || a[1] != Integer.MIN_VALUE) throw new AssertionError("Grid change");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
