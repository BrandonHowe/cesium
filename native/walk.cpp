#include "terrain_client_NativeBridge.h"
#include <algorithm>
#include <cstdint>
#include <cstring>
#include <emmintrin.h>
#include <memory>
#include <cmath>
#include <type_traits>

namespace {
// Layout shared with NativeWalk. Coordinates stay integral until after the
// eye position is subtracted. The metadata contains six six-bit exit masks
// followed by the three circular-grid indices.
struct Node {
    int32_t adjacent[6], x, z;
    uint64_t meta;
};
struct Step { int32_t slot, route; };
static_assert(sizeof(Node) == 40 && sizeof(Step) == 8);

constexpr int limit = 65;
constexpr int layers = 5;
constexpr int indexBytes(int n) {
    return 13 * n + layers * (n + 1) * int(sizeof(int32_t));
}
struct alignas(16) Terms { double v[6]; };

void project(Terms &result, int position, const double *camera, int axis) {
    for (int p = 0; p < 6; ++p) {
        double normal = camera[3 + 4*p + axis];
        result.v[p] = (double(position) + (normal > 0 ? 16 : 0) - camera[axis]) * normal;
    }
}

struct Frustum {
    Terms xs[limit], ys[16], zs[limit], offsets;
    uint8_t exitX[limit], exitZ[limit];

    void prepare(const Node *grid, int width, int x, int z, const double *camera) {
        auto radius = (width / 2) * 16;
        auto bounds = [radius](int64_t delta, int negative, int positive) {
            int mask = delta >= -radius && delta <= radius ? 63 ^ (negative | positive) : 0;
            if (delta >= -radius + 16 && delta <= radius + 16) mask |= negative;
            if (delta >= -radius - 16 && delta <= radius - 16) mask |= positive;
            return uint8_t(mask);
        };
        for (int i = 0; i < width; ++i) {
            int px = grid[i].x, pz = grid[i * width * 16].z;
            project(xs[i], px, camera, 0);
            project(zs[i], pz, camera, 2);
            exitX[i] = bounds(int64_t(px) - x, 16, 32);
            exitZ[i] = bounds(int64_t(pz) - z, 4, 8);
        }
        for (int i = 0; i < 16; ++i) project(ys[i], i * 16, camera, 1);
        for (int p = 0; p < 6; ++p) offsets.v[p] = camera[6 + 4*p];
    }

    static constexpr double radius = 4;

    // Bound the change of each term in (x+y)+z+d, including a change
    // in the corner selected when a plane normal changes sign. All terms
    // are small in a regular view, but reject infinities and unusual scales.
    bool closeTo(const Frustum &anchor, int width) const {
        if (std::memcmp(exitX, anchor.exitX, width) || std::memcmp(exitZ, anchor.exitZ, width))
            return false;
        auto check = [](const Terms *a, const Terms *b, int count, int k) {
            auto high = _mm_set1_pd(1e8);
            auto sign = _mm_set1_pd(-0.);
            auto limit = _mm_setzero_pd();
            for (int j = 0; j < count; ++j) {
                auto v = _mm_load_pd(a[j].v+k);
                auto ref = _mm_load_pd(b[j].v+k);
                auto delta = _mm_andnot_pd(sign, _mm_sub_pd(v, ref));
                auto ok = _mm_and_pd(_mm_cmple_pd(_mm_andnot_pd(sign, ref), high),
                                     _mm_cmple_pd(_mm_andnot_pd(sign, v), high));
                limit = _mm_max_pd(limit, _mm_or_pd(_mm_and_pd(ok,delta),_mm_andnot_pd(ok,high)));
            }
            return limit;
        };
        for (int k = 0; k < 6; k += 2) {
            auto change = _mm_add_pd(check(xs,anchor.xs,width,k),check(zs,anchor.zs,width,k));
            change = _mm_add_pd(change, _mm_add_pd(check(ys,anchor.ys,16,k),check(&offsets,&anchor.offsets,1,k)));
            if (_mm_movemask_pd(_mm_cmple_pd(change, _mm_set1_pd(radius * .999))) != 3) return false;
        }
        return true;
    }

