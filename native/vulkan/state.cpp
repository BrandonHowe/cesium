#include "backend.hpp"
#include <cmath>

namespace terrain {
namespace {
GLint integer(GLenum name) {
    GLint v = 0;
    glGetIntegerv(name, &v);
    return v;
}

float value(GLenum name) {
    GLfloat v = 0;
    glGetFloatv(name, &v);
    return v;
}

bool isIdentityMat4(const float *m) {
    static constexpr float id[16] = {
        1.f, 0.f, 0.f, 0.f,
        0.f, 1.f, 0.f, 0.f,
        0.f, 0.f, 1.f, 0.f,
        0.f, 0.f, 0.f, 1.f
    };
    return std::memcmp(m, id, sizeof(id)) == 0;
}

VkBlendFactor blend(GLenum f) {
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

uint32_t samplerMode(GLuint id) {
    ScopedBindTex2D bind(id);
    GLint min = 0, mag = 0, s = 0, t = 0;
    glGetTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, &min);
    glGetTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, &mag);
    glGetTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, &s);
    glGetTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, &t);
    return (mag == GL_LINEAR ? 1 : 0)
         | (min == GL_LINEAR || min == GL_LINEAR_MIPMAP_LINEAR || min == GL_LINEAR_MIPMAP_NEAREST ? 2 : 0)
         | (min == GL_LINEAR_MIPMAP_LINEAR || min == GL_NEAREST_MIPMAP_LINEAR ? 4 : 0)
         | (min != GL_NEAREST && min != GL_LINEAR ? 8 : 0)
         | (s == GL_CLAMP_TO_EDGE || s == GL_CLAMP ? 16 : 0)
         | (t == GL_CLAMP_TO_EDGE || t == GL_CLAMP ? 32 : 0);
}

bool nearFloat(float a, float b) {
    return std::fabs(a - b) <= 1e-4f;
}

void lighting(GLenum source, float *dst) {
    if (!glIsEnabled(source)) return;
    float color[4];
    glGetLightfv(source, GL_POSITION, dst);
    glGetLightfv(source, GL_DIFFUSE, color);
    float len = std::sqrt(dst[0] * dst[0] + dst[1] * dst[1] + dst[2] * dst[2]);
    if (len > 0) for (int i = 0; i < 3; ++i) dst[i] /= len;
    dst[3] = color[0];
}

void updateCull(DynamicState &d) {
    int cull = integer(GL_CULL_FACE_MODE);
    d.cull = cull == GL_BACK ? VK_CULL_MODE_BACK_BIT :
             cull == GL_FRONT ? VK_CULL_MODE_FRONT_BIT : VK_CULL_MODE_FRONT_AND_BACK;
    if (integer(GL_FRONT_FACE) == GL_CW && d.cull != VK_CULL_MODE_FRONT_AND_BACK)
        d.cull ^= VK_CULL_MODE_FRONT_AND_BACK;
}

VkPrimitiveTopology topology(GLenum mode) {
    switch (mode) {
    case GL_QUADS: case GL_TRIANGLES: return VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
    case GL_TRIANGLE_STRIP: case GL_QUAD_STRIP: return VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP;
    case GL_TRIANGLE_FAN: case GL_POLYGON: return VK_PRIMITIVE_TOPOLOGY_TRIANGLE_FAN;
    case GL_LINE_STRIP: case GL_LINE_LOOP: return VK_PRIMITIVE_TOPOLOGY_LINE_STRIP;
    case GL_LINES: return VK_PRIMITIVE_TOPOLOGY_LINE_LIST;
    case GL_POINTS: return VK_PRIMITIVE_TOPOLOGY_POINT_LIST;
    default: throw std::runtime_error("Unknown primitive type");
    }
}
} // namespace

void Renderer::initShadow(const uint8_t *buf, bool audit) {
    int32_t magic = 0, bytes = 0;
    std::memcpy(&magic, buf + shadow::MAGIC, sizeof(magic));
    std::memcpy(&bytes, buf + shadow::SIZE, sizeof(bytes));
    require(magic == shadow::LAYOUT && bytes == shadow::STATE_BYTES, "Shadow state layout mismatch");
    shadowBuf = buf;
    shadowAudit = audit;
    shadowStampsValid = false;
    parentKnown = false;
    validState = false;
}

void Renderer::readModelView(float *dst) const {
    if (inRing) {
        std::memcpy(dst, ringState.parentModel, 16 * sizeof(float));
        return;
    }
    if (shadowLive()) {
        shadowCopy(dst, shadow::MODEL_VIEW, 16 * sizeof(float));
        if (shadowAudit) {
            float glM[16]{};
            glGetFloatv(GL_MODELVIEW_MATRIX, glM);
            for (int i = 0; i < 16; ++i)
                require(nearFloat(dst[i], glM[i]), "Shadow modelView differs from OpenGL");
            ++shadowAuditChecks;
        }
        return;
    }
    glGetFloatv(GL_MODELVIEW_MATRIX, dst);
}

// The stock blur setter writes both filters together. Reuse the observed
// wrap bits and update only bindings sourcing the affected texture.
void Renderer::filters(GLuint id, int min, int mag, bool audit) {
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, min);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, mag);
    if (!id) return;
    auto it = textures.find(id);
    if (it == textures.end() || it->second.mode < 0) return;
    auto &tex = it->second;
    int next = (tex.mode & 48) | (mag == GL_LINEAR ? 1 : 0)
             | (min == GL_LINEAR || min == GL_LINEAR_MIPMAP_LINEAR ? 2 : 0)
             | (min == GL_LINEAR_MIPMAP_LINEAR || min == GL_NEAREST_MIPMAP_LINEAR ? 12 : 0);
    if (audit) {
        require(uint32_t(next) == samplerMode(id), "Texture filters differ from OpenGL");
        ++filterChecks;
    }
    if (next == tex.mode) return;
    tex.mode = next;
    if (sourceID[0] == id) dirty |= TextureBinding;
    if (sourceID[1] == id) dirty |= LightBinding;
}

// A generic parameter change may affect any combination of filter and
// wrap modes. Invalidate the texture even if the current unit changes
// again before the next draw.
void Renderer::resetSampler(GLuint id) {
    auto it = textures.find(id);
    if (it == textures.end()) return;
    it->second.mode = -1;
}

VkDescriptorSet Renderer::binding(GLuint id) {
    auto it = textures.find(id);
    if (it == textures.end()) {
        return sample(texture(id), id ? samplerMode(id) : 0);
    }
    auto &item = it->second;
    if (item.mode < 0) item.mode = id ? samplerMode(id) : 0;
    // Held items toggle mipmapped filtering for the shared atlas.
    auto &slot = item.slots[frameIndex + ((item.mode & 8) ? FRAMES : 0)];
    if (!slot.binding || slot.version != frame->version || slot.filter != item.mode) {
        slot.filter = item.mode;
        slot.binding = sample(item.image, item.mode);
        slot.version = frame->version;
    }
    return slot.binding;
}

uint32_t Renderer::resolveMaterial(GLuint id) {
    if (!entityReady) return INVALID_MATERIAL;
    if (id && (id == primary || targets.count(id))) return INVALID_MATERIAL;
    auto it = textures.find(id);
    if (it == textures.end()) {
        texture(id);
        it = textures.find(id);
        if (it == textures.end()) {
            // 0x0 GL texture fell back to white texture(0).
            it = textures.find(0);
            if (it == textures.end()) return INVALID_MATERIAL;
            id = 0;
        }
    }
    auto &item = it->second;
    if (item.mode < 0) item.mode = id ? samplerMode(id) : 0;
    int bank = (item.mode & 8) ? 1 : 0;
    if (item.materialFilter[bank] == item.mode && item.materialSlot[bank] != INVALID_MATERIAL)
        return item.materialSlot[bank];
    uint32_t slot = allocateMaterial(item.image, uint32_t(item.mode));
    if (slot != INVALID_MATERIAL) {
        item.materialFilter[bank] = item.mode;
        item.materialSlot[bank] = slot;
    }
    return slot;
}

void Renderer::state(Uniform &u, Pipeline &p, DynamicState &d, VkDescriptorSet *sets, int changes) {
    ringOwnsCached = false;
    if (shadowLive()) {
        stateFromShadow(u, p, d, sets, changes);
        if (shadowAudit && !program) verifyShadowState(u, p, d);
        return;
    }
    stateFromGL(u, p, d, sets, changes);
}

