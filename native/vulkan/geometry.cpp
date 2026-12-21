#include "backend.hpp"
#include <cmath>

namespace terrain {
namespace {
struct Attribute {
    const uint8_t *base{};
    int stride{};
};

struct Source {
    GLint bound{};
    uint64_t *readbacks{};
    std::unordered_map<GLuint, std::vector<uint8_t>> vbos;
    explicit Source(uint64_t *counter = nullptr) : readbacks(counter) { glGetIntegerv(GL_ARRAY_BUFFER_BINDING, &bound); }
    ~Source() { if (!vbos.empty()) glBindBuffer(GL_ARRAY_BUFFER, bound); }

    Attribute get(GLenum pointer, GLenum strideName, GLenum typeName, GLenum binding,
                  int first, int count, GLenum expected, size_t width) {
        GLint id{}, stride{}, type{};
        void *p = nullptr;
        glGetIntegerv(binding, &id);
        glGetIntegerv(strideName, &stride);
        glGetIntegerv(typeName, &type);
        glGetPointerv(pointer, &p);
        require(GLenum(type) == expected, "Unsupported Minecraft vertex element");
        if (!stride) stride = int(width);
        require(stride > 0 && stride <= 4096, "Bad vertex stride");
        size_t offset = size_t(first) * stride;
        if (!id) {
            require(p, "Null Minecraft vertex array");
            return {static_cast<const uint8_t *>(p) + offset, stride};
        }
        auto &storage = vbos[id];
        if (storage.empty()) {
            glBindBuffer(GL_ARRAY_BUFFER, id);
            GLint length{};
            glGetBufferParameteriv(GL_ARRAY_BUFFER, GL_BUFFER_SIZE, &length);
            require(length > 0 && length <= (64 << 20), "Invalid legacy VBO size");
            storage.resize(length);
            glGetBufferSubData(GL_ARRAY_BUFFER, 0, length, storage.data());
            if (readbacks) ++(*readbacks);
        }
        auto relative = reinterpret_cast<uintptr_t>(p);
        require(relative <= storage.size() && offset + relative + size_t(count - 1) * stride + width <= storage.size(),
                "VBO range exceeds buffer");
        return {storage.data() + offset + relative, stride};
    }
};
} // namespace

bool Renderer::quads(const uint8_t *data, int stride, int count, int mask) {
    // stride == -24 denotes FontRenderer immediate strips: 24B (pos, rgba, uv) with (i & 2) ? i ^ 1 remap.
    const bool fontStrip = stride == -24;
    if (program || compiling || count < 4 || count > 65536 || (count % 4) ||
            (!fontStrip && stride != 12 && stride != 16 && stride != 20 && stride != 24 && stride != 28)) return false;
    if (!inRing) changes(mask);
    begin();
    const bool hasUv = fontStrip || stride >= 20;
    const bool hasColor = fontStrip || stride == 16 || stride >= 24;
    const bool hasLight = stride == 28;
    auto unpackVertices = [&](Vertex *dst) {
        if (fontStrip) {
            static_assert(offsetof(Vertex, light) == 24);
            for (int i = 0; i < count; ++i) {
                Vertex &v = dst[(i & 2) ? (i ^ 1) : i];
                v = {};
                std::memcpy(&v, data + size_t(i) * 24, 24);
            }
        } else if (stride == 24) {
            for (int i = 0; i < count; ++i) {
                const uint8_t *src = data + size_t(i) * 24;
                Vertex v{};
                std::memcpy(v.position, src, 12);
                std::memcpy(v.uv, src + 12, 8);
                std::memcpy(v.color, src + 20, 4);
                dst[i] = v;
            }
        } else if (stride == 28) {
            for (int i = 0; i < count; ++i) {
                const uint8_t *src = data + size_t(i) * 28;
                Vertex v{};
                std::memcpy(v.position, src, 12);
                std::memcpy(v.uv, src + 12, 8);
                std::memcpy(v.color, src + 20, 4);
                std::memcpy(v.light, src + 24, 4);
                dst[i] = v;
            }
        } else if (stride == 20) {
            for (int i = 0; i < count; ++i) {
                const uint8_t *src = data + size_t(i) * 20;
                Vertex v{};
                std::memcpy(v.position, src, 12);
                std::memcpy(v.uv, src + 12, 8);
                dst[i] = v;
            }
        } else if (stride == 16) {
            for (int i = 0; i < count; ++i) {
                const uint8_t *src = data + size_t(i) * 16;
                Vertex v{};
                std::memcpy(v.position, src, 12);
                std::memcpy(v.color, src + 12, 4);
                dst[i] = v;
            }
        } else { // stride == 12
            for (int i = 0; i < count; ++i) {
                const uint8_t *src = data + size_t(i) * 12;
                Vertex v{};
                std::memcpy(v.position, src, 12);
                dst[i] = v;
            }
        }
    };
    if (entityReady && !skyPass()) {
        loadState();
        bool hasTex0 = (cachedData.flags[0] & 1) != 0;
        if (!cachedKey.program && !(cachedData.flags[0] & 128) && (!hasTex0 || sourceMaterial != INVALID_MATERIAL)) {
            if (frame->passCount + 1 > MAX_PASS_GLOBALS ||
                frame->instanceCount + 1 > MAX_INSTANCES ||
                frame->lightCount + 1 > MAX_LIGHT_SETS ||
                frame->texMatCount + 1 > MAX_TEX_MATRICES ||
                frame->multiUsed + 1 > frame->multi.size()) {
                flushEntityBatch();
                flush(true);
            }
            size_t bytes = size_t(count) * sizeof(Vertex);
            size_t offset = reserve(bytes, sizeof(Vertex));
            unpackVertices(reinterpret_cast<Vertex *>(frame->stream.data + offset));
            if (drawEntity(frame->stream.handle, uint32_t(offset / sizeof(Vertex)), uint32_t(count),
                           GL_QUADS, hasColor, hasLight, false, false, nullptr))
                return true;
        }
    }
    Mesh mesh;
    mesh.mode = GL_QUADS;
    mesh.color = hasColor;
    mesh.light = hasLight;
    if (stride == 24 || stride == 28) {
        mesh.raw = data;
        mesh.length = uint32_t(stride * count);
    } else {
        (void)hasUv;
        mesh.vertices.resize(size_t(count));
        unpackVertices(mesh.vertices.data());
    }
    bind(mesh, false, VK_NULL_HANDLE, 0);
    issue(uint32_t(count / 4 * 6));
    return true;
}

void Renderer::arrays(GLenum mode, int first, int count) {
    if (!count) return;
    require(first >= 0 && first <= (1 << 24) && count > 0 && count < (1 << 20), "Bad client array range");
    require(glIsEnabled(GL_VERTEX_ARRAY), "Draw without position array");
    Mesh mesh;
    mesh.mode = mode;
    Source source(&glBufferReadbacks);
    GLint size{};
    glGetIntegerv(GL_VERTEX_ARRAY_SIZE, &size);
    require(size == 3, "Unsupported position dimension");
    Attribute color{}, normal{}, uv{}, light{};
    mesh.color = glIsEnabled(GL_COLOR_ARRAY);
    if (mesh.color) color = source.get(GL_COLOR_ARRAY_POINTER, GL_COLOR_ARRAY_STRIDE, GL_COLOR_ARRAY_TYPE,
                                       GL_COLOR_ARRAY_BUFFER_BINDING, first, count, GL_UNSIGNED_BYTE, 4);
    mesh.normal = glIsEnabled(GL_NORMAL_ARRAY);
    if (mesh.normal) normal = source.get(GL_NORMAL_ARRAY_POINTER, GL_NORMAL_ARRAY_STRIDE, GL_NORMAL_ARRAY_TYPE,
                                         GL_NORMAL_ARRAY_BUFFER_BINDING, first, count, GL_BYTE, 3);
    GLint saved = 0;
    glGetIntegerv(GL_CLIENT_ACTIVE_TEXTURE, &saved);
    glClientActiveTexture(GL_TEXTURE0);
    if (glIsEnabled(GL_TEXTURE_COORD_ARRAY))
        uv = source.get(GL_TEXTURE_COORD_ARRAY_POINTER, GL_TEXTURE_COORD_ARRAY_STRIDE, GL_TEXTURE_COORD_ARRAY_TYPE,
                        GL_TEXTURE_COORD_ARRAY_BUFFER_BINDING, first, count, GL_FLOAT, 8);
    glClientActiveTexture(GL_TEXTURE1);
    mesh.light = glIsEnabled(GL_TEXTURE_COORD_ARRAY);
    if (mesh.light)
        light = source.get(GL_TEXTURE_COORD_ARRAY_POINTER, GL_TEXTURE_COORD_ARRAY_STRIDE, GL_TEXTURE_COORD_ARRAY_TYPE,
                           GL_TEXTURE_COORD_ARRAY_BUFFER_BINDING, first, count, GL_SHORT, 4);
    glClientActiveTexture(saved);
    // The horizon and stars are immutable position-only VBOs. Reading back
    // every vertex on every frame would serialize OpenGL and Vulkan.
    GLint key = 0;
    if (!first && !compiling && !mesh.color && !mesh.normal && !mesh.light && !uv.base && mode == GL_QUADS) {
        void *pointer{};
        GLint stride{}, type{};
        glGetIntegerv(GL_VERTEX_ARRAY_BUFFER_BINDING, &key);
        glGetIntegerv(GL_VERTEX_ARRAY_STRIDE, &stride);
        glGetIntegerv(GL_VERTEX_ARRAY_TYPE, &type);
        glGetPointerv(GL_VERTEX_ARRAY_POINTER, &pointer);
        if (pointer || (stride != 12 && stride != 0) || type != GL_FLOAT) key = 0;
        auto it = staticMeshes.find(key);
        if (it != staticMeshes.end()) {
            if (it->second.vertices.size() == size_t(count)) {
                draw(it->second);
                return;
            }
            forgetBuffer(key);
        }
    }
    Attribute position = source.get(GL_VERTEX_ARRAY_POINTER, GL_VERTEX_ARRAY_STRIDE, GL_VERTEX_ARRAY_TYPE,
                                    GL_VERTEX_ARRAY_BUFFER_BINDING, first, count, GL_FLOAT, 12);
    mesh.vertices.resize(count);
    for (int i = 0; i < count; ++i) {
        Vertex &v = mesh.vertices[i];
        std::memcpy(v.position, position.base + size_t(i) * position.stride, 12);
        if (uv.base) std::memcpy(v.uv, uv.base + size_t(i) * uv.stride, 8);
        if (color.base) std::memcpy(v.color, color.base + size_t(i) * color.stride, 4);
        if (light.base) std::memcpy(v.light, light.base + size_t(i) * light.stride, 4);
        if (normal.base) std::memcpy(v.normal, normal.base + size_t(i) * normal.stride, 3);
    }
    if (mode == GL_LINE_LOOP) mesh.vertices.push_back(mesh.vertices[0]);
    if (key) {
        auto &cached = staticMeshes[key];
        cached = std::move(mesh);
        cached.slice = uploadMeshSlice(cached.vertices.data(), uint32_t(cached.vertices.size()));
        draw(cached);
    } else dispatch(std::move(mesh));
}

void Renderer::immediate(GLenum mode, const uint8_t *data, int count, bool colored) {
    Mesh mesh;
    mesh.mode = mode;
    mesh.color = colored;
    mesh.vertices.resize(count);
    for (int i = 0; i < count; ++i) {
        // A strip draws 0,1,2 then 2,1,3. Remap to the shared index
        // buffer's 0,1,3 then 3,1,2 for the concatenated font strips.
        auto &v = mesh.vertices[mode == GL_QUADS && (i & 2) ? i ^ 1 : i];
        static_assert(offsetof(Vertex, light) == 24);
        std::memcpy(&v, data, 24);
        data += 24;
    }
    dispatch(std::move(mesh));
}

void Renderer::listBegin(int id) {
    require(!compiling && id != 0, "Invalid display list");
    releaseList(id);
    lists[id].clear();
    compiling = id;
}

void Renderer::forgetBuffer(int id) {
    if (staticMeshes.empty()) return;
    if (!id) glGetIntegerv(GL_ARRAY_BUFFER_BINDING, &id);
    auto it = staticMeshes.find(id);
    if (it == staticMeshes.end()) return;
    flushEntityBatch();
    retireMeshSlice(it->second.slice);
    staticMeshes.erase(it);
}

void Renderer::listEnd() {
    if (!compiling) return;
    auto &meshes = lists[compiling];
    for (auto &mesh : meshes) {
        mesh.generation = ++generation;
        if (!mesh.vertices.empty())
            mesh.slice = uploadMeshSlice(mesh.vertices.data(), uint32_t(mesh.vertices.size()));
    }
    if (meshes.size() == 1 && !meshes[0].vertices.empty())
        cachedList(compiling) = {compiling, &meshes[0]};
    compiling = 0;
}

void Renderer::releaseList(int id) {
    auto it = lists.find(id);
    if (it == lists.end()) return;
    flushEntityBatch();
    for (const auto &mesh : it->second) {
        if (mesh.label.bright && mesh.label.slice.valid()) {
            retireMeshSlice(mesh.label.slice);
            ++labelReleases;
        }
        retireMeshSlice(mesh.slice);
    }
    if (cachedList(id).id == id) cachedList(id) = {};
    lists.erase(it);
}

void Renderer::listDelete(int id, int count) {
    for (int i = 0; i < count; i++) releaseList(id + i);
}

void Renderer::pose(int id, float x, float y, float z, float pitch, float yaw, float roll) {
    if (shadowLive()) {
        int32_t stamp = shadowInt(shadow::MODEL_VIEW_STAMP);
        if (!parentKnown || parentStamp != stamp) {
            readModelView(parentModel);
            parentStamp = stamp;
            parentKnown = true;
        }
    } else if (!parentKnown) {
        glGetFloatv(GL_MODELVIEW_MATRIX, parentModel);
        parentKnown = true;
    }
    float m[16];
    std::memcpy(m, parentModel, sizeof(m));
    // Post-multiply the parent matrix by translation, then Z, Y and X.
    // Keep the game's float conversion from radians to GL degrees.
    for (int i = 0; i < 4; ++i)
        m[12+i] += m[i]*x + m[4+i]*y + m[8+i]*z;
    auto rotate = [&m](int a, int b, float angle) {
        if (angle == 0) return;
        float radians = angle * 57.295776f * .017453292519943295f;
        float c = std::cos(radians), s = std::sin(radians);
        for (int i = 0; i < 4; ++i) {
            float first = m[a+i], second = m[b+i];
            m[a+i] = first*c + second*s;
            m[b+i] = second*c - first*s;
        }
    };
    rotate(0, 4, roll);
    rotate(8, 0, yaw);
    rotate(4, 8, pitch);
    auto &entry = cachedList(id);
    if (entry.mesh && entry.id == id) {
        draw(*entry.mesh, m);
        return;
    }
    listPlay(id, m);
}

void Renderer::listPlay(int id, const float *model) {
    auto &entry = cachedList(id);
    if (entry.mesh && entry.id == id) {
        draw(*entry.mesh, model);
        return;
    }
    auto found = lists.find(id);
    if (found == lists.end()) return;
    for (auto &mesh : found->second) draw(mesh, model);
}

// A stock nameplate consists of an untextured rectangle, dim text, then
// depth-tested bright text. Combine into one MeshPool slice and replay
// on the unified entity pipeline with only a dynamic depth toggle.
bool Renderer::replayPlate(int dim, int bright, int texture, int half, int y) {
    if (!entityReady || program || target || skyPass() || half < 0 || half > 8192 || (y != 0 && y != -10))
        return false;
    auto a = lists.find(dim), b = lists.find(bright);
    auto tex = textures.find(texture);
    if (a == lists.end() || b == lists.end() || tex == textures.end() || tex->second.mode < 0 ||
            a->second.size() != 1 || b->second.size() != 1) return false;
    auto &back = a->second[0];
    const auto &front = b->second[0];
    auto glyphs = [](const Mesh &m) {
        return m.generation && m.mode == GL_QUADS && m.color && !m.light && !m.normal &&
                !m.vertices.empty() && m.vertices.size() % 4 == 0;
    };
    size_t first = 4 + back.vertices.size();
    size_t total = first + front.vertices.size();
    if (!glyphs(back) || !glyphs(front) || total > 65536) return false;

    begin();
    loadState();
    if ((cachedData.flags[0] & (1 | 16 | 128)) || !cachedData.flags[1] || cachedDyn.depthTest) return false;
    uint32_t mat = resolveMaterial(texture);
    if (mat == INVALID_MATERIAL) return false;

    auto &label = back.label;
    if (!label.bright) {
        std::vector<Vertex> combined(total);
        for (int i = 0; i < 4; ++i) {
            combined[i].color[3] = 63;
            combined[i].position[0] = float(i < 2 ? -half - 1 : half + 1);
            combined[i].position[1] = float(y + (i == 0 || i == 3 ? -1 : 8));
            // Sentinel normal.w = 1.0 identifies the untextured backdrop quad
            // independently of the slice's firstVertex offset in MeshPool.
            combined[i].normal[3] = 127;
        }
        std::memcpy(combined.data() + 4, back.vertices.data(), back.vertices.size() * sizeof(Vertex));
        std::memcpy(combined.data() + first, front.vertices.data(), front.vertices.size() * sizeof(Vertex));
        MeshSlice slice = uploadMeshSlice(combined.data(), uint32_t(total));
        if (!slice.valid()) return false;
        label = {front.generation, half, y, slice};
        ++labelBuilds;
        if (!validState) {
            loadState();
            if ((cachedData.flags[0] & (1 | 16 | 128)) || !cachedData.flags[1] || cachedDyn.depthTest)
                return false;
            mat = resolveMaterial(texture);
            if (mat == INVALID_MATERIAL) return false;
        }
    } else if (label.bright != front.generation || label.half != half || label.y != y) {
        return false;
    } else {
        ++labelHits;
    }

    if (!(knownParameters & Depth)) {
        GLint depth = GL_LEQUAL;
        if (inRing) depth = ringState.depthFunc;
        else if (shadowLive()) depth = shadowInt(shadow::DEPTH_FUNC);
        else glGetIntegerv(GL_DEPTH_FUNC, &depth);
        fixedDyn.depthOp = uint8_t(depth - GL_NEVER);
    }

    float model[16];
    readModelView(model);

    const int32_t savedFlags0 = cachedData.flags[0];
    const GLuint savedSource0 = sourceID[0];
    const uint32_t savedMat = sourceMaterial;
    const VkDescriptorSet savedSet0 = cachedSets[0];
    const DynamicState savedDyn = cachedDyn;
    auto restoreRing = [&] {
        if (inRing) {
            cachedData.flags[0] = savedFlags0;
            sourceID[0] = savedSource0;
            sourceMaterial = savedMat;
            cachedSets[0] = savedSet0;
            cachedDyn = savedDyn;
            ringBatchValid = false;
            ringTemplateValid = false;
        }
    };

    cachedData.flags[0] |= 1;
    sourceID[0] = texture;
    sourceMaterial = mat;
    cachedSets[0] = VK_NULL_HANDLE;

    // Draw 1: backdrop box + dim text (depthTest = 0, depthWrite = 0, isLabelPlate = true).
    if (!drawEntity(meshPool.buffer.handle, label.slice.firstVertex, uint32_t(first),
                    GL_QUADS, true, false, false, true, model)) {
        restoreRing();
        return false;
    }

    // Draw 2: bright text (dynamic depth toggle only — 0 pipeline switches, 0 descriptor binds).
    cachedDyn.depthTest = cachedDyn.depthWrite = 1;
    cachedDyn.depthOp = fixedDyn.depthOp;
    drawEntity(meshPool.buffer.handle, label.slice.firstVertex + uint32_t(first),
               uint32_t(front.vertices.size()), GL_QUADS, true, false, false, false, model);
    restoreRing();
    return true;
}

void Renderer::dispatch(Mesh mesh) {
    if (!compiling) {
        draw(mesh);
        return;
    }
    auto &parts = lists[compiling];
    // ModelRenderer records each face separately. Adjacent complete quads of
    // the same format can share a single draw without changing their order.
    if (!parts.empty() && mesh.mode == GL_QUADS && mesh.vertices.size() % 4 == 0) {
        auto &last = parts.back();
        if (last.mode == mesh.mode && last.color == mesh.color && last.normal == mesh.normal
                && last.light == mesh.light && last.vertices.size() % 4 == 0
                && last.vertices.size() + mesh.vertices.size() <= 65536) {
            last.vertices.insert(last.vertices.end(), mesh.vertices.begin(), mesh.vertices.end());
            return;
        }
    }
    parts.push_back(std::move(mesh));
}

// The stock sky is a prefix of unoccluded color-only draws. Preserve
// their order and blend operations, but let the depth buffer reject sky
// fragments that would have been overwritten by opaque world geometry.
void Renderer::sky(bool start, bool reuse) {
    if (start) {
        if (frame && !target && firstPass && firstDepth == 1.f && !pendingDepth && background.empty()) {
            deferred = &background;
            resetBindings();
            // Limit optional image storage to 128 MiB for both attachments.
            still.probe = reuse && !still.disabled && uint64_t(extent.width) * extent.height <= (1u << 24);
        }
    } else if (skyPass()) {
        deferred = nullptr;
        resetBindings();
    }
}

void Renderer::emitSky() {
    if (skyPass()) deferred = nullptr;
    if (background.empty()) return;
    if (deferred) resolveTerrain();
    for (const auto &draw : background) recorder.push(draw);
    background.clear();
    resetBindings();
}

// A depth write exactly on the far plane would be indistinguishable
// from untouched sky. Bound the maximum eye-space distance and require
// ample headroom for float roundoff before reordering a group of pages.
bool Renderer::insideFarPlane(const LayerGroup *groups, uint32_t count, const float *m) const {
    const float *p = cachedData.projection;
    if (p[2] || p[3] || p[6] || p[7] || p[11] != -1 || p[15] || p[10] > -1 ||
        m[3] || m[7] || m[11] || m[15] != 1) return false;
    for (uint32_t g = 0; g < count; ++g) {
        const Page &page = pages.at(groups[g].id);
        float origin[3];
        std::memcpy(origin, groups[g].data + 2, sizeof(origin));
        float z = m[14];
        for (int j = 0; j < 3; ++j) {
            const float a = m[4*j+2];
            z += a * (origin[j] + (a < 0 ? page.high[j] : page.low[j]));
        }
        const float w = std::max(1.f, -z);
        if (!((-p[10] - 1.f) * w + p[14] < -4.e-6f * w)) return false;
    }
    return true;
}

void Renderer::issue(uint32_t count, int base, bool indexed) {
    packet.cmd = frame->cmd;
    packet.layout = pipelineLayout;
    packet.count = count;
    packet.base = base;
    packet.indexed = indexed;
    if (deferred) deferred->push_back(packet);
    else recorder.push(packet);
    packet = {};
    draws++;
}

void Renderer::draw(const Mesh &mesh, const float *model) {
    if (mesh.vertices.empty()) return;
    begin();
    if (entityReady && !program && !skyPass()) {
        if (mesh.slice.valid()) {
            if (drawEntity(meshPool.buffer.handle, mesh.slice.firstVertex,
                           uint32_t(mesh.vertices.size()), mesh.mode,
                           mesh.color, mesh.light, mesh.normal, false, model))
                return;
        } else {
            loadState();
            bool hasTex0 = (cachedData.flags[0] & 1) != 0;
            size_t bytes = mesh.vertices.size() * sizeof(Vertex);
            uint32_t chunks = mesh.mode == GL_QUADS
                ? uint32_t((mesh.vertices.size() + 65535u) / 65536u) : 1u;
            if (!cachedKey.program && !(cachedData.flags[0] & 128) &&
                (!hasTex0 || sourceMaterial != INVALID_MATERIAL) &&
                bytes <= frame->stream.bytes) {
                if (frame->passCount + 1 > MAX_PASS_GLOBALS ||
                    frame->instanceCount + chunks > MAX_INSTANCES ||
                    frame->lightCount + 1 > MAX_LIGHT_SETS ||
                    frame->texMatCount + 1 > MAX_TEX_MATRICES ||
                    frame->multiUsed + chunks > frame->multi.size()) {
                    flushEntityBatch();
                    flush(true);
                }
                size_t offset = reserve(bytes, sizeof(Vertex));
                std::memcpy(frame->stream.data + offset, mesh.vertices.data(), bytes);
                if (drawEntity(frame->stream.handle, uint32_t(offset / sizeof(Vertex)),
                               uint32_t(mesh.vertices.size()), mesh.mode,
                               mesh.color, mesh.light, mesh.normal, false, model))
                    return;
            }
        }
    }
    VkBuffer vb = mesh.slice.valid() ? meshPool.buffer.handle : VK_NULL_HANDLE;
    VkDeviceSize off = mesh.slice.valid() ? VkDeviceSize(mesh.slice.firstVertex) * sizeof(Vertex) : 0;
    bind(mesh, false, vb, off, model);
    if (mesh.mode == GL_QUADS) {
        for (size_t i = 0; i < mesh.vertices.size(); i += 65536) {
            uint32_t quads = uint32_t(std::min(size_t(65536), mesh.vertices.size() - i) / 4);
            issue(quads * 6, int32_t(i));
        }
    } else {
        issue(uint32_t(mesh.vertices.size()), 0, false);
    }
}

bool Renderer::drawFallback(int id) {
    auto it = fallbackBuffers.find(id);
    if (it == fallbackBuffers.end()) return false;
    const FallbackBuffer fb = it->second;
    VkBuffer vb = fallbackSlabs.slab(fb.slab).handle.handle;
    uint32_t firstVertex = fb.offset / uint32_t(sizeof(Vertex));
    ++fallbackDraws;
    begin();
    if (entityReady && !program && !skyPass()) {
        if (drawEntity(vb, firstVertex, fb.vertexCount, GL_QUADS, true, true, false, false, nullptr))
            return true;
    }
    Mesh shape;
    shape.mode = GL_QUADS;
    shape.color = shape.light = true;
    bind(shape, false, vb, fb.offset);
    for (uint32_t i = 0; i < fb.vertexCount; i += 65536u) {
        uint32_t q = std::min(65536u, fb.vertexCount - i) / 4u;
        if (q) issue(q * 6u, int32_t(i));
    }
    return true;
}

void Renderer::terrain(int id, const int32_t *ranges, int count) {
    if (!count) return;
    auto it = pages.find(id);
    require(it != pages.end(), "Terrain page missing from Vulkan");
    const Page &page = it->second;
    VkBuffer slabBuf = terrainSlabs.slab(page.slab).handle.handle;
    Mesh shape;
    shape.mode = GL_QUADS;
    shape.color = shape.light = true;
    begin();
    flushEntityBatch();
    bind(shape, true, slabBuf, page.offset);
    bool indirect = multiDraw && count > 1;
    size_t offset = indirect ? reserve(sizeof(VkDrawIndexedIndirectCommand) * count) : 0;
    auto *commands = reinterpret_cast<VkDrawIndexedIndirectCommand *>(frame->stream.data + offset);
    for (int i = 0; i < count; i++) {
        int first = ranges[2 * i], quads = ranges[2 * i + 1];
        require(first >= 0 && quads > 0 && quads <= 16384 &&
                (size_t(first) + quads) * terrainQuad() <= page.bytes, "Invalid indirect range");
        if (indirect) commands[i] = {uint32_t(quads * 6), 1, 0, first * 4, 0};
        else {
            issue(quads * 6, first * 4);
        }
    }
    if (indirect) {
        packet.indirect = frame->stream.handle;
        packet.indirectOffset = offset;
        issue(count);
    }
}

// An input group describes ranges on one page and the page origin relative
// to the camera. Base instance selects a translated matrix column. Vertex
// data stays in local coordinates, even near the world border.
// Opaque/cutout layers stably group pages by VRAM slab (in first-appearance
// order) so each slab is bound at most once; translucent layers preserve
// exact back-to-front draw order and rebind only when slab changes.
void Renderer::layer(const int32_t *stream, int words, bool ordered) {
    require(drawLayers, "Terrain layer draws unsupported");
    const int32_t *end = stream + words;
    layerParsed.clear();
    for (const int32_t *p = stream; p < end; ) {
        require(end - p >= 5 && p[1] > 0 && p[1] <= 1024, "Invalid page run");
        uint32_t ranges = uint32_t(p[1]);
        require(end - p >= 5 + 2 * int(ranges), "Short terrain command");
        auto it = pages.find(p[0]);
        require(it != pages.end(), "Missing page in terrain layer");
        layerParsed.push_back({p, p[0], ranges, it->second.slab});
        p += 5 + 2 * ranges;
    }
    if (layerParsed.empty()) return;

    if (!ordered && layerParsed.size() > 1) {
        layerSlabOrder.clear();
        for (const auto &g : layerParsed) {
            if (std::find(layerSlabOrder.begin(), layerSlabOrder.end(), g.slab) == layerSlabOrder.end())
                layerSlabOrder.push_back(g.slab);
        }
        if (layerSlabOrder.size() > 1 && layerSlabOrder.size() < layerParsed.size()) {
            layerGrouped.clear();
            layerGrouped.reserve(layerParsed.size());
            for (uint32_t s : layerSlabOrder) {
                for (const auto &g : layerParsed) {
                    if (g.slab == s) layerGrouped.push_back(g);
                }
            }
            layerParsed.swap(layerGrouped);
        }
    }

    uint32_t maximum = std::min(8192u, properties.limits.maxDrawIndirectCount);
    Mesh shape;
    shape.mode = GL_QUADS;
    shape.color = shape.light = true;
    begin();
    flushEntityBatch();
    float model[16];
    readModelView(model);

    size_t pos = 0;
    while (pos < layerParsed.size()) {
        const size_t chunkStart = pos;
        uint32_t groups = 0, count = 0;
        while (pos < layerParsed.size() && groups < PARTS) {
            if (count + layerParsed[pos].ranges > maximum) break;
            count += layerParsed[pos].ranges;
            ++groups;
            ++pos;
        }
        if (!background.empty()) {
            loadState();
            if (!insideFarPlane(layerParsed.data() + chunkStart, groups, model)) emitSky();
        }
        VkBuffer firstSlab = terrainSlabs.slab(layerParsed[chunkStart].slab).handle.handle;
        bind(shape, true, firstSlab, 0, model, count);
        if (!background.empty() && (deferred || still.probe))
            terrainKey(layerParsed.data() + chunkStart, groups, model);
        bool host = multiCommand && frame->multiUsed + count <= frame->multi.size();
        occlusion::View *view = nullptr;
        if (host && !target && !program && !skyPass() && fullView && cachedDyn.depthTest && !cachedDyn.depthBias &&
                cachedDyn.depthOp == VK_COMPARE_OP_LESS_OR_EQUAL && !cachedKey.blend && cachedDyn.depthWrite && cachedKey.mask == 15 &&
                (cachedDyn.cull == VK_CULL_MODE_BACK_BIT || cachedDyn.cull == VK_CULL_MODE_NONE) &&
                frame->viewCount < frame->views.size()) {
            view = &frame->views[frame->viewCount++];
            view->sweep = &sweep;
            view->serial = phase;
            view->width = int(extent.width);
            view->height = int(extent.height);
            view->back = cachedDyn.cull == VK_CULL_MODE_BACK_BIT;
            view->write = !cachedData.flags[1];
            view->snapshot = &occlusionSnapshot;
            view->worldSerial = worldSerial;
            std::memcpy(view->projection, cachedData.projection, sizeof(view->projection));
            std::memcpy(view->model, model, sizeof(view->model));
            if (view->write) {
                if (still.writes != seenStillWrites) {
                    stillSavedPhase = solidPhase;
                    seenStillWrites = still.writes;
                }
                solidPhase = phase;
                solidFrame = submitted;
                stillReadsAtSolid = still.reads;
            }
        } else ++phase;
        size_t offset = host ? 0 : reserve(size_t(count) * sizeof(VkDrawIndexedIndirectCommand));
        auto *commands = reinterpret_cast<VkDrawIndexedIndirectCommand *>(frame->stream.data + offset);
        auto *parts = frame->stream.data + packet.uniform + sizeof(Uniform);
        uint32_t cmdPos = 0;
        uint32_t runStart = 0;
        uint32_t runSlab = layerParsed[chunkStart].slab;
        auto flushIndirectRun = [&](uint32_t runEnd) {
            uint32_t runCount = runEnd - runStart;
            if (!runCount) return;
            VkBuffer slabBuf = terrainSlabs.slab(runSlab).handle.handle;
            if (slabBuf != boundBuffer || boundOffset != 0) {
                packet.vertex = slabBuf;
                packet.vertexOffset = 0;
                boundBuffer = slabBuf;
                boundOffset = 0;
            }
            packet.indirect = frame->stream.handle;
            packet.indirectOffset = offset + size_t(runStart) * sizeof(VkDrawIndexedIndirectCommand);
            issue(runCount);
        };
        for (uint32_t index = 0; index < groups; ++index) {
            const auto &g = layerParsed[chunkStart + index];
            const Page &page = pages.at(g.id);
            float origin[3], translation[4];
            std::memcpy(origin, g.data + 2, sizeof(origin));
            for (int i = 0; i < 4; ++i)
                translation[i] = model[i] * origin[0] + model[i + 4] * origin[1]
                        + model[i + 8] * origin[2] + model[i + 12];
            std::memcpy(parts + PART_BYTES * index + 16 * sizeof(float), translation, sizeof(translation));
            if (!host && g.slab != runSlab) {
                flushIndirectRun(cmdPos);
                runStart = cmdPos;
                runSlab = g.slab;
            }
            const int32_t *r = g.data + 5;
            for (uint32_t j = 0; j < g.ranges; ++j, r += 2) {
                int first = r[0], quads = r[1];
                require(first >= 0 && quads > 0 && quads <= 16384 &&
                        (size_t(first) + quads) * terrainQuad() <= page.bytes, "Invalid layer range");
                int32_t base = int32_t(page.offset / terrainStride()) + 4 * first;
                if (host) frame->multi[frame->multiUsed++] = {0, uint32_t(quads * 6), base};
                else commands[cmdPos++] = {uint32_t(quads * 6), 1, 0, base, index};
            }
            if (host) {
                VkBuffer slabBuf = terrainSlabs.slab(page.slab).handle.handle;
                if (slabBuf != boundBuffer || boundOffset != 0) {
                    packet.vertex = slabBuf;
                    packet.vertexOffset = 0;
                    boundBuffer = slabBuf;
                    boundOffset = 0;
                }
                packet.multi = multiCommand;
                packet.host = frame->multi.data() + (frame->multiUsed - g.ranges);
                if (view && frame->jobCount < frame->jobs.size() &&
                        std::abs(origin[0]) <= 1024 && std::abs(origin[1]) <= 1024 && std::abs(origin[2]) <= 1024) {
                    auto &job = frame->jobs[frame->jobCount++];
                    job.view = view;
                    job.data = &page.coverage;
                    job.firstVertex = int(page.offset / terrainStride());
                    std::memcpy(job.origin, origin, sizeof(origin));
                    packet.occlusion = &job;
                }
                issue(g.ranges, int(index));
            }
        }
        if (!host) flushIndirectRun(cmdPos);
    }
}

void Renderer::cullBoxes(const float *boxes, const uint8_t *flags, uint8_t *outVis, int count, const float *viewProj16) {
    const auto &snap = occlusionSnapshot.acquire();
    bool allowWalls = false;
    if (clipTerrain && !target && !program && solidFrame == submitted && snap.count > 0
            && snap.worldSerial == worldSerial) {
        if (snap.phase == solidPhase) {
            allowWalls = true;
        } else if (stillSavedPhase && snap.phase == stillSavedPhase && !still.saved.empty()
                && (deferred == &still.draws || still.reads != stillReadsAtSolid)
                && still.current == still.saved) {
            allowWalls = true;
        }
    }
    occlusion::cullBoxes(boxes, flags, outVis, count, viewProj16, &snap, allowWalls);
}
} // namespace terrain
