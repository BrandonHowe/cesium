#include "backend.hpp"
#include <cstdio>

namespace terrain {
namespace {
constexpr auto sampled = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
constexpr auto writing = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
constexpr auto imageFlags = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
constexpr VkDeviceSize MESH_POOL_INITIAL = 16u << 20; // 16 MiB (524,288 vertices)
constexpr VkDeviceSize MESH_POOL_MAX     = 256u << 20; // 256 MiB max
}

void Renderer::MeshPool::release(uint32_t first, uint32_t count) {
    if (!count) return;
    used -= count;
    ++frees;
    auto next = freeBlocks.lower_bound(first);
    // Coalesce with following block.
    if (next != freeBlocks.end() && first + count == next->first) {
        count += next->second;
        next = freeBlocks.erase(next);
    }
    // Coalesce with preceding block.
    if (next != freeBlocks.begin()) {
        auto prev = std::prev(next);
        if (prev->first + prev->second == first) {
            prev->second += count;
            return;
        }
    }
    freeBlocks.emplace(first, count);
}

void Renderer::initMeshPool() {
    meshPool = {};
    try {
        meshPool.buffer = buffer(MESH_POOL_INITIAL,
                VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                false);
        meshPool.capacity = uint32_t(MESH_POOL_INITIAL / sizeof(Vertex));
        meshPool.freeBlocks.emplace(0u, meshPool.capacity);
    } catch (const DeviceMemoryError &) {
        meshPool.growthFailed = true;
        std::fprintf(stderr, "[TerrainVK] initial MeshPool allocation failed\n");
    }
}

MeshSlice Renderer::allocMeshSlice(uint32_t vertexCount) {
    if (!vertexCount || !meshPool.buffer.handle) return {};
    uint32_t alloc = (vertexCount + 3u) & ~3u;
    if (alloc > (8u << 20) / sizeof(Vertex)) return {};

    auto findBlock = [&]() -> MeshSlice {
        for (auto it = meshPool.freeBlocks.begin(); it != meshPool.freeBlocks.end(); ++it) {
            if (it->second < alloc) continue;
            uint32_t first = it->first;
            uint32_t rem = it->second - alloc;
            meshPool.freeBlocks.erase(it);
            if (rem) meshPool.freeBlocks.emplace(first + alloc, rem);
            meshPool.used += alloc;
            meshPool.highWater = std::max(meshPool.highWater, first + alloc);
            ++meshPool.allocs;
            return {first, alloc, vertexCount};
        }
        return {};
    };

    if (MeshSlice hit = findBlock(); hit.valid()) return hit;
    if (meshPool.growthFailed) return {};

    // Grow meshPool (preserving all existing offsets so handles stay valid).
    uint32_t maxVerts = uint32_t(MESH_POOL_MAX / sizeof(Vertex));
    uint32_t newCap = meshPool.capacity;
    uint32_t tailFree = 0;
    if (!meshPool.freeBlocks.empty()) {
        auto last = std::prev(meshPool.freeBlocks.end());
        if (last->first + last->second == meshPool.capacity) tailFree = last->second;
    }
    while (newCap < maxVerts && (newCap - meshPool.capacity + tailFree) < alloc) {
        newCap = std::min(maxVerts, newCap * 2u);
    }
    if ((newCap - meshPool.capacity + tailFree) < alloc) {
        meshPool.growthFailed = true;
        return {};
    }

    flushMeshCopies();
    Buffer old = meshPool.buffer;
    Buffer grown{};
    try {
        grown = buffer(VkDeviceSize(newCap) * sizeof(Vertex),
                VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                false);
    } catch (const DeviceMemoryError &) {
        meshPool.growthFailed = true;
        std::fprintf(stderr, "[TerrainVK] MeshPool growth failed at %u vertices\n", newCap);
        return {};
    }

    if (meshPool.highWater > 0) {
        VkBufferCopy copy{0, 0, VkDeviceSize(meshPool.highWater) * sizeof(Vertex)};
        barrier(VK_PIPELINE_STAGE_VERTEX_INPUT_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
        vkCmdCopyBuffer(frame->cmd, old.handle, grown.handle, 1, &copy);
        barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_VERTEX_INPUT_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
    }
    frame->garbage.push_back([this, old] { destroy(old); });
    if (boundBuffer == old.handle) {
        boundBuffer = VK_NULL_HANDLE;
        boundOffset = 0;
    }

    uint32_t oldCap = meshPool.capacity;
    uint32_t added = newCap - oldCap;
    if (!meshPool.freeBlocks.empty()) {
        auto last = std::prev(meshPool.freeBlocks.end());
        if (last->first + last->second == oldCap) {
            last->second += added;
        } else {
            meshPool.freeBlocks.emplace(oldCap, added);
        }
    } else {
        meshPool.freeBlocks.emplace(oldCap, added);
    }
    meshPool.buffer = grown;
    meshPool.capacity = newCap;
    ++meshPool.resizes;
    return findBlock();
}

MeshSlice Renderer::uploadMeshSlice(const Vertex *data, uint32_t count) {
    if (!count || !meshPool.buffer.handle) return {};
    begin();
    endPass();
    MeshSlice slice = allocMeshSlice(count);
    if (!slice.valid()) return {};
    size_t bytes = size_t(count) * sizeof(Vertex);
    size_t srcOffset = reserve(bytes, 16);
    std::memcpy(frame->stream.data + srcOffset, data, bytes);
    pendingMeshCopies.push_back({srcOffset, VkDeviceSize(slice.firstVertex) * sizeof(Vertex), bytes});
    if (pendingMeshCopies.size() >= 256) flushMeshCopies();
    return slice;
}

void Renderer::retireMeshSlice(MeshSlice slice) {
    if (!slice.valid()) return;
    begin();
    frame->garbage.push_back([this, first = slice.firstVertex, count = slice.allocVertices] {
        meshPool.release(first, count);
    });
}

void Renderer::flushMeshCopies() {
    if (pendingMeshCopies.empty()) return;
    barrier(VK_PIPELINE_STAGE_VERTEX_INPUT_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
    vkCmdCopyBuffer(frame->cmd, frame->stream.handle, meshPool.buffer.handle,
                    uint32_t(pendingMeshCopies.size()), pendingMeshCopies.data());
    barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_VERTEX_INPUT_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT | VK_ACCESS_TRANSFER_READ_BIT);
    pendingMeshCopies.clear();
}

// Texture resources can be installed by Forge before the Vulkan device exists.
// Import each legacy texture lazily, including its mip chain, then stream only
// changed rectangles for animated sprites and dynamic lightmaps.
Image &Renderer::texture(GLuint id) {
    if (id && id == primary) return snapshot();
    auto saved = targets.find(id);
    if (saved != targets.end()) return target != &saved->second ? saved->second.color : texture(0);
    auto it = textures.find(id);
    if (it != textures.end()) return it->second.image;
    pendingTextures.erase(id);
    if (id) ++glTexReadbacks;
    begin();
    endPass();
    ScopedBindTex2D bind(id);
    GLint w = 1, h = 1, top = 0;
    if (id) {
        glGetTexLevelParameteriv(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH, &w);
        glGetTexLevelParameteriv(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT, &h);
        if (w <= 0 || h <= 0) return texture(0);
        glGetTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, &top);
    }
    int levels = 1;
    while (levels <= top && (w >> (levels - 1) > 1 || h >> (levels - 1) > 1)) {
        GLint lw = 0, lh = 0;
        glGetTexLevelParameteriv(GL_TEXTURE_2D, levels, GL_TEXTURE_WIDTH, &lw);
        glGetTexLevelParameteriv(GL_TEXTURE_2D, levels, GL_TEXTURE_HEIGHT, &lh);
        if (lw != std::max(w >> levels, 1) || lh != std::max(h >> levels, 1)) break;
        levels++;
    }
    textures[id].writeID = ++atlasSerial;
    auto &img = textures[id].image;
    img = image(w, h, levels, VK_FORMAT_R8G8B8A8_UNORM, imageFlags);
    transition(img.handle, VK_IMAGE_LAYOUT_UNDEFINED, writing, levels);
    GLint pack = 4, length = 0, pixels = 0, rows = 0, packBuffer = 0;
    glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &packBuffer);
    require(!packBuffer, "Unsupported texture pack buffer");
    glGetIntegerv(GL_PACK_ALIGNMENT, &pack);
    glGetIntegerv(GL_PACK_ROW_LENGTH, &length);
    glGetIntegerv(GL_PACK_SKIP_PIXELS, &pixels);
    glGetIntegerv(GL_PACK_SKIP_ROWS, &rows);
    glPixelStorei(GL_PACK_ALIGNMENT, 1);
    glPixelStorei(GL_PACK_ROW_LENGTH, 0);
    glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
    glPixelStorei(GL_PACK_SKIP_ROWS, 0);
    for (int level = 0; level < levels; level++) {
        int lw = std::max(w >> level, 1), lh = std::max(h >> level, 1);
        size_t bytes = size_t(lw) * lh * 4;
        Buffer staging = frame->stream;
        size_t offset = 0;
        if (bytes > staging.bytes) {
            staging = buffer(bytes, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true);
            frame->garbage.push_back([this, staging] { destroy(staging); });
        } else offset = reserve(bytes);
        if (id) glGetTexImage(GL_TEXTURE_2D, level, GL_RGBA, GL_UNSIGNED_BYTE, staging.data + offset);
        else std::memset(staging.data + offset, 255, 4);
        VkBufferImageCopy copy{};
        copy.bufferOffset = offset;
        copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, uint32_t(level), 0, 1};
        copy.imageExtent = {uint32_t(lw), uint32_t(lh), 1};
        vkCmdCopyBufferToImage(frame->cmd, staging.handle, img.handle, writing, 1, &copy);
    }
    glPixelStorei(GL_PACK_ALIGNMENT, pack);
    glPixelStorei(GL_PACK_ROW_LENGTH, length);
    glPixelStorei(GL_PACK_SKIP_PIXELS, pixels);
    glPixelStorei(GL_PACK_SKIP_ROWS, rows);
    transition(img.handle, writing, sampled, levels);
    return img;
}

