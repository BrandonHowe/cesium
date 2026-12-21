#pragma once
#ifndef _WIN32
#define VK_USE_PLATFORM_XLIB_KHR
#define GL_GLEXT_PROTOTYPES
#endif
#include "vk.hpp"
#include "recorder.hpp"
#include "ring.hpp"
#include "packing.hpp"
#include "slab.hpp"
#include "occlusion.hpp"
#include "timing.hpp"
#include "stream.hpp"
#include <GL/gl.h>
#include <GL/glext.h>
#include "platform.hpp"
#include <algorithm>
#include <array>
#include <cstdint>
#include <cstring>
#include <functional>
#include <map>
#include <memory>
#include <stdexcept>
#include <string>
#include <tuple>
#include <unordered_map>
#include <vector>

namespace terrain {
namespace shadow {
constexpr int MAGIC                 = 0;
constexpr int SIZE                  = 4;
constexpr int VALID                 = 8;
constexpr int ENABLE                = 12;
constexpr int ALPHA_FUNC            = 16;
constexpr int ALPHA_REF             = 20;
constexpr int DEPTH_FUNC            = 24;
constexpr int DEPTH_MASK            = 28;
constexpr int CULL_MODE             = 32;
constexpr int FRONT_FACE            = 36;
constexpr int COLOR_MASK            = 40;
constexpr int BLEND_SRC             = 44;
constexpr int BLEND_DST             = 48;
constexpr int BLEND_SRC_A           = 52;
constexpr int BLEND_DST_A           = 56;
constexpr int POLYGON_OFFSET_FACTOR = 60;
constexpr int POLYGON_OFFSET_UNITS  = 64;
constexpr int LINE_WIDTH            = 68;
constexpr int COLOR                 = 72;
constexpr int NORMAL                = 88;
constexpr int LIGHT_TEX_COORD       = 100;
constexpr int FOG_MODE              = 108;
constexpr int FOG_COLOR             = 112;
constexpr int FOG_PARAMS            = 128;
constexpr int AMBIENT               = 144;
constexpr int LIGHT0                = 160;
constexpr int LIGHT1                = 176;
constexpr int TEX_ENV_MODE          = 192;
constexpr int TEX_ENV_COLOR         = 196;
constexpr int BOUND_TEX0            = 212;
constexpr int BOUND_TEX1            = 216;
constexpr int VIEWPORT              = 220;
constexpr int SCISSOR               = 236;
constexpr int MODEL_VIEW            = 252;
constexpr int PROJECTION            = 316;
constexpr int TEX_MATRIX0           = 380;
constexpr int TEX_MATRIX1           = 444;
constexpr int MODEL_VIEW_STAMP      = 508;
constexpr int PROJECTION_STAMP      = 512;
constexpr int TEX_MATRIX0_STAMP     = 516;
constexpr int TEX_MATRIX1_STAMP     = 520;
constexpr int MATRIX_MODE           = 524;
constexpr int ACTIVE_TEXTURE        = 528;
constexpr int TEX_ENV_COMBINE_RGB   = 532;
constexpr int SHADE_MODEL           = 536;
constexpr int LOGIC_OP              = 540;
constexpr int COLOR_MATERIAL_FACE   = 544;
constexpr int COLOR_MATERIAL_MODE   = 548;
constexpr int TEXGEN_MODE           = 552;
constexpr int TEXGEN_PLANE          = 568;
constexpr int STATE_BYTES           = 632;
constexpr int32_t LAYOUT            = 0x4e545332;

constexpr int32_t VALID_LIVE        = 1;
constexpr int32_t VALID_COLOR       = 2;
constexpr int32_t VALID_NORMAL      = 4;
constexpr int32_t VALID_LIGHT_COORD = 8;
constexpr int32_t VALID_TEXGEN      = 16;

constexpr int32_t ENABLE_CULL_FACE           = 1 << 0;
constexpr int32_t ENABLE_TEXTURE0            = 1 << 1;
constexpr int32_t ENABLE_TEXTURE1            = 1 << 2;
constexpr int32_t ENABLE_LIGHTING            = 1 << 3;
constexpr int32_t ENABLE_LIGHT0              = 1 << 4;
constexpr int32_t ENABLE_LIGHT1              = 1 << 5;
constexpr int32_t ENABLE_ALPHA_TEST          = 1 << 6;
constexpr int32_t ENABLE_DEPTH_TEST          = 1 << 7;
constexpr int32_t ENABLE_BLEND               = 1 << 8;
constexpr int32_t ENABLE_FOG                 = 1 << 9;
constexpr int32_t ENABLE_COLOR_MATERIAL      = 1 << 10;
constexpr int32_t ENABLE_RESCALE_NORMAL      = 1 << 11;
constexpr int32_t ENABLE_NORMALIZE           = 1 << 12;
constexpr int32_t ENABLE_POLYGON_OFFSET_FILL = 1 << 13;
constexpr int32_t ENABLE_SCISSOR_TEST        = 1 << 14;
constexpr int32_t ENABLE_TEX_GEN_S           = 1 << 15;
constexpr int32_t ENABLE_TEX_GEN_T           = 1 << 16;
constexpr int32_t ENABLE_TEX_GEN_R           = 1 << 17;
constexpr int32_t ENABLE_TEX_GEN_Q           = 1 << 18;
constexpr int32_t ENABLE_TEX_GEN             = ENABLE_TEX_GEN_S | ENABLE_TEX_GEN_T | ENABLE_TEX_GEN_R | ENABLE_TEX_GEN_Q;
constexpr int32_t ENABLE_COLOR_LOGIC_OP      = 1 << 19;
} // namespace shadow

// Temporarily bind a GL 2D texture for lazy import or sampler query,
// restoring the prior binding so Shadow.java's glBound tracking stays exact.
struct ScopedBindTex2D {
    GLint previous{};
    bool changed{};
    explicit ScopedBindTex2D(GLuint id) {
        if (!id) return;
        glGetIntegerv(GL_TEXTURE_BINDING_2D, &previous);
        if (GLuint(previous) != id) {
            glBindTexture(GL_TEXTURE_2D, id);
            changed = true;
        }
    }
    ~ScopedBindTex2D() {
        if (changed) glBindTexture(GL_TEXTURE_2D, GLuint(previous));
    }
    ScopedBindTex2D(const ScopedBindTex2D &) = delete;
    ScopedBindTex2D &operator=(const ScopedBindTex2D &) = delete;
};

struct DeviceMemoryError : std::runtime_error {
    using std::runtime_error::runtime_error;
};
inline void require(bool ok, const char *what) {
    if (!ok) throw std::runtime_error(what);
}
inline void check(VkResult code, const char *what) {
    if (code == VK_ERROR_OUT_OF_DEVICE_MEMORY)
        throw DeviceMemoryError(std::string(what) + " ran out of device memory");
    if (code != VK_SUCCESS)
        throw std::runtime_error(std::string(what) + " returned " + std::to_string(code));
}
#define VK(call) ::terrain::check((call), #call)

struct Buffer {
    VkBuffer handle{};
    VkDeviceMemory memory{};
    uint8_t *data{};
    VkDeviceSize bytes{};
    bool cached{};
};
struct Image {
    VkImage handle{};
    VkDeviceMemory memory{};
    VkImageView view{};
    uint32_t width{}, height{}, levels{};
};
struct Vertex {
    float position[3];
    uint8_t color[4];
    float uv[2];
    int16_t light[2];
    int8_t normal[4];
};
static_assert(sizeof(Vertex) == 32);

struct MeshSlice {
    uint32_t firstVertex{};
    uint32_t allocVertices{};
    uint32_t vertexCount{};
    bool valid() const { return allocVertices != 0; }
};

struct Mesh {
    GLenum mode{};
    std::vector<Vertex> vertices;
    bool color{}, light{}, normal{};
    MeshSlice slice{};
    const uint8_t *raw{};
    uint32_t length{};
    uint64_t generation{};
    struct Label {
        uint64_t bright{};
        int half{}, y{};
        MeshSlice slice{};
    } label;
};

struct alignas(16) Uniform {
    float projection[16], model[16], tex[16], lightMatrix[16];
    float color[4], fogColor[4], fog[4], constantLight[4];
    float light0[4], light1[4], ambient[4], normal[4], tint[4];
    int32_t flags[4];
    float texgen[4][4];
};
static_assert(sizeof(Uniform) == 480);

struct alignas(16) PassGlobals {
    float projection[16];
    float lightMatrix[16];
    float fogColor[4];
    float fog[4];
};
static_assert(sizeof(PassGlobals) == 160);

struct alignas(16) InstanceData {
    float model[16];
    float color[4];
    float tint[4];
    uint32_t meta[4];
    float params[4];
};
static_assert(sizeof(InstanceData) == 128);

struct alignas(16) LightSet {
    float light0[4];
    float light1[4];
    float ambient[4];
    float pad[4];
};
static_assert(sizeof(LightSet) == 64);

enum InstanceFlag : uint16_t {
    INST_TEX0        = 1u << 0,
    INST_LIGHTMAP    = 1u << 1,
    INST_VLIGHT      = 1u << 2,
    INST_VNORMAL     = 1u << 3,
    INST_LIGHTING    = 1u << 4,
    INST_HURT_TINT   = 1u << 5,
    INST_VCOLOR      = 1u << 6,
    INST_LABEL_PLATE = 1u << 7,
    INST_TEX_MATRIX  = 1u << 8,
    INST_ALPHA_TEST  = 1u << 9,
};

struct Pipeline {
    // Small, translated Vk enum values and toggles. Keep the GL comparison
    // code, fog mode and user shader id wide enough for their original values.
    uint8_t topology{}, blend{}, src{}, dst{}, srcA{}, dstA{}, mask{}, terrain{};
    uint8_t entity{}, clear{};
    uint16_t features{}, alphaMode{}, pad{};
    uint32_t fogMode{}, program{};
    bool operator==(const Pipeline &rhs) const { return std::memcmp(this, &rhs, sizeof(*this)) == 0; }
};
static_assert(sizeof(Pipeline) == 24, "pipeline equality requires no padding");
struct PipelineHash {
    size_t operator()(const Pipeline &k) const noexcept {
        // Mix small enum values in disjoint ranges; equality checks the full state.
        uint32_t mode = k.topology | k.blend << 4 | k.src << 6 | k.dst << 11 | k.mask << 16
                | k.srcA << 20 | k.dstA << 25;
        uint32_t flags = k.terrain | k.entity << 1 | k.clear << 2
                | uint32_t(k.features) << 4 | uint32_t(k.alphaMode) << 16;
        flags ^= k.fogMode * 0x27d4eb2du;
        return (uint64_t(mode) * 0x9E3779B1ull) ^ (uint64_t(flags) * 0x85EBCA77ull)
                ^ (k.program * 31u + k.clear);
    }
};
struct Program {
    VkShaderModule vertex{}, fragment{};
    GLint uniforms[26]{}, samplers[2]{};
};
constexpr uint32_t FRAMES = 2;
constexpr uint32_t INVALID_MATERIAL = ~0u;
constexpr uint32_t MAX_PASS_GLOBALS = 4096;
constexpr uint32_t MAX_INSTANCES    = 65536;
constexpr uint32_t MAX_LIGHT_SETS   = 2048;
constexpr uint32_t MAX_TEX_MATRICES = 2048;

namespace texconv {
enum class Internal : uint8_t {
    Unsupported = 0,
    RGBA,
    RGB,
    Red,
    Luminance,
    Alpha,
    LumAlpha,
};

inline Internal classifyInternal(GLint internal) {
    switch (internal) {
    case GL_RGBA:
    case GL_RGBA8:
    case 4:
        return Internal::RGBA;
    case GL_RGB:
    case GL_RGB8:
    case 3:
        return Internal::RGB;
    case GL_RED:
    case GL_R8:
        return Internal::Red;
    case GL_LUMINANCE:
    case GL_LUMINANCE8:
    case 1:
        return Internal::Luminance;
    case GL_ALPHA:
    case GL_ALPHA8:
        return Internal::Alpha;
    case GL_LUMINANCE_ALPHA:
    case GL_LUMINANCE8_ALPHA8:
    case 2:
        return Internal::LumAlpha;
    default:
        return Internal::Unsupported;
    }
}

inline int bytesPerPixel(GLenum format, GLenum type) {
    if (type == GL_UNSIGNED_BYTE) {
        switch (format) {
        case GL_RGBA:
        case GL_BGRA:
            return 4;
        case GL_RGB:
        case GL_BGR:
            return 3;
        case GL_LUMINANCE_ALPHA:
            return 2;
        case GL_RED:
        case GL_LUMINANCE:
        case GL_ALPHA:
            return 1;
        default:
            return 0;
        }
    }
    if (type == GL_UNSIGNED_INT_8_8_8_8_REV) {
        if (format == GL_RGBA || format == GL_BGRA) return 4;
    }
    return 0;
}

inline bool computeLayout(int width, int height, int bpp, int rowLength, int skipRows, int skipPixels,
                          int alignment, size_t &startBytes, size_t &rowStride, size_t &neededBytes) {
    if (width <= 0 || height <= 0 || bpp <= 0 || rowLength < 0 || skipRows < 0 || skipPixels < 0) return false;
    if (alignment != 1 && alignment != 2 && alignment != 4 && alignment != 8) return false;
    size_t rowPixels = rowLength > 0 ? size_t(rowLength) : size_t(width);
    if (size_t(skipPixels) + size_t(width) > rowPixels && rowLength > 0) {
        // GL allows skipPixels + width > rowLength only if buffer is large enough; stride is still rowLength.
    }
    size_t rawRow = rowPixels * size_t(bpp);
    size_t a = size_t(alignment);
    rowStride = (rawRow + a - 1u) & ~(a - 1u);
    startBytes = size_t(skipRows) * rowStride + size_t(skipPixels) * size_t(bpp);
    neededBytes = startBytes + size_t(height - 1) * rowStride + size_t(width) * size_t(bpp);
    return true;
}

inline void copyPixels32(uint32_t *dst, const uint32_t *src, size_t count, GLenum format, bool opaqueAlpha) {
    if (format == GL_RGBA) {
        if (!opaqueAlpha) {
            std::memcpy(dst, src, count * 4);
        } else {
            for (size_t i = 0; i < count; ++i) dst[i] = src[i] | 0xff000000u;
        }
    } else {
        uint32_t alphaMask = opaqueAlpha ? 0xff000000u : 0u;
        uint32_t keepMask = opaqueAlpha ? 0x0000ff00u : 0xff00ff00u;
        for (size_t i = 0; i < count; ++i) {
            uint32_t c = src[i];
            dst[i] = alphaMask | (c & keepMask) | ((c & 255u) << 16) | ((c >> 16) & 255u);
        }
    }
}

inline bool convertToRGBA8(uint8_t *dst, const uint8_t *src, int width, int height, Internal kind,
                           GLenum format, GLenum type, int rowLength, int skipRows, int skipPixels,
                           int alignment, size_t availableBytes) {
    int bpp = bytesPerPixel(format, type);
    size_t startBytes = 0, rowStride = 0, neededBytes = 0;
    if (kind == Internal::Unsupported || !bpp ||
        !computeLayout(width, height, bpp, rowLength, skipRows, skipPixels, alignment,
                       startBytes, rowStride, neededBytes) ||
        availableBytes < neededBytes) {
        return false;
    }
    bool tight4 = (bpp == 4 && startBytes == 0 && rowStride == size_t(width) * 4);
    if (tight4 && (kind == Internal::RGBA || kind == Internal::RGB)) {
        copyPixels32(reinterpret_cast<uint32_t *>(dst), reinterpret_cast<const uint32_t *>(src),
                     size_t(width) * size_t(height), format, kind == Internal::RGB);
        return true;
    }
    for (int y = 0; y < height; ++y) {
        const uint8_t *row = src + startBytes + size_t(y) * rowStride;
        uint8_t *out = dst + size_t(y) * size_t(width) * 4;
        for (int x = 0; x < width; ++x) {
            const uint8_t *p = row + size_t(x) * size_t(bpp);
            uint8_t r = 0, g = 0, b = 0, a = 255;
            switch (format) {
            case GL_RGBA:            r = p[0]; g = p[1]; b = p[2]; a = p[3]; break;
            case GL_BGRA:            r = p[2]; g = p[1]; b = p[0]; a = p[3]; break;
            case GL_RGB:             r = p[0]; g = p[1]; b = p[2]; a = 255;  break;
            case GL_BGR:             r = p[2]; g = p[1]; b = p[0]; a = 255;  break;
            case GL_RED:             r = p[0]; g = 0;    b = 0;    a = 255;  break;
            case GL_LUMINANCE:       r = p[0]; g = p[0]; b = p[0]; a = 255;  break;
            case GL_ALPHA:           r = 0;    g = 0;    b = 0;    a = p[0]; break;
            case GL_LUMINANCE_ALPHA: r = p[0]; g = p[0]; b = p[0]; a = p[1]; break;
            default: return false;
            }
            switch (kind) {
            case Internal::RGBA:                                     break;
            case Internal::RGB:       a = 255;                       break;
            case Internal::Red:       g = 0; b = 0; a = 255;         break;
            case Internal::Luminance: g = r; b = r; a = 255;         break;
            case Internal::Alpha:     r = 0; g = 0; b = 0;           break;
            case Internal::LumAlpha:  g = r; b = r;                  break;
            default: return false;
            }
            out[0] = r;
            out[1] = g;
            out[2] = b;
            out[3] = a;
            out += 4;
        }
    }
    return true;
}
} // namespace texconv

struct Texture {
    uint64_t writeID{};
    Image image{};
    int mode{-1};
    texconv::Internal internal{texconv::Internal::RGBA};
    struct Slot {
        VkDescriptorSet binding{};
        uint64_t version{};
        int filter{-1};
    };
    std::array<Slot, FRAMES * 2> slots{};
    // Persistent bindless material slots (bank 0 = non-mip, bank 1 = mipmapped).
    std::array<uint32_t, 2> materialSlot{INVALID_MATERIAL, INVALID_MATERIAL};
    std::array<int, 2> materialFilter{-1, -1};
};
struct PendingTexture {
    uint32_t width{};
    uint32_t height{};
    uint32_t levels{};
    texconv::Internal internal{texconv::Internal::RGBA};
};
struct Target {
    Image color, depth;
    bool first{true}, depthEnabled{};
};
struct Frame {
    VkCommandPool pool{};
    VkCommandBuffer cmd{};
    VkFence fence{};
    VkQueryPool queries{};
    uint8_t markers[Timings::MARKERS]{}, marks{};
    uint64_t fenceWait{}, surfaceTime{};
    bool measured{}, split{};
    VkSemaphore acquired{};
    VkDescriptorPool descriptors{};
    uint64_t version{};
    VkDescriptorSet parameters{};
    std::map<std::pair<VkImageView, VkSampler>, VkDescriptorSet> bindings;
    // Persistent per-frame entity SSBO (PassGlobals + InstanceData + PassExtras).
    Buffer entityBuffer;
    VkDescriptorSet entitySet{};
    VkDeviceSize passOffset{}, instanceOffset{}, lightOffset{}, texMatOffset{};
    uint32_t passCount{}, instanceCount{}, lightCount{}, texMatCount{};
    PassGlobals lastPass{};
    LightSet lastLight{};
    float lastTexMat[16]{};
    uint32_t lastPassIdx{}, lastLightIdx{}, lastTexMatIdx{};
    bool hasLastPass{}, hasLastLight{}, hasLastTexMat{};
    std::vector<std::function<void()>> garbage;
    Buffer stream, alternate;
    bool hostStream{};
    // Never grow after publishing host pointers to the recorder.
    std::vector<VkMultiDrawIndexedInfoEXT> multi;
    uint32_t multiUsed{}, jobCount{}, viewCount{};
    std::vector<occlusion::View> views;
    std::vector<occlusion::Job> jobs;
    std::vector<ring::PoseTask> poseTasks;
    std::vector<ring::PoseParent> poseParents;
    std::vector<ring::PoseTemplate> poseTemplates;
    uint32_t poseTaskCount{}, poseParentCount{}, poseTemplateCount{};
    size_t cursor{};
    Image color, depth, snapshot, offscreen;
    uint32_t index{};
    bool onscreen{};
    VkPipelineStageFlags waitStage{};
};

// Mirrors Vulkan.java. The first draw of each frame and unfamiliar setters
// always request a complete state snapshot. The common entity path only
// refreshes the groups the game actually touched since the preceding draw.
enum StateChange {
    Color = 1, Lightmap = 2, Normal = 4, Cull = 8, TextureBinding = 16,
    Lighting = 32, Alpha = 64, Depth = 128, Blend = 256,
    TextureMatrix = 512, Projection = 1024, LightBinding = 4096, All = -1
};

class Renderer {
    static constexpr VkFormat COLOR = VK_FORMAT_B8G8R8A8_UNORM;
    static constexpr VkFormat DEPTH = VK_FORMAT_D32_SFLOAT;
    VkInstance instance{};
    VkSurfaceKHR surface{};
    VkPhysicalDevice physical{};
    VkPhysicalDeviceProperties properties{};
    VkPhysicalDeviceMemoryProperties memory{};
    VkDevice device{};
    VkQueue queue{};
    uint32_t family{};
    VkSwapchainKHR swapchain{};
    PFN_vkCmdDrawMultiIndexedEXT multiCommand{};
    uint32_t maxMultiDrawCount{};
    VkExtent2D extent{};
    bool vsync{}, resize{}, multiDraw{}, drawLayers{}, wideLines{}, haveLogic{}, fogDistance{};
    bool wantDirect{}, directSwap{};
    std::vector<VkImage> swapImages;
    std::vector<VkImageView> swapViews;
    bool acquire(bool early);
    void waitForImage(VkSubmitInfo &info);
    std::vector<VkSemaphore> finished;
    VkShaderModule vertex{}, packedVertex{}, fragment{}, clearVertex{}, clearFragment{};
    VkShaderModule entityVertex{}, entityFragment{};
    VkDescriptorSetLayout uniformLayout{}, textureLayout{};
    VkDescriptorSetLayout entityLayout{}, materialLayout{};
    VkPipelineLayout pipelineLayout{}, entityPipelineLayout{};
    VkPipelineCache pipelineCache{};
    // Persistent bindless material table (up to 4096 slots, fallback 512).
    uint32_t materialCapacity{}, materialSetSize{}, materialAllocated{}, materialHighWater{};
    bool materialTable{}, runtimeMaterialArray{}, variableMaterialCount{}, shaderDrawParameters{}, entityReady{};
    VkDescriptorPool entityPool{}, materialPool{};
    VkDescriptorSet materialSet{};
    void allocMaterialSet(uint32_t count);
    bool growMaterialSet();
    std::vector<uint32_t> materialFreeList;
    std::map<std::pair<VkImageView, VkSampler>, uint32_t> materialSlots;
    uint32_t sourceMaterial{INVALID_MATERIAL};
    bool tableBound{};
    GLuint program{};
    void *compilerLibrary{};
    std::unordered_map<GLuint, Program> programs;
    void effectState(Uniform &u, VkDescriptorSet *sets);
    std::unordered_map<Pipeline, VkPipeline, PipelineHash> pipelines;
    struct PipelineSlot { Pipeline key{}; VkPipeline handle{}; };
    std::array<PipelineSlot, 256> fixedPipelines{};
    std::map<uint32_t, VkSampler> samplers;
    std::unordered_map<GLuint, Texture> textures;
    std::unordered_map<GLuint, PendingTexture> pendingTextures;
    std::unordered_map<GLuint, Target> targets;
    uint64_t directTexInits{}, glTexReadbacks{};
    GLuint primary{};
    Target *target{};
    VkExtent2D size() const {
        return target ? VkExtent2D{target->color.width, target->color.height} : extent;
    }
    Image &snapshot();
    void forgetTarget(GLuint texture);
    struct Page {
        uint32_t slab, offset, bytes;
        float low[3]{}, high[3]{};
        occlusion::Coverage coverage;
    };
    struct FallbackBuffer {
        uint32_t slab{}, offset{}, bytes{}, vertexCount{};
    };
    struct LayerGroup {
        const int32_t *data;
        int id;
        uint32_t ranges;
        uint32_t slab;
    };
    static constexpr uint32_t TERRAIN_SLAB_BYTES  = 64u << 20;
    static constexpr uint32_t FALLBACK_SLAB_BYTES = 16u << 20;
    static constexpr uint64_t FALLBACK_MAX_BYTES  = 1024ull << 20;
    SlabPool<Buffer> terrainSlabs;
    SlabPool<Buffer> fallbackSlabs;
    Buffer dictionary;
    occlusion::Sweep sweep{};
    occlusion::OcclusionSnapshot occlusionSnapshot{};
    uint64_t phase{1}, solidPhase{}, solidFrame{~uint64_t(0)};
    uint64_t stillSavedPhase{}, seenStillWrites{}, stillReadsAtSolid{};
    bool fullView{}, clipTerrain{};
    std::unique_ptr<Vocabulary> vocabulary;
    uint32_t terrainStride() const { return vocabulary ? 16u : 28u; }
    uint32_t terrainQuad() const { return terrainStride() * 4; }
    std::unordered_map<int, Page> pages;
    std::unordered_map<int, FallbackBuffer> fallbackBuffers;
    std::vector<LayerGroup> layerParsed, layerGrouped;
    std::vector<uint32_t> layerSlabOrder;
    uint64_t fallbackUploads{}, fallbackDraws{}, glBufferReadbacks{};
    bool placePage(int id, uint32_t capacity, uint64_t budget);
    std::unordered_map<int, Mesh> staticMeshes;
    // Persistent resizable mega vertex buffer for display lists, labels, and static meshes.
    struct MeshPool {
        Buffer buffer;
        uint32_t capacity{};   // vertices
        uint32_t used{};       // allocated vertices (including pending-free)
        uint32_t highWater{};  // highest allocated vertex index
        std::map<uint32_t, uint32_t> freeBlocks; // firstVertex -> vertexCount
        bool growthFailed{};
        uint64_t allocs{}, frees{}, resizes{};
        void release(uint32_t first, uint32_t count);
    } meshPool;
    std::vector<VkBufferCopy> pendingMeshCopies;
    void initMeshPool();
    MeshSlice allocMeshSlice(uint32_t vertexCount);
    MeshSlice uploadMeshSlice(const Vertex *data, uint32_t count);
    void retireMeshSlice(MeshSlice slice);
    void flushMeshCopies();
    Buffer indices;
    Frame frames[FRAMES]{};
    uint32_t frameIndex{};
    Frame *frame{}, *displayed{}, *inSubmission{};
    bool asyncSubmit{}, openingPass{};
    StreamPolicy streams;
    uint64_t hostFrames{}, switches{};
    bool selectStream(uint64_t waited);
    Buffer createStream(bool cached);
    void flushDraws();
    void ensureOffscreen();
    void ensureColor();
    void finishSubmit();
    void checkSubmit(VkResult result);
    bool rendering{}, firstPass{}, pendingClear{};
    VkClearColorValue firstColor{};
    float firstDepth{1}, nextDepth{1};
    bool pendingDepth{};
    void ensureDepth();
    Timings timings;
    Recorder recorder;
    DrawCall packet;
    // At most one deferred sequence is open. The normal path goes straight
    // to the recorder, including the entire player, particle and HUD passes.
    std::vector<DrawCall> *deferred{};
    bool skyPass() const { return deferred == &background; }
    uint64_t worldSerial{}, atlasSerial{};
    GLuint sourceID[2]{};
    // Preserve color and depth from a complete, validated opaque pass.
    // No texture, geometry or descriptor references survive the frame.
    struct Still {
        bool probe{};
        Image color{}, depth{};
        float view[16]{};
        std::vector<uint8_t> current, prior, saved;
        std::vector<DrawCall> draws;
        bool disabled{};
        uint64_t reads{}, writes{}, misses{};
        void append(const void *data, size_t n) {
            auto *bytes = static_cast<const uint8_t *>(data);
            current.insert(current.end(), bytes, bytes + n);
        }
    } still;
    void releaseTerrain();
    void terrainKey(const LayerGroup *groups, uint32_t count, const float *model);
    void resolveTerrain();
    void copyTerrain(bool restore);
    uint64_t skyLayers{};
    std::vector<DrawCall> background;
    void resetBindings();
    void emitSky();
    bool insideFarPlane(const LayerGroup *groups, uint32_t count, const float *model) const;
    void issue(uint32_t count, int base = 0, bool indexed = true);
    VkPipeline bound{};
    VkPipelineLayout boundLayout{};
    VkDescriptorSet boundSet0{};
    VkBuffer boundBuffer{};
    VkDeviceSize boundOffset{};
    VkDescriptorSet boundTextures[2]{};
    DynamicState boundDynamic{};
    bool boundDynamicValid{};
    VkViewport boundViewport{};
    VkRect2D boundScissor{};
    float boundWidth{}, boundUnits{}, boundFactor{};
    bool viewportBound{};
    void applyDynamic(const DynamicState &next, DrawCall &dst);
    void applyDynamic(const DynamicState &next) { applyDynamic(next, packet); }
    // Unified entity multi-draw coalescing batch.
    struct EntityBatch {
        bool active{};
        Pipeline key{};
        DynamicState dyn{};
        VkBuffer vertex{};
        VkDescriptorSet lightmap{};
        uint32_t baseSlot{};
        uint32_t multiStart{};
        uint32_t count{};
        uint32_t poseStart{};
        uint32_t poseCount{};
        DrawCall header{};
    } entityBatch;
    uint64_t entityInstances{}, entityMultiDraws{}, entityDescBinds{};
    void flushEntityBatch();
    uint32_t writePassGlobals();
    uint32_t writeLightSet();
    uint32_t writeTexMatrix();
    struct AsyncPoseSpec {
        bool hasPose;
        float x, y, z, pitch, yaw, roll;
    };
    bool drawEntity(VkBuffer vertexBuf, uint32_t firstVertex, uint32_t vertexCount,
                    GLenum mode, bool vColor, bool vLight, bool vNormal,
                    bool isLabelPlate, const float *model, const AsyncPoseSpec *asyncSpec = nullptr);
    std::unordered_map<int, std::vector<Mesh>> lists;
    // Fast direct-mapped cache for single-mesh compiled display lists.
    // The vector stays immutable after listEnd. A map rehash preserves
    // references, and releaseList evicts before deletion or recompilation.
    struct ListEntry { int id{}; const Mesh *mesh{}; };
    ListEntry listCache[1024]{};
    ListEntry &cachedList(int id) { return listCache[unsigned(id) & 1023u]; }
    int compiling{};
    uint64_t draws{}, submitted{}, stateReads{}, descriptorVersion{};
    Uniform cachedData{};
    Pipeline cachedKey{};
    DynamicState cachedDyn{};
    VkDescriptorSet cachedSets[2]{};
    int dirty{};
    // Values selected by the GL enable flags survive a temporary disable.
    int knownParameters{}, alphaFunction{};
    int modelTexture{}, modelFlags{};
    bool texMatrixIdentity{true}, passGlobalsDirty{true}, lightSetDirty{true}, texMatDirty{true};
    uint64_t colorHints{}, lightHints{}, textureHints{};
    Pipeline fixed{};
    DynamicState fixedDyn{};
    // Model parts transform a local copy. Siblings can share the GL parent.
    static constexpr int ModelMatrix = 2048;
    float parentModel[16]{};
    bool parentKnown{};
    const uint8_t *shadowBuf{};
    bool shadowAudit{};
    const uint8_t *ringBuf{};
    size_t ringCapacity{};
    ring::RingState ringState{};
    ring::PoseTemplate cachedRingTemplate{};
    bool inRing{}, ringHasState{}, ringOwnsCached{}, asyncPose{true};
    bool ringBatchValid{}, ringParentValid{}, ringTemplateValid{}, ringNormDirty{true};
    uint32_t ringParentIdx{}, ringTemplateIdx{};
    uint16_t cachedNormX{}, cachedNormY{}, cachedNormZ{};
    uint32_t unpublishedPoses{};
    uint64_t ringFlushes{}, ringCommands{}, ringPoseOffloads{};
    int32_t parentStamp{}, shadowProjStamp{}, shadowTex0Stamp{}, shadowTex1Stamp{};
    bool shadowStampsValid{};
    mutable uint64_t shadowReads{}, shadowAuditChecks{};
    bool shadowLive() const {
        if (!shadowBuf) return false;
        int32_t v = 0;
        std::memcpy(&v, shadowBuf + shadow::VALID, sizeof(v));
        return (v & shadow::VALID_LIVE) != 0;
    }
    int32_t shadowInt(int offset) const {
        int32_t v = 0;
        std::memcpy(&v, shadowBuf + offset, sizeof(v));
        return v;
    }
    float shadowFloat(int offset) const {
        float v = 0;
        std::memcpy(&v, shadowBuf + offset, sizeof(v));
        return v;
    }
    void shadowCopy(void *dst, int offset, size_t bytes) const {
        std::memcpy(dst, shadowBuf + offset, bytes);
    }
    void readModelView(float *dst) const;
    void loadState();
    uint64_t labelHits{}, labelBuilds{}, labelReleases{};
    uint64_t generation{};
    bool validState{}, boundIndices{}, dynamicReady{};
    // Terrain layer uniform extension (per-page translation slots).
    static constexpr size_t PARTS = 64;
    static constexpr size_t PART_BYTES = 24 * sizeof(float);
    static constexpr size_t UNIFORM_RANGE = sizeof(Uniform) + PARTS * PART_BYTES;
    uint32_t memoryType(uint32_t mask, VkMemoryPropertyFlags flags);
    Buffer buffer(VkDeviceSize size, VkBufferUsageFlags use, bool host, bool cached = false);
    Image image(uint32_t width, uint32_t height, uint32_t levels, VkFormat format, VkImageUsageFlags usage);
    void destroy(Buffer b);
    void destroy(Image img);
    void createSurface(uint64_t display, uint64_t window);
    void rebuild();
    void dropSwapchain();
    VkImage pendingImage{};
    uint32_t pendingLevels{};
    std::vector<VkBufferImageCopy> pendingCopies;
    void flushCopies();
    void createPipelines();
    VkPipeline pipeline(const Pipeline &key);
    void createFrame(Frame &f);
    void release(Frame &f);
    void begin();
    void beginCommands();
    void pass();
    void endPass();
    VkRect2D scissor(bool allowShadow = true) const;
    void clearChannels(const float *color, uint32_t mask, const VkRect2D &clip);
    void flush(bool resume);
    void transition(VkImage image, VkImageLayout oldLayout, VkImageLayout layout, int levels = 1);
    void barrier(VkPipelineStageFlags before, VkAccessFlags src, VkPipelineStageFlags after, VkAccessFlags dst);
    size_t reserve(size_t bytes, size_t alignment = 4);
    VkDescriptorSet descriptor(VkDescriptorSetLayout layout);
    VkSampler getSampler(uint32_t mode);
    VkDescriptorSet sample(const Image &img, uint32_t mode);
    VkDescriptorSet binding(GLuint id);
    uint32_t allocateMaterial(const Image &img, uint32_t mode);
    uint32_t resolveMaterial(GLuint id);
    void retireMaterialView(VkImageView view, bool immediate = false);
    Image &texture(GLuint id);
    void state(Uniform &u, Pipeline &p, DynamicState &d, VkDescriptorSet *bindings, int changes);
    void stateFromShadow(Uniform &u, Pipeline &p, DynamicState &d, VkDescriptorSet *bindings, int changes);
    void stateFromGL(Uniform &u, Pipeline &p, DynamicState &d, VkDescriptorSet *bindings, int changes);
    void verifyShadowState(const Uniform &u, const Pipeline &p, const DynamicState &d) const;
    void rebuildCachedFromRing();
    void applyRingStateDelta(uint32_t mask, const uint8_t *&ptr, const uint8_t *end);
    void applyRingFilters(GLuint id, int min, int mag);
    void ringDrawMesh(const Mesh &mesh, bool hasPose, float x, float y, float z, float pitch, float yaw, float roll);
    void ringDrawQuads(const uint8_t *data, int stride, int count);
    void updateCachedNormal();
    void bind(const Mesh &mesh, bool terrain, VkBuffer vertices, VkDeviceSize offset,
              const float *model = nullptr, uint32_t layerCommands = 0);
    void draw(const Mesh &mesh, const float *model = nullptr);
    void releaseList(int id);
    void dispatch(Mesh mesh);
    void cleanup();
public:
    Renderer() = default;
    Renderer(const Renderer &) = delete;
    Renderer &operator=(const Renderer &) = delete;
    ~Renderer() { cleanup(); }
    std::string init(uint64_t display, uint64_t window, bool synchronized, bool swap, bool compact, bool hostMulti, bool materials, bool cull);
    void reconfigure(uint64_t display, uint64_t window, bool synchronized);
    void changes(int mask, int texture = 0, int flags = 0) {
        modelTexture = texture;
        modelFlags = flags;
        if (mask & ModelMatrix) parentKnown = false;
        if (mask < 0) validState = false;
        else dirty |= mask & ~ModelMatrix;
    }
    void initShadow(const uint8_t *buf, bool audit);
    void initRing(const uint8_t *buf, size_t capacity, bool allowAsyncPose);
    void submitRing(size_t bytes);
    void compiler(const char *path);
    void compile(GLuint id, const char *vertex, const char *fragment, const GLint *uniforms, const GLint *samplers);
    void resetSampler(GLuint id);
    uint64_t filterChecks{};
    void filters(GLuint id, int min, int mag, bool audit);
    void useProgram(GLuint id) { program = id; validState = false; }
    void releaseProgram(GLuint id);
    void closeCompiler();
    void setPrimary(GLuint id) { primary = id; }
    void selectTarget(GLuint id, int width, int height, bool depth);
    void enableTiming();
    void tuneStreams() {
        streams.enabled = properties.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU && !frames[0].stream.cached;
    }
    std::string timing(bool details) const { return details ? timings.breakdown() : timings.description(); }
    void mark(unsigned stage);
    void startRecorder(bool submit) { recorder.start(); asyncSubmit = submit; }
    void present(bool retain);
    void drain() { finishSubmit(); VK(vkQueueWaitIdle(queue)); }
    void sky(bool start, bool reuse);
    uint64_t terrainRestores() const { return still.reads; }
    void clear(int mask, bool shadowed);
    void arrays(GLenum mode, int first, int count);
    bool quads(const uint8_t *data, int stride, int count, int mask);
    void immediate(GLenum mode, const uint8_t *data, int count, bool colored);
    void listBegin(int id);
    void listEnd();
    void listPlay(int id, const float *model = nullptr);
    bool replayPlate(int dim, int bright, int texture, int half, int y);
    void pose(int id, float x, float y, float z, float pitch, float yaw, float roll);
    void forgetBuffer(int id);
    void listDelete(int id, int count);
    void forget(GLuint id);
    void texImage2D(GLuint id, int level, int internal, int width, int height, int border,
                    int format, int type, const uint8_t *data, size_t availableBytes);
    void subImage(GLuint id, int level, int x, int y, int width, int height, int format, int type, const uint32_t *data);
    uint64_t directTextureInits() const { return directTexInits; }
    uint64_t glTextureReadbacks() const { return glTexReadbacks; }
    void copyImage(GLuint id, int level, int dx, int dy, int x, int y, int width, int height);
    void read(int x, int y, int width, int height, int format, uint8_t *out);
    bool upload(int id, int capacity, int offset, const void *source, int size, int64_t budget, int coverage);
    bool uploadFallback(int id, const void *source, int bytes);
    bool drawFallback(int id);
    void discardFallback(int id);
    bool supportsLayers() const { return drawLayers; }
    uint32_t defaultTerrainMiB() const {
        VkDeviceSize local = 0;
        if (properties.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU)
            for (uint32_t i = 0; i < memory.memoryHeapCount; ++i)
                if (memory.memoryHeaps[i].flags & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT)
                    local = std::max(local, memory.memoryHeaps[i].size);
        return terrainBudgetMiB(local, terrainStride());
    }
    void layer(const int32_t *stream, int words, bool ordered);
    void discard(int id);
    void terrain(int id, const int32_t *ranges, int count);
    void cullBoxes(const float *boxes, const uint8_t *flags, uint8_t *outVis, int count, const float *viewProj16);
};
} // namespace terrain
