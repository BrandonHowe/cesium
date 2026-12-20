package terrain.client;

/** Exercise the burst guard with Java 8 G1 and concurrent explicit GC. */
public final class WorldMemoryTest {
    private static volatile byte[] retained, additional;

    private static void expect(long requests, long collections) {
        long[] counts = WorldMemory.counts();
        if (counts[0] != requests || counts[1] != collections)
            throw new AssertionError("Expected " + collections + " collections for " + requests
                    + " world changes, got " + counts[1] + " for " + counts[0]);
    }

    public static void main(String[] args) {
        if (args.length > 0) {
            boolean keep = "keep".equals(args[0]), g1 = "g1".equals(args[0]);
            WorldMemory.worldChanged(new Object());
            expect(keep ? 0 : 1, keep || g1 ? 0 : 1);
            if (WorldMemory.counts()[2] != (g1 ? 1 : 0))
                throw new AssertionError("Unexpected automatic load count for " + args[0]);
            // A null world means a disconnect. The G1 entry path must not
            // swallow the first collection on unload.
            WorldMemory.worldChanged(null);
            expect(keep ? 0 : 2, keep ? 0 : 1);
            System.out.println("World entry and unload checks passed for " + args[0]);
            return;
        }
        // Both arrays go directly to G1's old regions. Only the second
        // allocation represents growth since the first world change.
        retained = new byte[32 << 20];
        WorldMemory.worldChanged();
        WorldMemory.worldChanged();
        WorldMemory.worldChanged();
        expect(3, 1);
        additional = new byte[24 << 20];
        WorldMemory.worldChanged();
        expect(4, 2);
        WorldMemory.worldChanged();
        expect(5, 2);
        System.out.println("Concurrent G1 world-change checks passed");
    }
}
