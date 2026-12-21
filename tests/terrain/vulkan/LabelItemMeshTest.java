package terrain.vulkan;

import com.google.common.collect.ImmutableMap;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import javax.vecmath.Matrix4f;
import javax.vecmath.Vector3f;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms.TransformType;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.resources.model.BuiltInModel;
import net.minecraft.client.resources.model.IBakedModel;
import net.minecraft.client.resources.model.SimpleBakedModel;
import net.minecraft.client.resources.model.WeightedBakedModel;
import net.minecraft.item.Item;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.client.model.IFlexibleBakedModel;
import net.minecraftforge.client.model.IPerspectiveAwareModel;
import net.minecraftforge.client.model.TRSRTransformation;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import terrain.launch.TerrainTransformer;

/**
 * Runtime and bytecode unit tests for label and item mesh optimizations:
 * - Labels multi-atlas Unicode caching (up to 16 texture switches), 192-char
 *   max length, non-overlapping list ID ranges, and texture deletion invalidation
 * - ItemMeshes static Forge wrapper unwrapping (IFlexibleBakedModel$Wrapper,
 *   IPerspectiveAwareModel$MapWrapper, WeightedBakedModel), MapWrapper View
 *   caching, negative-determinant rejection, and LayerCustomHead resolveHead
 * - TileHooks bytecode transforms on LayerCustomHead, TileEntityItemStackRenderer,
 *   and TextureManager.deleteTexture
 */
public final class LabelItemMeshTest {
    private static Field vulkanOwner() throws Exception {
        Field f = Vulkan.class.getDeclaredField("owner");
        f.setAccessible(true);
        return f;
    }

    private static SimpleBakedModel simpleModel(boolean gui3d) {
        List<List<BakedQuad>> faces = new ArrayList<List<BakedQuad>>(6);
        for (int i = 0; i < 6; ++i) faces.add(Collections.<BakedQuad>emptyList());
        return new SimpleBakedModel(Collections.<BakedQuad>emptyList(), faces, true, gui3d, null, null);
    }

    private static final class CustomModel implements IBakedModel {
        @Override public List<BakedQuad> func_177551_a(EnumFacing side) { return Collections.emptyList(); }
        @Override public List<BakedQuad> func_177550_a() { return Collections.emptyList(); }
        @Override public boolean func_177555_b() { return false; }
        @Override public boolean func_177556_c() { return false; }
        @Override public boolean func_177553_d() { return false; }
        @Override public TextureAtlasSprite func_177554_e() { return null; }
        @Override public ItemCameraTransforms func_177552_f() { return null; }
    }

    private static void warmItemCache(IBakedModel model, int meshId) throws Exception {
        ItemMeshes.begin(model, -1, null);
        ItemMeshes.finish();
        IBakedModel key = ItemMeshes.unwrapStatic(model);
        if (key == null) throw new AssertionError("Expected static leaf for " + model.getClass().getName());
        Field cacheField = ItemMeshes.class.getDeclaredField("cache");
        cacheField.setAccessible(true);
        @SuppressWarnings("unchecked")
        IdentityHashMap<IBakedModel, Object> cache =
                (IdentityHashMap<IBakedModel, Object>) cacheField.get(null);
        Object entry = cache.get(key);
        if (entry == null) throw new AssertionError("ItemMeshes.begin did not cache leaf " + key.getClass().getName());
        Field solidField = entry.getClass().getDeclaredField("solid");
        solidField.setAccessible(true);
        Object solid = solidField.get(entry);
        Field idField = solid.getClass().getDeclaredField("id");
        idField.setAccessible(true);
        idField.setInt(solid, meshId);
    }

    private static void setLabelsRecording(Labels.Run run) throws Exception {
        Field f = Labels.class.getDeclaredField("recording");
        f.setAccessible(true);
        f.set(null, run);
    }

