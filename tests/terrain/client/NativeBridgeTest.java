package terrain.client;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.stream.Stream;

/** The Windows DLL cache, which the Linux build can exercise without loading anything. */
final class NativeBridgeTest {
    static void run() throws IOException {
        Path root = Files.createTempDirectory("cesium-bridge");
        String saved = System.getProperty("java.io.tmpdir");
        System.setProperty("java.io.tmpdir", root.toString());
        try {
            byte[] build = {1, 2, 3}, next = {4, 5};
            Path library = copy(build);
            require(library.getFileName().toString().equals("cesium.dll") && same(library, build), "first copy");
            require(copy(build).equals(library), "a second client reuses the copy");
            Files.write(library, next);
            require(copy(build).equals(library) && same(library, build), "a damaged copy is replaced");
            Path other = copy(next);
            require(!other.getParent().equals(library.getParent()) && same(other, next), "each build has its own folder");
            try (Stream<Path> files = Files.walk(root)) {
                require(files.noneMatch(p -> p.toString().endsWith(".tmp")), "partial copies remain");
            }
        } finally {
            System.setProperty("java.io.tmpdir", saved);
            try (Stream<Path> files = Files.walk(root)) {
                files.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        System.out.println("PASS Windows library cache");
    }

    private static Path copy(byte[] bytes) throws IOException {
        return NativeBridge.windowsCopy("cesium", new ByteArrayInputStream(bytes));
    }

    private static boolean same(Path file, byte[] bytes) throws IOException {
        return Arrays.equals(Files.readAllBytes(file), bytes);
    }

    private static void require(boolean ok, String what) {
        if (!ok) throw new AssertionError("NativeBridge: " + what);
    }

    private NativeBridgeTest() {}
}
