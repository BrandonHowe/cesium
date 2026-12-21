package terrain.client;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.function.Consumer;

/** Optional Linux and Windows acceleration. The Java renderer can also draw the same region buffers. */
public final class NativeBridge {
    private NativeBridge() {}

    public static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");
    private static final String PLATFORM = !System.getProperty("os.arch", "").matches("amd64|x86_64") ? null
            : "Linux".equals(System.getProperty("os.name")) ? "linux-x86_64" : WINDOWS ? "windows-x86_64" : null;

    static boolean load() { return loadLibrary("cesium"); }

    public static boolean loadVulkan() { return loadLibrary("cesiumvk"); }

    private static boolean loadLibrary(String name) {
        if (Boolean.getBoolean("cesium.javaOnly")) return false;
        try {
            return open(name, System::load);
        } catch (IOException | SecurityException | UnsatisfiedLinkError e) {
            System.err.println("[Cesium] Using the Java path: " + e);
            return false;
        }
    }

    /**
     * Extracts a packaged library, such as "cesium" for libcesium.so or
     * cesium.dll, and passes its path to the loader. False if this jar has
     * no build for the platform.
     */
    public static boolean open(String name, Consumer<String> loader) throws IOException {
        if (PLATFORM == null) return false;
        String resource = "/natives/" + PLATFORM + "/" + (WINDOWS ? name + ".dll" : "lib" + name + ".so");
        try (InputStream in = NativeBridge.class.getResourceAsStream(resource)) {
            if (in == null) return false;
            if (WINDOWS) {
                loader.accept(windowsCopy(name, in).toString());
                return true;
            }
            Path library = Files.createTempFile("cesium-", ".so");
            try {
                Files.copy(in, library, StandardCopyOption.REPLACE_EXISTING);
                loader.accept(library.toAbsolutePath().toString());
                return true;
            } finally {
                // On Linux the mapped library remains usable after unlink.
                Files.deleteIfExists(library);
            }
        }
    }

    /**
     * Windows cannot delete a loaded DLL, so one copy per build stays in the
     * temporary directory and later launches, or a second client, reuse it.
     */
    static Path windowsCopy(String name, InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 20);
        byte[] chunk = new byte[1 << 16];
        for (int n; (n = in.read(chunk)) > 0; ) out.write(chunk, 0, n);
        byte[] bytes = out.toByteArray();
        StringBuilder hash = new StringBuilder("cesium-");
        try {
            byte[] sha = MessageDigest.getInstance("SHA-256").digest(bytes);
            for (int i = 0; i < 8; ++i) hash.append(String.format("%02x", sha[i] & 255));
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        Path folder = Paths.get(System.getProperty("java.io.tmpdir"), hash.toString());
        Path library = folder.resolve(name + ".dll");
        if (Files.isRegularFile(library) && Arrays.equals(Files.readAllBytes(library), bytes)) return library;
        Files.createDirectories(folder);
        Path partial = Files.createTempFile(folder, name, ".tmp");
        try {
            Files.write(partial, bytes);
            Files.move(partial, library, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            // Another client may have just written and loaded the same file.
            if (!Files.isRegularFile(library) || !Arrays.equals(Files.readAllBytes(library), bytes)) throw e;
        } finally {
            Files.deleteIfExists(partial);
        }
        return library;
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
