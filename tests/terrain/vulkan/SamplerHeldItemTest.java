package terrain.vulkan;

import com.google.common.collect.ImmutableList;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.client.resources.model.IBakedModel;
import net.minecraft.client.resources.model.SimpleBakedModel;
import net.minecraft.item.Item;
import net.minecraft.util.EnumFacing;

/**
 * Runtime unit tests for sampler and held item optimizations:
 * - Vulkan.samplerChanged() no-op suppression avoids CommandRing flush, plate scan, and JNI resetSampler
 * - ItemMeshes.renderHeldItem expanded support for SimpleBakedModel and ItemLayerModel$BakedModel
 *   (including custom THIRD_PERSON transforms and first-miss warm-up)
 */
public final class SamplerHeldItemTest {
    private static Field vulkanOwner() throws Exception {
        Field f = Vulkan.class.getDeclaredField("owner");
        f.setAccessible(true);
        return f;
    }

    private static SimpleBakedModel simpleModel(boolean gui3d, ItemCameraTransforms transforms) {
        List<List<BakedQuad>> faces = new ArrayList<List<BakedQuad>>(6);
        for (int i = 0; i < 6; ++i) faces.add(Collections.<BakedQuad>emptyList());
        return new SimpleBakedModel(Collections.<BakedQuad>emptyList(), faces, true, gui3d, null, transforms);
    }

    private static IBakedModel forgeBakedModel() throws Exception {
        Class<?> cls = Class.forName("net.minecraftforge.client.model.ItemLayerModel$BakedModel");
        Constructor<?> ctor = cls.getDeclaredConstructor(ImmutableList.class, TextureAtlasSprite.class, VertexFormat.class);
        ctor.setAccessible(true);
        return (IBakedModel) ctor.newInstance(ImmutableList.of(), null, DefaultVertexFormats.field_176599_b);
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
        // Run ItemMeshes.begin() to populate cache via inspect(model), then assign recorded solid slot id.
        ItemMeshes.begin(model, -1, null);
        ItemMeshes.finish();
        Field cacheField = ItemMeshes.class.getDeclaredField("cache");
        cacheField.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.IdentityHashMap<IBakedModel, Object> cache =
                (java.util.IdentityHashMap<IBakedModel, Object>) cacheField.get(null);
        Object entry = cache.get(model);
        if (entry == null) throw new AssertionError("ItemMeshes.begin did not cache " + model.getClass().getName());
        Field solidField = entry.getClass().getDeclaredField("solid");
        solidField.setAccessible(true);
        Object solid = solidField.get(entry);
        Field idField = solid.getClass().getDeclaredField("id");
        idField.setAccessible(true);
        idField.setInt(solid, meshId);
    }

    private static void testSamplerChangedNoOpBypass() {
        Shadow.headless();
        final int[] flushes = new int[1];
        CommandRing.startTest(new CommandRing.Sink() {
            @Override public void submit(ByteBuffer buf, int bytes) { ++flushes[0]; }
        }, 64 * 1024);
        try {
            CommandRing.clearPlates();
            CommandRing.markPlateWarm(50, 51, 9, 40, 0);

            Matrices.glActiveTexture(0x84c1);
            Shadow.glBindTexture(0x0de1, 9);
            // Prime all 4 parameters (simulating first enableLightmap pass).
            Shadow.glTexParameteri(0x0de1, 0x2801, 0x2601);
            Shadow.glTexParameteri(0x0de1, 0x2800, 0x2601);
            Shadow.glTexParameteri(0x0de1, 0x2802, 0x2900);
            Shadow.glTexParameteri(0x0de1, 0x2803, 0x2900);

            CommandRing.enqueuePlay(7);
            int flushesBefore = flushes[0];
            long scansBefore = CommandRing.plateTexScans();

            // Repeated identical calls followed by Vulkan.samplerChanged() MUST NOT flush, scan plates,
            // invalidate plates, or call native resetSampler() (which would throw UnsatisfiedLinkError here!).
            Shadow.glTexParameteri(0x0de1, 0x2801, 0x2601);
            Vulkan.samplerChanged();
            Shadow.glTexParameteri(0x0de1, 0x2800, 0x2601);
            Vulkan.samplerChanged();
            Shadow.glTexParameteri(0x0de1, 0x2802, 0x2900);
            Vulkan.samplerChanged();
            Shadow.glTexParameteri(0x0de1, 0x2803, 0x2900);
            Vulkan.samplerChanged();

            if (flushes[0] != flushesBefore)
                throw new AssertionError("No-op glTexParameteri + samplerChanged flushed CommandRing");
            if (CommandRing.plateTexScans() != scansBefore)
                throw new AssertionError("No-op glTexParameteri + samplerChanged scanned plate table");
            if (!CommandRing.isPlateWarm(50, 51, 9, 40, 0))
                throw new AssertionError("No-op glTexParameteri + samplerChanged invalidated warm plate");
        } finally {
            CommandRing.stopTest();
            CommandRing.clearPlates();
        }
    }