void Renderer::stateFromShadow(Uniform &u, Pipeline &p, DynamicState &d, VkDescriptorSet *sets, int changes) {
    const int32_t en = shadowInt(shadow::ENABLE);
    knownParameters = changes == All ? 0 : knownParameters & ~(changes >> 10);
    int32_t pStamp = shadowInt(shadow::PROJECTION_STAMP);
    if (changes == All || !shadowStampsValid || pStamp != shadowProjStamp) {
        shadowCopy(u.projection, shadow::PROJECTION, sizeof(u.projection));
        shadowProjStamp = pStamp;
        passGlobalsDirty = true;
    }
    if (changes & Color) {
        shadowCopy(u.color, shadow::COLOR, sizeof(u.color));
    }
    if (changes & Alpha) {
        u.flags[1] = 0;
        if (en & shadow::ENABLE_ALPHA_TEST) {
            alphaFunction = shadowInt(shadow::ALPHA_FUNC);
            u.normal[3] = shadowFloat(shadow::ALPHA_REF);
            knownParameters |= Alpha;
            u.flags[1] = alphaFunction;
        }
    }
    if (changes == All && (en & shadow::ENABLE_FOG)) {
        u.flags[2] = shadowInt(shadow::FOG_MODE);
        shadowCopy(u.fogColor, shadow::FOG_COLOR, sizeof(u.fogColor));
        shadowCopy(u.fog, shadow::FOG_PARAMS, sizeof(u.fog));
        passGlobalsDirty = true;
    }
    if (changes & Lighting) {
        u.flags[0] &= ~16;
        if (en & shadow::ENABLE_LIGHTING) {
            u.flags[0] |= 16;
            if (!(knownParameters & Lighting)) {
                shadowCopy(u.ambient, shadow::AMBIENT, sizeof(u.ambient));
                std::memset(u.light0, 0, sizeof(u.light0));
                std::memset(u.light1, 0, sizeof(u.light1));
                if (en & shadow::ENABLE_LIGHT0) shadowCopy(u.light0, shadow::LIGHT0, sizeof(u.light0));
                if (en & shadow::ENABLE_LIGHT1) shadowCopy(u.light1, shadow::LIGHT1, sizeof(u.light1));
                knownParameters |= Lighting;
                lightSetDirty = true;
            }
        }
    }
    if ((changes & (Lighting | Normal)) && (u.flags[0] & 16)) {
        shadowCopy(u.normal, shadow::NORMAL, 3 * sizeof(float));
    }
    if (changes & Cull) {
        d.cull = VK_CULL_MODE_NONE;
        if (en & shadow::ENABLE_CULL_FACE) {
            int cull = shadowInt(shadow::CULL_MODE);
            fixedDyn.cull = cull == GL_BACK ? VK_CULL_MODE_BACK_BIT :
                            cull == GL_FRONT ? VK_CULL_MODE_FRONT_BIT : VK_CULL_MODE_FRONT_AND_BACK;
            if (shadowInt(shadow::FRONT_FACE) == GL_CW && fixedDyn.cull != VK_CULL_MODE_FRONT_AND_BACK)
                fixedDyn.cull ^= VK_CULL_MODE_FRONT_AND_BACK;
            knownParameters |= Cull;
            d.cull = fixedDyn.cull;
        }
    }
    if (changes & Depth) {
        d.depthTest = (en & shadow::ENABLE_DEPTH_TEST) != 0;
        fixedDyn.depthWrite = uint8_t(shadowInt(shadow::DEPTH_MASK) != 0);
        fixedDyn.depthOp = uint8_t(shadowInt(shadow::DEPTH_FUNC) - GL_NEVER);
        knownParameters |= Depth;
        d.depthWrite = d.depthTest && fixedDyn.depthWrite;
        d.depthOp = d.depthTest ? fixedDyn.depthOp : uint8_t(VK_COMPARE_OP_ALWAYS);
    }
    if (changes & Blend) {
        p.blend = p.src = p.dst = p.srcA = p.dstA = 0;
        if (haveLogic && (en & shadow::ENABLE_COLOR_LOGIC_OP)) {
            p.blend = 2;
            p.src = uint8_t(shadowInt(shadow::LOGIC_OP) - GL_CLEAR);
        } else if (en & shadow::ENABLE_BLEND) {
            p.blend = 1;
            fixed.src = blend(shadowInt(shadow::BLEND_SRC));
            fixed.dst = blend(shadowInt(shadow::BLEND_DST));
            fixed.srcA = blend(shadowInt(shadow::BLEND_SRC_A));
            fixed.dstA = blend(shadowInt(shadow::BLEND_DST_A));
            knownParameters |= Blend;
            p.src = fixed.src;
            p.dst = fixed.dst;
            p.srcA = fixed.srcA;
            p.dstA = fixed.dstA;
        }
    }
    if (changes == All) {
        stateReads++;
        p.mask = uint8_t(shadowInt(shadow::COLOR_MASK) & 15);
        d.depthBias = (en & shadow::ENABLE_POLYGON_OFFSET_FILL) != 0;
        if (program) {
            p.program = program;
            effectState(u, sets);
            return;
        }
    }
    int32_t t0Stamp = shadowInt(shadow::TEX_MATRIX0_STAMP);
    int32_t t1Stamp = shadowInt(shadow::TEX_MATRIX1_STAMP);
    if (changes == All || !shadowStampsValid || t0Stamp != shadowTex0Stamp) {
        shadowCopy(u.tex, shadow::TEX_MATRIX0, sizeof(u.tex));
        shadowTex0Stamp = t0Stamp;
        texMatrixIdentity = isIdentityMat4(u.tex);
        texMatDirty = true;
    }
    if (changes == All || !shadowStampsValid || t1Stamp != shadowTex1Stamp) {
        shadowCopy(u.lightMatrix, shadow::TEX_MATRIX1, sizeof(u.lightMatrix));
        shadowTex1Stamp = t1Stamp;
        passGlobalsDirty = true;
    }
    shadowStampsValid = true;
    if (changes == All) {
        u.flags[0] &= ~128;
        u.flags[3] = 0;
        if (en & shadow::ENABLE_TEX_GEN) {
            if (shadowInt(shadow::VALID) & shadow::VALID_TEXGEN) {
                for (int i = 0; i < 4; ++i) {
                    if (!(en & (shadow::ENABLE_TEX_GEN_S << i))) continue;
                    int32_t mode = shadowInt(shadow::TEXGEN_MODE + i * 4);
                    bool eye = mode == GL_EYE_LINEAR;
                    if (!eye && mode != GL_OBJECT_LINEAR) continue;
                    shadowCopy(u.texgen[i], shadow::TEXGEN_PLANE + i * 16, 16);
                    u.flags[0] |= 128;
                    u.flags[3] |= (eye ? 17 : 1) << i;
                }
            } else {
                // Fallback when -Dnativeterrain.noShadowTexGen=true.
                GLint saved = integer(GL_ACTIVE_TEXTURE);
                if (saved != GL_TEXTURE0) glActiveTexture(GL_TEXTURE0);
                for (int i = 0; i < 4; ++i) {
                    if (!(en & (shadow::ENABLE_TEX_GEN_S << i))) continue;
                    GLint mode = 0;
                    glGetTexGeniv(GL_S + i, GL_TEXTURE_GEN_MODE, &mode);
                    bool eye = mode == GL_EYE_LINEAR;
                    if (!eye && mode != GL_OBJECT_LINEAR) continue;
                    glGetTexGenfv(GL_S + i, eye ? GL_EYE_PLANE : GL_OBJECT_PLANE, u.texgen[i]);
                    u.flags[0] |= 128;
                    u.flags[3] |= (eye ? 17 : 1) << i;
                }
                if (saved != GL_TEXTURE0) glActiveTexture(saved);
            }
        }
    }
    if (changes & Lightmap) {
        shadowCopy(u.constantLight, shadow::LIGHT_TEX_COORD, 2 * sizeof(float));
        u.constantLight[2] = 0.f;
        u.constantLight[3] = 1.f;
    }
    GLuint id0 = (en & shadow::ENABLE_TEXTURE0) ? GLuint(shadowInt(shadow::BOUND_TEX0)) : 0u;
    if ((changes & TextureBinding) || id0 != sourceID[0] || bool(u.flags[0] & 1) != bool(id0)) {
        u.flags[0] &= ~1;
        if (id0) u.flags[0] |= 1;
        sourceID[0] = id0;
        if (entityReady) {
            sourceMaterial = (u.flags[0] & 1) ? resolveMaterial(id0) : INVALID_MATERIAL;
            sets[0] = VK_NULL_HANDLE;
        } else {
            sourceMaterial = INVALID_MATERIAL;
            sets[0] = binding(id0);
        }
    }
    GLuint id1 = (en & shadow::ENABLE_TEXTURE1) ? GLuint(shadowInt(shadow::BOUND_TEX1)) : 0u;
    if ((changes & LightBinding) || id1 != sourceID[1] || bool(u.flags[0] & 2) != bool(id1)) {
        u.flags[0] &= ~(2 | 32);
        if (id1) {
            u.flags[0] |= 2;
            if (shadowInt(shadow::TEX_ENV_MODE) == GL_COMBINE
                    && shadowInt(shadow::TEX_ENV_COMBINE_RGB) == GL_INTERPOLATE) {
                shadowCopy(u.tint, shadow::TEX_ENV_COLOR, sizeof(u.tint));
                u.flags[0] |= 32;
            }
        }
        sourceID[1] = id1;
        sets[1] = binding(id1);
    }
    ++shadowReads;
}

