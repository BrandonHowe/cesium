#pragma once

#include <algorithm>
#include <array>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <string>

namespace terrain {
struct Timings {
    // Samples for the overlay come from frames whose ordinary reuse fence
    // is already signaled. Never wait on a query solely to display timings.
    static constexpr size_t SIZE = 256, MARKERS = 7, QUERIES = 3 + MARKERS;
    unsigned bits{};
    size_t next{}, count{};
    std::array<std::array<double, SIZE>, MARKERS + 1> stages{};
    std::array<double, SIZE> render{}, copy{}, fence{}, surface{};

    static uint64_t now() {
        using namespace std::chrono;
        return duration_cast<nanoseconds>(steady_clock::now().time_since_epoch()).count();
    }

    void add(const uint64_t *stamps, double period, uint64_t wait, uint64_t swap,
             const uint8_t *markers, unsigned n) {
        uint64_t mask = UINT64_MAX >> (64 - bits);
        uint64_t prev = stamps[0];
        for (auto &stage : stages) stage[next] = 0;
        for (unsigned i = 0; i < n; ++i) {
            stages[markers[i] - 1][next] = ((stamps[3 + i] - prev) & mask) * period;
            prev = stamps[3 + i];
        }
        stages.back()[next] = ((stamps[1] - prev) & mask) * period;
        render[next] = ((stamps[1] - stamps[0]) & mask) * period;
        copy[next] = ((stamps[2] - stamps[1]) & mask) * period;
        fence[next] = wait;
        surface[next] = swap;
        next = (next + 1) % SIZE;
        count = std::min(count + 1, SIZE);
    }

    double median(std::array<double, SIZE> values) const {
        size_t index = (count - 1) / 2;
        std::nth_element(values.begin(), values.begin() + index, values.begin() + count);
        return values[index] / 1000000.;
    }

    std::string breakdown() const {
        if (!count) return "";
        char line[256]{};
        std::snprintf(line, sizeof(line),
                "ms sky=%.3f solid=%.3f mip=%.3f cutout=%.3f entities=%.3f translucent=%.3f hand=%.3f hud=%.3f",
                median(stages[0]), median(stages[1]), median(stages[2]), median(stages[3]),
                median(stages[4]), median(stages[5]), median(stages[6]), median(stages[7]));
        return line;
    }

    std::string description() const {
        if (!bits) return "GPU timing unavailable";
        if (!count) return "Sampling GPU times";
        char line[160]{};
        std::snprintf(line, sizeof(line),
                "p50 (%zu) GPU %.3f + copy %.3f ms / CPU fence %.3f + swap %.3f ms",
                count, median(render), median(copy), median(fence), median(surface));
        return line;
    }
};
} // namespace terrain