    template<bool store = false>
    bool visible(int x, int y, int z, bool *boundary = nullptr) const {
        // Three pairs of planes, evaluated in the same order as vanilla.
        auto all = _mm_castsi128_pd(_mm_set1_epi32(-1));
        auto stable = all, near = all;
        for (int i = 0; i < 6; i += 2) {
            auto d = _mm_add_pd(_mm_load_pd(xs[x].v + i), _mm_load_pd(ys[y].v + i));
            d = _mm_add_pd(d, _mm_load_pd(zs[z].v + i));
            d = _mm_add_pd(d, _mm_load_pd(offsets.v + i));
            all = _mm_and_pd(all, _mm_cmpgt_pd(d, _mm_setzero_pd()));
            if (store) {
                stable = _mm_and_pd(stable, _mm_cmpgt_pd(d, _mm_set1_pd(2*radius)));
                near = _mm_and_pd(near, _mm_cmpgt_pd(d, _mm_set1_pd(-2*radius)));
            }
        }
        bool inside = _mm_movemask_pd(all) == 3;
        if (store) *boundary = inside ? _mm_movemask_pd(stable) != 3 : _mm_movemask_pd(near) == 3;
        return inside;
    }
};

// Queue entries are append-only. If all earlier decisions still agree,
// the frontier and the ordered layer lists at a checkpoint are identical.
// Recheck only tests within twice the permitted displacement from anchor.
struct Trail {
    static constexpr int block = 64, capacity = 16*limit*limit;
    struct Point { uint8_t x,y,z,inside; };
    struct Checkpoint { int tail, tests, count[layers], boundary; };
    Frustum anchor;
    Checkpoint starts[capacity/block+1];
    Point points[capacity];
    int root, width, tail, tests, boundary;
    bool smart;
    jlong revision;
    // These are only identities, never addresses to read across JNI calls.
    uintptr_t gridKey, outputKey;
    double lastView[27];

    // With a fast pan the very first checkpoint is likely to differ.
    // This is just a cost heuristic. Reuse also requires closeTo and
    // agreement on all witnesses in the prefix.
    bool slow(const double *now, int width) {
        double shift = 0, turn = 0;
        for (int i = 0; i < 3; ++i) shift += std::abs(now[i] - lastView[i]);
        for (int k = 3; k < 27; k += 4)
            for (int i = 0; i < 3; ++i) turn = std::max(turn,std::abs(now[k+i] - lastView[k+i]));
        std::memcpy(lastView, now, sizeof(lastView));
        return shift + (width*8+8)*turn < .4;
    }

    int matchingPrefix(const Frustum &view) const {
        int first = 0;
        for (int head = 0; head < tail; head += block) {
            int last = head+block < tail ? starts[head/block+1].boundary : boundary;
            while (first < last) {
                Point p = points[first++];
                if (view.visible(p.x,p.y,p.z) != bool(p.inside)) return head;
            }
        }
        return tail;
    }
};
thread_local std::unique_ptr<Trail> history;

void *address(JNIEnv *env, jobject data, size_t bytes) {
    if (!data || env->GetDirectBufferCapacity(data) < jlong(bytes)) return nullptr;
    return env->GetDirectBufferAddress(data);
}
}

