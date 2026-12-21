#include "backend.hpp"
#include <cmath>

namespace terrain {
namespace {
bool isIdentityMat4(const float *m) {
    static constexpr float id[16] = {
        1.f, 0.f, 0.f, 0.f,
        0.f, 1.f, 0.f, 0.f,
        0.f, 0.f, 1.f, 0.f,
        0.f, 0.f, 0.f, 1.f
    };
    return std::memcmp(m, id, sizeof(id)) == 0;
}

VkBlendFactor ringBlend(GLenum f) {
    switch (f) {
    case GL_ZERO: return VK_BLEND_FACTOR_ZERO;
    case GL_ONE: return VK_BLEND_FACTOR_ONE;
    case GL_SRC_COLOR: return VK_BLEND_FACTOR_SRC_COLOR;
    case GL_ONE_MINUS_SRC_COLOR: return VK_BLEND_FACTOR_ONE_MINUS_SRC_COLOR;
    case GL_DST_COLOR: return VK_BLEND_FACTOR_DST_COLOR;
    case GL_ONE_MINUS_DST_COLOR: return VK_BLEND_FACTOR_ONE_MINUS_DST_COLOR;
    case GL_SRC_ALPHA: return VK_BLEND_FACTOR_SRC_ALPHA;
    case GL_ONE_MINUS_SRC_ALPHA: return VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
    case GL_DST_ALPHA: return VK_BLEND_FACTOR_DST_ALPHA;
    case GL_ONE_MINUS_DST_ALPHA: return VK_BLEND_FACTOR_ONE_MINUS_DST_ALPHA;
    case GL_SRC_ALPHA_SATURATE: return VK_BLEND_FACTOR_SRC_ALPHA_SATURATE;
    default: return VK_BLEND_FACTOR_ONE;
    }
}

uint8_t computeCullMode(int32_t cullMode, int32_t frontFace) {
    uint8_t c = cullMode == GL_BACK ? VK_CULL_MODE_BACK_BIT :
                cullMode == GL_FRONT ? VK_CULL_MODE_FRONT_BIT : VK_CULL_MODE_FRONT_AND_BACK;
    if (frontFace == GL_CW && c != VK_CULL_MODE_FRONT_AND_BACK)
        c ^= VK_CULL_MODE_FRONT_AND_BACK;
    return c;
}

constexpr uint32_t ASYNC_POSE_CHUNK = 256;

void applyRingTexGen(Uniform &u, const ring::RingState &rs) noexcept {
    u.flags[0] &= ~128;
    u.flags[3] = 0;
    const int32_t en = rs.enable;
    if (!(en & shadow::ENABLE_TEX_GEN)) return;
    for (int i = 0; i < 4; ++i) {
        if (!(en & (shadow::ENABLE_TEX_GEN_S << i))) continue;
        uint32_t m = (rs.texGenModes >> (i * 8)) & 0xFFu;
        if (m != 1u && m != 2u) continue;
        for (int j = 0; j < 4; ++j) u.texgen[i][j] = rs.texGenPlanes[i][j];
        u.flags[0] |= 128;
        u.flags[3] |= (m == 2u ? 17 : 1) << i;
    }
}
} // namespace

void Renderer::initRing(const uint8_t *buf, size_t capacity, bool allowAsyncPose) {
    require(buf && capacity >= ring::MAX_STATE_DELTA_BYTES + 256, "Invalid command ring buffer");
    ringBuf = buf;
    ringCapacity = capacity;
    asyncPose = allowAsyncPose;
    ringState = {};
    ringHasState = false;
    ringOwnsCached = false;
    ringBatchValid = ringParentValid = ringTemplateValid = false;
    ringNormDirty = true;
}

void Renderer::updateCachedNormal() {
    float nx = cachedData.normal[0], ny = cachedData.normal[1], nz = cachedData.normal[2];
    float len = std::sqrt(nx * nx + ny * ny + nz * nz);
    if (len > 0.f) { nx /= len; ny /= len; nz /= len; }
    auto pack16 = [](float v) -> uint16_t {
        return uint16_t(int16_t(std::lround(std::clamp(v, -1.f, 1.f) * 32767.f)));
    };
    cachedNormX = pack16(nx);
    cachedNormY = pack16(ny);
    cachedNormZ = pack16(nz);
    ringNormDirty = false;
}

void Renderer::rebuildCachedFromRing() {
    require(ringHasState, "Ring draw before initial state delta");
    dirty = 0;
    dynamicReady = false;
    passGlobalsDirty = lightSetDirty = texMatDirty = true;
    ringBatchValid = ringTemplateValid = false;
    ringNormDirty = true;
    knownParameters = 0;
    cachedData = {};
    cachedKey = {};
    cachedDyn = {};
    cachedSets[0] = cachedSets[1] = VK_NULL_HANDLE;

    const auto &rs = ringState;
    const int32_t en = rs.enable;

    std::memcpy(cachedData.projection, rs.projection, sizeof(cachedData.projection));
    std::memcpy(cachedData.color, rs.color, sizeof(cachedData.color));

    alphaFunction = rs.alphaFunc;
    cachedData.normal[3] = rs.alphaRef;
    cachedData.flags[1] = (en & shadow::ENABLE_ALPHA_TEST) ? rs.alphaFunc : 0;

    if (en & shadow::ENABLE_FOG) {
        cachedData.flags[2] = rs.fogMode;
        std::memcpy(cachedData.fogColor, rs.fogColor, sizeof(cachedData.fogColor));
        std::memcpy(cachedData.fog, rs.fogParams, sizeof(cachedData.fog));
    }

    if (en & shadow::ENABLE_LIGHTING) {
        cachedData.flags[0] |= 16;
        std::memcpy(cachedData.ambient, rs.ambient, sizeof(cachedData.ambient));
        if (en & shadow::ENABLE_LIGHT0) std::memcpy(cachedData.light0, rs.light0, sizeof(cachedData.light0));
        if (en & shadow::ENABLE_LIGHT1) std::memcpy(cachedData.light1, rs.light1, sizeof(cachedData.light1));
        std::memcpy(cachedData.normal, rs.normal, 3 * sizeof(float));
    }

    fixedDyn.cull = computeCullMode(rs.cullMode, rs.frontFace);
    cachedDyn.cull = (en & shadow::ENABLE_CULL_FACE) ? fixedDyn.cull : uint8_t(VK_CULL_MODE_NONE);

    cachedDyn.depthTest = (en & shadow::ENABLE_DEPTH_TEST) != 0;
    fixedDyn.depthWrite = uint8_t(rs.depthMask != 0);
    fixedDyn.depthOp = uint8_t(rs.depthFunc - GL_NEVER);
    cachedDyn.depthWrite = cachedDyn.depthTest && fixedDyn.depthWrite;
    cachedDyn.depthOp = cachedDyn.depthTest ? fixedDyn.depthOp : uint8_t(VK_COMPARE_OP_ALWAYS);

    if (haveLogic && (en & shadow::ENABLE_COLOR_LOGIC_OP)) {
        cachedKey.blend = 2;
        cachedKey.src = uint8_t(rs.logicOp - GL_CLEAR);
    } else if (en & shadow::ENABLE_BLEND) {
        cachedKey.blend = 1;
        cachedKey.src = fixed.src = ringBlend(rs.blendSrc);
        cachedKey.dst = fixed.dst = ringBlend(rs.blendDst);
        cachedKey.srcA = fixed.srcA = ringBlend(rs.blendSrcA);
        cachedKey.dstA = fixed.dstA = ringBlend(rs.blendDstA);
    }

    cachedKey.mask = uint8_t(rs.colorMask & 15);
    cachedDyn.depthBias = (en & shadow::ENABLE_POLYGON_OFFSET_FILL) != 0;

    std::memcpy(cachedData.tex, rs.texMatrix0, sizeof(cachedData.tex));
    texMatrixIdentity = isIdentityMat4(cachedData.tex);
    std::memcpy(cachedData.lightMatrix, rs.texMatrix1, sizeof(cachedData.lightMatrix));
    applyRingTexGen(cachedData, rs);

    cachedData.constantLight[0] = rs.lightTexCoord[0];
    cachedData.constantLight[1] = rs.lightTexCoord[1];
    cachedData.constantLight[2] = 0.f;
    cachedData.constantLight[3] = 1.f;

    GLuint id0 = (en & shadow::ENABLE_TEXTURE0) ? GLuint(rs.boundTex[0]) : 0u;
    if (id0) cachedData.flags[0] |= 1;
    sourceID[0] = id0;
    if (entityReady) {
        sourceMaterial = id0 ? resolveMaterial(id0) : INVALID_MATERIAL;
        cachedSets[0] = VK_NULL_HANDLE;
    } else {
        sourceMaterial = INVALID_MATERIAL;
        cachedSets[0] = binding(id0);
    }

    GLuint id1 = (en & shadow::ENABLE_TEXTURE1) ? GLuint(rs.boundTex[1]) : 0u;
    if (id1) {
        cachedData.flags[0] |= 2;
        if (rs.texEnvMode == GL_COMBINE && rs.texEnvCombineRgb == GL_INTERPOLATE) {
            std::memcpy(cachedData.tint, rs.texEnvColor, sizeof(cachedData.tint));
            cachedData.flags[0] |= 32;
        }
    }
    sourceID[1] = id1;
    cachedSets[1] = binding(id1);

    validState = true;
    ringOwnsCached = true;
}

void Renderer::applyRingStateDelta(uint32_t mask, const uint8_t *&ptr, const uint8_t *end) {
    const int32_t oldEn = ringState.enable;
    require(ring::decodeStateDelta(ringState, mask, ptr, end), "Truncated ring state delta");
    ringHasState = true;
    if (!validState || !ringOwnsCached) {
        validState = false;
        return;
    }

    const auto &rs = ringState;
    const int32_t en = rs.enable;
    bool refreshTex0 = false, refreshTex1 = false, refreshLights = false, refreshBlend = false, refreshTexGen = false;

    if (mask & ring::SD_ENABLE) {
        const int32_t diff = en ^ oldEn;
        if (diff & shadow::ENABLE_ALPHA_TEST) {
            cachedData.flags[1] = (en & shadow::ENABLE_ALPHA_TEST) ? rs.alphaFunc : 0;
            cachedData.normal[3] = rs.alphaRef;
            ringTemplateValid = false;
        }
        if (diff & shadow::ENABLE_FOG) {
            if (en & shadow::ENABLE_FOG) {
                cachedData.flags[2] = rs.fogMode;
                std::memcpy(cachedData.fogColor, rs.fogColor, sizeof(cachedData.fogColor));
                std::memcpy(cachedData.fog, rs.fogParams, sizeof(cachedData.fog));
                passGlobalsDirty = true;
            } else {
                cachedData.flags[2] = 0;
            }
            ringBatchValid = ringTemplateValid = false;
        }
        if (diff & (shadow::ENABLE_LIGHTING | shadow::ENABLE_LIGHT0 | shadow::ENABLE_LIGHT1)) {
            refreshLights = true;
        }
        if (diff & shadow::ENABLE_CULL_FACE) {
            cachedDyn.cull = (en & shadow::ENABLE_CULL_FACE) ? fixedDyn.cull : uint8_t(VK_CULL_MODE_NONE);
            ringBatchValid = false;
        }
        if (diff & shadow::ENABLE_DEPTH_TEST) {
            cachedDyn.depthTest = (en & shadow::ENABLE_DEPTH_TEST) != 0;
            cachedDyn.depthWrite = cachedDyn.depthTest && fixedDyn.depthWrite;
            cachedDyn.depthOp = cachedDyn.depthTest ? fixedDyn.depthOp : uint8_t(VK_COMPARE_OP_ALWAYS);
            ringBatchValid = false;
        }
        if (diff & (shadow::ENABLE_BLEND | shadow::ENABLE_COLOR_LOGIC_OP)) {
            refreshBlend = true;
        }
        if (diff & shadow::ENABLE_POLYGON_OFFSET_FILL) {
            cachedDyn.depthBias = (en & shadow::ENABLE_POLYGON_OFFSET_FILL) != 0;
            dynamicReady = false;
            ringBatchValid = false;
        }
        if (diff & shadow::ENABLE_SCISSOR_TEST) {
            dynamicReady = false;
            ringBatchValid = false;
        }
        if (diff & shadow::ENABLE_TEXTURE0) refreshTex0 = true;
        if (diff & shadow::ENABLE_TEXTURE1) refreshTex1 = true;
        if (diff & shadow::ENABLE_TEX_GEN) refreshTexGen = true;
    }

    if (mask & ring::SD_COLOR) {
        std::memcpy(cachedData.color, rs.color, sizeof(cachedData.color));
        ringTemplateValid = false;
    }
    if (mask & ring::SD_LIGHT_COORD) {
        cachedData.constantLight[0] = rs.lightTexCoord[0];
        cachedData.constantLight[1] = rs.lightTexCoord[1];
        cachedData.constantLight[2] = 0.f;
        cachedData.constantLight[3] = 1.f;
        ringTemplateValid = false;
    }
    if (mask & ring::SD_NORMAL) {
        std::memcpy(cachedData.normal, rs.normal, 3 * sizeof(float));
        ringNormDirty = true;
        ringTemplateValid = false;
    }
    if (mask & ring::SD_TEX0) refreshTex0 = true;
    if (mask & ring::SD_TEX1) refreshTex1 = true;

    if (mask & ring::SD_ALPHA) {
        alphaFunction = rs.alphaFunc;
        cachedData.normal[3] = rs.alphaRef;
        if (en & shadow::ENABLE_ALPHA_TEST) {
            cachedData.flags[1] = rs.alphaFunc;
            ringTemplateValid = false;
        }
    }
    if (mask & ring::SD_DEPTH) {
        fixedDyn.depthWrite = uint8_t(rs.depthMask != 0);
        fixedDyn.depthOp = uint8_t(rs.depthFunc - GL_NEVER);
        cachedDyn.depthWrite = cachedDyn.depthTest && fixedDyn.depthWrite;
        cachedDyn.depthOp = cachedDyn.depthTest ? fixedDyn.depthOp : uint8_t(VK_COMPARE_OP_ALWAYS);
        ringBatchValid = false;
    }
    if (mask & ring::SD_CULL) {
        fixedDyn.cull = computeCullMode(rs.cullMode, rs.frontFace);
        if (en & shadow::ENABLE_CULL_FACE) {
            cachedDyn.cull = fixedDyn.cull;
            ringBatchValid = false;
        }
    }
    if (mask & ring::SD_BLEND) refreshBlend = true;
    if (refreshBlend) {
        cachedKey.blend = cachedKey.src = cachedKey.dst = cachedKey.srcA = cachedKey.dstA = 0;
        if (haveLogic && (en & shadow::ENABLE_COLOR_LOGIC_OP)) {
            cachedKey.blend = 2;
            cachedKey.src = uint8_t(rs.logicOp - GL_CLEAR);
        } else if (en & shadow::ENABLE_BLEND) {
            cachedKey.blend = 1;
            cachedKey.src = fixed.src = ringBlend(rs.blendSrc);
            cachedKey.dst = fixed.dst = ringBlend(rs.blendDst);
            cachedKey.srcA = fixed.srcA = ringBlend(rs.blendSrcA);
            cachedKey.dstA = fixed.dstA = ringBlend(rs.blendDstA);
        }
        ringBatchValid = false;
    }
    if (mask & ring::SD_COLOR_MASK) {
        cachedKey.mask = uint8_t(rs.colorMask & 15);
        ringBatchValid = false;
    }
    if (mask & ring::SD_TEX_ENV) {
        if (cachedData.flags[0] & 2) {
            cachedData.flags[0] &= ~32;
            if (rs.texEnvMode == GL_COMBINE && rs.texEnvCombineRgb == GL_INTERPOLATE) {
                std::memcpy(cachedData.tint, rs.texEnvColor, sizeof(cachedData.tint));
                cachedData.flags[0] |= 32;
            }
            ringTemplateValid = false;
        }
    }
    if (mask & ring::SD_LIGHTS) refreshLights = true;
    if (refreshLights) {
        cachedData.flags[0] &= ~16;
        if (en & shadow::ENABLE_LIGHTING) {
            cachedData.flags[0] |= 16;
            std::memcpy(cachedData.ambient, rs.ambient, sizeof(cachedData.ambient));
            if (en & shadow::ENABLE_LIGHT0) std::memcpy(cachedData.light0, rs.light0, sizeof(cachedData.light0));
            else std::memset(cachedData.light0, 0, sizeof(cachedData.light0));
            if (en & shadow::ENABLE_LIGHT1) std::memcpy(cachedData.light1, rs.light1, sizeof(cachedData.light1));
            else std::memset(cachedData.light1, 0, sizeof(cachedData.light1));
            std::memcpy(cachedData.normal, rs.normal, 3 * sizeof(float));
            lightSetDirty = true;
            ringNormDirty = true;
        }
        ringTemplateValid = false;
    }
    if (mask & ring::SD_FOG) {
        if (en & shadow::ENABLE_FOG) {
            cachedData.flags[2] = rs.fogMode;
            std::memcpy(cachedData.fogColor, rs.fogColor, sizeof(cachedData.fogColor));
            std::memcpy(cachedData.fog, rs.fogParams, sizeof(cachedData.fog));
            passGlobalsDirty = true;
            ringBatchValid = ringTemplateValid = false;
        }
    }
    if (mask & ring::SD_VIEWPORT) {
        dynamicReady = false;
        ringBatchValid = false;
    }
    if (mask & ring::SD_TEXGEN) refreshTexGen = true;
    if (refreshTexGen) {
        applyRingTexGen(cachedData, rs);
        ringBatchValid = ringTemplateValid = false;
    }
    if (mask & ring::SD_PROJECTION) {
        std::memcpy(cachedData.projection, rs.projection, sizeof(cachedData.projection));
        passGlobalsDirty = true;
        ringTemplateValid = false;
    }
    if (mask & ring::SD_TEX_MAT0) {
        std::memcpy(cachedData.tex, rs.texMatrix0, sizeof(cachedData.tex));
        texMatrixIdentity = isIdentityMat4(cachedData.tex);
        texMatDirty = true;
        ringTemplateValid = false;
    }
    if (mask & ring::SD_TEX_MAT1) {
        std::memcpy(cachedData.lightMatrix, rs.texMatrix1, sizeof(cachedData.lightMatrix));
        passGlobalsDirty = true;
        ringTemplateValid = false;
    }

    if (refreshTex0) {
        GLuint id0 = (en & shadow::ENABLE_TEXTURE0) ? GLuint(rs.boundTex[0]) : 0u;
        if (id0 != sourceID[0] || bool(cachedData.flags[0] & 1) != bool(id0)) {
            cachedData.flags[0] &= ~1;
            if (id0) cachedData.flags[0] |= 1;
            sourceID[0] = id0;
            if (entityReady) {
                sourceMaterial = id0 ? resolveMaterial(id0) : INVALID_MATERIAL;
                cachedSets[0] = VK_NULL_HANDLE;
                if (id0 && sourceMaterial == INVALID_MATERIAL) ringBatchValid = false;
            } else {
                sourceMaterial = INVALID_MATERIAL;
                cachedSets[0] = binding(id0);
            }
            ringTemplateValid = false;
        }
    }
    if (refreshTex1) {
        GLuint id1 = (en & shadow::ENABLE_TEXTURE1) ? GLuint(rs.boundTex[1]) : 0u;
        if (id1 != sourceID[1] || bool(cachedData.flags[0] & 2) != bool(id1)) {
            cachedData.flags[0] &= ~(2 | 32);
            if (id1) {
                cachedData.flags[0] |= 2;
                if (rs.texEnvMode == GL_COMBINE && rs.texEnvCombineRgb == GL_INTERPOLATE) {
                    std::memcpy(cachedData.tint, rs.texEnvColor, sizeof(cachedData.tint));
                    cachedData.flags[0] |= 32;
                }
            }
            sourceID[1] = id1;
            cachedSets[1] = binding(id1);
            ringBatchValid = ringTemplateValid = false;
        }
    }
}

void Renderer::applyRingFilters(GLuint id, int min, int mag) {
    if (!id) return;
    auto it = textures.find(id);
    if (it == textures.end() || it->second.mode < 0) {
        if (!shadowAudit) {
            ScopedBindTex2D bind(id);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, min);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, mag);
        }
        return;
    }
    auto &tex = it->second;
    int next = (tex.mode & 48) | (mag == GL_LINEAR ? 1 : 0)
             | (min == GL_LINEAR || min == GL_LINEAR_MIPMAP_LINEAR ? 2 : 0)
             | (min == GL_LINEAR_MIPMAP_LINEAR || min == GL_NEAREST_MIPMAP_LINEAR ? 12 : 0);
    if (next == tex.mode) return;
    tex.mode = next;
    if (validState) {
        if (sourceID[0] == id) {
            if (entityReady) {
                sourceMaterial = (cachedData.flags[0] & 1) ? resolveMaterial(id) : INVALID_MATERIAL;
                cachedSets[0] = VK_NULL_HANDLE;
                if ((cachedData.flags[0] & 1) && sourceMaterial == INVALID_MATERIAL) ringBatchValid = false;
            } else {
                sourceMaterial = INVALID_MATERIAL;
                cachedSets[0] = binding(id);
            }
            ringTemplateValid = false;
        }
        if (sourceID[1] == id) {
            cachedSets[1] = binding(id);
            ringBatchValid = false;
        }
    }
}

