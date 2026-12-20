#include "recorder.hpp"
#include <atomic>
#include <cassert>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <stdexcept>
#include <string>
#include <thread>
#ifdef __linux__
#include <pthread.h>
#endif

// Exercise both serial fallback and the real lock-free SPSC recording thread,
// replacing only the device entry points. Counters are verified after join/flush.
namespace {
uint32_t draws, clears, submissions, presented, acquired;
uint32_t bindCalls, set0Binds, set1Binds, set2Binds, set3Binds, staticSet0Binds, multiDrawCalls;
uint32_t dynCullCalls, dynFrontCalls, dynDepthTestCalls, dynDepthWriteCalls, dynDepthOpCalls, dynDepthBiasCalls;
uint8_t lastCull, lastFront, lastDepthTest, lastDepthWrite, lastDepthOp, lastDepthBias;
bool expectWorkerName = false;
bool sawWorkerName = false;
bool failNextDraw = false;
bool failNextPassStart = false;
bool failNextSubmit = false;
bool entityMode = false;
uint32_t failSubmitAt = 128;

const auto handle0 = reinterpret_cast<VkDescriptorSet>(uintptr_t{1});
const auto handle1 = reinterpret_cast<VkDescriptorSet>(uintptr_t{2});
const auto handle2 = reinterpret_cast<VkDescriptorSet>(uintptr_t{3});
const auto handle3 = reinterpret_cast<VkDescriptorSet>(uintptr_t{4});

void checkThreadName() {
#ifdef __linux__
    if (!expectWorkerName || sawWorkerName) return;
    char name[32]{};
    pthread_getname_np(pthread_self(), name, sizeof(name));
    if (std::strcmp(name, "TerrainVK-Rec") == 0) sawWorkerName = true;
#endif
}
} // namespace

VKAPI_ATTR void VKAPI_CALL vkCmdClearAttachments(VkCommandBuffer, uint32_t n, const VkClearAttachment *clear,
                                                 uint32_t m, const VkClearRect *area) {
    assert(n == 1 && m == 1 && clear->aspectMask == VK_IMAGE_ASPECT_DEPTH_BIT);
    assert(draws == clears * 17);
    assert(clear->clearValue.depthStencil.depth == ((clears & 1) ? .25f : 1.f));
    assert(area->rect.extent.width == draws + 1 && area->rect.extent.height == 721);
    assert(!area->rect.offset.x && !area->rect.offset.y && !area->baseArrayLayer && area->layerCount == 1);
    ++clears;
}

VKAPI_ATTR void VKAPI_CALL vkCmdSetCullMode(VkCommandBuffer, VkCullModeFlags mode) {
    lastCull = uint8_t(mode);
    ++dynCullCalls;
}

VKAPI_ATTR void VKAPI_CALL vkCmdSetFrontFace(VkCommandBuffer, VkFrontFace face) {
    lastFront = uint8_t(face);
    ++dynFrontCalls;
}

VKAPI_ATTR void VKAPI_CALL vkCmdSetDepthTestEnable(VkCommandBuffer, VkBool32 enable) {
    lastDepthTest = uint8_t(enable);
    ++dynDepthTestCalls;
}

VKAPI_ATTR void VKAPI_CALL vkCmdSetDepthWriteEnable(VkCommandBuffer, VkBool32 enable) {
    lastDepthWrite = uint8_t(enable);
    ++dynDepthWriteCalls;
}

VKAPI_ATTR void VKAPI_CALL vkCmdSetDepthCompareOp(VkCommandBuffer, VkCompareOp op) {
    lastDepthOp = uint8_t(op);
    ++dynDepthOpCalls;
}

VKAPI_ATTR void VKAPI_CALL vkCmdSetDepthBiasEnable(VkCommandBuffer, VkBool32 enable) {
    lastDepthBias = uint8_t(enable);
    ++dynDepthBiasCalls;
}