// The direct output has room for a BFS queue, rejected frame markers and a
// byte per slot. No references to Java objects or callbacks during traversal.
JNIEXPORT jlong JNICALL Java_terrain_client_NativeBridge_traverse(
        JNIEnv *env, jclass, jobject nodes, jobject output, jobject camera,
        jint width, jint x, jint z, jint root, jboolean smart, jlong revision) {
    if (width < 3 || width > limit || !(width & 1)) return 0;
    int size = width * width * 16;
    if (root < 0 || root >= size) return 0;
    const auto *grid = static_cast<const Node *>(address(env, nodes, size * sizeof(Node)));
    auto *steps = static_cast<Step *>(address(env, output, indexBytes(size)));
    auto *planes = static_cast<const double *>(address(env, camera, 27 * sizeof(double)));
    if (!grid || !steps || !planes ||
        ((uintptr_t(grid) | uintptr_t(steps) | uintptr_t(planes)) & 7)) return 0;
    auto *hidden = reinterpret_cast<int32_t *>(steps + size);
    // The output includes one count and up to N indices for each block
    // layer and the tile-entity list. Indices refer to BFS order, preserving
    // both forward and reverse iteration without storing Java references.
    int32_t *counts = hidden + size, *indices = counts + layers;
    auto *seen = reinterpret_cast<uint8_t *>(indices + layers * size);
    Frustum frustum{};
    frustum.prepare(grid, width, x, z, planes);
    if (!history && revision) history.reset(new (std::nothrow) Trail{});
    bool retain = history && revision && history->slow(planes, width);
    auto walk = [&](auto record) -> jlong {
        Trail *prior = record ? history.get() : nullptr;
        int begin = 0, tail = 1, tests = 0;

        if (prior && prior->revision == revision && prior->width == width
                && prior->gridKey == uintptr_t(grid) && prior->outputKey == uintptr_t(steps) &&
                prior->root == root && prior->smart == bool(smart) && frustum.closeTo(prior->anchor, width)) {
            begin = prior->matchingPrefix(frustum);
            if (begin == prior->tail) {
                return (jlong(prior->tests) << 32) | prior->tail;
            }
        }
        // A failed rebuild must leave no reusable prefix next time.
        if (prior) prior->revision = 0;

        std::memset(seen, 0, size);
        if (begin) {
            auto &checkpoint = prior->starts[begin/Trail::block];
            tail = checkpoint.tail;
            tests = checkpoint.tests;
            prior->boundary = checkpoint.boundary;
            std::copy_n(checkpoint.count, layers, counts);
            for (int i = 0; i < tail; ++i) {
                if (unsigned(steps[i].slot) >= unsigned(size) || seen[steps[i].slot]
                        || (uint32_t(steps[i].route) >> 9) >= unsigned(size)) return 0;
                seen[steps[i].slot] = 1;
            }
            for (int i = 0; i < tests; ++i) {
                if (unsigned(hidden[i]) >= unsigned(size) || seen[hidden[i]]) return 0;
                seen[hidden[i]] = 1;
            }
        } else {
            std::fill_n(counts, layers, 0);
            steps[0] = {root, 0};
            seen[root] = 1;
            if (prior) {
                prior->gridKey = uintptr_t(grid);
                prior->outputKey = uintptr_t(steps);
                prior->anchor = frustum;
                prior->boundary = 0;
                prior->smart = smart;
                prior->root = root;
                prior->width = width;
            }
        }
        for (int head = begin; head < tail; ++head) {
            if (record && head % Trail::block == 0) {
                auto &checkpoint = prior->starts[head/Trail::block];
                checkpoint.tail = tail;
                checkpoint.tests = tests;
                checkpoint.boundary = prior->boundary;
                std::copy_n(counts, layers, checkpoint.count);
            }
            auto [slot, route] = steps[head];
            const Node &node = grid[slot];
            // Fixed bit positions let each branch predict a single layer
            // or face, with no loop-carried scan for the next set bit.
            // Both loops still visit the exact original order.
            unsigned mask = (node.meta >> 54) & 31;
            if (mask) {
                #pragma GCC unroll 5
                for (unsigned i = 0; i < layers; ++i)
                    if (mask & (1u << i)) indices[i * size + counts[i]++] = head;
            }
            int path = route & 63, entry = (route >> 6) & 7;
            unsigned ix = (node.meta >> 36) & 127, iz = (node.meta >> 43) & 127;
            if (ix >= unsigned(width) || iz >= unsigned(width)) return 0;
            unsigned allowed = frustum.exitX[ix] & frustum.exitZ[iz];
            if (smart && entry) {
                allowed &= unsigned(node.meta >> ((entry - 1) * 6));
                allowed &= ~(((path & 21) << 1) | ((path & 42) >> 1));
            }
            #pragma GCC unroll 6
            for (unsigned f = 0; f < 6; ++f) {
                if (!(allowed & (1u << f))) continue;
                int next = node.adjacent[f];
                if (unsigned(next) >= unsigned(size) || seen[next]) continue;
                seen[next] = 1;
                uint64_t key = grid[next].meta;
                unsigned nx = (key >> 36) & 127, nz = (key >> 43) & 127;
                if (nx >= unsigned(width) || nz >= unsigned(width)) return 0;
                unsigned ny = (key >> 50) & 15;
                bool boundary = false;
                bool show = record ? frustum.visible<true>(nx, ny, nz, &boundary) : frustum.visible(nx, ny, nz);
                if (record && boundary) prior->points[prior->boundary++] = {uint8_t(nx),uint8_t(ny),uint8_t(nz),uint8_t(show)};
                if (!show) {
                    hidden[tests++] = next;
                    continue;
                }
                int depth = (route >> 9) + 1;
                steps[tail++] = {next, (depth << 9) | (int(f + 1) << 6) | path | (1 << f)};
            }
        }
        if (prior) {
            prior->tail = tail;
            prior->tests = tests;
            prior->revision = revision;
        }
        return (jlong(tests) << 32) | tail;
    };
    if (retain) return walk(std::true_type{});
    if (history) history->revision = 0;
    return walk(std::false_type{});
}

