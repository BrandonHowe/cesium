package terrain.vulkan;

import java.util.Arrays;
import java.util.Locale;

/** String.format is called once per armor layer, before Forge resolves a texture override. */
final class ArmorNames {
    // Only used by the client thread. The outer format call builds an
    // optional suffix with another format, and overrides may reenter.
    private static final Object[][] scratch = {null, new Object[1], null, new Object[3], new Object[4]};
    private static int busy;

    static Object[] arguments(int size) {
        if (size <= 0 || size >= scratch.length || scratch[size] == null || (busy & (1 << size)) != 0)
            return new Object[size];
        busy |= 1 << size;
        return scratch[size];
    }

    static String consume(String pattern, Object[] args) {
        try {
            return format(pattern, args);
        } finally {
            if (args != null && args.length < scratch.length && args == scratch[args.length]) {
                Arrays.fill(args, null);
                busy &= ~(1 << args.length);
            }
        }
    }

    private static final ArmorNames[] recent = new ArmorNames[128];
    private final String format;
    private final Locale locale;
    private final Object[] args;
    private final String value;

    private ArmorNames(String format, Locale locale, Object[] args) {
        this.format = format;
        this.locale = locale;
        this.args = args.clone();
        value = String.format(locale, format, args);
    }

    static String format(String format, Object[] args) {
        // The Forge and vanilla paths use only immutable, short arguments.
        if (args == null || args.length > 4) return String.format(format, args);
        for (Object arg : args) {
            if (arg != null && !(arg instanceof Integer) && !(arg instanceof String)) return String.format(format, args);
        }
        Locale locale = Locale.getDefault(Locale.Category.FORMAT);
        int hash = format.hashCode() * 31 + Arrays.hashCode(args);
        int slot = (hash ^ hash >>> 16) & (recent.length - 1);
        ArmorNames entry = recent[slot];
        if (entry == null || !entry.format.equals(format) || entry.locale != locale || !Arrays.equals(entry.args, args))
            entry = recent[slot] = new ArmorNames(format, locale, args);
        return entry.value;
    }
}
