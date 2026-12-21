#include "backend.hpp"
#include "terrain_vulkan_Vulkan.h"
#include <thread>

namespace {
using namespace terrain;
std::unique_ptr<Renderer> instance;
std::thread::id mainThread;

Renderer &gpu() {
    require(instance && std::this_thread::get_id() == mainThread, "Vulkan outside render thread");
    return *instance;
}
void failure(JNIEnv *env, const std::exception &error) {
    if (env->ExceptionCheck()) return;
    auto type = env->FindClass("java/lang/IllegalStateException");
    if (type) env->ThrowNew(type, (std::string("Vulkan failure: ") + error.what()).c_str());
}
template<class F> void call(JNIEnv *env, F fn) {
    try { fn(); }
    catch (const std::exception &e) { failure(env, e); }
}
void *direct(JNIEnv *env, jobject buffer, int64_t elements) {
    require(buffer && elements >= 0 && env->GetDirectBufferCapacity(buffer) >= elements,
            "Short or non-direct render buffer");
    auto *ptr = env->GetDirectBufferAddress(buffer);
    require(ptr, "Missing render buffer");
    return ptr;
}
}
namespace {
struct StringView {
    JNIEnv *env;
    jstring string;
    const char *value;
    StringView(JNIEnv *e, jstring s) : env(e), string(s), value(s ? e->GetStringUTFChars(s, nullptr) : nullptr) {
        require(value, "Missing shader string");
    }
    ~StringView() { env->ReleaseStringUTFChars(string, value); }
};
}

#define JAVA(name) Java_terrain_vulkan_Vulkan_##name
// Windows declares jint as long, also 32 bits. JNI copies arrays bytewise.
static_assert(sizeof(jint) == sizeof(int32_t), "32-bit jint");

