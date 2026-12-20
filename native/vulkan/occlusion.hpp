#pragma once
#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>
#include <emmintrin.h>
#include <vulkan/vulkan.h>

namespace terrain::occlusion {

// Page-local positions are already transformed exactly as they will be
// consumed by the vertex shader. first and end are in quads, end exclusive.
struct Panel {
    int first, end, axis, sign;
    float at, x0, x1, y0, y1;
};
struct Box {
    float center[3], extent[3];
    void init(const float *low, const float *high) {
        for (int i = 0; i < 3; ++i) {
            center[i] = (high[i] + low[i]) * .5f;
            extent[i] = (high[i] - low[i]) * .5f + .02f;
        }
    }
    Box offset(const float *origin) const {
        Box b = *this;
        for (int i = 0; i < 3; ++i) b.center[i] += origin[i];
        return b;
    }
};
static constexpr int PER = 32;
struct Piece {
    int first, end;
    float low[3], high[3];
    std::vector<Panel> surfaces;
    Box whole;
    std::vector<Box> boxes;
};

struct Grid {
    int first{}, end{}, axis{}, sign{}, u{}, v{}, count{};
    float at{}, x[17]{}, y[17]{};
    uint16_t rows[16]{};
    uint32_t knownX{}, knownY{};

    // Retain one large rectangle per consecutive run. Shared vertices
    // must match bit for bit. A face that nearly fits cannot close a hole.
    void save(Piece &piece) {
        if (count < 16) return;
        int area = 15;
        Panel best{};
        for (int b = 0; b < 15; ++b) {
            unsigned mask = rows[b];
            for (int t = b+1; t < 16 && (mask &= rows[t]); ++t) {
                unsigned left = mask;
                while (left) {
                    int l = __builtin_ctz(left);
                    int r = l + __builtin_ctz(~(left >> l));
                    int size = (r-l) * (t+1-b);
                    if (r-l >= 2 && size > area) {
                        area = size;
                        best = {first, end, axis, sign, at, x[l], x[r], y[b], y[t+1]};
                    }
                    left &= ~((1u << r)-1);
                }
            }
        }
        if (area >= 16) piece.surfaces.push_back(best);
    }

    bool agree(uint32_t &used, float *values, int i, float a) {
        if (used & (1u << i)) return values[i] == a;
        used |= 1u << i;
        values[i] = a;
        return true;
    }

    void add(Piece &piece, int id, const float p[4][3]) {
        int a = 0;
        for (; a < 3; ++a)
            if (p[0][a] == p[1][a] && p[1][a] == p[2][a] && p[2][a] == p[3][a]) break;
        if (a == 3) return;
        int b = (a+1)%3, c = (a+2)%3;
        float x0 = std::min(p[0][b],p[2][b]), x1 = std::max(p[0][b],p[2][b]);
        float y0 = std::min(p[0][c],p[2][c]), y1 = std::max(p[0][c],p[2][c]);
        if (!(std::abs(x1 - x0 - 1) < .001f && std::abs(y1 - y0 - 1) < .001f &&
              std::abs(x0) < 512 && std::abs(y0) < 512 && std::abs(p[0][a]) < 512)) return;
        if (std::abs(x0-std::nearbyint(x0)) > .01f || std::abs(y0-std::nearbyint(y0)) > .01f) return;
        if (!((p[1][b] == p[0][b] && p[1][c] == p[2][c] && p[3][b] == p[2][b] && p[3][c] == p[0][c]) ||
              (p[1][c] == p[0][c] && p[1][b] == p[2][b] && p[3][c] == p[2][c] && p[3][b] == p[0][b]))) return;
        float cross = (p[1][b]-p[0][b]) * (p[2][c]-p[0][c]) - (p[1][c]-p[0][c]) * (p[2][b]-p[0][b]);
        int winding = cross > 0 ? 1 : -1;
        int ix = int(std::nearbyint(x0)), iy = int(std::nearbyint(y0));
        int baseX = ix & ~15, baseY = iy & ~15;
        if (count && (axis != a || at != p[0][a] || sign != winding || u != baseX || v != baseY)) {
            save(piece);
            knownX = knownY = count = 0;
            std::memset(rows, 0, sizeof(rows));
        }
        if (!count) {
            first = id;
            axis = a;
            at = p[0][a];
            sign = winding;
            u = baseX;
            v = baseY;
        }
        ix -= u;
        iy -= v;
        if (!agree(knownX, x, ix, x0) || !agree(knownX, x, ix+1, x1) ||
            !agree(knownY, y, iy, y0) || !agree(knownY, y, iy+1, y1)) return;
        end = id+1;
        rows[iy] |= 1u << ix;
        ++count;
    }
};

struct Coverage {
    std::vector<Piece> pieces;
    unsigned panels{};

