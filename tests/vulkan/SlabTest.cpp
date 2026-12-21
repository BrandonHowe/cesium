#include "packing.hpp"
#include "slab.hpp"
#include <cassert>
#include <cstdio>
#include <random>
#include <set>
#include <unordered_map>
#include <vector>

namespace {
struct FakeBuf {
    uint64_t id{};
    uint32_t bytes{};
};

void testBasicAndNearBudget() {
    using terrain::SlabPool;
    using terrain::terrainStorageBytes;

    SlabPool<FakeBuf> pool;
    uint64_t nextId = 1;
    std::set<uint64_t> liveHandles;
    auto create = [&](uint32_t bytes, FakeBuf &out) {
        out = {nextId++, bytes};
        assert(liveHandles.insert(out.id).second);
        return true;
    };
    auto retire = [&](FakeBuf old) {
        assert(liveHandles.erase(old.id) == 1);
    };

    // 256 MiB logical at stride 16 = 146.28 MiB packed -> two 64 MiB slabs + one ~18.28 MiB slab.
    const uint64_t budget = terrainStorageBytes(256ull << 20, 16);
    const uint32_t slabSize = 64u << 20;
    const uint32_t page4M = 4u << 20;

    std::vector<terrain::SlabAllocation> allocs;
    for (int i = 0; i < 36; ++i) {
        auto a = pool.allocate(page4M, 64, slabSize, budget, create);
        assert(a.valid());
        allocs.push_back(a);
    }
    // 36 * 4 MiB = 144 MiB: 16 in slab 0, 16 in slab 1, 4 in slab 2 (18.28 MiB).
    assert(pool.liveSlabs() == 3);
    assert(pool.slab(0).capacity == slabSize);
    assert(pool.slab(1).capacity == slabSize);
    assert(pool.slab(2).capacity < slabSize && pool.slab(2).capacity >= 4 * page4M);
    assert(pool.totalBytes() <= budget);

    // 37th 4 MiB page exceeds remaining ~2.28 MiB -> cleanly fails without crashing.
    auto over = pool.allocate(page4M, 64, slabSize, budget, create);
    assert(!over.valid());

    // Freeing a middle page in slab 0 creates a reusable 4 MiB hole.
    auto victim = allocs[5];
    assert(victim.slab == 0);
    assert(!pool.release(victim.slab, victim.offset, victim.bytes, retire));
    auto reused = pool.allocate(page4M, 64, slabSize, budget, create);
    assert(reused.valid() && reused.slab == 0 && reused.offset == victim.offset);
    allocs[5] = reused;

    // Coalescing: free two adjacent 4 MiB pages and allocate an 8 MiB page in their combined hole.
    assert(!pool.release(allocs[2].slab, allocs[2].offset, allocs[2].bytes, retire));
    assert(!pool.release(allocs[3].slab, allocs[3].offset, allocs[3].bytes, retire));
    auto merged = pool.allocate(2 * page4M, 64, slabSize, budget, create);
    assert(merged.valid() && merged.slab == 0 && merged.offset == allocs[2].offset);

    // Release everything in slab 1 -> slab 1 retires immediately!
    for (int i = 16; i < 32; ++i) {
        bool freed = pool.release(allocs[i].slab, allocs[i].offset, allocs[i].bytes, retire);
        assert(freed == (i == 31));
    }
    assert(pool.liveSlabs() == 2);
    assert(liveHandles.size() == 2);
    assert(!pool.slab(1).alive());

    // Next slab allocation reuses dead slot 1 with a strictly higher generation.
    uint64_t prevRev = pool.revision();
    auto fresh = pool.allocate(page4M, 64, slabSize, budget, create);
    assert(fresh.valid() && fresh.slab == 1);
    assert(pool.slab(1).generation >= prevRev);

    pool.clear(retire);
    assert(pool.empty() && liveHandles.empty() && pool.totalBytes() == 0 && pool.liveBytes() == 0);
}

void testOomRecovery() {
    using terrain::SlabPool;

    SlabPool<FakeBuf> pool;
    uint64_t nextId = 1;
    bool failAlloc = false;
    std::set<uint64_t> liveHandles;
    auto create = [&](uint32_t bytes, FakeBuf &out) {
        if (failAlloc) return false;
        out = {nextId++, bytes};
        liveHandles.insert(out.id);
        return true;
    };
    auto retire = [&](FakeBuf old) {
        assert(liveHandles.erase(old.id) == 1);
    };

    const uint64_t budget = 512ull << 20;
    const uint32_t slabSize = 64u << 20;
    const uint32_t page16M = 16u << 20;

    // Fill slab 0 (4 x 16 MiB).
    std::vector<terrain::SlabAllocation> slab0;
    for (int i = 0; i < 4; ++i) {
        auto a = pool.allocate(page16M, 64, slabSize, budget, create);
        assert(a.valid() && a.slab == 0);
        slab0.push_back(a);
    }

    // Trigger OOM on slab 1.
    failAlloc = true;
    auto failed = pool.allocate(page16M, 64, slabSize, budget, create);
    assert(!failed.valid() && pool.growthFailed());
    assert(pool.liveSlabs() == 1);

    // Existing holes in slab 0 MUST still be reusable while growthFailed is true.
    assert(!pool.release(slab0[1].slab, slab0[1].offset, slab0[1].bytes, retire));
    assert(pool.growthFailed());
    auto reused = pool.allocate(page16M, 64, slabSize, budget, create);
    assert(reused.valid() && reused.slab == 0 && reused.offset == slab0[1].offset);
    slab0[1] = reused;

    // Free all pages of slab 0 -> retires slab 0 and resets growthFailed!
    for (int i = 0; i < 4; ++i) {
        bool freed = pool.release(slab0[i].slab, slab0[i].offset, slab0[i].bytes, retire);
        assert(freed == (i == 3));
    }
    assert(!pool.growthFailed() && pool.empty() && liveHandles.empty());

    // Future allocation succeeds again once VRAM is available!
    failAlloc = false;
    auto recovered = pool.allocate(page16M, 64, slabSize, budget, create);
    assert(recovered.valid() && pool.liveSlabs() == 1);
    pool.clear(retire);
    assert(liveHandles.empty());
}

void testUnpackedStrideAndChurn() {
    using terrain::SlabPool;
    using terrain::terrainStorageBytes;

    // Test both packed (stride 16, quad 64) and unpacked (stride 28, quad 112) at 2048 MiB logical budget.
    for (uint32_t stride : {16u, 28u}) {
        const uint32_t quad = 4u * stride;
        const uint64_t budget = terrainStorageBytes(2048ull << 20, stride);
        const uint32_t slabSize = 64u << 20;

        SlabPool<FakeBuf> pool;
        uint64_t nextId = 1;
        std::set<uint64_t> liveHandles;
        auto create = [&](uint32_t bytes, FakeBuf &out) {
            assert(bytes % quad == 0);
            out = {nextId++, bytes};
            assert(liveHandles.insert(out.id).second);
            return true;
        };
        auto retire = [&](FakeBuf old) {
            assert(liveHandles.erase(old.id) == 1);
        };

        std::mt19937 rng(42 + stride);
        std::unordered_map<int, terrain::SlabAllocation> live;
        std::vector<int> ids;
        int nextPageId = 1;
        const uint32_t quadCounts[] = {2048, 4096, 8192, 16384, 32768, 65536};

        for (int step = 0; step < 4000; ++step) {
            if (!ids.empty() && (step > 2500 || rng() % 3 == 0)) {
                size_t pick = rng() % ids.size();
                int id = ids[pick];
                ids[pick] = ids.back();
                ids.pop_back();
                auto a = live.at(id);
                live.erase(id);
                pool.release(a.slab, a.offset, a.bytes, retire);
            } else {
                uint32_t bytes = quadCounts[rng() % 6] * quad;
                auto a = pool.allocate(bytes, quad, slabSize, budget, create);
                if (a.valid()) {
                    assert(a.offset % quad == 0);
                    assert(a.offset + a.bytes <= pool.slab(a.slab).capacity);
                    // Verify no overlap with any existing allocation in the same slab.
                    for (const auto &[otherId, other] : live) {
                        (void)otherId;
                        if (other.slab == a.slab) {
                            assert(a.offset + a.bytes <= other.offset || other.offset + other.bytes <= a.offset);
                        }
                    }
                    int id = nextPageId++;
                    live.emplace(id, a);
                    ids.push_back(id);
                }
            }
            assert(pool.totalBytes() <= budget);
            assert(pool.liveSlabs() == liveHandles.size());
        }

        for (int id : ids) {
            auto a = live.at(id);
            pool.release(a.slab, a.offset, a.bytes, retire);
        }
        assert(pool.empty() && liveHandles.empty());
        assert(pool.totalBytes() == 0 && pool.liveBytes() == 0);
        assert(pool.slabAllocs() == pool.slabFrees());
    }
}

void testFallbackPoolDeferredRelease() {
    using terrain::SlabPool;

    SlabPool<FakeBuf> pool;
    uint64_t nextId = 1;
    std::set<uint64_t> liveHandles;
    auto create = [&](uint32_t bytes, FakeBuf &out) {
        out = {nextId++, bytes};
        liveHandles.insert(out.id);
        return true;
    };
    auto retire = [&](FakeBuf old) {
        assert(liveHandles.erase(old.id) == 1);
    };

    const uint32_t unit = 128; // 4 * sizeof(Vertex)
    const uint32_t slabSize = 16u << 20;
    const uint64_t maxBytes = 1024ull << 20;

    // Simulate 2-frame deferred garbage queue (FRAMES = 2) with 1,000 uncached fallback sections.
    std::vector<terrain::SlabAllocation> garbage[2];
    std::vector<terrain::SlabAllocation> active;
    std::mt19937 rng(999);
    for (int frame = 0; frame < 60; ++frame) {
        int slot = frame & 1;
        for (auto a : garbage[slot]) pool.release(a.slab, a.offset, a.bytes, retire);
        garbage[slot].clear();

        for (int i = 0; i < 40; ++i) {
            uint32_t quads = 1 + (rng() % 2048);
            auto a = pool.allocate(quads * unit, unit, slabSize, maxBytes, create);
            assert(a.valid());
            active.push_back(a);
        }
        for (int i = 0; i < 30 && !active.empty(); ++i) {
            size_t idx = rng() % active.size();
            garbage[slot].push_back(active[idx]);
            active[idx] = active.back();
            active.pop_back();
        }
    }
    for (auto &g : garbage) {
        for (auto a : g) pool.release(a.slab, a.offset, a.bytes, retire);
        g.clear();
    }
    for (auto a : active) pool.release(a.slab, a.offset, a.bytes, retire);
    assert(pool.empty() && liveHandles.empty());
    assert(pool.peakSlabs() <= 8); // ~630 live sections (~80 MiB) fit in <=8 16 MiB slabs (not 630 VkDeviceMemorys!)
}
} // namespace

int main() {
    testBasicAndNearBudget();
    testOomRecovery();
    testUnpackedStrideAndChurn();
    testFallbackPoolDeferredRelease();
    std::puts("PASS slabbed terrain & fallback pool allocation, hole reuse, coalescing, OOM recovery and churn");
    return 0;
}
