package terrain.vulkan;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.IChatComponent;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import terrain.launch.TerrainTransformer;

/**
 * Unit tests for Wave 1B: TileHooks bytecode transforms (against real SRG
 * classes plus Forge/OptiFine-shaped variants), TextureManager epoch cache,
 * Tiles light/box helpers, Signs key/stability logic, and Skulls/Banner caches.
 */
public final class TileCacheTest implements Opcodes {
    private static final TerrainTransformer TRANSFORMER = new TerrainTransformer();
    private static final Set<String> API = new HashSet<>();

    static {
        registerApi(Tiles.class);
        registerApi(Signs.class);
        registerApi(Skulls.class);
    }

    private static void registerApi(Class<?> cls) {
        String owner = Type.getInternalName(cls);
        for (Method m : cls.getDeclaredMethods()) {
            int mod = m.getModifiers();
            if (Modifier.isPublic(mod) && Modifier.isStatic(mod)) {
                API.add(owner + "." + m.getName() + Type.getMethodDescriptor(m));
            }
        }
    }

    private static byte[] readClass(String internalName) throws Exception {
        try (InputStream in = TileCacheTest.class.getResourceAsStream("/" + internalName + ".class")) {
            if (in == null) throw new AssertionError("Missing class resource " + internalName);
            ClassReader r = new ClassReader(in);
            ClassWriter w = new ClassWriter(0);
            r.accept(w, 0);
            return w.toByteArray();
        }
    }

    private static ClassNode transformAndVerify(String internalName, byte[] raw) {
        String mapped = internalName.replace('/', '.');
        byte[] patched = TRANSFORMER.transform(mapped, mapped, raw);
        if (patched == raw) throw new AssertionError("Expected transform on " + mapped);
        byte[] twice = TRANSFORMER.transform(mapped, mapped, patched);
        if (twice != patched) throw new AssertionError("Double transform not idempotent on " + mapped);
        ClassNode node = new ClassNode(ASM5);
        new ClassReader(patched).accept(node, 0);
        for (Object o : node.methods) {
            for (AbstractInsnNode n : ((MethodNode) o).instructions.toArray()) {
                if (!(n instanceof MethodInsnNode)) continue;
                MethodInsnNode call = (MethodInsnNode) n;
                if ("terrain/vulkan/Tiles".equals(call.owner)
                        || "terrain/vulkan/Signs".equals(call.owner)
                        || "terrain/vulkan/Skulls".equals(call.owner)) {
                    String sig = call.owner + "." + call.name + call.desc;
                    if (!API.contains(sig)) {
                        throw new AssertionError("Invalid Wave 1B hook target: " + sig + " in " + mapped);
                    }
                }
            }
        }
        return node;
    }

    private static int countCalls(ClassNode node, String methodName, String owner, String name) {
        int count = 0;
        for (Object o : node.methods) {
            MethodNode m = (MethodNode) o;
            if (methodName != null && !methodName.equals(m.name)) continue;
            for (AbstractInsnNode n : m.instructions.toArray()) {
                if (n instanceof MethodInsnNode) {
                    MethodInsnNode c = (MethodInsnNode) n;
                    if (owner.equals(c.owner) && name.equals(c.name)) count++;
                }
            }
        }
        return count;
    }

