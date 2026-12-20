package terrain.client;

import java.lang.reflect.Method;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.init.Blocks;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;

/** Exercise the installed hook against live mutations in the disposable world. */
final class CameraTest {
    private CameraTest() {}

    private static Set<?> query(Method search, Minecraft mc, BlockPos pos) throws ReflectiveOperationException {
        return (Set<?>) search.invoke(mc.field_71438_f, pos);
    }

    private static void checkSky(Minecraft mc, BlockPos eye) {
        boolean fancy = mc.field_71474_y.field_74347_j;
        boolean enabled = NativeTerrain.enabled;
        mc.field_71474_y.field_74347_j = NativeTerrain.enabled = true;
        try {
            for (int i = 0; i < 8; ++i) {
                BlockPos pos = new BlockPos(eye.func_177958_n() + i, 68 + i, eye.func_177952_p() + i);
                SkyBlend.clear();
                int fresh = ForgeHooksClient.getSkyBlendColour(mc.field_71441_e, pos);
                int hits = SkyBlend.hits, misses = SkyBlend.misses;
                if (ForgeHooksClient.getSkyBlendColour(mc.field_71441_e, pos) != fresh || SkyBlend.hits != hits + 1)
                    throw new AssertionError("NT_TEST sky cache missed or changed the color");
                BlockPos up = pos.func_177984_a();
                int moved = ForgeHooksClient.getSkyBlendColour(mc.field_71441_e, up);
                if (SkyBlend.misses != misses + 1) throw new AssertionError("NT_TEST stale sky at new height");
                SkyBlend.clear();
                if (ForgeHooksClient.getSkyBlendColour(mc.field_71441_e, up) != moved)
                    throw new AssertionError("NT_TEST sky blend differs from Forge");
                mc.field_71474_y.field_74347_j = false;
                ForgeHooksClient.getSkyBlendColour(mc.field_71441_e, up);
                if (SkyBlend.misses != misses + 3) throw new AssertionError("NT_TEST stale sky after graphics change");
                mc.field_71474_y.field_74347_j = true;
            }
            System.out.println("NT_TEST sky cache invalidation passed");
        } finally {
            NativeTerrain.enabled = enabled;
            mc.field_71474_y.field_74347_j = fancy;
            SkyBlend.clear();
        }
    }

    static void check(Minecraft mc) {
        try {
            Method search = RenderGlobal.class.getDeclaredMethod("func_174978_c", BlockPos.class);
            search.setAccessible(true);
            BlockPos eye = new BlockPos((((int) Math.floor(mc.field_71439_g.field_70165_t)) & -16) + 8, 8,
                    (((int) Math.floor(mc.field_71439_g.field_70161_v)) & -16) + 8);
            CameraFaces.clear();
            mc.field_71441_e.func_175698_g(eye);
            for (EnumFacing face : EnumFacing.values())
                mc.field_71441_e.func_180501_a(eye.func_177972_a(face), Blocks.field_150348_b.func_176223_P(), 2);
            if (!query(search, mc, eye).isEmpty() || !query(search, mc, eye).isEmpty() || CameraFaces.hits == 0)
                throw new AssertionError("NT_TEST camera cache did not reuse enclosed result");
            mc.field_71441_e.func_175698_g(eye.func_177972_a(EnumFacing.UP));
            Set<?> open = query(search, mc, eye);
            if (open.isEmpty()) throw new AssertionError("NT_TEST stale camera result after block change");
            open.clear();
            Set<?> copy = query(search, mc, eye);
            NativeTerrain.enabled = false;
            Set<?> original = query(search, mc, eye);
            NativeTerrain.enabled = true;
            if (copy.isEmpty() || !copy.equals(original))
                throw new AssertionError("NT_TEST mutable camera result escaped");
            int moves = CameraFaces.moves;
            if (!query(search, mc, eye.func_177984_a()).equals(original) || CameraFaces.moves <= moves)
                throw new AssertionError("NT_TEST open path failed to preserve camera visibility");
            int misses = CameraFaces.misses;
            BlockPos blocked = eye.func_177972_a(EnumFacing.DOWN);
            Set<?> actual = query(search, mc, blocked);
            if (CameraFaces.misses <= misses) throw new AssertionError("NT_TEST opaque endpoint hit camera cache");
            NativeTerrain.enabled = false;
            try {
                if (!actual.equals(query(search, mc, blocked)))
                    throw new AssertionError("NT_TEST wrong visibility at opaque endpoint");
            } finally {
                NativeTerrain.enabled = true;
            }
            checkSky(mc, eye);
            System.out.println("NT_TEST camera cache invalidation passed");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("NT_TEST unable to check camera visibility", e);
        }
    }
}
