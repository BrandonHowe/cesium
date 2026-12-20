#pragma once
#define VK_USE_PLATFORM_XLIB_KHR
#define GL_GLEXT_PROTOTYPES
#include <vulkan/vulkan.h>
#include "recorder.hpp"
#include "packing.hpp"
#include "occlusion.hpp"
#include "timing.hpp"
#include "stream.hpp"
#include <GL/gl.h>
#include <GL/glext.h>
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
struct Mesh {
    GLenum mode{};
    std::vector<Vertex> vertices;
    bool color{}, light{}, normal{};
    Buffer resident;
    const uint8_t *raw{};
    uint32_t length{};
    uint64_t generation{};
    struct Label {
        uint64_t bright{};
        int half{}, y{};
        uint32_t slot{};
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
struct Pipeline {
    // Small, translated Vk enum values and toggles. Keep the GL comparison
    // code, fog mode and user shader id wide enough for their original values.
    uint8_t topology{}, blend{}, src{}, dst{}, srcA{}, dstA{}, mask{}, terrain{};
    uint8_t batch{}, clear{};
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
        uint32_t flags = k.terrain | k.batch << 1 | k.clear << 2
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
constexpr uint32_t MATERIALS = 512;
constexpr uint16_t MATERIAL_TABLE = 2048;
struct Sample {
    VkDescriptorSet binding{};
    uint32_t material{}; // one-based. Zero selects the individual texture path.
};
struct Texture {
    uint64_t writeID{};
    Image image{};
    int mode{-1};
    struct Slot : Sample {
        uint64_t version{};
        int filter{-1};
    };
    std::array<Slot, FRAMES * 2> slots{};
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
    std::map<std::pair<VkImageView, VkSampler>, Sample> bindings;
    VkDescriptorPool materialPool{};
    VkDescriptorSet materials{};
    std::vector<std::function<void()>> garbage;
    Buffer stream, alternate;
    bool hostStream{};
    // Never grow after publishing host pointers to the recorder.
    std::vector<VkMultiDrawIndexedInfoEXT> multi;
    uint32_t multiUsed{}, jobCount{}, viewCount{};
    std::vector<occlusion::View> views;
    std::vector<occlusion::Job> jobs;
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
    VkExtent2D extent{};
    bool vsync{}, resize{}, multiDraw{}, drawLayers{}, wideLines{}, haveLogic{}, fogDistance{};
    bool wantDirect{}, directSwap{};
    std::vector<VkImage> swapImages;
    std::vector<VkImageView> swapViews;
    bool acquire(bool early);
    void waitForImage(VkSubmitInfo &info);
    std::vector<VkSemaphore> finished;
    VkShaderModule vertex{}, packedVertex{}, fragment{}, clearVertex{}, clearFragment{};
    VkDescriptorSetLayout uniformLayout{}, textureLayout{};
    VkDescriptorSetLayout materialLayout{};
    VkShaderModule modelVertex{}, modelFragment{};
    uint32_t sourceMaterial{};
    bool materialTable{}, sharedParts{}, tableBound{};
    uint64_t textureJoins{};
    VkPipelineLayout pipelineLayout{};
    VkPipelineCache pipelineCache{};
    GLuint program{};
    void *compilerLibrary{};
    std::unordered_map<GLuint, Program> programs;
    void effectState(Uniform &u, VkDescriptorSet *sets);
    std::unordered_map<Pipeline, VkPipeline, PipelineHash> pipelines;
    struct PipelineSlot { Pipeline key{}; VkPipeline handle{}; };
    std::array<PipelineSlot, 256> fixedPipelines{};
    std::map<uint32_t, VkSampler> samplers;
    std::unordered_map<GLuint, Texture> textures;
    std::unordered_map<GLuint, Target> targets;
    GLuint primary{};
    Target *target{};
    VkExtent2D size() const {
        return target ? VkExtent2D{target->color.width, target->color.height} : extent;
    }
    Image &snapshot();
    void forgetTarget(GLuint texture);
    struct Page {
        uint32_t offset, bytes;
        float low[3]{}, high[3]{};
        occlusion::Coverage coverage;
    };
    Buffer terrainHeap, dictionary;
    bool terrainGrowthFailed{};
    occlusion::Sweep sweep{};
    uint64_t phase{1};
    bool fullView{}, clipTerrain{};
    std::unique_ptr<Vocabulary> vocabulary;
    uint32_t terrainStride() const { return vocabulary ? 16u : 28u; }
    uint32_t terrainQuad() const { return terrainStride() * 4; }
    std::map<uint32_t, int> pageOrder;
    std::unordered_map<int, Page> pages;
    bool placePage(int id, uint32_t capacity, uint32_t budget);
    std::unordered_map<int, Mesh> staticMeshes;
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
    void terrainKey(const int32_t *from, const int32_t *end, const float *model);
    void resolveTerrain();
    void copyTerrain(bool restore);
    uint64_t skyLayers{};
    std::vector<DrawCall> background;
    void resetBindings();
    void emitSky();
    bool insideFarPlane(const int32_t *commands, const int32_t *end, const float *model) const;
    void issue(uint32_t count, int base = 0, bool indexed = true);
    VkPipeline bound{};
    VkBuffer boundBuffer{};
    VkDeviceSize boundOffset{};
    VkDescriptorSet boundTextures[2]{};
    DynamicState boundDynamic{};
    bool boundDynamicValid{};
    void applyDynamic(const DynamicState &next);
    std::unordered_map<int, std::vector<Mesh>> lists;
    // The vector stays immutable after listEnd. A map rehash preserves
    // references, and releaseList evicts before deletion or recompilation.
    struct Box { int id{}; const Mesh *mesh{}; };
    Box boxes[1024]{};
    Box &box(int id) { return boxes[unsigned(id) % std::size(boxes)]; }
    static bool modelBox(const Mesh &mesh);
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
    uint64_t colorHints{}, lightHints{}, textureHints{};
    Pipeline fixed{};
    DynamicState fixedDyn{};
    // Model parts transform a local copy. Siblings can share the GL parent.
    static constexpr int ModelMatrix = 2048;
    float parentModel[16]{};
    bool parentKnown{};
    bool refreshObject();
    void loadState();
    // One slot per Java label, allocated on demand. A full pool or
    // excessive text length falls back to ordinary font rendering.
    static constexpr uint32_t LABEL_BYTES = 16384;
    Buffer labelBuffer;
    std::array<bool, 512> labelSlots{};
    bool noLabelBuffer{};
    uint64_t labelHits{}, labelBuilds{}, labelReleases{};
    bool validState{}, boundIndices{}, dynamicReady{};
    static constexpr size_t PARTS = 64, PART_VERTICES = 24;
    static constexpr size_t PART_BYTES = 24 * sizeof(float);
    static constexpr size_t UNIFORM_RANGE = sizeof(Uniform) + PARTS * PART_BYTES;
    uint32_t partCount{};
    size_t partData{}, partVertices{};
    struct Assembly {
        uint64_t ids[PARTS]{};
        uint32_t count{}, offset{};
    };
    // Small, immutable sequences such as a player body or one armor layer.
    // Entries point into append-only storage, never reused by a frame in flight.
    std::array<Assembly, 1024> assemblies{};
    Buffer modelCache;
    uint32_t modelBytes{};
    uint64_t generation{}, modelHits{}, modelMisses{};
    const Mesh *partMeshes[PARTS]{};
    void recordPart(const float *model);
    void finishParts();
    uint32_t memoryType(uint32_t mask, VkMemoryPropertyFlags flags);
    Buffer buffer(VkDeviceSize size, VkBufferUsageFlags use, bool host, bool cached = false);
    Image image(uint32_t width, uint32_t height, uint32_t levels, VkFormat format, VkImageUsageFlags usage);
    void destroy(Buffer b);
    void destroy(Image img);
    void createSurface(Display *display, Window window);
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
    VkRect2D scissor() const;
    void clearChannels(const float *color, uint32_t mask, const VkRect2D &clip);
    void flush(bool resume);
    void transition(VkImage image, VkImageLayout oldLayout, VkImageLayout layout, int levels = 1);
    void barrier(VkPipelineStageFlags before, VkAccessFlags src, VkPipelineStageFlags after, VkAccessFlags dst);
    size_t reserve(size_t bytes, size_t alignment = 4);
    VkDescriptorSet descriptor(VkDescriptorSetLayout layout);
    Sample sample(const Image &img, uint32_t mode);
    VkDescriptorSet binding(GLuint id, uint32_t *index = nullptr);
    Image &texture(GLuint id);
    void state(Uniform &u, Pipeline &p, DynamicState &d, VkDescriptorSet *bindings, int changes);
    void bind(const Mesh &mesh, bool terrain, VkBuffer vertices, VkDeviceSize offset, bool batch = false,
              const float *model = nullptr, uint32_t layerCommands = 0, bool label = false);
    void draw(const Mesh &mesh, const float *model = nullptr);
    void releaseList(int id);
    void makeResident(Mesh &mesh);
    void dispatch(Mesh mesh);
    void cleanup();
public:
    Renderer() = default;
    Renderer(const Renderer &) = delete;
    Renderer &operator=(const Renderer &) = delete;
    ~Renderer() { cleanup(); }
    std::string init(Display *display, Window window, bool synchronized, bool swap, bool compact, bool hostMulti, bool materials, bool cull);
    void reconfigure(Display *display, Window window, bool synchronized);
    void changes(int mask, int texture = 0, int flags = 0) {
        modelTexture = texture;
        modelFlags = flags;
        if (mask & ModelMatrix) parentKnown = false;
        if (mask < 0) validState = false;
        else dirty |= mask & ~ModelMatrix;
    }
    void compiler(const char *path);
    void compile(GLuint id, const char *vertex, const char *fragment, const GLint *uniforms, const GLint *samplers);
    void resetSampler();
    uint64_t filterChecks{};
    void filters(int min, int mag, bool audit);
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
    void clear(int mask);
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
    void subImage(int level, int x, int y, int width, int height, int format, int type, const uint32_t *data);
    void copyImage(int level, int dx, int dy, int x, int y, int width, int height);
    void read(int x, int y, int width, int height, int format, uint8_t *out);
    bool upload(int id, int capacity, int offset, const void *source, int size, int budget, int coverage);
    bool supportsLayers() const { return drawLayers; }
    uint32_t defaultTerrainMiB() const {
        VkDeviceSize local = 0;
        if (properties.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU)
            for (uint32_t i = 0; i < memory.memoryHeapCount; ++i)
                if (memory.memoryHeaps[i].flags & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT)
                    local = std::max(local, memory.memoryHeaps[i].size);
        return terrainBudgetMiB(local, terrainStride());
    }
    void layer(const int32_t *stream, int words);
    void discard(int id);
    void terrain(int id, const int32_t *ranges, int count);
};
} // namespace terrain