void Renderer::verifyShadowState(const Uniform &u, const Pipeline &p, const DynamicState &d) const {
    float glProj[16]{}, glColor[4]{};
    glGetFloatv(GL_PROJECTION_MATRIX, glProj);
    for (int i = 0; i < 16; ++i)
        require(nearFloat(u.projection[i], glProj[i]), "Shadow projection differs from OpenGL");
    glGetFloatv(GL_CURRENT_COLOR, glColor);
    for (int i = 0; i < 4; ++i)
        require(nearFloat(u.color[i], glColor[i]), "Shadow color differs from OpenGL");

    int alphaMode = glIsEnabled(GL_ALPHA_TEST) ? integer(GL_ALPHA_TEST_FUNC) : 0;
    require(u.flags[1] == alphaMode, "Shadow alphaFunc differs from OpenGL");
    if (alphaMode) require(nearFloat(u.normal[3], value(GL_ALPHA_TEST_REF)), "Shadow alphaRef differs from OpenGL");

    int fogMode = glIsEnabled(GL_FOG) ? integer(GL_FOG_MODE) : 0;
    require(u.flags[2] == fogMode, "Shadow fogMode differs from OpenGL");
    if (fogMode) {
        float glFogColor[4]{};
        glGetFloatv(GL_FOG_COLOR, glFogColor);
        for (int i = 0; i < 4; ++i)
            require(nearFloat(u.fogColor[i], glFogColor[i]), "Shadow fogColor differs from OpenGL");
        require(nearFloat(u.fog[0], value(GL_FOG_START)), "Shadow fogStart differs from OpenGL");
        require(nearFloat(u.fog[1], value(GL_FOG_END)), "Shadow fogEnd differs from OpenGL");
        require(nearFloat(u.fog[2], value(GL_FOG_DENSITY)), "Shadow fogDensity differs from OpenGL");
        float radial = fogDistance && integer(GL_FOG_DISTANCE_MODE_NV) == GL_EYE_RADIAL_NV ? 1.f : 0.f;
        require(u.fog[3] == radial, "Shadow fogRadial differs from OpenGL");
    }

    bool glLighting = glIsEnabled(GL_LIGHTING) != 0;
    require(bool(u.flags[0] & 16) == glLighting, "Shadow lighting enable differs from OpenGL");
    if (glLighting) {
        float glAmb[4]{}, glL0[4]{}, glL1[4]{}, glNorm[3]{};
        glGetFloatv(GL_LIGHT_MODEL_AMBIENT, glAmb);
        for (int i = 0; i < 4; ++i)
            require(nearFloat(u.ambient[i], glAmb[i]), "Shadow ambient differs from OpenGL");
        lighting(GL_LIGHT0, glL0);
        if (glIsEnabled(GL_LIGHT0)) {
            for (int i = 0; i < 4; ++i)
                require(nearFloat(u.light0[i], glL0[i]), "Shadow light0 differs from OpenGL");
        } else {
            require(u.light0[3] == 0.f, "Shadow disabled light0 differs from OpenGL");
        }
        lighting(GL_LIGHT1, glL1);
        if (glIsEnabled(GL_LIGHT1)) {
            for (int i = 0; i < 4; ++i)
                require(nearFloat(u.light1[i], glL1[i]), "Shadow light1 differs from OpenGL");
        } else {
            require(u.light1[3] == 0.f, "Shadow disabled light1 differs from OpenGL");
        }
        glGetFloatv(GL_CURRENT_NORMAL, glNorm);
        for (int i = 0; i < 3; ++i)
            require(nearFloat(u.normal[i], glNorm[i]), "Shadow normal differs from OpenGL");
    }

    DynamicState glDyn{};
    if (glIsEnabled(GL_CULL_FACE)) updateCull(glDyn);
    require(d.cull == glDyn.cull, "Shadow cull differs from OpenGL");
    bool glDepth = glIsEnabled(GL_DEPTH_TEST) != 0;
    require(bool(d.depthTest) == glDepth, "Shadow depthTest differs from OpenGL");
    require(bool(d.depthWrite) == (glDepth && integer(GL_DEPTH_WRITEMASK) != 0), "Shadow depthWrite differs from OpenGL");
    uint8_t glDepthOp = glDepth ? uint8_t(integer(GL_DEPTH_FUNC) - GL_NEVER) : uint8_t(VK_COMPARE_OP_ALWAYS);
    require(d.depthOp == glDepthOp, "Shadow depthOp differs from OpenGL");
    require(bool(d.depthBias) == (glIsEnabled(GL_POLYGON_OFFSET_FILL) != 0), "Shadow depthBias differs from OpenGL");

    uint8_t glBlend = 0, glSrc = 0, glDst = 0, glSrcA = 0, glDstA = 0;
    if (haveLogic && glIsEnabled(GL_COLOR_LOGIC_OP)) {
        glBlend = 2;
        glSrc = uint8_t(integer(GL_LOGIC_OP_MODE) - GL_CLEAR);
    } else if (glIsEnabled(GL_BLEND)) {
        glBlend = 1;
        glSrc = blend(integer(GL_BLEND_SRC_RGB));
        glDst = blend(integer(GL_BLEND_DST_RGB));
        glSrcA = blend(integer(GL_BLEND_SRC_ALPHA));
        glDstA = blend(integer(GL_BLEND_DST_ALPHA));
    }
    require(p.blend == glBlend && p.src == glSrc && p.dst == glDst && p.srcA == glSrcA && p.dstA == glDstA,
            "Shadow blend differs from OpenGL");
    GLboolean colorMask[4]{};
    glGetBooleanv(GL_COLOR_WRITEMASK, colorMask);
    uint8_t glMask = 0;
    for (int i = 0; i < 4; ++i) if (colorMask[i]) glMask |= 1u << i;
    require(p.mask == glMask, "Shadow colorMask differs from OpenGL");

    int saved = integer(GL_ACTIVE_TEXTURE);
    if (saved != GL_TEXTURE0) glActiveTexture(GL_TEXTURE0);
    float glTex0[16]{};
    glGetFloatv(GL_TEXTURE_MATRIX, glTex0);
    for (int i = 0; i < 16; ++i)
        require(nearFloat(u.tex[i], glTex0[i]), "Shadow texMatrix0 differs from OpenGL");
    GLuint glId0 = glIsEnabled(GL_TEXTURE_2D) ? GLuint(integer(GL_TEXTURE_BINDING_2D)) : 0u;
    require(sourceID[0] == glId0 && bool(u.flags[0] & 1) == bool(glId0), "Shadow tex0 differs from OpenGL");
    int32_t glTexGenBits = 0;
    float glTexGenPlanes[4][4]{};
    for (int i = 0; i < 4; ++i) {
        if (!glIsEnabled(GL_TEXTURE_GEN_S + i)) continue;
        GLint mode = 0;
        glGetTexGeniv(GL_S + i, GL_TEXTURE_GEN_MODE, &mode);
        bool eye = mode == GL_EYE_LINEAR;
        if (!eye && mode != GL_OBJECT_LINEAR) continue;
        glGetTexGenfv(GL_S + i, eye ? GL_EYE_PLANE : GL_OBJECT_PLANE, glTexGenPlanes[i]);
        glTexGenBits |= (eye ? 17 : 1) << i;
    }
    require(bool(u.flags[0] & 128) == (glTexGenBits != 0) && u.flags[3] == glTexGenBits,
            "Shadow texGen flags differ from OpenGL");
    for (int i = 0; i < 4; ++i) {
        if (!(glTexGenBits & (1 << i))) continue;
        for (int j = 0; j < 4; ++j)
            require(nearFloat(u.texgen[i][j], glTexGenPlanes[i][j]), "Shadow texGen plane differs from OpenGL");
    }

    glActiveTexture(GL_TEXTURE1);
    float glTex1[16]{}, glLm[4]{};
    glGetFloatv(GL_TEXTURE_MATRIX, glTex1);
    for (int i = 0; i < 16; ++i)
        require(nearFloat(u.lightMatrix[i], glTex1[i]), "Shadow texMatrix1 differs from OpenGL");
    GLuint glId1 = glIsEnabled(GL_TEXTURE_2D) ? GLuint(integer(GL_TEXTURE_BINDING_2D)) : 0u;
    require(sourceID[1] == glId1 && bool(u.flags[0] & 2) == bool(glId1), "Shadow tex1 differs from OpenGL");
    if (glId1) {
        glGetFloatv(GL_CURRENT_TEXTURE_COORDS, glLm);
        for (int i = 0; i < 4; ++i)
            require(nearFloat(u.constantLight[i], glLm[i]), "Shadow constantLight differs from OpenGL");
        GLint envMode = 0, combineRgb = 0;
        glGetTexEnviv(GL_TEXTURE_ENV, GL_TEXTURE_ENV_MODE, &envMode);
        bool glTint = false;
        if (envMode == GL_COMBINE) {
            glGetTexEnviv(GL_TEXTURE_ENV, GL_COMBINE_RGB, &combineRgb);
            glTint = combineRgb == GL_INTERPOLATE;
        }
        require(bool(u.flags[0] & 32) == glTint, "Shadow tint flag differs from OpenGL");
        if (glTint) {
            float glTintColor[4]{};
            glGetTexEnvfv(GL_TEXTURE_ENV, GL_TEXTURE_ENV_COLOR, glTintColor);
            for (int i = 0; i < 4; ++i)
                require(nearFloat(u.tint[i], glTintColor[i]), "Shadow tint color differs from OpenGL");
        }
    }
    if (saved != GL_TEXTURE1) glActiveTexture(saved);
    ++shadowAuditChecks;
}