namespace {
// M5 uses float frustum tests, cylindrical fog bounds and 32-block parent
// boxes. Only the queue is produced here. Its own code still chooses which
// visited sections to put on the terrain, entity and tile-entity lists.
struct M5Clip {
    struct alignas(16) Terms { float v[8]; };
    Terms x[limit], y[16], z[limit], offset;
    int32_t coordX[limit], coordZ[limit];
    uint8_t exitX[limit], exitZ[limit], exitY[16];
    uint32_t radiusX[limit], radiusZ[limit];
    const double *camera;

    static void project(Terms &terms, const double *cam, int start, int axis) {
        for (int p = 0; p < 6; ++p) {
            float n = float(cam[3 + 4*p + axis]);
            terms.v[p] = float(double(start) + (n > 0 ? 16 : 0) - cam[axis]) * n;
        }
        terms.v[6] = terms.v[7] = 0.0f;
    }

    void prepare(const Node *grid, int width, const double *eye, int ox, int oz, int maxY,
                 bool boundedX, int minBlockX, int maxBlockX,
                 bool boundedZ, int minBlockZ, int maxBlockZ) {
        camera = eye;
        // Test circular wrap once per row or column. Fold the height and
        // convex loaded-chunk envelope limits into the same six-bit exit mask
        // as portal visibility. Skip projecting columns/rows outside loaded
        // bounds since the BFS can never enter them.
        auto square = [](int64_t delta) {
            return delta > 65535 || delta < -65535 ? UINT32_MAX : uint32_t(delta*delta);
        };
        const int stride = width * 16;
        for (int i = 0; i < width; ++i) {
            int px = grid[i].x;
            coordX[i] = px;
            if (!boundedX || (px >= minBlockX && px <= maxBlockX)) {
                const int left = i == 0 ? width - 1 : i - 1;
                const int right = i + 1 < width ? i + 1 : 0;
                project(x[i], eye, px, 0);
                uint8_t ex = 15 | (int64_t(px) - grid[left].x == 16 ? 16 : 0)
                                | (int64_t(px) - grid[right].x == -16 ? 32 : 0);
                if (boundedX) {
                    if (px <= minBlockX) ex &= uint8_t(~16u);
                    if (px >= maxBlockX) ex &= uint8_t(~32u);
                }
                exitX[i] = ex;
                radiusX[i] = square(int64_t(px) - ox);
            } else {
                exitX[i] = 0;
            }
            int pz = grid[i * stride].z;
            coordZ[i] = pz;
            if (!boundedZ || (pz >= minBlockZ && pz <= maxBlockZ)) {
                const int left = i == 0 ? width - 1 : i - 1;
                const int right = i + 1 < width ? i + 1 : 0;
                project(z[i], eye, pz, 2);
                uint8_t ez = 51 | (int64_t(pz) - grid[left * stride].z == 16 ? 4 : 0)
                                | (int64_t(pz) - grid[right * stride].z == -16 ? 8 : 0);
                if (boundedZ) {
                    if (pz <= minBlockZ) ez &= uint8_t(~4u);
                    if (pz >= maxBlockZ) ez &= uint8_t(~8u);
                }
                exitZ[i] = ez;
                radiusZ[i] = square(int64_t(pz) - oz);
            } else {
                exitZ[i] = 0;
            }
        }
        for (int i = 0; i < 16; ++i) {
            project(y[i], eye, i * 16, 1);
            exitY[i] = ((i > 0 && (i - 1) * 16 <= maxY) ? 1 : 0)
                     | ((i < 15 && (i + 1) * 16 <= maxY) ? 2 : 0)
                     | (i * 16 <= maxY ? 60 : 0);
        }
        for (int p = 0; p < 6; ++p) offset.v[p] = float(eye[6 + 4*p]);
        offset.v[6] = offset.v[7] = 0.0f;
    }

