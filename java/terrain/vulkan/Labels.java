package terrain.vulkan;

import java.nio.FloatBuffer;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.GlStateManager;
import org.lwjgl.BufferUtils;

/**
 * Reuse the two text runs of a stable nameplate. Minecraft keeps deciding
 * which labels to show and provides the position, orientation, blend and
 * depth state for each pass. Only the glyph vertices survive across frames.
 */
public final class Labels {
    static final int LIMIT = 2048;
    static final int MAX_LENGTH = 192;
    private static final int NEGATIVE_LIMIT = 512;
    static final int FIRST = -1048576, ATLASES = 16, STRIDE = ATLASES * 2;
    private static final int MAX_TRACKED_TEXTURES = 128;
    private static final boolean DISABLED = Boolean.getBoolean("nativeterrain.noLabels");
    private static final boolean TRACE = Boolean.getBoolean("nativeterrain.traceLabels");
    private static final boolean COMBINE = !Boolean.getBoolean("nativeterrain.separateLabels");
    private static final boolean[] FORMAT_OK = new boolean[128];
    static final Label UNCACHEABLE = new Label();

    static {
        String allowed = "0123456789abcdeflorABCDEFLOR";
        for (int i = 0; i < allowed.length(); ++i) FORMAT_OK[allowed.charAt(i)] = true;
    }

    private static final LinkedHashMap<String, Label> cache = new LinkedHashMap<>(256, .75f, true);
    private static final int[] trackedTextures = new int[MAX_TRACKED_TEXTURES];
    private static int trackedCount;
    private static boolean trackedOverflow;
    private static final FloatBuffer color = BufferUtils.createFloatBuffer(16);
    private static int hits, misses;
    private static long combined;
    private static int generation, nextSlot, validCount, negativeCount;
    private static Run recording;
    static boolean reference;
    private static FontRenderer source;
    private static String lastText;
    private static Label lastLabel;

    static final class Run {
        int x, y, end, draws;
        final int[] texture = new int[ATLASES];
        float red, green, blue, alpha;
        final int id;

        Run(int id) { this.id = id; }
    }

    static final class Label {
        final int width;
        final Run dim, bright;
        final int generation;
        boolean valid;

        private Label() {
            width = -1;
            dim = null;
            bright = null;
            generation = -1;
            valid = false;
        }

        Label(int width, int id, int generation) {
            this.width = width;
            this.dim = new Run(id);
            this.bright = new Run(id + ATLASES);
            this.generation = generation;
            this.valid = true;
        }
    }

    static boolean stable(String text) {
        int len = text.length();
        for (int i = 0; i < len; ++i) {
            char c = text.charAt(i);
            if (c == '\u00a7') {
                if (++i == len) return false;
                // Exclude random glyphs, lines and any unknown format code.
                char code = text.charAt(i);
                if (code >= 128 || !FORMAT_OK[code]) return false;
            } else if (c <= 0x1F || (c >= 0x7F && c <= 0x9F)) {
                return false;
            }
        }
        return true;
    }

    private static boolean validFont(FontRenderer font) {
        Minecraft mc = Minecraft.func_71410_x();
        return font != null && mc != null && font == mc.field_71466_p
                && font.getClass() == FontRenderer.class && !font.func_82883_a() && !font.func_78260_a();
    }

    static Label get(FontRenderer font, String text) {
        if (DISABLED || text == null || text.isEmpty() || text.length() > MAX_LENGTH || !validFont(font)) return null;
        if (font != source) {
            clear();
            source = font;
        }
        return resolve(text, font, -1);
    }

    /** Core cache lookup/insert shared with unit tests (forcedWidth >= 0 bypasses FontRenderer). */
    static Label resolve(String text, FontRenderer font, int forcedWidth) {
        if (text == null || text.isEmpty() || text.length() > MAX_LENGTH) return null;
        if (text == lastText) return lastLabel == UNCACHEABLE ? null : lastLabel;
        Label label = cache.get(text);
        if (label != null) {
            lastText = text;
            lastLabel = label;
            return label == UNCACHEABLE ? null : label;
        }
        if (!stable(text)) {
            cacheNegative(text);
            lastText = text;
            lastLabel = UNCACHEABLE;
            return null;
        }
        int width = font != null ? font.func_78256_a(text) : forcedWidth;
        if (width <= 0) return null;
        int id;
        if (nextSlot < LIMIT) {
            id = FIRST + STRIDE * nextSlot++;
        } else {
            Label old = evictOldestValid();
            id = old.dim.id;
            if (Vulkan.active()) Vulkan.releaseLabels(id, STRIDE);
        }
        label = new Label(width, id, generation);
        cache.put(text, label);
        ++validCount;
        lastText = text;
        lastLabel = label;
        return label;
    }