    @SuppressWarnings("unchecked")
    private static void testBytecodeHooks() throws Exception {
        // 1. TileEntity (stock SRG + synthetic Forge getRenderBoundingBox)
        byte[] teBytes = readClass("net/minecraft/tileentity/TileEntity");
        ClassNode tePatched = transformAndVerify("net/minecraft/tileentity/TileEntity", teBytes);
        if (!tePatched.interfaces.contains("terrain/vulkan/Tiles$TileCache")) {
            throw new AssertionError("TileEntity missing TileCache interface");
        }
        // Augment TileEntity with Forge's getRenderBoundingBox() and verify wrapping.
        ClassNode teForge = new ClassNode(ASM5);
        new ClassReader(teBytes).accept(teForge, 0);
        MethodNode getBox = new MethodNode(ACC_PUBLIC, "getRenderBoundingBox",
                "()Lnet/minecraft/util/AxisAlignedBB;", null, null);
        getBox.instructions.add(new InsnNode(ACONST_NULL));
        getBox.instructions.add(new InsnNode(ARETURN));
        teForge.methods.add(getBox);
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        teForge.accept(cw);
        ClassNode teForgePatched = transformAndVerify("net/minecraft/tileentity/TileEntity", cw.toByteArray());
        if (countCalls(teForgePatched, "getRenderBoundingBox", "terrain/vulkan/Tiles", "cachedBox") != 1
                || countCalls(teForgePatched, "getRenderBoundingBox", "terrain/vulkan/Tiles", "storeBox") != 1) {
            throw new AssertionError("TileEntity.getRenderBoundingBox not wrapped");
        }

        // 2. TileEntitySign
        ClassNode signNode = transformAndVerify("net/minecraft/tileentity/TileEntitySign",
                readClass("net/minecraft/tileentity/TileEntitySign"));
        if (!signNode.interfaces.contains("terrain/vulkan/Signs$SignCache")) {
            throw new AssertionError("TileEntitySign missing SignCache interface");
        }

        // 3. ResourceLocation
        ClassNode rlNode = transformAndVerify("net/minecraft/util/ResourceLocation",
                readClass("net/minecraft/util/ResourceLocation"));
        if (!rlNode.interfaces.contains("terrain/vulkan/Tiles$TexCache")) {
            throw new AssertionError("ResourceLocation missing TexCache interface");
        }

        // 4. TextureManager
        ClassNode tmNode = transformAndVerify("net/minecraft/client/renderer/texture/TextureManager",
                readClass("net/minecraft/client/renderer/texture/TextureManager"));
        if (countCalls(tmNode, "func_110577_a", "terrain/vulkan/Tiles", "lookupTexture") != 1) {
            throw new AssertionError("TextureManager.bindTexture missing lookupTexture");
        }
        if (countCalls(tmNode, "func_110579_a", "terrain/vulkan/Tiles", "invalidateTextures") < 1
                || countCalls(tmNode, "func_147645_c", "terrain/vulkan/Tiles", "invalidateTextures") < 1
                || countCalls(tmNode, "func_110549_a", "terrain/vulkan/Tiles", "onResourceReload") < 1) {
            throw new AssertionError("TextureManager missing epoch invalidation hooks");
        }

        // 5. RenderHelper
        ClassNode rhNode = transformAndVerify("net/minecraft/client/renderer/RenderHelper",
                readClass("net/minecraft/client/renderer/RenderHelper"));
        if (countCalls(rhNode, "func_74519_b", "terrain/vulkan/Tiles", "onStandardLightingApplied") != 1
                || countCalls(rhNode, "func_74518_a", "terrain/vulkan/Tiles", "invalidateLighting") != 1) {
            throw new AssertionError("RenderHelper hooks missing");
        }

        // 6. RenderGlobal & WorldClient
        ClassNode rgNode = transformAndVerify("net/minecraft/client/renderer/RenderGlobal",
                readClass("net/minecraft/client/renderer/RenderGlobal"));
        if (countCalls(rgNode, "func_72725_b", "terrain/vulkan/Tiles", "invalidateLight") != 1
                || countCalls(rgNode, "func_72732_a", "terrain/vulkan/Tiles", "invalidateLight") != 1) {
            throw new AssertionError("RenderGlobal light invalidation hooks missing");
        }
        ClassNode wcNode = transformAndVerify("net/minecraft/client/multiplayer/WorldClient",
                readClass("net/minecraft/client/multiplayer/WorldClient"));
        if (countCalls(wcNode, "func_73025_a", "terrain/vulkan/Tiles", "invalidateLight") < 1) {
            throw new AssertionError("WorldClient.doPreChunk light invalidation hook missing");
        }

        // 7. TileEntityRendererDispatcher (stock + OptiFine-shaped with RenderHelper.func_74519_b)
        byte[] dispBytes = readClass("net/minecraft/client/renderer/tileentity/TileEntityRendererDispatcher");
        ClassNode dispNode = transformAndVerify(
                "net/minecraft/client/renderer/tileentity/TileEntityRendererDispatcher", dispBytes);
        if (countCalls(dispNode, "func_180546_a", "terrain/vulkan/Tiles", "tileLight") != 1
                || countCalls(dispNode, "func_147543_a", "terrain/vulkan/Tiles", "invalidateLight") != 1) {
            throw new AssertionError("TileEntityRendererDispatcher hooks missing");
        }
        // Inject RenderHelper.func_74519_b() as OptiFine M5 does and verify replacement.
        ClassNode dispOf = new ClassNode(ASM5);
        new ClassReader(dispBytes).accept(dispOf, 0);
        for (Object o : dispOf.methods) {
            MethodNode m = (MethodNode) o;
            if ("func_180546_a".equals(m.name)) {
                m.instructions.insert(new MethodInsnNode(INVOKESTATIC,
                        "net/minecraft/client/renderer/RenderHelper", "func_74519_b", "()V", false));
            }
        }
        ClassWriter cwDisp = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        dispOf.accept(cwDisp);
        ClassNode dispOfPatched = transformAndVerify(
                "net/minecraft/client/renderer/tileentity/TileEntityRendererDispatcher", cwDisp.toByteArray());
        if (countCalls(dispOfPatched, "func_180546_a", "terrain/vulkan/Tiles", "enableStandardItemLighting") != 1) {
            throw new AssertionError("OptiFine TileEntityRendererDispatcher lighting dedupe hook missing");
        }

        // 8. TileEntitySignRenderer (stock + OptiFine-shaped with CustomColors.getSignTextColor)
        byte[] signRenBytes = readClass("net/minecraft/client/renderer/tileentity/TileEntitySignRenderer");
        ClassNode signRen = transformAndVerify(
                "net/minecraft/client/renderer/tileentity/TileEntitySignRenderer", signRenBytes);
        if (countCalls(signRen, "func_180535_a", "terrain/vulkan/Signs", "render") != 1) {
            throw new AssertionError("TileEntitySignRenderer missing Signs.render hook");
        }
        ClassNode signRenOf = new ClassNode(ASM5);
        new ClassReader(signRenBytes).accept(signRenOf, 0);
        for (Object o : signRenOf.methods) {
            MethodNode m = (MethodNode) o;
            if ("func_180535_a".equals(m.name)
                    && "(Lnet/minecraft/tileentity/TileEntitySign;DDDFI)V".equals(m.desc)) {
                for (AbstractInsnNode n : m.instructions.toArray()) {
                    if (n.getOpcode() == ISTORE && ((VarInsnNode) n).var == 14) {
                        m.instructions.insert(n, new VarInsnNode(ISTORE, 14));
                        m.instructions.insert(n, new MethodInsnNode(INVOKESTATIC,
                                "net/optifine/CustomColors", "getSignTextColor", "(I)I", false));
                        m.instructions.insert(n, new VarInsnNode(ILOAD, 14));
                        break;
                    }
                }
            }
        }
        ClassWriter cwSign = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        signRenOf.accept(cwSign);
        ClassNode signRenOfPatched = transformAndVerify(
                "net/minecraft/client/renderer/tileentity/TileEntitySignRenderer", cwSign.toByteArray());
        if (countCalls(signRenOfPatched, "func_180535_a", "terrain/vulkan/Signs", "render") != 1) {
            throw new AssertionError("OptiFine TileEntitySignRenderer missing Signs.render hook");
        }

        // 9. TileEntitySkullRenderer, LayerCustomHead, TileEntityBannerRenderer
        ClassNode skullRen = transformAndVerify("net/minecraft/client/renderer/tileentity/TileEntitySkullRenderer",
                readClass("net/minecraft/client/renderer/tileentity/TileEntitySkullRenderer"));
        if (countCalls(skullRen, "func_180543_a", "terrain/vulkan/Skulls", "resolveSkullTexture") != 1) {
            throw new AssertionError("TileEntitySkullRenderer missing resolveSkullTexture hook");
        }
        ClassNode headLayer = transformAndVerify("net/minecraft/client/renderer/entity/layers/LayerCustomHead",
                readClass("net/minecraft/client/renderer/entity/layers/LayerCustomHead"));
        if (countCalls(headLayer, "func_177141_a", "terrain/vulkan/Skulls", "readProfile") != 1) {
            throw new AssertionError("LayerCustomHead missing readProfile hook");
        }
        ClassNode bannerRen = transformAndVerify("net/minecraft/client/renderer/tileentity/TileEntityBannerRenderer",
                readClass("net/minecraft/client/renderer/tileentity/TileEntityBannerRenderer"));
        if (countCalls(bannerRen, "func_178463_a", "terrain/vulkan/Skulls", "lookupBanner") != 1
                || countCalls(bannerRen, "func_178463_a", "terrain/vulkan/Skulls", "invalidateBanners") != 1) {
            throw new AssertionError("TileEntityBannerRenderer hooks missing");
        }
    }