    // A parent needs every corner inside the four side planes, but only
    // one corner inside each of the depth planes. This can admit a child
    // beyond a depth plane. Preserve that result as well as its queue order.
    bool parent(unsigned ix, unsigned iy, unsigned iz) const {
        const int px = coordX[ix], py = int(iy) * 16, pz = coordZ[iz];
        for (int p = 0; p < 6; ++p) {
            auto term = [&](int start, int axis) {
                float n = float(camera[3 + 4*p + axis]);
                int corner = (start & ~31) + ((p < 4 ? n < 0 : n > 0) ? 32 : 0);
                return float(double(corner) - camera[axis]) * n;
            };
            if (term(px, 0) + term(py, 1) + term(pz, 2) + offset.v[p] <= 0.0f) return false;
        }
        return true;
    }

    bool visible(unsigned ix, unsigned iy, unsigned iz) const {
        const auto &a = x[ix], &b = y[iy], &c = z[iz];
        __m128 d = _mm_add_ps(_mm_load_ps(a.v), _mm_load_ps(b.v));
        d = _mm_add_ps(d, _mm_load_ps(c.v));
        d = _mm_add_ps(d, _mm_load_ps(offset.v));
        if (_mm_movemask_ps(_mm_cmple_ps(d, _mm_setzero_ps()))) return false;
        if (a.v[4] + b.v[4] + c.v[4] + offset.v[4] <= 0.0f
                || a.v[5] + b.v[5] + c.v[5] + offset.v[5] <= 0.0f) {
            return parent(ix, iy, iz);
        }
        return true;
    }
};
struct M5Scratch {
    static constexpr int cap = 16 * limit * limit;
    uint16_t stamp[cap];
    uint32_t coords[cap];
    uint16_t gen = 0;
    uint16_t next() {
        if (++gen == 0) {
            std::memset(stamp, 0, sizeof(stamp));
            gen = 1;
        }
        return gen;
    }
};
thread_local std::unique_ptr<M5Scratch> m5Scratch;
}

