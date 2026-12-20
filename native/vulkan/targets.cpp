#include "backend.hpp"

namespace terrain {
namespace {
constexpr auto colorLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
constexpr auto depthLayout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;
constexpr auto sampled = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
constexpr auto srcLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
constexpr auto dstLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
}

// Keep auxiliary images in GL texture orientation. They can then be sampled
// without modifying the texture coordinates in the game's post-process shaders.
void Renderer::selectTarget(GLuint id, int width, int height, bool depth) {
    begin();
    if (!target && pendingClear) pass();
    endPass();
    ensureColor();
    validState = false;
    if (target) {
        transition(target->color.handle, colorLayout, sampled);
        target = nullptr;
    }
    if (!id) return;
    require(width > 0 && height > 0 && uint32_t(width) <= properties.limits.maxFramebufferWidth
            && uint32_t(height) <= properties.limits.maxFramebufferHeight, "Invalid framebuffer size");
    auto &dst = targets[id];
    if (!dst.color.handle) {
        dst.depthEnabled = depth;
        dst.color = image(width, height, 1, COLOR, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT |
                VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT);
        dst.depth = image(width, height, 1, DEPTH,
                VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT);
        transition(dst.color.handle, VK_IMAGE_LAYOUT_UNDEFINED, colorLayout);
        transition(dst.depth.handle, VK_IMAGE_LAYOUT_UNDEFINED, depthLayout);
    } else {
        require(dst.color.width == uint32_t(width) && dst.color.height == uint32_t(height), "Stale framebuffer");
        transition(dst.color.handle, sampled, colorLayout);
    }
    target = &dst;
}

void Renderer::forgetTarget(GLuint id) {
    auto it = targets.find(id);
    if (it == targets.end()) return;
    if (target == &it->second) selectTarget(0, 0, 0, false);
    begin();
    retireMaterialView(it->second.color.view, false);
    frame->garbage.push_back([this, old = it->second] {
        destroy(old.color);
        destroy(old.depth);
    });
    targets.erase(it);
}

// Only post-processing needs the primary color image as a sampled texture.
// An ordinary frame presents directly from the normal top-left attachment.
Image &Renderer::snapshot() {
    begin();
    if (!target && pendingClear) pass();
    endPass();
    ensureColor();
    auto &copy = frame->snapshot;
    bool fresh = !copy.handle;
    if (fresh)
        copy = image(extent.width, extent.height, 1, COLOR,
                VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
    transition(copy.handle, fresh ? VK_IMAGE_LAYOUT_UNDEFINED : sampled, dstLayout);
    transition(frame->color.handle, colorLayout, srcLayout);
    VkImageBlit flip{};
    flip.srcSubresource = flip.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    flip.srcOffsets[0].y = int(extent.height);
    flip.srcOffsets[1] = {int(extent.width), 0, 1};
    flip.dstOffsets[1] = {int(extent.width), int(extent.height), 1};
    vkCmdBlitImage(frame->cmd, frame->color.handle, srcLayout, copy.handle, dstLayout, 1, &flip, VK_FILTER_NEAREST);
    transition(frame->color.handle, srcLayout, colorLayout);
    transition(copy.handle, dstLayout, sampled);
    return copy;
}
} // namespace terrain