    private static final class FakeTexKey implements Tiles.TexCache {
        final String name;
        int epoch;
        Object obj;
        FakeTexKey(String name) { this.name = name; }
        @Override public int nt$texEpoch() { return epoch; }
        @Override public Object nt$texObj() { return obj; }
        @Override public void nt$setTex(int epoch, Object obj) { this.epoch = epoch; this.obj = obj; }
        @Override public int hashCode() { return name.hashCode(); }
        @Override public boolean equals(Object o) { return o instanceof FakeTexKey && name.equals(((FakeTexKey) o).name); }
    }

    private static final class CountingMap<K, V> extends HashMap<K, V> {
        private static final long serialVersionUID = 1L;
        int gets;
        @Override public V get(Object key) {
            gets++;
            return super.get(key);
        }
    }

    private static void testTextureEpochCache() {
        Tiles.clear();
        CountingMap<FakeTexKey, Object> map = new CountingMap<>();
        FakeTexKey key = new FakeTexKey("minecraft:textures/entity/sign.png");
        Object tex1 = new Object();
        Object tex2 = new Object();

        // Missing key returns null and is not cached.
        if (Tiles.lookupTextureUnchecked(map, key, key) != null || map.gets != 1) {
            throw new AssertionError("Expected miss on absent texture");
        }
        if (Tiles.lookupTextureUnchecked(map, key, key) != null || map.gets != 2) {
            throw new AssertionError("Null texture should not be cached");
        }

        // Put texture: first lookup hits map, second hits epoch cache with 0 map lookups.
        map.put(key, tex1);
        if (Tiles.lookupTextureUnchecked(map, key, key) != tex1 || map.gets != 3) {
            throw new AssertionError("Expected miss populating cache");
        }
        for (int i = 0; i < 10; ++i) {
            if (Tiles.lookupTextureUnchecked(map, key, key) != tex1) {
                throw new AssertionError("Expected cached texture");
            }
        }
        if (map.gets != 3) throw new AssertionError("Cache failed to bypass map.get: gets=" + map.gets);

        // Invalidate epoch (simulating loadTexture / deleteTexture / reload).
        map.put(key, tex2);
        Tiles.invalidateTextures();
        if (Tiles.lookupTextureUnchecked(map, key, key) != tex2 || map.gets != 4) {
            throw new AssertionError("Expected refresh after invalidateTextures");
        }
        if (Tiles.lookupTextureUnchecked(map, key, key) != tex2 || map.gets != 4) {
            throw new AssertionError("Expected hit on refreshed texture");
        }

        // Switching map instance automatically invalidates.
        CountingMap<FakeTexKey, Object> map2 = new CountingMap<>();
        map2.put(key, tex1);
        if (Tiles.lookupTextureUnchecked(map2, key, key) != tex1 || map2.gets != 1) {
            throw new AssertionError("Expected refresh on new TextureManager map");
        }
        Tiles.clear();
    }