    void add(int first, int count, const uint8_t *vertices, bool solid = true) {
        auto it = std::lower_bound(pieces.begin(), pieces.end(), first,
                [](const Piece &a, int i) { return a.end <= i; });
        auto stop = it;
        while (stop != pieces.end() && stop->first < first + count) {
            panels -= unsigned(stop->surfaces.size());
            ++stop;
        }
        if (it != stop) it = pieces.erase(it, stop);
        if (!vertices) return;
        Piece part{first, first + count, {1e9f,1e9f,1e9f}, {-1e9f,-1e9f,-1e9f}, {}};
        Grid grid;
        float low[3]{}, high[3]{};
        bool valid = true;
        part.boxes.reserve((count + PER-1)/PER);
        for (int i = first; i < first + count; ++i) {
            if ((i-first) % PER == 0) {
                std::fill_n(low, 3, 1e9f);
                std::fill_n(high, 3, -1e9f);
            }
            float p[4][3];
            for (int j = 0; j < 4; ++j, vertices += 28) {
                std::memcpy(p[j], vertices, sizeof(p[j]));
                for (int k = 0; k < 3; ++k) {
                    valid &= std::abs(p[j][k]) < 512;
                    low[k] = std::min(low[k], p[j][k]);
                    high[k] = std::max(high[k], p[j][k]);
                    part.low[k] = std::min(part.low[k], p[j][k]);
                    part.high[k] = std::max(part.high[k], p[j][k]);
                }
            }
            if ((i + 1 - first) % PER == 0 || i+1 == first + count)
                part.boxes.emplace_back().init(low, high);
            if (solid) grid.add(part, i, p);
        }
        if (!valid) return;
        grid.save(part);
        part.whole.init(part.low, part.high);
        panels += unsigned(part.surfaces.size());
        pieces.insert(it, std::move(part));
    }

    const Piece *find(int first, int end) const {
        auto it = std::lower_bound(pieces.begin(), pieces.end(), first,
                [](const Piece &a, int i) { return a.end <= i; });
        return it != pieces.end() && it->first <= first && it->end >= end ? &*it : nullptr;
    }
};

struct Shadows {
    static constexpr int LIMIT = 8;
    struct Region {
        float priority;
        float planes[5][4];
    };
    Region regions[LIMIT];
    int n{};
    float clip[4][4];
    float prevModel[16], prevProjection[16], marginX, marginY;
    int width{}, height{};
    bool prepared{};

    void clear() { n = 0; }

    bool setup(const float *m, const float *p, int w, int h) {
        if (w < 64 || h < 64 || m[3] || m[7] || m[11] || m[15] != 1 ||
            p[3] || p[7] || p[11] != -1 || p[15] || p[2] || p[6] ||
            !(p[14] < -.01f && p[14] > -1.f && p[10] < -.99f && p[10] > -1.1f)) {
            clear();
            return false;
        }
        if (prepared && w == width && h == height && !std::memcmp(m, prevModel, sizeof(prevModel)) &&
                !std::memcmp(p, prevProjection, sizeof(prevProjection))) return true;
        clear();
        prepared = false;
        for (int i = 0; i < 16; ++i)
            if (!(std::abs(m[i]) < 16.f && std::abs(p[i]) < 16.f)) return false;
        // Only ordinary rigid camera transforms and perspective views
        // enter the fast path. Effects with unusual scale or oblique
        // projection fall back to the complete ranges.
        for (int i = 0; i < 3; ++i) {
            float length = 0;
            for (int j = 0; j < 3; ++j) length += m[4*i+j] * m[4*i+j];
            if (!(length > .98f && length < 1.02f)) return false;
            for (int k = 0; k < i; ++k) {
                float dot = 0;
                for (int j = 0; j < 3; ++j) dot += m[4*i+j] * m[4*k+j];
                if (std::abs(dot) > .01f) return false;
            }
        }
        if (!(p[0] > .05f && p[0] <= 4.f && p[5] > .05f && p[5] <= 4.f)
                || p[1] || p[4] || p[12] || p[13] || std::abs(p[8]) > .5f || std::abs(p[9]) > .5f)
            return false;
        std::memcpy(prevModel, m, sizeof(prevModel));
        std::memcpy(prevProjection, p, sizeof(prevProjection));
        prepared = true;
        width = w;
        height = h;
        marginX = 5.f / w;
        marginY = 5.f / h;
        for (int r = 0; r < 4; ++r)
            for (int c = 0; c < 4; ++c) {
                float v = 0;
                for (int k = 0; k < 4; ++k) v += p[4*k + r] * m[4*c + k];
                clip[r][c] = v;
            }
        return true;
    }

