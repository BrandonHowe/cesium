package org.apache.logging.log4j.core.helpers;

/** Forge 2318 still imports the old package. Used only on the isolated test class path. */
public final class Integers {
    private Integers() {}

    public static int parseInt(String text, int defaultValue) {
        return org.apache.logging.log4j.core.util.Integers.parseInt(text, defaultValue);
    }

    public static int parseInt(String text) {
        return org.apache.logging.log4j.core.util.Integers.parseInt(text);
    }
}
