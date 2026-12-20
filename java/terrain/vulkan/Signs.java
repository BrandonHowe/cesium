package terrain.vulkan;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.GuiUtilRenderComponents;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.tileentity.TileEntitySign;
import net.minecraft.util.IChatComponent;
import org.lwjgl.opengl.GL11;

/**
 * Caches both sign text layout (GuiUtilRenderComponents.splitText +
 * IChatComponent.getFormattedText) per TileEntitySign and the compiled
 * retained Vulkan glyph geometry for each unique 4-line sign.
 */
public final class Signs {
    private static final boolean DISABLED = Boolean.getBoolean("nativeterrain.noSignCache");
    // ItemMeshes count down from -1, Labels start at -1048576, ModelMeshes count down from -2097152.
    private static final int FIRST = -3145728, LIMIT = 512, ATLASES = 12;
    private static final int MAX_TRACKED_TEXTURES = 32;

    /** Injected onto net.minecraft.tileentity.TileEntitySign by TileHooks. */
    public interface SignCache {
        Object nt$signCache();
        void nt$setSignCache(Object cache);
    }

    static boolean reference;

    private static final LinkedHashMap<MeshKey, SignMesh> meshCache = new LinkedHashMap<>(128, .75f, true);
    private static final int[] trackedTextures = new int[MAX_TRACKED_TEXTURES];
    private static int trackedCount;
    private static int meshGeneration = 1;
    private static int nextSalt;
    private static FontRenderer meshFont;
    private static SignMesh recording;

    private static long textHits, textMisses, textAuditChecks, blankSkips;
    private static long meshHits, meshMisses;

    static final class Entry {
        IChatComponent c0, c1, c2, c3;
        FontRenderer font;
        boolean unicode, chatColours;
        int lineBeingEdited;
        int textColor;
        int revalidateFrame;
        final int salt;

        final String[] lines = new String[4];
        final int[] widths = new int[4];
        boolean hasNonNull;
        boolean allEmpty;
        boolean stable;

        SignMesh mesh;

        Entry(int salt) {
            this.salt = salt;
        }
    }

    private static final class MeshKey {
        final String l0, l1, l2, l3;
        final int textColor;
        final int hash;

