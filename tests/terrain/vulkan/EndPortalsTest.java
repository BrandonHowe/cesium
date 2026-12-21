package terrain.vulkan;

import java.io.InputStream;
import net.minecraft.client.renderer.tileentity.TileEntityEndPortalRenderer;
import net.minecraft.tileentity.TileEntityEndPortal;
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
import terrain.launch.TerrainTransformer;

/**
 * Unit tests for Wave 9B-1 EndPortals batching, Y-grouping, lightmap tracking,
 * guards, and Forge/OptiFine M5 bytecode hooks.
 */
public final class EndPortalsTest implements Opcodes {
    private static final TerrainTransformer TRANSFORMER = new TerrainTransformer();
    private static int checks;

    private static void require(boolean ok, String what) {
        ++checks;
        if (!ok) throw new AssertionError(what);
    }

    private static void same(int expected, int actual, String what) {
        ++checks;
        if (expected != actual) throw new AssertionError(what + " expected " + expected + " but was " + actual);
    }

    private static byte[] readClass(String internalName) throws Exception {
        try (InputStream in = EndPortalsTest.class.getResourceAsStream("/" + internalName + ".class")) {
            if (in == null) throw new AssertionError("Missing class resource " + internalName);
            ClassReader r = new ClassReader(in);
            ClassWriter w = new ClassWriter(0);
            r.accept(w, 0);
            return w.toByteArray();
        }
    }

    private static int countCalls(ClassNode node, String methodName, String owner, String name) {
        int count = 0;
        for (Object o : node.methods) {
            MethodNode m = (MethodNode) o;
            if (!methodName.equals(m.name)) continue;
            for (AbstractInsnNode n : m.instructions.toArray()) {
                if (n instanceof MethodInsnNode) {
                    MethodInsnNode c = (MethodInsnNode) n;
                    if (owner.equals(c.owner) && name.equals(c.name)) count++;
                }
            }
        }
        return count;
    }

