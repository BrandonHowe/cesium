package terrain.vulkan;

import java.lang.reflect.Method;
import java.util.Arrays;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;

/**
 * The stock display name of an entity is a single text component. Its hover
 * event serializes an NBT description on every call, but a nameplate only uses
 * the formatted string, which is the entity name and a reset code. Any class
 * that overrides the display name, its hover event or its identifier keeps the
 * original path. The name itself is read from the entity on every call.
 */
final class Names {
    private static final boolean ENABLED = !Boolean.getBoolean("nativeterrain.noNameCache");
    private static final ClassValue<Boolean> STOCK = new ClassValue<Boolean>() {
        @Override protected Boolean computeValue(Class<?> type) { return stock(type); }
    };
    private static final Names[] slots = new Names[4096];
    private static long hits, bypasses;
    final String name, formatted;
    Labels.Label label;

    private Names(String name, String formatted) {
        this.name = name;
        this.formatted = formatted;
    }

    static boolean stock(Class<?> type) {
        if (!Entity.class.isAssignableFrom(type)) return false;
        try {
            for (Class<?> c = type; c != Entity.class; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getParameterTypes().length != 0) continue;
                    String name = m.getName();
                    // getDisplayName, getHoverEvent and getUniqueID
                    if (name.equals("func_145748_c_") || name.equals("func_174823_aP")
                            || name.equals("func_110124_au")) return false;
                }
            }
            return true;
        } catch (LinkageError | SecurityException e) {
            return false;
        }
    }

    static Names entry(EntityLivingBase entity) {
        if (!ENABLED || !STOCK.get(entity.getClass())) {
            ++bypasses;
            return null;
        }
        String name = entity.func_70005_c_();
        if (name == null) return null;
        return entry(entity, name);
    }

    static Names entry(Entity entity, String name) {
        if (!ENABLED || name == null || !STOCK.get(entity.getClass())) {
            ++bypasses;
            return null;
        }
        int index = entity.func_145782_y() & (slots.length - 1);
        Names cached = slots[index];
        // Two-way probe eliminates birthday-paradox thrashing on 500+ armor stands.
        if (cached == null || cached.name != name) {
            int alt = index ^ 1;
            Names second = slots[alt];
            if (second != null && second.name == name) {
                cached = second;
            } else {
                cached = new Names(name, name + "\u00a7r");
                if (slots[index] == null) slots[index] = cached;
                else if (second == null) slots[alt] = cached;
                else slots[index] = cached;
            }
        }
        if (Vulkan.audit()) {
            if (!cached.formatted.equals(entity.func_145748_c_().func_150254_d()))
                throw new AssertionError("Entity name diverged from the game");
            ++hits;
        }
        return cached;
    }

    static String get(EntityLivingBase entity) {
        Names cached = entry(entity);
        if (cached == null) return entity.func_145748_c_().func_150254_d();
        if (cached.label == null || !Labels.isCurrent(cached.label))
            cached.label = Labels.peek(cached.formatted);
        if (cached.label != null) Labels.prime(cached.formatted, cached.label);
        return cached.formatted;
    }

    static void clear() {
        if (Vulkan.audit() && hits != 0)
            System.out.println("[Native Terrain] verified entity names=" + hits + " dynamic=" + bypasses);
        Arrays.fill(slots, null);
        hits = bypasses = 0;
    }
}