void Renderer::stateFromGL(Uniform &u, Pipeline &p, DynamicState &d, VkDescriptorSet *sets, int changes) {
    // A full capture or a setter invalidates the stored parameters.
    // In particular, changes made during disabled intervals take effect
    // when the capability next becomes active.
    knownParameters = changes == All ? 0 : knownParameters & ~(changes >> 10);
    if (changes & Projection) {
        glGetFloatv(GL_PROJECTION_MATRIX, u.projection);
        passGlobalsDirty = true;
    }
    int hints = changes == All ? 0 : modelFlags;
    bool check = hints & (1 << 18);
    if (changes & Color) {
        if (hints & (1 << 17)) {
            if (check) {
                glGetFloatv(GL_CURRENT_COLOR, u.color);
                for (float c : u.color) require(c == 1.f, "Model color changed");
                ++colorHints;
            }
            std::fill_n(u.color, 4, 1.f);
        } else glGetFloatv(GL_CURRENT_COLOR, u.color);
    }
    if (changes & Alpha) {
        u.flags[1] = 0;
        if (glIsEnabled(GL_ALPHA_TEST)) {
            if (!(knownParameters & Alpha)) {
                alphaFunction = integer(GL_ALPHA_TEST_FUNC);
                u.normal[3] = value(GL_ALPHA_TEST_REF);
                knownParameters |= Alpha;
            }
            u.flags[1] = alphaFunction;
        }
    }
    if (changes == All && glIsEnabled(GL_FOG)) {
        u.flags[2] = integer(GL_FOG_MODE);
        glGetFloatv(GL_FOG_COLOR, u.fogColor);
        u.fog[0] = value(GL_FOG_START);
        u.fog[1] = value(GL_FOG_END);
        u.fog[2] = value(GL_FOG_DENSITY);
        u.fog[3] = fogDistance && integer(GL_FOG_DISTANCE_MODE_NV) == GL_EYE_RADIAL_NV ? 1.f : 0.f;
        passGlobalsDirty = true;
    }
    if (changes & Lighting) {
        u.flags[0] &= ~16;
        if (glIsEnabled(GL_LIGHTING)) {
            u.flags[0] |= 16;
            if (!(knownParameters & Lighting)) {
                glGetFloatv(GL_LIGHT_MODEL_AMBIENT, u.ambient);
                u.light0[3] = u.light1[3] = 0;
                lighting(GL_LIGHT0, u.light0);
                lighting(GL_LIGHT1, u.light1);
                knownParameters |= Lighting;
                lightSetDirty = true;
            }
        }
    }
    if ((changes & (Lighting | Normal)) && (u.flags[0] & 16))
        glGetFloatv(GL_CURRENT_NORMAL, u.normal);
    if (changes & Cull) {
        d.cull = VK_CULL_MODE_NONE;
        if (glIsEnabled(GL_CULL_FACE)) {
            if (!(knownParameters & Cull)) {
                updateCull(fixedDyn);
                knownParameters |= Cull;
            }
            d.cull = fixedDyn.cull;
        }
    }
    if (changes & Depth) {
        d.depthTest = glIsEnabled(GL_DEPTH_TEST);
        if (d.depthTest && !(knownParameters & Depth)) {
            fixedDyn.depthWrite = uint8_t(integer(GL_DEPTH_WRITEMASK) != 0);
            fixedDyn.depthOp = uint8_t(integer(GL_DEPTH_FUNC) - GL_NEVER);
            knownParameters |= Depth;
        }
        d.depthWrite = d.depthTest && fixedDyn.depthWrite;
        d.depthOp = d.depthTest ? fixedDyn.depthOp : uint8_t(VK_COMPARE_OP_ALWAYS);
    }
    if (changes & Blend) {
        p.blend = p.src = p.dst = p.srcA = p.dstA = 0;
        if (haveLogic && glIsEnabled(GL_COLOR_LOGIC_OP)) {
            p.blend = 2;
            p.src = integer(GL_LOGIC_OP_MODE) - GL_CLEAR;
        } else if (glIsEnabled(GL_BLEND)) {
            p.blend = 1;
            if (!(knownParameters & Blend)) {
                fixed.src = blend(integer(GL_BLEND_SRC_RGB));
                fixed.dst = blend(integer(GL_BLEND_DST_RGB));
                fixed.srcA = blend(integer(GL_BLEND_SRC_ALPHA));
                fixed.dstA = blend(integer(GL_BLEND_DST_ALPHA));
                knownParameters |= Blend;
            }
            p.src = fixed.src;
            p.dst = fixed.dst;
            p.srcA = fixed.srcA;
            p.dstA = fixed.dstA;
        }
    }
    if (changes == All) {
        stateReads++;
        GLboolean colorMask[4]{};
        glGetBooleanv(GL_COLOR_WRITEMASK, colorMask);
        for (int i = 0; i < 4; ++i) if (colorMask[i]) p.mask |= 1u << i;
        d.depthBias = glIsEnabled(GL_POLYGON_OFFSET_FILL);
        if (program) {
            p.program = program;
            effectState(u, sets);
            return;
        }
    }
    if (!(changes & (TextureBinding | LightBinding | TextureMatrix | Lightmap))) return;
    if ((hints & (1 << 16)) && (changes & Lightmap)) {
        auto &coord = u.constantLight;
        float x = float((hints >> 8) & 255), y = float(hints & 255);
        if (check) {
            int saved = integer(GL_ACTIVE_TEXTURE);
            glActiveTexture(GL_TEXTURE1);
            glGetFloatv(GL_CURRENT_TEXTURE_COORDS, coord);
            glActiveTexture(saved);
            require(coord[0] == x && coord[1] == y && coord[2] == 0 && coord[3] == 1, "Model light changed");
            ++lightHints;
        }
        coord[0] = x; coord[1] = y; coord[2] = 0; coord[3] = 1;
        changes &= ~Lightmap;
        if (!(changes & (TextureBinding | LightBinding | TextureMatrix))) return;
    }
    bool known = changes != All && modelTexture > 0 && (changes & TextureBinding);
    if (known && check) {
        require(integer(GL_ACTIVE_TEXTURE) == GL_TEXTURE0 &&
                integer(GL_TEXTURE_BINDING_2D) == modelTexture, "Model texture changed");
        ++textureHints;
    }
    int active = known ? GL_TEXTURE0 : integer(GL_ACTIVE_TEXTURE), current = active;
    for (int unit = 0; unit < 2; ++unit) {
        bool rebind = changes & (unit ? LightBinding : TextureBinding);
        if (!rebind && !(changes & TextureMatrix) && !(unit && (changes & Lightmap))) continue;
        if (current != GL_TEXTURE0 + unit) glActiveTexture(current = GL_TEXTURE0 + unit);
        if (changes & TextureMatrix) {
            glGetFloatv(GL_TEXTURE_MATRIX, unit ? u.lightMatrix : u.tex);
            if (!unit) {
                texMatrixIdentity = isIdentityMat4(u.tex);
                texMatDirty = true;
            } else {
                passGlobalsDirty = true;
            }
        }
        if (changes == All && !unit && glIsEnabled(GL_TEXTURE_GEN_S)) {
            // The End portal generates S/T/R in object space and Q from
            // an eye plane captured under a different model-view transform.
            for (int i = 0; i < 4; ++i) {
                if (!glIsEnabled(GL_TEXTURE_GEN_S + i)) continue;
                GLint mode = 0;
                glGetTexGeniv(GL_S + i, GL_TEXTURE_GEN_MODE, &mode);
                bool eye = mode == GL_EYE_LINEAR;
                if (!eye && mode != GL_OBJECT_LINEAR) continue;
                glGetTexGenfv(GL_S + i, eye ? GL_EYE_PLANE : GL_OBJECT_PLANE, u.texgen[i]);
                u.flags[0] |= 128;
                u.flags[3] |= (eye ? 17 : 1) << i;
            }
        }
        if (unit && (changes & Lightmap)) glGetFloatv(GL_CURRENT_TEXTURE_COORDS, u.constantLight);
        if (!rebind) continue;
        u.flags[0] &= unit ? ~(2 | 32) : ~1;
        GLuint id = glIsEnabled(GL_TEXTURE_2D)
                ? (known && unit == 0 ? modelTexture : integer(GL_TEXTURE_BINDING_2D)) : 0;
        if (id) {
            u.flags[0] |= (1 << unit);
            if (unit) {
                GLint mode = 0;
                glGetTexEnviv(GL_TEXTURE_ENV, GL_TEXTURE_ENV_MODE, &mode);
                if (mode == GL_COMBINE) {
                    glGetTexEnviv(GL_TEXTURE_ENV, GL_COMBINE_RGB, &mode);
                    if (mode == GL_INTERPOLATE) {
                        glGetTexEnvfv(GL_TEXTURE_ENV, GL_TEXTURE_ENV_COLOR, u.tint);
                        u.flags[0] |= 32;
                    }
                }
            }
        }
        sourceID[unit] = id;
        if (!unit) {
            if (entityReady) {
                sourceMaterial = (u.flags[0] & 1) ? resolveMaterial(id) : INVALID_MATERIAL;
                sets[0] = VK_NULL_HANDLE;
            } else {
                sourceMaterial = INVALID_MATERIAL;
                sets[0] = binding(id);
            }
        } else {
            sets[1] = binding(id);
        }
    }
    if (active != current) glActiveTexture(active);
}