JNIEXPORT jlong JNICALL Java_terrain_client_NativeBridge_traverseM5(
        JNIEnv *env, jclass, jobject nodes, jobject output, jobject camera, jint width, jint x, jint z,
        jint root, jboolean smart, jint distanceSq, jint maxY,
        jint minBlockX, jint maxBlockX, jint minBlockZ, jint maxBlockZ) {
    if (width < 3 || width > limit || !(width & 1)) return 0;
    const int stride = width * 16;
    const int size = width * stride;
    if (root < 0 || root >= size) return 0;
    const auto *grid = static_cast<const Node *>(address(env, nodes, size * sizeof(Node)));
    auto *steps = static_cast<Step *>(address(env, output, indexBytes(size)));
    auto *planes = static_cast<const double *>(address(env, camera, 27 * sizeof(double)));
    if (!grid || !steps || !planes ||
            ((uintptr_t(grid) | uintptr_t(steps) | uintptr_t(planes)) & 7)) return 0;
    for (int i = 0; i < 27; ++i) if (!std::isfinite(planes[i])) return 0;
    auto *hidden = reinterpret_cast<int32_t *>(steps + size);
    bool boundedX = smart && minBlockX <= maxBlockX;
    bool boundedZ = smart && minBlockZ <= maxBlockZ;
    if (boundedX) {
        int rx = grid[root].x;
        if (rx < minBlockX) minBlockX = rx;
        if (rx > maxBlockX) maxBlockX = rx;
    }
    if (boundedZ) {
        int rz = grid[root].z;
        if (rz < minBlockZ) minBlockZ = rz;
        if (rz > maxBlockZ) maxBlockZ = rz;
    }
    unsigned rootIz = unsigned(root / stride);
    unsigned rootRem = unsigned(root) - rootIz * unsigned(stride);
    unsigned rootIy = rootRem / unsigned(width);
    unsigned rootIx = rootRem - rootIy * unsigned(width);
    uint64_t rootMeta = grid[root].meta;
    if (((rootMeta >> 36) & 127) != rootIx || ((rootMeta >> 43) & 127) != rootIz
            || ((rootMeta >> 50) & 15) != rootIy) return 0;
    M5Clip clip;
    clip.prepare(grid, width, planes, x, z, maxY,
                 boundedX, minBlockX, maxBlockX, boundedZ, minBlockZ, maxBlockZ);
    if (!m5Scratch) m5Scratch.reset(new (std::nothrow) M5Scratch{});
    M5Scratch *scratch = m5Scratch.get();
    if (!scratch) return 0;
    uint16_t *stamp = scratch->stamp;
    uint32_t *qCoords = scratch->coords;
    const uint16_t gen = scratch->next();

    const int wMinus1 = width - 1;
    const int wrapZ = wMinus1 * stride;
    const bool useFog = distanceSq >= 0;
    const uint64_t fogLimit = useFog ? uint64_t(uint32_t(distanceSq)) : UINT64_MAX;
    const bool useSmart = bool(smart);

    stamp[root] = gen;
    steps[0] = {root, 0};
    qCoords[0] = rootIx | (rootIy << 7) | (rootIz << 11);
    int tail = 1, rejected = 0;

    auto visit = [&](unsigned f, int next, unsigned nx, unsigned ny, unsigned nz, int path) __attribute__((always_inline)) {
        if (stamp[next] == gen) return;
        stamp[next] = gen;
        // A node outside the fog cylinder is unreachable by any path.
        if (useFog && uint64_t(clip.radiusX[nx]) + clip.radiusZ[nz] > fogLimit) return;
        if (!clip.visible(nx, ny, nz)) {
            hidden[rejected++] = next;
            return;
        }
        steps[tail] = {next, (int(f + 1) << 6) | path | (1 << f)};
        qCoords[tail++] = nx | (ny << 7) | (nz << 11);
    };

    for (int head = 0; head < tail; ++head) {
        if (useSmart && head + 8 < tail) {
            __builtin_prefetch(&grid[steps[head + 8].slot].meta, 0, 1);
        }
        const int slot = steps[head].slot;
        const int route = steps[head].route;
        const uint32_t coord = qCoords[head];
        const unsigned ix = coord & 127u;
        const unsigned iy = (coord >> 7) & 15u;
        const unsigned iz = coord >> 11;
        unsigned allowed = clip.exitX[ix] & clip.exitZ[iz] & clip.exitY[iy];
        const int path = route & 63;
        const int entry = route >> 6;
        if (useSmart && entry) {
            unsigned opposite = ((unsigned(path) & 21u) << 1) | ((unsigned(path) & 42u) >> 1);
            allowed &= unsigned(grid[slot].meta >> ((entry - 1) * 6)) & ~opposite & 63u;
        }
        if (allowed & 1u) visit(0, slot - width, ix, iy - 1u, iz, path);
        if (allowed & 2u) visit(1, slot + width, ix, iy + 1u, iz, path);
        if (allowed & 4u) {
            if (iz) visit(2, slot - stride, ix, iy, iz - 1u, path);
            else visit(2, slot + wrapZ, ix, iy, unsigned(wMinus1), path);
        }
        if (allowed & 8u) {
            if (int(iz) < wMinus1) visit(3, slot + stride, ix, iy, iz + 1u, path);
            else visit(3, slot - wrapZ, ix, iy, 0u, path);
        }
        if (allowed & 16u) {
            if (ix) visit(4, slot - 1, ix - 1u, iy, iz, path);
            else visit(4, slot + wMinus1, unsigned(wMinus1), iy, iz, path);
        }
        if (allowed & 32u) {
            if (int(ix) < wMinus1) visit(5, slot + 1, ix + 1u, iy, iz, path);
            else visit(5, slot - wMinus1, 0u, iy, iz, path);
        }
    }
    return (jlong(rejected) << 32) | tail;
}