void Renderer::forget(GLuint id) {
    forgetTarget(id);
    pendingTextures.erase(id);
    validState = false;
    auto it = textures.find(id);
    if (!id || it == textures.end()) return;
    begin();
    Image old = it->second.image;
    if (pendingImage == old.handle) flushCopies();
    retireMaterialView(old.view, false);
    frame->garbage.push_back([this, old] { destroy(old); });
    textures.erase(it);
}

void Renderer::texImage2D(GLuint id, int level, int internal, int width, int height, int border,
                          int format, int type, const uint8_t *data, size_t availableBytes) {
    if (!id) return;
    auto kind = texconv::classifyInternal(internal);
    if (level > 0) {
        auto pit = pendingTextures.find(id);
        if (pit != pendingTextures.end() && data == nullptr && border == 0 && kind == pit->second.internal) {
            GLint pbo = 0;
            glGetIntegerv(GL_PIXEL_UNPACK_BUFFER_BINDING, &pbo);
            uint32_t expW = std::max(pit->second.width >> level, 1u);
            uint32_t expH = std::max(pit->second.height >> level, 1u);
            if (pbo == 0 && uint32_t(level) == pit->second.levels && width == int(expW) && height == int(expH)) {
                pit->second.levels = uint32_t(level + 1);
                return;
            }
        }
        forget(id);
        return;
    }
    if (level < 0) {
        forget(id);
        return;
    }
    // level == 0: always retire any prior Vulkan texture/target/pending state.
    forget(id);
    if (border != 0 || width <= 0 || height <= 0 || kind == texconv::Internal::Unsupported || id == primary) return;
    uint32_t maxDim = properties.limits.maxImageDimension2D;
    if (uint32_t(width) > maxDim || uint32_t(height) > maxDim || size_t(width) * size_t(height) > (8u << 20)) return;

    GLint pbo = 0;
    glGetIntegerv(GL_PIXEL_UNPACK_BUFFER_BINDING, &pbo);
    if (pbo != 0) return;

    if (!data) {
        // Defer GPU allocation until the first subImage so unused FBO attachments
        // allocate nothing and multi-level allocateTextureImpl chains coalesce cleanly.
        pendingTextures[id] = {uint32_t(width), uint32_t(height), 1u, kind};
        return;
    }

    int bpp = texconv::bytesPerPixel(GLenum(format), GLenum(type));
    if (!bpp) return;
    GLint rowLen = 0, skipRows = 0, skipPixels = 0, swapBytes = 0, align = 4;
    glGetIntegerv(GL_UNPACK_ROW_LENGTH, &rowLen);
    glGetIntegerv(GL_UNPACK_SKIP_ROWS, &skipRows);
    glGetIntegerv(GL_UNPACK_SKIP_PIXELS, &skipPixels);
    glGetIntegerv(GL_UNPACK_SWAP_BYTES, &swapBytes);
    glGetIntegerv(GL_UNPACK_ALIGNMENT, &align);
    if (swapBytes != 0) return;
    size_t startBytes = 0, rowStride = 0, neededBytes = 0;
    if (!texconv::computeLayout(width, height, bpp, rowLen, skipRows, skipPixels, align,
                                startBytes, rowStride, neededBytes) ||
        availableBytes < neededBytes) {
        return;
    }

    begin();
    endPass();
    size_t bytes = size_t(width) * size_t(height) * 4;
    Buffer staging = frame->stream;
    size_t offset = 0;
    if (bytes > staging.bytes) {
        staging = buffer(bytes, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true);
        frame->garbage.push_back([this, staging] { destroy(staging); });
    } else {
        offset = reserve(bytes);
    }
    if (!texconv::convertToRGBA8(staging.data + offset, data, width, height, kind,
                                 GLenum(format), GLenum(type), rowLen, skipRows, skipPixels,
                                 align, availableBytes)) {
        return;
    }
    auto &tex = textures[id];
    tex.writeID = ++atlasSerial;
    tex.mode = -1;
    tex.internal = kind;
    tex.image = image(uint32_t(width), uint32_t(height), 1, VK_FORMAT_R8G8B8A8_UNORM, imageFlags);
    transition(tex.image.handle, VK_IMAGE_LAYOUT_UNDEFINED, writing, 1);
    VkBufferImageCopy copy{};
    copy.bufferOffset = offset;
    copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    copy.imageExtent = {uint32_t(width), uint32_t(height), 1};
    vkCmdCopyBufferToImage(frame->cmd, staging.handle, tex.image.handle, writing, 1, &copy);
    transition(tex.image.handle, writing, sampled, 1);
    ++directTexInits;
}