void Renderer::effectState(Uniform &u, VkDescriptorSet *sets) {
    const Program &effect = programs.at(program);
    // A mat4 occupies four consecutive vec4 slots. Leave room for the largest
    // value even if a resource pack supplies an incompatible uniform type.
    std::array<float, 26 * 4 + 16> values{};
    for (int i = 0; i < 26; ++i) {
        GLint loc = effect.uniforms[i];
        if (loc >= 0) glGetUniformfv(program, loc, values.data() + i * 4);
    }
    static_assert(sizeof(u) <= sizeof(values));
    std::memcpy(&u, values.data(), sizeof(u));
    int saved = integer(GL_ACTIVE_TEXTURE);
    for (int i = 0; i < 2; ++i) {
        GLint loc = effect.samplers[i], unit = 0;
        GLuint id = 0;
        if (loc >= 0) {
            glGetUniformiv(program, loc, &unit);
            require(unit >= 0 && unit < 32, "Unexpected screen-effect sampler");
            glActiveTexture(GL_TEXTURE0 + unit);
            id = integer(GL_TEXTURE_BINDING_2D);
        }
        sets[i] = binding(id);
    }
    glActiveTexture(saved);
}

VkRect2D Renderer::scissor(bool allowShadow) const {
    const auto extent = size();
    VkRect2D clip{{0, 0}, extent};
    if (inRing) {
        if (ringState.enable & shadow::ENABLE_SCISSOR_TEST) {
            const int32_t *box = ringState.scissor;
            clip.offset.x = std::clamp(box[0], 0, int(extent.width));
            clip.offset.y = std::clamp(target ? box[1] : int(extent.height) - box[1] - box[3], 0, int(extent.height));
            clip.extent.width = std::max(0, std::min(box[0] + box[2], int(extent.width)) - clip.offset.x);
            clip.extent.height = std::max(0, std::min(target ? box[1] + box[3] : int(extent.height) - box[1], int(extent.height)) - clip.offset.y);
        }
        return clip;
    }
    const bool useShadow = allowShadow && shadowLive();
    const bool enabled = useShadow ? (shadowInt(shadow::ENABLE) & shadow::ENABLE_SCISSOR_TEST) != 0
                                   : glIsEnabled(GL_SCISSOR_TEST) != 0;
    if (useShadow && shadowAudit) {
        require(enabled == (glIsEnabled(GL_SCISSOR_TEST) != 0), "Shadow scissor enable differs from OpenGL");
        ++shadowAuditChecks;
    }
    if (enabled) {
        GLint box[4]{};
        if (useShadow) {
            shadowCopy(box, shadow::SCISSOR, sizeof(box));
            if (shadowAudit) {
                GLint glBox[4]{};
                glGetIntegerv(GL_SCISSOR_BOX, glBox);
                require(std::memcmp(box, glBox, sizeof(box)) == 0, "Shadow scissor box differs from OpenGL");
            }
        } else glGetIntegerv(GL_SCISSOR_BOX, box);
        clip.offset.x = std::clamp(box[0], 0, int(extent.width));
        clip.offset.y = std::clamp(target ? box[1] : int(extent.height) - box[1] - box[3], 0, int(extent.height));
        clip.extent.width = std::max(0, std::min(box[0] + box[2], int(extent.width)) - clip.offset.x);
        clip.extent.height = std::max(0, std::min(target ? box[1] + box[3] : int(extent.height) - box[1], int(extent.height)) - clip.offset.y);
    }
    return clip;
}

void Renderer::loadState() {
    if (inRing) {
        if (!validState || !ringOwnsCached) rebuildCachedFromRing();
        return;
    }
    if (validState && dirty) {
        if (program) {
            validState = false;
        } else {
            int c = dirty;
            dirty = 0;
            state(cachedData, cachedKey, cachedDyn, cachedSets, c);
        }
    }
    if (!validState) {
        dirty = 0;
        dynamicReady = false;
        passGlobalsDirty = lightSetDirty = texMatDirty = true;
        cachedData = {};
        cachedKey = {};
        cachedDyn = {};
        cachedSets[0] = cachedSets[1] = VK_NULL_HANDLE;
        state(cachedData, cachedKey, cachedDyn, cachedSets, All);
        validState = true;
    }
}

void Renderer::applyDynamic(const DynamicState &next, DrawCall &dst) {
    uint8_t mask = 0;
    if (!boundDynamicValid) {
        mask = DYN_ALL;
        boundDynamicValid = true;
    } else {
        if (boundDynamic.cull != next.cull) mask |= DYN_CULL;
        if (boundDynamic.frontFace != next.frontFace) mask |= DYN_FRONT_FACE;
        if (boundDynamic.depthTest != next.depthTest) mask |= DYN_DEPTH_TEST;
        if (boundDynamic.depthWrite != next.depthWrite) mask |= DYN_DEPTH_WRITE;
        if (boundDynamic.depthOp != next.depthOp) mask |= DYN_DEPTH_OP;
        if (boundDynamic.depthBias != next.depthBias) mask |= DYN_DEPTH_BIAS;
    }
    if (mask) {
        dst.dynamic = next;
        dst.dynamicMask |= mask;
        boundDynamic = next;
    }
}

uint32_t Renderer::writePassGlobals() {
    passGlobalsDirty = false;
    PassGlobals pg{};
    std::memcpy(pg.projection, cachedData.projection, sizeof(pg.projection));
    std::memcpy(pg.lightMatrix, cachedData.lightMatrix, sizeof(pg.lightMatrix));
    std::memcpy(pg.fogColor, cachedData.fogColor, sizeof(pg.fogColor));
    std::memcpy(pg.fog, cachedData.fog, sizeof(pg.fog));
    if (frame->hasLastPass && std::memcmp(&pg, &frame->lastPass, sizeof(pg)) == 0)
        return frame->lastPassIdx;
    uint32_t idx = frame->passCount++;
    auto *dst = reinterpret_cast<PassGlobals *>(frame->entityBuffer.data + frame->passOffset) + idx;
    *dst = pg;
    frame->lastPass = pg;
    frame->lastPassIdx = idx;
    frame->hasLastPass = true;
    return idx;
}

uint32_t Renderer::writeLightSet() {
    lightSetDirty = false;
    LightSet ls{};
    std::memcpy(ls.light0, cachedData.light0, sizeof(ls.light0));
    std::memcpy(ls.light1, cachedData.light1, sizeof(ls.light1));
    std::memcpy(ls.ambient, cachedData.ambient, sizeof(ls.ambient));
    if (frame->hasLastLight && std::memcmp(&ls, &frame->lastLight, sizeof(ls)) == 0)
        return frame->lastLightIdx;
    uint32_t idx = frame->lightCount++;
    auto *dst = reinterpret_cast<LightSet *>(frame->entityBuffer.data + frame->lightOffset) + idx;
    *dst = ls;
    frame->lastLight = ls;
    frame->lastLightIdx = idx;
    frame->hasLastLight = true;
    return idx;
}

uint32_t Renderer::writeTexMatrix() {
    texMatDirty = false;
    if (frame->hasLastTexMat && std::memcmp(cachedData.tex, frame->lastTexMat, sizeof(frame->lastTexMat)) == 0)
        return frame->lastTexMatIdx;
    uint32_t idx = frame->texMatCount++;
    auto *dst = reinterpret_cast<float *>(frame->entityBuffer.data + frame->texMatOffset) + size_t(idx) * 16;
    std::memcpy(dst, cachedData.tex, 16 * sizeof(float));
    std::memcpy(frame->lastTexMat, cachedData.tex, sizeof(frame->lastTexMat));
    frame->lastTexMatIdx = idx;
    frame->hasLastTexMat = true;
    return idx;
}

