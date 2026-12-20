package terrain.vulkan;

import java.nio.FloatBuffer;
import java.util.LinkedHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.GlStateManager;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

/**
 * Reuse the two text runs of a stable nameplate. Minecraft keeps deciding
 * which labels to show and provides the position, orientation, blend and
 * depth state for each pass. Only the glyph vertices survive across frames.
 */
final class Labels {
    private static final int LIMIT = 512, FIRST = -1048576, ATLASES = 4, STRIDE = ATLASES * 2;
    private static final boolean DISABLED = Boolean.getBoolean("nativeterrain.noLabels");
    private static final boolean TRACE = Boolean.getBoolean("nativeterrain.traceLabels");
    private static final LinkedHashMap<String, Label> cache = new LinkedHashMap<>(128, .75f, true);
    private static final FloatBuffer color = BufferUtils.createFloatBuffer(16);
    private static int hits, misses;
    private static Run recording;
    static boolean reference;
    private static FontRenderer source;

    private static final class Run {
        int x, y, end, draws;
        final int[] texture = new int[ATLASES];
        float red, green, blue, alpha;
        final int id;

        Run(int id) { this.id = id; }
    }

    private static final class Label {
        final int width;
        final Run dim, bright;

        Label(int width, int id) {
            this.width = width;
            dim = new Run(id);
            bright = new Run(id + ATLASES);
        }
    }

    private static boolean stable(String text) {
        for (int i = 0; i < text.length(); ++i) {
            char c = text.charAt(i);
            if (c == '\u00a7') {
                if (++i == text.length()) return false;
                // Exclude random glyphs, lines and any unknown format code.
                if ("0123456789abcdeflor".indexOf(Character.toLowerCase(text.charAt(i))) < 0) return false;
            } else if (Character.isISOControl(c)) return false;
        }
        return true;
    }

    private static Label get(FontRenderer font, String text) {
        if (DISABLED || text == null || text.isEmpty() || text.length() > 96
                || font.getClass() != FontRenderer.class || font.func_82883_a() || font.func_78260_a()
                || font != Minecraft.func_71410_x().field_71466_p) return null;
        if (font != source) {
            clear();
            source = font;
        }
        Label label = cache.get(text);
        if (label != null) return label;
        if (!stable(text)) return null;
        int width = font.func_78256_a(text);
        if (width <= 0) return null;
        int id = FIRST + STRIDE * cache.size();
        if (cache.size() == LIMIT) {
            Label old = cache.remove(cache.keySet().iterator().next());
            id = old.dim.id;
            Vulkan.releaseLabels(id, STRIDE);
        }
        label = new Label(width, id);
        cache.put(text, label);
        return label;
    }

    static int width(FontRenderer font, String text) {
        Label label = get(font, text);
        return label == null ? font.func_78256_a(text) : label.width;
    }

    private static final boolean COMBINE = !Boolean.getBoolean("nativeterrain.separateLabels");
    private static long combined;

    static boolean nameplate(FontRenderer font, String text, int half, int y) {
        if (!COMBINE) return false;
        Label label = get(font, text);
        if (label == null) return false;
        Run a = label.dim, b = label.bright;
        if (a.draws != 1 || b.draws != 1 || a.texture[0] != b.texture[0] || a.x != -half || b.x != -half
                || a.y != y || b.y != y || !Vulkan.plate(a.id, b.id, a.texture[0], half, y)) return false;
        ++combined;
        if (Vulkan.audit()) {
            reference = true;
            return false;
        }
        // Match the postconditions of the original tessellator and glyphs.
        GlStateManager.func_179117_G();
        GlStateManager.func_179098_w();
        GlStateManager.func_179141_d();
        GlStateManager.func_179144_i(b.texture[0]);
        GlStateManager.func_179126_j();
        GlStateManager.func_179132_a(true);
        return true;
    }

    static int draw(FontRenderer font, String text, int x, int y, int tint) {
        if (reference) return font.func_78276_b(text, x, y, tint);
        Label label = get(font, text);
        if (label == null || (tint != 0x20ffffff && tint != -1)) return font.func_78276_b(text, x, y, tint);
        Run run = tint == -1 ? label.bright : label.dim;
        if (run.draws == 0) {
            recording = run;
            try {
                run.end = font.func_78276_b(text, x, y, tint);
            } finally {
                recording = null;
            }
            misses++;
            run.x = x;
            run.y = y;
            GL11.glGetFloat(GL11.GL_CURRENT_COLOR, color);
            run.red = color.get(0);
            run.green = color.get(1);
            run.blue = color.get(2);
            run.alpha = color.get(3);
            if (run.draws == 0) run.draws = -1;
            return run.end;
        }
        if (run.draws < 1 || run.draws > ATLASES || run.x != x || run.y != y)
            return font.func_78276_b(text, x, y, tint);
        hits++;
        GlStateManager.func_179141_d();
        GlStateManager.func_179131_c(run.red, run.green, run.blue, run.alpha);
        for (int i = 0; i < run.draws; ++i) {
            GlStateManager.func_179144_i(run.texture[i]);
            Vulkan.playMesh(run.id + i);
        }
        if (Vulkan.audit()) {
            reference = true;
            try {
                return font.func_78276_b(text, x, y, tint);
            } finally {
                reference = false;
            }
        }
        return run.end;
    }

    static int capture() {
        if (recording == null) return 0;
        // A health label often combines the default atlas with a Unicode
        // page for a heart. Keep each texture binding in submission order.
        int index = recording.draws++;
        if (index >= ATLASES) return 0;
        int texture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        if (texture == 0) {
            recording.draws = ATLASES + 1;
            return 0;
        }
        recording.texture[index] = texture;
        return recording.id + index;
    }

    static void clear() {
        if (!cache.isEmpty()) Vulkan.releaseLabels(FIRST, cache.size() * STRIDE);
        if (TRACE && (hits > 0 || combined > 0))
            System.out.println("[TerrainVK] label meshes=" + misses + " reused=" + hits + " combined=" + combined);
        hits = misses = 0;
        combined = 0;
        cache.clear();
        source = null;
    }

    private Labels() {}
}
