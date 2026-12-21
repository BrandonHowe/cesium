#include "ring.hpp"
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

namespace {
int checks = 0;

void require(bool ok, const char *what) {
    ++checks;
    if (!ok) {
        std::fprintf(stderr, "RingTest failed: %s\n", what);
        std::exit(1);
    }
}

void near(float expected, float actual, const char *what) {
    ++checks;
    if (!(std::fabs(expected - actual) <= 1e-5f)) {
        std::fprintf(stderr, "RingTest failed: %s expected %.6f got %.6f\n", what, expected, actual);
        std::exit(1);
    }
}

void pushBytes(std::vector<uint8_t> &buf, const void *src, size_t n) {
    const auto *p = static_cast<const uint8_t *>(src);
    buf.insert(buf.end(), p, p + n);
}

void pushI32(std::vector<uint8_t> &buf, int32_t v) { pushBytes(buf, &v, 4); }
void pushF32(std::vector<uint8_t> &buf, float v) { pushBytes(buf, &v, 4); }

void testDecodeStateDelta() {
    using namespace terrain::ring;
    std::vector<uint8_t> payload;
    pushI32(payload, 0x12345);                                // SD_ENABLE
    float col[4] = {0.1f, 0.2f, 0.3f, 0.4f};
    pushBytes(payload, col, 16);                              // SD_COLOR
    float lm[2] = {120.f, 240.f};
    pushBytes(payload, lm, 8);                                // SD_LIGHT_COORD
    float norm[3] = {0.f, 0.6f, 0.8f};
    pushBytes(payload, norm, 12);                             // SD_NORMAL
    pushI32(payload, 77);                                     // SD_TEX0
    pushI32(payload, 88);                                     // SD_TEX1
    pushI32(payload, 0x0204); pushF32(payload, 0.25f);        // SD_ALPHA
    pushI32(payload, 0x0203); pushI32(payload, 0);            // SD_DEPTH
    pushI32(payload, 0x0404); pushI32(payload, 0x0900);       // SD_CULL
    int32_t bl[5] = {1, 2, 3, 4, 0x1506};
    pushBytes(payload, bl, 20);                               // SD_BLEND
    pushI32(payload, 0x5);                                    // SD_COLOR_MASK
    pushI32(payload, 0x8570); pushI32(payload, 0x8575);
    float envc[4] = {1.f, 0.f, 0.f, 0.3f};
    pushBytes(payload, envc, 16);                             // SD_TEX_ENV
    float lights[12] = {0.2f, 0.2f, 0.2f, 1.f, 0.f, 1.f, 0.f, 0.6f, 0.f, -1.f, 0.f, 0.4f};
    pushBytes(payload, lights, 48);                           // SD_LIGHTS
    pushI32(payload, 0x2601);
    float fog[8] = {0.5f, 0.6f, 0.7f, 1.f, 10.f, 100.f, 0.01f, 1.f};
    pushBytes(payload, fog, 32);                              // SD_FOG
    int32_t vpsc[8] = {0, 0, 1920, 1080, 10, 20, 300, 400};
    pushBytes(payload, vpsc, 32);
    pushF32(payload, 2.5f); pushF32(payload, -1.f); pushF32(payload, -2.f); // SD_VIEWPORT
    pushI32(payload, 0x02010101);                             // SD_TEXGEN modes
    float tgp[16] = {1,0,0,0, 0,0,1,0, 0,0,0,1, 0,1,0,-4.25f};
    pushBytes(payload, tgp, 64);                              // SD_TEXGEN planes
    float m[16];
    for (int i = 0; i < 16; ++i) m[i] = float(i + 1);
    pushBytes(payload, m, 64);                                // SD_PROJECTION
    for (int i = 0; i < 16; ++i) m[i] = float(i + 101);
    pushBytes(payload, m, 64);                                // SD_TEX_MAT0
    for (int i = 0; i < 16; ++i) m[i] = float(i + 201);
    pushBytes(payload, m, 64);                                // SD_TEX_MAT1

    require(payload.size() == MAX_STATE_DELTA_BYTES - 4, "Full delta payload matches MAX_STATE_DELTA_BYTES - 4");

    RingState st{};
    const uint8_t *ptr = payload.data();
    const uint8_t *end = payload.data() + payload.size();
    require(decodeStateDelta(st, SD_ALL, ptr, end), "Full delta decodes cleanly");
    require(ptr == end, "All delta bytes consumed");

    require(st.enable == 0x12345, "enable");
    near(0.3f, st.color[2], "color[2]");
    near(240.f, st.lightTexCoord[1], "lightTexCoord[1]");
    near(0.8f, st.normal[2], "normal[2]");
    require(st.boundTex[0] == 77 && st.boundTex[1] == 88, "boundTex");
    require(st.alphaFunc == 0x0204, "alphaFunc");
    near(0.25f, st.alphaRef, "alphaRef");
    require(st.depthFunc == 0x0203 && st.depthMask == 0, "depth");
    require(st.cullMode == 0x0404 && st.frontFace == 0x0900, "cull");
    require(st.blendSrc == 1 && st.blendDst == 2 && st.blendSrcA == 3 && st.blendDstA == 4 && st.logicOp == 0x1506, "blend");
    require(st.colorMask == 5, "colorMask");
    require(st.texEnvMode == 0x8570 && st.texEnvCombineRgb == 0x8575, "texEnv");
    near(0.3f, st.texEnvColor[3], "texEnvColor");
    near(0.6f, st.light0[3], "light0[3]");
    near(0.4f, st.light1[3], "light1[3]");
    require(st.fogMode == 0x2601, "fogMode");
    near(100.f, st.fogParams[1], "fogEnd");
    require(st.viewport[2] == 1920 && st.scissor[3] == 400, "vp/sc");
    near(2.5f, st.lineWidth, "lineWidth");
    near(-1.f, st.polyFactor, "polyFactor");
    near(-2.f, st.polyUnits, "polyUnits");
    require(st.texGenModes == 0x02010101u, "texGenModes");
    near(1.f, st.texGenPlanes[0][0], "texGenPlanes[0][0]");
    near(1.f, st.texGenPlanes[1][2], "texGenPlanes[1][2]");
    near(1.f, st.texGenPlanes[2][3], "texGenPlanes[2][3]");
    near(-4.25f, st.texGenPlanes[3][3], "texGenPlanes[3][3]");
    near(16.f, st.projection[15], "projection[15]");
    near(116.f, st.texMatrix0[15], "texMatrix0[15]");
    near(216.f, st.texMatrix1[15], "texMatrix1[15]");

    // Truncated buffer must return false.
    const uint8_t *tptr = payload.data();
    require(!decodeStateDelta(st, SD_ALL, tptr, payload.data() + payload.size() - 4), "Truncated delta rejected");
}

void testPoseMatrixAndBatchExecute() {
    using namespace terrain::ring;
    PoseParent parents[2]{};
    // Parent 0: identity translated by (1, 2, 3)
    float id[16] = {1,0,0,0, 0,1,0,0, 0,0,1,0, 1,2,3,1};
    std::memcpy(parents[0].m, id, 64);
    // Parent 1: uniform scale 2
    float sc[16] = {2,0,0,0, 0,2,0,0, 0,0,2,0, 0,0,0,1};
    std::memcpy(parents[1].m, sc, 64);

    PoseTemplate templates[2]{};
    templates[0].color[0] = 1.f; templates[0].color[3] = 1.f;
    templates[0].meta[0] = 0x00070011u;
    templates[0].params[0] = 240.f;
    templates[1].color[1] = 0.5f; templates[1].color[3] = 1.f;
    templates[1].meta[0] = 0x00090001u;
    templates[1].params[1] = 128.f;

    PoseTask tasks[3]{};
    // Task 0 -> slot 1, hasPose = 1, pure translation
    tasks[0] = {1, 0, 0, 0x0040u, 1, 4.f, 5.f, 6.f, 0.f, 0.f, 0.f};
    // Task 1 -> slot 3, hasPose = 0 (direct parent copy)
    tasks[1] = {3, 1, 1, 0x0008u, 0, 99.f, 99.f, 99.f, 1.f, 2.f, 3.f};
    // Task 2 -> slot 0, hasPose = 1, 90-degree yaw rotation on identity
    tasks[2] = {0, 1, 0, 0x0004u, 1, 0.f, 0.f, 0.f, 0.f, 1.5707963f, 0.f};

    struct OutInst {
        float model[16];
        PoseTemplate body;
    };
    static_assert(sizeof(OutInst) == 128);
    OutInst out[4]{};
    // Sentinel in untouched slot 2.
    out[2].body.meta[0] = 0xDEADBEEFu;

    executePoseTasks(reinterpret_cast<uint8_t *>(out), tasks, 3, parents, templates);

    // Slot 2 untouched.
    require(out[2].body.meta[0] == 0xDEADBEEFu, "Untouched slot preserved");

    // Slot 1: parent(1,2,3) + T(4,5,6) = (5,7,9), meta[0] OR'd with 0x40.
    near(5.f, out[1].model[12], "slot 1 tx");
    near(7.f, out[1].model[13], "slot 1 ty");
    near(9.f, out[1].model[14], "slot 1 tz");
    require(out[1].body.meta[0] == (0x00070011u | 0x0040u), "slot 1 meta[0] flags");
    near(240.f, out[1].body.params[0], "slot 1 params[0]");

    // Slot 3: direct copy of parent 1 (ignores x/y/z/angles because hasPose == 0).
    near(2.f, out[3].model[0], "slot 3 sx");
    near(0.f, out[3].model[12], "slot 3 tx");
    require(out[3].body.meta[0] == (0x00090001u | 0x0008u), "slot 3 meta[0] flags");
    near(128.f, out[3].body.params[1], "slot 3 params[1]");

    // Slot 0: scale 2 rotated 90 deg around Y -> col 0 becomes (0,0,-2,0), col 2 becomes (2,0,0,0).
    near(0.f, out[0].model[0], "slot 0 m[0]");
    near(-2.f, out[0].model[2], "slot 0 m[2]");
    near(2.f, out[0].model[8], "slot 0 m[8]");
    near(0.f, out[0].model[10], "slot 0 m[10]");
    require(out[0].body.meta[0] == (0x00070011u | 0x0004u), "slot 0 meta[0] flags");
}
} // namespace

int main() {
    testDecodeStateDelta();
    testPoseMatrixAndBatchExecute();
    std::printf("RingTest: %d checks passed\n", checks);
    return 0;
}