void Renderer::flushEntityBatch() {
    ringBatchValid = false;
    if (!entityBatch.active) return;
    entityBatch.active = false;
    uint32_t count = entityBatch.count;
    uint32_t poseStart = entityBatch.poseStart;
    uint32_t poseCount = entityBatch.poseCount;
    entityBatch.poseCount = 0;
    if (!count) return;
    DrawCall call = entityBatch.header;
    bool publishNow = false;
    if (poseCount) {
        call.poseDst = frame->entityBuffer.data + frame->instanceOffset;
        call.poseTasks = frame->poseTasks.data() + poseStart;
        call.poseParents = frame->poseParents.data();
        call.poseTemplates = frame->poseTemplates.data();
        call.poseCount = poseCount;
        unpublishedPoses += poseCount;
        if (unpublishedPoses >= 64) {
            publishNow = true;
            unpublishedPoses = 0;
        }
    }
    const auto *info = frame->multi.data() + entityBatch.multiStart;
    uint32_t baseSlot = entityBatch.baseSlot;

    if (count == 1) {
        call.indexed = true;
        call.count = info[0].indexCount;
        call.base = info[0].vertexOffset;
        call.firstInstance = baseSlot;
        recorder.push(call, publishNow);
        ++draws;
        ++entityMultiDraws;
    } else if (multiCommand) {
        uint32_t done = 0;
        while (done < count) {
            uint32_t chunk = std::min(count - done, maxMultiDrawCount);
            call.multi = multiCommand;
            call.host = info + done;
            call.count = chunk;
            call.base = int32_t(baseSlot + done);
            recorder.push(call, publishNow);
            publishNow = false;
            ++draws;
            ++entityMultiDraws;
            done += chunk;
            call = {};
            call.cmd = frame->cmd;
            call.layout = entityPipelineLayout;
        }
    } else if (multiDraw && drawLayers) {
        uint32_t limit = std::min(properties.limits.maxDrawIndirectCount, 8192u);
        uint32_t done = 0;
        while (done < count) {
            uint32_t chunk = std::min(count - done, limit);
            size_t bytes = size_t(chunk) * sizeof(VkDrawIndexedIndirectCommand);
            if (frame->cursor + bytes > frame->stream.bytes) {
                for (uint32_t i = done; i < count; ++i) {
                    call.indexed = true;
                    call.count = info[i].indexCount;
                    call.base = info[i].vertexOffset;
                    call.firstInstance = baseSlot + i;
                    recorder.push(call, publishNow);
                    publishNow = false;
                    ++draws;
                    ++entityMultiDraws;
                    call = {};
                    call.cmd = frame->cmd;
                    call.layout = entityPipelineLayout;
                }
                break;
            }
            size_t offset = reserve(bytes, 4);
            auto *cmds = reinterpret_cast<VkDrawIndexedIndirectCommand *>(frame->stream.data + offset);
            for (uint32_t i = 0; i < chunk; ++i)
                cmds[i] = {info[done + i].indexCount, 1, 0, info[done + i].vertexOffset, baseSlot + done};
            call.indirect = frame->stream.handle;
            call.indirectOffset = offset;
            call.count = chunk;
            recorder.push(call, publishNow);
            publishNow = false;
            ++draws;
            ++entityMultiDraws;
            done += chunk;
            call = {};
            call.cmd = frame->cmd;
            call.layout = entityPipelineLayout;
        }
    } else {
        for (uint32_t i = 0; i < count; ++i) {
            call.indexed = true;
            call.count = info[i].indexCount;
            call.base = info[i].vertexOffset;
            call.firstInstance = baseSlot + i;
            recorder.push(call, publishNow);
            publishNow = false;
            ++draws;
            ++entityMultiDraws;
            call = {};
            call.cmd = frame->cmd;
            call.layout = entityPipelineLayout;
        }
    }
}

