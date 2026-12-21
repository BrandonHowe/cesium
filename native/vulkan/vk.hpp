#pragma once
// Linux links the Vulkan loader. Windows loads vulkan-1.dll at startup, so a
// missing loader keeps OpenGL, and calls go through the pointers below.
#ifdef _WIN32
#define VK_USE_PLATFORM_WIN32_KHR
#define VK_NO_PROTOTYPES
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <vulkan/vulkan.h>

// Instance commands come from vkGetInstanceProcAddr, the rest from the device.
// Cleanup needs the first two even if a later lookup fails.
#define CESIUM_VK_INSTANCE_FUNCTIONS(X) \
    X(vkDestroyInstance) X(vkDestroySurfaceKHR) X(vkCreateDevice) X(vkCreateWin32SurfaceKHR) \
    X(vkEnumerateDeviceExtensionProperties) X(vkEnumeratePhysicalDevices) X(vkGetDeviceProcAddr) \
    X(vkGetPhysicalDeviceFeatures2) X(vkGetPhysicalDeviceMemoryProperties) X(vkGetPhysicalDeviceProperties) \
    X(vkGetPhysicalDeviceProperties2) X(vkGetPhysicalDeviceQueueFamilyProperties) \
    X(vkGetPhysicalDeviceSurfaceCapabilitiesKHR) X(vkGetPhysicalDeviceSurfaceFormatsKHR) \
    X(vkGetPhysicalDeviceSurfacePresentModesKHR) X(vkGetPhysicalDeviceSurfaceSupportKHR)
#define CESIUM_VK_DEVICE_FUNCTIONS(X) \
    X(vkAcquireNextImageKHR) X(vkAllocateCommandBuffers) X(vkAllocateDescriptorSets) X(vkAllocateMemory) \
    X(vkBeginCommandBuffer) X(vkBindBufferMemory) X(vkBindImageMemory) X(vkCmdBeginRendering) \
    X(vkCmdBindDescriptorSets) X(vkCmdBindIndexBuffer) X(vkCmdBindPipeline) X(vkCmdBindVertexBuffers) \
    X(vkCmdBlitImage) X(vkCmdClearAttachments) X(vkCmdClearColorImage) X(vkCmdCopyBuffer) \
    X(vkCmdCopyBufferToImage) X(vkCmdCopyImage) X(vkCmdCopyImageToBuffer) X(vkCmdDraw) X(vkCmdDrawIndexed) \
    X(vkCmdDrawIndexedIndirect) X(vkCmdEndRendering) X(vkCmdPipelineBarrier) X(vkCmdPushConstants) \
    X(vkCmdResetQueryPool) X(vkCmdSetCullMode) X(vkCmdSetDepthBias) X(vkCmdSetDepthBiasEnable) \
    X(vkCmdSetDepthCompareOp) X(vkCmdSetDepthTestEnable) X(vkCmdSetDepthWriteEnable) X(vkCmdSetFrontFace) \
    X(vkCmdSetLineWidth) X(vkCmdSetScissor) X(vkCmdSetViewport) X(vkCmdWriteTimestamp) X(vkCreateBuffer) \
    X(vkCreateCommandPool) X(vkCreateDescriptorPool) X(vkCreateDescriptorSetLayout) X(vkCreateFence) \
    X(vkCreateGraphicsPipelines) X(vkCreateImage) X(vkCreateImageView) X(vkCreatePipelineCache) \
    X(vkCreatePipelineLayout) X(vkCreateQueryPool) X(vkCreateSampler) X(vkCreateSemaphore) \
    X(vkCreateShaderModule) X(vkCreateSwapchainKHR) X(vkDestroyBuffer) X(vkDestroyCommandPool) \
    X(vkDestroyDescriptorPool) X(vkDestroyDescriptorSetLayout) X(vkDestroyDevice) X(vkDestroyFence) \
    X(vkDestroyImage) X(vkDestroyImageView) X(vkDestroyPipeline) X(vkDestroyPipelineCache) \
    X(vkDestroyPipelineLayout) X(vkDestroyQueryPool) X(vkDestroySampler) X(vkDestroySemaphore) \
    X(vkDestroyShaderModule) X(vkDestroySwapchainKHR) X(vkDeviceWaitIdle) X(vkEndCommandBuffer) \
    X(vkFreeMemory) X(vkGetBufferMemoryRequirements) X(vkGetDeviceQueue) X(vkGetImageMemoryRequirements) \
    X(vkGetQueryPoolResults) X(vkGetSwapchainImagesKHR) X(vkMapMemory) X(vkQueuePresentKHR) X(vkQueueSubmit) \
    X(vkQueueWaitIdle) X(vkResetCommandPool) X(vkResetDescriptorPool) X(vkResetFences) X(vkUnmapMemory) \
    X(vkUpdateDescriptorSets) X(vkWaitForFences)

#define CESIUM_VK_DECLARE(name) extern PFN_##name name;
CESIUM_VK_INSTANCE_FUNCTIONS(CESIUM_VK_DECLARE)
CESIUM_VK_DEVICE_FUNCTIONS(CESIUM_VK_DECLARE)
extern PFN_vkCreateInstance vkCreateInstance;
#undef CESIUM_VK_DECLARE
#else
#include <vulkan/vulkan.h>
#endif
