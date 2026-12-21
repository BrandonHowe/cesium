package terrain.client;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Optional Linux acceleration. The Java renderer can also draw the same region buffers. */
public final class NativeBridge {
    private NativeBridge() {}

    static boolean load() { return loadLibrary("libnativeterrain.so"); }

    public static boolean loadVulkan() { return loadLibrary("libterrainvk.so"); }

    private static boolean loadLibrary(String name) {
        if (Boolean.getBoolean("nativeterrain.javaOnly")
                || !"Linux".equals(System.getProperty("os.name"))
                || !System.getProperty("os.arch", "").matches("amd64|x86_64")) return false;
        String resource = "/natives/linux-x86_64/" + name;
        try (InputStream in = NativeBridge.class.getResourceAsStream(resource)) {
            if (in == null) return false;
            Path library = Files.createTempFile("native-terrain-", ".so");
            try {
                Files.copy(in, library, StandardCopyOption.REPLACE_EXISTING);
                System.load(library.toAbsolutePath().toString());
                return true;
            } finally {
                // On Linux the mapped library remains usable after unlink.
                Files.deleteIfExists(library);
            }
        } catch (IOException | SecurityException | UnsatisfiedLinkError e) {
            System.err.println("[Native Terrain] Using the Java path: " + e);
            return false;
        }
    }

    static long rebase(ByteBuffer source, ByteBuffer dest, int bytes, int x, int y, int z, int mask) {
        return partition(source, dest, bytes, x, y, z, mask, null);
    }
    static native long partition(ByteBuffer source, ByteBuffer dest, int bytes, int x, int y, int z,
                                 int mask, int[] directions);
    static long walk(ByteBuffer nodes, ByteBuffer output, ByteBuffer camera, int width,
                     int x, int z, int root, boolean smart) {
        return traverse(nodes, output, camera, width, x, z, root, smart, 0);
    }
    static native long traverse(ByteBuffer nodes, ByteBuffer output, ByteBuffer camera, int width,
                                int x, int z, int root, boolean smart, long revision);
    static long traverseM5(ByteBuffer nodes, ByteBuffer output, ByteBuffer camera, int width,
                           int x, int z, int root, boolean smart, int distanceSq, int maxY) {
        return traverseM5(nodes, output, camera, width, x, z, root, smart, distanceSq, maxY, 1, 0, 1, 0);
    }
    static native long traverseM5(ByteBuffer nodes, ByteBuffer output, ByteBuffer camera, int width,
                                  int x, int z, int root, boolean smart, int distanceSq, int maxY,
                                  int minBlockX, int maxBlockX, int minBlockZ, int maxBlockZ);
    static native int gather(ByteBuffer grid, ByteBuffer order, int count, IntBuffer rows, ShortBuffer cuts,
                             IntBuffer out, int layer, int expected, double x, double y, double z, double guard,
                             double cameraX, double cameraY, double cameraZ);
    static native boolean initMultiDraw();
    static native void draw(int[] ranges, int length, int capacity);
}
