#include "backend.hpp"

namespace terrain {
// Pending packets already hold the current frame's complete dynamic state.
// A miss simply releases the same draws to the recorder in original order.
void Renderer::releaseTerrain() {
    for (const auto &draw : still.draws) recorder.push(draw);
    still.draws.clear();
    deferred = nullptr;
}

void Renderer::terrainKey(const LayerGroup *groups, uint32_t count, const float *model) {
    auto &s = still;
    if (s.probe) {
        s.probe = false;
        // Camera motion bypasses the queue and all variable-size checks.
        // Projection changes still invalidate the full uniform key.
        if (std::memcmp(model, s.view, sizeof(s.view))) {
            std::memcpy(s.view, model, sizeof(s.view));
            return;
        }
        if (!packet.viewport.width) return;
        deferred = &s.draws;
        s.current.clear();
        s.append(&firstColor, sizeof(firstColor));
    }
    if (target || program || s.current.size() > (1u << 20) || s.draws.size() > 8192) {
        releaseTerrain();
        return;
    }
    // The model column is translated by the page origins in the stream.
    // Record all shader data, slab/page revisions, and dynamic state.
    s.append(&worldSerial, sizeof(worldSerial));
    uint64_t slabRev = terrainSlabs.revision();
    s.append(&slabRev, sizeof(slabRev));
    s.append(&cachedKey, sizeof(cachedKey));
    s.append(&cachedDyn, sizeof(cachedDyn));
    s.append(&cachedData, sizeof(cachedData));
    s.append(model, sizeof(s.view));
    s.append(&packet.viewport, sizeof(packet.viewport));
    s.append(&packet.scissor, sizeof(packet.scissor));
    for (unsigned id : sourceID) {
        auto it = textures.find(id);
        if (it == textures.end() || it->second.mode < 0 || !it->second.writeID ||
                (id && id == primary) || targets.count(id)) {
            releaseTerrain();
            return;
        }
        s.append(&it->second.writeID, sizeof(uint64_t));
        s.append(&it->second.mode, sizeof(int));
    }
    s.append(&count, sizeof(count));
    for (uint32_t i = 0; i < count; ++i) {
        const auto &g = groups[i];
        const Page &page = pages.at(g.id);
        uint64_t slabGen = terrainSlabs.slab(page.slab).generation;
        s.append(&slabGen, sizeof(slabGen));
        s.append(&page.offset, sizeof(page.offset));
        uint32_t words = 5u + 2u * g.ranges;
        s.append(g.data, sizeof(int32_t) * words);
    }
}

void Renderer::resolveTerrain() {
    auto &s = still;
    if (s.current == s.saved) {
        ++s.reads;
        s.draws.clear();
        deferred = nullptr;
        copyTerrain(true);
        return;
    }
    ++s.misses;
    releaseTerrain();
    if (s.current != s.prior) {
        s.prior.swap(s.current);
        return;
    }
    // Admit only repeated views. Allocation is optional and kept outside
    // the command stream, so a failed reservation leaves normal draws intact.
    if (!s.color.handle) {
        auto flags = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        try {
            s.color = image(extent.width, extent.height, 1, COLOR, flags | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT);
            s.depth = image(extent.width, extent.height, 1, DEPTH, flags | VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT);
        } catch (const std::exception &) {
            destroy(s.color);
            s.color = {};
            s.disabled = true;
            return;
        }
    }
    ++s.writes;
    copyTerrain(false);
    s.saved.swap(s.current);
}
} // namespace terrain
