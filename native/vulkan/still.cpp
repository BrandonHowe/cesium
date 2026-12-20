#include "backend.hpp"

namespace terrain {
// Pending packets already hold the current frame's complete dynamic state.
// A miss simply releases the same draws to the recorder in original order.
void Renderer::releaseTerrain() {
    for (const auto &draw : still.draws) recorder.push(draw);
    still.draws.clear();
    deferred = nullptr;
}

void Renderer::terrainKey(const int32_t *from, const int32_t *end, const float *model) {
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
    // Record all shader data and the dynamic state carried by this packet.
    s.append(&worldSerial, sizeof(worldSerial));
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
    uint32_t length = uint32_t(end - from);
    s.append(&length, sizeof(length));
    s.append(from, sizeof(int32_t) * length);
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
