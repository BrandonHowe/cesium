#include "recorder.hpp"
#include "occlusion.hpp"
#include <algorithm>
#include <chrono>
#include <utility>
#ifdef __linux__
#include <pthread.h>
#elif defined(_WIN32)
#include <windows.h>
#endif
#if defined(__x86_64__) || defined(_M_X64) || defined(__i386__)
#include <immintrin.h>
#endif

namespace terrain {
namespace {
inline void cpuPause() noexcept {
#if defined(__x86_64__) || defined(_M_X64) || defined(__i386__)
    _mm_pause();
#elif defined(__aarch64__)
    asm volatile("yield" ::: "memory");
#endif
}
} // namespace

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
    if (uint8_t m = dynamicMask) {
        if (m & DYN_CULL)        vkCmdSetCullMode(cmd, VkCullModeFlags(dynamic.cull));
        if (m & DYN_FRONT_FACE)  vkCmdSetFrontFace(cmd, VkFrontFace(dynamic.frontFace));
        if (m & DYN_DEPTH_TEST)  vkCmdSetDepthTestEnable(cmd, dynamic.depthTest);
        if (m & DYN_DEPTH_WRITE) vkCmdSetDepthWriteEnable(cmd, dynamic.depthWrite);
        if (m & DYN_DEPTH_OP)    vkCmdSetDepthCompareOp(cmd, VkCompareOp(dynamic.depthOp));
        if (m & DYN_DEPTH_BIAS)  vkCmdSetDepthBiasEnable(cmd, dynamic.depthBias);
    }
    for (uint32_t first = 0; first < 4; ) {
        if (!sets[first]) {
            ++first;
            continue;
        }
        uint32_t end = first + 1;
        while (end < 4 && sets[end]) ++end;
        uint32_t dynCount = (first == 0 && !staticSet0) ? 1u : 0u;
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, first, end - first,
                                sets + first, dynCount, dynCount ? &uniform : nullptr);
        first = end;
    }
    if (vertex) vkCmdBindVertexBuffers(cmd, 0, 1, &vertex, &vertexOffset);
    if (indices) vkCmdBindIndexBuffer(cmd, indices, 0, VK_INDEX_TYPE_UINT16);
    if (poseCount)
        ring::executePoseTasks(poseDst, poseTasks, poseCount, poseParents, poseTemplates);
    if (occlusion)
        occlusion->draw(cmd, multi, host, count, uint32_t(base));
    else if (multi)
        multi(cmd, count, host, 1, uint32_t(base), sizeof(*host), nullptr);
    else if (indirect)
        vkCmdDrawIndexedIndirect(cmd, indirect, indirectOffset, count, sizeof(VkDrawIndexedIndirectCommand));
    else if (indexed)
        vkCmdDrawIndexed(cmd, count, 1, 0, base, firstInstance);
    else
        vkCmdDraw(cmd, count, 1, firstVertex, firstInstance);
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

bool Recorder::hasWork() const noexcept {
    return head.load(std::memory_order_acquire) != localTail
        || acquiring.load(std::memory_order_acquire)
        || presenting.load(std::memory_order_acquire)
        || stopping.load(std::memory_order_acquire);
}

void Recorder::wake() {
    // Dekker sync: caller has already emitted a seq_cst fence after publishing work.
    // Synchronize via mutex only when parked, and notify outside the lock.
    if (parked.load(std::memory_order_relaxed)) {
        { std::lock_guard<std::mutex> lock(mutex); }
        available.notify_one();
    }
}

void Recorder::publish() {
    if (localHead == publishedHead) return;
    publishedHead = localHead;
    head.store(publishedHead, std::memory_order_release);
    std::atomic_thread_fence(std::memory_order_seq_cst);
    wake();
}

void Recorder::waitForSpace() {
    cachedTail = tail.load(std::memory_order_acquire);
    if (localHead - cachedTail < CAPACITY) return;
    publish();
    for (int i = 0; i < 64; ++i) {
        cpuPause();
        cachedTail = tail.load(std::memory_order_acquire);
        if (localHead - cachedTail < CAPACITY) return;
    }
    std::unique_lock<std::mutex> lock(mutex);
    spaceRequested.store(true, std::memory_order_relaxed);
    std::atomic_thread_fence(std::memory_order_seq_cst);
    cachedTail = tail.load(std::memory_order_acquire);
    if (localHead - cachedTail == CAPACITY) {
        progress.wait(lock, [this] {
            cachedTail = tail.load(std::memory_order_acquire);
            return localHead - cachedTail < CAPACITY;
        });
    }
    spaceRequested.store(false, std::memory_order_relaxed);
}