// A texture tick can update many sprites and all their mip levels. A single
// copy command can cover every disjoint rectangle on one image. Consecutive
// ticks and repeated writes to the same subresource must still be ordered.
void Renderer::flushCopies() {
    if (!pendingImage) return;
    transition(pendingImage, sampled, writing, pendingLevels);
    vkCmdCopyBufferToImage(frame->cmd, frame->stream.handle, pendingImage, writing,
                           uint32_t(pendingCopies.size()), pendingCopies.data());
    transition(pendingImage, writing, sampled, pendingLevels);
    pendingCopies.clear();
    pendingImage = VK_NULL_HANDLE;
}

void Renderer::subImage(GLuint id, int level, int x, int y, int w, int h, int format, int type, const uint32_t *data) {
    if (!id || !w || !h) return;
    auto it = textures.find(id);
    if (it == textures.end()) {
        auto pit = pendingTextures.find(id);
        if (pit == pendingTextures.end()) return;
        PendingTexture pending = pit->second;
        pendingTextures.erase(pit);
        if (id == primary || targets.count(id)) return;
        if (pending.internal != texconv::Internal::RGBA && pending.internal != texconv::Internal::RGB) return;
        uint32_t levels = pending.levels;
        if (levels > 1) {
            ScopedBindTex2D bind(id);
            GLint top = 0;
            glGetTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, &top);
            if (top < 0) top = 0;
            levels = std::min(levels, uint32_t(top) + 1u);
        }
        GLint pbo = 0, rowLen = 0, skipRows = 0, skipPixels = 0, swapBytes = 0, align = 4;
        glGetIntegerv(GL_PIXEL_UNPACK_BUFFER_BINDING, &pbo);
        glGetIntegerv(GL_UNPACK_ROW_LENGTH, &rowLen);
        glGetIntegerv(GL_UNPACK_SKIP_ROWS, &skipRows);
        glGetIntegerv(GL_UNPACK_SKIP_PIXELS, &skipPixels);
        glGetIntegerv(GL_UNPACK_SWAP_BYTES, &swapBytes);
        glGetIntegerv(GL_UNPACK_ALIGNMENT, &align);
        if (pbo != 0 || rowLen != 0 || skipRows != 0 || skipPixels != 0 || swapBytes != 0
                || (align > 4 && (w & 1) != 0)) {
            return;
        }
        if (level < 0 || uint32_t(level) >= levels || x < 0 || y < 0 ||
            x > std::max(int(pending.width) >> level, 1) - w ||
            y > std::max(int(pending.height) >> level, 1) - h ||
            (format != GL_RGBA && format != GL_BGRA) ||
            (type != GL_UNSIGNED_BYTE && type != GL_UNSIGNED_INT_8_8_8_8_REV) ||
            size_t(w) * size_t(h) > (8u << 20)) {
            return;
        }
        begin();
        endPass();
        bool fullSingleLevel = (levels == 1 && level == 0 && x == 0 && y == 0
                                && uint32_t(w) == pending.width && uint32_t(h) == pending.height);
        size_t bytes = size_t(w) * size_t(h) * 4;
        Buffer staging = frame->stream;
        size_t offset = 0;
        if (bytes > staging.bytes) {
            staging = buffer(bytes, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true);
            frame->garbage.push_back([this, staging] { destroy(staging); });
        } else {
            offset = reserve(bytes);
        }
        auto &tex = textures[id];
        tex.writeID = ++atlasSerial;
        tex.mode = -1;
        tex.internal = pending.internal;
        tex.image = image(pending.width, pending.height, levels, VK_FORMAT_R8G8B8A8_UNORM, imageFlags);
        ++directTexInits;

        auto *dst = reinterpret_cast<uint32_t *>(staging.data + offset);
        texconv::copyPixels32(dst, data, size_t(w) * size_t(h), GLenum(format),
                              tex.internal == texconv::Internal::RGB);

        transition(tex.image.handle, VK_IMAGE_LAYOUT_UNDEFINED, writing, int(levels));
        if (!fullSingleLevel) {
            VkClearColorValue zero{};
            VkImageSubresourceRange range{VK_IMAGE_ASPECT_COLOR_BIT, 0, levels, 0, 1};
            vkCmdClearColorImage(frame->cmd, tex.image.handle, writing, &zero, 1, &range);
            barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
        }
        VkBufferImageCopy copy{};
        copy.bufferOffset = offset;
        copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, uint32_t(level), 0, 1};
        copy.imageOffset = {x, y, 0};
        copy.imageExtent = {uint32_t(w), uint32_t(h), 1};
        vkCmdCopyBufferToImage(frame->cmd, staging.handle, tex.image.handle, writing, 1, &copy);
        transition(tex.image.handle, writing, sampled, int(levels));
        return;
    }
    if (it->second.internal != texconv::Internal::RGBA && it->second.internal != texconv::Internal::RGB) {
        forget(id);
        return;
    }
    it->second.writeID = ++atlasSerial;
    auto &img = it->second.image;
    size_t bytes = size_t(w) * size_t(h) * 4;
    if (level < 0 || level >= int(img.levels) || x < 0 || y < 0 ||
        x > std::max(int(img.width) >> level, 1) - w || y > std::max(int(img.height) >> level, 1) - h ||
        (format != GL_RGBA && format != GL_BGRA) ||
        (type != GL_UNSIGNED_BYTE && type != GL_UNSIGNED_INT_8_8_8_8_REV) || size_t(w) * size_t(h) > (8u << 20)) {
        forget(id);
        return;
    }
    begin();
    endPass();
    if (bytes > frame->stream.bytes) {
        forget(id);
        return;
    }
    size_t offset = reserve(bytes);
    auto *dst = reinterpret_cast<uint32_t *>(frame->stream.data + offset);
    texconv::copyPixels32(dst, data, size_t(w) * size_t(h), GLenum(format),
                          it->second.internal == texconv::Internal::RGB);
    if (pendingImage && (img.handle != pendingImage || pendingCopies.size() >= 256)) flushCopies();
    for (const auto &region : pendingCopies) {
        if (region.imageSubresource.mipLevel != uint32_t(level)) continue;
        int u = region.imageOffset.x, v = region.imageOffset.y;
        if (x + w > u && y + h > v && x < u + int(region.imageExtent.width)
                && y < v + int(region.imageExtent.height)) {
            flushCopies();
            break;
        }
    }
    pendingImage = img.handle;
    pendingLevels = img.levels;
    VkBufferImageCopy copy{};
    copy.bufferOffset = offset;
    copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, uint32_t(level), 0, 1};
    copy.imageOffset = {x, y, 0};
    copy.imageExtent = {uint32_t(w), uint32_t(h), 1};
    pendingCopies.push_back(copy);
}