void Renderer::ringDrawMesh(const Mesh &mesh, bool hasPose, float x, float y, float z,
                            float pitch, float yaw, float roll) {
    const size_t vCount = mesh.vertices.size();
    if (!vCount) return;

    // Ultra-fast in-batch path for warm MeshPool quads (body parts, armor, items, signs, chests).
    if (ringBatchValid && entityBatch.active && entityBatch.vertex == meshPool.buffer.handle
            && mesh.slice.valid() && mesh.mode == GL_QUADS && vCount >= 4 && vCount <= 65536
            && frame && validState && ringOwnsCached && !program && !skyPass()) {
        const uint32_t maxBatch = multiCommand
            ? std::min(maxMultiDrawCount, 8192u)
            : (multiDraw && drawLayers ? std::min(properties.limits.maxDrawIndirectCount, 8192u) : 1024u);
        const bool useAsync = asyncPose && recorder.threaded();
        const bool chunkFull = useAsync && entityBatch.poseCount >= ASYNC_POSE_CHUNK;
        const bool hasCapacity = !chunkFull
            && entityBatch.count + 1 <= maxBatch
            && frame->instanceCount + 1 <= MAX_INSTANCES
            && frame->multiUsed + 1 <= frame->multi.size()
            && (ringTemplateValid || (frame->passCount + 1 <= MAX_PASS_GLOBALS
                && frame->lightCount + 1 <= MAX_LIGHT_SETS
                && frame->texMatCount + 1 <= MAX_TEX_MATRICES))
            && (!useAsync || (frame->poseTaskCount + 1 <= frame->poseTasks.size()
                && (ringParentValid || frame->poseParentCount + 1 <= frame->poseParents.size())
                && (ringTemplateValid || frame->poseTemplateCount + 1 <= frame->poseTemplates.size())));
        if (hasCapacity) {
            if (!ringTemplateValid) {
                const bool hasTex0 = (cachedData.flags[0] & 1) != 0;
                const bool hasLightmap = (cachedData.flags[0] & 2) != 0;
                const bool hasLighting = (cachedData.flags[0] & 16) != 0;
                const bool hasTexMat = hasTex0 && !texMatrixIdentity;

                uint32_t passIdx = (!passGlobalsDirty && frame->hasLastPass) ? frame->lastPassIdx : writePassGlobals();
                uint32_t lightIdx = hasLighting
                        ? ((!lightSetDirty && frame->hasLastLight) ? frame->lastLightIdx : writeLightSet()) : 0u;
                uint32_t texMatIdx = hasTexMat
                        ? ((!texMatDirty && frame->hasLastTexMat) ? frame->lastTexMatIdx : writeTexMatrix()) : 0u;

                uint16_t baseFlags = 0;
                if (hasTex0) baseFlags |= INST_TEX0;
                if (hasLightmap) baseFlags |= INST_LIGHTMAP;
                if (hasLighting) baseFlags |= INST_LIGHTING;
                if (cachedData.flags[0] & 32) baseFlags |= INST_HURT_TINT;
                if (hasTexMat) baseFlags |= INST_TEX_MATRIX;
                if (cachedData.flags[1]) {
                    baseFlags |= INST_ALPHA_TEST;
                    baseFlags |= uint16_t(((cachedData.flags[1] - GL_NEVER) & 7) << 10);
                }

                if (hasLighting && ringNormDirty) updateCachedNormal();

                auto &tpl = cachedRingTemplate;
                std::memcpy(tpl.color, cachedData.color, sizeof(tpl.color));
                std::memcpy(tpl.tint, cachedData.tint, sizeof(tpl.tint));
                tpl.meta[0] = uint32_t(baseFlags) | (uint32_t(hasTex0 ? sourceMaterial : 0u) << 16);
                tpl.meta[1] = passIdx | (lightIdx << 16);
                tpl.meta[2] = texMatIdx | (uint32_t(hasLighting ? cachedNormZ : 0u) << 16);
                tpl.meta[3] = hasLighting ? (uint32_t(cachedNormX) | (uint32_t(cachedNormY) << 16)) : 0u;
                tpl.params[0] = cachedData.constantLight[0];
                tpl.params[1] = cachedData.constantLight[1];
                tpl.params[2] = cachedData.normal[3];
                tpl.params[3] = 0.f;

                if (useAsync) {
                    ringTemplateIdx = frame->poseTemplateCount++;
                    frame->poseTemplates[ringTemplateIdx] = tpl;
                }
                ringTemplateValid = true;
            }

            const uint16_t meshFlags = uint16_t((mesh.color ? uint32_t(INST_VCOLOR) : 0u)
                                     | (mesh.light ? uint32_t(INST_VLIGHT) : 0u)
                                     | (mesh.normal ? uint32_t(INST_VNORMAL) : 0u));
            const uint32_t slot = frame->instanceCount++;

            if (useAsync) {
                if (!ringParentValid) {
                    ringParentIdx = frame->poseParentCount++;
                    std::memcpy(frame->poseParents[ringParentIdx].m, ringState.parentModel, 64);
                    ringParentValid = true;
                }
                frame->poseTasks[frame->poseTaskCount++] = {
                    slot, ringParentIdx, ringTemplateIdx, meshFlags, uint16_t(hasPose),
                    x, y, z, pitch, yaw, roll
                };
                ++entityBatch.poseCount;
                ++ringPoseOffloads;
            } else {
                alignas(16) InstanceData inst;
                if (hasPose) {
                    ring::computePoseMatrix(inst.model, ringState.parentModel, x, y, z, pitch, yaw, roll);
                } else {
                    std::memcpy(inst.model, ringState.parentModel, sizeof(inst.model));
                }
                std::memcpy(inst.color, &cachedRingTemplate, sizeof(cachedRingTemplate));
                inst.meta[0] |= uint32_t(meshFlags);
                std::memcpy(frame->entityBuffer.data + frame->instanceOffset + size_t(slot) * sizeof(InstanceData),
                            &inst, sizeof(InstanceData));
            }

            frame->multi[frame->multiUsed++] = {0, uint32_t((vCount / 4u) * 6u), int32_t(mesh.slice.firstVertex)};
            ++entityBatch.count;
            ++entityInstances;
            return;
        }
        if (chunkFull) {
            flushEntityBatch();
        }
    }

    // Batch-opening path: offload pose math + WC SSBO write on TerrainVK-Rec too!
    if (entityReady && !program && !skyPass() && mesh.slice.valid()
            && mesh.mode == GL_QUADS && vCount >= 4 && vCount <= 65536
            && asyncPose && recorder.threaded()) {
        begin();
        AsyncPoseSpec spec{hasPose, x, y, z, pitch, yaw, roll};
        if (drawEntity(meshPool.buffer.handle, mesh.slice.firstVertex, uint32_t(vCount),
                       mesh.mode, mesh.color, mesh.light, mesh.normal, false, nullptr, &spec)) {
            if (entityBatch.active && entityBatch.vertex == meshPool.buffer.handle && validState) {
                ringBatchValid = true;
            }
            return;
        }
    }

    // Fallback path: computes pose matrix synchronously and delegates to draw().
    if (hasPose) {
        alignas(16) float m[16];
        ring::computePoseMatrix(m, ringState.parentModel, x, y, z, pitch, yaw, roll);
        draw(mesh, m);
    } else {
        draw(mesh, ringState.parentModel);
    }
    if (entityReady && !program && !skyPass() && entityBatch.active
            && entityBatch.vertex == meshPool.buffer.handle && validState) {
        ringBatchValid = true;
        ringTemplateValid = false;
    }
}

