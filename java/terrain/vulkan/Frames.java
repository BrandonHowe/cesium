package terrain.vulkan;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.item.ItemStack;
import net.minecraft.world.World;
import net.minecraftforge.client.event.RenderItemInFrameEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.AttachCapabilitiesEvent;
import net.minecraftforge.event.entity.EntityEvent;
import net.minecraftforge.fml.common.eventhandler.Event;

/**
 * RenderItemFrame builds a new EntityItem around the framed stack for every
 * item frame in every frame, and reads only the stack back out of it. The
 * entity brings a DataWatcher, its maps and locks, a bounding box, a Random
 * and two Forge events with it. One holder per world carries the stack
 * instead. The first holder of a world is built exactly as the game builds
 * it. Any listener that could observe the construction or run code while the
 * holder is in use keeps the original allocation.
 */
public final class Frames {
    private static final boolean ENABLED = !Boolean.getBoolean("nativeterrain.noFrameHolder");
    private static final Event[] PROBES = new Event[3];
    private static final int BUS;
    private static final boolean READY;

    private static EntityItem holder;
    private static long reused, built, auditChecks;

    static {
        int bus = -1;
        boolean ready = false;
        if (ENABLED) {
            try {
                Field id = MinecraftForge.EVENT_BUS.getClass().getDeclaredField("busID");
                id.setAccessible(true);
                bus = id.getInt(MinecraftForge.EVENT_BUS);
                PROBES[0] = new EntityEvent.EntityConstructing(null);
                PROBES[1] = new AttachCapabilitiesEvent.Entity(null);
                PROBES[2] = probe(RenderItemInFrameEvent.class);
                for (Event event : PROBES) event.getListenerList().getListeners(bus);
                ready = true;
            } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
                ready = false;
            }
        }
        BUS = bus;
        READY = ready;
    }

    private Frames() {}

    // The event's own constructor reads the frame it is given. Forge's event
    // bus builds its instances through the constructor without arguments,
    // which every event class that owns a listener list has. A class without
    // one shares the list of the nearest parent that does.
    private static Event probe(Class<?> type) throws ReflectiveOperationException {
        for (Class<?> at = type; at != null && Event.class.isAssignableFrom(at); at = at.getSuperclass()) {
            Constructor<?> plain;
            try {
                plain = at.getDeclaredConstructor();
            } catch (NoSuchMethodException e) {
                continue;
            }
            plain.setAccessible(true);
            return (Event) plain.newInstance();
        }
        throw new NoSuchMethodException(type.getName());
    }

    /** True when no listener can see an item entity being built or an item frame being drawn. */
    static boolean quiet() {
        if (!READY) return false;
        for (Event event : PROBES)
            if (event.getListenerList().getListeners(BUS).length != 0) return false;
        return true;
    }

    /** Takes the place of {@code new EntityItem(world, x, y, z, stack)} in RenderItemFrame.func_82402_b. */
    public static EntityItem holder(World world, double x, double y, double z, ItemStack stack) {
        if (!ENABLED || stack == null || x != 0 || y != 0 || z != 0 || !Vulkan.active() || !quiet()) {
            ++built;
            return new EntityItem(world, x, y, z, stack);
        }
        EntityItem item = holder;
        if (item == null || item.field_70170_p != world) {
            ++built;
            return holder = new EntityItem(world, x, y, z, stack);
        }
        item.func_92058_a(stack);
        if (Vulkan.audit()) {
            EntityItem fresh = new EntityItem(world, x, y, z, stack);
            if (item.func_92059_d() != stack || fresh.func_92059_d() != stack
                    || item.getClass() != fresh.getClass() || item.field_70170_p != fresh.field_70170_p
                    || item.field_70165_t != fresh.field_70165_t || item.field_70163_u != fresh.field_70163_u
                    || item.field_70161_v != fresh.field_70161_v)
                throw new AssertionError("Item frame holder differs from a new item entity");
            ++auditChecks;
        }
        ++reused;
        return item;
    }

    static long reused() { return reused; }
    static long built() { return built; }

    static void clear() {
        holder = null;
    }

    static void report() {
        if (reused + built + auditChecks != 0)
            System.out.println("[Native Terrain] item frame holders reused=" + reused + " built=" + built
                    + (auditChecks != 0 ? " audited=" + auditChecks : ""));
        reused = built = auditChecks = 0;
    }
}