    static float evaluate(const float *plane, const float *v) {
        return plane[0] * v[0] + plane[1] * v[1] + plane[2] * v[2] + plane[3];
    }
    void add(const Panel &rect, const float *origin, bool cullBack) {
        float x[4], y[4], farthest = 0, errorX = 0, errorY = 0;
        for (int i = 0; i < 4; ++i) {
            float p[3];
            int a = rect.axis, b = (a+1)%3, c = (a+2)%3;
            p[a] = origin[a] + rect.at;
            p[b] = origin[b] + (i == 1 || i == 2 ? rect.x1 : rect.x0);
            p[c] = origin[c] + (i >= 2 ? rect.y1 : rect.y0);
            float w = evaluate(clip[3], p), z = evaluate(clip[2], p);
            if (!(w > .5f && w < 48.f && std::abs(z) < w - .002f)) return;
            x[i] = evaluate(clip[0], p) / w;
            y[i] = evaluate(clip[1], p) / w;
            if (!(std::abs(x[i]) < 16 && std::abs(y[i]) < 16)) return;
            // The shader transforms the page origin and local vertices
            // separately. Allow for rounding of both and the divide by w.
            errorX = std::max(errorX, .003f * (1 + prevProjection[0] + std::abs(x[i])) / w);
            errorY = std::max(errorY, .003f * (1 + prevProjection[5] + std::abs(y[i])) / w);
            farthest = std::max(farthest, w);
        }
        float area = 0;
        for (int i = 0; i < 4; ++i)
            area += x[i]*y[(i+1)&3] - y[i]*x[(i+1)&3];
        if (cullBack && area * rect.sign <= 0) return;
        float sign = area < 0 ? -1.f : 1.f;
        Region region;
        region.priority = std::abs(area);
        if (region.priority < .05f || (n == LIMIT && regions[n-1].priority >= region.priority)) return;
        // Leave a guard strip at the edges and a generous gap in depth.
        // The 5th plane requires the whole box to be beyond every corner.
        for (int i = 0; i < 4; ++i) {
            int j = (i+1)&3;
            float a = (y[i]-y[j])*sign, b = (x[j]-x[i])*sign;
            float c = -x[i]*a - y[i]*b - std::abs(a)*(marginX + errorX) - std::abs(b)*(marginY + errorY);
            if (c + std::abs(a) + std::abs(b) < 0) return;
            for (int k = 0; k < 4; ++k)
                region.planes[i][k] = clip[0][k]*a + clip[1][k]*b + clip[3][k]*c;
        }
        std::memcpy(region.planes[4], clip[3], sizeof(clip[3]));
        region.planes[4][3] -= farthest + 1.f + farthest*farthest*.0025f;
        int pos = std::min(n, LIMIT-1);
        while (pos && region.priority > regions[pos-1].priority) {
            regions[pos] = regions[pos-1];
            --pos;
        }
        regions[pos] = region;
        n = std::min(LIMIT, n+1);
    }
};
// Four side planes share a vector. The center distance plus or minus
// the projected half extent bounds every corner, including the guard band.
struct Check {
    __m128 plane[4], magnitude[3];
    float depth[4];

    void build(const Shadows::Region &region) {
        std::memcpy(depth, region.planes[4], sizeof(depth));
        for (int k = 0; k < 4; ++k) {
            plane[k] = _mm_set_ps(region.planes[3][k], region.planes[2][k],
                                  region.planes[1][k], region.planes[0][k]);
            if (k < 3) magnitude[k] = _mm_andnot_ps(_mm_set1_ps(-0.f), plane[k]);
        }
    }

    void frustum(const float clip[4][4]) {
        Shadows::Region f{};
        for (int k = 0; k < 4; ++k)
            for (int j = 0; j < 4; ++j)
                f.planes[j][k] = 1.005f * clip[3][k] + ((j & 1) ? 1 : -1) * clip[j/2][k];
        build(f);
    }