    private static void testLabelsMultiAtlasAndLength() throws Exception {
        if (Labels.ATLASES != 16 || Labels.STRIDE != 32 || Labels.MAX_LENGTH != 192) {
            throw new AssertionError("Unexpected Labels constants: ATLASES=" + Labels.ATLASES
                    + " STRIDE=" + Labels.STRIDE + " MAX_LENGTH=" + Labels.MAX_LENGTH);
        }
        // Verify Labels ID range [-1048576, -983040) does not overlap ItemMeshes (-1..-2048),
        // ModelMeshes (-2097152..-2097216), or Signs (-3145728..-3139584).
        int endId = Labels.FIRST + Labels.LIMIT * Labels.STRIDE;
        if (Labels.FIRST != -1048576 || endId != -983040 || endId >= -2048) {
            throw new AssertionError("Unexpected Labels ID range: [" + Labels.FIRST + ", " + endId + ")");
        }

        // Hypixel-style Unicode hologram with color codes + symbols is stable; §m/§n/§k remain excluded.
        String hypixelHolo = "\u00a7b\u00a7l\u2726 \u00a7eSkyBlock \u00a77\u00bb \u00a7a\u272b \u00a7fLobby \u00a7c\u2764 \u00a76\u25cf \u00a7d\u25b6";
        if (!Labels.stable(hypixelHolo)) throw new AssertionError("Hypixel Unicode hologram must be stable");
        if (Labels.stable("\u00a7mStrike") || Labels.stable("\u00a7nUnder") || Labels.stable("\u00a7kRand")) {
            throw new AssertionError("§m, §n, §k must remain excluded from Labels.stable");
        }

        // Clear without Vulkan active so releaseLabels does not invoke JNI.
        Field owner = vulkanOwner();
        Object saved = owner.get(null);
        owner.set(null, null);
        try {
            Labels.clear();
            Shadow.headless();

            // Length > 96 up to 192 must resolve; 193 must be rejected.
            StringBuilder sb = new StringBuilder();
            while (sb.length() < 150) sb.append("\u00a7e\u2726Rank");
            String len150 = sb.substring(0, 150);
            String len192 = (len150 + "01234567890123456789012345678901234567890123456789").substring(0, 192);
            String len193 = len192 + "X";

            Labels.Label l150 = Labels.resolve(len150, null, 200);
            Labels.Label l192 = Labels.resolve(len192, null, 260);
            Labels.Label l193 = Labels.resolve(len193, null, 265);
            if (l150 == null || l192 == null) throw new AssertionError("Lengths 150 and 192 must cache");
            if (l193 != null) throw new AssertionError("Length 193 must be rejected");

            // Simulate multi-atlas recording with 10 interleaved ASCII/Unicode texture switches (>4!).
            Labels.Label multi = Labels.resolve(hypixelHolo, null, 120);
            if (multi == null) throw new AssertionError("Failed to resolve Hypixel Unicode label");
            int[] seq10 = {11, 20, 11, 21, 11, 22, 11, 23, 11, 24};
            setLabelsRecording(multi.dim);
            try {
                for (int i = 0; i < seq10.length; ++i) {
                    Shadow.glBindTexture(0x0de1, seq10[i]);
                    int listId = Labels.capture();
                    if (listId != multi.dim.id + i) {
                        throw new AssertionError("Expected listId=" + (multi.dim.id + i) + " got " + listId);
                    }
                }
            } finally {
                setLabelsRecording(null);
            }
            if (multi.dim.draws != 10) throw new AssertionError("Expected 10 draws, got " + multi.dim.draws);
            for (int i = 0; i < seq10.length; ++i) {
                if (multi.dim.texture[i] != seq10[i]) {
                    throw new AssertionError("Texture mismatch at index " + i);
                }
            }
            // Multi-atlas labels must NOT use combined single-atlas plate replay.
            multi.dim.x = -60;
            multi.dim.y = 0;
            multi.bright.x = -60;
            multi.bright.y = 0;
            multi.bright.draws = 10;
            if (Labels.canReplayPlate(multi, 60, 0)) {
                throw new AssertionError("Multi-atlas label must not claim single-atlas plate replay");
            }

            // Simulate exactly 16 switches (all succeed) and a 17th switch (aborts cleanly).
            Labels.Label maxLabel = Labels.resolve("MaxSwitchLabel", null, 180);
            setLabelsRecording(maxLabel.bright);
            try {
                for (int i = 0; i < 16; ++i) {
                    Shadow.glBindTexture(0x0de1, 100 + (i & 3));
                    int id = Labels.capture();
                    if (id != maxLabel.bright.id + i) {
                        throw new AssertionError("16-switch capture failed at " + i + ": got " + id);
                    }
                }
                if (maxLabel.bright.draws != 16) {
                    throw new AssertionError("Expected 16 recorded draws, got " + maxLabel.bright.draws);
                }
                Shadow.glBindTexture(0x0de1, 105);
                if (Labels.capture() != 0) {
                    throw new AssertionError("17th texture switch must return 0");
                }
                if (maxLabel.bright.draws != 17) {
                    throw new AssertionError("Expected draws=17 after overflow, got " + maxLabel.bright.draws);
                }
            } finally {
                setLabelsRecording(null);
            }

            // Texture deletion invalidation: unrelated texture keeps cache; tracked unicode page clears it!
            Labels.onTextureDeleted(999);
            if (!Labels.isCurrent(multi) || Labels.validCount() == 0) {
                throw new AssertionError("Deleting unrelated texture must not invalidate Labels");
            }
            Labels.onTextureDeleted(22); // unicode glyph page texture 22 was tracked in seq10!
            if (Labels.isCurrent(multi) || Labels.validCount() != 0) {
                throw new AssertionError("Deleting tracked unicode page texture must invalidate Labels");
            }

            // Tracked texture overflow (>128 distinct textures) conservatively invalidates on any delete.
            Labels.Label overflowLabel = Labels.resolve("OverflowTrack", null, 80);
            for (int t = 1; t <= 135; ++t) {
                overflowLabel.dim.draws = 0;
                setLabelsRecording(overflowLabel.dim);
                Shadow.glBindTexture(0x0de1, 2000 + t);
                Labels.capture();
            }
            setLabelsRecording(null);
            Labels.onTextureDeleted(7777);
            if (Labels.isCurrent(overflowLabel) || Labels.validCount() != 0) {
                throw new AssertionError("Tracked texture overflow must conservatively clear on delete");
            }
            Labels.clear();
        } finally {
            owner.set(null, saved);
        }
    }

