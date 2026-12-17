package terrain;

import java.util.Objects;

public final class Section {
    public static final int SIDE = 16;

    static {
        System.loadLibrary("terrain");
    }

    private Section() {}

    /** One byte per voxel, X fastest, then Z, then Y. Zero is empty. */
    public static int exposedFaces(byte[] cells) {
        Objects.requireNonNull(cells, "cells");
        if (cells.length != SIDE * SIDE * SIDE) {
            throw new IllegalArgumentException("Expected a 16 x 16 x 16 section");
        }
        return countFaces(cells);
    }

    private static native int countFaces(byte[] cells);
}
