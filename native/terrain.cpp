#include "terrain_client_NativeBridge.h"
#include <array>
#include <cstdint>
#include <cstring>
#include <emmintrin.h>
#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#else
#include <dlfcn.h>
#endif

namespace {
constexpr int maxQuads = 16384;
constexpr int maxBatch = 1024;
constexpr int pageQuads = 65536;
constexpr int stride = 28;
constexpr unsigned triangles = 0x0004;
constexpr unsigned unsignedShort = 0x1403;

using MultiDraw = void (*)(unsigned, const int*, unsigned, const void* const*, int, const int*);
MultiDraw multiDraw = nullptr;
#ifndef _WIN32
void* glLibrary = nullptr;
#endif

void invalid(JNIEnv* env, const char* message) {
    jclass type = env->FindClass("java/lang/IllegalArgumentException");
    if (type) env->ThrowNew(type, message);
}

constexpr int quadBytes = 4 * stride;

// Only classify convex, axis-aligned quads inside the section. Both possible
// diagonals must wind the same way. Irregular models remain in the visible run.
unsigned facing(const unsigned char* quad) {
    float p[4][3];
    for (int v = 0; v < 4; ++v) std::memcpy(p[v], quad + v * stride, sizeof p[v]);
    for (int a = 0; a < 3; ++a) {
        if (!(p[0][a] >= 0 && p[0][a] <= 16 && p[0][a] == p[1][a]
                && p[0][a] == p[2][a] && p[0][a] == p[3][a])) continue;
        const int b = (a + 1) % 3, c = (a + 2) % 3;
        bool negative = true, positive = true;
        for (int v = 0; v < 4; ++v) {
            const auto* q = p[(v+1) % 4];
            const auto* r = p[(v+2) % 4];
            const float cross = (q[b] - p[v][b]) * (r[c] - p[v][c])
                              - (q[c] - p[v][c]) * (r[b] - p[v][b]);
            positive &= cross > 0.00001f;
            negative &= cross < -0.00001f;
        }
        if (positive || negative) return 1u << (2 * a + int(negative));
    }
    return 0;
}
}

JNIEXPORT jlong JNICALL Java_terrain_client_NativeBridge_partition(
        JNIEnv* env, jclass, jobject input, jobject output, jint bytes, jint x, jint y, jint z, jint mask, jintArray directions) {
    if (!input || !output || bytes <= 0 || bytes % quadBytes != 0 || bytes > maxQuads * quadBytes
            || env->GetDirectBufferCapacity(input) < bytes || env->GetDirectBufferCapacity(output) < bytes) {
        invalid(env, "Invalid terrain vertex buffer");
        return 0;
    }
    auto* src = static_cast<const unsigned char*>(env->GetDirectBufferAddress(input));
    auto* dst = static_cast<unsigned char*>(env->GetDirectBufferAddress(output));
    if (!src || !dst || src == dst) {
        invalid(env, "Expected two direct buffers");
        return 0;
    }
    // The two-run layout is sufficient for the OpenGL path. Vulkan can
    // reselect the seven runs every frame, without another vertex upload.
    std::array<unsigned char, maxQuads> group;
    // The extended table stores a suffix for every block plane of each
    // facing. One extra bin holds arbitrary quads such as crossed plants.
    constexpr int planes = 17, runs = 1 + 6 * planes, words = 7 + 6 * planes;
    bool finer = directions && env->GetArrayLength(directions) >= words;
    int next[runs]{};
    const int count = bytes / quadBytes;
    unsigned required = 0;
    int visible = count;
    if (directions && env->GetArrayLength(directions) < 7) {
        invalid(env, "Invalid face range table");
        return 0;
    }
    if (directions || mask) {
        int sizes[runs]{};
        for (int i = 0; i < count; ++i) {
            unsigned bit = facing(src + i * quadBytes);
            unsigned hidden = bit & mask;
            required |= hidden;
            visible -= int(hidden != 0);
            unsigned index = directions ? unsigned(__builtin_ffs(int(bit))) : unsigned(hidden != 0);
            if (finer && index) {
                unsigned face = index - 1;
                float p;
                std::memcpy(&p, src + i * quadBytes + (face / 2) * 4, sizeof(p));
                // A +X face is visible on its +X side. Use distance from
                // the opposite wall for the -X faces, likewise for Y and Z.
                unsigned plane = unsigned((face & 1) ? 16.f - p : p);
                index = 1 + face * planes + plane;
            }
            group[i] = static_cast<unsigned char>(index);
            ++sizes[index];
        }
        if (directions) {
            // At upload the selected sides form one contiguous span. Keep
            // winding and texture order stable within each direction.
            jint ends[words];
            int end = 0, out = 0;
            for (int hidden = 0; hidden < 2; ++hidden) {
                for (int i = 0; i < 7; ++i) {
                    int bit = i ? 1 << (i - 1) : 0;
                    if (int((bit & mask) != 0) != hidden) continue;
                    if (finer && i) {
                        // Nearest planes first. Each visible portion remains
                        // contiguous, and ties retain the original order.
                        for (int plane = planes - 1; plane >= 0; --plane) {
                            int bucket = 1 + (i - 1) * planes + plane;
                            ends[6 + bucket] = next[bucket] = end;
                            end += sizes[bucket];
                        }
                    } else {
                        next[i] = end;
                        end += sizes[i];
                    }
                    ends[out++] = (end << 6) | bit;
                }
            }
            env->SetIntArrayRegion(directions, 0, finer ? words : 7, ends);
            if (env->ExceptionCheck()) return 0;
        } else next[1] = visible;
    }
    constexpr float scale = 1.000001f;
    const auto multiplier = _mm_set1_ps(scale);
    const auto bias = _mm_set1_ps(8.f * scale - 8.f);
    const auto offset = _mm_set_ps(0.f, float(z), float(y), float(x));
    const auto xyz = _mm_set_epi32(0, -1, -1, -1);
    for (int i = 0; i < count; ++i) {
        const int slot = directions || mask ? next[group[i]]++ : i;
        for (int v = 0; v < 4; ++v) {
            const auto* from = src + i * quadBytes + v * stride;
            auto* to = dst + slot * quadBytes + v * stride;
            // Packed RGBA can encode a NaN, so mask it before doing arithmetic.
            const auto raw = _mm_loadu_si128(reinterpret_cast<const __m128i*>(from));
            const auto pos = _mm_castsi128_ps(_mm_and_si128(raw, xyz));
            const auto moved = _mm_add_ps(_mm_add_ps(_mm_mul_ps(pos, multiplier), bias), offset);
            const auto data = _mm_or_si128(_mm_and_si128(_mm_castps_si128(moved), xyz), _mm_andnot_si128(xyz, raw));
            _mm_storeu_si128(reinterpret_cast<__m128i*>(to), data);
            std::memcpy(to + 16, from + 16, 12);
        }
    }
    return (jlong(required) << 32) | visible;
}