    private static void testItemMeshesWrappersAndCustomHead() throws Exception {
        ItemMeshes.clear();
        Shadow.headless();

        // 1. Static Forge wrapper chain: SimpleBakedModel -> IFlexibleBakedModel$Wrapper -> MapWrapper
        SimpleBakedModel leaf = simpleModel(true);
        IFlexibleBakedModel.Wrapper flex = new IFlexibleBakedModel.Wrapper(leaf, DefaultVertexFormats.field_176599_b);
        TRSRTransformation posHead = new TRSRTransformation(
                new Vector3f(0.0F, 0.25F, 0.0F), null, new Vector3f(1.0F, 1.0F, 1.0F), null);
        TRSRTransformation negHead = new TRSRTransformation(
                new Vector3f(0.0F, 0.0F, 0.0F), null, new Vector3f(-1.0F, 1.0F, 1.0F), null);
        IPerspectiveAwareModel.MapWrapper mapPos = new IPerspectiveAwareModel.MapWrapper(
                flex, ImmutableMap.of(TransformType.HEAD, posHead, TransformType.THIRD_PERSON, posHead));
        IPerspectiveAwareModel.MapWrapper mapNeg = new IPerspectiveAwareModel.MapWrapper(
                flex, ImmutableMap.of(TransformType.HEAD, negHead));

        if (ItemMeshes.unwrapStatic(leaf) != leaf) throw new AssertionError("SimpleBakedModel unwrap");
        if (ItemMeshes.unwrapStatic(flex) != leaf) throw new AssertionError("IFlexibleBakedModel$Wrapper unwrap");
        if (ItemMeshes.unwrapStatic(mapPos) != leaf) throw new AssertionError("MapWrapper unwrap");
        if (!ItemMeshes.isStaticPerspectiveModel(mapPos)) {
            throw new AssertionError("MapWrapper wrapping SimpleBakedModel must be static perspective model");
        }

        // WeightedBakedModel wrapping MapWrapper -> leaf
        WeightedBakedModel.Builder wb = new WeightedBakedModel.Builder();
        wb.func_177677_a(mapPos, 10);
        WeightedBakedModel weighted = wb.func_177676_a();
        if (ItemMeshes.unwrapStatic(weighted) != leaf) {
            throw new AssertionError("WeightedBakedModel unwrap failed");
        }

        // Custom / BuiltInModel wrapped in IFlexibleBakedModel$Wrapper must NOT unwrap as static!
        IFlexibleBakedModel.Wrapper builtInFlex = new IFlexibleBakedModel.Wrapper(
                new BuiltInModel(null), DefaultVertexFormats.field_176599_b);
        IPerspectiveAwareModel.MapWrapper builtInMap = new IPerspectiveAwareModel.MapWrapper(
                builtInFlex, ImmutableMap.of(TransformType.HEAD, posHead));
        if (ItemMeshes.unwrapStatic(builtInFlex) != null || ItemMeshes.unwrapStatic(builtInMap) != null) {
            throw new AssertionError("BuiltInModel wrappers must not unwrap as static");
        }
        if (ItemMeshes.isStaticPerspectiveModel(builtInMap)) {
            throw new AssertionError("MapWrapper around BuiltInModel must not be static perspective");
        }

        // Negative determinant check on Matrix4f.
        Matrix4f posMat = new Matrix4f();
        posMat.setIdentity();
        Matrix4f negMat = new Matrix4f();
        negMat.setIdentity();
        negMat.m00 = -1.0F;
        if (ItemMeshes.isNegativeDeterminant(posMat) || !ItemMeshes.isNegativeDeterminant(negMat)) {
            throw new AssertionError("isNegativeDeterminant mismatch");
        }

        // 2. MapWrapper View caching + resolveHead warm-up flow.
        Item hatItem = new Item();
        // Cold: neither View nor mesh warm -> returns null (not SKIP!).
        if (ItemMeshes.resolveHead(hatItem, 0, mapPos) != null) {
            throw new AssertionError("Cold MapWrapper head must return null to warm");
        }
        // Warm View for TransformType.HEAD via ItemMeshes.view().
        IBakedModel viewModel = ItemMeshes.view(mapPos, TransformType.HEAD);
        if (viewModel != mapPos) {
            throw new AssertionError("ItemMeshes.view(mapPos, HEAD) must cache and return mapPos");
        }
        // Still cold mesh -> returns null.
        if (ItemMeshes.resolveHead(hatItem, 0, mapPos) != null) {
            throw new AssertionError("Unrecorded mesh must still return null before warm");
        }
        // Warm mesh via wrapped model (canonicalizes to leaf!).
        warmItemCache(mapPos, -21);
        ItemMeshes.HeldEntry headEntry = ItemMeshes.resolveHead(hatItem, 0, mapPos);
        if (headEntry == null || ItemMeshes.isSkippedHeld(headEntry)
                || headEntry.rawModel != mapPos || headEntry.view == null || !headEntry.gui3d) {
            throw new AssertionError("Warmed MapWrapper head must resolve to active entry");
        }

        // 3. WeightedBakedModel sharing the exact same canonical leaf mesh resolves immediately!
        Item weightedItem = new Item();
        ItemMeshes.HeldEntry weightedEntry = ItemMeshes.resolveHead(weightedItem, 0, weighted);
        if (weightedEntry == null || ItemMeshes.isSkippedHeld(weightedEntry)
                || weightedEntry.rawModel != weighted || weightedEntry.view != null) {
            throw new AssertionError("WeightedBakedModel sharing warmed leaf must resolve");
        }

        // 4. Negative-determinant MapWrapper HEAD transform -> cached as SKIP!
        Item negItem = new Item();
        ItemMeshes.view(mapNeg, TransformType.HEAD);
        ItemMeshes.HeldEntry negEntry = ItemMeshes.resolveHead(negItem, 0, mapNeg);
        if (!ItemMeshes.isSkippedHeld(negEntry)) {
            throw new AssertionError("Negative-determinant MapWrapper head must be SKIP");
        }

        // 5. BuiltInModel and CustomModel -> cached as SKIP!
        if (!ItemMeshes.isSkippedHeld(ItemMeshes.resolveHead(new Item(), 0, builtInMap))) {
            throw new AssertionError("BuiltInModel head must be SKIP");
        }
        if (!ItemMeshes.isSkippedHeld(ItemMeshes.resolveHead(new Item(), 0, new CustomModel()))) {
            throw new AssertionError("CustomModel head must be SKIP");
        }

        ItemMeshes.clear();
    }