namespace {
// LayerTable keeps this header compact. Plane offsets are one-based indices
// into a separate array allocated only for sections with uploaded geometry.
struct Row {
    int32_t page, origin[3], first, count;
    uint32_t initial, groups[7], planes, detailed;
};
static_assert(sizeof(Row) == 64);
struct Range { int32_t first, count, next; };
struct Group { const Row *row; int32_t head, tail, count; };
constexpr int maxGroups = 1024;
constexpr int maxRanges = 65536;
struct Batches {
    Group groups[maxGroups];
    Range ranges[maxRanges];
    uint16_t lookup[2 * maxGroups];
    int used, n;
    void reset() {
        std::memset(lookup, 0, sizeof(lookup));
        used = n = 0;
    }

    // Retain first-page encounter order and each page's original draw order.
    bool append(Group *&group, const Row &row, int start, int end) {
        if (start == end) return true;
        if (start < 0 || end < start || end > row.count || n >= maxRanges) return false;
        if (!group) {
            unsigned i = unsigned(row.page) & (2 * maxGroups - 1);
            while (lookup[i] && groups[lookup[i]-1].row->page != row.page)
                i = (i + 1) & (2 * maxGroups - 1);
            if (!lookup[i]) {
                if (used >= maxGroups) return false;
                groups[used] = {&row, n, -1, 0};
                lookup[i] = uint16_t(++used);
            }
            group = &groups[lookup[i]-1];
        }
        if (++group->count > 1024) return false;
        if (group->tail >= 0) ranges[group->tail].next = n;
        group->tail = n;
        ranges[n++] = {row.first + start, end - start, -1};
        return true;
    }
};

// This scratch space belongs to the render thread. No world references or JNI
// handles are retained between calls. Oversized layers take the Java path.
thread_local Batches batches;

unsigned hidden(double v, double guard, int shift) {
    return (unsigned(v < -guard) | (unsigned(v > 16.0 + guard) << 1)) << shift;
}

bool collect(const Row &row, const uint16_t *cuts, int length, const double (&eye)[3],
             double guard, int &skipped) {
    if (!row.page || row.first < 0 || row.count <= 0 || row.count > 16384 || row.first > 65536 - row.count)
        return false;
    unsigned mask = hidden(eye[0], guard, 0) | hidden(eye[1], guard, 2) | hidden(eye[2], guard, 4);
    bool trim = row.detailed && guard < 1 && (!(mask & 3) || !(mask & 12) || !(mask & 48));
    Group *group = nullptr;
    if (!trim && (row.initial & 63) == mask) {
        int visible = int(row.initial >> 6);
        skipped += row.count - visible;
        return batches.append(group, row, 0, visible);
    }
    if (trim && (!row.planes || int64_t(row.planes) + 6 * 17 - 1 > length)) return false;
    int start = 0, end = 0;
    for (unsigned word : row.groups) {
        int next = int(word >> 6);
        if (next < end || next > row.count) return false;
        unsigned bit = word & 63;
        int keep = end;
        if (bit && next != end) {
            if (bit & mask) keep = next;
            else if (trim) {
                unsigned face = __builtin_ctz(bit);
                double value = eye[face >> 1];
                double limit = ((face & 1) ? 16 - value : value) + guard;
                if (limit < 0) keep = next;
                else if (limit < 16) keep = cuts[row.planes - 1 + 17 * face + int(limit)];
            }
        }
        if (keep != end) {
            if (keep < end || keep > next || !batches.append(group, row, start, end)) return false;
            skipped += keep - end;
            start = keep;
        }
        end = next;
    }
    return end == row.count && batches.append(group, row, start, end);
}
}