void Recorder::waitForDrain() {
    for (int i = 0; i < 64; ++i) {
        cpuPause();
        if (tail.load(std::memory_order_acquire) == publishedHead) return;
    }
    std::unique_lock<std::mutex> lock(mutex);
    flushRequested.store(true, std::memory_order_relaxed);
    std::atomic_thread_fence(std::memory_order_seq_cst);
    if (tail.load(std::memory_order_acquire) != publishedHead) {
        progress.wait(lock, [this] {
            return tail.load(std::memory_order_acquire) == publishedHead;
        });
    }
    flushRequested.store(false, std::memory_order_relaxed);
}

void Recorder::captureError() noexcept {
    std::lock_guard<std::mutex> lock(mutex);
    if (!error) error = std::current_exception();
    hasError.store(true, std::memory_order_release);
}

void Recorder::rethrowIfError() {
    if (!hasError.load(std::memory_order_acquire)) return;
    std::exception_ptr pending;
    {
        std::lock_guard<std::mutex> lock(mutex);
        pending = std::exchange(error, nullptr);
        hasError.store(false, std::memory_order_release);
    }
    if (pending) std::rethrow_exception(pending);
}

void Recorder::submit(const Submission &work) {
    if (!thread.joinable()) {
        submission = work;
        submission.run();
        return;
    }
    submission = work;
    presenting.store(true, std::memory_order_release);
    std::atomic_thread_fence(std::memory_order_seq_cst);
    wake();
}

Submission Recorder::finish() {
    if (!thread.joinable()) return submission;
    if (presenting.load(std::memory_order_acquire)) {
        std::unique_lock<std::mutex> lock(mutex);
        progress.wait(lock, [this] { return !presenting.load(std::memory_order_acquire); });
    }
    rethrowIfError();
    return submission;
}

// The previous present and this acquire access the same swapchain. Keep
// both on the same worker, in that order. The semaphore belongs to a frame
// whose fence the producer has already waited for.
void Recorder::open(const PassStart &start) {
    if (!thread.joinable()) {
        request = start;
        request.run();
        return;
    }
    request = start;
    acquiring.store(true, std::memory_order_release);
    std::atomic_thread_fence(std::memory_order_seq_cst);
    wake();
}

VkResult Recorder::receive(uint32_t &index) {
    if (!thread.joinable()) {
        index = request.index;
        return request.result;
    }
    if (acquiring.load(std::memory_order_acquire)) {
        std::unique_lock<std::mutex> lock(mutex);
        progress.wait(lock, [this] { return !acquiring.load(std::memory_order_acquire); });
    }
    rethrowIfError();
    index = request.index;
    return request.result;
}

void Recorder::start() {
    if (thread.joinable()) return;
    if (!ring) ring = std::make_unique<DrawCall[]>(CAPACITY);
    head.store(0, std::memory_order_relaxed);
    tail.store(0, std::memory_order_relaxed);
    localHead = publishedHead = cachedTail = localTail = 0;
    parked.store(false, std::memory_order_relaxed);
    flushRequested.store(false, std::memory_order_relaxed);
    spaceRequested.store(false, std::memory_order_relaxed);
    presenting.store(false, std::memory_order_relaxed);
    acquiring.store(false, std::memory_order_relaxed);
    stopping.store(false, std::memory_order_relaxed);
    hasError.store(false, std::memory_order_relaxed);
    error = nullptr;
    thread = std::thread(&Recorder::run, this);
}

void Recorder::push(const DrawCall &call, bool publishNow) {
    if (!thread.joinable()) {
        call.record();
        return;
    }
    if (localHead - cachedTail == CAPACITY) waitForSpace();
    ring[localHead & MASK] = call;
    ++localHead;
    if (publishNow || localHead - publishedHead == PUBLISH_BATCH) publish();
}