        MeshKey(String[] lines, int textColor) {
            this.l0 = lines[0];
            this.l1 = lines[1];
            this.l2 = lines[2];
            this.l3 = lines[3];
            this.textColor = textColor;
            int h = textColor;
            h = 31 * h + (l0 == null ? 0 : l0.hashCode());
            h = 31 * h + (l1 == null ? 0 : l1.hashCode());
            h = 31 * h + (l2 == null ? 0 : l2.hashCode());
            h = 31 * h + (l3 == null ? 0 : l3.hashCode());
            this.hash = h;
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof MeshKey)) return false;
            MeshKey o = (MeshKey) obj;
            return hash == o.hash && textColor == o.textColor
                    && Objects.equals(l0, o.l0) && Objects.equals(l1, o.l1)
                    && Objects.equals(l2, o.l2) && Objects.equals(l3, o.l3);
        }
    }

    private static final class SignMesh {
        final int id;
        final int generation;
        final int[] texture = new int[ATLASES];
        int draws;
        boolean evicted;

        SignMesh(int id, int generation) {
            this.id = id;
            this.generation = generation;
        }
    }

    static boolean stable(String text) {
        if (text == null) return true;
        for (int i = 0; i < text.length(); ++i) {
            char c = text.charAt(i);
            if (c == '\u00a7') {
                if (++i == text.length()) return false;
                if ("0123456789abcdeflor".indexOf(Character.toLowerCase(text.charAt(i))) < 0) return false;
            } else if (Character.isISOControl(c)) {
                return false;
            }
        }
        return true;
    }

    private static String formatLine(IChatComponent component, int index, int editing, FontRenderer font) {
        if (component == null) return null;
        List<IChatComponent> list = GuiUtilRenderComponents.func_178908_a(component, 90, font, false, true);
        String s = list != null && list.size() > 0 ? list.get(0).func_150254_d() : "";
        if (index == editing) s = "> " + s + " <";
        return s;
    }

    private static void populate(Entry entry, IChatComponent[] signText, FontRenderer font,
                                 boolean unicode, boolean chatColours, int editing, int textColor, int frame) {
        entry.c0 = signText[0];
        entry.c1 = signText[1];
        entry.c2 = signText[2];
        entry.c3 = signText[3];
        entry.font = font;
        entry.unicode = unicode;
        entry.chatColours = chatColours;
        entry.lineBeingEdited = editing;
        entry.textColor = textColor;
        entry.revalidateFrame = frame;
        entry.mesh = null;

        boolean nonNull = false, empty = true, ok = true;
        for (int j = 0; j < 4; ++j) {
            String s = formatLine(signText[j], j, editing, font);
            entry.lines[j] = s;
            if (s != null) {
                nonNull = true;
                if (!s.isEmpty()) {
                    empty = false;
                    entry.widths[j] = font.func_78256_a(s);
                    if (ok && !stable(s)) ok = false;
                } else {
                    entry.widths[j] = 0;
                }
            } else {
                entry.widths[j] = 0;
            }
        }
        entry.hasNonNull = nonNull;
        entry.allEmpty = empty;
        entry.stable = ok;
    }

    static boolean matches(Entry entry, IChatComponent[] signText, FontRenderer font,
                           boolean unicode, boolean chatColours, int editing, int textColor) {
        return entry != null
                && entry.c0 == signText[0] && entry.c1 == signText[1]
                && entry.c2 == signText[2] && entry.c3 == signText[3]
                && entry.font == font && entry.unicode == unicode
                && entry.chatColours == chatColours && entry.lineBeingEdited == editing
                && entry.textColor == textColor;
    }

    private static SignMesh acquireMesh(Entry entry) {
        MeshKey key = new MeshKey(entry.lines, entry.textColor);
        SignMesh mesh = meshCache.get(key);
        if (mesh != null) return mesh;
        int id = FIRST + ATLASES * meshCache.size();
        if (meshCache.size() == LIMIT) {
            SignMesh old = meshCache.remove(meshCache.keySet().iterator().next());
            old.evicted = true;
            id = old.id;
            Vulkan.releaseLabels(id, ATLASES);
        }
        mesh = new SignMesh(id, meshGeneration);
        meshCache.put(key, mesh);
        return mesh;
    }

    private static void drawLines(FontRenderer font, Entry entry, int textColor) {
        for (int j = 0; j < 4; ++j) {
            String s = entry.lines[j];
            if (s != null) {
                font.func_78276_b(s, -entry.widths[j] / 2, j * 10 - 20, textColor);
            }
        }
    }

    public static boolean render(TileEntitySign sign, FontRenderer font, int textColor) {
        if (DISABLED || !Vulkan.active() || reference || sign == null || font == null
                || !(sign instanceof SignCache)) {
            return false;
        }
        IChatComponent[] signText = sign.field_145915_a;
        if (signText == null || signText.length != 4) return false;

        Minecraft mc = Minecraft.func_71410_x();
        boolean unicode = font.func_82883_a();
        boolean chatColours = mc.field_71474_y.field_74344_o;
        int editing = sign.field_145918_i;
        int frame = Vulkan.frameCount();

        SignCache holder = (SignCache) sign;
        Entry entry = (Entry) holder.nt$signCache();
        if (!matches(entry, signText, font, unicode, chatColours, editing, textColor)) {
            if (entry == null) {
                entry = new Entry(nextSalt++ & 63);
                holder.nt$setSignCache(entry);
            }
            populate(entry, signText, font, unicode, chatColours, editing, textColor, frame);
            ++textMisses;
        } else {
            ++textHits;
            boolean audit = Vulkan.audit();
            if (audit || (((frame + entry.salt) & 63) == 0 && entry.revalidateFrame != frame)) {
                entry.revalidateFrame = frame;
                boolean changed = false;
                for (int j = 0; j < 4; ++j) {
                    String fresh = formatLine(signText[j], j, editing, font);
                    if (!Objects.equals(entry.lines[j], fresh)) {
                        if (audit) {
                            throw new AssertionError("Stale sign line " + j + ": cached=" + entry.lines[j] + " fresh=" + fresh);
                        }
                        changed = true;
                        break;
                    }
                }
                if (audit) {
                    ++textAuditChecks;
                } else if (changed) {
                    populate(entry, signText, font, unicode, chatColours, editing, textColor, frame);
                }
            }
        }

        if (entry.allEmpty) {
            if (entry.hasNonNull) GlStateManager.func_179141_d();
            ++blankSkips;
            return true;
        }

        if (entry.stable && font.getClass() == FontRenderer.class && !unicode
                && !font.func_78260_a() && font == mc.field_71466_p) {
            if (font != meshFont) {
                clearMeshes();
                meshFont = font;
            }
            SignMesh mesh = entry.mesh;
            if (mesh == null || mesh.generation != meshGeneration || mesh.evicted) {
                mesh = acquireMesh(entry);
                entry.mesh = mesh;
            }
            if (mesh.draws == 0) {
                recording = mesh;
                try {
                    drawLines(font, entry, textColor);
                } finally {
                    recording = null;
                }
                ++meshMisses;
                if (mesh.draws == 0) mesh.draws = -1;
                return true;
            }
            if (mesh.draws == -1) {
                GlStateManager.func_179141_d();
                ++meshHits;
                return true;
            }
            if (mesh.draws >= 1 && mesh.draws <= ATLASES) {
                ++meshHits;
                GlStateManager.func_179141_d();
                for (int i = 0; i < mesh.draws; ++i) {
                    GlStateManager.func_179144_i(mesh.texture[i]);
                    Vulkan.playMesh(mesh.id + i);
                }
                if (Vulkan.audit()) {
                    reference = true;
                    try {
                        drawLines(font, entry, textColor);
                    } finally {
                        reference = false;
                    }
                }
                return true;
            }
        }

        drawLines(font, entry, textColor);
        return true;
    }

    private static void trackTexture(int id) {
        for (int i = 0; i < trackedCount; ++i) {
            if (trackedTextures[i] == id) return;
        }
        if (trackedCount < MAX_TRACKED_TEXTURES) {
            trackedTextures[trackedCount++] = id;
        }
    }

    static int capture() {
        if (recording == null) return 0;
        int index = recording.draws++;
        if (index >= ATLASES) return 0;
        int texture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        if (texture == 0) {
            recording.draws = ATLASES + 1;
            return 0;
        }
        recording.texture[index] = texture;
        trackTexture(texture);
        return recording.id + index;
    }

    static void onTextureDeleted(int id) {
        if (meshCache.isEmpty()) return;
        for (int i = 0; i < trackedCount; ++i) {
            if (trackedTextures[i] == id) {
                clearMeshes();
                return;
            }
        }
    }

    private static void clearMeshes() {
        if (!meshCache.isEmpty()) {
            Vulkan.releaseLabels(FIRST, meshCache.size() * ATLASES);
            for (SignMesh m : meshCache.values()) m.evicted = true;
            meshCache.clear();
        }
        if (++meshGeneration == 0) meshGeneration = 1;
        trackedCount = 0;
        meshFont = null;
        recording = null;
    }

    public static void clear() {
        clearMeshes();
        reference = false;
    }

    static void report() {
        if (textHits + textMisses + meshHits + meshMisses != 0) {
            System.out.println("[Native Terrain] sign text hits=" + textHits + " misses=" + textMisses
                    + " blank=" + blankSkips + " audit=" + textAuditChecks
                    + " meshes=" + meshMisses + " reused=" + meshHits);
        }
        textHits = textMisses = textAuditChecks = blankSkips = meshHits = meshMisses = 0;
    }

    private Signs() {}
}
