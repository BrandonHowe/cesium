#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>

namespace terrain {
namespace ring {

// Binary command ring opcodes (4-byte aligned, native endian).
// Each command starts with a uint32_t header: low 8 bits = opcode, upper 24 bits = arg/mask.
constexpr uint32_t OP_STATE_DELTA = 1;
constexpr uint32_t OP_MV_PARENT   = 2;
constexpr uint32_t OP_POSE        = 3;
constexpr uint32_t OP_PLAY        = 4;
constexpr uint32_t OP_PLATE       = 5;
constexpr uint32_t OP_FILTERS     = 6;
constexpr uint32_t OP_QUADS       = 7;

// Fine-grained state delta bits packed into bits [8..31] of OP_STATE_DELTA header.
constexpr uint32_t SD_ENABLE      = 1u << 0;  // int32 enable (4B)
constexpr uint32_t SD_COLOR       = 1u << 1;  // float[4] color (16B)
constexpr uint32_t SD_LIGHT_COORD = 1u << 2;  // float[2] lightTexCoord (8B)
constexpr uint32_t SD_NORMAL      = 1u << 3;  // float[3] normal (12B)
constexpr uint32_t SD_TEX0        = 1u << 4;  // int32 boundTex0 (4B)
constexpr uint32_t SD_TEX1        = 1u << 5;  // int32 boundTex1 (4B)
constexpr uint32_t SD_ALPHA       = 1u << 6;  // int32 func, float ref (8B)
constexpr uint32_t SD_DEPTH       = 1u << 7;  // int32 func, int32 mask (8B)
constexpr uint32_t SD_CULL        = 1u << 8;  // int32 cullMode, int32 frontFace (8B)
constexpr uint32_t SD_BLEND       = 1u << 9;  // int32 src, dst, srcA, dstA, logicOp (20B)
constexpr uint32_t SD_COLOR_MASK  = 1u << 10; // int32 colorMask (4B)
constexpr uint32_t SD_TEX_ENV     = 1u << 11; // int32 mode, combineRgb, float[4] color (24B)
constexpr uint32_t SD_LIGHTS      = 1u << 12; // float[4] ambient, light0, light1 (48B)
constexpr uint32_t SD_FOG         = 1u << 13; // int32 mode, float[4] color, float[4] params (36B)
constexpr uint32_t SD_VIEWPORT    = 1u << 14; // int32[4] vp, int32[4] sc, float lineW, polyF, polyU (44B)
constexpr uint32_t SD_TEXGEN      = 1u << 15; // uint32 packed modes + float[4][4] active planes (68B)
constexpr uint32_t SD_PROJECTION  = 1u << 16; // float[16] projection (64B)
constexpr uint32_t SD_TEX_MAT0    = 1u << 17; // float[16] texMatrix0 (64B)
constexpr uint32_t SD_TEX_MAT1    = 1u << 18; // float[16] texMatrix1 (64B)
constexpr uint32_t SD_ALL         = (1u << 19) - 1u;

constexpr size_t MAX_STATE_DELTA_BYTES = 4 + 4 + 16 + 8 + 12 + 4 + 4 + 8 + 8 + 8 + 20 + 4 + 24 + 48 + 36 + 44 + 68 + 64 + 64 + 64;
constexpr size_t MAX_INLINE_QUAD_BYTES = 49152;

// Decoded mirror of Shadow.java fixed-function state carried by the binary ring.
// Kept independent of Shadow.state so mid-batch flushes and --audit mode always see
// the exact state snapshot from the moment each command was encoded.
struct RingState {
    int32_t enable{};
    float color[4]{1.f, 1.f, 1.f, 1.f};
    float lightTexCoord[2]{};
    float normal[3]{0.f, 0.f, 1.f};
    int32_t boundTex[2]{};
    int32_t alphaFunc{0x0207};
    float alphaRef{};
    int32_t depthFunc{0x0201};
    int32_t depthMask{1};
    int32_t cullMode{0x0405};
    int32_t frontFace{0x0901};
    int32_t blendSrc{1}, blendDst{0}, blendSrcA{1}, blendDstA{0}, logicOp{0x1503};
    int32_t colorMask{15};
    int32_t texEnvMode{0x2100}, texEnvCombineRgb{0x2100};
    float texEnvColor[4]{};
    float ambient[4]{0.2f, 0.2f, 0.2f, 1.f};
    float light0[4]{0.f, 0.f, 1.f, 1.f};
    float light1[4]{0.f, 0.f, 1.f, 0.f};
    int32_t fogMode{0x0800};
    float fogColor[4]{};
    float fogParams[4]{0.f, 1.f, 1.f, 0.f};
    int32_t viewport[4]{};
    int32_t scissor[4]{};
    float lineWidth{1.f}, polyFactor{}, polyUnits{};
    uint32_t texGenModes{};
    float texGenPlanes[4][4]{};
    float projection[16]{1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
    float texMatrix0[16]{1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
    float texMatrix1[16]{1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
    float parentModel[16]{1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
};

// Advance ptr past the payload of OP_STATE_DELTA and update dst.
// Returns false if the buffer is truncated.
inline bool decodeStateDelta(RingState &dst, uint32_t mask, const uint8_t *&ptr, const uint8_t *end) noexcept {
    auto take = [&](void *out, size_t n) noexcept -> bool {
        if (size_t(end - ptr) < n) return false;
        std::memcpy(out, ptr, n);
        ptr += n;
        return true;
    };
    if (mask & SD_ENABLE)      { if (!take(&dst.enable, 4)) return false; }
    if (mask & SD_COLOR)       { if (!take(dst.color, 16)) return false; }
    if (mask & SD_LIGHT_COORD) { if (!take(dst.lightTexCoord, 8)) return false; }
    if (mask & SD_NORMAL)      { if (!take(dst.normal, 12)) return false; }
    if (mask & SD_TEX0)        { if (!take(&dst.boundTex[0], 4)) return false; }
    if (mask & SD_TEX1)        { if (!take(&dst.boundTex[1], 4)) return false; }
    if (mask & SD_ALPHA)       { if (!take(&dst.alphaFunc, 4) || !take(&dst.alphaRef, 4)) return false; }
    if (mask & SD_DEPTH)       { if (!take(&dst.depthFunc, 4) || !take(&dst.depthMask, 4)) return false; }
    if (mask & SD_CULL)        { if (!take(&dst.cullMode, 4) || !take(&dst.frontFace, 4)) return false; }
    if (mask & SD_BLEND)       {
        int32_t b[5];
        if (!take(b, 20)) return false;
        dst.blendSrc = b[0]; dst.blendDst = b[1]; dst.blendSrcA = b[2]; dst.blendDstA = b[3]; dst.logicOp = b[4];
    }
    if (mask & SD_COLOR_MASK)  { if (!take(&dst.colorMask, 4)) return false; }
    if (mask & SD_TEX_ENV)     {
        if (!take(&dst.texEnvMode, 4) || !take(&dst.texEnvCombineRgb, 4) || !take(dst.texEnvColor, 16)) return false;
    }
    if (mask & SD_LIGHTS)      {
        if (!take(dst.ambient, 16) || !take(dst.light0, 16) || !take(dst.light1, 16)) return false;
    }
    if (mask & SD_FOG)         {
        if (!take(&dst.fogMode, 4) || !take(dst.fogColor, 16) || !take(dst.fogParams, 16)) return false;
    }
    if (mask & SD_VIEWPORT)    {
        if (!take(dst.viewport, 16) || !take(dst.scissor, 16) || !take(&dst.lineWidth, 4)
            || !take(&dst.polyFactor, 4) || !take(&dst.polyUnits, 4)) return false;
    }
    if (mask & SD_TEXGEN)      {
        if (!take(&dst.texGenModes, 4) || !take(dst.texGenPlanes, 64)) return false;
    }
    if (mask & SD_PROJECTION)  { if (!take(dst.projection, 64)) return false; }
    if (mask & SD_TEX_MAT0)    { if (!take(dst.texMatrix0, 64)) return false; }
    if (mask & SD_TEX_MAT1)    { if (!take(dst.texMatrix1, 64)) return false; }
    return true;
}

// Compute post-multiplied model-part pose matrix: parent * T(x,y,z) * Rz(roll) * Ry(yaw) * Rx(pitch).
// Matches Minecraft ModelRenderer's float conversion from radians to GL degrees.
inline void computePoseMatrix(float * __restrict dst, const float * __restrict parent,
                              float x, float y, float z, float pitch, float yaw, float roll) noexcept {
    alignas(16) float m[16];
    std::memcpy(m, parent, sizeof(m));
    if (x != 0.f || y != 0.f || z != 0.f) {
        for (int i = 0; i < 4; ++i)
            m[12 + i] += m[i] * x + m[4 + i] * y + m[8 + i] * z;
    }
    auto rotate = [&m](int a, int b, float angle) {
        if (angle == 0.f) return;
        float radians = angle * 57.295776f * .017453292519943295f;
        float c = std::cos(radians), s = std::sin(radians);
        for (int i = 0; i < 4; ++i) {
            float first = m[a + i], second = m[b + i];
            m[a + i] = first * c + second * s;
            m[b + i] = second * c - first * s;
        }
    };
    rotate(0, 4, roll);
    rotate(8, 0, yaw);
    rotate(4, 8, pitch);
    std::memcpy(dst, m, sizeof(m));
}

// Immutable per-frame structures for offloading pose matrix math + InstanceData SSBO writes
// to the TerrainVK-Rec worker thread.
struct alignas(16) PoseParent {
    float m[16];
};
static_assert(sizeof(PoseParent) == 64);

// Mirrors bytes [64..127] of terrain::InstanceData exactly.
struct alignas(16) PoseTemplate {
    float color[4];
    float tint[4];
    uint32_t meta[4];
    float params[4];
};
static_assert(sizeof(PoseTemplate) == 64);

struct PoseTask {
    uint32_t slot;
    uint32_t parentIdx;
    uint32_t templateIdx;
    uint16_t instFlags;
    uint16_t hasPose;
    float x, y, z, pitch, yaw, roll;
};
static_assert(sizeof(PoseTask) == 40);

// Execute a contiguous slice of PoseTasks, writing 128-byte aligned InstanceData entries
// sequentially into host-visible (potentially write-combined) SSBO memory.
inline void executePoseTasks(uint8_t * __restrict instBase, const PoseTask * __restrict tasks,
                             uint32_t count, const PoseParent * __restrict parents,
                             const PoseTemplate * __restrict templates) noexcept {
    alignas(16) struct PackedInstance {
        float model[16];
        PoseTemplate body;
    } inst;
    static_assert(sizeof(PackedInstance) == 128);
    for (uint32_t i = 0; i < count; ++i) {
        const PoseTask &t = tasks[i];
        const float *parent = parents[t.parentIdx].m;
        if (t.hasPose) {
            computePoseMatrix(inst.model, parent, t.x, t.y, t.z, t.pitch, t.yaw, t.roll);
        } else {
            std::memcpy(inst.model, parent, sizeof(inst.model));
        }
        inst.body = templates[t.templateIdx];
        inst.body.meta[0] |= uint32_t(t.instFlags);
        std::memcpy(instBase + size_t(t.slot) * sizeof(PackedInstance), &inst, sizeof(PackedInstance));
    }
}

} // namespace ring
} // namespace terrain