void Renderer::ringDrawQuads(const uint8_t *data, int stride, int count) {
    ringBatchValid = false;
    bool ok = quads(data, stride, count, 0);
    require(ok, "Ring OP_QUADS failed");
    ringBatchValid = false;
}

void Renderer::submitRing(size_t bytes) {
    if (!bytes) return;
    require(ringBuf && bytes <= ringCapacity && (bytes & 3u) == 0, "Invalid command ring submission");
    ++ringFlushes;

    struct Guard {
        Renderer &r;
        ~Guard() {
            if (r.entityBatch.active && r.entityBatch.poseCount >= 32 && r.asyncPose && r.recorder.threaded()) {
                r.flushEntityBatch();
            }
            r.inRing = false;
            r.ringBatchValid = false;
            r.parentKnown = false;
            r.shadowStampsValid = false;
            r.knownParameters = 0;
            r.dirty = 0;
        }
    } guard{*this};

    inRing = true;
    ringBatchValid = false;
    ringParentValid = false;
    ringTemplateValid = false;

    const uint8_t *ptr = ringBuf;
    const uint8_t *end = ringBuf + bytes;
    while (ptr < end) {
        uint32_t hdr = 0;
        std::memcpy(&hdr, ptr, 4);
        ptr += 4;
        ++ringCommands;
        switch (hdr & 0xFFu) {
        case ring::OP_STATE_DELTA:
            applyRingStateDelta(hdr >> 8, ptr, end);
            break;
        case ring::OP_MV_PARENT:
            require(size_t(end - ptr) >= 64, "Truncated OP_MV_PARENT");
            std::memcpy(ringState.parentModel, ptr, 64);
            ptr += 64;
            ringParentValid = false;
            break;
        case ring::OP_POSE: {
            require(size_t(end - ptr) >= 28, "Truncated OP_POSE");
            int32_t id = 0;
            float p[6]{};
            std::memcpy(&id, ptr, 4);
            std::memcpy(p, ptr + 4, 24);
            ptr += 28;
            auto &entry = cachedList(id);
            if (entry.mesh && entry.id == id) {
                ringDrawMesh(*entry.mesh, true, p[0], p[1], p[2], p[3], p[4], p[5]);
            } else {
                auto found = lists.find(id);
                if (found != lists.end()) {
                    for (const auto &mesh : found->second)
                        ringDrawMesh(mesh, true, p[0], p[1], p[2], p[3], p[4], p[5]);
                }
            }
            break;
        }
        case ring::OP_PLAY: {
            require(size_t(end - ptr) >= 4, "Truncated OP_PLAY");
            int32_t id = 0;
            std::memcpy(&id, ptr, 4);
            ptr += 4;
            auto &entry = cachedList(id);
            if (entry.mesh && entry.id == id) {
                ringDrawMesh(*entry.mesh, false, 0.f, 0.f, 0.f, 0.f, 0.f, 0.f);
            } else {
                auto found = lists.find(id);
                if (found != lists.end()) {
                    for (const auto &mesh : found->second)
                        ringDrawMesh(mesh, false, 0.f, 0.f, 0.f, 0.f, 0.f, 0.f);
                }
            }
            break;
        }
        case ring::OP_PLATE: {
            require(size_t(end - ptr) >= 16, "Truncated OP_PLATE");
            int32_t args[4]{};
            std::memcpy(args, ptr, 16);
            ptr += 16;
            int half = int(int16_t(args[3] & 0xFFFF));
            int y = int(int16_t(args[3] >> 16));
            bool ok = replayPlate(args[0], args[1], args[2], half, y);
            require(ok, "Ring OP_PLATE failed");
            break;
        }
        case ring::OP_FILTERS: {
            require(size_t(end - ptr) >= 12, "Truncated OP_FILTERS");
            int32_t args[3]{};
            std::memcpy(args, ptr, 12);
            ptr += 12;
            applyRingFilters(GLuint(args[0]), args[1], args[2]);
            break;
        }
        case ring::OP_QUADS: {
            static constexpr int STRIDES[6] = {12, 16, 20, 24, 28, 24};
            uint32_t fmt = (hdr >> 8) & 7u;
            require(fmt < 6u, "Invalid OP_QUADS format");
            int stride = STRIDES[fmt];
            int count = int(hdr >> 11);
            size_t payload = size_t(count) * size_t(stride);
            require(count >= 4 && (count % 4) == 0 && payload <= ring::MAX_INLINE_QUAD_BYTES
                    && size_t(end - ptr) >= payload, "Truncated OP_QUADS");
            ringDrawQuads(ptr, fmt == 5u ? -24 : stride, count);
            ptr += payload;
            break;
        }
        default:
            throw std::runtime_error("Unknown command ring opcode");
        }
    }
}
} // namespace terrain
