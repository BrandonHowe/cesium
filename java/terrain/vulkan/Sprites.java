package terrain.vulkan;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;

/**
 * OptiFine's Smart Animations only advance a texture whose sprite was written
 * to a vertex buffer since the last tick. A retained mesh skips that write, so
 * it reports the animated sprites of its quads instead. Without OptiFine there
 * is nothing to report.
 */
final class Sprites {
    static final int[] NONE = new int[0];
    private static final MethodHandle SPRITE, INDEX, RENDERED;
    private static long reports;

    static {
        MethodHandle sprite = null, index = null, rendered = null;
        try {
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            Class<?> animations = Class.forName("net.optifine.SmartAnimations", true, Sprites.class.getClassLoader());
            rendered = lookup.findStatic(animations, "spriteRendered", MethodType.methodType(void.class, int.class));
            sprite = lookup.findVirtual(BakedQuad.class, "getSprite", MethodType.methodType(TextureAtlasSprite.class));
            index = lookup.findVirtual(TextureAtlasSprite.class, "getAnimationIndex", MethodType.methodType(int.class));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            sprite = index = rendered = null;
        }
        SPRITE = sprite;
        INDEX = index;
        RENDERED = rendered;
    }

    /** Add the animation indices of these quads to a sorted set. */
    static int[] add(int[] set, List<BakedQuad> quads) {
        if (RENDERED == null) return set;
        try {
            for (BakedQuad quad : quads) {
                TextureAtlasSprite sprite = quad == null ? null : (TextureAtlasSprite) SPRITE.invokeExact(quad);
                int index = sprite == null ? -1 : (int) INDEX.invokeExact(sprite);
                if (index < 0 || Arrays.binarySearch(set, index) >= 0) continue;
                set = Arrays.copyOf(set, set.length + 1);
                set[set.length - 1] = index;
                Arrays.sort(set);
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException("Cannot read OptiFine sprite", e);
        }
        return set;
    }

    static void rendered(int[] set) {
        if (set.length == 0) return;
        try {
            for (int index : set) RENDERED.invokeExact(index);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException("Cannot report OptiFine sprite", e);
        }
        reports += set.length;
    }

    static void clear() {
        if (Vulkan.TRACE_CACHES && reports != 0)
            System.out.println("[Native Terrain] animated sprite reports=" + reports);
        reports = 0;
    }

    private Sprites() {}
}