    private static void testBytecodeHooks() throws Exception {
        String target = "terrain/vulkan/EndPortals";

        // 1. Plain Forge RenderGlobal
        byte[] rgRaw = readClass("net/minecraft/client/renderer/RenderGlobal");
        String rgMapped = "net.minecraft.client.renderer.RenderGlobal";
        byte[] rgPatched = TRANSFORMER.transform(rgMapped, rgMapped, rgRaw);
        require(rgPatched != rgRaw, "RenderGlobal transformed");
        require(TRANSFORMER.transform(rgMapped, rgMapped, rgPatched) == rgPatched, "RenderGlobal idempotent");
        ClassNode rgNode = new ClassNode(ASM5);
        new ClassReader(rgPatched).accept(rgNode, 0);
        same(1, countCalls(rgNode, "func_180446_a", target, "beginPass"), "Forge RenderGlobal beginPass");
        same(1, countCalls(rgNode, "func_180446_a", target, "flush"), "Forge RenderGlobal flush");
        require(countCalls(rgNode, "func_180446_a", target, "endPass") >= 3, "Forge RenderGlobal endPass on all exits");

        // 2. OptiFine M5-shaped RenderGlobal
        ClassNode m5Rg = new ClassNode(ASM5);
        new ClassReader(rgRaw).accept(m5Rg, 0);
        for (Object o : m5Rg.methods) {
            MethodNode m = (MethodNode) o;
            if (!"func_180446_a".equals(m.name)) continue;
            int seen = 0;
            for (AbstractInsnNode n : m.instructions.toArray()) {
                if (n.getOpcode() == GETFIELD) {
                    FieldInsnNode f = (FieldInsnNode) n;
                    if ("field_72755_R".equals(f.name)) {
                        f.name = (seen++ == 0) ? "renderInfosEntities" : "renderInfosTileEntities";
                    }
                }
            }
        }
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        m5Rg.accept(cw);
        byte[] m5RgRaw = cw.toByteArray();
        byte[] m5RgPatched = TRANSFORMER.transform(rgMapped, rgMapped, m5RgRaw);
        require(m5RgPatched != m5RgRaw, "M5 RenderGlobal transformed");
        require(TRANSFORMER.transform(rgMapped, rgMapped, m5RgPatched) == m5RgPatched, "M5 RenderGlobal idempotent");
        ClassNode m5RgNode = new ClassNode(ASM5);
        new ClassReader(m5RgPatched).accept(m5RgNode, 0);
        same(1, countCalls(m5RgNode, "func_180446_a", target, "beginPass"), "M5 RenderGlobal beginPass");
        same(1, countCalls(m5RgNode, "func_180446_a", target, "flush"), "M5 RenderGlobal flush");
        require(countCalls(m5RgNode, "func_180446_a", target, "endPass") >= 3, "M5 RenderGlobal endPass");

        // 3. Plain Forge TileEntityEndPortalRenderer
        byte[] epRaw = readClass("net/minecraft/client/renderer/tileentity/TileEntityEndPortalRenderer");
        String epMapped = "net.minecraft.client.renderer.tileentity.TileEntityEndPortalRenderer";
        byte[] epPatched = TRANSFORMER.transform(epMapped, epMapped, epRaw);
        require(epPatched != epRaw, "TileEntityEndPortalRenderer transformed");
        require(TRANSFORMER.transform(epMapped, epMapped, epPatched) == epPatched, "TileEntityEndPortalRenderer idempotent");
        ClassNode epNode = new ClassNode(ASM5);
        new ClassReader(epPatched).accept(epNode, 0);
        same(1, countCalls(epNode, "func_180535_a", target, "enqueue"), "Forge EndPortalRenderer enqueue");

        // 4. OptiFine M5-shaped TileEntityEndPortalRenderer (with Config.isShaders() prefix)
        ClassNode m5Ep = new ClassNode(ASM5);
        new ClassReader(epRaw).accept(m5Ep, 0);
        for (Object o : m5Ep.methods) {
            MethodNode m = (MethodNode) o;
            if (!"func_180535_a".equals(m.name)
                    || !"(Lnet/minecraft/tileentity/TileEntityEndPortal;DDDFI)V".equals(m.desc)) continue;
            LabelNode cont = new LabelNode();
            InsnList prefix = new InsnList();
            prefix.add(new MethodInsnNode(INVOKESTATIC, "Config", "isShaders", "()Z", false));
            prefix.add(new JumpInsnNode(IFEQ, cont));
            prefix.add(new InsnNode(RETURN));
            prefix.add(cont);
            m.instructions.insert(prefix);
        }
        ClassWriter epCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        m5Ep.accept(epCw);
        byte[] m5EpRaw = epCw.toByteArray();
        byte[] m5EpPatched = TRANSFORMER.transform(epMapped, epMapped, m5EpRaw);
        require(m5EpPatched != m5EpRaw, "M5 EndPortalRenderer transformed");
        require(TRANSFORMER.transform(epMapped, epMapped, m5EpPatched) == m5EpPatched, "M5 EndPortalRenderer idempotent");
        ClassNode m5EpNode = new ClassNode(ASM5);
        new ClassReader(m5EpPatched).accept(m5EpNode, 0);
        same(1, countCalls(m5EpNode, "func_180535_a", target, "enqueue"), "M5 EndPortalRenderer enqueue");
    }

    private static final class CustomEndPortal extends TileEntityEndPortal {}

    private static final class CustomEndPortalRenderer extends TileEntityEndPortalRenderer {}

    private static Object allocateInstance(Class<?> cls) throws Exception {
        Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
        java.lang.reflect.Field f = unsafeCls.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return unsafeCls.getMethod("allocateInstance", Class.class).invoke(f.get(null), cls);
    }

