#pragma once
#include <algorithm>
#include <cstdint>
#include <iterator>
#include <map>
#include <vector>

namespace terrain {

struct SlabAllocation {
    uint32_t slab{};
    uint32_t offset{};
    uint32_t bytes{};
    bool valid() const { return bytes != 0; }
};

// Fixed-size (or budget-capped) slab pool with coalesced per-slab free lists,
// first-fit hole reuse across live slabs, empty-slab retirement, and OOM
// recovery whenever a slab is freed.
template <typename Handle>
class SlabPool {
public:
    struct Slab {
        Handle handle{};
        uint64_t generation{};
        uint32_t capacity{};
        uint32_t usedBytes{};
        uint32_t allocCount{};
        std::map<uint32_t, uint32_t> freeBlocks; // offset -> size
        bool alive() const { return capacity != 0; }
    };

private:
    std::vector<Slab> slabs_;
    uint64_t totalBytes_{};
    uint64_t liveBytes_{};
    uint64_t peakBytes_{};
    uint64_t nextGen_{1};
    uint32_t liveSlabs_{};
    uint32_t peakSlabs_{};
    uint64_t slabAllocs_{};
    uint64_t slabFrees_{};
    bool growthFailed_{};

    static uint32_t alignDown(uint64_t bytes, uint32_t unit) {
        if (unit <= 1) return uint32_t(bytes);
        return uint32_t((bytes / unit) * unit);
    }

    SlabAllocation trySlab(uint32_t idx, uint32_t bytes) {
        Slab &s = slabs_[idx];
        if (!s.alive() || s.capacity - s.usedBytes < bytes) return {};
        for (auto it = s.freeBlocks.begin(); it != s.freeBlocks.end(); ++it) {
            if (it->second < bytes) continue;
            uint32_t offset = it->first;
            uint32_t rem = it->second - bytes;
            s.freeBlocks.erase(it);
            if (rem) s.freeBlocks.emplace(offset + bytes, rem);
            s.usedBytes += bytes;
            ++s.allocCount;
            liveBytes_ += bytes;
            return {idx, offset, bytes};
        }
        return {};
    }

public:
    template <typename CreateFn>
    SlabAllocation allocate(uint32_t bytes, uint32_t unit, uint32_t defaultSlabBytes,
                            uint64_t budgetBytes, CreateFn &&createFn) {
        if (!bytes) return {};
        for (uint32_t i = 0; i < uint32_t(slabs_.size()); ++i) {
            if (auto hit = trySlab(i, bytes); hit.valid()) return hit;
        }
        if (growthFailed_) return {};
        if (budgetBytes != UINT64_MAX && totalBytes_ >= budgetBytes) return {};
        uint64_t remaining = budgetBytes == UINT64_MAX
            ? uint64_t(std::max(defaultSlabBytes, bytes))
            : (budgetBytes - totalBytes_);
        if (remaining < bytes) return {};
        uint64_t desired = std::min<uint64_t>(std::max<uint64_t>(defaultSlabBytes, bytes), remaining);
        uint32_t slabBytes = alignDown(desired, unit);
        if (slabBytes < bytes) return {};

        Handle h{};
        if (!createFn(slabBytes, h)) {
            growthFailed_ = true;
            return {};
        }

        uint32_t idx = uint32_t(slabs_.size());
        for (uint32_t i = 0; i < uint32_t(slabs_.size()); ++i) {
            if (!slabs_[i].alive()) {
                idx = i;
                break;
            }
        }
        if (idx == slabs_.size()) slabs_.emplace_back();
        Slab &s = slabs_[idx];
        s.handle = h;
        s.generation = nextGen_++;
        s.capacity = slabBytes;
        s.usedBytes = 0;
        s.allocCount = 0;
        s.freeBlocks.clear();
        s.freeBlocks.emplace(0u, slabBytes);

        totalBytes_ += slabBytes;
        peakBytes_ = std::max(peakBytes_, totalBytes_);
        ++liveSlabs_;
        peakSlabs_ = std::max(peakSlabs_, liveSlabs_);
        ++slabAllocs_;
        return trySlab(idx, bytes);
    }

    template <typename RetireFn>
    bool release(uint32_t idx, uint32_t offset, uint32_t bytes, RetireFn &&retireFn) {
        if (idx >= slabs_.size() || !bytes) return false;
        Slab &s = slabs_[idx];
        if (!s.alive() || s.allocCount == 0) return false;
        s.usedBytes -= bytes;
        liveBytes_ -= bytes;
        --s.allocCount;

        if (s.allocCount == 0) {
            Handle old = s.handle;
            totalBytes_ -= s.capacity;
            --liveSlabs_;
            ++slabFrees_;
            s = {};
            growthFailed_ = false;
            retireFn(old);
            return true;
        }

        auto next = s.freeBlocks.lower_bound(offset);
        if (next != s.freeBlocks.end() && offset + bytes == next->first) {
            bytes += next->second;
            next = s.freeBlocks.erase(next);
        }
        if (next != s.freeBlocks.begin()) {
            auto prev = std::prev(next);
            if (prev->first + prev->second == offset) {
                prev->second += bytes;
                return false;
            }
        }
        s.freeBlocks.emplace(offset, bytes);
        return false;
    }

    template <typename RetireFn>
    void clear(RetireFn &&retireFn) {
        for (auto &s : slabs_) {
            if (s.alive()) {
                Handle old = s.handle;
                s = {};
                ++slabFrees_;
                retireFn(old);
            }
        }
        slabs_.clear();
        totalBytes_ = liveBytes_ = 0;
        liveSlabs_ = 0;
        growthFailed_ = false;
    }

    const Slab &slab(uint32_t idx) const { return slabs_[idx]; }
    uint32_t slabSlots() const { return uint32_t(slabs_.size()); }
    uint32_t liveSlabs() const { return liveSlabs_; }
    uint32_t peakSlabs() const { return peakSlabs_; }
    uint64_t totalBytes() const { return totalBytes_; }
    uint64_t liveBytes() const { return liveBytes_; }
    uint64_t peakBytes() const { return peakBytes_; }
    uint64_t slabAllocs() const { return slabAllocs_; }
    uint64_t slabFrees() const { return slabFrees_; }
    uint64_t revision() const { return nextGen_; }
    bool growthFailed() const { return growthFailed_; }
    bool empty() const { return liveSlabs_ == 0; }
};

} // namespace terrain