    private static void testHeldItemSimpleAndBakedModels() throws Exception {
        ItemMeshes.clear();

        // 1. SimpleBakedModel (3D block, gui3d=true): first call before warm returns null (NOT SKIP!).
        SimpleBakedModel blockModel = simpleModel(true, null);
        Item blockItem = new Item();

        ItemMeshes.HeldEntry beforeWarm = ItemMeshes.resolveHeld(blockItem, 0, blockModel);
        if (beforeWarm != null)
            throw new AssertionError("Unrecorded SimpleBakedModel must return null so vanilla warms it");

        // Warm cache (simulating first vanilla render passing through ItemMeshes.begin + draw).
        warmItemCache(blockModel, -10);
        ItemMeshes.HeldEntry warmed = ItemMeshes.resolveHeld(blockItem, 0, blockModel);
        if (warmed == null || ItemMeshes.isSkippedHeld(warmed))
            throw new AssertionError("Recorded SimpleBakedModel must resolve to active HeldEntry");
        if (warmed.rawModel != blockModel || warmed.view != null || warmed.cameraTransforms != null || !warmed.gui3d)
            throw new AssertionError("Unexpected SimpleBakedModel HeldEntry fields");

        // 2. SimpleBakedModel (flat item, gui3d=false, null transforms).
        SimpleBakedModel flatModel = simpleModel(false, null);
        Item plainItem = new Item();
        warmItemCache(flatModel, -11);
        ItemMeshes.HeldEntry plainHeld = ItemMeshes.resolveHeld(plainItem, 0, flatModel);
        if (plainHeld == null || ItemMeshes.isSkippedHeld(plainHeld)
                || plainHeld.rawModel != flatModel || plainHeld.cameraTransforms != null || plainHeld.gui3d)
            throw new AssertionError("Flat SimpleBakedModel should resolve with gui3d=false");

        // 3. Negative-scale determinant parity checks (mirrors RenderItem.isThereOneNegativeScale).
        if (ItemMeshes.isNegativeScale(1.0F, 1.0F, 1.0F))
            throw new AssertionError("Positive scale flagged negative");
        if (!ItemMeshes.isNegativeScale(-0.5F, 0.5F, 0.5F))
            throw new AssertionError("Single negative axis must be flagged negative");
        if (ItemMeshes.isNegativeScale(-0.5F, -0.5F, 0.5F))
            throw new AssertionError("Two negative axes have positive determinant");
        if (!ItemMeshes.isNegativeScale(-0.5F, -0.5F, -0.5F))
            throw new AssertionError("Three negative axes must be flagged negative");

        // 4. Forge ItemLayerModel$BakedModel -> supported with view == null, cameraTransforms == null.
        IBakedModel bakedModel = forgeBakedModel();
        Item bakedItem = new Item();
        if (ItemMeshes.resolveHeld(bakedItem, 0, bakedModel) != null)
            throw new AssertionError("Unrecorded ItemLayerModel$BakedModel must return null before warm");
        warmItemCache(bakedModel, -13);
        ItemMeshes.HeldEntry bakedHeld = ItemMeshes.resolveHeld(bakedItem, 0, bakedModel);
        if (bakedHeld == null || ItemMeshes.isSkippedHeld(bakedHeld)
                || bakedHeld.rawModel != bakedModel || bakedHeld.view != null || bakedHeld.cameraTransforms != null)
            throw new AssertionError("Recorded ItemLayerModel$BakedModel must resolve cleanly");

        // 5. Custom IBakedModel class -> permanently cached as SKIP.
        Item customItem = new Item();
        ItemMeshes.HeldEntry customHeld = ItemMeshes.resolveHeld(customItem, 0, new CustomModel());
        if (!ItemMeshes.isSkippedHeld(customHeld))
            throw new AssertionError("Custom IBakedModel must be cached as SKIP");

        // Reset ItemMeshes cleanly without invoking native deleteItems (names is 0).
        ItemMeshes.clear();
    }

    public static void run() throws Exception {
        Field owner = vulkanOwner();
        Object previous = owner.get(null);
        owner.set(null, Thread.currentThread());
        try {
            testSamplerChangedNoOpBypass();
            testHeldItemSimpleAndBakedModels();
        } finally {
            owner.set(null, previous);
        }
        System.out.println("PASS sampler and held item tests (samplerChanged no-op bypass, SimpleBakedModel & BakedModel held items)");
    }

    private SamplerHeldItemTest() {}
}
