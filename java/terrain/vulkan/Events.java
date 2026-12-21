package terrain.vulkan;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.Arrays;
import net.minecraft.client.renderer.entity.RenderPlayer;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraftforge.client.event.RenderLivingEvent;
import net.minecraftforge.client.event.RenderPlayerEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.Event;

/**
 * Per-frame latch of Forge's RenderLivingEvent and RenderPlayerEvent listener
 * presence. Works on both plain Forge and OptiFine M5 without touching any
 * OptiFine classes, so idle entity render hooks avoid allocating and posting
 * event objects. A listener registered for any parent class of an event is
 * part of that event's own list, so one count covers the whole hierarchy.
 */
public final class Events {
    public static final int LIVING_PRE = 0;
    public static final int LIVING_POST = 1;
    public static final int SPECIALS_PRE = 2;
    public static final int SPECIALS_POST = 3;
    public static final int PLAYER_PRE = 4;
    public static final int PLAYER_POST = 5;
    private static final int COUNT = 6;
    private static final int ALL_IDLE = (1 << 4) - 1;
    private static final boolean PLAYERS = !Boolean.getBoolean("nativeterrain.noPlayerEventSkip");

    private static final Event[] PROTOTYPES = new Event[COUNT];
    private static final int BUS;
    private static final boolean READY;

    private static int idleMask;
    private static boolean latched;
    private static long skipped, posted, auditChecks, playerSkipped, playerPosted, playerSpecialsCalled;
    private static volatile MethodHandle[] playerSpecialsPost = new MethodHandle[0];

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
                PROTOTYPES[PLAYER_PRE] = new RenderPlayerEvent.Pre(null, null, 0, 0, 0, 0);
                PROTOTYPES[PLAYER_POST] = new RenderPlayerEvent.Post(null, null, 0, 0, 0, 0);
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
        boolean result = latched ? (idleMask & ALL_IDLE) == ALL_IDLE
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

    /**
     * Register a player-only callback invoked at the RenderLivingEvent.Specials.Post
     * call site without registering a broad Forge listener, so Holograms.render can
     * keep fast-pathing invisible armor stands.
     */
    public static synchronized boolean registerPlayerSpecialsPost(Object target, String methodName) {
        if (target == null || methodName == null || methodName.isEmpty()) return false;
        try {
            MethodType type = MethodType.methodType(void.class, EntityPlayer.class,
                    double.class, double.class, double.class);
            MethodHandle handle = MethodHandles.publicLookup()
                    .findVirtual(target.getClass(), methodName, type)
                    .bindTo(target);
            MethodHandle[] current = playerSpecialsPost;
            MethodHandle[] next = Arrays.copyOf(current, current.length + 1);
            next[current.length] = handle;
            playerSpecialsPost = next;
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    static synchronized void clearPlayerSpecialsPostForTest() {
        playerSpecialsPost = new MethodHandle[0];
    }

    static void invokePlayerSpecialsPostForTest(EntityPlayer player, double x, double y, double z) {
        MethodHandle[] hooks = playerSpecialsPost;
        for (int i = 0; i < hooks.length; ++i) {
            try {
                hooks[i].invokeExact(player, x, y, z);
            } catch (Throwable t) {
                if (t instanceof RuntimeException) throw (RuntimeException) t;
                if (t instanceof Error) throw (Error) t;
                throw new RuntimeException(t);
            }
        }
    }

    static void firePlayerSpecialsPost(Object entity, double x, double y, double z) {
        MethodHandle[] hooks = playerSpecialsPost;
        if (hooks.length == 0 || !(entity instanceof EntityPlayer)) return;
        EntityPlayer player = (EntityPlayer) entity;
        for (int i = 0; i < hooks.length; ++i) {
            try {
                hooks[i].invokeExact(player, x, y, z);
                ++playerSpecialsCalled;
            } catch (Throwable t) {
                if (t instanceof RuntimeException) throw (RuntimeException) t;
                if (t instanceof Error) throw (Error) t;
                throw new RuntimeException(t);
            }
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static boolean postSpecialsPost(EntityLivingBase entity, RendererLivingEntity renderer,
                                           double x, double y, double z) {
        boolean result;
        if (idle(SPECIALS_POST)) {
            ++skipped;
            result = false;
        } else {
            ++posted;
            result = MinecraftForge.EVENT_BUS.post(new RenderLivingEvent.Specials.Post(entity, renderer, x, y, z));
        }
        firePlayerSpecialsPost(entity, x, y, z);
        return result;
    }

    /**
     * RenderPlayer.doRender posts one event before and one after every player.
     * With no listener the post only allocates the event and walks an empty
     * list, and an event nobody received cannot have been canceled.
     */
    public static boolean postPlayerPre(EntityPlayer player, RenderPlayer renderer, float partialTicks,
                                        double x, double y, double z) {
        if (PLAYERS && Vulkan.active() && idle(PLAYER_PRE)) {
            ++playerSkipped;
            return false;
        }
        ++playerPosted;
        return MinecraftForge.EVENT_BUS.post(new RenderPlayerEvent.Pre(player, renderer, partialTicks, x, y, z));
    }

    public static boolean postPlayerPost(EntityPlayer player, RenderPlayer renderer, float partialTicks,
                                         double x, double y, double z) {
        if (PLAYERS && Vulkan.active() && idle(PLAYER_POST)) {
            ++playerSkipped;
            return false;
        }
        ++playerPosted;
        return MinecraftForge.EVENT_BUS.post(new RenderPlayerEvent.Post(player, renderer, partialTicks, x, y, z));
    }

    static long playerSkipped() { return playerSkipped; }

    static void report() {
        if (skipped + posted + auditChecks + playerSkipped + playerPosted + playerSpecialsCalled != 0)
            System.out.println("[Native Terrain] Forge events idle=" + skipped + " posted=" + posted
                    + " player idle=" + playerSkipped + " posted=" + playerPosted
                    + (playerSpecialsCalled != 0 ? " playerSpecials=" + playerSpecialsCalled : "")
                    + (auditChecks != 0 ? " audited=" + auditChecks : ""));
        skipped = posted = auditChecks = playerSkipped = playerPosted = playerSpecialsCalled = 0;
    }
}
