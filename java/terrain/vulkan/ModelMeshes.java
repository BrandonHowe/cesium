package terrain.vulkan;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.RandomAccess;
import java.util.Set;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.IBakedModel;
import net.minecraft.client.resources.model.SimpleBakedModel;
import net.minecraft.util.EnumFacing;
import org.lwjgl.opengl.GL11;

/**
 * The brightness model path submits every quad as its own draw. An item frame
 * border alone is about thirty of them. Retain the combined geometry of a
 * stock or Forge baked model for one brightness and tint. Every call still
 * asks the model for its quads, in the original order, and uses the mesh only
 * while they are the same quad objects. Texture binds, transforms, lighting
 * and the caller's state stay in the game. A model class from another mod,
 * another brightness or tint, or different quads take the original path.
 */
final class ModelMeshes {
    private static final boolean DISABLED = Boolean.getBoolean("nativeterrain.noModelMeshes");
    // Item meshes count down from -1 and labels count up from -1048576.
    private static final int FIRST = -2097152, MAX_MODELS = 64, MAX_VERTICES = 65536;
    private static final EnumFacing[] FACES = EnumFacing.values();
    private static final IdentityHashMap<IBakedModel, Entry> cache = new IdentityHashMap<>();
    private static final Set<Class<?>> traced = new HashSet<>();
    private static final ArrayList<BakedQuad> scratch = new ArrayList<>();
    private static Entry current;
    private static boolean recording;
    private static int names, vertices;
    private static long hits, misses, changed;

    private static final class Entry {
        int id, count;
        boolean ready;
        float brightness, red, green, blue;
        BakedQuad[] quads;
        int[] sprites = Sprites.NONE;
    }

    private static boolean eligible(Class<?> type) {
        return type == SimpleBakedModel.class || type.getName().startsWith("net.minecraftforge.client.model.");
    }

    private static List<BakedQuad> quads(IBakedModel model, int part) {
        return part < FACES.length ? model.func_177551_a(FACES[part]) : model.func_177550_a();
    }

    // The same calls, in the same order, as the original loop.
    private static boolean capture(IBakedModel model, Entry entry) {
        scratch.clear();
        for (int part = 0; part <= FACES.length; part++) {
            List<BakedQuad> list = quads(model, part);
            if (list == null || !(list instanceof RandomAccess)) return false;
            for (int i = 0, n = list.size(); i < n; i++) {
                if (list.get(i) == null) return false;
                scratch.add(list.get(i));
            }
            entry.sprites = Sprites.add(entry.sprites, list);
        }
        if (scratch.isEmpty() || scratch.size() > (MAX_VERTICES - vertices) / 4) return false;
        entry.quads = scratch.toArray(new BakedQuad[0]);
        scratch.clear();
        return true;
    }

    private static boolean unchanged(IBakedModel model, BakedQuad[] expected) {
        int next = 0;
        for (int part = 0; part <= FACES.length; part++) {
            List<BakedQuad> list = quads(model, part);
            if (list == null || !(list instanceof RandomAccess)) return false;
            int n = list.size();
            if (n > expected.length - next) return false;
            for (int i = 0; i < n; i++)
                if (list.get(i) != expected[next++]) return false;
        }
        return next == expected.length;
    }

    static boolean begin(IBakedModel model, float brightness, float red, float green, float blue) {
        // An exception can leave the previous model without its end hook.
        if (current != null) abandon();
        if (DISABLED || model == null) return false;
        Class<?> type = model.getClass();
        if (Vulkan.TRACE_CACHES && traced.add(type))
            System.out.println("[Native Terrain] brightness model " + type.getName() + " eligible=" + eligible(type));
        Entry entry = cache.get(model);
        if (entry == null) {
            if (names >= MAX_MODELS || vertices >= MAX_VERTICES || !eligible(type)) return false;
            entry = new Entry();
            cache.put(model, entry);
            entry.id = FIRST - names++;
            if (!capture(model, entry)) {
                scratch.clear();
                entry.quads = null;
                return false;
            }
            entry.brightness = brightness;
            entry.red = red;
            entry.green = green;
            entry.blue = blue;
            misses++;
            current = entry;
            recording = true;
            Vulkan.beginMesh(entry.id);
            return false;
        }
        if (!entry.ready || Float.floatToRawIntBits(entry.brightness) != Float.floatToRawIntBits(brightness)
                || Float.floatToRawIntBits(entry.red) != Float.floatToRawIntBits(red)
                || Float.floatToRawIntBits(entry.green) != Float.floatToRawIntBits(green)
                || Float.floatToRawIntBits(entry.blue) != Float.floatToRawIntBits(blue)) return false;
        if (!unchanged(model, entry.quads)) {
            // A model that builds its quads on demand is left to the game.
            entry.ready = false;
            entry.quads = null;
            changed++;
            return false;
        }
        hits++;
        // Audit executes the original Java and GL path for independent pixels.
        if (Vulkan.audit()) {
            current = entry;
            return false;
        }
        Vulkan.playMesh(entry.id);
        Sprites.rendered(entry.sprites);
        // Every stock draw of this vertex format ends with the same reset.
        GlStateManager.func_179117_G();
        return true;
    }

    /** Consume one draw of the model being recorded or verified. */
    static boolean draw(int mode, int first, int count) {
        Entry entry = current;
        if (entry == null) return false;
        if (!recording) {
            entry.count += count;
            return true;
        }
        if (mode != GL11.GL_QUADS || count != 4 || entry.count >= entry.quads.length * 4) {
            abandon();
            return false;
        }
        entry.count += count;
        vertices += count;
        Vulkan.recordMesh(mode, first, count);
        return true;
    }

    static boolean busy() { return current != null; }

    static void finish() {
        Entry entry = current;
        if (entry == null) return;
        current = null;
        if (recording) {
            recording = false;
            Vulkan.endMesh();
            entry.ready = entry.count == entry.quads.length * 4;
            if (!entry.ready) entry.quads = null;
            entry.count = 0;
        } else {
            // The reference pass must have drawn exactly the retained quads.
            if (entry.count != entry.quads.length * 4) throw new AssertionError("Model mesh differs from the game");
            entry.count = 0;
        }
        Vulkan.playMesh(entry.id);
    }

    // Keep what was captured visible in this frame, then leave the model alone.
    private static void abandon() {
        Entry entry = current;
        current = null;
        if (!recording) {
            entry.count = 0;
            return;
        }
        recording = false;
        Vulkan.endMesh();
        if (entry.count != 0) Vulkan.playMesh(entry.id);
        entry.ready = false;
        entry.quads = null;
    }

    static void clear() {
        if (current != null) abandon();
        if ((Vulkan.audit() || Vulkan.TRACE_CACHES) && hits + misses != 0)
            System.out.println("[Native Terrain] model meshes=" + misses + " reused=" + hits + " changed=" + changed
                    + " vertices=" + vertices);
        if (names > 0) Vulkan.releaseLabels(FIRST - names + 1, names);
        cache.clear();
        traced.clear();
        names = vertices = 0;
        hits = misses = changed = 0;
    }

    private ModelMeshes() {}
}