// LWJGL 2 has no glMultiDrawElementsBaseVertex binding. Resolve the system GL dispatch
// entry once, and only call it from the thread with the active client context.
JNIEXPORT jboolean JNICALL Java_terrain_client_NativeBridge_initMultiDraw(JNIEnv*, jclass) {
#ifdef _WIN32
    // A WGL entry point belongs to the current context, which the game never replaces.
    auto entry = reinterpret_cast<intptr_t>(wglGetProcAddress("glMultiDrawElementsBaseVertex"));
    // Some drivers return small integers instead of null for a missing function.
    if (entry > 3 && entry != -1) multiDraw = reinterpret_cast<MultiDraw>(entry);
#else
    if (!glLibrary) glLibrary = dlopen("libGL.so.1", RTLD_LAZY | RTLD_LOCAL);
    if (glLibrary) multiDraw = reinterpret_cast<MultiDraw>(dlsym(glLibrary, "glMultiDrawElementsBaseVertex"));
#endif
    return multiDraw != nullptr;
}

JNIEXPORT void JNICALL Java_terrain_client_NativeBridge_draw(
        JNIEnv* env, jclass, jintArray ranges, jint length, jint capacity) {
    if (!multiDraw || !ranges || capacity <= 0 || capacity > pageQuads || length < 1 || length > maxBatch
            || env->GetArrayLength(ranges) < 2 * length) {
        invalid(env, "Invalid terrain draw list");
        return;
    }
    std::array<jint, 2 * maxBatch> pairs;
    std::array<int, maxBatch> counts;
    static constexpr std::array<const void*, maxBatch> offsets{};
    std::array<int, maxBatch> bases;
    env->GetIntArrayRegion(ranges, 0, length * 2, pairs.data());
    if (env->ExceptionCheck()) return;
    for (int i = 0; i < length; ++i) {
        const int first = pairs[2 * i], quads = pairs[2 * i + 1];
        if (first < 0 || first >= capacity || quads <= 0 || quads > maxQuads || quads > capacity - first) {
            invalid(env, "Out of range terrain indices");
            return;
        }
        counts[i] = quads * 6;
        bases[i] = first * 4;
    }
    multiDraw(triangles, counts.data(), unsignedShort, offsets.data(), length, bases.data());
}