    void interval(const Box &b, __m128 &center, __m128 &radius) const {
        center = plane[3];
        radius = _mm_setzero_ps();
        for (int k = 0; k < 3; ++k) {
            center = _mm_add_ps(center, _mm_mul_ps(plane[k], _mm_set1_ps(b.center[k])));
            radius = _mm_add_ps(radius, _mm_mul_ps(magnitude[k], _mm_set1_ps(b.extent[k])));
        }
    }

    // Negative means outside, zero intersects, positive is wholly inside.
    int classify(const Box &b) const {
        __m128 center, radius;
        interval(b, center, radius);
        if (_mm_movemask_ps(_mm_add_ps(center, radius))) return -1;
        return _mm_movemask_ps(_mm_sub_ps(center, radius)) == 0;
    }

    // A whole section gets the same three-way test, but subranges only
    // need a proof of full containment behind the wall.
    template<bool range> int test(const Box &b) const {
        float distance = depth[3], extent = 0;
        for (int k = 0; k < 3; ++k) {
            distance += b.center[k] * depth[k];
            extent += b.extent[k] * std::abs(depth[k]);
        }
        if (range && distance + extent <= .001f) return -1;
        if (!range && distance - extent <= .001f) return 0;
        __m128 center, radius;
        interval(b, center, radius);
        if (range && _mm_movemask_ps(_mm_add_ps(center, radius))) return -1;
        return distance - extent > .001f &&
                _mm_movemask_ps(_mm_cmpgt_ps(_mm_sub_ps(center, radius), _mm_set1_ps(.001f))) == 15;
    }
};

// Flag bits for bulk cullBoxes().
static constexpr uint8_t CULL_ALLOW_WALL     = 1u << 0;
static constexpr uint8_t CULL_IGNORE_FRUSTUM = 1u << 1;

// Visibility results written by cullBoxes().
static constexpr uint8_t VIS_FRUSTUM_CULLED  = 0;
static constexpr uint8_t VIS_WALL_OCCLUDED   = 1;
static constexpr uint8_t VIS_VISIBLE         = 2;

struct alignas(64) SnapshotData {
    uint64_t phase{};
    uint64_t worldSerial{};
    float clip[4][4]{};
    Check frustum{};
    int count{};
    Check walls[Shadows::LIMIT]{};
};

// Wait-free triple-buffered snapshot published by the Recorder after solid
// terrain builds wall shadows, and acquired by the Client thread for bulk
// entity and block-entity culling without ever stalling.
struct OcclusionSnapshot {
    SnapshotData slots[3]{};
    std::atomic<uint8_t> state{2}; // bits 0..1 = shared index, bit 2 = fresh flag
    uint8_t writerIdx{0};
    uint8_t readerIdx{1};

    void publish(uint64_t phase, uint64_t worldSerial, const float clip[4][4],
                 const Check &frustum, int count, const Check *walls) {
        SnapshotData &dst = slots[writerIdx];
        dst.phase = phase;
        dst.worldSerial = worldSerial;
        std::memcpy(dst.clip, clip, sizeof(dst.clip));
        dst.frustum = frustum;
        int n = std::max(0, std::min(count, Shadows::LIMIT));
        dst.count = n;
        for (int i = 0; i < n; ++i) dst.walls[i] = walls[i];
        uint8_t prev = state.exchange(uint8_t(writerIdx | 4u), std::memory_order_acq_rel);
        writerIdx = uint8_t(prev & 3u);
    }

    void publishEmpty(uint64_t phase, uint64_t worldSerial) {
        SnapshotData &dst = slots[writerIdx];
        dst.phase = phase;
        dst.worldSerial = worldSerial;
        std::memset(dst.clip, 0, sizeof(dst.clip));
        dst.count = 0;
        uint8_t prev = state.exchange(uint8_t(writerIdx | 4u), std::memory_order_acq_rel);
        writerIdx = uint8_t(prev & 3u);
    }

