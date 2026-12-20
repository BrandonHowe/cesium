#include "recorder.hpp"
#include <cassert>
#include <cstdio>

// Exercise both the caller and the real recording thread, replacing only
// the device entry points. The producer reads these counters after joining.
namespace {
uint32_t draws, binds, clears, submissions, presented, acquired;
const auto handle = reinterpret_cast<VkDescriptorSet>(uintptr_t{1});
}

VKAPI_ATTR void VKAPI_CALL vkCmdClearAttachments(VkCommandBuffer, uint32_t n, const VkClearAttachment *clear,
                                                 uint32_t m, const VkClearRect *area) {
    assert(n == 1 && m == 1 && clear->aspectMask == VK_IMAGE_ASPECT_DEPTH_BIT);
    assert(draws == clears * 17 && draws == binds);
    assert(clear->clearValue.depthStencil.depth == ((clears & 1) ? .25f : 1.f));
    assert(area->rect.extent.width == draws + 1 && area->rect.extent.height == 721);
    assert(!area->rect.offset.x && !area->rect.offset.y && !area->baseArrayLayer && area->layerCount == 1);
    ++clears;
}

VKAPI_ATTR void VKAPI_CALL vkCmdBindDescriptorSets(
        VkCommandBuffer, VkPipelineBindPoint point, VkPipelineLayout, uint32_t first,
        uint32_t count, const VkDescriptorSet *sets, uint32_t n, const uint32_t *offset) {
    assert(point == VK_PIPELINE_BIND_POINT_GRAPHICS && first == 0);
    assert(n == 1 && *offset == draws && binds == draws);
    assert(count == (draws % 3 == 0 ? 1u : draws % 3 == 1 ? 3u : 4u));
    for (uint32_t i = 0; i < count; ++i) assert(sets[i] == handle);
    ++binds;
}

VKAPI_ATTR void VKAPI_CALL vkCmdDraw(VkCommandBuffer, uint32_t vertices, uint32_t instances,
                                    uint32_t first, uint32_t base) {
    assert(!(draws & 1) && vertices == draws + 1 && instances == 1 && first == 0 && base == 0);
    ++draws;
}

VKAPI_ATTR void VKAPI_CALL vkCmdDrawIndexed(VkCommandBuffer, uint32_t indices, uint32_t instances,
                                           uint32_t first, int32_t offset, uint32_t base) {
    assert((draws & 1) && indices == draws + 1 && instances == 1 && first == 0 && base == 0);
    assert(offset == -int32_t(draws));
    ++draws;
}

VKAPI_ATTR VkResult VKAPI_CALL vkQueueSubmit(VkQueue, uint32_t count, const VkSubmitInfo *work, VkFence) {
    assert(count == 1 && work->commandBufferCount == 1 && work->signalSemaphoreCount == 1);
    assert(work->waitSemaphoreCount == (submissions & 1));
    if (work->waitSemaphoreCount)
        assert(*work->pWaitDstStageMask == VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT);
    return submissions++ == 128 ? VK_ERROR_DEVICE_LOST : VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkQueuePresentKHR(VkQueue, const VkPresentInfoKHR *info) {
    assert(info->swapchainCount == 1 && info->waitSemaphoreCount == 1);
    assert(*info->pImageIndices == presented && submissions == presented + 1);
    return ++presented % 7 ? VK_SUCCESS : VK_SUBOPTIMAL_KHR;
}

void terrain::PassStart::run() {
    assert(presented == acquired + 1);
    index = ++acquired;
    result = index % 5 ? VK_SUCCESS : VK_ERROR_OUT_OF_DATE_KHR;
}

int main() {
    terrain::Recorder recorder;
    uint32_t sent = 0;
    auto push = [&](uint32_t count) {
        while (count--) {
            if (sent % 17 == 0) {
                terrain::DrawCall clear;
                clear.clearDepth = true;
                clear.depthValue = ((sent / 17) & 1) ? .25f : 1.f;
                clear.scissor = {{0, 0}, {sent+1, 721}};
                recorder.push(clear);
            }
            terrain::DrawCall call;
            call.sets[0] = handle;
            if (sent % 3) call.sets[1] = call.sets[2] = handle;
            if (sent % 3 == 2) call.sets[3] = handle;
            call.uniform = sent;
            call.indexed = sent & 1;
            call.base = -int32_t(sent);
            call.count = ++sent;
            recorder.push(call);
        }
    };
    push(113);
    assert(draws == sent);
    recorder.start();
    for (uint32_t round = 0; round < 128; ++round) {
        push((round * 97) % 2048);
        recorder.flush();
        assert(draws == sent && binds == sent);
        terrain::Submission work;
        work.index = round;
        if (round & 1) work.stage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        recorder.submit(work);
        recorder.open({});
        push(49);
        auto complete = recorder.finish();
        assert(complete.index == round && complete.result == ((round + 1) % 7 ? VK_SUCCESS : VK_SUBOPTIMAL_KHR));
        uint32_t next = 0;
        auto result = recorder.receive(next);
        assert(next == round + 1 && result == (next % 5 ? VK_SUCCESS : VK_ERROR_OUT_OF_DATE_KHR));
        recorder.flush();
        assert(draws == sent && binds == sent);
    }
    recorder.submit({});
    assert(recorder.finish().result == VK_ERROR_DEVICE_LOST && presented == 128);
    push(16399);
    recorder.stop();
    assert(draws == sent && binds == sent);
    assert(clears == (sent + 16) / 17);
    std::printf("PASS %u ordered draws, depth clears, descriptor counts, queue wraparound, presentation and shutdown\n", draws);
}
