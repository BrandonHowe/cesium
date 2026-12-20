#include "recorder.hpp"
#include "occlusion.hpp"
#include <chrono>

namespace terrain {
void DrawCall::record() const {
    if (clearDepth) {
        VkClearAttachment clear{};
        clear.aspectMask = VK_IMAGE_ASPECT_DEPTH_BIT;
        clear.clearValue.depthStencil.depth = depthValue;
        VkClearRect area{scissor, 0, 1};
        vkCmdClearAttachments(cmd, 1, &clear, 1, &area);
        return;
    }
    if (pipeline) vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
    if (viewport.width) {
        vkCmdSetViewport(cmd, 0, 1, &viewport);
        vkCmdSetScissor(cmd, 0, 1, &scissor);
        vkCmdSetLineWidth(cmd, width);
        vkCmdSetDepthBias(cmd, units, 0, factor);
    }
    if (sets[0])
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, 0, sets[3] ? 4 : sets[1] ? 3 : 1, sets, 1, &uniform);
    if (vertex) vkCmdBindVertexBuffers(cmd, 0, 1, &vertex, &vertexOffset);
    if (indices) vkCmdBindIndexBuffer(cmd, indices, 0, VK_INDEX_TYPE_UINT16);
    if (occlusion)
        occlusion->draw(cmd, multi, host, count, uint32_t(base));
    else if (multi)
        multi(cmd, count, host, 1, uint32_t(base), sizeof(*host), nullptr);
    else if (indirect)
        vkCmdDrawIndexedIndirect(cmd, indirect, indirectOffset, count, sizeof(VkDrawIndexedIndirectCommand));
    else if (indexed)
        vkCmdDrawIndexed(cmd, count, 1, 0, base, 0);
    else
        vkCmdDraw(cmd, count, 1, 0, 0);
}

void Submission::run() {
    using Clock = std::chrono::steady_clock;
    auto start = timed ? Clock::now() : Clock::time_point{};
    VkSubmitInfo work{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    if (stage) {
        work.waitSemaphoreCount = 1;
        work.pWaitSemaphores = &acquired;
        work.pWaitDstStageMask = &stage;
    }
    work.commandBufferCount = 1;
    work.pCommandBuffers = &cmd;
    work.signalSemaphoreCount = 1;
    work.pSignalSemaphores = &ready;
    result = vkQueueSubmit(queue, 1, &work, fence);
    if (result != VK_SUCCESS) return;
    VkPresentInfoKHR send{VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
    send.waitSemaphoreCount = 1;
    send.pWaitSemaphores = &ready;
    send.swapchainCount = 1;
    send.pSwapchains = &swapchain;
    send.pImageIndices = &index;
    result = vkQueuePresentKHR(queue, &send);
    if (timed) duration = std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now() - start).count();
}

void Recorder::submit(const Submission &work) {
    std::lock_guard<std::mutex> lock(mutex);
    submission = work;
    presenting = true;
    available.notify_one();
}

Submission Recorder::finish() {
    std::unique_lock<std::mutex> lock(mutex);
    progress.wait(lock, [this] { return !presenting; });
    return submission;
}

// The previous present and this acquire access the same swapchain. Keep
// both on the same worker, in that order. The semaphore belongs to a frame
// whose fence the producer has already waited for.
void Recorder::open(const PassStart &start) {
    std::lock_guard<std::mutex> lock(mutex);
    request = start;
    acquiring = true;
    available.notify_one();
}

VkResult Recorder::receive(uint32_t &index) {
    std::unique_lock<std::mutex> lock(mutex);
    progress.wait(lock, [this] { return !acquiring; });
    index = request.index;
    return request.result;
}

void Recorder::start() {
    thread = std::thread(&Recorder::run, this);
}

void Recorder::push(const DrawCall &call) {
    if (!thread.joinable()) {
        call.record();
        return;
    }
    // The slot after a published batch is reserved for the producer.
    calls[written % QUEUE][partial++] = call;
    if (partial != BATCH) return;
    partial = 0;
    std::unique_lock<std::mutex> lock(mutex);
    if (written++ == completed) available.notify_one();
    if (written - completed == QUEUE)
        progress.wait(lock, [this] { return written - completed < QUEUE; });
}

void Recorder::run() {
    std::unique_lock<std::mutex> lock(mutex);
    for (;;) {
        available.wait(lock, [this] { return completed != written || presenting || acquiring || stopping; });
        if (stopping) return;
        if (presenting) {
            lock.unlock();
            submission.run();
            lock.lock();
            presenting = false;
            progress.notify_one();
            continue;
        }
        if (acquiring) {
            lock.unlock();
            request.run();
            lock.lock();
            acquiring = false;
            progress.notify_one();
            continue;
        }
        const auto &batch = calls[completed % QUEUE];
        lock.unlock();
        for (const DrawCall &call : batch) call.record();
        lock.lock();
        bool full = written - completed == QUEUE;
        ++completed;
        if (full || written == completed) progress.notify_one();
    }
}

void Recorder::flush() {
    if (written != drained) {
        std::unique_lock<std::mutex> lock(mutex);
        progress.wait(lock, [this] { return completed == written; });
        drained = written;
    }
    // Avoid waking another CPU for a short pass or the final few draws.
    for (size_t i = 0; i < partial; ++i) calls[written % QUEUE][i].record();
    partial = 0;
}

void Recorder::stop() {
    if (!thread.joinable()) return;
    finish();
    uint32_t unused;
    receive(unused);
    flush();
    {
        std::lock_guard<std::mutex> lock(mutex);
        stopping = true;
    }
    available.notify_one();
    thread.join();
}
} // namespace terrain
