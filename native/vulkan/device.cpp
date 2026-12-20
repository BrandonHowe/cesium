#include "backend.hpp"
#include <cstdio>
#include <cstdlib>
#include <limits>

namespace terrain {
uint32_t Renderer::memoryType(uint32_t mask, VkMemoryPropertyFlags flags) {
    for (uint32_t i = 0; i < memory.memoryTypeCount; ++i)
        if ((mask & (1u << i)) && (memory.memoryTypes[i].propertyFlags & flags) == flags) return i;
    throw std::runtime_error("No compatible Vulkan memory type");
}

Buffer Renderer::buffer(VkDeviceSize bytes, VkBufferUsageFlags use, bool host, bool cached) {
    Buffer b{};
    b.bytes = bytes;
    VkBufferCreateInfo info{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    info.size = bytes;
    info.usage = use;
    VK(vkCreateBuffer(device, &info, nullptr, &b.handle));
    try {
        VkMemoryRequirements needs{};
        vkGetBufferMemoryRequirements(device, b.handle, &needs);
        VkMemoryAllocateInfo alloc{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
        alloc.allocationSize = needs.size;
        alloc.memoryTypeIndex = memoryType(needs.memoryTypeBits, host ?
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT |
                    (cached ? VK_MEMORY_PROPERTY_HOST_CACHED_BIT : 0) :
                VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        // The CPU reads full screenshots sequentially. Avoid uncached
        // reads over the device bus when an ordinary staging heap exists.
        if (host && use == VK_BUFFER_USAGE_TRANSFER_DST_BIT) {
            constexpr auto readback = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
                    VK_MEMORY_PROPERTY_HOST_COHERENT_BIT | VK_MEMORY_PROPERTY_HOST_CACHED_BIT;
            for (uint32_t i = 0; i < memory.memoryTypeCount; ++i) {
                if ((needs.memoryTypeBits & (1u << i)) && (memory.memoryTypes[i].propertyFlags & readback) == readback) {
                    alloc.memoryTypeIndex = i;
                    break;
                }
            }
        }
        VK(vkAllocateMemory(device, &alloc, nullptr, &b.memory));
        VK(vkBindBufferMemory(device, b.handle, b.memory, 0));
        if (host) {
            void *data = nullptr;
            VK(vkMapMemory(device, b.memory, 0, VK_WHOLE_SIZE, 0, &data));
            b.data = static_cast<uint8_t *>(data);
            b.cached = (memory.memoryTypes[alloc.memoryTypeIndex].propertyFlags & VK_MEMORY_PROPERTY_HOST_CACHED_BIT) != 0;
        }
        return b;
    } catch (...) {
        destroy(b);
        throw;
    }
}

Image Renderer::image(uint32_t w, uint32_t h, uint32_t levels, VkFormat format, VkImageUsageFlags usage) {
    Image img{};
    img.width = w;
    img.height = h;
    img.levels = levels;
    VkImageCreateInfo spec{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    spec.imageType = VK_IMAGE_TYPE_2D;
    spec.format = format;
    spec.extent = {w, h, 1};
    spec.mipLevels = levels;
    spec.arrayLayers = 1;
    spec.samples = VK_SAMPLE_COUNT_1_BIT;
    spec.tiling = VK_IMAGE_TILING_OPTIMAL;
    spec.usage = usage;
    VK(vkCreateImage(device, &spec, nullptr, &img.handle));
    try {
        VkMemoryRequirements needs{};
        vkGetImageMemoryRequirements(device, img.handle, &needs);
        VkMemoryAllocateInfo alloc{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
        alloc.allocationSize = needs.size;
        alloc.memoryTypeIndex = memoryType(needs.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        VK(vkAllocateMemory(device, &alloc, nullptr, &img.memory));
        VK(vkBindImageMemory(device, img.handle, img.memory, 0));
        VkImageViewCreateInfo view{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
        view.image = img.handle;
        view.viewType = VK_IMAGE_VIEW_TYPE_2D;
        view.format = format;
        view.subresourceRange = {format == DEPTH ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT,
                                 0, levels, 0, 1};
        VK(vkCreateImageView(device, &view, nullptr, &img.view));
        return img;
    } catch (...) {
        destroy(img);
        throw;
    }
}

void Renderer::destroy(Buffer b) {
    if (b.data) vkUnmapMemory(device, b.memory);
    vkDestroyBuffer(device, b.handle, nullptr);
    vkFreeMemory(device, b.memory, nullptr);
}

void Renderer::destroy(Image img) {
    // A later texture can reuse the same handle. Retire each pool lazily,
    // only once its own fence has signaled.
    if (img.view) for (auto &f : frames) f.version = 0;
    vkDestroyImageView(device, img.view, nullptr);
    vkDestroyImage(device, img.handle, nullptr);
    vkFreeMemory(device, img.memory, nullptr);
}

void Renderer::createSurface(Display *display, Window window) {
    require(display && window, "No LWJGL X11 window");
    VkXlibSurfaceCreateInfoKHR spec{VK_STRUCTURE_TYPE_XLIB_SURFACE_CREATE_INFO_KHR};
    spec.dpy = display;
    spec.window = window;
    VK(vkCreateXlibSurfaceKHR(instance, &spec, nullptr, &surface));
}

std::string Renderer::init(Display *display, Window window, bool synchronized, bool swap, bool compact, bool hostMulti, bool materials, bool cull) {
    wantDirect = swap;
    vsync = synchronized;
    auto *extensionsGL = reinterpret_cast<const char *>(glGetString(GL_EXTENSIONS));
    fogDistance = extensionsGL && std::strstr(extensionsGL, "GL_NV_fog_distance");
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName = "Native Terrain";
    app.apiVersion = VK_API_VERSION_1_3;
    const char *extensions[] = {VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_XLIB_SURFACE_EXTENSION_NAME};
    VkInstanceCreateInfo create{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    create.pApplicationInfo = &app;
    const char *validation = "VK_LAYER_KHRONOS_validation";
    if (std::getenv("NT_VK_VALIDATION")) {
        create.enabledLayerCount = 1;
        create.ppEnabledLayerNames = &validation;
        std::fprintf(stderr, "[TerrainVK] Khronos validation requested\n");
    }
    create.enabledExtensionCount = 2;
    create.ppEnabledExtensionNames = extensions;
    VK(vkCreateInstance(&create, nullptr, &instance));
    createSurface(display, window);
    uint32_t n = 0;
    VK(vkEnumeratePhysicalDevices(instance, &n, nullptr));
    std::vector<VkPhysicalDevice> devices(n);
    VK(vkEnumeratePhysicalDevices(instance, &n, devices.data()));
    int best = -1;
    for (auto candidate : devices) {
        VkPhysicalDeviceProperties props{};
        vkGetPhysicalDeviceProperties(candidate, &props);
        if (props.apiVersion < VK_API_VERSION_1_3 || props.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU) continue;
        VkPhysicalDeviceVulkan13Features modern{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES};
        VkPhysicalDeviceFeatures2 supported{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
        supported.pNext = &modern;
        vkGetPhysicalDeviceFeatures2(candidate, &supported);
        if (!modern.dynamicRendering) continue;
        uint32_t count = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, &count, nullptr);
        std::vector<VkQueueFamilyProperties> queues(count);
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, &count, queues.data());
        for (uint32_t i = 0; i < count; ++i) {
            VkBool32 canPresent{};
            VK(vkGetPhysicalDeviceSurfaceSupportKHR(candidate, i, surface, &canPresent));
            if (!(queues[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) || !canPresent) continue;
            int score = props.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU ? 2 : 1;
            if (score > best) {
                physical = candidate;
                properties = props;
                family = i;
                timings.bits = queues[i].timestampValidBits;
                best = score;
                multiDraw = supported.features.multiDrawIndirect && props.limits.maxDrawIndirectCount >= 1024;
                drawLayers = multiDraw && supported.features.drawIndirectFirstInstance;
                wideLines = supported.features.wideLines;
                haveLogic = supported.features.logicOp;
            }
        }
    }
    require(physical, "No Vulkan 1.3 GPU with X11 presentation and dynamic rendering");
    vkGetPhysicalDeviceMemoryProperties(physical, &memory);
    float priority = 1;
    VkDeviceQueueCreateInfo q{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    q.queueFamilyIndex = family;
    q.queueCount = 1;
    q.pQueuePriorities = &priority;
    VkPhysicalDeviceFeatures features{};
    features.multiDrawIndirect = multiDraw;
    features.drawIndirectFirstInstance = drawLayers;
    features.wideLines = wideLines;
    features.logicOp = haveLogic;
    VkPhysicalDeviceVulkan13Features modern{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES};
    modern.dynamicRendering = VK_TRUE;
    // Some drivers execute a host list much more cheaply than thousands
    // of small indirect GPU commands. Keep indirect draws as the fallback.
    const char *deviceExtensions[] = {VK_KHR_SWAPCHAIN_EXTENSION_NAME, VK_EXT_MULTI_DRAW_EXTENSION_NAME};
    VkPhysicalDeviceMultiDrawFeaturesEXT hostDraws{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MULTI_DRAW_FEATURES_EXT};
    uint32_t extensionsCount = 0;
    VK(vkEnumerateDeviceExtensionProperties(physical, nullptr, &extensionsCount, nullptr));
    std::vector<VkExtensionProperties> exts(extensionsCount);
    VK(vkEnumerateDeviceExtensionProperties(physical, nullptr, &extensionsCount, exts.data()));
    for (auto &ext : exts) {
        if (!hostMulti || !drawLayers || std::strcmp(ext.extensionName, VK_EXT_MULTI_DRAW_EXTENSION_NAME) != 0) continue;
        VkPhysicalDeviceFeatures2 supported{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
        supported.pNext = &hostDraws;
        vkGetPhysicalDeviceFeatures2(physical, &supported);
        VkPhysicalDeviceMultiDrawPropertiesEXT limits{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MULTI_DRAW_PROPERTIES_EXT};
        VkPhysicalDeviceProperties2 props{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2};
        props.pNext = &limits;
        vkGetPhysicalDeviceProperties2(physical, &props);
        if (hostDraws.multiDraw && limits.maxMultiDrawCount >= 1024)
            modern.pNext = &hostDraws;
    }
    // Optional, per-frame texture table for consecutive model boxes.
    VkPhysicalDeviceDescriptorIndexingFeatures indexing{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DESCRIPTOR_INDEXING_FEATURES};
    VkPhysicalDeviceFeatures2 core{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, &indexing};
    vkGetPhysicalDeviceFeatures2(physical, &core);
    VkPhysicalDeviceDescriptorIndexingProperties limits{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DESCRIPTOR_INDEXING_PROPERTIES};
    VkPhysicalDeviceProperties2 props{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, &limits};
    vkGetPhysicalDeviceProperties2(physical, &props);
    materialTable = materials && core.features.shaderSampledImageArrayDynamicIndexing
            && indexing.descriptorBindingPartiallyBound
            && indexing.descriptorBindingSampledImageUpdateAfterBind
            && indexing.shaderSampledImageArrayNonUniformIndexing
            && properties.limits.maxBoundDescriptorSets >= 4
            && limits.maxPerStageDescriptorUpdateAfterBindSamplers >= MATERIALS + 2
            && limits.maxPerStageDescriptorUpdateAfterBindSampledImages >= MATERIALS + 2
            && limits.maxDescriptorSetUpdateAfterBindSamplers >= MATERIALS + 2
            && limits.maxDescriptorSetUpdateAfterBindSampledImages >= MATERIALS + 2
            && limits.maxPerStageUpdateAfterBindResources >= MATERIALS + 4
            && limits.maxUpdateAfterBindDescriptorsInAllPools >= MATERIALS * FRAMES;
    VkPhysicalDeviceDescriptorIndexingFeatures enabled{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DESCRIPTOR_INDEXING_FEATURES};
    if (materialTable) {
        std::fprintf(stderr, "[TerrainVK] indexed model textures enabled\n");
        enabled.pNext = &modern;
        enabled.descriptorBindingPartiallyBound = VK_TRUE;
        enabled.descriptorBindingSampledImageUpdateAfterBind = VK_TRUE;
        enabled.shaderSampledImageArrayNonUniformIndexing = VK_TRUE;
        features.shaderSampledImageArrayDynamicIndexing = VK_TRUE;
    }
    VkDeviceCreateInfo spec{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    spec.pNext = materialTable ? static_cast<void *>(&enabled) : &modern;
    spec.queueCreateInfoCount = 1;
    spec.pQueueCreateInfos = &q;
    spec.enabledExtensionCount = modern.pNext ? 2 : 1;
    spec.ppEnabledExtensionNames = deviceExtensions;
    spec.pEnabledFeatures = &features;
    VK(vkCreateDevice(physical, &spec, nullptr, &device));
    vkGetDeviceQueue(device, family, 0, &queue);
    if (modern.pNext) {
        multiCommand = reinterpret_cast<PFN_vkCmdDrawMultiIndexedEXT>(vkGetDeviceProcAddr(device, "vkCmdDrawMultiIndexedEXT"));
        if (multiCommand) std::fprintf(stderr, "[TerrainVK] VK_EXT_multi_draw enabled\n");
    }
    if (compact) {
        vocabulary = std::make_unique<Vocabulary>();
        dictionary = buffer(4 * Vocabulary::CAPACITY, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
    }
    createPipelines();
    clipTerrain = cull && multiCommand;
    if (clipTerrain) std::fprintf(stderr, "[TerrainVK] terrain clipping enabled\n");
    for (auto &f : frames) {
        createFrame(f);
        if (multiCommand) f.multi.resize(32768);
        if (clipTerrain) {
            f.views.resize(128);
            f.jobs.resize(2048);
        }
    }
    modelCache = buffer(4 << 20, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT, true);
    indices = buffer(16384 * 6 * sizeof(uint16_t), VK_BUFFER_USAGE_INDEX_BUFFER_BIT, true);
    auto *out = reinterpret_cast<uint16_t *>(indices.data);
    for (unsigned base = 0; base < 65536; base += 4)
        for (int i : {0, 1, 3, 1, 2, 3}) *out++ = uint16_t(base + i);
    rebuild();
    return properties.deviceName;
}

void Renderer::enableTiming() {
    if (!timings.bits) return;
    VkQueryPoolCreateInfo info{VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO};
    info.queryType = VK_QUERY_TYPE_TIMESTAMP;
    info.queryCount = Timings::QUERIES;
    for (auto &f : frames) VK(vkCreateQueryPool(device, &info, nullptr, &f.queries));
}

void Renderer::createFrame(Frame &f) {
    VkCommandPoolCreateInfo pool{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pool.queueFamilyIndex = family;
    pool.flags = VK_COMMAND_POOL_CREATE_TRANSIENT_BIT;
    VK(vkCreateCommandPool(device, &pool, nullptr, &f.pool));
    VkCommandBufferAllocateInfo cmd{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    cmd.commandPool = f.pool;
    cmd.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cmd.commandBufferCount = 1;
    VK(vkAllocateCommandBuffers(device, &cmd, &f.cmd));
    VkFenceCreateInfo fence{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    fence.flags = VK_FENCE_CREATE_SIGNALED_BIT;
    VK(vkCreateFence(device, &fence, nullptr, &f.fence));
    VkSemaphoreCreateInfo sem{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    VK(vkCreateSemaphore(device, &sem, nullptr, &f.acquired));
    VkDescriptorPoolSize sizes[] = {{VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC, 1},
                                    {VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 4096},
                                    {VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1}};
    VkDescriptorPoolCreateInfo desc{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
    desc.poolSizeCount = vocabulary ? 3 : 2;
    desc.pPoolSizes = sizes;
    desc.maxSets = 4097;
    VK(vkCreateDescriptorPool(device, &desc, nullptr, &f.descriptors));
    if (materialTable) {
        VkDescriptorPoolSize storage{VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, MATERIALS};
        desc.pPoolSizes = &storage;
        desc.poolSizeCount = 1;
        desc.maxSets = 1;
        desc.flags = VK_DESCRIPTOR_POOL_CREATE_UPDATE_AFTER_BIND_BIT;
        VK(vkCreateDescriptorPool(device, &desc, nullptr, &f.materialPool));
    }
    f.stream = createStream(false);
}

Buffer Renderer::createStream(bool cached) {
    return buffer(32 << 20, VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_VERTEX_BUFFER_BIT |
                  VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT, true, cached);
}

void Renderer::release(Frame &f) {
    for (auto &fn : f.garbage) fn();
    f.garbage.clear();
}

void Renderer::dropSwapchain() {
    displayed = nullptr;
    destroy(still.color);
    destroy(still.depth);
    still.color = still.depth = {};
    still.saved.clear();
    still.prior.clear();
    for (auto &f : frames) {
        destroy(f.offscreen);
        destroy(f.depth);
        destroy(f.snapshot);
        f.offscreen = f.color = f.depth = f.snapshot = {};
    }
    for (auto sem : finished) vkDestroySemaphore(device, sem, nullptr);
    finished.clear();
    for (auto view : swapViews) vkDestroyImageView(device, view, nullptr);
    swapViews.clear();
    swapImages.clear();
    vkDestroySwapchainKHR(device, swapchain, nullptr);
    swapchain = VK_NULL_HANDLE;
}

void Renderer::reconfigure(Display *display, Window window, bool synchronized) {
    if (frame) flush(false);
    finishSubmit();
    VK(vkDeviceWaitIdle(device));
    dropSwapchain();
    vkDestroySurfaceKHR(instance, surface, nullptr);
    surface = VK_NULL_HANDLE;
    createSurface(display, window);
    vsync = synchronized;
    rebuild();
}

void Renderer::rebuild() {
    finishSubmit();
    VK(vkDeviceWaitIdle(device));
    dropSwapchain();
    VkSurfaceCapabilitiesKHR caps{};
    VK(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(physical, surface, &caps));
    uint32_t count = 0;
    VK(vkGetPhysicalDeviceSurfaceFormatsKHR(physical, surface, &count, nullptr));
    std::vector<VkSurfaceFormatKHR> formats(count);
    VK(vkGetPhysicalDeviceSurfaceFormatsKHR(physical, surface, &count, formats.data()));
    auto fmt = std::find_if(formats.begin(), formats.end(), [](VkSurfaceFormatKHR f) {
        return f.format == COLOR && f.colorSpace == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR;
    });
    require(fmt != formats.end(), "Display requires an unsupported swapchain format");
    VK(vkGetPhysicalDeviceSurfacePresentModesKHR(physical, surface, &count, nullptr));
    std::vector<VkPresentModeKHR> modes(count);
    VK(vkGetPhysicalDeviceSurfacePresentModesKHR(physical, surface, &count, modes.data()));
    VkPresentModeKHR mode = VK_PRESENT_MODE_FIFO_KHR;
    if (!vsync) {
        for (auto preferred : {VK_PRESENT_MODE_IMMEDIATE_KHR, VK_PRESENT_MODE_MAILBOX_KHR})
            if (std::find(modes.begin(), modes.end(), preferred) != modes.end()) { mode = preferred; break; }
    }
    extent = caps.currentExtent;
    require(extent.width && extent.height && extent.width != UINT32_MAX, "Invalid display size");
    require(caps.supportedUsageFlags & VK_IMAGE_USAGE_TRANSFER_DST_BIT, "Swapchain cannot receive frames");
    VkSwapchainCreateInfoKHR spec{VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR};
    spec.surface = surface;
    spec.minImageCount = std::max(3u, caps.minImageCount);
    if (caps.maxImageCount) spec.minImageCount = std::min(caps.maxImageCount, spec.minImageCount);
    spec.imageFormat = fmt->format;
    spec.imageColorSpace = fmt->colorSpace;
    spec.imageExtent = extent;
    spec.imageArrayLayers = 1;
    constexpr VkImageUsageFlags drawUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
    directSwap = wantDirect && (caps.supportedUsageFlags & drawUsage) == drawUsage;
    spec.imageUsage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | (directSwap ? drawUsage : 0);
    spec.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
    spec.preTransform = caps.currentTransform;
    spec.compositeAlpha = (caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
        ? VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR : VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;
    spec.presentMode = mode;
    spec.clipped = directSwap ? VK_FALSE : VK_TRUE;
    VK(vkCreateSwapchainKHR(device, &spec, nullptr, &swapchain));
    VK(vkGetSwapchainImagesKHR(device, swapchain, &count, nullptr));
    swapImages.resize(count);
    VK(vkGetSwapchainImagesKHR(device, swapchain, &count, swapImages.data()));
    finished.resize(count);
    VkSemaphoreCreateInfo sem{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    for (auto &s : finished) VK(vkCreateSemaphore(device, &sem, nullptr, &s));
    if (directSwap) {
        swapViews.resize(count);
        for (size_t i = 0; i < count; ++i) {
            VkImageViewCreateInfo view{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
            view.viewType = VK_IMAGE_VIEW_TYPE_2D;
            view.format = COLOR;
            view.image = swapImages[i];
            view.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
            VK(vkCreateImageView(device, &view, nullptr, &swapViews[i]));
        }
    }
    for (auto &f : frames) {
        f.depth = image(extent.width, extent.height, 1, DEPTH,
                        VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
    }
    std::fprintf(stderr, "[TerrainVK] %ux%u swapchain images=%u present=%d indirect=%d direct=%d\n",
                 extent.width, extent.height, count, int(mode), int(multiDraw), int(directSwap));
    resize = false;
}

void Renderer::cleanup() {
    std::fprintf(stderr, "[TerrainVK] stationary hits=%llu writes=%llu misses=%llu\n",
        (unsigned long long)still.reads, (unsigned long long)still.writes, (unsigned long long)still.misses);
    recorder.stop();
    if (device) {
        vkDeviceWaitIdle(device);
        dropSwapchain();
        for (auto &f : frames) {
            release(f);
            vkDestroyDescriptorPool(device, f.materialPool, nullptr);
            vkDestroyDescriptorPool(device, f.descriptors, nullptr);
            vkDestroyCommandPool(device, f.pool, nullptr);
            vkDestroyQueryPool(device, f.queries, nullptr);
            vkDestroyFence(device, f.fence, nullptr);
            vkDestroySemaphore(device, f.acquired, nullptr);
            destroy(f.stream);
            destroy(f.alternate);
        }
        for (auto &entry : staticMeshes) destroy(entry.second.resident);
        for (auto &entry : lists)
            for (auto &mesh : entry.second) destroy(mesh.resident);
        if (skyLayers) std::fprintf(stderr, "[TerrainVK] deferred sky layers=%llu\n", (unsigned long long)skyLayers);
        if (switches) std::fprintf(stderr, "[TerrainVK] cached streams frames=%llu switches=%llu\n",
                (unsigned long long)hostFrames, (unsigned long long)switches);
        destroy(terrainHeap);
        destroy(dictionary);
        for (auto &p : targets) {
            destroy(p.second.color);
            destroy(p.second.depth);
        }
        for (auto &p : textures) destroy(p.second.image);
        destroy(indices);
        destroy(modelCache);
        destroy(labelBuffer);
        if (sweep.builds || sweep.panels) std::fprintf(stderr, "[TerrainVK] occlusion builds=%llu panels=%llu tested=%llu skipped=%llu total=%llu runs=%llu\n", (unsigned long long)sweep.builds, (unsigned long long)sweep.panels,
                (unsigned long long)sweep.checked,(unsigned long long)sweep.rejected,(unsigned long long)sweep.quads,(unsigned long long)sweep.splits);
        if (colorHints || lightHints || textureHints)
            std::fprintf(stderr, "[TerrainVK] model state checks=%lu/%lu/%lu\n", colorHints, lightHints, textureHints);
        if (filterChecks) std::fprintf(stderr, "[TerrainVK] sampler checks=%llu\n", (unsigned long long)filterChecks);
        if (labelBuilds) std::fprintf(stderr, "[TerrainVK] label hits=%llu builds=%llu releases=%llu\n",
                (unsigned long long) labelHits, (unsigned long long) labelBuilds, (unsigned long long) labelReleases);
        if (modelBytes) std::fprintf(stderr, "[TerrainVK] model bytes=%u hits=%llu builds=%llu\n", modelBytes,
                                    (unsigned long long)modelHits, (unsigned long long)modelMisses);
        for (auto &p : samplers) vkDestroySampler(device, p.second, nullptr);
        for (auto &p : pipelines) vkDestroyPipeline(device, p.second, nullptr);
        closeCompiler();
        vkDestroyPipelineCache(device, pipelineCache, nullptr);
        vkDestroyPipelineLayout(device, pipelineLayout, nullptr);
        vkDestroyDescriptorSetLayout(device, uniformLayout, nullptr);
        vkDestroyDescriptorSetLayout(device, textureLayout, nullptr);
        vkDestroyDescriptorSetLayout(device, materialLayout, nullptr);
        vkDestroyShaderModule(device, modelVertex, nullptr);
        vkDestroyShaderModule(device, modelFragment, nullptr);
        if (materialTable) std::fprintf(stderr, "[TerrainVK] texture joins=%llu\n", (unsigned long long)textureJoins);
        vkDestroyShaderModule(device, vertex, nullptr);
        vkDestroyShaderModule(device, packedVertex, nullptr);
        vkDestroyShaderModule(device, fragment, nullptr);
        vkDestroyShaderModule(device, clearVertex, nullptr);
        vkDestroyShaderModule(device, clearFragment, nullptr);
        vkDestroyDevice(device, nullptr);
        std::fprintf(stderr, "[TerrainVK] frames=%llu draw calls=%llu state reads=%llu pipelines=%zu\n",
                     (unsigned long long) submitted, (unsigned long long) draws, (unsigned long long) stateReads, pipelines.size());
    }
    if (instance) {
        vkDestroySurfaceKHR(instance, surface, nullptr);
        vkDestroyInstance(instance, nullptr);
    }
}
} // namespace terrain
