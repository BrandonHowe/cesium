package terrain.vulkan;

import java.lang.reflect.Field;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraftforge.client.event.RenderLivingEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.Event;

/**
 * Per-frame latch of Forge's RenderLivingEvent listener presence. Works on
 * both plain Forge and OptiFine M5 without touching any OptiFine classes, so
 * idle entity render hooks avoid allocating and posting event objects.
 */
public final class Events {
    public static final int LIVING_PRE = 0;
    public static final int LIVING_POST = 1;
    public static final int SPECIALS_PRE = 2;
    public static final int SPECIALS_POST = 3;
    private static final int COUNT = 4;
    private static final int ALL_IDLE = (1 << COUNT) - 1;

    private static final Event[] PROTOTYPES = new Event[COUNT];
    private static final int BUS;
    private static final boolean READY;

    private static int idleMask;
    private static boolean latched;
    private static long skipped, posted, auditChecks;

    static {
        int bus = -1;
        boolean ready = false;
        if (!Boolean.getBoolean("nativeterrain.noEventSkip")) {
            try {
                Field id = MinecraftForge.EVENT_BUS.getClass().getDeclaredField("busID");
                id.setAccessible(true);
                bus = id.getInt(MinecraftForge.EVENT_BUS);
                PROTOTYPES[LIVING_PRE] = new RenderLivingEvent.Pre<EntityLivingBase>(null, null, 0, 0, 0);
                PROTOTYPES[LIVING_POST] = new RenderLivingEvent.Post<EntityLivingBase>(null, null, 0, 0, 0);
                PROTOTYPES[SPECIALS_PRE] = new RenderLivingEvent.Specials.Pre<EntityLivingBase>(null, null, 0, 0, 0);
                PROTOTYPES[SPECIALS_POST] = new RenderLivingEvent.Specials.Post<EntityLivingBase>(null, null, 0, 0, 0);
                for (Event event : PROTOTYPES) event.getListenerList().getListeners(bus);
                ready = true;
            } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
                ready = false;
            }
        }
        BUS = bus;
        READY = ready;
    }

    private Events() {}

    private static boolean liveIdle(int kind) {
        return PROTOTYPES[kind].getListenerList().getListeners(BUS).length == 0;
    }

    /** Latch listener counts once per frame, rebuilding any dirty ListenerLists. */
    public static void beginFrame() {
        if (!READY) return;
        int mask = 0;
        for (int i = 0; i < COUNT; ++i) {
            if (liveIdle(i)) mask |= 1 << i;
        }
        idleMask = mask;
        latched = true;
    }

    static void resetLatch() {
        latched = false;
        idleMask = 0;
    }

    /** True when the given RenderLivingEvent kind has zero listeners on the Forge bus. */
    public static boolean idle(int kind) {
        if (!READY || kind < 0 || kind >= COUNT) return false;
        boolean result = latched ? (idleMask & (1 << kind)) != 0 : liveIdle(kind);
        if (Vulkan.audit()) {
            boolean live = liveIdle(kind);
            if (result != live)
                throw new AssertionError("Event listener latch diverged for kind " + kind
                        + " (latched=" + result + ", live=" + live + ")");
            ++auditChecks;
        }
        return result;
    }

    /** True when all four RenderLivingEvent listener lists have zero listeners. */
    public static boolean allLivingIdle() {
        if (!READY) return false;
        boolean result = latched ? idleMask == ALL_IDLE
                : (liveIdle(0) && liveIdle(1) && liveIdle(2) && liveIdle(3));
        if (Vulkan.audit()) {
            boolean live = liveIdle(0) && liveIdle(1) && liveIdle(2) && liveIdle(3);
            if (result != live)
                throw new AssertionError("All-living event latch diverged (latched=" + result + ", live=" + live + ")");
            ++auditChecks;
        }
        return result;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static boolean postLivingPre(EntityLivingBase entity, RendererLivingEntity renderer,
                                        double x, double y, double z) {
        if (idle(LIVING_PRE)) {
            ++skipped;
            return false;
        }
        ++posted;
        return MinecraftForge.EVENT_BUS.post(new RenderLivingEvent.Pre(entity, renderer, x, y, z));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static boolean postLivingPost(EntityLivingBase entity, RendererLivingEntity renderer,
                                         double x, double y, double z) {
        if (idle(LIVING_POST)) {
            ++skipped;
            return false;
        }
        ++posted;
        return MinecraftForge.EVENT_BUS.post(new RenderLivingEvent.Post(entity, renderer, x, y, z));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static boolean postSpecialsPre(EntityLivingBase entity, RendererLivingEntity renderer,
                                          double x, double y, double z) {
        if (idle(SPECIALS_PRE)) {
            ++skipped;
            return false;
        }
        ++posted;
        return MinecraftForge.EVENT_BUS.post(new RenderLivingEvent.Specials.Pre(entity, renderer, x, y, z));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static boolean postSpecialsPost(EntityLivingBase entity, RendererLivingEntity renderer,
                                           double x, double y, double z) {
        if (idle(SPECIALS_POST)) {
            ++skipped;
            return false;
        }
        ++posted;
        return MinecraftForge.EVENT_BUS.post(new RenderLivingEvent.Specials.Post(entity, renderer, x, y, z));
    }

    static void report() {
        if (skipped + posted + auditChecks != 0)
            System.out.println("[Native Terrain] Forge events idle=" + skipped + " posted=" + posted
                    + (auditChecks != 0 ? " audited=" + auditChecks : ""));
        skipped = posted = auditChecks = 0;
    }
}