    const SnapshotData &acquire() {
        uint8_t cur = state.load(std::memory_order_acquire);
        if (cur & 4u) {
            uint8_t prev = state.exchange(readerIdx, std::memory_order_acq_rel);
            readerIdx = uint8_t(prev & 3u);
        }
        return slots[readerIdx];
    }
};

inline void buildFrustum6(const float clip[4][4], Check &sides, Check &nf) {
    Shadows::Region s{};
    for (int j = 0; j < 4; ++j) {
        float sign = (j & 1) ? 1.f : -1.f;
        int row = j / 2;
        for (int k = 0; k < 4; ++k) s.planes[j][k] = clip[3][k] + sign * clip[row][k];
        float len = std::sqrt(s.planes[j][0] * s.planes[j][0] + s.planes[j][1] * s.planes[j][1]
                            + s.planes[j][2] * s.planes[j][2]);
        s.planes[j][3] += 0.02f * len;
    }
    sides.build(s);

    Shadows::Region d{};
    for (int j = 0; j < 2; ++j) {
        float sign = j == 0 ? 1.f : -1.f; // 0 = near (w + z), 1 = far (w - z)
        float p[4];
        for (int k = 0; k < 4; ++k) p[k] = clip[3][k] + sign * clip[2][k];
        float len = std::sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2]);
        p[3] += 0.02f * len;
        std::memcpy(d.planes[j], p, sizeof(p));
        std::memcpy(d.planes[j + 2], p, sizeof(p));
    }
    nf.build(d);
}

inline bool clipMatches(const float a[4][4], const float b[4][4], float eps = 1e-3f) {
    for (int r = 0; r < 4; ++r)
        for (int c = 0; c < 4; ++c)
            if (std::abs(a[r][c] - b[r][c]) > eps) return false;
    return true;
}

// Bulk SSE2 6-plane frustum + analytical wall-shadow box culling.
// boxes: count * 6 floats [cx, cy, cz, ex, ey, ez] relative to camera.
// flags: count bytes (CULL_ALLOW_WALL, CULL_IGNORE_FRUSTUM).
// outVis: count bytes (VIS_FRUSTUM_CULLED, VIS_WALL_OCCLUDED, VIS_VISIBLE).
// viewProj16: OpenGL column-major P * M matrix (ClippingHelper.clippingMatrix).
inline void cullBoxes(const float *boxes, const uint8_t *flags, uint8_t *outVis, int count,
                      const float *viewProj16, const SnapshotData *snapshot, bool allowWalls) {
    if (count <= 0) return;
    float clip[4][4];
    float maxAbs = 0.f;
    for (int r = 0; r < 4; ++r) {
        for (int c = 0; c < 4; ++c) {
            float v = viewProj16[4 * c + r];
            if (!std::isfinite(v)) {
                std::memset(outVis, VIS_VISIBLE, size_t(count));
                return;
            }
            clip[r][c] = v;
            maxAbs = std::max(maxAbs, std::abs(v));
        }
    }
    if (maxAbs < 1e-6f) {
        std::memset(outVis, VIS_VISIBLE, size_t(count));
        return;
    }

    Check sides, nf;
    buildFrustum6(clip, sides, nf);

    const int wallCount = (allowWalls && snapshot && snapshot->count > 0 && clipMatches(snapshot->clip, clip))
            ? std::min(snapshot->count, Shadows::LIMIT) : 0;
    const Check *walls = wallCount > 0 ? snapshot->walls : nullptr;

    for (int i = 0; i < count; ++i) {
        const float *src = boxes + size_t(i) * 6;
        Box b{{src[0], src[1], src[2]}, {src[3], src[4], src[5]}};
        if (!std::isfinite(b.center[0]) || !std::isfinite(b.center[1]) || !std::isfinite(b.center[2]) ||
            !(b.extent[0] >= 0.f && b.extent[1] >= 0.f && b.extent[2] >= 0.f) ||
            !std::isfinite(b.extent[0]) || !std::isfinite(b.extent[1]) || !std::isfinite(b.extent[2])) {
            outVis[i] = VIS_VISIBLE;
            continue;
        }
        uint8_t flag = flags[i];
        if (!(flag & CULL_IGNORE_FRUSTUM)) {
            if (sides.classify(b) < 0 || nf.classify(b) < 0) {
                outVis[i] = VIS_FRUSTUM_CULLED;
                continue;
            }
        }
        uint8_t vis = VIS_VISIBLE;
        if (wallCount > 0 && (flag & CULL_ALLOW_WALL)) {
            for (int w = 0; w < wallCount; ++w) {
                if (walls[w].test<true>(b) > 0) {
                    vis = VIS_WALL_OCCLUDED;
                    break;
                }
            }
        }
        outVis[i] = vis;
    }
}

// The command thread alone reads and writes the sweep. Pages remain
// immutable until the render thread drains the recorder on update.
struct Sweep {
    uint64_t serial{}, quads{}, rejected{}, checked{}, builds{}, panels{}, splits{};
    Shadows shadows{};
    Check tests[Shadows::LIMIT], frustum;
    bool stale{};
};