    private static void testLightEpochsAndBoxCheck() {
        int e0 = Tiles.lightEpoch();
        Tiles.invalidateLight();
        int e1 = Tiles.lightEpoch();
        if (e1 == e0 || e1 == 0) throw new AssertionError("Light epoch did not advance");
        if (Tiles.stockBox(Object.class)) throw new AssertionError("Non-TileEntity should not be stockBox");
    }

    private static void testSignsLogic() {
        if (!Signs.stable("Hello World") || !Signs.stable("\u00a76\u00a7l[Game 1]\u00a7r")
                || !Signs.stable("Map \u2605 3") || !Signs.stable("")) {
            throw new AssertionError("Valid sign text rejected as unstable");
        }
        if (Signs.stable("\u00a7kObfuscated") || Signs.stable("\u00a7mStrike")
                || Signs.stable("\u00a7nUnder") || Signs.stable("Trailing\u00a7")
                || Signs.stable("Bad\u0007Ctrl")) {
            throw new AssertionError("Unstable sign text accepted as stable");
        }

        IChatComponent[] lines = {
                new ChatComponentText("A"), new ChatComponentText("B"),
                new ChatComponentText("C"), new ChatComponentText("D")
        };
        Signs.Entry entry = new Signs.Entry(0);
        entry.c0 = lines[0]; entry.c1 = lines[1]; entry.c2 = lines[2]; entry.c3 = lines[3];
        entry.font = null;
        entry.unicode = false;
        entry.chatColours = true;
        entry.lineBeingEdited = -1;
        entry.textColor = 0;

        if (!Signs.matches(entry, lines, null, false, true, -1, 0)) {
            throw new AssertionError("Identical sign entry should match");
        }
        if (Signs.matches(entry, lines, null, true, true, -1, 0)) {
            throw new AssertionError("Unicode change must invalidate");
        }
        if (Signs.matches(entry, lines, null, false, false, -1, 0)) {
            throw new AssertionError("chatColours change must invalidate");
        }
        if (Signs.matches(entry, lines, null, false, true, 2, 0)) {
            throw new AssertionError("lineBeingEdited change must invalidate");
        }
        if (Signs.matches(entry, lines, null, false, true, -1, 0x123456)) {
            throw new AssertionError("OptiFine custom sign color change must invalidate");
        }
        IChatComponent[] replaced = {lines[0], new ChatComponentText("B"), lines[2], lines[3]};
        if (Signs.matches(entry, replaced, null, false, true, -1, 0)) {
            throw new AssertionError("Replaced IChatComponent ref must invalidate");
        }
    }

