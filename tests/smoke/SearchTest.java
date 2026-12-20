package terrain.client;

import java.lang.reflect.Field;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.entity.Entity;
import net.minecraft.util.AxisAlignedBB;
import net.minecraftforge.client.event.RenderWorldLastEvent;

/** Compare the entire ordered visibility walk using the installed game as oracle. */
final class SearchTest {
    private static int frame = -1000000;

    private SearchTest() {}

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static List<?> walk(Minecraft mc, ICamera camera, double partial, boolean fast)
            throws ReflectiveOperationException {
        RenderGlobal render = mc.field_71438_f;
        field(RenderGlobal.class, "field_147595_R").setBoolean(render, true);
        NativeTerrain.enabled = fast;
        render.func_174970_a(mc.func_175606_aa(), partial, camera, frame++, false);
        return (List<?>) field(RenderGlobal.class, "field_72755_R").get(render);
    }

    private static int compare(Minecraft mc, ICamera camera, double partial) throws ReflectiveOperationException {
        int before = SectionSearch.searches;
        List<?> slow = walk(mc, camera, partial, false);
        List<?> fast = walk(mc, camera, partial, true);
        if (SectionSearch.searches <= before || slow.isEmpty() || fast.size() != slow.size())
            throw new AssertionError("NT_TEST search mismatch " + slow.size() + " vs " + fast.size()
                    + " searches=" + (SectionSearch.searches - before));
        Field direction = field(slow.get(0).getClass(), "field_178034_b");
        Field depth = field(slow.get(0).getClass(), "field_178032_d");
        for (int i = 0; i < slow.size(); i++) {
            SectionInfo a = (SectionInfo) slow.get(i), b = (SectionInfo) fast.get(i);
            if (a.nt$section() != b.nt$section() || !a.nt$path().equals(b.nt$path())
                    || direction.get(a) != direction.get(b) || depth.getInt(a) != depth.getInt(b))
                throw new AssertionError("NT_TEST different visibility path at " + i);
        }
        return slow.size();
    }

    static void check(RenderWorldLastEvent event) {
        Minecraft mc = Minecraft.func_71410_x();
        boolean enabled = NativeTerrain.enabled, smart = mc.field_175612_E;
        try {
            Entity eye = mc.func_175606_aa();
            ICamera view = new Frustum();
            view.func_78547_a(eye.field_70165_t, eye.field_70163_u, eye.field_70161_v);
            ICamera all = new ICamera() {
                public void func_78547_a(double x, double y, double z) {}
                public boolean func_78546_a(AxisAlignedBB box) { return true; }
            };
            int total = 0;
            for (boolean portals : new boolean[]{false, true}) {
                mc.field_175612_E = portals;
                total += compare(mc, all, event.partialTicks);
                total += compare(mc, view, event.partialTicks);
                total += compare(mc, view, event.partialTicks);
            }
            System.out.println("NT_TEST matched ordered visibility records=" + total);
            field(RenderGlobal.class, "field_147595_R").setBoolean(mc.field_71438_f, true);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("NT_TEST unable to compare visibility", e);
        } finally {
            NativeTerrain.enabled = enabled;
            mc.field_175612_E = smart;
        }
    }
}
