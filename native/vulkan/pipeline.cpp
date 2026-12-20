#include "backend.hpp"
#include "vert.inc"
#include "packed_vert.inc"
#include "frag.inc"
#include "model_vert.inc"
#include "model_frag.inc"
#include "clear_vert.inc"
#include "clear_frag.inc"

namespace terrain {
void Renderer::createPipelines() {
    auto shader = [&](const uint32_t *data, size_t size, VkShaderModule *result) {
        VkShaderModuleCreateInfo create{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
        create.codeSize = size;
        create.pCode = data;
        VK(vkCreateShaderModule(device, &create, nullptr, result));
    };
    shader(vertCode, sizeof(vertCode), &vertex);
    if (vocabulary) shader(packed_vertCode, sizeof(packed_vertCode), &packedVertex);
    shader(fragCode, sizeof(fragCode), &fragment);
    shader(clear_vertCode, sizeof(clear_vertCode), &clearVertex);
    shader(clear_fragCode, sizeof(clear_fragCode), &clearFragment);
    auto layout = [&](VkDescriptorType type, VkShaderStageFlags stages, VkDescriptorSetLayout *out) {
        VkDescriptorSetLayoutBinding bindings[] = {
            {0, type, 1, stages, nullptr},
            {1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_VERTEX_BIT, nullptr}
        };
        VkDescriptorSetLayoutCreateInfo spec{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
        spec.bindingCount = (vocabulary && out == &uniformLayout) ? 2 : 1;
        spec.pBindings = bindings;
        VK(vkCreateDescriptorSetLayout(device, &spec, nullptr, out));
    };
    layout(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT,
           &uniformLayout);
    layout(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_SHADER_STAGE_FRAGMENT_BIT, &textureLayout);
    if (materialTable) {
        shader(model_vertCode, sizeof(model_vertCode), &modelVertex);
        shader(model_fragCode, sizeof(model_fragCode), &modelFragment);
        VkDescriptorSetLayoutBinding entries{0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, MATERIALS,
                                               VK_SHADER_STAGE_FRAGMENT_BIT, nullptr};
        VkDescriptorBindingFlags flags = VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT | VK_DESCRIPTOR_BINDING_UPDATE_AFTER_BIND_BIT;
        VkDescriptorSetLayoutBindingFlagsCreateInfo extra{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO};
        extra.bindingCount = 1;
        extra.pBindingFlags = &flags;
        VkDescriptorSetLayoutCreateInfo table{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, &extra};
        table.flags = VK_DESCRIPTOR_SET_LAYOUT_CREATE_UPDATE_AFTER_BIND_POOL_BIT;
        table.bindingCount = 1;
        table.pBindings = &entries;
        VK(vkCreateDescriptorSetLayout(device, &table, nullptr, &materialLayout));
    }
    VkDescriptorSetLayout sets[] = {uniformLayout, textureLayout, textureLayout, materialLayout};
    VkPipelineLayoutCreateInfo spec{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
    VkPushConstantRange fill{VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(float) * 4};
    spec.pushConstantRangeCount = 1;
    spec.pPushConstantRanges = &fill;
    spec.setLayoutCount = materialTable ? 4 : 3;
    spec.pSetLayouts = sets;
    VK(vkCreatePipelineLayout(device, &spec, nullptr, &pipelineLayout));
    VkPipelineCacheCreateInfo cache{VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO};
    VK(vkCreatePipelineCache(device, &cache, nullptr, &pipelineCache));
}

VkPipeline Renderer::pipeline(const Pipeline &key) {
    // Fixed-function pipelines live for the lifetime of the renderer.
    // Program-specific pipelines can be released mid-frame, so never cache
    // their handles here. Collisions always fall back to the full map.
    PipelineSlot *slot = nullptr;
    if (!key.program) {
        uint64_t hash = PipelineHash{}(key);
        slot = &fixedPipelines[(hash ^ (hash >> 16) ^ (hash >> 32)) & 255];
        if (slot->handle && slot->key == key) return slot->handle;
    }
    auto &handle = pipelines[key];
    if (handle) {
        if (slot) *slot = {key, handle};
        return handle;
    }

    VkPipelineShaderStageCreateInfo stages[2]{};
    stages[0].sType = stages[1].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    stages[0].pName = stages[1].pName = "main";
    stages[0].stage = VK_SHADER_STAGE_VERTEX_BIT;
    stages[1].stage = VK_SHADER_STAGE_FRAGMENT_BIT;
    // Specialize only the discrete switches. Matrices, colors and dynamic
    // parameters stay in the frame stream. Solid terrain needs no discard.
    const uint32_t settings[]{key.batch, key.features, key.alphaMode, key.fogMode};
    VkSpecializationMapEntry entries[]{{0, 0, 4}, {1, 4, 4}, {2, 8, 4}, {3, 12, 4}};
    VkSpecializationInfo model{2, entries, sizeof(settings), settings};
    VkSpecializationInfo material{3, entries + 1, sizeof(settings), settings};
    if (!key.program && !key.clear) {
        stages[0].pSpecializationInfo = &model;
        stages[1].pSpecializationInfo = &material;
    }
    bool packed = key.terrain && vocabulary;
    stages[0].module = key.program ? programs.at(key.program).vertex : (packed ? packedVertex : vertex);
    stages[1].module = key.program ? programs.at(key.program).fragment : fragment;
    if (key.features & MATERIAL_TABLE) {
        stages[0].module = modelVertex;
        stages[1].module = modelFragment;
    }
    if (key.clear) {
        stages[0].module = clearVertex;
        stages[1].module = clearFragment;
    }
    VkVertexInputBindingDescription binding{0, key.terrain ? terrainStride() : 32u, VK_VERTEX_INPUT_RATE_VERTEX};
    // The 28-byte block format has no normal. The lighting branch is disabled
    // for it, and the unused attribute aliases the packed color.
    VkVertexInputAttributeDescription fields[] = {
        {0, 0, VK_FORMAT_R32G32B32_SFLOAT, 0},
        {1, 0, VK_FORMAT_R8G8B8A8_UNORM, 12},
        {2, 0, VK_FORMAT_R32G32_SFLOAT, 16},
        {3, 0, VK_FORMAT_R16G16_SINT, 24},
        {4, 0, VK_FORMAT_R8G8B8A8_SNORM, key.terrain ? 12u : 28u}
    };
    if (packed) {
        fields[0] = {0, 0, VK_FORMAT_R16G16B16A16_UINT, 0};
        fields[1].offset = 8;
        fields[2] = {2, 0, VK_FORMAT_R16G16_UINT, 12};
        fields[3] = {4, 0, VK_FORMAT_R8G8B8A8_SNORM, 8};
    }
    if (key.features & 1024) {
        bool lmap = key.features & 4;
        binding.stride = lmap ? 28 : 24;
        fields[1].offset = 20;
        fields[2].offset = 12;
        fields[3].offset = lmap ? 24 : 0;
        fields[4].offset = 0;
    }
    VkPipelineVertexInputStateCreateInfo vertexInput{VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO};
    vertexInput.vertexBindingDescriptionCount = key.clear ? 0 : 1;
    vertexInput.pVertexBindingDescriptions = &binding;
    vertexInput.vertexAttributeDescriptionCount = key.clear ? 0 : key.program ? 1 : packed ? 4 : 5;
    vertexInput.pVertexAttributeDescriptions = fields;
    VkPipelineInputAssemblyStateCreateInfo input{VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO};
    input.topology = VkPrimitiveTopology(key.topology);
    VkPipelineViewportStateCreateInfo viewport{VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO};
    viewport.viewportCount = viewport.scissorCount = 1;
    VkPipelineRasterizationStateCreateInfo raster{VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO};
    raster.polygonMode = VK_POLYGON_MODE_FILL;
    raster.cullMode = VK_CULL_MODE_NONE;
    raster.frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE;
    raster.lineWidth = 1;
    raster.depthBiasEnable = VK_FALSE;
    VkPipelineMultisampleStateCreateInfo multisample{VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO};
    multisample.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;
    VkPipelineDepthStencilStateCreateInfo depth{VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO};
    depth.depthTestEnable = VK_FALSE;
    depth.depthWriteEnable = VK_FALSE;
    depth.depthCompareOp = VK_COMPARE_OP_ALWAYS;
    VkPipelineColorBlendAttachmentState attachment{};
    attachment.colorWriteMask = key.mask;
    attachment.blendEnable = key.blend == 1;
    attachment.srcColorBlendFactor = VkBlendFactor(key.src);
    attachment.dstColorBlendFactor = VkBlendFactor(key.dst);
    attachment.srcAlphaBlendFactor = VkBlendFactor(key.srcA);
    attachment.dstAlphaBlendFactor = VkBlendFactor(key.dstA);
    attachment.colorBlendOp = attachment.alphaBlendOp = VK_BLEND_OP_ADD;
    VkPipelineColorBlendStateCreateInfo blend{VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO};
    blend.attachmentCount = 1;
    blend.pAttachments = &attachment;
    blend.logicOpEnable = key.blend == 2;
    blend.logicOp = key.blend == 2 ? VkLogicOp(key.src) : VK_LOGIC_OP_COPY;
    VkDynamicState dynamic[] = {
        VK_DYNAMIC_STATE_VIEWPORT,
        VK_DYNAMIC_STATE_SCISSOR,
        VK_DYNAMIC_STATE_DEPTH_BIAS,
        VK_DYNAMIC_STATE_LINE_WIDTH,
        VK_DYNAMIC_STATE_CULL_MODE,
        VK_DYNAMIC_STATE_FRONT_FACE,
        VK_DYNAMIC_STATE_DEPTH_TEST_ENABLE,
        VK_DYNAMIC_STATE_DEPTH_WRITE_ENABLE,
        VK_DYNAMIC_STATE_DEPTH_COMPARE_OP,
        VK_DYNAMIC_STATE_DEPTH_BIAS_ENABLE
    };
    VkPipelineDynamicStateCreateInfo variables{VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO};
    variables.dynamicStateCount = uint32_t(std::size(dynamic));
    variables.pDynamicStates = dynamic;
    VkPipelineRenderingCreateInfo target{VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO};
    target.colorAttachmentCount = 1;
    target.pColorAttachmentFormats = &COLOR;
    target.depthAttachmentFormat = DEPTH;
    VkGraphicsPipelineCreateInfo info{VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO};
    info.pNext = &target;
    info.stageCount = 2;
    info.pStages = stages;
    info.pVertexInputState = &vertexInput;
    info.pInputAssemblyState = &input;
    info.pViewportState = &viewport;
    info.pRasterizationState = &raster;
    info.pMultisampleState = &multisample;
    info.pDepthStencilState = &depth;
    info.pColorBlendState = &blend;
    info.pDynamicState = &variables;
    info.layout = pipelineLayout;
    VK(vkCreateGraphicsPipelines(device, pipelineCache, 1, &info, nullptr, &handle));
    return handle;
}

VkDescriptorSet Renderer::descriptor(VkDescriptorSetLayout layout) {
    VkDescriptorSetAllocateInfo spec{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
    spec.descriptorPool = frame->descriptors;
    spec.descriptorSetCount = 1;
    spec.pSetLayouts = &layout;
    VkDescriptorSet set{};
    VK(vkAllocateDescriptorSets(device, &spec, &set));
    return set;
}

Sample Renderer::sample(const Image &img, uint32_t mode) {
    auto &sampler = samplers[mode];
    if (!sampler) {
        VkSamplerCreateInfo info{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
        info.magFilter = (mode & 1) ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
        info.minFilter = (mode & 2) ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
        info.mipmapMode = (mode & 4) ? VK_SAMPLER_MIPMAP_MODE_LINEAR : VK_SAMPLER_MIPMAP_MODE_NEAREST;
        info.maxLod = (mode & 8) ? VK_LOD_CLAMP_NONE : 0;
        info.addressModeU = (mode & 16) ? VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE : VK_SAMPLER_ADDRESS_MODE_REPEAT;
        info.addressModeV = (mode & 32) ? VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE : VK_SAMPLER_ADDRESS_MODE_REPEAT;
        VK(vkCreateSampler(device, &info, nullptr, &sampler));
    }
    auto &set = frame->bindings[{img.view, sampler}];
    if (!set.binding) {
        set.binding = descriptor(textureLayout);
        VkDescriptorImageInfo descriptorInfo{sampler, img.view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
        VkWriteDescriptorSet update{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
        update.dstSet = set.binding;
        update.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        update.descriptorCount = 1;
        update.pImageInfo = &descriptorInfo;
        vkUpdateDescriptorSets(device, 1, &update, 0, nullptr);
        // Slots are never rewritten until this frame has retired. Adding a
        // new texture leaves every index in a recorded command unchanged.
        if (materialTable && frame->bindings.size() <= MATERIALS) {
            set.material = uint32_t(frame->bindings.size());
            update.dstSet = frame->materials;
            update.dstArrayElement = set.material - 1;
            vkUpdateDescriptorSets(device, 1, &update, 0, nullptr);
        }
    }
    return set;
}
} // namespace terrain
