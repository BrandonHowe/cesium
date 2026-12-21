#pragma once

#include <algorithm>
#include <array>
#include <cstdint>
#include <cstring>

namespace terrain {

// The game accounts for 28-byte vertices. Budget about a quarter of a
// discrete GPU's local heap at the actual stride, clamped to 384..2048 MiB
// logical. Storage is allocated lazily in 64 MiB slabs, so lower render
// distances still only commit the slabs they actually use.
inline uint32_t terrainBudgetMiB(uint64_t localBytes, uint32_t stride) {
    const uint64_t logical = (localBytes >> 20) * 28 / (4 * stride);
    return uint32_t(std::clamp<uint64_t>(logical, 384, 2048));
}

inline uint64_t terrainStorageBytes(uint64_t logical, uint32_t stride) {
    return (logical / 112ull) * uint64_t(4u * stride);
}

// A vertex is four 16-bit dictionary indices (position and packed light), a
// literal RGBA and two texture-coordinate indices. Keep the actual float and
// light bits, including signed zero and interpolation at atlas boundaries.
// Codes are append-only until all pages and their in-flight draws have
// retired. Saturated tables use the original section VBO.
struct Vocabulary {
    static constexpr uint32_t CAPACITY = 65536, MASK = 2 * CAPACITY - 1;
    std::array<uint32_t, MASK + 1> indices{};
    uint32_t values[CAPACITY]{};
    uint32_t count{};

    void clear() {
        indices.fill(0);
        count = 0;
    }

    bool index(uint32_t value, uint8_t *mapped, uint16_t &code) {
        uint32_t h = value ^ (value >> 16);
        h *= 0x9e3779b1u;
        h = (h ^ (h >> 16)) & MASK;
        while (indices[h]) {
            uint32_t i = indices[h] - 1;
            if (values[i] == value) {
                code = uint16_t(i);
                return true;
            }
            h = (h + 1) & MASK;
        }
        if (count >= CAPACITY) return false;
        code = uint16_t(count);
        values[count] = value;
        std::memcpy(mapped + 4 * count, &value, 4);
        indices[h] = ++count;
        return true;
    }

    bool encode(uint8_t *out, const uint8_t *in, int vertices, uint8_t *mapped) {
        for (int i = 0; i < vertices; ++i, out += 16, in += 28) {
            uint32_t raw[7];
            uint16_t codes[8];
            std::memcpy(raw, in, sizeof(raw));
            std::memcpy(codes + 4, raw + 3, 4);
            if (!index(raw[0], mapped, codes[0]) || !index(raw[1], mapped, codes[1]) ||
                !index(raw[2], mapped, codes[2]) || !index(raw[6], mapped, codes[3]) ||
                !index(raw[4], mapped, codes[6]) || !index(raw[5], mapped, codes[7])) return false;
            std::memcpy(out, codes, sizeof(codes));
        }
        return true;
    }
};
} // namespace terrain
