package terrain.client;

import java.util.Collection;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Only the empty-to-occupied transition can invalidate a known empty cell.
 * The collection is shared by Minecraft's client and integrated server, so
 * do not access any renderer or world objects from this notification.
 */
public final class SectionOccupancy {
    private static final AtomicLong epoch = new AtomicLong();

    private SectionOccupancy() {}

    public static void added(Collection<?> entities) {
        if (entities.size() == 1) epoch.incrementAndGet();
    }

    // Zero keeps the ordinary live map checks until the hook has actually run.
    static long epoch() { return epoch.get(); }
}
