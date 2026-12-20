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
    std::unordered_map<GLuint, std::vector<uint8_t>> vbos;
    Source() { glGetIntegerv(GL_ARRAY_BUFFER_BINDING, &bound); }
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
        }
        auto relative = reinterpret_cast<uintptr_t>(p);
        require(relative <= storage.size() && offset + relative + size_t(count - 1) * stride + width <= storage.size(),
                "VBO range exceeds buffer");
        return {storage.data() + offset + relative, stride};
    }
};
}

bool Renderer::quads(const uint8_t *data, int stride, int count, int mask) {
    if (program || compiling || count < 4 || count > 65536 || (count % 4) ||
            (stride != 24 && stride != 28)) return false;
    changes(mask);
    Mesh mesh;
    mesh.mode = GL_QUADS;
    mesh.color = true;
    mesh.light = stride == 28;
    mesh.raw = data;
    mesh.length = uint32_t(stride * count);
    begin();
    finishParts();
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
    Source source;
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
        makeResident(cached);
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
void Renderer::makeResident(Mesh &mesh) {
    size_t bytes = mesh.vertices.size() * sizeof(Vertex);
    if (bytes < 4096 || bytes > (8u << 20)) return;
    begin();
    endPass();
    auto &dst = mesh.resident;
    dst = buffer(bytes, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, false);
    auto offset = reserve(bytes);
    std::memcpy(frame->stream.data + offset, mesh.vertices.data(), bytes);
    VkBufferCopy copy{offset, 0, bytes};
    vkCmdCopyBuffer(frame->cmd, frame->stream.handle, dst.handle, 1, &copy);
    barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_VERTEX_INPUT_BIT, VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT);
}
void Renderer::forgetBuffer(int id) {
    if (staticMeshes.empty()) return;
    if (!id) glGetIntegerv(GL_ARRAY_BUFFER_BINDING, &id);
    auto it = staticMeshes.find(id);
    if (it == staticMeshes.end()) return;
    if (it->second.resident.handle) {
        begin();
        frame->garbage.push_back([this, old = it->second.resident] { destroy(old); });
    }
    staticMeshes.erase(it);
}
bool Renderer::modelBox(const Mesh &mesh) {
    return mesh.mode == GL_QUADS && mesh.vertices.size() == PART_VERTICES &&
            mesh.generation && mesh.normal && !mesh.light && !mesh.color && !mesh.resident.handle;
}
void Renderer::listEnd() {
    if (!compiling) return;
    auto &meshes = lists[compiling];
    for (auto &mesh : meshes) {
        mesh.generation = ++generation;
        makeResident(mesh);
    }
    if (meshes.size() == 1 && modelBox(meshes[0])) box(compiling) = {compiling, &meshes[0]};
    compiling = 0;
}
void Renderer::releaseList(int id) {
    auto it = lists.find(id);
    if (it == lists.end()) return;
    finishParts();
    for (const auto &mesh : it->second) {
        if (mesh.label.bright) {
            // A different label can reuse this slot only after the last
            // draw referencing its old contents has reached its fence.
            begin();
            frame->garbage.push_back([this, slot = mesh.label.slot] {
                labelSlots[slot] = false;
                ++labelReleases;
            });
        }
        if (!mesh.resident.handle) continue;
        begin();
        frame->garbage.push_back([this, old = mesh.resident] { destroy(old); });
    }
    if (box(id).id == id) box(id) = {};
    lists.erase(it);
}
void Renderer::listDelete(int id, int count) {
    for (int i = 0; i < count; i++) releaseList(id + i);
}
void Renderer::pose(int id, float x, float y, float z, float pitch, float yaw, float roll) {
    if (!parentKnown) {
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
    auto &part = box(id);
    if (part.mesh && part.id == id) {
        // refreshObject consumes dirty flags even when it rejects a join.
        // Always let draw make that decision exactly once after a change
        // (for example, when moving from a hurt mob to its armor).
        if (partCount && partCount < PARTS && !program && validState && !dirty) {
            recordPart(m);
            partMeshes[partCount++] = part.mesh;
        } else {
            draw(*part.mesh, m);
        }
        return;
    }
    listPlay(id, m);
}

void Renderer::listPlay(int id, const float *model) {
    auto found = lists.find(id);
    if (found == lists.end()) return;
    for (auto &mesh : found->second) draw(mesh, model);
}
// A stock nameplate consists of an untextured rectangle, dim text, then
// depth-tested bright text. Preserve both glyph streams and the original
// primitive order. Only the dynamic depth state changes for the second draw.
bool Renderer::replayPlate(int dim, int bright, int texture, int half, int y) {
    if (program || target || noLabelBuffer || half < 0 || half > 8192 || (y != 0 && y != -10)) return false;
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
    if (!glyphs(back) || !glyphs(front) || first + front.vertices.size() > LABEL_BYTES / sizeof(Vertex))
        return false;
    begin();
    finishParts();
    loadState();
    if ((cachedData.flags[0] & (1 | 16 | 128)) || !cachedData.flags[1] || cachedDyn.depthTest) return false;
    auto &label = back.label;
    if (!label.bright) {
        if (!labelBuffer.handle) {
            try {
                labelBuffer = buffer(LABEL_BYTES * labelSlots.size(), VK_BUFFER_USAGE_VERTEX_BUFFER_BIT, true);
            } catch (const std::exception &) {
                noLabelBuffer = true;
                return false;
            }
        }
        auto next = std::find(labelSlots.begin(), labelSlots.end(), false);
        if (next == labelSlots.end()) return false;
        *next = true;
        label = {front.generation, half, y, uint32_t(next - labelSlots.begin())};
        Vertex box[4]{};
        for (int i = 0; i < 4; ++i) {
            box[i].color[3] = 63;
            box[i].position[0] = float(i < 2 ? -half - 1 : half + 1);
            box[i].position[1] = float(y + (i == 0 || i == 3 ? -1 : 8));
        }
        auto *dst = labelBuffer.data + label.slot * LABEL_BYTES;
        std::memcpy(dst, box, sizeof(box));
        std::memcpy(dst + sizeof(box), back.vertices.data(), back.vertices.size() * sizeof(Vertex));
        std::memcpy(dst + first * sizeof(Vertex), front.vertices.data(), front.vertices.size() * sizeof(Vertex));
        ++labelBuilds;
    } else if (label.bright != front.generation || label.half != half || label.y != y) return false;
    else ++labelHits;

    if (!(knownParameters & Depth)) {
        GLint depth = GL_LEQUAL;
        glGetIntegerv(GL_DEPTH_FUNC, &depth);
        fixedDyn.depthOp = uint8_t(depth - GL_NEVER);
    }
    cachedData.flags[0] |= 1;
    cachedSets[0] = binding(texture, &sourceMaterial);
    bind(back, false, labelBuffer.handle, label.slot * LABEL_BYTES, false, nullptr, 0, true);
    issue(uint32_t(first / 4 * 6));

    ensureDepth();
    cachedDyn.depthTest = cachedDyn.depthWrite = 1;
    cachedDyn.depthOp = fixedDyn.depthOp;
    applyDynamic(cachedDyn);
    issue(uint32_t(front.vertices.size() / 4 * 6), int(first));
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
// Minecraft records a box as six four-vertex faces. Keep them in submission
// order and give each group of 24 vertices its original model-view matrix.
// No delayed GL state reads: bind captures all other state on the first part.
void Renderer::recordPart(const float *model) {
    auto *out = reinterpret_cast<float *>(frame->stream.data + partData + partCount * PART_BYTES);
    if (model) std::memcpy(out, model, 16 * sizeof(float));
    else glGetFloatv(GL_MODELVIEW_MATRIX, out);
    std::memcpy(out + 16, cachedData.color, 4 * sizeof(float));
    std::memcpy(out + 20, cachedData.constantLight, 4 * sizeof(float));
    // The table path requires light.z == 0. Restore that exact value
    // before transforming the lightmap coordinate in the vertex shader.
    if (sharedParts) out[22] = float(sourceMaterial - 1);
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
bool Renderer::insideFarPlane(const int32_t *cmd, const int32_t *end, const float *m) const {
    const float *p = cachedData.projection;
    if (p[2] || p[3] || p[6] || p[7] || p[11] != -1 || p[15] || p[10] > -1 ||
        m[3] || m[7] || m[11] || m[15] != 1) return false;
    for (; cmd < end; cmd += 5 + cmd[1] * 2) {
        const Page &page = pages.at(cmd[0]);
        float origin[3];
        std::memcpy(origin, cmd + 2, sizeof(origin));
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

void Renderer::finishParts() {
    if (!partCount) return;
    // Each display-list compilation gets a new generation. Compare the
    // entire ordered sequence on a hash hit, including optional layers.
    uint64_t hash = 0;
    for (unsigned i = 0; i < partCount; ++i)
        hash = (hash ^ partMeshes[i]->generation) * 0x9e3779b97f4a7c15ull;
    auto &entry = assemblies[hash >> 54];
    bool hit = entry.count == partCount;
    for (unsigned i = 0; hit && i < partCount; ++i) hit = entry.ids[i] == partMeshes[i]->generation;
    constexpr size_t bytes = PART_VERTICES * sizeof(Vertex);
    bool store = hit || (!entry.count && modelBytes + partCount * bytes <= modelCache.bytes);
    if (hit) {
        ++modelHits;
    } else {
        uint8_t *dst = frame->stream.data + partVertices;
        if (store) {
            entry.offset = modelBytes;
            entry.count = partCount;
            dst = modelCache.data + modelBytes;
            modelBytes += partCount * bytes;
            ++modelMisses;
        }
        for (unsigned i = 0; i < partCount; ++i) {
            if (store) entry.ids[i] = partMeshes[i]->generation;
            std::memcpy(dst + i * bytes, partMeshes[i]->vertices.data(), bytes);
        }
    }
    if (store) {
        packet.vertex = boundBuffer = modelCache.handle;
        packet.vertexOffset = boundOffset = entry.offset;
    }
    if (frame->cursor == partVertices + PARTS * bytes)
        frame->cursor = store ? partData + partCount * PART_BYTES : partVertices + partCount * bytes;
    issue(partCount * 36);
    partCount = 0;
}

void Renderer::draw(const Mesh &mesh, const float *model) {
    if (mesh.vertices.empty()) return;
    begin();
    bool batch = modelBox(mesh) && !program;
    if (partCount && batch && partCount < PARTS && refreshObject()) {
        recordPart(model);
        partMeshes[partCount++] = &mesh;
        return;
    }
    finishParts();
    bind(mesh, false, mesh.resident.handle, 0, batch, model);
    if (batch) {
        partMeshes[0] = &mesh;
        partCount = 1;
        return;
    }
    if (mesh.mode == GL_QUADS) {
        for (size_t i = 0; i < mesh.vertices.size(); i += 65536) {
            uint32_t quads = uint32_t(std::min(size_t(65536), mesh.vertices.size() - i) / 4);
            issue(quads * 6, int32_t(i));
        }
    } else {
        issue(uint32_t(mesh.vertices.size()), 0, false);
    }
}

void Renderer::terrain(int id, const int32_t *ranges, int count) {
    if (!count) return;
    auto it = pages.find(id);
    require(it != pages.end(), "Terrain page missing from Vulkan");
    const Page &page = it->second;
    Mesh shape;
    shape.mode = GL_QUADS;
    shape.color = shape.light = true;
    begin();
    finishParts();
    bind(shape, true, terrainHeap.handle, page.offset);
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
void Renderer::layer(const int32_t *stream, int words) {
    require(drawLayers, "Terrain layer draws unsupported");
    const int32_t *end = stream + words;
    uint32_t maximum = std::min(8192u, properties.limits.maxDrawIndirectCount);
    Mesh shape;
    shape.mode = GL_QUADS;
    shape.color = shape.light = true;
    begin();
    finishParts();
    float model[16];
    glGetFloatv(GL_MODELVIEW_MATRIX, model);
    while (stream < end) {
        const int32_t *start = stream;
        uint32_t groups = 0, count = 0;
        while (stream < end && groups < PARTS) {
            require(end - stream >= 5 && stream[1] > 0 && stream[1] <= 1024, "Invalid page run");
            uint32_t ranges = stream[1];
            require(end - stream >= 5 + 2 * ranges, "Short terrain command");
            if (count + ranges > maximum) break;
            stream += 5 + 2 * ranges;
            count += ranges;
            ++groups;
        }
        if (!background.empty()) {
            loadState();
            if (!insideFarPlane(start, stream, model)) emitSky();
        }
        bind(shape, true, terrainHeap.handle, 0, false, model, count);
        if (!background.empty() && (deferred || still.probe)) terrainKey(start, stream, model);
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
            std::memcpy(view->projection, cachedData.projection, sizeof(view->projection));
            std::memcpy(view->model, model, sizeof(view->model));
        } else ++phase;
        size_t offset = host ? 0 : reserve(size_t(count) * sizeof(VkDrawIndexedIndirectCommand));
        auto *commands = reinterpret_cast<VkDrawIndexedIndirectCommand *>(frame->stream.data + offset);
        auto *parts = frame->stream.data + packet.uniform + sizeof(Uniform);
        for (uint32_t index = 0; index < groups; ++index) {
            auto it = pages.find(start[0]);
            require(it != pages.end(), "Missing page in terrain layer");
            const Page &page = it->second;
            int ranges = start[1];
            float origin[3], translation[4];
            std::memcpy(origin, start + 2, sizeof(origin));
            for (int i = 0; i < 4; ++i)
                translation[i] = model[i] * origin[0] + model[i + 4] * origin[1]
                        + model[i + 8] * origin[2] + model[i + 12];
            std::memcpy(parts + PART_BYTES * index + 16 * sizeof(float), translation, sizeof(translation));
            start += 5;
            for (int j = 0; j < ranges; ++j, start += 2) {
                int first = start[0], quads = start[1];
                require(first >= 0 && quads > 0 && quads <= 16384 &&
                        (size_t(first) + quads) * terrainQuad() <= page.bytes, "Invalid layer range");
                int32_t base = int32_t(page.offset / terrainStride()) + 4 * first;
                if (host) frame->multi[frame->multiUsed++] = {0, uint32_t(quads * 6), base};
                else *commands++ = {uint32_t(quads * 6), 1, 0, base, index};
            }
            if (host) {
                packet.multi = multiCommand;
                packet.host = frame->multi.data() + (frame->multiUsed - ranges);
                if (view && frame->jobCount < frame->jobs.size() &&
                        std::abs(origin[0]) <= 1024 && std::abs(origin[1]) <= 1024 && std::abs(origin[2]) <= 1024) {
                    auto &job = frame->jobs[frame->jobCount++];
                    job.view = view;
                    job.data = &page.coverage;
                    job.firstVertex = int(page.offset / terrainStride());
                    std::memcpy(job.origin, origin, sizeof(origin));
                    packet.occlusion = &job;
                }
                issue(uint32_t(ranges), int(index));
            }
        }
        if (!host) {
            packet.indirect = frame->stream.handle;
            packet.indirectOffset = offset;
            issue(count);
        }
    }
}
} // namespace terrain
