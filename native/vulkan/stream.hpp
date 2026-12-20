#pragma once

#include <cstddef>
#include <cstdint>

namespace terrain {
// Large groups of small mapped writes are cheaper in cached host RAM.
// Pay for GPU reads across the bus only when the CPU routinely finds
// its next frame already free. Evaluate windows with hysteresis to avoid
// oscillating between memory types as a single chunk is rebuilt.
struct StreamPolicy {
    bool enabled{}, cached{};
    unsigned frames{}, busy{};

    void update(uint64_t waitNanoseconds, size_t uploaded) {
        if (!enabled) return;
        if (waitNanoseconds > 12000 || uploaded < (256u << 10)) ++busy;
        if (++frames == 64) {
            if (busy < 8) cached = true;
            else if (busy > 28) cached = false;
            frames = busy = 0;
        }
    }
};
} // namespace terrain