VKAPI_ATTR void VKAPI_CALL vkCmdBindDescriptorSets(
        VkCommandBuffer, VkPipelineBindPoint point, VkPipelineLayout, uint32_t first,
        uint32_t count, const VkDescriptorSet *sets, uint32_t n, const uint32_t *offset) {
    assert(point == VK_PIPELINE_BIND_POINT_GRAPHICS);
    assert(first < 4 && count >= 1 && first + count <= 4);
    if (first == 0) {
        if (entityMode) {
            assert(n == 0 && offset == nullptr);
            ++staticSet0Binds;
        } else {
            assert(n == 1 && *offset == draws);
        }
    } else {
        assert(n == 0 && offset == nullptr);
    }
    const VkDescriptorSet expected[4] = {handle0, handle1, handle2, handle3};
    for (uint32_t i = 0; i < count; ++i) {
        uint32_t slot = first + i;
        assert(sets[i] == expected[slot]);
        if (slot == 0) ++set0Binds;
        else if (slot == 1) ++set1Binds;
        else if (slot == 2) ++set2Binds;
        else if (slot == 3) ++set3Binds;
    }
    ++bindCalls;
}

VKAPI_ATTR void VKAPI_CALL vkCmdDraw(VkCommandBuffer, uint32_t vertices, uint32_t instances,
                                     uint32_t first, uint32_t base) {
    checkThreadName();
    if (failNextDraw) {
        failNextDraw = false;
        throw std::runtime_error("injected draw failure");
    }
    if (entityMode) {
        assert(vertices == 12 && instances == 1 && first == 400 && base == 77);
        ++draws;
        return;
    }
    assert(!(draws & 1) && vertices == draws + 1 && instances == 1 && first == 0 && base == 0);
    ++draws;
}

VKAPI_ATTR void VKAPI_CALL vkCmdDrawIndexed(VkCommandBuffer, uint32_t indices, uint32_t instances,
                                            uint32_t first, int32_t offset, uint32_t base) {
    checkThreadName();
    if (failNextDraw) {
        failNextDraw = false;
        throw std::runtime_error("injected indexed draw failure");
    }
    if (entityMode) {
        assert(indices == 36 && instances == 1 && first == 0 && offset == 512 && base == 88);
        ++draws;
        return;
    }
    assert((draws & 1) && indices == draws + 1 && instances == 1 && first == 0 && base == 0);
    assert(offset == -int32_t(draws));
    ++draws;
}

static VKAPI_ATTR void VKAPI_CALL fakeMultiDrawIndexed(
        VkCommandBuffer, uint32_t drawCount, const VkMultiDrawIndexedInfoEXT *info,
        uint32_t instanceCount, uint32_t firstInstance, uint32_t stride, const int32_t *vertexOffset) {
    assert(entityMode && drawCount == 3 && instanceCount == 1 && firstInstance == 99);
    assert(stride == sizeof(VkMultiDrawIndexedInfoEXT) && vertexOffset == nullptr);
    assert(info[0].indexCount == 36 && info[0].vertexOffset == 100);
    assert(info[1].indexCount == 72 && info[1].vertexOffset == 200);
    assert(info[2].indexCount == 6  && info[2].vertexOffset == 300);
    ++multiDrawCalls;
    ++draws;
}

