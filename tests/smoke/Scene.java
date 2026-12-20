package terrain.client;

import net.minecraft.block.Block;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.init.Blocks;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.util.BlockPos;

/** Small client-only fixtures for the disposable flat world. */
final class Scene {
    private Scene() {}

    static void view(Minecraft mc) {
        BlockPos spawn = mc.field_71441_e.func_175694_M();
        double x = spawn.func_177958_n() + 0.25, z = spawn.func_177952_p() + 0.25;
        double y = Math.max(104, spawn.func_177956_o() + 30);
        if (Boolean.getBoolean("terrain.ground")) y = mc.field_71441_e.func_175645_m(spawn).func_177956_o() + 0.25;
        EntityArmorStand view = new EntityArmorStand(mc.field_71441_e, x, y, z);
        view.func_70080_a(x, y, z, 22, 29);
        view.field_70142_S = view.field_70169_q = x;
        view.field_70137_T = view.field_70167_r = y;
        view.field_70136_U = view.field_70166_s = z;
        mc.func_175607_a(view);
        System.out.println("NT_TEST camera=" + x + "," + y + "," + z);
    }

    static void pose(Minecraft mc, double x, double y, double z, int scene, double phase, double scale) {
        Entity view = mc.func_175606_aa();
        double dx = scene == 2 ? 21 * scale * Math.sin(phase) : 0;
        double dz = scene == 2 ? 12 * scale * (Math.cos(phase) - 1) : 0;
        double yaw = 22 + (scene == 0 ? 0 : 26 * Math.sin(phase));
        double pitch = (scene == 3 ? 0 : 29) + (scene == 0 ? 0 : 8 * Math.cos(phase));
        if (scene == 4) {
            yaw = 2 * Math.sin(phase);
            pitch = 7;
        } else if (scene == 5) {
            // A different camera origin and angle every frame. Keep the
            // whole group in view and stay inside the same loaded grid.
            dx = 1.5 + 1.6 * Math.sin(phase);
            dz = 0.8 + 0.85 * Math.cos(phase);
            y += 0.14 * Math.sin(phase * 4);
            yaw = 4 + 7 * Math.sin(phase);
            pitch = 8 + 4 * Math.cos(phase * 2);
        }
        view.func_70080_a(x + dx, y, z + dz, (float) yaw, (float) pitch);
        view.field_70142_S = view.field_70169_q = x + dx;
        view.field_70137_T = view.field_70167_r = y;
        view.field_70136_U = view.field_70166_s = z + dz;
        view.field_70126_B = (float) yaw;
        view.field_70127_C = (float) pitch;
    }

    static void populate(Minecraft mc) {
        EntityPlayerSP player = mc.field_71439_g;
        int x = (int) Math.floor(player.field_70165_t);
        int z = (int) Math.floor(player.field_70161_v);
        player.field_70177_z = player.field_70126_B = 0; // face +Z
        player.field_70125_A = player.field_70127_C = 9;
        Block[] materials = {
            Blocks.field_150348_b, Blocks.field_150476_ad, Blocks.field_150364_r,
            Blocks.field_150342_X, Blocks.field_150361_u, Blocks.field_150359_w,
            Blocks.field_150333_U, Blocks.field_150327_N, Blocks.field_150411_aY,
            Blocks.field_150399_cn, Blocks.field_180407_aO, Blocks.field_150478_aa
        };
        for (int row = 0; row < 8; row++) {
            for (int i = -15; i <= 15; i++) {
                int fx = x + i, fz = z + 4 + 3 * row;
                int index = Math.floorMod(i + 7 * row, materials.length);
                int height = 1 + Math.floorMod(i + row * 3, 4);
                for (int y = 0; y < height; y++) {
                    Block block = y == 0 ? materials[index] : Blocks.field_150336_V;
                    mc.field_71441_e.func_180501_a(new BlockPos(fx, 4 + y, fz), block.func_176223_P(), 2);
                }
            }
        }
    }
}