JNIEXPORT jstring JNICALL JAVA(open)(JNIEnv *env, jclass, jlong display, jlong window, jboolean vsync,
                                   jboolean threaded, jboolean timing, jboolean swap, jboolean compact,
                                   jboolean submit, jboolean hostMulti, jboolean tune, jboolean materials, jboolean cull) {
    jstring result = nullptr;
    call(env, [&] {
        require(!instance, "Vulkan already initialized");
        auto renderer = std::make_unique<Renderer>();
        auto name = renderer->init(uint64_t(display), uint64_t(window), vsync, swap, compact, hostMulti, materials, cull);
        if (timing) renderer->enableTiming();
        if (tune) renderer->tuneStreams();
        if (threaded) renderer->startRecorder(submit);
        result = env->NewStringUTF(name.c_str());
        if (result) {
            mainThread = std::this_thread::get_id();
            instance = std::move(renderer);
        }
    });
    return result;
}
JNIEXPORT void JNICALL JAVA(initShadow)(JNIEnv *env, jclass, jobject stateBuf, jboolean audit) {
    call(env, [&] {
        const auto *ptr = static_cast<const uint8_t *>(direct(env, stateBuf, shadow::STATE_BYTES));
        gpu().initShadow(ptr, audit != JNI_FALSE);
    });
}
JNIEXPORT void JNICALL JAVA(initRing)(JNIEnv *env, jclass, jobject ringBuf, jboolean asyncPose) {
    call(env, [&] {
        jlong cap = ringBuf ? env->GetDirectBufferCapacity(ringBuf) : 0;
        const auto *ptr = static_cast<const uint8_t *>(direct(env, ringBuf, cap));
        gpu().initRing(ptr, size_t(cap), asyncPose != JNI_FALSE);
    });
}
JNIEXPORT void JNICALL JAVA(submitRing)(JNIEnv *env, jclass, jint bytes) {
    call(env, [&] {
        require(bytes >= 0, "Negative ring submission");
        gpu().submitRing(size_t(bytes));
    });
}
JNIEXPORT void JNICALL JAVA(reconfigure)(JNIEnv *env, jclass, jlong display, jlong window, jboolean vsync) {
    call(env, [&] { gpu().reconfigure(uint64_t(display), uint64_t(window), vsync); });
}
JNIEXPORT void JNICALL JAVA(close)(JNIEnv *env, jclass) {
    call(env, [] { gpu(); instance.reset(); });
}
JNIEXPORT void JNICALL JAVA(sky)(JNIEnv *env, jclass, jboolean start, jboolean reuse) {
    call(env, [=] { gpu().sky(start, reuse); });
}
JNIEXPORT jlong JNICALL JAVA(terrainRestores)(JNIEnv *env, jclass) {
    jlong result{};
    call(env, [&] { result = jlong(gpu().terrainRestores()); });
    return result;
}
JNIEXPORT void JNICALL JAVA(mark)(JNIEnv *env, jclass, jint id) {
    call(env, [=] { gpu().mark(id); });
}
JNIEXPORT jstring JNICALL JAVA(timing)(JNIEnv *env, jclass, jboolean details) {
    jstring result = nullptr;
    call(env, [&] { result = env->NewStringUTF(gpu().timing(details).c_str()); });
    return result;
}
JNIEXPORT void JNICALL JAVA(present)(JNIEnv *env, jclass, jboolean retain) {
    call(env, [=] { gpu().present(retain); });
}
JNIEXPORT void JNICALL JAVA(nativeDrain)(JNIEnv *env, jclass) {
    call(env, [] { gpu().drain(); });
}
JNIEXPORT void JNICALL JAVA(primaryTexture)(JNIEnv *env, jclass, jint id) {
    call(env, [&] { gpu().setPrimary(id); });
}
JNIEXPORT void JNICALL JAVA(target)(JNIEnv *env, jclass, jint id, jint w, jint h, jboolean depth) {
    call(env, [&] { gpu().selectTarget(id, w, h, depth); });
}
JNIEXPORT void JNICALL JAVA(compiler)(JNIEnv *env, jclass, jstring path) {
    call(env, [&] { gpu().compiler(StringView(env, path).value); });
}
JNIEXPORT void JNICALL JAVA(compile)(JNIEnv *env, jclass, jint id, jstring vertex, jstring fragment,
                                     jintArray uniforms, jintArray samplers) {
    call(env, [&] {
        require(uniforms && samplers && env->GetArrayLength(uniforms) == 26 && env->GetArrayLength(samplers) == 2,
                "Invalid program interface");
        GLint u[26], s[2];
        env->GetIntArrayRegion(uniforms, 0, 26, reinterpret_cast<jint *>(u));
        env->GetIntArrayRegion(samplers, 0, 2, reinterpret_cast<jint *>(s));
        StringView v(env, vertex), f(env, fragment);
        gpu().compile(id, v.value, f.value, u, s);
    });
}
JNIEXPORT void JNICALL JAVA(program)(JNIEnv *env, jclass, jint id) {
    call(env, [&] { gpu().useProgram(id); });
}
JNIEXPORT void JNICALL JAVA(releaseProgram)(JNIEnv *env, jclass, jint id) {
    call(env, [&] { gpu().releaseProgram(id); });
}
JNIEXPORT void JNICALL JAVA(clear)(JNIEnv *env, jclass, jint mask, jboolean shadowed) {
    call(env, [&] { gpu().clear(mask, shadowed != JNI_FALSE); });
}
JNIEXPORT jboolean JNICALL JAVA(quads)(JNIEnv *env, jclass, jobject src, jint stride, jint count, jint mask) {
    bool ok = false;
    call(env, [&] {
        auto *data = static_cast<const uint8_t *>(direct(env, src, int64_t(stride) * count));
        ok = gpu().quads(data, stride, count, mask);
    });
    return ok;
}
JNIEXPORT void JNICALL JAVA(arrays)(JNIEnv *env, jclass, jint mode, jint first, jint count, jint mask) {
    call(env, [&] { gpu().changes(mask); gpu().arrays(mode, first, count); });
}
JNIEXPORT void JNICALL JAVA(immediate)(JNIEnv *env, jclass, jint mode, jobject data, jint count, jint mask, jboolean colored) {
    call(env, [&] {
        gpu().changes(mask);
        gpu().immediate(mode, static_cast<uint8_t *>(direct(env, data, int64_t(count) * 24)), count, colored);
    });
}
JNIEXPORT void JNICALL JAVA(listBegin)(JNIEnv *env, jclass, jint id) {
    call(env, [&] { gpu().listBegin(id); });
}
JNIEXPORT void JNICALL JAVA(listEnd)(JNIEnv *env, jclass) {
    call(env, [] { gpu().listEnd(); });
}
JNIEXPORT void JNICALL JAVA(pose)(JNIEnv *env, jclass, jint id, jfloat x, jfloat y, jfloat z,
                                   jfloat pitch, jfloat yaw, jfloat roll, jint texture, jint flags, jint mask) {
    call(env, [&] {
        auto &renderer = gpu();
        renderer.changes(mask, texture, flags);
        renderer.pose(id, x, y, z, pitch, yaw, roll);
        renderer.changes(0);
    });
}
JNIEXPORT jboolean JNICALL JAVA(replayPlate)(JNIEnv *env, jclass, jint dim, jint bright, jint texture,
                                            jint half, jint y, jint mask) {
    jboolean result = JNI_FALSE;
    call(env, [&] {
        gpu().changes(mask);
        result = gpu().replayPlate(dim, bright, texture, half, y);
    });
    return result;
}
JNIEXPORT void JNICALL JAVA(listPlay)(JNIEnv *env, jclass, jint id, jint mask) {
    call(env, [&] { gpu().changes(mask); gpu().listPlay(id); });
}
JNIEXPORT void JNICALL JAVA(listDelete)(JNIEnv *env, jclass, jint id, jint count) {
    call(env, [&] { gpu().listDelete(id, count); });
}
JNIEXPORT void JNICALL JAVA(forgetBuffer)(JNIEnv *env, jclass, jint id) {
    call(env, [&] { gpu().forgetBuffer(id); });
}
JNIEXPORT void JNICALL JAVA(forget)(JNIEnv *env, jclass, jint id) {
    call(env, [&] { gpu().forget(id); });
}
JNIEXPORT void JNICALL JAVA(texImage2D)(JNIEnv *env, jclass, jint id, jint level, jint internal, jint w, jint h,
                                        jint border, jint format, jint type, jobject data, jint byteOffset,
                                        jint availBytes, jint elemBytes) {
    call(env, [&] {
        const uint8_t *src = nullptr;
        size_t avail = 0;
        if (data) {
            require(byteOffset >= 0 && availBytes >= 0 && (elemBytes == 1 || elemBytes == 4),
                    "Invalid texture buffer arguments");
            jlong cap = env->GetDirectBufferCapacity(data);
            require(cap >= 0 && int64_t(byteOffset) + int64_t(availBytes) <= cap * int64_t(elemBytes),
                    "Short or non-direct texture buffer");
            auto *base = static_cast<const uint8_t *>(env->GetDirectBufferAddress(data));
            require(base, "Missing texture buffer");
            src = base + byteOffset;
            avail = size_t(availBytes);
        }
        gpu().texImage2D(GLuint(id), level, internal, w, h, border, format, type, src, avail);
    });
}
JNIEXPORT jlong JNICALL JAVA(directTexInits)(JNIEnv *env, jclass) {
    jlong result{};
    call(env, [&] { result = jlong(gpu().directTextureInits()); });
    return result;
}
JNIEXPORT jlong JNICALL JAVA(glTexReadbacks)(JNIEnv *env, jclass) {
    jlong result{};
    call(env, [&] { result = jlong(gpu().glTextureReadbacks()); });
    return result;
}
JNIEXPORT void JNICALL JAVA(filters)(JNIEnv *env, jclass, jint id, jint min, jint mag, jboolean audit) {
    call(env, [=] { gpu().filters(GLuint(id), min, mag, audit != JNI_FALSE); });
}
JNIEXPORT void JNICALL JAVA(resetSampler)(JNIEnv *env, jclass, jint id) {
    call(env, [=] { gpu().resetSampler(GLuint(id)); });
}
JNIEXPORT void JNICALL JAVA(subImage)(JNIEnv *env, jclass, jint id, jint level, jint x, jint y, jint w, jint h,
                                      jint format, jint type, jobject data, jint pos) {
    call(env, [&] {
        require(w >= 0 && h >= 0 && pos >= 0, "Negative texture region");
        const auto *source = static_cast<const uint32_t *>(direct(env, data, pos + int64_t(w) * h));
        gpu().subImage(GLuint(id), level, x, y, w, h, format, type, source + pos);
    });
}
JNIEXPORT void JNICALL JAVA(copyImage)(JNIEnv *env, jclass, jint id, jint level, jint dx, jint dy, jint x,
                                       jint y, jint w, jint h) {
    call(env, [&] { gpu().copyImage(GLuint(id), level, dx, dy, x, y, w, h); });
}
JNIEXPORT void JNICALL JAVA(nativeRead)(JNIEnv *env, jclass, jint x, jint y, jint w, jint h, jint format, jobject out) {
    call(env, [&] {
        require(w > 0 && h > 0 && w <= 65536 && h <= 65536, "Bad Vulkan readback size");
        gpu().read(x, y, w, h, format, static_cast<uint8_t *>(direct(env, out, int64_t(w) * h * 4)));
    });
}
JNIEXPORT jboolean JNICALL JAVA(nativeUpload)(JNIEnv *env, jclass, jint id, jint capacity, jint offset,
                                    jobject source, jint size, jlong budget, jint coverage) {
    jboolean result = JNI_FALSE;
    call(env, [&] { result = gpu().upload(id, capacity, offset, direct(env, source, size), size, budget, coverage); });
    return result;
}
JNIEXPORT jboolean JNICALL JAVA(nativeUploadFallback)(JNIEnv *env, jclass, jint id, jobject source, jint bytes) {
    jboolean result = JNI_FALSE;
    call(env, [&] { result = gpu().uploadFallback(id, direct(env, source, bytes), bytes); });
    return result;
}
JNIEXPORT jboolean JNICALL JAVA(nativeDrawFallback)(JNIEnv *env, jclass, jint id, jint mask) {
    jboolean result = JNI_FALSE;
    call(env, [&] {
        gpu().changes(mask);
        result = gpu().drawFallback(id);
    });
    return result;
}
JNIEXPORT void JNICALL JAVA(nativeDiscardFallback)(JNIEnv *env, jclass, jint id) {
    call(env, [&] { gpu().discardFallback(id); });
}
JNIEXPORT void JNICALL JAVA(nativeDiscard)(JNIEnv *env, jclass, jint id) {
    call(env, [&] { gpu().discard(id); });
}
JNIEXPORT jint JNICALL JAVA(defaultTerrainMiB)(JNIEnv *env, jclass) {
    jint result{};
    call(env, [&] { result = jint(gpu().defaultTerrainMiB()); });
    return result;
}
JNIEXPORT jboolean JNICALL JAVA(supportsLayers)(JNIEnv *env, jclass) {
    jboolean result = JNI_FALSE;
    call(env, [&] { result = gpu().supportsLayers(); });
    return result;
}
JNIEXPORT void JNICALL JAVA(drawLayer)(JNIEnv *env, jclass, jobject data, jint words, jboolean ordered, jint mask) {
    call(env, [&] {
        require(words >= 7 && words <= 65536, "Invalid terrain layer length");
        gpu().changes(mask);
        gpu().layer(static_cast<const int32_t *>(direct(env, data, words)), words, ordered != JNI_FALSE);
    });
}
JNIEXPORT void JNICALL JAVA(drawPage)(JNIEnv *env, jclass, jint id, jintArray data, jint count, jint mask) {
    call(env, [&] {
        require(data && count > 0 && count <= 1024 && env->GetArrayLength(data) >= count * 2,
                "Invalid Vulkan draw commands");
        gpu().changes(mask);
        std::array<int32_t, 2048> ranges;
        env->GetIntArrayRegion(data, 0, count * 2, reinterpret_cast<jint *>(ranges.data()));
        if (!env->ExceptionCheck()) gpu().terrain(id, ranges.data(), count);
    });
}
JNIEXPORT void JNICALL JAVA(nativeCullBoxes)(JNIEnv *env, jclass, jobject boxesBuf, jobject flagsBuf, jobject outVisBuf,
                                       jint count, jfloatArray viewProj16) {
    call(env, [&] {
        if (count == 0) return;
        require(count > 0 && viewProj16 && env->GetArrayLength(viewProj16) >= 16,
                "Invalid box cull arguments");
        const auto *boxes = static_cast<const float *>(direct(env, boxesBuf, int64_t(count) * 6));
        const auto *flags = static_cast<const uint8_t *>(direct(env, flagsBuf, int64_t(count)));
        auto *outVis = static_cast<uint8_t *>(direct(env, outVisBuf, int64_t(count)));
        float vp[16];
        env->GetFloatArrayRegion(viewProj16, 0, 16, vp);
        if (!env->ExceptionCheck()) gpu().cullBoxes(boxes, flags, outVis, count, vp);
    });
}
