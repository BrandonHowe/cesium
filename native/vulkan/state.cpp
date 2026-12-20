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

uint32_t samplerMode() {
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
}

// The stock blur setter writes both filters together. Reuse the observed
// wrap bits and update only bindings sourcing the affected texture.
void Renderer::filters(int min, int mag, bool audit) {
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, min);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, mag);
    GLuint id = integer(GL_TEXTURE_BINDING_2D);
    if (!id) return;
    auto it = textures.find(id);
    if (it == textures.end() || it->second.mode < 0) return;
    auto &tex = it->second;
    int next = (tex.mode & 48) | (mag == GL_LINEAR ? 1 : 0)
             | (min == GL_LINEAR || min == GL_LINEAR_MIPMAP_LINEAR ? 2 : 0)
             | (min == GL_LINEAR_MIPMAP_LINEAR || min == GL_NEAREST_MIPMAP_LINEAR ? 12 : 0);
    if (audit) {
        require(uint32_t(next) == samplerMode(), "Texture filters differ from OpenGL");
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
void Renderer::resetSampler() {
    auto it = textures.find(integer(GL_TEXTURE_BINDING_2D));
    if (it == textures.end()) return;
    it->second.mode = -1;
}

VkDescriptorSet Renderer::binding(GLuint id, uint32_t *index) {
    auto it = textures.find(id);
    if (it == textures.end()) {
        auto s = sample(texture(id), id ? samplerMode() : 0);
        if (index) *index = s.material;
        return s.binding;
    }
    auto &item = it->second;
    if (item.mode < 0) item.mode = id ? samplerMode() : 0;
    // Held items toggle mipmapped filtering for the shared atlas.
    auto &slot = item.slots[frameIndex + ((item.mode & 8) ? FRAMES : 0)];
    if (!slot.binding || slot.version != frame->version || slot.filter != item.mode) {
        slot.filter = item.mode;
        static_cast<Sample &>(slot) = sample(item.image, item.mode);
        slot.version = frame->version;
    }
    if (index) *index = slot.material;
    return slot.binding;
}

void Renderer::state(Uniform &u, Pipeline &p, DynamicState &d, VkDescriptorSet *sets, int changes) {
    // A full capture or a setter invalidates the stored parameters.
    // In particular, changes made during disabled intervals take effect
    // when the capability next becomes active.
    knownParameters = changes == All ? 0 : knownParameters & ~(changes >> 10);
    if (changes & Projection) glGetFloatv(GL_PROJECTION_MATRIX, u.projection);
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
        if (changes & TextureMatrix) glGetFloatv(GL_TEXTURE_MATRIX, unit ? u.lightMatrix : u.tex);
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
        sets[unit] = binding(id, unit ? nullptr : &sourceMaterial);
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

// Color and light coordinates travel with each individual model matrix.
// Any other material change ends the current batch before another draw.
bool Renderer::refreshObject() {
    if (!validState || !dirty) return validState;
    if (program) {
        validState = false;
        return false;
    }
    int changes = dirty;
    dirty = 0;
    auto old = cachedDyn.cull;
    state(cachedData, cachedKey, cachedDyn, cachedSets, changes);
    if (!validState || old != cachedDyn.cull) return false;
    int allowed = Color | Lightmap | Normal | Cull;
    if (partCount && sharedParts) {
        if (!sourceMaterial || !(cachedData.flags[0] & 1) || cachedData.constantLight[2] != 0) return false;
        allowed |= TextureBinding;
        textureJoins += (changes & TextureBinding) && !(changes & ~allowed);
    }
    return !(changes & ~allowed);
}

VkRect2D Renderer::scissor() const {
    const auto extent = size();
    VkRect2D clip{{0, 0}, extent};
    if (glIsEnabled(GL_SCISSOR_TEST)) {
        GLint box[4]{};
        glGetIntegerv(GL_SCISSOR_BOX, box);
        clip.offset.x = std::clamp(box[0], 0, int(extent.width));
        clip.offset.y = std::clamp(target ? box[1] : int(extent.height) - box[1] - box[3], 0, int(extent.height));
        clip.extent.width = std::max(0, std::min(box[0] + box[2], int(extent.width)) - clip.offset.x);
        clip.extent.height = std::max(0, std::min(target ? box[1] + box[3] : int(extent.height) - box[1], int(extent.height)) - clip.offset.y);
    }
    return clip;
}

void Renderer::loadState() {
    refreshObject();
    if (!validState) {
        dirty = 0;
        dynamicReady = false;
        cachedData = {};
        cachedKey = {};
        cachedDyn = {};
        state(cachedData, cachedKey, cachedDyn, cachedSets, All);
        validState = true;
    }
}

void Renderer::applyDynamic(const DynamicState &next) {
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
        packet.dynamic = next;
        packet.dynamicMask |= mask;
        boundDynamic = next;
    }
}

void Renderer::bind(const Mesh &mesh, bool isTerrain, VkBuffer vertices, VkDeviceSize offset, bool batch, const float *model, uint32_t layerCommands, bool label) {
    loadState();
    Uniform data = cachedData;
    Pipeline key = cachedKey;
    DynamicState dyn = cachedDyn;
    auto *sets = cachedSets;
    if (!key.program) {
        if (model) std::memcpy(data.model, model, sizeof(data.model));
        else glGetFloatv(GL_MODELVIEW_MATRIX, data.model);
    }
    key.topology = topology(mesh.mode);
    if (!layerCommands) ++phase;
    key.terrain = isTerrain;
    key.batch = batch;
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
    size_t space = (batch ? PARTS : 1) * bytes + properties.limits.minUniformBufferOffsetAlignment
            + UNIFORM_RANGE + 32768 + sizeof(VkDrawIndexedIndirectCommand) * layerCommands;
    require(space <= frame->stream.bytes, "Oversized vertex array");
    if (frame->cursor + space > frame->stream.bytes) {
        flush(true);
        frame->cursor = 0;
    }
    uint32_t at = uint32_t(reserve(batch || layerCommands ? UNIFORM_RANGE : sizeof(data),
                                   properties.limits.minUniformBufferOffsetAlignment));
    std::memcpy(frame->stream.data + at, &data, sizeof(data));
    if (!vertices) {
        // An assembly's length is only known after the last matching part.
        // Reserve enough space to avoid a split, then trim it at finishParts.
        offset = reserve(batch ? bytes * PARTS : bytes);
        vertices = frame->stream.handle;
        if (mesh.raw) std::memcpy(frame->stream.data + offset, mesh.raw, bytes);
        else if (!batch) std::memcpy(frame->stream.data + offset, mesh.vertices.data(), bytes);
    }
    if (batch) {
        sharedParts = sourceMaterial && (data.flags[0] & 1) && data.constantLight[2] == 0;
        if (sharedParts) key.features |= MATERIAL_TABLE;
        partVertices = offset;
        partData = at + sizeof(data);
        recordPart(data.model);
    }
    pass();
    if (dyn.depthTest) ensureDepth();
    if (skyPass()) {
        if (key.program || dyn.depthBias || dyn.depthWrite || !dyn.depthTest || dyn.depthOp != VK_COMPARE_OP_LESS_OR_EQUAL
                || key.mask != 15 || batch || background.size() >= 64) emitSky();
        else dyn.depthOp = VK_COMPARE_OP_EQUAL;
    } else if (!background.empty()) {
        if (!layerCommands || !dyn.depthWrite || key.blend || key.mask != 15 || key.program || dyn.depthBias)
            emitSky();
        else ++skyLayers;
    }
    if (label) key.features |= 512;
    VkPipeline drawPipeline = pipeline(key);
    if (bound != drawPipeline) {
        packet.pipeline = drawPipeline;
        bound = drawPipeline;
    }
    applyDynamic(dyn);
    if (!dynamicReady) {
        dynamicReady = true;
        const auto extent = size();
        GLint view[4]{};
        glGetIntegerv(GL_VIEWPORT, view);
        VkViewport vp{float(view[0]), float(int(extent.height) - view[1] - view[3]),
                      float(std::max(1, view[2])), float(std::max(1, view[3])), 0, 1};
        if (target) {
            vp.y = float(view[1] + view[3]);
            vp.height = -vp.height;
        }
        // Clip normally, then test the clear depth without writing it.
        if (skyPass()) vp.minDepth = vp.maxDepth = 1.f;
        packet.viewport = vp;
        packet.scissor = scissor();
        fullView = vp.x == 0 && vp.y == 0 && vp.width == extent.width && vp.height == extent.height &&
                vp.minDepth == 0 && vp.maxDepth == 1 &&
                !packet.scissor.offset.x && !packet.scissor.offset.y &&
                packet.scissor.extent.width == extent.width && packet.scissor.extent.height == extent.height;
        packet.width = wideLines ? std::clamp(value(GL_LINE_WIDTH), properties.limits.lineWidthRange[0],
                                               properties.limits.lineWidthRange[1]) : 1;
        if (dyn.depthBias) {
            packet.units = value(GL_POLYGON_OFFSET_UNITS);
            packet.factor = value(GL_POLYGON_OFFSET_FACTOR);
        }
    }
    packet.uniform = at;
    packet.sets[0] = frame->parameters;
    // Set 3 survives ordinary texture and material changes. A table draw
    // reads its first texture from there, so neither it nor a new skin
    // invalidates the individual texture in set 1. Bind set 1 and set 2
    // independently so diffuse changes do not rebind the lightmap.
    const bool indexedMaterial = batch && sharedParts;
    if (indexedMaterial && !tableBound) {
        packet.sets[3] = frame->materials;
        tableBound = true;
    }
    if (!indexedMaterial && boundTextures[0] != sets[0]) {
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