VKAPI_ATTR VkResult VKAPI_CALL vkQueueSubmit(VkQueue, uint32_t count, const VkSubmitInfo *work, VkFence) {
    checkThreadName();
    if (failNextSubmit) {
        failNextSubmit = false;
        throw std::runtime_error("injected submit failure");
    }
    assert(count == 1 && work->commandBufferCount == 1 && work->signalSemaphoreCount == 1);
    assert(work->waitSemaphoreCount == (submissions & 1));
    if (work->waitSemaphoreCount)
        assert(*work->pWaitDstStageMask == VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT);
    return submissions++ == failSubmitAt ? VK_ERROR_DEVICE_LOST : VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkQueuePresentKHR(VkQueue, const VkPresentInfoKHR *info) {
    assert(info->swapchainCount == 1 && info->waitSemaphoreCount == 1);
    assert(*info->pImageIndices == presented && submissions == presented + 1);
    return ++presented % 7 ? VK_SUCCESS : VK_SUBOPTIMAL_KHR;
}

void terrain::PassStart::run() {
    checkThreadName();
    if (failNextPassStart) {
        failNextPassStart = false;
        throw std::runtime_error("injected pass start failure");
    }
    assert(presented == acquired + 1);
    index = ++acquired;
    result = index % 5 ? VK_SUCCESS : VK_ERROR_OUT_OF_DATE_KHR;
}

int main() {
    terrain::Recorder recorder;
    uint32_t sent = 0;
    uint32_t expSet0 = 0, expSet1 = 0, expSet2 = 0, expSet3 = 0, expBindCalls = 0;
    uint32_t expCull = 0, expFront = 0, expDepthTest = 0, expDepthWrite = 0, expDepthOp = 0, expDepthBias = 0;

    auto push = [&](uint32_t count) {
        while (count--) {
            if (sent % 17 == 0) {
                terrain::DrawCall clear;
                clear.clearDepth = true;
                clear.depthValue = ((sent / 17) & 1) ? .25f : 1.f;
                clear.scissor = {{0, 0}, {sent + 1, 721}};
                recorder.push(clear);
            }
            terrain::DrawCall call;
            // Exercise all fine-grained descriptor set binding combinations:
            // 0: {0}               -> 1 call
            // 1: {0, 1}            -> 1 call (diffuse changed, lightmap NOT rebound)
            // 2: {0, 2}            -> 2 calls (lightmap changed, diffuse NOT rebound)
            // 3: {0, 1, 2}         -> 1 call
            // 4: {0, 3}            -> 2 calls (material table bound without set 1/2)
            // 5: {0, 1, 2, 3}      -> 1 call
            call.sets[0] = handle0;
            ++expSet0;
            switch (sent % 6) {
            case 0: ++expBindCalls; break;
            case 1: call.sets[1] = handle1; ++expSet1; ++expBindCalls; break;
            case 2: call.sets[2] = handle2; ++expSet2; expBindCalls += 2; break;
            case 3: call.sets[1] = handle1; call.sets[2] = handle2; ++expSet1; ++expSet2; ++expBindCalls; break;
            case 4: call.sets[3] = handle3; ++expSet3; expBindCalls += 2; break;
            case 5: call.sets[1] = handle1; call.sets[2] = handle2; call.sets[3] = handle3;
                    ++expSet1; ++expSet2; ++expSet3; ++expBindCalls; break;
            }
            // Exercise selective Vulkan 1.3 dynamic states via dynamicMask.
            uint8_t mask = (sent % 9 == 0) ? uint8_t(terrain::DYN_ALL) : uint8_t(1u << (sent % 6));
            if (sent % 7 == 0) mask = 0; // unchanged draw: zero vkCmdSet* calls
            call.dynamicMask = mask;
            call.dynamic.cull = uint8_t(sent % 4);
            call.dynamic.frontFace = uint8_t(sent & 1);
            call.dynamic.depthTest = uint8_t((sent >> 1) & 1);
            call.dynamic.depthWrite = uint8_t((sent >> 2) & 1);
            call.dynamic.depthOp = uint8_t(sent % 8);
            call.dynamic.depthBias = uint8_t((sent >> 3) & 1);
            if (mask & terrain::DYN_CULL)        ++expCull;
            if (mask & terrain::DYN_FRONT_FACE)  ++expFront;
            if (mask & terrain::DYN_DEPTH_TEST)  ++expDepthTest;
            if (mask & terrain::DYN_DEPTH_WRITE) ++expDepthWrite;
            if (mask & terrain::DYN_DEPTH_OP)    ++expDepthOp;
            if (mask & terrain::DYN_DEPTH_BIAS)  ++expDepthBias;

            call.uniform = sent;
            call.indexed = sent & 1;
            call.base = -int32_t(sent);
            call.count = ++sent;
            recorder.push(call);
        }
    };

    auto verifyCounters = [&] {
        assert(draws == sent);
        assert(set0Binds == expSet0 && set1Binds == expSet1 && set2Binds == expSet2 && set3Binds == expSet3);
        assert(bindCalls == expBindCalls);
        assert(dynCullCalls == expCull && dynFrontCalls == expFront);
        assert(dynDepthTestCalls == expDepthTest && dynDepthWriteCalls == expDepthWrite);
        assert(dynDepthOpCalls == expDepthOp && dynDepthBiasCalls == expDepthBias);
    };

    // 1. Serial fallback (before start())
    push(113);
    recorder.flush();
    verifyCounters();

    // 2. Threaded lock-free SPSC stress: bursts, wrap-around, async submit/open, idle park/wake
    expectWorkerName = true;
    recorder.start();
    for (uint32_t round = 0; round < 128; ++round) {
        if (round == 3 || round == 64) {
            // Let the worker finish its ~35 us adaptive spin and park on condvar.
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        push((round * 97) % 2560);
        recorder.flush();
        verifyCounters();

        terrain::Submission work;
        work.index = round;
        if (round & 1) work.stage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        recorder.submit(work);
        recorder.open({});
        // Push both short (< PUBLISH_BATCH) and long (> PUBLISH_BATCH) batches while open() is queued
        // to prove submit -> open -> draw ordering never violates happens-before.
        push(round & 1 ? 149 : 49);
        auto complete = recorder.finish();
        assert(complete.index == round && complete.result == ((round + 1) % 7 ? VK_SUCCESS : VK_SUBOPTIMAL_KHR));
        uint32_t next = 0;
        auto result = recorder.receive(next);
        assert(next == round + 1 && result == (next % 5 ? VK_SUCCESS : VK_ERROR_OUT_OF_DATE_KHR));
        recorder.flush();
        verifyCounters();
    }
#ifdef __linux__
    assert(sawWorkerName);
#endif

    // 3. Submit returning VK_ERROR_DEVICE_LOST
    recorder.submit({});
    assert(recorder.finish().result == VK_ERROR_DEVICE_LOST && presented == 128);

    // 4. Exception propagation from worker to client (draw, pass start, submit)
    {
        // 4a. Draw failure on worker thread (> PUBLISH_BATCH so worker definitely records it)
        failNextDraw = true;
        terrain::DrawCall bad{};
        bad.count = sent + 1;
        bad.indexed = false;
        // Push 128 copies so the batch is published to the worker.
        for (int i = 0; i < 128; ++i) recorder.push(bad);
        bool caught = false;
        try {
            recorder.flush();
        } catch (const std::runtime_error &e) {
            caught = std::string(e.what()) == "injected draw failure";
        }
        assert(caught);
        // Recorder must still be healthy after propagating the error!
        push(200);
        recorder.flush();
        verifyCounters();
    }
    {
        // 4b. PassStart failure on worker thread -> caught in receive()
        failNextPassStart = true;
        recorder.open({});
        uint32_t unused = 0;
        bool caught = false;
        try {
            recorder.receive(unused);
        } catch (const std::runtime_error &e) {
            caught = std::string(e.what()) == "injected pass start failure";
        }
        assert(caught);
    }
    {
        // 4c. Submission failure on worker thread -> caught in finish()
        failNextSubmit = true;
        recorder.submit({});
        bool caught = false;
        try {
            recorder.finish();
        } catch (const std::runtime_error &e) {
            caught = std::string(e.what()) == "injected submit failure";
        }
        assert(caught);
    }

    // 5. Large multi-wrap burst (20503 draws > 10x ring capacity) drained cleanly by stop()
    push(20503);
    recorder.stop();
    verifyCounters();
    assert(clears == (sent + 16) / 17);
    assert(lastCull < 4 && lastFront < 2 && lastDepthTest < 2 && lastDepthWrite < 2 && lastDepthOp < 8 && lastDepthBias < 2);

    // 6. Entity bindless staticSet0 + firstVertex/firstInstance + vkCmdDrawMultiIndexedEXT
    entityMode = true;
    recorder.start();
    {
        VkMultiDrawIndexedInfoEXT infos[3] = {
            {0, 36, 100}, {0, 72, 200}, {0, 6, 300}
        };
        terrain::DrawCall multiCall{};
        multiCall.staticSet0 = true;
        multiCall.sets[0] = handle0;
        multiCall.sets[2] = handle2;
        multiCall.sets[3] = handle3;
        multiCall.multi = fakeMultiDrawIndexed;
        multiCall.host = infos;
        multiCall.count = 3;
        multiCall.base = 99;
        recorder.push(multiCall);

        terrain::DrawCall idxCall{};
        idxCall.indexed = true;
        idxCall.count = 36;
        idxCall.base = 512;
        idxCall.firstInstance = 88;
        recorder.push(idxCall);

        terrain::DrawCall nonIdxCall{};
        nonIdxCall.indexed = false;
        nonIdxCall.count = 12;
        nonIdxCall.firstVertex = 400;
        nonIdxCall.firstInstance = 77;
        recorder.push(nonIdxCall);
    }
    recorder.stop();
    entityMode = false;
    assert(staticSet0Binds == 1 && multiDrawCalls == 1 && draws == sent + 3);
    std::printf("PASS %u ordered draws, dynamic states, fine-grained binds, staticSet0 multi-draw, wraparound, exceptions and shutdown\n", draws);
}