// All page bases are multiples of one quad within their fixed-size VRAM slab.
// Reuse freed holes inside existing slabs first; otherwise allocate a new slab
// up to the budget ceiling. No monolithic resize copies and no 2x VRAM spikes.
bool Renderer::placePage(int id, uint32_t capacity, uint64_t budget) {
    auto alloc = terrainSlabs.allocate(capacity, terrainQuad(), TERRAIN_SLAB_BYTES, budget,
            [&](uint32_t slabBytes, Buffer &out) {
                try {
                    out = buffer(slabBytes, VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_VERTEX_BUFFER_BIT, false);
                    return true;
                } catch (const DeviceMemoryError &) {
                    // Existing slabs stay valid; hole reuse continues and freeing any
                    // slab clears growthFailed inside terrainSlabs.
                    std::fprintf(stderr, "[TerrainVK] terrain slab allocation failed (%u MiB), keeping existing slabs\n",
                                 slabBytes >> 20);
                    return false;
                }
            });
    if (!alloc.valid()) return false;
    pages.emplace(id, Page{alloc.slab, alloc.offset, alloc.bytes});
    return true;
}

bool Renderer::upload(int id, int capacity, int offset, const void *src, int size, int64_t budget, int coverage) {
    ++worldSerial;
    require(capacity > 0 && budget > 0 && int64_t(capacity) <= budget && budget <= (4096ll << 20) &&
            size > 0 && offset >= 0 && offset <= capacity - size && (capacity % 112) == 0 &&
            (offset % 112) == 0 && (size % 112) == 0, "Invalid Vulkan page upload");
    begin();
    endPass();
    uint32_t bytes = (uint32_t(size) / 28u) * terrainStride();
    size_t start = reserve(bytes);
    uint32_t storedCap = uint32_t(capacity);
    uint32_t storedOff = uint32_t(offset);
    if (vocabulary) {
        if (!vocabulary->encode(frame->stream.data + start, static_cast<const uint8_t *>(src),
                               size / 28, dictionary.data)) {
            frame->cursor = start;
            return false;
        }
        storedCap = (uint32_t(capacity) / 28u) * terrainStride();
        storedOff = (uint32_t(offset) / 28u) * terrainStride();
    } else std::memcpy(frame->stream.data + start, src, size);
    auto it = pages.find(id);
    if (it == pages.end() && !placePage(id, storedCap, terrainStorageBytes(uint64_t(budget), terrainStride()))) {
        frame->cursor = start;
        return false;
    }
    Page &page = pages.at(id);
    require(page.bytes == storedCap, "Vulkan page capacity changed");
    // Transparent sorts do not consume depth coverage. Only the solid
    // layer can contribute a wall. Cutout layers only need their bounds.
    if (clipTerrain)
        page.coverage.add(int(storedOff / terrainQuad()), size / 112,
                coverage ? static_cast<const uint8_t *>(src) : nullptr, coverage == 2);
    // Conservative per-page bounds. Old allocations can only widen them.
    for (int i = 0; i < size; i += 28) {
        float v[3];
        std::memcpy(v, static_cast<const uint8_t *>(src) + i, sizeof(v));
        for (int j = 0; j < 3; ++j) {
            page.low[j] = std::min(page.low[j], v[j]);
            page.high[j] = std::max(page.high[j], v[j]);
        }
    }
    VkBufferCopy copy{start, page.offset + storedOff, bytes};
    VkBuffer dst = terrainSlabs.slab(page.slab).handle.handle;
    barrier(VK_PIPELINE_STAGE_VERTEX_INPUT_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
    vkCmdCopyBuffer(frame->cmd, frame->stream.handle, dst, 1, &copy);
    barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_VERTEX_INPUT_BIT, VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT);
    return true;
}

