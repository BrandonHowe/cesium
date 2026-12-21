#include "backend.hpp"
#include <limits>

namespace terrain {
namespace {
struct Scope { VkPipelineStageFlags stages; VkAccessFlags access; };
Scope usage(VkImageLayout layout) {
    switch (layout) {
    case VK_IMAGE_LAYOUT_UNDEFINED: return {VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0};
    case VK_IMAGE_LAYOUT_PRESENT_SRC_KHR: return {VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0};
    case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL: return {VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT};
    case VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL: return {VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT};
    case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL:
        return {VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT};
    case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL:
        return {VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT};
    case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL:
        return {VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT};
    default: throw std::runtime_error("Unhandled attachment layout");
    }
}
constexpr auto colorLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
constexpr auto depthLayout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;
constexpr auto srcLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
constexpr auto dstLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
}

static void changeLayout(VkCommandBuffer cmd, VkImage img, VkImageLayout old, VkImageLayout layout,
                         int levels, bool depth = false) {
    VkImageMemoryBarrier move{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    auto before = usage(old), after = usage(layout);
    move.srcAccessMask = before.access;
    move.dstAccessMask = after.access;
    move.oldLayout = old;
    move.newLayout = layout;
    move.srcQueueFamilyIndex = move.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    move.image = img;
    move.subresourceRange = {depth || old == depthLayout || layout == depthLayout ?
            VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT, 0, uint32_t(levels), 0, 1};
    vkCmdPipelineBarrier(cmd, before.stages, after.stages, 0, 0, nullptr, 0, nullptr, 1, &move);
}

void Renderer::transition(VkImage img, VkImageLayout old, VkImageLayout layout, int levels) {
    changeLayout(frame->cmd, img, old, layout, levels);
}

void Renderer::barrier(VkPipelineStageFlags before, VkAccessFlags src, VkPipelineStageFlags after, VkAccessFlags dst) {
    VkMemoryBarrier b{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
    b.srcAccessMask = src;
    b.dstAccessMask = dst;
    vkCmdPipelineBarrier(frame->cmd, before, after, 0, 1, &b, 0, nullptr, 0, nullptr);
}

void Renderer::beginCommands() {
    VK(vkResetCommandPool(device, frame->pool, 0));
    VkCommandBufferBeginInfo cb{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    cb.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    VK(vkBeginCommandBuffer(frame->cmd, &cb));
    validState = false;
    ringBatchValid = ringParentValid = ringTemplateValid = false;
    resetBindings();
    rendering = false;
}

void Renderer::resetBindings() {
    tableBound = boundIndices = dynamicReady = boundDynamicValid = viewportBound = ringBatchValid = false;
    bound = VK_NULL_HANDLE;
    boundLayout = VK_NULL_HANDLE;
    boundSet0 = VK_NULL_HANDLE;
    boundBuffer = VK_NULL_HANDLE;
    boundOffset = 0;
    boundTextures[0] = boundTextures[1] = VK_NULL_HANDLE;
}

bool Renderer::selectStream(uint64_t waited) {
    streams.update(waited, frame->cursor);
    bool changed = frame->hostStream != streams.cached;
    if (changed) {
        if (!frame->alternate.handle) {
            try {
                frame->alternate = createStream(true);
            } catch (const std::exception &) {
                // No cached memory type or not enough space for both.
                streams = {};
                return false;
            }
        }
        std::swap(frame->stream, frame->alternate);
        frame->hostStream = streams.cached;
        ++switches;
    }
    hostFrames += frame->hostStream;
    return changed;
}

void Renderer::begin() {
    if (frame) return;
    if (resize) rebuild();
    frame = &frames[frameIndex];
    auto start = Timings::now();
    VK(vkWaitForFences(device, 1, &frame->fence, VK_TRUE, UINT64_MAX));
    uint64_t waited = Timings::now() - start;
    // Both streams and all descriptors belong to this now-idle frame.
    bool rebound = selectStream(waited);
    if (frame->queries) {
        if (frame->measured) {
            uint64_t stamps[Timings::QUERIES];
            auto result = vkGetQueryPoolResults(device, frame->queries, 0, 3 + frame->marks, sizeof(stamps), stamps,
                                                sizeof(stamps[0]), VK_QUERY_RESULT_64_BIT);
            if (result == VK_SUCCESS)
                timings.add(stamps, properties.limits.timestampPeriod, frame->fenceWait,
                            frame->surfaceTime, frame->markers, frame->marks);
            else if (result != VK_NOT_READY) check(result, "vkGetQueryPoolResults");
        }
        frame->fenceWait = waited;
        frame->measured = frame->split = false;
    }
    release(*frame);
    frame->multiUsed = frame->jobCount = frame->viewCount = 0;
    frame->poseTaskCount = frame->poseParentCount = frame->poseTemplateCount = 0;
    unpublishedPoses = 0;
    frame->passCount = frame->instanceCount = frame->lightCount = frame->texMatCount = 0;
    frame->hasLastPass = frame->hasLastLight = frame->hasLastTexMat = false;
    frame->cursor = 0;
    // Image bindings survive a stream change. Only the parameter buffer
    // needs a fresh descriptor when the CPU and GPU trade bottlenecks.
    bool reset = !frame->version || frame->bindings.size() > 1024;
    if (reset) {
        frame->bindings.clear();
        frame->version = ++descriptorVersion;
        VK(vkResetDescriptorPool(device, frame->descriptors, 0));
        frame->parameters = descriptor(uniformLayout);
    }
    if (rebound || reset) {
        VkDescriptorBufferInfo data{frame->stream.handle, 0, UNIFORM_RANGE};
        VkWriteDescriptorSet write{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
        write.dstSet = frame->parameters;
        write.descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC;
        write.descriptorCount = 1;
        write.pBufferInfo = &data;
        vkUpdateDescriptorSets(device, 1, &write, 0, nullptr);
        if (reset && vocabulary) {
            data = {dictionary.handle, 0, dictionary.bytes};
            write.dstBinding = 1;
            write.descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
            vkUpdateDescriptorSets(device, 1, &write, 0, nullptr);
        }
    }
    beginCommands();
    if (frame->queries) {
        frame->marks = 0;
        vkCmdResetQueryPool(frame->cmd, frame->queries, 0, Timings::QUERIES);
        vkCmdWriteTimestamp(frame->cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, frame->queries, 0);
    }
    firstPass = true;
    pendingClear = false;
    firstColor = {};
    firstColor.float32[3] = 1;
    firstDepth = 1;
    pendingDepth = false;
    frame->color = {};
    frame->onscreen = false;
    transition(frame->depth.handle, VK_IMAGE_LAYOUT_UNDEFINED, depthLayout);
}

void Renderer::ensureOffscreen() {
    if (!frame->offscreen.handle)
        frame->offscreen = image(extent.width, extent.height, 1, COLOR,
                VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
}
void Renderer::ensureColor() {
    if (frame->color.handle) return;
    frame->onscreen = directSwap && acquire(true);
    if (frame->onscreen) {
        frame->color = {swapImages[frame->index], {}, swapViews[frame->index], extent.width, extent.height, 1};
    } else {
        ensureOffscreen();
        frame->color = frame->offscreen;
    }
    transition(frame->color.handle, VK_IMAGE_LAYOUT_UNDEFINED, colorLayout);
}

size_t Renderer::reserve(size_t bytes, size_t alignment) {
    begin();
    require(bytes <= frame->stream.bytes, "One upload exceeds the Vulkan stream capacity");
    auto pos = (frame->cursor + alignment - 1) & ~(alignment - 1);
    if (pos + bytes > frame->stream.bytes) {
        flush(true);
        frame->cursor = pos = 0;
    }
    frame->cursor = pos + bytes;
    return pos;
}

static void beginRendering(VkCommandBuffer cmd, VkExtent2D extent,
                           const VkRenderingAttachmentInfo &color, const VkRenderingAttachmentInfo &depth) {
    VkRenderingInfo info{VK_STRUCTURE_TYPE_RENDERING_INFO};
    info.renderArea.extent = extent;
    info.layerCount = 1;
    info.colorAttachmentCount = 1;
    info.pColorAttachments = &color;
    info.pDepthAttachment = &depth;
    vkCmdBeginRendering(cmd, &info);
}

void PassStart::run() {
    result = vkAcquireNextImageKHR(device, swapchain, UINT64_MAX, semaphore, VK_NULL_HANDLE, &index);
    // A resize can invalidate the swapchain after the producer has already
    // queued draws. Keep a real, readable attachment even on this path.
    VkImage image = fallback;
    if (result == VK_SUCCESS || result == VK_SUBOPTIMAL_KHR) {
        image = images[index];
        color.imageView = views[index];
    }
    changeLayout(cmd, image, VK_IMAGE_LAYOUT_UNDEFINED, colorLayout, 1);
    beginRendering(cmd, extent, color, depth);
}

void Renderer::flushDraws() {
    if (openingPass) {
        finishSubmit();
        auto start = frame->queries ? Timings::now() : 0;
        VkResult result = recorder.receive(frame->index);
        openingPass = false;
        if (frame->queries) frame->surfaceTime = Timings::now() - start;
        checkSubmit(result);
        frame->onscreen = result != VK_ERROR_OUT_OF_DATE_KHR;
        if (frame->onscreen) {
            frame->color = {swapImages[frame->index], {}, swapViews[frame->index], extent.width, extent.height, 1};
            frame->waitStage = VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
        } else frame->color = frame->offscreen;
    }
    recorder.flush();
}

void Renderer::pass() {
    if (rendering) return;
    begin();
    flushCopies();
    flushMeshCopies();
    // Let the producer process player and terrain draws without waiting
    // on the window system. All direct command-buffer access rejoins via
    // flushDraws before a masked clear, timestamp, transfer or end of pass.
    openingPass = !target && !frame->color.handle && asyncSubmit && directSwap && !vsync;
    if (openingPass) ensureOffscreen();
    else if (!target) ensureColor();
    VkRenderingAttachmentInfo color{VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO};
    bool &first = target ? target->first : firstPass;
    color.imageView = target ? target->color.view : frame->color.view;
    color.imageLayout = colorLayout;
    color.loadOp = first ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD;
    color.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
    color.clearValue.color.float32[3] = 1;
    VkRenderingAttachmentInfo depth = color;
    depth.imageView = target ? target->depth.view : frame->depth.view;
    depth.imageLayout = depthLayout;
    depth.clearValue.depthStencil = {1.f, 0};
    if (!target && first) {
        color.clearValue.color = firstColor;
        depth.clearValue.depthStencil.depth = firstDepth;
        pendingClear = false;
    }
    if (!target && pendingDepth) {
        depth.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
        depth.clearValue.depthStencil.depth = nextDepth;
        pendingDepth = false;
    }
    if (openingPass) {
        color.imageView = frame->offscreen.view;
        recorder.open({device, swapchain, frame->acquired, frame->cmd, extent, swapImages.data(), swapViews.data(),
                       frame->offscreen.handle, color, depth});
    } else beginRendering(frame->cmd, size(), color, depth);
    first = false;
    rendering = true;
    boundDynamicValid = false;
}

// Snapshot only the depth-writing opaque prefix, before deferred sky.
// The pair is used on one graphics queue. Keep both ready for source
// transfers, with explicit dependencies before replacing the saved image.
void Renderer::copyTerrain(bool restore) {
    flushDraws();
    vkCmdEndRendering(frame->cmd);
    rendering = false;
    auto copy = [&](Image &live, Image &saved, bool depth) {
        auto layout = depth ? depthLayout : colorLayout;
        auto move = restore ? dstLayout : srcLayout;
        transition(live.handle, layout, move);
        if (!restore)
            changeLayout(frame->cmd, saved.handle, still.saved.empty() ? VK_IMAGE_LAYOUT_UNDEFINED : srcLayout,
                         dstLayout, 1, depth);
        VkImageCopy region{};
        region.srcSubresource = region.dstSubresource = {
            depth ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        region.extent = {extent.width, extent.height, 1};
        vkCmdCopyImage(frame->cmd, restore ? saved.handle : live.handle, srcLayout,
                       restore ? live.handle : saved.handle, dstLayout, 1, &region);
        if (!restore) changeLayout(frame->cmd, saved.handle, dstLayout, srcLayout, 1, depth);
        transition(live.handle, move, layout);
    };
    copy(frame->color, still.color, false);
    copy(frame->depth, still.depth, true);
    pass();
}

void Renderer::endPass() {
    ++phase;
    if (!rendering) return;
    flushEntityBatch();
    emitSky();
    flushDraws();
    vkCmdEndRendering(frame->cmd);
    rendering = false;
    // A later pass may load the same attachments after a texture update.
    barrier(VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT,
            VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
            VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT, VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT |
            VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT |
            VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
}

void Renderer::flush(bool resume) {
    // Exclude readbacks and split submissions. Their timestamps would
    // include CPU time spent assembling the rest of the frame.
    frame->split = true;
    endPass();
    flushCopies();
    flushMeshCopies();
    finishSubmit();
    VK(vkEndCommandBuffer(frame->cmd));
    VkSubmitInfo work{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    waitForImage(work);
    work.commandBufferCount = 1;
    work.pCommandBuffers = &frame->cmd;
    VK(vkResetFences(device, 1, &frame->fence));
    VK(vkQueueSubmit(queue, 1, &work, frame->fence));
    frame->waitStage = 0;
    VK(vkWaitForFences(device, 1, &frame->fence, VK_TRUE, UINT64_MAX));
    if (resume) {
        frame->cursor = 0;
        frame->multiUsed = frame->jobCount = frame->viewCount = 0;
        frame->poseTaskCount = frame->poseParentCount = frame->poseTemplateCount = 0;
        unpublishedPoses = 0;
        frame->passCount = frame->instanceCount = frame->lightCount = frame->texMatCount = 0;
        frame->hasLastPass = frame->hasLastLight = frame->hasLastTexMat = false;
        beginCommands();
    } else frame = nullptr;
}

// vkCmdClearAttachments ignores the color write mask. The second eye in
// anaglyph mode must preserve the channels already written by the first.
void Renderer::clearChannels(const float *color, uint32_t mask, const VkRect2D &clip) {
    Pipeline fill{};
    fill.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
    fill.mask = mask;
    fill.clear = true;
    bound = pipeline(fill);
    auto cmd = frame->cmd;
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, bound);
    const auto extent = size();
    VkViewport vp{0, 0, float(extent.width), float(extent.height), 0, 1};
    vkCmdSetViewport(cmd, 0, 1, &vp);
    vkCmdSetScissor(cmd, 0, 1, &clip);
    vkCmdSetLineWidth(cmd, 1);
    vkCmdSetDepthBias(cmd, 0, 0, 0);
    vkCmdSetCullMode(cmd, VK_CULL_MODE_NONE);
    vkCmdSetFrontFace(cmd, VK_FRONT_FACE_COUNTER_CLOCKWISE);
    vkCmdSetDepthTestEnable(cmd, VK_FALSE);
    vkCmdSetDepthWriteEnable(cmd, VK_FALSE);
    vkCmdSetDepthCompareOp(cmd, VK_COMPARE_OP_ALWAYS);
    vkCmdSetDepthBiasEnable(cmd, VK_FALSE);
    vkCmdPushConstants(cmd, pipelineLayout, VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(float) * 4, color);
    vkCmdDraw(cmd, 3, 1, 0, 0);
    draws++;
    dynamicReady = false;
    boundDynamicValid = false;
    boundLayout = VK_NULL_HANDLE;
    boundSet0 = VK_NULL_HANDLE;
    viewportBound = false;
}

// Late HUD and achievement passes often clear the main depth attachment
// only to do color-only work or present. Defer a full clear until the first
// depth user. A second full clear supersedes it, a new pass can use LOAD_OP,
// and a new frame discards all contents of the old depth attachment.
void Renderer::ensureDepth() {
    if (target || !pendingDepth) return;
    pass();
    if (!pendingDepth) return;
    flushEntityBatch();
    // This clear is ordered between the world and hand or HUD draws.
    // It does not require the producer to take back the command buffer.
    DrawCall clear;
    clear.cmd = frame->cmd;
    clear.clearDepth = true;
    clear.depthValue = nextDepth;
    clear.scissor = {{0, 0}, extent};
    recorder.push(clear);
    pendingDepth = false;
}

void Renderer::clear(int mask, bool shadowed) {
    ++phase;
    begin();
    emitSky();
    const bool useShadow = shadowed && shadowLive();
    const bool scissorOn = useShadow ? (shadowInt(shadow::ENABLE) & shadow::ENABLE_SCISSOR_TEST) != 0
                                     : glIsEnabled(GL_SCISSOR_TEST) != 0;
    if (useShadow && shadowAudit) {
        require(scissorOn == (glIsEnabled(GL_SCISSOR_TEST) != 0), "Shadow scissor test differs on clear");
        ++shadowAuditChecks;
    }
    auto readColorMask = [&]() -> uint32_t {
        if (useShadow) {
            uint32_t w = uint32_t(shadowInt(shadow::COLOR_MASK) & 15);
            if (shadowAudit) {
                GLboolean ch[4]{};
                glGetBooleanv(GL_COLOR_WRITEMASK, ch);
                uint32_t glw = 0;
                for (int i = 0; i < 4; ++i) if (ch[i]) glw |= 1u << i;
                require(w == glw, "Shadow color mask differs on clear");
            }
            return w;
        }
        GLboolean channels[4]{};
        glGetBooleanv(GL_COLOR_WRITEMASK, channels);
        uint32_t w = 0;
        for (int i = 0; i < 4; ++i) if (channels[i]) w |= 1u << i;
        return w;
    };
    auto readDepthMask = [&]() -> bool {
        if (useShadow) {
            bool w = shadowInt(shadow::DEPTH_MASK) != 0;
            if (shadowAudit) {
                GLboolean d = GL_FALSE;
                glGetBooleanv(GL_DEPTH_WRITEMASK, &d);
                require(w == (d != 0), "Shadow depth mask differs on clear");
            }
            return w;
        }
        GLboolean depth = GL_FALSE;
        glGetBooleanv(GL_DEPTH_WRITEMASK, &depth);
        return depth != 0;
    };
    // The main framebuffer and world renderer both clear color and depth
    // before the sky. All unmasked clears before the first draw can be
    // combined into that pass's attachment load operations.
    if (!target && firstPass && !scissorOn) {
        uint32_t writes = (mask & GL_COLOR_BUFFER_BIT) ? readColorMask() : 0u;
        bool all = writes == 15u;
        if (all || writes == 0u) {
            if (all) glGetFloatv(GL_COLOR_CLEAR_VALUE, firstColor.float32);
            if ((mask & GL_DEPTH_BUFFER_BIT) && readDepthMask())
                glGetFloatv(GL_DEPTH_CLEAR_VALUE, &firstDepth);
            pendingClear = true;
            return;
        }
    }
    if (!target && mask == GL_DEPTH_BUFFER_BIT && !scissorOn) {
        if (readDepthMask()) {
            flushEntityBatch();
            glGetFloatv(GL_DEPTH_CLEAR_VALUE, &nextDepth);
            pendingDepth = true;
        }
        return;
    }
    flushEntityBatch();
    if (mask & GL_DEPTH_BUFFER_BIT) ensureDepth();
    pass();
    flushDraws();
    VkClearRect rect{scissor(useShadow), 0, 1};
    if (!rect.rect.extent.width || !rect.rect.extent.height) return;
    VkClearAttachment attachments[2]{};
    int count = 0;
    if (mask & GL_COLOR_BUFFER_BIT) {
        uint32_t writes = readColorMask();
        auto &a = attachments[count];
        a.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        glGetFloatv(GL_COLOR_CLEAR_VALUE, a.clearValue.color.float32);
        if (writes == 15) count++;
        else if (writes) clearChannels(a.clearValue.color.float32, writes, rect.rect);
    }
    if ((mask & GL_DEPTH_BUFFER_BIT) && (!target || target->depthEnabled)) {
        if (readDepthMask()) {
            auto &a = attachments[count++];
            a.aspectMask = VK_IMAGE_ASPECT_DEPTH_BIT;
            glGetFloatv(GL_DEPTH_CLEAR_VALUE, &a.clearValue.depthStencil.depth);
        }
    }
    if (count) vkCmdClearAttachments(frame->cmd, count, attachments, 1, &rect);
}

// Use only the first ordered set of markers in a frame. A layer can be
// empty and anaglyph can submit another eye before the HUD.
void Renderer::mark(unsigned stage) {
    if (!frame || !frame->queries || !stage || stage > Timings::MARKERS) return;
    if (frame->marks && frame->markers[frame->marks - 1] >= stage) return;
    flushEntityBatch();
    flushDraws();
    vkCmdWriteTimestamp(frame->cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, frame->queries, 3 + frame->marks);
    frame->markers[frame->marks++] = uint8_t(stage);
}

void Renderer::checkSubmit(VkResult result) {
    if (result == VK_SUBOPTIMAL_KHR || result == VK_ERROR_OUT_OF_DATE_KHR) resize = true;
    else check(result, "Vulkan submit or present");
}

void Renderer::finishSubmit() {
    if (!inSubmission) return;
    Frame *previous = inSubmission;
    inSubmission = nullptr;
    auto start = previous->queries ? Timings::now() : 0;
    Submission done = recorder.finish();
    if (previous->queries) previous->surfaceTime += Timings::now() - start;
    checkSubmit(done.result);
}

bool Renderer::acquire(bool early) {
    finishSubmit();
    auto start = frame->queries ? Timings::now() : 0;
    VkResult result = vkAcquireNextImageKHR(device, swapchain, UINT64_MAX, frame->acquired,
                                            VK_NULL_HANDLE, &frame->index);
    if (result == VK_ERROR_OUT_OF_DATE_KHR) {
        resize = true;
        return false;
    }
    if (result == VK_SUBOPTIMAL_KHR) resize = true;
    else check(result, "vkAcquireNextImageKHR");
    if (frame->queries) frame->surfaceTime = Timings::now() - start;
    frame->waitStage = early ? VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT : VK_PIPELINE_STAGE_TRANSFER_BIT;
    return true;
}

// A screenshot or stream overflow may submit part of the frame. Only the
// first submission that touches an acquired image waits on its semaphore.
void Renderer::waitForImage(VkSubmitInfo &work) {
    if (!frame->waitStage) return;
    work.waitSemaphoreCount = 1;
    work.pWaitSemaphores = &frame->acquired;
    work.pWaitDstStageMask = &frame->waitStage;
}

void Renderer::present(bool retain) {
    if (target) selectTarget(0, 0, 0, false);
    if (!frame || firstPass) pass();
    endPass();
    flushCopies();
    flushMeshCopies();
    if (!frame->onscreen && !acquire(false)) {
        flush(false);
        return;
    }
    uint32_t index = frame->index;
    if (frame->queries)
        vkCmdWriteTimestamp(frame->cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, frame->queries, 1);
    // A presented swapchain image belongs to the window system. Take a
    // copy only if the next client tick can ask for that exact image.
    if (frame->onscreen && !retain) {
        transition(frame->color.handle, colorLayout, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
    } else {
        if (frame->onscreen) ensureOffscreen();
        VkImage dst = frame->onscreen ? frame->offscreen.handle : swapImages[index];
        transition(frame->color.handle, colorLayout, srcLayout);
        transition(dst, VK_IMAGE_LAYOUT_UNDEFINED, dstLayout);
        VkImageCopy copy{};
        copy.srcSubresource = copy.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        copy.extent = {extent.width, extent.height, 1};
        vkCmdCopyImage(frame->cmd, frame->color.handle, srcLayout, dst, dstLayout, 1, &copy);
        if (frame->onscreen) {
            transition(dst, dstLayout, srcLayout);
            transition(frame->color.handle, srcLayout, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
        } else transition(dst, dstLayout, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
    }
    if (frame->queries) {
        vkCmdWriteTimestamp(frame->cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, frame->queries, 2);
        frame->measured = !frame->split;
    }
    VK(vkEndCommandBuffer(frame->cmd));
    VK(vkResetFences(device, 1, &frame->fence));
    Submission work{queue, frame->cmd, frame->fence, frame->acquired, finished[index],
                    frame->waitStage, swapchain, index, bool(frame->queries)};
    frame->waitStage = 0;
    if (asyncSubmit && !vsync) {
        // An acquire always joins the previous submission. This cannot
        // queue a third frame or reuse a binary semaphore still in use.
        inSubmission = frame;
        recorder.submit(work);
    } else {
        work.run();
        if (frame->queries) frame->surfaceTime += work.duration;
        checkSubmit(work.result);
    }
    displayed = frame->onscreen && !retain ? nullptr : frame;
    frame = nullptr;
    frameIndex = (frameIndex + 1) % FRAMES;
    submitted++;
}

void Renderer::read(int x, int y, int w, int h, int format, uint8_t *out) {
    begin();
    // F2 is handled between two rendered frames. Use the last submitted
    // attachment until the game actually starts drawing the new one.
    bool previous = !target && firstPass && !pendingClear && displayed && displayed != frame && format != GL_DEPTH_COMPONENT;
    if (!previous) pass();
    if (format == GL_DEPTH_COMPONENT) ensureDepth();
    endPass();
    const auto extent = size();
    require(x >= 0 && y >= 0 && w > 0 && h > 0 && x <= int(extent.width) - w && y <= int(extent.height) - h,
            "Readback outside the Vulkan target");
    bool depth = format == GL_DEPTH_COMPONENT;
    auto img = target ? (depth ? target->depth.handle : target->color.handle)
                      : (previous ? displayed->offscreen.handle : depth ? frame->depth.handle : frame->color.handle);
    auto layout = previous ? srcLayout : depth ? depthLayout : colorLayout;
    Buffer pixels = buffer(size_t(w) * h * 4, VK_BUFFER_USAGE_TRANSFER_DST_BIT, true);
    frame->garbage.push_back([this, pixels] { destroy(pixels); });
    if (!previous) transition(img, layout, srcLayout);
    VkBufferImageCopy copy{};
    copy.imageSubresource = {depth ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    copy.imageOffset = {x, target ? y : int(extent.height) - y - h, 0};
    copy.imageExtent = {uint32_t(w), uint32_t(h), 1};
    vkCmdCopyImageToBuffer(frame->cmd, img, srcLayout, pixels.handle, 1, &copy);
    if (!previous) transition(img, srcLayout, layout);
    flush(true);
    for (int row = 0; row < h; ++row) {
        const auto *src = pixels.data + size_t(target ? row : h - 1 - row) * w * 4;
        std::memcpy(out, src, size_t(w) * 4);
        if (format == GL_RGBA) {
            for (int i = 0; i < 4 * w; i += 4) std::swap(out[i], out[i + 2]);
        }
        out += size_t(w) * 4;
    }
}

void Renderer::copyImage(GLuint id, int level, int dx, int dy, int x, int y, int w, int h) {
    const auto extent = size();
    if (!id || w < 1 || h < 1) return;
    pass();
    endPass();
    auto &dest = texture(id);
    if (textures.count(id)) textures.at(id).writeID = ++atlasSerial;
    VkImage source = target ? target->color.handle : frame->color.handle;
    if (level < 0 || uint32_t(level) >= dest.levels) return;
    int tw = std::max(1, int(dest.width) >> level), th = std::max(1, int(dest.height) >> level);
    if (x < 0 || y < 0 || dx < 0 || dy < 0) return;
    w = std::min({w, int(extent.width) - x, tw - dx});
    h = std::min({h, int(extent.height) - y, th - dy});
    if (w <= 0 || h <= 0) return;
    transition(source, colorLayout, srcLayout);
    transition(dest.handle, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, dstLayout, dest.levels);
    VkImageBlit copy{};
    copy.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    copy.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, uint32_t(level), 0, 1};
    copy.srcOffsets[0] = {x, target ? y : int(extent.height) - y, 0};
    copy.srcOffsets[1] = {x + w, target ? y + h : int(extent.height) - y - h, 1};
    copy.dstOffsets[0] = {dx, dy, 0};
    copy.dstOffsets[1] = {dx + w, dy + h, 1};
    vkCmdBlitImage(frame->cmd, source, srcLayout, dest.handle, dstLayout, 1, &copy, VK_FILTER_NEAREST);
    transition(dest.handle, dstLayout, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, dest.levels);
    transition(source, srcLayout, colorLayout);
}
} // namespace terrain
