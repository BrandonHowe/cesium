package terrain.client;

import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.BlockPos;
import net.minecraft.world.WorldServer;

/** An original sparse sky map built on the disposable integrated server. */
final class Islands {
    private final WorldServer world;
    private final int x, z;
    private static final int FLOOR = 100;
    private static final IBlockState STONE = Blocks.field_150417_aV.func_176223_P();
    private static final IBlockState ROCK = Blocks.field_150347_e.func_176223_P();
    private static final IBlockState DECK = Blocks.field_150344_f.func_176223_P();
    private static final IBlockState TRIM = Blocks.field_150371_ca.func_176223_P();
    private static final IBlockState POST = Blocks.field_150364_r.func_176223_P();
    private static final IBlockState GOLD = Blocks.field_150340_R.func_176223_P();
    private static final IBlockState GLASS = Blocks.field_150359_w.func_176223_P();
    private static final int[] COLORS = {14, 11, 5, 4, 9, 1, 10, 6};

    private Islands(WorldServer world, int x, int z) {
        this.world = world;
        this.x = x;
        this.z = z;
    }

    static void build(WorldServer world, int x, int z) {
        Islands map = new Islands(world, x, z);
        if (!world.func_175623_d(new BlockPos(x, 1, z))) throw new AssertionError("Expected an empty generator");
        // A launch pad and a central court shared by both player workloads.
        map.island(0, 0, 5, 0);
        map.island(0, 19, 12, -2);
        // Eight outer towers plus a staggered inner ring. Each bridge is
        // three blocks wide and follows the corresponding radial spoke.
        for (int i = 0; i < 8; ++i) {
            double angle = Math.PI * i / 4;
            int dx = (int) Math.round(62 * Math.cos(angle));
            int dz = (int) Math.round(62 * Math.sin(angle));
            IBlockState cloth = Blocks.field_150325_L.func_176203_a(COLORS[i]);
            map.island(dx, 19 + dz, 10, 0);
            map.tower(dx, 19 + dz, cloth, COLORS[i]);
            map.island(dx / 2, 19 + dz / 2, 6, -1);
            for (int step = 14; step <= 55; ++step) {
                int bx = (int) Math.round(dx * step / 62.0);
                int bz = (int) Math.round(dz * step / 62.0);
                for (int offset = -1; offset <= 1; ++offset)
                    map.put(bx + (dx == 0 ? offset : 0), 0, 19 + bz + (dx == 0 ? 0 : offset),
                            offset == 0 ? DECK : cloth);
            }
        }
    }

    private void put(int dx, int dy, int dz, IBlockState material) {
        world.func_180501_a(new BlockPos(x + dx, FLOOR + dy, z + dz), material, 2);
    }

    private void island(int cx, int cz, int radius, int top) {
        for (int dx = -radius; dx <= radius; ++dx) {
            for (int dz = -radius; dz <= radius; ++dz) {
                int width = Math.max(Math.abs(dx), Math.abs(dz));
                int ring = Math.max(width, (Math.abs(dx) + Math.abs(dz) + 1) * 2 / 3);
                if (ring > radius) continue;
                int depth = 2 + (radius - ring) / 2 + ((dx * 11 + dz * 7) & 1);
                for (int y = depth; y >= 0; --y) {
                    IBlockState block = y == 0 ? (ring == radius ? TRIM : DECK)
                            : y == depth || (dx + y + dz) % 5 == 0 ? ROCK : STONE;
                    put(cx + dx, top - y, cz + dz, block);
                }
            }
        }
    }

    private void tower(int cx, int cz, IBlockState cloth, int dye) {
        IBlockState window = Blocks.field_150399_cn.func_176203_a(dye);
        for (int dx = -7; dx <= 7; ++dx) {
            for (int dz = -7; dz <= 7; ++dz) {
                int u = Math.abs(dx), v = Math.abs(dz), r = Math.max(u, v);
                if (r == 5 && Math.min(u, v) >= 2) {
                    for (int y = 1; y <= 10; ++y) {
                        IBlockState wall = u == v ? POST : y % 5 < 2 ? TRIM : window;
                        put(cx + dx, y, cz + dz, wall);
                    }
                }
                if (r <= 5) put(cx + dx, 6, cz + dz, DECK);
                put(cx + dx, 11 + (7 - r) / 2, cz + dz, r == 7 ? TRIM : (u == v ? GOLD : cloth));
                if (r == 7 && (u + v) % 2 == 0) put(cx + dx, 10, cz + dz, GLASS);
            }
        }
        for (int y = 15; y <= 20; ++y) put(cx, y, cz, POST);
        for (int i = 1; i <= 5; ++i)
            for (int y = 18; y <= 20; ++y) put(cx + i, y, cz + i / 3, cloth);
    }
}