// Produce the exact wire format consumed by Vulkan.layer. Only publish results
// when every requested mesh was available and the complete layer fits in out.
JNIEXPORT jint JNICALL Java_terrain_client_NativeBridge_gather(
        JNIEnv *env, jclass, jobject nodes, jobject order, jint count, jobject rows, jobject planes,
        jobject output, jint layer, jint expected, jdouble x, jdouble y, jdouble z, jdouble guard,
        jdouble cameraX, jdouble cameraY, jdouble cameraZ) {
    if (!nodes || !order || !rows || !planes || !output || layer < 0 || layer >= 3 ||
        expected <= 0 || expected > count || !(guard >= 0 && guard <= 8)) return 0;
    jlong bytes = env->GetDirectBufferCapacity(nodes);
    if (bytes <= 0 || bytes > jlong(limit*limit*16*sizeof(Node)) || bytes % sizeof(Node)) return 0;
    int size = int(bytes / sizeof(Node));
    if (count > size) return 0;
    auto *grid = static_cast<const Node *>(address(env, nodes, bytes));
    auto *steps = static_cast<const Step *>(address(env, order, indexBytes(size)));
    auto *table = static_cast<const Row *>(address(env, rows, size * 3 * sizeof(Row) / sizeof(jint)));
    auto *cuts = static_cast<const uint16_t *>(address(env, planes, 1));
    auto *out = static_cast<int32_t *>(address(env, output, 4));
    jlong length = env->GetDirectBufferCapacity(planes), capacity = env->GetDirectBufferCapacity(output);
    if (!grid || !steps || !table || !cuts || !out || length > INT32_MAX || capacity > INT32_MAX ||
            (uintptr_t(grid) & 7) || ((uintptr_t(steps) | uintptr_t(table) | uintptr_t(out)) & 3)
            || (uintptr_t(cuts) & 1)) return 0;
    table += size * layer;
    auto *counts = reinterpret_cast<const int32_t *>(steps + size) + size;
    if (counts[layer] != expected) return 0;
    auto *indices = counts + layers + layer * size;
    int quads = 0, skipped = 0;
    batches.reset();
    // The traversal visits scattered slots in the circular grid. Validate
    // each index once, then fetch the matching row and node while earlier
    // slots are being processed. Nothing survives this layer or frame.
    constexpr int ahead = 16;
    unsigned pending[ahead];
    for (int i = -ahead; i < expected; ++i) {
        int idx = unsigned(i) & (ahead - 1);
        unsigned slot = i < 0 ? 0 : pending[idx];
        if (i + ahead < expected) {
            unsigned j = indices[i + ahead];
            if (j >= unsigned(count)) return 0;
            unsigned future = steps[j].slot;
            if (future >= unsigned(size)) return 0;
            __builtin_prefetch(table + future);
            __builtin_prefetch(&grid[future].meta);
            pending[idx] = future;
        }
        if (i < 0) continue;
        const Node &node = grid[slot];
        if (!(node.meta & (uint64_t(1) << (54 + layer)))) return 0;
        const Row &row = table[slot];
        const double eye[] = {x - node.x, y - double((node.meta >> 50) & 15) * 16, z - node.z};
        if (!collect(row, cuts, int(length), eye, guard, skipped)) return 0;
        quads += row.count;
    }
    if (!batches.used || 5 * batches.used + 2 * batches.n + 3 > capacity) return 0;
    int words = 0;
    for (int i = 0; i < batches.used; ++i) {
        const Group &group = batches.groups[i];
        const Row &row = *group.row;
        out[words++] = row.page;
        out[words++] = group.count;
        float origin[] = {float(row.origin[0] - cameraX), float(row.origin[1] - cameraY),
                          float(row.origin[2] - cameraZ)};
        std::memcpy(out + words, origin, sizeof(origin));
        words += 3;
        for (int index = group.head; index >= 0; index = batches.ranges[index].next) {
            out[words++] = batches.ranges[index].first;
            out[words++] = batches.ranges[index].count;
        }
    }
    out[capacity-3] = quads;
    out[capacity-2] = skipped;
    out[capacity-1] = batches.used;
    return words;
}
