#pragma once

#include <vulkan/vulkan.h>
#include <array>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <thread>

namespace terrain {
namespace occlusion { struct Job; }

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
    uint32_t count{};
    int32_t base{};
    bool indexed{}, clearDepth{};
    float depthValue{};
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

// One producer, one consumer. Transfer ownership of the active command
// buffer in batches. The producer joins it before any non-draw command.
// No outstanding command buffer survives a frame or a framebuffer switch.
class Recorder {
    static constexpr size_t BATCH = 24, QUEUE = 16;
    std::array<std::array<DrawCall, BATCH>, QUEUE> calls;
    std::thread thread;
    std::mutex mutex;
    std::condition_variable available, progress;
    uint64_t written{}, completed{}, drained{};
    size_t partial{};
    bool stopping{}, presenting{}, acquiring{};
    PassStart request{};
    Submission submission;
    void run();

public:
    ~Recorder() { stop(); }
    void start();
    void push(const DrawCall &call);
    void flush();
    void submit(const Submission &work);
    Submission finish();
    void open(const PassStart &start);
    VkResult receive(uint32_t &index);
    void stop();
};
} // namespace terrain