bool Renderer::drawEntity(VkBuffer vertexBuf, uint32_t firstVertex, uint32_t vertexCount,
                          GLenum mode, bool vColor, bool vLight, bool vNormal,
                          bool isLabelPlate, const float *model, const AsyncPoseSpec *asyncSpec) {
    if (!entityReady || program || skyPass() || !vertexBuf || !vertexCount) return false;
    const bool indexed = (mode == GL_QUADS);
    if (indexed && vertexCount < 4) return true;
    loadState();
    if (cachedKey.program || (cachedData.flags[0] & 128)) return false;
    bool hasTex0 = (cachedData.flags[0] & 1) != 0;
    if (hasTex0 && sourceMaterial == INVALID_MATERIAL) return false;
    bool hasLightmap = (cachedData.flags[0] & 2) != 0;
    if (hasLightmap && !vLight && (cachedData.constantLight[2] != 0.f || cachedData.constantLight[3] != 1.f))
        return false;

    const bool deferPose = asyncSpec != nullptr && inRing && asyncPose && recorder.threaded()
        && frame && indexed && vertexCount <= 65536u
        && frame->poseTaskCount + 1 <= frame->poseTasks.size()
        && (ringParentValid || frame->poseParentCount + 1 <= frame->poseParents.size())
        && frame->poseTemplateCount + 1 <= frame->poseTemplates.size();

    float localModel[16];
    if (!deferPose && !model) {
        if (asyncSpec && asyncSpec->hasPose) {
            ring::computePoseMatrix(localModel, ringState.parentModel,
                asyncSpec->x, asyncSpec->y, asyncSpec->z, asyncSpec->pitch, asyncSpec->yaw, asyncSpec->roll);
        } else {
            readModelView(localModel);
        }
        model = localModel;
    }

    const uint32_t chunks = indexed ? uint32_t((vertexCount + 65535u) / 65536u) : 1u;
    if (frame->passCount + 1 > MAX_PASS_GLOBALS ||
        frame->instanceCount + chunks > MAX_INSTANCES ||
        frame->lightCount + 1 > MAX_LIGHT_SETS ||
        frame->texMatCount + 1 > MAX_TEX_MATRICES ||
        frame->multiUsed + chunks > frame->multi.size()) {
        // Callers passing transient frame->stream vertices ensure capacity before reserving.
        if (vertexBuf == frame->stream.handle) return false;
        flushEntityBatch();
        flush(true);
        loadState();
        if (cachedKey.program || (cachedData.flags[0] & 128)) return false;
        hasTex0 = (cachedData.flags[0] & 1) != 0;
        if (hasTex0 && sourceMaterial == INVALID_MATERIAL) return false;
        hasLightmap = (cachedData.flags[0] & 2) != 0;
    }

    // Resolve lightmap descriptor BEFORE opening the render pass in case texture(0)
    // needs to be imported on the very first draw.
    VkDescriptorSet lightSet = cachedSets[1] ? cachedSets[1] : binding(sourceID[1]);

    ++phase;
    pass();
    if (!background.empty()) emitSky();

    Pipeline key = cachedKey;
    key.topology = topology(mode);
    key.terrain = 0;
    key.entity = 1;
    key.clear = 0;
    key.features = 0;
    key.alphaMode = 0;
    key.fogMode = uint32_t(cachedData.flags[2]);
    key.program = 0;

    DynamicState dyn = cachedDyn;
    dyn.frontFace = target ? VK_FRONT_FACE_CLOCKWISE : VK_FRONT_FACE_COUNTER_CLOCKWISE;
    if (target && !target->depthEnabled) dyn.depthWrite = dyn.depthTest = 0;

    bool vpChanged = false;
    VkViewport vp{};
    VkRect2D clip{};
    float width = boundWidth, units = boundUnits, factor = boundFactor;
    if (!dynamicReady) {
        dynamicReady = true;
        const auto ext = size();
        const bool useShadow = !inRing && shadowLive();
        GLint view[4]{};
        if (inRing) {
            std::memcpy(view, ringState.viewport, sizeof(view));
        } else if (useShadow) {
            shadowCopy(view, shadow::VIEWPORT, sizeof(view));
            if (shadowAudit) {
                GLint glView[4]{};
                glGetIntegerv(GL_VIEWPORT, glView);
                require(std::memcmp(view, glView, sizeof(view)) == 0, "Shadow viewport differs from OpenGL");
            }
        } else glGetIntegerv(GL_VIEWPORT, view);
        vp = {float(view[0]), float(int(ext.height) - view[1] - view[3]),
              float(std::max(1, view[2])), float(std::max(1, view[3])), 0, 1};
        if (target) {
            vp.y = float(view[1] + view[3]);
            vp.height = -vp.height;
        }
        clip = scissor();
        fullView = vp.x == 0 && vp.y == 0 && vp.width == ext.width && vp.height == ext.height &&
                vp.minDepth == 0 && vp.maxDepth == 1 &&
                !clip.offset.x && !clip.offset.y &&
                clip.extent.width == ext.width && clip.extent.height == ext.height;
        float rawWidth = inRing ? ringState.lineWidth
                                : (useShadow ? shadowFloat(shadow::LINE_WIDTH) : value(GL_LINE_WIDTH));
        if (useShadow && shadowAudit)
            require(nearFloat(rawWidth, value(GL_LINE_WIDTH)), "Shadow lineWidth differs from OpenGL");
        width = wideLines ? std::clamp(rawWidth, properties.limits.lineWidthRange[0],
                                       properties.limits.lineWidthRange[1]) : 1.f;
        if (dyn.depthBias) {
            units = inRing ? ringState.polyUnits
                           : (useShadow ? shadowFloat(shadow::POLYGON_OFFSET_UNITS) : value(GL_POLYGON_OFFSET_UNITS));
            factor = inRing ? ringState.polyFactor
                            : (useShadow ? shadowFloat(shadow::POLYGON_OFFSET_FACTOR) : value(GL_POLYGON_OFFSET_FACTOR));
            if (useShadow && shadowAudit) {
                require(nearFloat(units, value(GL_POLYGON_OFFSET_UNITS)), "Shadow polygonOffsetUnits differs from OpenGL");
                require(nearFloat(factor, value(GL_POLYGON_OFFSET_FACTOR)), "Shadow polygonOffsetFactor differs from OpenGL");
            }
        }
        vpChanged = !viewportBound
                || std::memcmp(&vp, &boundViewport, sizeof(vp)) != 0
                || std::memcmp(&clip, &boundScissor, sizeof(clip)) != 0
                || width != boundWidth
                || (dyn.depthBias && (units != boundUnits || factor != boundFactor));
    } else if (!viewportBound) {
        vpChanged = true;
        vp = boundViewport;
        clip = boundScissor;
    }

    uint32_t passIdx = (!passGlobalsDirty && frame->hasLastPass) ? frame->lastPassIdx : writePassGlobals();
    bool hasLighting = (cachedData.flags[0] & 16) != 0;
    uint32_t lightIdx = hasLighting
            ? ((!lightSetDirty && frame->hasLastLight) ? frame->lastLightIdx : writeLightSet()) : 0u;
    bool hasTexMat = hasTex0 && !texMatrixIdentity;
    uint32_t texMatIdx = hasTexMat
            ? ((!texMatDirty && frame->hasLastTexMat) ? frame->lastTexMatIdx : writeTexMatrix()) : 0u;

    uint16_t instFlags = 0;
    if (hasTex0) instFlags |= INST_TEX0;
    if (hasLightmap) instFlags |= INST_LIGHTMAP;
    if (vLight) instFlags |= INST_VLIGHT;
    if (vNormal) instFlags |= INST_VNORMAL;
    if (hasLighting) instFlags |= INST_LIGHTING;
    if (cachedData.flags[0] & 32) instFlags |= INST_HURT_TINT;
    if (vColor) instFlags |= INST_VCOLOR;
    if (isLabelPlate) instFlags |= INST_LABEL_PLATE;
    if (hasTexMat) instFlags |= INST_TEX_MATRIX;
    if (cachedData.flags[1]) {
        instFlags |= INST_ALPHA_TEST;
        uint16_t func = uint16_t((cachedData.flags[1] - GL_NEVER) & 7);
        instFlags |= uint16_t(func << 10);
    }

    uint16_t normX = 0, normY = 0, normZ = 0;
    if (hasLighting && (deferPose || !vNormal)) {
        if (inRing) {
            if (ringNormDirty) updateCachedNormal();
            normX = cachedNormX;
            normY = cachedNormY;
            normZ = cachedNormZ;
        } else {
            float nx = cachedData.normal[0], ny = cachedData.normal[1], nz = cachedData.normal[2];
            float len = std::sqrt(nx * nx + ny * ny + nz * nz);
            if (len > 0.f) { nx /= len; ny /= len; nz /= len; }
            auto pack16 = [](float v) -> uint16_t {
                return uint16_t(int16_t(std::lround(std::clamp(v, -1.f, 1.f) * 32767.f)));
            };
            normX = pack16(nx);
            normY = pack16(ny);
            normZ = pack16(nz);
        }
    }

    InstanceData inst{};
    if (!deferPose) std::memcpy(inst.model, model, sizeof(inst.model));
    std::memcpy(inst.color, cachedData.color, sizeof(inst.color));
    std::memcpy(inst.tint, cachedData.tint, sizeof(inst.tint));
    inst.meta[0] = uint32_t(instFlags) | (uint32_t(hasTex0 ? sourceMaterial : 0u) << 16);
    inst.meta[1] = passIdx | (lightIdx << 16);
    inst.meta[2] = texMatIdx | (uint32_t(normZ) << 16);
    inst.meta[3] = uint32_t(normX) | (uint32_t(normY) << 16);
    inst.params[0] = cachedData.constantLight[0];
    inst.params[1] = cachedData.constantLight[1];
    inst.params[2] = cachedData.normal[3];
    inst.params[3] = 0.f;

    const uint32_t maxBatch = multiCommand
        ? std::min(maxMultiDrawCount, 8192u)
        : (multiDraw && drawLayers ? std::min(properties.limits.maxDrawIndirectCount, 8192u) : 1024u);

    bool canJoin = indexed && entityBatch.active && !vpChanged
        && !(dyn.depthTest && pendingDepth)
        && key == entityBatch.key
        && dyn == entityBatch.dyn
        && vertexBuf == entityBatch.vertex
        && (!hasLightmap || lightSet == entityBatch.lightmap)
        && (entityBatch.count + chunks <= maxBatch);

    if (!canJoin) {
        flushEntityBatch();
        if (dyn.depthTest && pendingDepth) ensureDepth();

        DrawCall hdr{};
        hdr.cmd = frame->cmd;
        hdr.layout = entityPipelineLayout;
        hdr.staticSet0 = true;

        if (boundLayout != entityPipelineLayout) {
            boundLayout = entityPipelineLayout;
            boundSet0 = VK_NULL_HANDLE;
            boundTextures[0] = boundTextures[1] = VK_NULL_HANDLE;
            tableBound = false;
        }
        VkPipeline drawPipeline = pipeline(key);
        if (bound != drawPipeline) {
            hdr.pipeline = bound = drawPipeline;
        }
        applyDynamic(dyn, hdr);
        if (vpChanged) {
            hdr.viewport = boundViewport = vp;
            hdr.scissor = boundScissor = clip;
            hdr.width = boundWidth = width;
            hdr.units = boundUnits = units;
            hdr.factor = boundFactor = factor;
            viewportBound = true;
        }
        if (boundSet0 != frame->entitySet) {
            hdr.sets[0] = boundSet0 = frame->entitySet;
            ++entityDescBinds;
        }
        VkDescriptorSet wantLight = hasLightmap ? lightSet : (boundTextures[1] ? boundTextures[1] : lightSet);
        if (boundTextures[1] != wantLight) {
            hdr.sets[2] = boundTextures[1] = wantLight;
            ++entityDescBinds;
        }
        if (!tableBound) {
            hdr.sets[3] = materialSet;
            tableBound = true;
            ++entityDescBinds;
        }
        if (boundBuffer != vertexBuf || boundOffset != 0) {
            hdr.vertex = boundBuffer = vertexBuf;
            hdr.vertexOffset = boundOffset = 0;
        }
        if (indexed && !boundIndices) {
            hdr.indices = indices.handle;
            boundIndices = true;
        }

        if (!indexed) {
            uint32_t slot = frame->instanceCount++;
            auto *dst = reinterpret_cast<InstanceData *>(frame->entityBuffer.data + frame->instanceOffset) + slot;
            *dst = inst;
            hdr.indexed = false;
            hdr.count = vertexCount;
            hdr.firstVertex = firstVertex;
            hdr.firstInstance = slot;
            recorder.push(hdr);
            ++draws;
            ++entityInstances;
            ++entityMultiDraws;
            return true;
        }

        entityBatch.active = true;
        entityBatch.key = key;
        entityBatch.dyn = dyn;
        entityBatch.vertex = vertexBuf;
        entityBatch.lightmap = boundTextures[1];
        entityBatch.baseSlot = frame->instanceCount;
        entityBatch.multiStart = frame->multiUsed;
        entityBatch.count = 0;
        entityBatch.poseStart = frame->poseTaskCount;
        entityBatch.poseCount = 0;
        entityBatch.header = hdr;
    }

    if (deferPose) {
        uint32_t q = vertexCount / 4u;
        if (!q) return true;
        // Cache base template (without per-mesh vColor/vLight/vNormal bits) for sibling parts.
        const uint16_t meshFlags = uint16_t((vColor ? uint32_t(INST_VCOLOR) : 0u)
                                 | (vLight ? uint32_t(INST_VLIGHT) : 0u)
                                 | (vNormal ? uint32_t(INST_VNORMAL) : 0u));
        ring::PoseTemplate tpl{};
        std::memcpy(&tpl, inst.color, sizeof(tpl));
        tpl.meta[0] &= ~uint32_t(INST_VCOLOR | INST_VLIGHT | INST_VNORMAL);
        cachedRingTemplate = tpl;
        ringTemplateIdx = frame->poseTemplateCount++;
        frame->poseTemplates[ringTemplateIdx] = tpl;
        ringTemplateValid = true;
        if (!ringParentValid) {
            ringParentIdx = frame->poseParentCount++;
            std::memcpy(frame->poseParents[ringParentIdx].m, ringState.parentModel, 64);
            ringParentValid = true;
        }
        uint32_t slot = frame->instanceCount++;
        frame->poseTasks[frame->poseTaskCount++] = {
            slot, ringParentIdx, ringTemplateIdx, meshFlags, uint16_t(asyncSpec->hasPose),
            asyncSpec->x, asyncSpec->y, asyncSpec->z, asyncSpec->pitch, asyncSpec->yaw, asyncSpec->roll
        };
        frame->multi[frame->multiUsed++] = {0, q * 6u, int32_t(firstVertex)};
        ++entityBatch.poseCount;
        ++entityBatch.count;
        ++entityInstances;
        ++ringPoseOffloads;
        return true;
    }

    auto *instDst = reinterpret_cast<InstanceData *>(frame->entityBuffer.data + frame->instanceOffset);
    for (uint32_t i = 0; i < vertexCount; i += 65536u) {
        uint32_t q = std::min(65536u, vertexCount - i) / 4u;
        if (!q) break;
        uint32_t slot = frame->instanceCount++;
        instDst[slot] = inst;
        frame->multi[frame->multiUsed++] = {0, q * 6u, int32_t(firstVertex + i)};
        ++entityBatch.count;
        ++entityInstances;
    }
    return true;
}