void Recorder::run() {
#ifdef __linux__
    pthread_setname_np(pthread_self(), "CesiumVK-Rec");
#elif defined(_WIN32)
    // Windows 10 1607 and later. Profilers and debuggers show the name.
    using Describe = HRESULT (WINAPI *)(HANDLE, PCWSTR);
    if (auto describe = reinterpret_cast<Describe>(reinterpret_cast<void (*)()>(
            GetProcAddress(GetModuleHandleW(L"kernel32.dll"), "SetThreadDescription"))))
        describe(GetCurrentThread(), L"CesiumVK-Rec");
#endif
    using Clock = std::chrono::steady_clock;
    constexpr auto SPIN_LIMIT = std::chrono::microseconds(35);
    for (;;) {
        // Read in reverse of producer's publish order (submit -> open -> push)
        // so observing later work guarantees visibility of earlier work.
        uint64_t h = head.load(std::memory_order_acquire);
        bool acq = acquiring.load(std::memory_order_acquire);
        bool pres = presenting.load(std::memory_order_acquire);

        if (pres) {
            try {
                submission.run();
            } catch (...) {
                captureError();
            }
            {
                std::lock_guard<std::mutex> lock(mutex);
                presenting.store(false, std::memory_order_release);
            }
            progress.notify_one();
            continue;
        }
        if (acq) {
            try {
                request.run();
            } catch (...) {
                captureError();
            }
            {
                std::lock_guard<std::mutex> lock(mutex);
                acquiring.store(false, std::memory_order_release);
            }
            progress.notify_one();
            continue;
        }
        if (h != localTail) {
            uint64_t end = std::min(h, localTail + DRAIN_CHUNK);
            if (!hasError.load(std::memory_order_relaxed)) {
                try {
                    for (uint64_t i = localTail; i < end; ++i) {
                        ring[i & MASK].record();
                    }
                } catch (...) {
                    captureError();
                    end = h;
                }
            } else {
                end = h;
            }
            localTail = end;
            tail.store(localTail, std::memory_order_release);
            std::atomic_thread_fence(std::memory_order_seq_cst);
            if (spaceRequested.load(std::memory_order_relaxed) ||
                (flushRequested.load(std::memory_order_relaxed) &&
                 localTail == head.load(std::memory_order_relaxed))) {
                { std::lock_guard<std::mutex> lock(mutex); }
                progress.notify_one();
            }
            continue;
        }
        if (stopping.load(std::memory_order_acquire)) return;

        // Adaptive spin (~35 us) before parking to avoid futex thrash between batches.
        auto spinStart = Clock::now();
        bool found = false;
        do {
            for (int i = 0; i < 64; ++i) {
                cpuPause();
                if (hasWork()) {
                    found = true;
                    break;
                }
            }
        } while (!found && (Clock::now() - spinStart) < SPIN_LIMIT);
        if (found) continue;

        std::unique_lock<std::mutex> lock(mutex);
        parked.store(true, std::memory_order_relaxed);
        std::atomic_thread_fence(std::memory_order_seq_cst);
        if (!hasWork()) {
            available.wait(lock, [this] { return hasWork(); });
        }
        parked.store(false, std::memory_order_relaxed);
    }
}

void Recorder::flush() {
    if (!thread.joinable()) return;
    if (publishedHead != tail.load(std::memory_order_acquire)) {
        waitForDrain();
    }
    cachedTail = publishedHead;
    if (hasError.load(std::memory_order_acquire)) {
        localHead = publishedHead;
        rethrowIfError();
    }
    // Avoid waking another CPU for a short pass or the final few draws.
    uint64_t from = publishedHead, to = localHead;
    localHead = publishedHead;
    for (uint64_t i = from; i < to; ++i) {
        ring[i & MASK].record();
    }
}

void Recorder::stop() {
    if (!thread.joinable()) return;
    if (presenting.load(std::memory_order_acquire)) {
        std::unique_lock<std::mutex> lock(mutex);
        progress.wait(lock, [this] { return !presenting.load(std::memory_order_acquire); });
    }
    if (acquiring.load(std::memory_order_acquire)) {
        std::unique_lock<std::mutex> lock(mutex);
        progress.wait(lock, [this] { return !acquiring.load(std::memory_order_acquire); });
    }
    if (publishedHead != tail.load(std::memory_order_acquire)) {
        waitForDrain();
    }
    cachedTail = publishedHead;
    uint64_t from = publishedHead, to = localHead;
    localHead = publishedHead;
    if (!hasError.load(std::memory_order_acquire)) {
        for (uint64_t i = from; i < to; ++i) {
            try {
                ring[i & MASK].record();
            } catch (...) {
                break;
            }
        }
    }
    stopping.store(true, std::memory_order_release);
    std::atomic_thread_fence(std::memory_order_seq_cst);
    wake();
    thread.join();
    stopping.store(false, std::memory_order_relaxed);
    parked.store(false, std::memory_order_relaxed);
    flushRequested.store(false, std::memory_order_relaxed);
    spaceRequested.store(false, std::memory_order_relaxed);
    hasError.store(false, std::memory_order_relaxed);
    error = nullptr;
    head.store(0, std::memory_order_relaxed);
    tail.store(0, std::memory_order_relaxed);
    localHead = publishedHead = cachedTail = localTail = 0;
}
} // namespace terrain
