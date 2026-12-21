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
    // A later texture can reuse the same handle. Retire each per-frame pool lazily,
    // only once its own fence has signaled.
    if (img.view) for (auto &f : frames) f.version = 0;
    vkDestroyImageView(device, img.view, nullptr);
    vkDestroyImage(device, img.handle, nullptr);
    vkFreeMemory(device, img.memory, nullptr);
}

void Renderer::createSurface(uint64_t display, uint64_t window) {
    surface = platform::createSurface(instance, display, window);
}

std::string Renderer::init(uint64_t display, uint64_t window, bool synchronized, bool swap, bool compact, bool hostMulti, bool materials, bool cull) {
    wantDirect = swap;
    vsync = synchronized;
    platform::loadGL();
    platform::loadVulkan();
    auto *extensionsGL = reinterpret_cast<const char *>(glGetString(GL_EXTENSIONS));
    fogDistance = extensionsGL && std::strstr(extensionsGL, "GL_NV_fog_distance");
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName = "Cesium";
    app.apiVersion = VK_API_VERSION_1_3;
    const char *extensions[] = {VK_KHR_SURFACE_EXTENSION_NAME, platform::surfaceExtension};
    VkInstanceCreateInfo create{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    create.pApplicationInfo = &app;
    const char *validation = "VK_LAYER_KHRONOS_validation";
    if (std::getenv("CESIUM_VK_VALIDATION")) {
        create.enabledLayerCount = 1;
        create.ppEnabledLayerNames = &validation;
        std::fprintf(stderr, "[CesiumVK] Khronos validation requested\n");
    }
    create.enabledExtensionCount = 2;
    create.ppEnabledExtensionNames = extensions;
    VK(vkCreateInstance(&create, nullptr, &instance));
    platform::loadInstance(instance);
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
    require(physical, "No Vulkan 1.3 GPU with window presentation and dynamic rendering");
    vkGetPhysicalDeviceMemoryProperties(physical, &memory);

    // Query Vulkan 1.1 / 1.2 / 1.3 features via Vulkan11/12/13 structs (never mix
    // legacy DescriptorIndexingFeatures with Vulkan12Features).
    VkPhysicalDeviceVulkan11Features sup11{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES};
    VkPhysicalDeviceVulkan12Features sup12{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES};
    VkPhysicalDeviceVulkan13Features sup13{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES};
    VkPhysicalDeviceFeatures2 sup{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
    sup.pNext = &sup11;
    sup11.pNext = &sup12;
    sup12.pNext = &sup13;
    vkGetPhysicalDeviceFeatures2(physical, &sup);

    VkPhysicalDeviceDescriptorIndexingProperties indexingProps{
        VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DESCRIPTOR_INDEXING_PROPERTIES};
    VkPhysicalDeviceProperties2 props2{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2};
    props2.pNext = &indexingProps;
    vkGetPhysicalDeviceProperties2(physical, &props2);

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

    // Optional VK_EXT_multi_draw for host-driven batched draws.
    const char *deviceExtensions[] = {VK_KHR_SWAPCHAIN_EXTENSION_NAME, VK_EXT_MULTI_DRAW_EXTENSION_NAME};
    VkPhysicalDeviceMultiDrawFeaturesEXT hostDraws{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MULTI_DRAW_FEATURES_EXT};
    bool useHostMulti = false;
    uint32_t extensionsCount = 0;
    VK(vkEnumerateDeviceExtensionProperties(physical, nullptr, &extensionsCount, nullptr));
    std::vector<VkExtensionProperties> exts(extensionsCount);
    VK(vkEnumerateDeviceExtensionProperties(physical, nullptr, &extensionsCount, exts.data()));
    for (auto &ext : exts) {
        if (!hostMulti || !drawLayers || std::strcmp(ext.extensionName, VK_EXT_MULTI_DRAW_EXTENSION_NAME) != 0) continue;
        VkPhysicalDeviceFeatures2 mdSup{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
        mdSup.pNext = &hostDraws;
        vkGetPhysicalDeviceFeatures2(physical, &mdSup);
        VkPhysicalDeviceMultiDrawPropertiesEXT mdProps{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MULTI_DRAW_PROPERTIES_EXT};
        VkPhysicalDeviceProperties2 mdProps2{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2};
        mdProps2.pNext = &mdProps;
        vkGetPhysicalDeviceProperties2(physical, &mdProps2);
        if (hostDraws.multiDraw && mdProps.maxMultiDrawCount >= 1024) {
            useHostMulti = true;
            maxMultiDrawCount = mdProps.maxMultiDrawCount;
        }
    }

    // Persistent bindless material table (up to 4096 slots, graceful fallback to 512).
    uint32_t maxSupported = std::min({
        indexingProps.maxPerStageDescriptorUpdateAfterBindSamplers,
        indexingProps.maxPerStageDescriptorUpdateAfterBindSampledImages,
        indexingProps.maxDescriptorSetUpdateAfterBindSamplers,
        indexingProps.maxDescriptorSetUpdateAfterBindSampledImages,
        indexingProps.maxPerStageUpdateAfterBindResources,
        indexingProps.maxUpdateAfterBindDescriptorsInAllPools
    });
    bool baseIndexing = materials
            && sup.features.shaderSampledImageArrayDynamicIndexing
            && sup12.descriptorBindingPartiallyBound
            && sup12.descriptorBindingSampledImageUpdateAfterBind
            && sup12.shaderSampledImageArrayNonUniformIndexing
            && properties.limits.maxBoundDescriptorSets >= 4;
    if (baseIndexing && sup12.runtimeDescriptorArray && sup12.descriptorBindingVariableDescriptorCount
            && maxSupported >= 64) {
        materialTable = true;
        runtimeMaterialArray = true;
        variableMaterialCount = true;
        materialCapacity = std::min(4096u, maxSupported - 16u);
    } else if (baseIndexing && maxSupported >= 512u + 16u) {
        materialTable = true;
        runtimeMaterialArray = sup12.runtimeDescriptorArray != 0;
        variableMaterialCount = false;
        materialCapacity = 512u;
    }
    shaderDrawParameters = sup11.shaderDrawParameters != 0;
    entityReady = materialTable && shaderDrawParameters;

    VkPhysicalDeviceVulkan11Features feat11{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES};
    feat11.shaderDrawParameters = shaderDrawParameters ? VK_TRUE : VK_FALSE;

    VkPhysicalDeviceVulkan12Features feat12{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES};
    if (materialTable) {
        feat12.runtimeDescriptorArray = runtimeMaterialArray ? VK_TRUE : VK_FALSE;
        feat12.descriptorBindingVariableDescriptorCount = variableMaterialCount ? VK_TRUE : VK_FALSE;
        feat12.descriptorBindingPartiallyBound = VK_TRUE;
        feat12.descriptorBindingSampledImageUpdateAfterBind = VK_TRUE;
        feat12.shaderSampledImageArrayNonUniformIndexing = VK_TRUE;
        features.shaderSampledImageArrayDynamicIndexing = VK_TRUE;
    }

    VkPhysicalDeviceVulkan13Features feat13{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES};
    feat13.dynamicRendering = VK_TRUE;

    feat11.pNext = &feat12;
    feat12.pNext = &feat13;
    feat13.pNext = useHostMulti ? static_cast<void *>(&hostDraws) : nullptr;

    VkDeviceCreateInfo spec{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    spec.pNext = &feat11;
    spec.queueCreateInfoCount = 1;
    spec.pQueueCreateInfos = &q;
    spec.enabledExtensionCount = useHostMulti ? 2 : 1;
    spec.ppEnabledExtensionNames = deviceExtensions;
    spec.pEnabledFeatures = &features;
    VK(vkCreateDevice(physical, &spec, nullptr, &device));
    platform::loadDevice(device);
    vkGetDeviceQueue(device, family, 0, &queue);
    if (useHostMulti) {
        multiCommand = reinterpret_cast<PFN_vkCmdDrawMultiIndexedEXT>(
                vkGetDeviceProcAddr(device, "vkCmdDrawMultiIndexedEXT"));
        if (multiCommand)
            std::fprintf(stderr, "[CesiumVK] VK_EXT_multi_draw enabled (maxMultiDrawCount=%u)\n", maxMultiDrawCount);
    }
    if (entityReady) {
        std::fprintf(stderr, "[CesiumVK] bindless entity pipeline enabled (materials=%u variable=%d runtime=%d)\n",
                     materialCapacity, int(variableMaterialCount), int(runtimeMaterialArray));
    }
    if (compact) {
        vocabulary = std::make_unique<Vocabulary>();
        dictionary = buffer(4 * Vocabulary::CAPACITY, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
    }
    createPipelines();
    initMeshPool();
    clipTerrain = cull && multiCommand;
    if (clipTerrain) std::fprintf(stderr, "[CesiumVK] terrain clipping enabled\n");
    for (auto &f : frames) {
        createFrame(f);
        f.multi.resize(131072);
        if (entityReady) {
            f.poseTasks.resize(MAX_INSTANCES);
            f.poseParents.resize(16384);
            f.poseTemplates.resize(8192);
        }
        if (clipTerrain) {
            f.views.resize(128);
            f.jobs.resize(2048);
        }
    }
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
    if (entityReady) {
        VkDeviceSize align = std::max<VkDeviceSize>(256, properties.limits.minStorageBufferOffsetAlignment);
        auto alignUp = [align](VkDeviceSize v) { return (v + align - 1) & ~(align - 1); };
        VkDeviceSize passBytes = VkDeviceSize(MAX_PASS_GLOBALS) * sizeof(PassGlobals);
        VkDeviceSize instBytes = VkDeviceSize(MAX_INSTANCES) * sizeof(InstanceData);
        VkDeviceSize lightBytes = VkDeviceSize(MAX_LIGHT_SETS) * sizeof(LightSet);
        VkDeviceSize texMatBytes = VkDeviceSize(MAX_TEX_MATRICES) * (16 * sizeof(float));
        VkDeviceSize extrasBytes = lightBytes + texMatBytes;
        f.passOffset = 0;
        f.instanceOffset = alignUp(passBytes);
        f.lightOffset = alignUp(f.instanceOffset + instBytes);
        f.texMatOffset = f.lightOffset + lightBytes;
        VkDeviceSize total = f.lightOffset + extrasBytes;
        f.entityBuffer = buffer(total, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);

        VkDescriptorSetAllocateInfo alloc{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
        alloc.descriptorPool = entityPool;
        alloc.descriptorSetCount = 1;
        alloc.pSetLayouts = &entityLayout;
        VK(vkAllocateDescriptorSets(device, &alloc, &f.entitySet));

        VkDescriptorBufferInfo infos[3] = {
            {f.entityBuffer.handle, f.passOffset, passBytes},
            {f.entityBuffer.handle, f.instanceOffset, instBytes},
            {f.entityBuffer.handle, f.lightOffset, extrasBytes}
        };
        VkWriteDescriptorSet writes[3]{};
        for (uint32_t i = 0; i < 3; ++i) {
            writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
            writes[i].dstSet = f.entitySet;
            writes[i].dstBinding = i;
            writes[i].descriptorCount = 1;
            writes[i].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
            writes[i].pBufferInfo = &infos[i];
        }
        vkUpdateDescriptorSets(device, 3, writes, 0, nullptr);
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
        if (f.snapshot.view) retireMaterialView(f.snapshot.view, true);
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

void Renderer::reconfigure(uint64_t display, uint64_t window, bool synchronized) {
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
    VkSurfaceCapabilitiesKHR caps{};
    VK(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(physical, surface, &caps));
    // A minimized Win32 window has no area. Keep the old swapchain, whose
    // out-of-date images fall back to offscreen frames, and retry next frame.
    if (swapchain && (!caps.currentExtent.width || !caps.currentExtent.height)) return;
    dropSwapchain();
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
    std::fprintf(stderr, "[CesiumVK] %ux%u swapchain images=%u present=%d indirect=%d direct=%d\n",
                 extent.width, extent.height, count, int(mode), int(multiDraw), int(directSwap));
    resize = false;
}

void Renderer::cleanup() {
    std::fprintf(stderr, "[CesiumVK] stationary hits=%llu writes=%llu misses=%llu\n",
        (unsigned long long)still.reads, (unsigned long long)still.writes, (unsigned long long)still.misses);
    recorder.stop();
    if (device) {
        vkDeviceWaitIdle(device);
        dropSwapchain();
        for (auto &f : frames) {
            release(f);
            vkDestroyDescriptorPool(device, f.descriptors, nullptr);
            vkDestroyCommandPool(device, f.pool, nullptr);
            vkDestroyQueryPool(device, f.queries, nullptr);
            vkDestroyFence(device, f.fence, nullptr);
            vkDestroySemaphore(device, f.acquired, nullptr);
            destroy(f.entityBuffer);
            destroy(f.stream);
            destroy(f.alternate);
        }
        if (skyLayers) std::fprintf(stderr, "[CesiumVK] deferred sky layers=%llu\n", (unsigned long long)skyLayers);
        if (switches) std::fprintf(stderr, "[CesiumVK] cached streams frames=%llu switches=%llu\n",
                (unsigned long long)hostFrames, (unsigned long long)switches);
        if (terrainSlabs.slabAllocs() || fallbackUploads || glBufferReadbacks)
            std::fprintf(stderr, "[CesiumVK] terrain slabs peak=%u (%.1f MiB) allocs=%llu frees=%llu"
                         " fallback uploads=%llu draws=%llu peakSlabs=%u (%.1f MiB) glReadbacks=%llu\n",
                         terrainSlabs.peakSlabs(), double(terrainSlabs.peakBytes()) / 1048576.0,
                         (unsigned long long)terrainSlabs.slabAllocs(),
                         (unsigned long long)terrainSlabs.slabFrees(),
                         (unsigned long long)fallbackUploads, (unsigned long long)fallbackDraws,
                         fallbackSlabs.peakSlabs(), double(fallbackSlabs.peakBytes()) / 1048576.0,
                         (unsigned long long)glBufferReadbacks);
        terrainSlabs.clear([this](Buffer b) { destroy(b); });
        fallbackSlabs.clear([this](Buffer b) { destroy(b); });
        destroy(dictionary);
        destroy(meshPool.buffer);
        for (auto &p : targets) {
            destroy(p.second.color);
            destroy(p.second.depth);
        }
        for (auto &p : textures) destroy(p.second.image);
        destroy(indices);
        if (sweep.builds || sweep.panels) std::fprintf(stderr, "[CesiumVK] occlusion builds=%llu panels=%llu tested=%llu skipped=%llu total=%llu runs=%llu\n", (unsigned long long)sweep.builds, (unsigned long long)sweep.panels,
                (unsigned long long)sweep.checked,(unsigned long long)sweep.rejected,(unsigned long long)sweep.quads,(unsigned long long)sweep.splits);
        if (shadowReads || shadowAuditChecks)
            std::fprintf(stderr, "[CesiumVK] shadow state reads=%llu auditChecks=%llu\n",
                         (unsigned long long)shadowReads, (unsigned long long)shadowAuditChecks);
        if (ringFlushes)
            std::fprintf(stderr, "[CesiumVK] ring flushes=%llu commands=%llu avgCmdsPerFlush=%.1f poseOffloads=%llu\n",
                         (unsigned long long)ringFlushes, (unsigned long long)ringCommands,
                         double(ringCommands) / double(ringFlushes), (unsigned long long)ringPoseOffloads);
        if (colorHints || lightHints || textureHints)
            std::fprintf(stderr, "[CesiumVK] model state checks=%llu/%llu/%llu\n", (unsigned long long)colorHints,
                         (unsigned long long)lightHints, (unsigned long long)textureHints);
        if (filterChecks) std::fprintf(stderr, "[CesiumVK] sampler checks=%llu\n", (unsigned long long)filterChecks);
        if (labelBuilds) std::fprintf(stderr, "[CesiumVK] label hits=%llu builds=%llu releases=%llu\n",
                (unsigned long long) labelHits, (unsigned long long) labelBuilds, (unsigned long long) labelReleases);
        if (entityReady)
            std::fprintf(stderr, "[CesiumVK] entity instances=%llu multiDraws=%llu descBinds=%llu materials=%u/%u meshPool=%zuKiB allocs=%llu frees=%llu resizes=%llu\n",
                         (unsigned long long)entityInstances, (unsigned long long)entityMultiDraws,
                         (unsigned long long)entityDescBinds, materialHighWater, materialCapacity,
                         size_t(meshPool.buffer.bytes >> 10), (unsigned long long)meshPool.allocs,
                         (unsigned long long)meshPool.frees, (unsigned long long)meshPool.resizes);
        for (auto &p : samplers) vkDestroySampler(device, p.second, nullptr);
        for (auto &p : pipelines) vkDestroyPipeline(device, p.second, nullptr);
        closeCompiler();
        vkDestroyDescriptorPool(device, entityPool, nullptr);
        vkDestroyDescriptorPool(device, materialPool, nullptr);
        vkDestroyPipelineCache(device, pipelineCache, nullptr);
        vkDestroyPipelineLayout(device, pipelineLayout, nullptr);
        vkDestroyPipelineLayout(device, entityPipelineLayout, nullptr);
        vkDestroyDescriptorSetLayout(device, uniformLayout, nullptr);
        vkDestroyDescriptorSetLayout(device, textureLayout, nullptr);
        vkDestroyDescriptorSetLayout(device, entityLayout, nullptr);
        vkDestroyDescriptorSetLayout(device, materialLayout, nullptr);
        vkDestroyShaderModule(device, entityVertex, nullptr);
        vkDestroyShaderModule(device, entityFragment, nullptr);
        vkDestroyShaderModule(device, vertex, nullptr);
        vkDestroyShaderModule(device, packedVertex, nullptr);
        vkDestroyShaderModule(device, fragment, nullptr);
        vkDestroyShaderModule(device, clearVertex, nullptr);
        vkDestroyShaderModule(device, clearFragment, nullptr);
        vkDestroyDevice(device, nullptr);
        std::fprintf(stderr, "[CesiumVK] frames=%llu draw calls=%llu state reads=%llu pipelines=%zu\n",
                     (unsigned long long) submitted, (unsigned long long) draws, (unsigned long long) stateReads, pipelines.size());
    }
    if (instance) {
        vkDestroySurfaceKHR(instance, surface, nullptr);
        vkDestroyInstance(instance, nullptr);
    }
}
} // namespace terrain
