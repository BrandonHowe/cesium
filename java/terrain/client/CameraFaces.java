package terrain.client;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;
import net.minecraft.world.WorldType;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

/** Reuse a VisGraph flood result within the same connected component of an unchanged section. */
public final class CameraFaces {
    private static final char[] previous = new char[4096];
    private static final EnumSet<EnumFacing> result = EnumSet.noneOf(EnumFacing.class);
    private static WorldClient cachedWorld;
    private static BlockPos eye;
    static boolean enabled = !Boolean.getBoolean("nativeterrain.noCameraCache");
    private static final boolean VERIFY = Boolean.getBoolean("nativeterrain.audit");
    private static boolean verifyMove;
    static int hits, misses, moves;

    private CameraFaces() {}

    private static boolean supported(WorldClient world) {
        return enabled && NativeTerrain.active() && world.func_175624_G() != WorldType.field_180272_g;
    }

    private static ExtendedBlockStorage[] sections(WorldClient world, BlockPos pos) {
        Chunk chunk = world.func_175726_f(pos);
        return chunk.getClass() == Chunk.class ? chunk.func_76587_i() : null;
    }

    // The flood follows six-neighbor edges. A clear path on the three
    // coordinate axes proves that both eyes reach exactly the same faces.
    // An opaque endpoint, a detour or leaving this section requires a flood.
    static boolean connected(ExtendedBlockStorage storage, BlockPos from, BlockPos to) {
        int x = from.func_177958_n(), y = from.func_177956_o(), z = from.func_177952_p();
        int tx = to.func_177958_n(), ty = to.func_177956_o(), tz = to.func_177952_p();
        if (((x ^ tx) | (y ^ ty) | (z ^ tz)) >>> 4 != 0) return false;
        while (!storage.func_150819_a(x & 15, y & 15, z & 15).func_149662_c()) {
            if (x != tx) x += Integer.compare(tx, x);
            else if (y != ty) y += Integer.compare(ty, y);
            else if (z != tz) z += Integer.compare(tz, z);
            else return true;
        }
        return false;
    }

    public static Set<EnumFacing> lookup(WorldClient world, BlockPos pos) {
        if (!supported(world)) return null;
        int index = pos.func_177956_o() >> 4;
        ExtendedBlockStorage[] sections = sections(world, pos);
        if (sections == null || index < 0 || index >= sections.length) return null;
        ExtendedBlockStorage storage = sections[index];
        if (storage == null) {
            hits++;
            return EnumSet.allOf(EnumFacing.class);
        }
        if (storage.getClass() == ExtendedBlockStorage.class && world == cachedWorld
                && Arrays.equals(previous, storage.func_177487_g())) {
            if (!pos.equals(eye)) {
                if (!connected(storage, eye, pos)) {
                    misses++;
                    return null;
                }
                moves++;
                if (VERIFY) {
                    verifyMove = true;
                    return null;
                }
                eye = new BlockPos(pos);
            }
            hits++;
            // setupTerrain removes a direction from single-exit sets.
            return result.clone();
        }
        misses++;
        return null;
    }

    public static Set<EnumFacing> remember(Set<EnumFacing> faces, WorldClient world, BlockPos pos) {
        if (VERIFY && verifyMove) {
            verifyMove = false;
            if (!result.equals(faces)) throw new AssertionError("Changed camera visibility across an open path");
            if (moves == 1) System.out.println("[Native Terrain] moving eye visibility verified");
        }
        if (!supported(world)) return faces;
        int index = pos.func_177956_o() >> 4;
        ExtendedBlockStorage[] sections = sections(world, pos);
        if (sections == null || index < 0 || index >= sections.length) return faces;
        ExtendedBlockStorage storage = sections[index];
        if (storage == null || storage.getClass() != ExtendedBlockStorage.class) return faces;
        char[] blocks = storage.func_177487_g();
        if (blocks == null || blocks.length != previous.length) return faces;
        System.arraycopy(blocks, 0, previous, 0, blocks.length);
        result.clear();
        result.addAll(faces);
        eye = new BlockPos(pos);
        cachedWorld = world;
        return faces;
    }

    static void clear() {
        eye = null;
        cachedWorld = null;
        hits = misses = moves = 0;
        verifyMove = false;
    }
}
