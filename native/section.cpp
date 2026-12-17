#include "terrain_Section.h"
#include <array>

namespace {
constexpr int side = terrain_Section_SIDE;
constexpr int layer = side * side;
}

// In this isolated section, every neighbor outside the section is empty.
JNIEXPORT jint JNICALL Java_terrain_Section_countFaces(JNIEnv* env, jclass, jbyteArray input) {
    std::array<jbyte, layer * side> cells;
    env->GetByteArrayRegion(input, 0, cells.size(), cells.data());
    if (env->ExceptionCheck()) return 0;

    int faces = 0;
    for (int y = 0; y < side; ++y) {
        for (int z = 0; z < side; ++z) {
            for (int x = 0; x < side; ++x) {
                const int i = y * layer + z * side + x;
                if (!cells[i]) continue;
                faces += x == 0        || !cells[i - 1];
                faces += x == side - 1 || !cells[i + 1];
                faces += z == 0        || !cells[i - side];
                faces += z == side - 1 || !cells[i + side];
                faces += y == 0        || !cells[i - layer];
                faces += y == side - 1 || !cells[i + layer];
            }
        }
    }
    return faces;
}
