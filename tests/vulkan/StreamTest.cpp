#include "stream.hpp"
#include <cassert>
#include <cstdio>

int main() {
    terrain::StreamPolicy policy;
    auto window = [&](unsigned stalls, size_t bytes) {
        for (unsigned i = 0; i < 64; ++i)
            policy.update(i < stalls ? 50000 : 1500, bytes);
    };
    constexpr size_t busy = 900u << 10, small = 64u << 10;
    window(0, busy);
    assert(!policy.cached);
    policy.enabled = true;
    window(0, small);
    assert(!policy.cached);
    for (int i = 0; i < 63; ++i) policy.update(1500, busy);
    assert(!policy.cached);
    policy.update(1500, busy);
    assert(policy.cached);
    window(7, busy);
    assert(policy.cached);
    window(25, busy);
    assert(policy.cached);
    window(29, busy);
    assert(!policy.cached);
    window(8, busy);
    assert(!policy.cached);
    window(0, busy);
    assert(policy.cached);
    window(0, small);
    assert(!policy.cached);
    std::puts("PASS stream switch, hysteresis, light load and disabled mode");
}