void Renderer::discard(int id) {
    ++worldSerial;
    auto it = pages.find(id);
    if (it == pages.end()) return;
    const uint32_t slab = it->second.slab;
    const uint32_t offset = it->second.offset;
    const uint32_t bytes = it->second.bytes;
    if (clipTerrain || terrainSlabs.slab(slab).allocCount == 1) endPass();
    pages.erase(it);
    terrainSlabs.release(slab, offset, bytes, [&](Buffer old) {
        begin();
        if (boundBuffer == old.handle) {
            boundBuffer = VK_NULL_HANDLE;
            boundOffset = 0;
        }
        frame->garbage.push_back([this, old] { destroy(old); });
    });
    if (pages.empty() && vocabulary) {
        begin();
        // The fence for this frame covers earlier uses of the slabs on the
        // same queue. Any intervening uploads keep the dictionary live.
        frame->garbage.push_back([this, serial = worldSerial] {
            if (vocabulary && pages.empty() && serial == worldSerial) vocabulary->clear();
        });
    }
}

bool Renderer::uploadFallback(int id, const void *src, int bytes) {
    require(id != 0 && bytes > 0 && (bytes % 112) == 0 && bytes <= (64 << 20), "Invalid fallback terrain upload");
    if (fallbackBuffers.count(id)) discardFallback(id);
    static_assert(offsetof(Vertex, position) == 0 && offsetof(Vertex, color) == 12
                  && offsetof(Vertex, uv) == 16 && offsetof(Vertex, light) == 24
                  && offsetof(Vertex, normal) == 28);
    uint32_t vertexCount = uint32_t(bytes / 28);
    uint32_t dstBytes = vertexCount * uint32_t(sizeof(Vertex));
    auto alloc = fallbackSlabs.allocate(dstBytes, uint32_t(4 * sizeof(Vertex)),
            FALLBACK_SLAB_BYTES, FALLBACK_MAX_BYTES,
            [&](uint32_t slabBytes, Buffer &out) {
                try {
                    out = buffer(slabBytes, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT, true);
                    return true;
                } catch (const DeviceMemoryError &) {
                    std::fprintf(stderr, "[TerrainVK] fallback slab allocation failed (%u MiB)\n",
                                 slabBytes >> 20);
                    return false;
                }
            });
    if (!alloc.valid()) return false;
    auto *dst = reinterpret_cast<Vertex *>(fallbackSlabs.slab(alloc.slab).handle.data + alloc.offset);
    const auto *in = static_cast<const uint8_t *>(src);
    for (uint32_t i = 0; i < vertexCount; ++i, in += 28) {
        std::memcpy(&dst[i], in, 28);
        std::memset(dst[i].normal, 0, 4);
    }
    fallbackBuffers.emplace(id, FallbackBuffer{alloc.slab, alloc.offset, alloc.bytes, vertexCount});
    ++fallbackUploads;
    return true;
}

void Renderer::discardFallback(int id) {
    auto it = fallbackBuffers.find(id);
    if (it == fallbackBuffers.end()) return;
    const FallbackBuffer fb = it->second;
    fallbackBuffers.erase(it);
    begin();
    frame->garbage.push_back([this, fb] {
        fallbackSlabs.release(fb.slab, fb.offset, fb.bytes, [this](Buffer old) {
            if (boundBuffer == old.handle) {
                boundBuffer = VK_NULL_HANDLE;
                boundOffset = 0;
            }
            destroy(old);
        });
    });
}
} // namespace terrain