    private static byte[] readClass(String internalName) throws Exception {
        try (InputStream in = LabelItemMeshTest.class.getResourceAsStream("/" + internalName + ".class")) {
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

    private static void testBytecodeHooks() throws Exception {
        TerrainTransformer transformer = new TerrainTransformer();

        // 1. LayerCustomHead: both renderCustomHead and readProfile hooks installed & idempotent.
        byte[] headRaw = readClass("net/minecraft/client/renderer/entity/layers/LayerCustomHead");
        String headName = "net.minecraft.client.renderer.entity.layers.LayerCustomHead";
        byte[] headPatched = transformer.transform(headName, headName, headRaw);
        if (headPatched == headRaw) throw new AssertionError("LayerCustomHead was not transformed");
        if (transformer.transform(headName, headName, headPatched) != headPatched) {
            throw new AssertionError("LayerCustomHead double transform not idempotent");
        }
        ClassNode headNode = new ClassNode(Opcodes.ASM5);
        new ClassReader(headPatched).accept(headNode, 0);
        if (countCalls(headNode, "func_177141_a", "terrain/vulkan/ItemMeshes", "renderCustomHead") != 1) {
            throw new AssertionError("LayerCustomHead missing ItemMeshes.renderCustomHead hook");
        }
        if (countCalls(headNode, "func_177141_a", "terrain/vulkan/Skulls", "readProfile") != 1) {
            throw new AssertionError("LayerCustomHead missing Skulls.readProfile hook");
        }

        // 2. TileEntityItemStackRenderer: NBTUtil.func_152459_a redirected to Skulls.readProfile & idempotent.
        byte[] itemTeRaw = readClass("net/minecraft/client/renderer/tileentity/TileEntityItemStackRenderer");
        String itemTeName = "net.minecraft.client.renderer.tileentity.TileEntityItemStackRenderer";
        byte[] itemTePatched = transformer.transform(itemTeName, itemTeName, itemTeRaw);
        if (itemTePatched == itemTeRaw) throw new AssertionError("TileEntityItemStackRenderer was not transformed");
        if (transformer.transform(itemTeName, itemTeName, itemTePatched) != itemTePatched) {
            throw new AssertionError("TileEntityItemStackRenderer double transform not idempotent");
        }
        ClassNode itemTeNode = new ClassNode(Opcodes.ASM5);
        new ClassReader(itemTePatched).accept(itemTeNode, 0);
        if (countCalls(itemTeNode, "func_179022_a", "terrain/vulkan/Skulls", "readProfile") != 1) {
            throw new AssertionError("TileEntityItemStackRenderer missing Skulls.readProfile hook");
        }
        if (countCalls(itemTeNode, "func_179022_a", "net/minecraft/nbt/NBTUtil", "func_152459_a") != 0) {
            throw new AssertionError("TileEntityItemStackRenderer still calls uncached NBTUtil.func_152459_a");
        }

        // 3. TextureManager: deleteTexture notifies Labels.onTextureDeleted.
        byte[] tmRaw = readClass("net/minecraft/client/renderer/texture/TextureManager");
        String tmName = "net.minecraft.client.renderer.texture.TextureManager";
        byte[] tmPatched = transformer.transform(tmName, tmName, tmRaw);
        ClassNode tmNode = new ClassNode(Opcodes.ASM5);
        new ClassReader(tmPatched).accept(tmNode, 0);
        if (countCalls(tmNode, "func_147645_c", "terrain/vulkan/Labels", "onTextureDeleted") != 1) {
            throw new AssertionError("TextureManager.deleteTexture missing Labels.onTextureDeleted hook");
        }
    }

    public static void run() throws Exception {
        Field owner = vulkanOwner();
        Object previous = owner.get(null);
        owner.set(null, Thread.currentThread());
        try {
            testLabelsMultiAtlasAndLength();
            testItemMeshesWrappersAndCustomHead();
            testBytecodeHooks();
        } finally {
            owner.set(null, previous);
        }
        System.out.println("PASS label and item mesh tests (Labels 16-atlas/192-char/tex-delete, ItemMeshes Forge wrappers & LayerCustomHead, TileEntityItemStackRenderer skull cache)");
    }

    private LabelItemMeshTest() {}
}
