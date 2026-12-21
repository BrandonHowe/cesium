#pragma once

#include <vulkan/vulkan.h>
#include "ring.hpp"
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <exception>
#include <memory>
#include <mutex>
#include <thread>

namespace terrain {
namespace occlusion { struct Job; }

// Compact Vulkan 1.3 core dynamic raster/depth state promoted out of Pipeline.
struct DynamicState {
    uint8_t cull{};       // VkCullModeFlags
    uint8_t frontFace{};  // VkFrontFace
    uint8_t depthTest{};  // VkBool32
    uint8_t depthWrite{}; // VkBool32
    uint8_t depthOp{};    // VkCompareOp
    uint8_t depthBias{};  // VkBool32
    bool operator==(const DynamicState &rhs) const { return std::memcmp(this, &rhs, sizeof(*this)) == 0; }
    bool operator!=(const DynamicState &rhs) const { return !(*this == rhs); }
};
static_assert(sizeof(DynamicState) == 6, "dynamic state equality requires no padding");

enum DynamicBit : uint8_t {
    DYN_CULL        = 1u << 0,
    DYN_FRONT_FACE  = 1u << 1,
    DYN_DEPTH_TEST  = 1u << 2,
    DYN_DEPTH_WRITE = 1u << 3,
    DYN_DEPTH_OP    = 1u << 4,
    DYN_DEPTH_BIAS  = 1u << 5,
    DYN_ALL         = 0x3fu
};

// The producer owns the GL context, mapped streams and resource lifetime.
// Only immutable Vulkan handles and value types cross to the recorder.
struct DrawCall {
    VkCommandBuffer cmd{};
    VkPipelineLayout layout{};
    VkPipeline pipeline{};
    VkViewport viewport{};
    VkRect2D scissor{};
    float width{}, units{}, factor{};
    VkDescriptorSet sets[4]{};
    uint32_t uniform{};
    VkBuffer vertex{}, indices{}, indirect{};
    VkDeviceSize vertexOffset{}, indirectOffset{};
    PFN_vkCmdDrawMultiIndexedEXT multi{};
    const VkMultiDrawIndexedInfoEXT *host{};
    const occlusion::Job *occlusion{};
    uint8_t *poseDst{};
    const ring::PoseTask *poseTasks{};
    const ring::PoseParent *poseParents{};
    const ring::PoseTemplate *poseTemplates{};
    uint32_t poseCount{};
    uint32_t count{};
    int32_t base{};
    uint32_t firstVertex{};
    uint32_t firstInstance{};
    float depthValue{};
    DynamicState dynamic{};
    uint8_t dynamicMask{};
    bool indexed{}, clearDepth{}, staticSet0{};
    void record() const;
};

// Immutable handoff of an ended command buffer and one acquired image.
// All fields that Vulkan takes by pointer are stored in the job itself.
struct Submission {
    VkQueue queue{};
    VkCommandBuffer cmd{};
    VkFence fence{};
    VkSemaphore acquired{}, ready{};
    VkPipelineStageFlags stage{};
    VkSwapchainKHR swapchain{};
    uint32_t index{};
    bool timed{};
    uint64_t duration{};
    VkResult result{};
    void run();
};

// The first swapchain pass can open on the recording thread. The two
// arrays stay fixed until the owner joins the worker before a rebuild.
struct PassStart {
    VkDevice device;
    VkSwapchainKHR swapchain;
    VkSemaphore semaphore;
    VkCommandBuffer cmd;
    VkExtent2D extent;
    const VkImage *images;
    const VkImageView *views;
    VkImage fallback;
    VkRenderingAttachmentInfo color, depth;
    uint32_t index{};
    VkResult result{};
    void run();
};

// One producer, one consumer. Lock-free SPSC ring buffer with cache-line-isolated
// head/tail indices, batched publishing, adaptive spin before parking, and
// worker-to-client exception propagation.
class Recorder {
    static constexpr size_t CAPACITY = 2048;
    static constexpr size_t MASK = CAPACITY - 1;
    static constexpr size_t PUBLISH_BATCH = 96;
    static constexpr uint64_t DRAIN_CHUNK = 64;
    static_assert((CAPACITY & MASK) == 0, "CAPACITY must be a power of two");

    std::unique_ptr<DrawCall[]> ring;
    std::thread thread;

    // Producer-owned cache line.
    alignas(64) std::atomic<uint64_t> head{0};
    uint64_t localHead{0};
    uint64_t publishedHead{0};
    uint64_t cachedTail{0};

    // Consumer-owned cache line.
    alignas(64) std::atomic<uint64_t> tail{0};
    uint64_t localTail{0};

    // Cold synchronization & async handoff state.
    alignas(64) std::atomic<bool> parked{false};
    std::atomic<bool> flushRequested{false};
    std::atomic<bool> spaceRequested{false};
    std::atomic<bool> presenting{false};
    std::atomic<bool> acquiring{false};
    std::atomic<bool> stopping{false};
    std::atomic<bool> hasError{false};

    std::mutex mutex;
    std::condition_variable available, progress;
    PassStart request{};
    Submission submission{};
    std::exception_ptr error;

    bool hasWork() const noexcept;
    void wake();
    void publish();
    void waitForSpace();
    void waitForDrain();
    void captureError() noexcept;
    void rethrowIfError();
    void run();

public:
    ~Recorder() { stop(); }
    void start();
    bool threaded() const noexcept { return thread.joinable(); }
    void push(const DrawCall &call, bool publishNow = false);
    void flush();
    void submit(const Submission &work);
    Submission finish();
    void open(const PassStart &start);
    VkResult receive(uint32_t &index);
    void stop();
};
} // namespace terrain