    private static void cacheNegative(String text) {
        if (negativeCount >= NEGATIVE_LIMIT) {
            Iterator<Map.Entry<String, Label>> it = cache.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Label> entry = it.next();
                if (entry.getValue() == UNCACHEABLE) {
                    it.remove();
                    --negativeCount;
                    if (lastText == entry.getKey()) {
                        lastText = null;
                        lastLabel = null;
                    }
                    break;
                }
            }
        }
        cache.put(text, UNCACHEABLE);
        ++negativeCount;
    }

    private static Label evictOldestValid() {
        Iterator<Map.Entry<String, Label>> it = cache.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Label> entry = it.next();
            Label value = entry.getValue();
            if (value != UNCACHEABLE) {
                it.remove();
                --validCount;
                value.valid = false;
                if (lastLabel == value || lastText == entry.getKey()) {
                    lastText = null;
                    lastLabel = null;
                }
                return value;
            }
        }
        throw new IllegalStateException("Expected a valid label entry to evict");
    }

    /** Look up an already-cached valid label without populating on miss. */
    static Label findCached(FontRenderer font, String text) {
        if (DISABLED || text == null || text.isEmpty() || text.length() > MAX_LENGTH
                || font != source || !validFont(font)) return null;
        if (text == lastText) return lastLabel == UNCACHEABLE ? null : lastLabel;
        Label label = cache.get(text);
        if (label == null) return null;
        lastText = text;
        lastLabel = label;
        return label == UNCACHEABLE ? null : label;
    }

    static boolean isCurrent(Label label) {
        return label == UNCACHEABLE || (label != null && label.valid && label.generation == generation);
    }

    static boolean isValid(FontRenderer font, Label label) {
        return !DISABLED && label != null && label != UNCACHEABLE && label.valid
                && label.generation == generation && font == source && validFont(font);
    }

    static Label peek(String text) {
        if (DISABLED || source == null || text == null) return null;
        return cache.get(text);
    }

    static void prime(String text, Label label) {
        if (source != null && text != null && isCurrent(label)) {
            lastText = text;
            lastLabel = label;
        }
    }

    static boolean isCachedNegative(String text) {
        return cache.get(text) == UNCACHEABLE;
    }

    static int validCount() { return validCount; }
    static int negativeCount() { return negativeCount; }

    static int width(FontRenderer font, String text) {
        Label label = get(font, text);
        return label == null ? font.func_78256_a(text) : label.width;
    }

    static boolean canReplayPlate(Label label, int half, int y) {
        if (!COMBINE || label == null || label == UNCACHEABLE) return false;
        Run a = label.dim, b = label.bright;
        return a.draws == 1 && b.draws == 1 && a.texture[0] == b.texture[0]
                && a.x == -half && b.x == -half && a.y == y && b.y == y;
    }

    static boolean canReplayMultiPlate(Label label, int half, int y) {
        if (label == null || label == UNCACHEABLE) return false;
        Run a = label.dim, b = label.bright;
        return a.draws >= 1 && a.draws <= ATLASES && b.draws >= 1 && b.draws <= ATLASES
                && a.x == -half && b.x == -half && a.y == y && b.y == y;
    }

    static void replayRun(Run run) {
        hits++;
        GlStateManager.func_179141_d();
        GlStateManager.func_179131_c(run.red, run.green, run.blue, run.alpha);
        for (int i = 0; i < run.draws; ++i) {
            GlStateManager.func_179144_i(run.texture[i]);
            Vulkan.playMesh(run.id + i);
        }
    }

    static boolean replayPlate(Label label, int half, int y) {
        if (!canReplayPlate(label, half, y)) return false;
        Run a = label.dim, b = label.bright;
        if (!Vulkan.plate(a.id, b.id, a.texture[0], half, y)) return false;
        ++combined;
        return true;
    }

    static boolean nameplate(FontRenderer font, String text, int half, int y) {
        if (!COMBINE) return false;
        Label label = get(font, text);
        if (!replayPlate(label, half, y)) return false;
        if (Vulkan.audit()) {
            reference = true;
            return false;
        }
        // Match the postconditions of the original tessellator and glyphs.
        GlStateManager.func_179117_G();
        GlStateManager.func_179098_w();
        GlStateManager.func_179141_d();
        GlStateManager.func_179144_i(label.bright.texture[0]);
        GlStateManager.func_179126_j();
        GlStateManager.func_179132_a(true);
        return true;
    }

    static int draw(FontRenderer font, String text, int x, int y, int tint) {
        if (reference || Holograms.auditing) return font.func_78276_b(text, x, y, tint);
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
            Shadow.currentColor(color);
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

    private static void trackTexture(int id) {
        for (int i = 0; i < trackedCount; ++i) {
            if (trackedTextures[i] == id) return;
        }
        if (trackedCount < MAX_TRACKED_TEXTURES) {
            trackedTextures[trackedCount++] = id;
        } else {
            trackedOverflow = true;
        }
    }

    public static void onTextureDeleted(int id) {
        if (id == 0 || (cache.isEmpty() && nextSlot == 0)) return;
        if (trackedOverflow) {
            clear();
            return;
        }
        for (int i = 0; i < trackedCount; ++i) {
            if (trackedTextures[i] == id) {
                clear();
                return;
            }
        }
    }

    static int capture() {
        if (recording == null) return 0;
        // A health label or Hypixel hologram often combines the default atlas
        // with Unicode glyph pages. Keep each texture binding in order.
        int index = recording.draws++;
        if (index >= ATLASES) return 0;
        int texture = Shadow.boundTexture();
        if (texture == 0) {
            recording.draws = ATLASES + 1;
            return 0;
        }
        recording.texture[index] = texture;
        trackTexture(texture);
        return recording.id + index;
    }

    static void clear() {
        if (nextSlot > 0 && Vulkan.active()) Vulkan.releaseLabels(FIRST, nextSlot * STRIDE);
        if (TRACE && (hits > 0 || combined > 0))
            System.out.println("[TerrainVK] label meshes=" + misses + " reused=" + hits + " combined=" + combined);
        for (Label label : cache.values()) {
            if (label != UNCACHEABLE) label.valid = false;
        }
        hits = misses = 0;
        combined = 0;
        nextSlot = validCount = negativeCount = 0;
        trackedCount = 0;
        trackedOverflow = false;
        recording = null;
        ++generation;
        lastText = null;
        lastLabel = null;
        cache.clear();
        source = null;
        terrain.client.TickOpt.clearScoreboardWidthCache();
    }

    private Labels() {}
}