void Renderer::bind(const Mesh &mesh, bool isTerrain, VkBuffer vertices, VkDeviceSize offset, const float *model, uint32_t layerCommands) {
    flushEntityBatch();
    loadState();
    Uniform data = cachedData;
    Pipeline key = cachedKey;
    DynamicState dyn = cachedDyn;
    auto *sets = cachedSets;
    if (!key.program && !sets[0]) sets[0] = binding(sourceID[0]);
    if (!key.program && !sets[1]) sets[1] = binding(sourceID[1]);
    if (!key.program) {
        if (model) std::memcpy(data.model, model, sizeof(data.model));
        else readModelView(data.model);
    }
    key.topology = topology(mesh.mode);
    if (!layerCommands) ++phase;
    key.terrain = isTerrain;
    key.entity = 0;
    dyn.frontFace = target ? VK_FRONT_FACE_CLOCKWISE : VK_FRONT_FACE_COUNTER_CLOCKWISE;
    if (target && !target->depthEnabled) dyn.depthWrite = dyn.depthTest = 0;
    if (!key.program) {
        key.features = data.flags[0] | (mesh.color ? 64 : 0) | (mesh.light ? 4 : 0) | (mesh.normal ? 8 : 0);
        if (layerCommands) key.features |= 256;
        if (mesh.raw) key.features |= 1024;
        key.alphaMode = data.flags[1];
        key.fogMode = data.flags[2];
    }
    // A draw must never straddle the point at which the stream wraps.
    size_t bytes = vertices ? 0 : mesh.raw ? mesh.length : mesh.vertices.size() * sizeof(Vertex);
    size_t space = bytes + properties.limits.minUniformBufferOffsetAlignment
            + UNIFORM_RANGE + 32768 + sizeof(VkDrawIndexedIndirectCommand) * layerCommands;
    require(space <= frame->stream.bytes, "Oversized vertex array");
    if (frame->cursor + space > frame->stream.bytes) {
        flush(true);
        frame->cursor = 0;
    }
    uint32_t at = uint32_t(reserve(layerCommands ? UNIFORM_RANGE : sizeof(data),
                                   properties.limits.minUniformBufferOffsetAlignment));
    std::memcpy(frame->stream.data + at, &data, sizeof(data));
    if (!vertices) {
        offset = reserve(bytes);
        vertices = frame->stream.handle;
        if (mesh.raw) std::memcpy(frame->stream.data + offset, mesh.raw, bytes);
        else std::memcpy(frame->stream.data + offset, mesh.vertices.data(), bytes);
    }
    pass();
    if (dyn.depthTest) ensureDepth();
    if (skyPass()) {
        if (key.program || dyn.depthBias || dyn.depthWrite || !dyn.depthTest || dyn.depthOp != VK_COMPARE_OP_LESS_OR_EQUAL
                || key.mask != 15 || background.size() >= 64) emitSky();
        else dyn.depthOp = VK_COMPARE_OP_EQUAL;
    } else if (!background.empty()) {
        if (!layerCommands || !dyn.depthWrite || key.blend || key.mask != 15 || key.program || dyn.depthBias)
            emitSky();
        else ++skyLayers;
    }
    if (boundLayout != pipelineLayout) {
        boundLayout = pipelineLayout;
        boundSet0 = VK_NULL_HANDLE;
        boundTextures[0] = boundTextures[1] = VK_NULL_HANDLE;
        tableBound = false;
    }
    VkPipeline drawPipeline = pipeline(key);
    if (bound != drawPipeline) {
        packet.pipeline = drawPipeline;
        bound = drawPipeline;
    }
    applyDynamic(dyn);
    if (!dynamicReady) {
        dynamicReady = true;
        const auto extent = size();
        const bool useShadow = !inRing && shadowLive();
        GLint view[4]{};
        if (inRing) {
            std::memcpy(view, ringState.viewport, sizeof(view));
        } else if (useShadow) {
            shadowCopy(view, shadow::VIEWPORT, sizeof(view));
            if (shadowAudit) {
                GLint glView[4]{};
                glGetIntegerv(GL_VIEWPORT, glView);
                require(std::memcmp(view, glView, sizeof(view)) == 0, "Shadow viewport differs from OpenGL");
            }
        } else glGetIntegerv(GL_VIEWPORT, view);
        VkViewport vp{float(view[0]), float(int(extent.height) - view[1] - view[3]),
                      float(std::max(1, view[2])), float(std::max(1, view[3])), 0, 1};
        if (target) {
            vp.y = float(view[1] + view[3]);
            vp.height = -vp.height;
        }
        // Clip normally, then test the clear depth without writing it.
        if (skyPass()) vp.minDepth = vp.maxDepth = 1.f;
        packet.viewport = boundViewport = vp;
        packet.scissor = boundScissor = scissor();
        fullView = vp.x == 0 && vp.y == 0 && vp.width == extent.width && vp.height == extent.height &&
                vp.minDepth == 0 && vp.maxDepth == 1 &&
                !packet.scissor.offset.x && !packet.scissor.offset.y &&
                packet.scissor.extent.width == extent.width && packet.scissor.extent.height == extent.height;
        float rawWidth = inRing ? ringState.lineWidth
                                : (useShadow ? shadowFloat(shadow::LINE_WIDTH) : value(GL_LINE_WIDTH));
        if (useShadow && shadowAudit)
            require(nearFloat(rawWidth, value(GL_LINE_WIDTH)), "Shadow lineWidth differs from OpenGL");
        packet.width = boundWidth = wideLines ? std::clamp(rawWidth, properties.limits.lineWidthRange[0],
                                               properties.limits.lineWidthRange[1]) : 1;
        if (dyn.depthBias) {
            packet.units = boundUnits = inRing ? ringState.polyUnits
                    : (useShadow ? shadowFloat(shadow::POLYGON_OFFSET_UNITS) : value(GL_POLYGON_OFFSET_UNITS));
            packet.factor = boundFactor = inRing ? ringState.polyFactor
                    : (useShadow ? shadowFloat(shadow::POLYGON_OFFSET_FACTOR) : value(GL_POLYGON_OFFSET_FACTOR));
            if (useShadow && shadowAudit) {
                require(nearFloat(packet.units, value(GL_POLYGON_OFFSET_UNITS)), "Shadow polygonOffsetUnits differs from OpenGL");
                require(nearFloat(packet.factor, value(GL_POLYGON_OFFSET_FACTOR)), "Shadow polygonOffsetFactor differs from OpenGL");
            }
        }
        viewportBound = true;
    }
    packet.uniform = at;
    packet.staticSet0 = false;
    packet.sets[0] = frame->parameters;
    boundSet0 = frame->parameters;
    if (boundTextures[0] != sets[0]) {
        packet.sets[1] = boundTextures[0] = sets[0];
    }
    if (boundTextures[1] != sets[1]) {
        packet.sets[2] = boundTextures[1] = sets[1];
    }
    if (vertices != boundBuffer || offset != boundOffset) {
        packet.vertex = vertices;
        packet.vertexOffset = offset;
        boundBuffer = vertices;
        boundOffset = offset;
    }
    if (mesh.mode == GL_QUADS && !boundIndices) {
        packet.indices = indices.handle;
        boundIndices = true;
    }
}
} // namespace terrain