    private static void testSkullsAndBanners() {
        Skulls.clear();

        // 1. NBTUtil.readGameProfileFromNBT identity cache
        NBTTagCompound tag = new NBTTagCompound();
        tag.func_74778_a("Name", "SteveTest");
        final int[] parses = {0};
        Skulls.ProfileReader reader = new Skulls.ProfileReader() {
            @Override public Object read(NBTTagCompound t) {
                parses[0]++;
                return t == null ? null : new String(t.func_74779_i("Name"));
            }
        };

        Object p1 = Skulls.readProfileUnchecked(tag, 1, false, reader);
        Object p2 = Skulls.readProfileUnchecked(tag, 2, false, reader);
        if (p1 == null || p1 != p2 || !"SteveTest".equals(p1) || parses[0] != 1) {
            throw new AssertionError("Expected identical cached profile for same NBTTagCompound");
        }
        // Audit verifies against fresh parse while returning cached instance.
        Object p3 = Skulls.readProfileUnchecked(tag, 3, true, reader);
        if (p3 != p1 || parses[0] != 2) {
            throw new AssertionError("Audit should revalidate and return cached profile");
        }
        // Mutating NBT in-place is caught by staggered 256-frame revalidation.
        tag.func_74778_a("Name", "AlexTest");
        Object refreshed = p1;
        for (int f = 4; f <= 300; ++f) {
            refreshed = Skulls.readProfileUnchecked(tag, f, false, reader);
            if ("AlexTest".equals(refreshed)) break;
        }
        if (!"AlexTest".equals(refreshed)) {
            throw new AssertionError("Staggered revalidation failed to refresh mutated skull NBT");
        }

        // 2. Banner DESIGNS identity cache
        CountingMap<String, Object> designs = new CountingMap<>();
        String k1 = new String("b15bs12ts3");
        String k2 = new String("b0cr5");
        Object v1 = new Object();
        Object v2 = new Object();
        designs.put(k1, v1);
        designs.put(k2, v2);

        if (Skulls.lookupBannerUnchecked(designs, k1, false) != v1 || designs.gets != 1) {
            throw new AssertionError("Banner miss failed");
        }
        if (Skulls.lookupBannerUnchecked(designs, k1, false) != v1 || designs.gets != 1) {
            throw new AssertionError("Banner hit should bypass map.get");
        }
        if (Skulls.lookupBannerUnchecked(designs, k1, true) != v1 || designs.gets != 2) {
            throw new AssertionError("Banner audit should verify against map");
        }
        // Eviction shrinks map -> cache auto-invalidates.
        designs.remove(k1);
        if (Skulls.lookupBannerUnchecked(designs, k1, false) != null) {
            throw new AssertionError("Evicted banner should not be served from cache");
        }
        // Explicit invalidation clears cache.
        if (Skulls.lookupBannerUnchecked(designs, k2, false) != v2) {
            throw new AssertionError("Banner k2 miss failed");
        }
        int getsBefore = designs.gets;
        Skulls.invalidateBanners();
        if (Skulls.lookupBannerUnchecked(designs, k2, false) != v2 || designs.gets != getsBefore + 1) {
            throw new AssertionError("invalidateBanners did not clear cache");
        }
        Skulls.clear();
    }

    public static void main(String[] args) throws Exception {
        testBytecodeHooks();
        testTextureEpochCache();
        testLightEpochsAndBoxCheck();
        testSignsLogic();
        testSkullsAndBanners();
        System.out.println("PASS Wave 1B tile/sign/skull/texture cache and bytecode tests");
    }
}