    private static void testQueueAndGrouping() throws Exception {
        Shadow.headless();
        Shadow.glMultiTexCoord2f(0x84c1, 240f, 240f);
        TileEntityEndPortalRenderer renderer =
                (TileEntityEndPortalRenderer) allocateInstance(TileEntityEndPortalRenderer.class);
        TileEntityEndPortalRenderer customRenderer =
                (TileEntityEndPortalRenderer) allocateInstance(CustomEndPortalRenderer.class);
        TileEntityEndPortal te = new TileEntityEndPortal();
        CustomEndPortal customTe = new CustomEndPortal();

        // Outside pass: enqueue must return false.
        EndPortals.endPass();
        require(!EndPortals.isPassActive(), "pass initially inactive");
        require(!EndPortals.enqueue(renderer, te, 1, 2, 3, -1), "rejected outside pass");
        same(0, EndPortals.queuedCount(), "queue still empty");

        // Inside pass: guards reject destroyStage >= 0, subclasses, nulls.
        EndPortals.beginPassForTest();
        require(EndPortals.isPassActive(), "pass active");
        require(!EndPortals.enqueue(renderer, te, 1, 2, 3, 0), "rejected with destroyStage >= 0");
        require(!EndPortals.enqueue(customRenderer, te, 1, 2, 3, -1), "rejected custom renderer subclass");
        require(!EndPortals.enqueue(renderer, customTe, 1, 2, 3, -1), "rejected custom tile subclass");
        require(!EndPortals.enqueue(null, te, 1, 2, 3, -1), "rejected null renderer");
        require(!EndPortals.enqueue(renderer, null, 1, 2, 3, -1), "rejected null tile");
        same(0, EndPortals.queuedCount(), "guards queued nothing");

        // 270 portals at the same Y & same lightmap (Hypixel lobby pattern) -> grows cleanly, singleY & singleLight!
        for (int i = 0; i < 270; ++i) {
            require(EndPortals.enqueue(renderer, te, i, 64.0, -i, -1), "enqueued portal " + i);
        }
        same(270, EndPortals.queuedCount(), "270 portals queued");
        require(EndPortals.isSingleY(), "270 same-Y portals keep singleY=true");
        require(EndPortals.isSingleLight(), "270 same-light portals keep singleLight=true");

        // endPass resets queue and deactivates pass cleanly.
        EndPortals.endPass();
        require(!EndPortals.isPassActive(), "endPass clears active");
        same(0, EndPortals.queuedCount(), "endPass clears count");

        // Multi-Y + mixed lightmap grouping preserves insertion order per distinct Y bucket.
        EndPortals.beginPassForTest();
        Shadow.glMultiTexCoord2f(0x84c1, 240f, 240f);
        require(EndPortals.enqueue(renderer, te, 0, 4.0, 0, -1), "p0");
        Shadow.glMultiTexCoord2f(0x84c1, 240f, 128f);
        require(EndPortals.enqueue(renderer, te, 1, 10.0, 0, -1), "p1");
        require(EndPortals.enqueue(renderer, te, 2, 4.0, 1, -1), "p2");
        require(EndPortals.enqueue(renderer, te, 3, -2.5, 0, -1), "p3");
        require(EndPortals.enqueue(renderer, te, 4, 10.0, 2, -1), "p4");
        require(EndPortals.enqueue(renderer, te, 5, 4.0, 2, -1), "p5");
        same(6, EndPortals.queuedCount(), "6 portals queued");
        require(!EndPortals.isSingleY(), "mixed Y clears singleY");
        require(!EndPortals.isSingleLight(), "mixed light clears singleLight");

        int groups = EndPortals.buildYGroups(6);
        same(3, groups, "3 distinct Y groups");
        require(EndPortals.groupYAt(0) == 4.0, "group 0 Y == 4.0");
        same(3, EndPortals.groupSizeAt(0), "group 0 size == 3");
        int g0a = EndPortals.groupHeadAt(0);
        int g0b = EndPortals.nextIndexOf(g0a);
        int g0c = EndPortals.nextIndexOf(g0b);
        same(0, g0a, "group 0 elem 0");
        same(2, g0b, "group 0 elem 1");
        same(5, g0c, "group 0 elem 2");
        same(-1, EndPortals.nextIndexOf(g0c), "group 0 terminator");

        require(EndPortals.groupYAt(1) == 10.0, "group 1 Y == 10.0");
        same(2, EndPortals.groupSizeAt(1), "group 1 size == 2");
        int g1a = EndPortals.groupHeadAt(1);
        int g1b = EndPortals.nextIndexOf(g1a);
        same(1, g1a, "group 1 elem 0");
        same(4, g1b, "group 1 elem 1");
        same(-1, EndPortals.nextIndexOf(g1b), "group 1 terminator");

        require(EndPortals.groupYAt(2) == -2.5, "group 2 Y == -2.5");
        same(1, EndPortals.groupSizeAt(2), "group 2 size == 1");
        same(3, EndPortals.groupHeadAt(2), "group 2 elem 0");
        same(-1, EndPortals.nextIndexOf(3), "group 2 terminator");

        EndPortals.endPass();
    }

    public static void run() throws Exception {
        testBytecodeHooks();
        testQueueAndGrouping();
        System.out.println("PASS EndPortalsTest (" + checks + " checks)");
    }

    public static void main(String[] args) throws Exception {
        run();
    }
}