struct View {
    Sweep *sweep;
    uint64_t serial;
    float model[16], projection[16];
    int width, height;
    bool write, back;
    OcclusionSnapshot *snapshot{};
    uint64_t worldSerial{};
};

struct Job {
    const View *view;
    const Coverage *data;
    int firstVertex;
    float origin[3];
    void draw(VkCommandBuffer cmd, PFN_vkCmdDrawMultiIndexedEXT multi, const VkMultiDrawIndexedInfoEXT *input,
              uint32_t count, uint32_t base) const {
        auto issue = [&](const VkMultiDrawIndexedInfoEXT *list, uint32_t n) {
            if (n) multi(cmd, n, list, 1, base, sizeof(*list), nullptr);
        };
        Sweep &s = *view->sweep;
        Shadows &sh = s.shadows;
        bool updated = false;
        if (s.serial != view->serial) {
            s.serial = view->serial;
            sh.clear();
            updated = true;
        }
        if (!sh.setup(view->model, view->projection, view->width, view->height)) {
            if (view->snapshot && view->write && updated)
                view->snapshot->publishEmpty(view->serial, view->worldSerial);
            issue(input, count);
            return;
        }
        // Every contributor is fully submitted, opaque, depth-writing,
        // unblended and unscissored. Within one such draw a contributor
        // can itself be dropped only behind a strictly nearer surface.
        if (view->write && data->panels) {
            const Piece *part = nullptr;
            for (uint32_t i = 0; i < count; ++i) {
                int first = (input[i].vertexOffset - firstVertex) / 4;
                int last = first + input[i].indexCount / 6;
                if (!part || first < part->first || last > part->end) part = data->find(first, last);
                if (part) for (const auto &p : part->surfaces) {
                    if (p.first >= first && p.end <= last) {
                        sh.add(p, origin, view->back);
                        ++s.panels;
                    }
                }
            }
            s.stale = true;
        }
        s.frustum.frustum(sh.clip);
        if (s.stale && sh.n) {
            ++s.builds;
            for (int i = 0; i < sh.n; ++i) s.tests[i].build(sh.regions[i]);
            s.stale = false;
            updated = true;
        }
        if (view->snapshot && view->write && updated)
            view->snapshot->publish(view->serial, view->worldSerial, sh.clip, s.frustum, sh.n, s.tests);
        // No dynamic allocation on the recorder. If splitting exceeds
        // the driver's minimum supported limit, keep the original ranges.
        VkMultiDrawIndexedInfoEXT tmp[1024];
        int n = 0, skipped = 0, total = 0;
        auto append = [&](int first, int last) {
            if (n == 1024) return false;
            tmp[n++] = {0, uint32_t((last - first)*6), firstVertex + first*4};
            return true;
        };
        const Piece *part = nullptr;
        unsigned mask = 0;
        bool whole = false, fringe = false;
        for (uint32_t i = 0; i < count; ++i) {
            int first = (input[i].vertexOffset - firstVertex) / 4;
            int last = first + input[i].indexCount / 6;
            total += last - first;
            if (!part || first < part->first || last > part->end) {
                part = data->find(first, last);
                mask = 0;
                whole = false;
                fringe = false;
                if (part) {
                    Box bounds = part->whole.offset(origin);
                    int visible = s.frustum.classify(bounds);
                    whole = visible < 0;
                    fringe = visible == 0;
                    for (int j = 0; !whole && j < sh.n; ++j) {
                        int state = s.tests[j].test<true>(bounds);
                        if (state > 0) { whole = true; break; }
                        if (!state) mask |= 1u << j;
                    }
                }
            }
            if (whole) {
                skipped += last - first;
                continue;
            }
            int start = first;
            if (mask || fringe) {
                for (int j = (first - part->first)/PER; j*PER + part->first < last; ++j) {
                    const Box b = part->boxes[j].offset(origin);
                    ++s.checked;
                    bool hidden = fringe && s.frustum.classify(b) < 0;
                    for (unsigned m = mask; !hidden && m; m &= m - 1)
                        hidden = s.tests[__builtin_ctz(m)].test<false>(b);
                    if (!hidden) continue;
                    int begin = std::max(first, j*PER + part->first);
                    if (start < begin && !append(start, begin)) return issue(input, count);
                    start = std::min(last, j*PER + part->first + PER);
                    skipped += start - begin;
                }
            }
            if (start < last && !append(start, last)) return issue(input, count);
        }
        s.quads += total;
        s.rejected += skipped;
        s.splits += n;
        issue(tmp, n);
    }
};
} // namespace terrain::occlusion
