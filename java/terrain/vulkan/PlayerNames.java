package terrain.vulkan;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import java.util.Collection;
import net.minecraft.client.entity.EntityOtherPlayerMP;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.scoreboard.ScorePlayerTeam;
import net.minecraft.scoreboard.Team;

/**
 * A nameplate only uses the formatted string. Building the chat component also
 * builds a click action and serializes an NBT hover event on every invocation.
 * Keep the original result while all inputs to the formatted text are stable.
 * Never cache an entity, world, team or chat component.
 */
final class PlayerNames {
    private static final boolean ENABLED = !Boolean.getBoolean("nativeterrain.noNameCache");
    private static final PlayerNames[] slots = new PlayerNames[1024];
    // These accessors exist on Forge's patched EntityPlayer, not the compile-time SRG jar.
    private static final MethodHandle DISPLAY = accessor("getDisplayNameString", String.class);
    private static final MethodHandle BEFORE = accessor("getPrefixes", Collection.class);
    private static final MethodHandle AFTER = accessor("getSuffixes", Collection.class);
    private static long hits, bypasses;
    final String display, prefix, suffix, formatted;
    Labels.Label label;

    private PlayerNames(String display, String prefix, String suffix, String formatted) {
        this.display = display;
        this.prefix = prefix;
        this.suffix = suffix;
        this.formatted = formatted;
    }

    private static MethodHandle accessor(String name, Class<?> result) {
        try {
            return MethodHandles.publicLookup().findVirtual(EntityPlayer.class, name, MethodType.methodType(result));
        } catch (ReflectiveOperationException | SecurityException e) {
            return null;
        }
    }

    private static String original(EntityLivingBase entity) {
        return entity.func_145748_c_().func_150254_d();
    }

    static String get(EntityLivingBase entity) {
        if (!ENABLED || entity.getClass() != EntityOtherPlayerMP.class
                || DISPLAY == null || BEFORE == null || AFTER == null) return original(entity);
        EntityPlayer player = (EntityPlayer) entity;
        String name;
        Collection<?> before, after;
        try {
            name = (String) DISPLAY.invokeExact(player);
            before = (Collection<?>) BEFORE.invokeExact(player);
            after = (Collection<?>) AFTER.invokeExact(player);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable failure) {
            throw new IllegalStateException("Cannot read Forge display name", failure);
        }
        // Arbitrary component trees are mutable. A team subclass can also
        // supply its own formatting, so leave both cases to the game.
        Team team = player.func_96124_cp();
        if (!before.isEmpty() || !after.isEmpty() || (team != null && team.getClass() != ScorePlayerTeam.class)) {
            ++bypasses;
            return original(entity);
        }
        ScorePlayerTeam standard = (ScorePlayerTeam) team;
        String prefix = standard == null ? "" : standard.func_96668_e();
        String suffix = standard == null ? "" : standard.func_96663_f();
        int index = player.func_145782_y() & (slots.length - 1);
        PlayerNames cached = slots[index];
        // Strings are immutable. A slot collision or replacement with an equal
        // new string just recomputes the value in the original renderer.
        if (cached == null || cached.display != name || cached.prefix != prefix || cached.suffix != suffix) {
            cached = new PlayerNames(name, prefix, suffix, original(entity));
            slots[index] = cached;
        } else {
            ++hits;
            if (Vulkan.audit() && !cached.formatted.equals(original(entity)))
                throw new AssertionError("Player name diverged from Forge");
        }
        if (cached.label == null || !Labels.isCurrent(cached.label))
            cached.label = Labels.peek(cached.formatted);
        if (cached.label != null) Labels.prime(cached.formatted, cached.label);
        return cached.formatted;
    }

    static void clear() {
        if (Vulkan.audit() && hits != 0)
            System.out.println("[Native Terrain] verified formatted names=" + hits + " dynamic=" + bypasses);
        Arrays.fill(slots, null);
        hits = bypasses = 0;
    }
}
