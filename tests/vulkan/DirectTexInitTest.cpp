#include "backend.hpp"
#include <cassert>
#include <cstdio>
#include <cstring>
#include <vector>

using namespace terrain::texconv;

static void checkPixel(const uint8_t *buf, int idx, uint8_t r, uint8_t g, uint8_t b, uint8_t a) {
    const uint8_t *p = buf + idx * 4;
    assert(p[0] == r && p[1] == g && p[2] == b && p[3] == a);
}

static void testClassifyInternal() {
    assert(classifyInternal(GL_RGBA) == Internal::RGBA);
    assert(classifyInternal(GL_RGBA8) == Internal::RGBA);
    assert(classifyInternal(4) == Internal::RGBA);
    assert(classifyInternal(GL_RGB) == Internal::RGB);
    assert(classifyInternal(GL_RGB8) == Internal::RGB);
    assert(classifyInternal(3) == Internal::RGB);
    assert(classifyInternal(GL_RED) == Internal::Red);
    assert(classifyInternal(GL_R8) == Internal::Red);
    assert(classifyInternal(GL_LUMINANCE) == Internal::Luminance);
    assert(classifyInternal(GL_LUMINANCE8) == Internal::Luminance);
    assert(classifyInternal(1) == Internal::Luminance);
    assert(classifyInternal(GL_ALPHA) == Internal::Alpha);
    assert(classifyInternal(GL_ALPHA8) == Internal::Alpha);
    assert(classifyInternal(GL_LUMINANCE_ALPHA) == Internal::LumAlpha);
    assert(classifyInternal(GL_LUMINANCE8_ALPHA8) == Internal::LumAlpha);
    assert(classifyInternal(2) == Internal::LumAlpha);
    // Unsupported formats must fall back cleanly.
    assert(classifyInternal(GL_DEPTH_COMPONENT) == Internal::Unsupported);
    assert(classifyInternal(GL_SRGB8_ALPHA8) == Internal::Unsupported);
    assert(classifyInternal(GL_RGBA16F) == Internal::Unsupported);
    assert(classifyInternal(GL_RGBA4) == Internal::Unsupported);
}

static void testBytesPerPixel() {
    assert(bytesPerPixel(GL_RGBA, GL_UNSIGNED_BYTE) == 4);
    assert(bytesPerPixel(GL_BGRA, GL_UNSIGNED_BYTE) == 4);
    assert(bytesPerPixel(GL_RGBA, GL_UNSIGNED_INT_8_8_8_8_REV) == 4);
    assert(bytesPerPixel(GL_BGRA, GL_UNSIGNED_INT_8_8_8_8_REV) == 4);
    assert(bytesPerPixel(GL_RGB, GL_UNSIGNED_BYTE) == 3);
    assert(bytesPerPixel(GL_BGR, GL_UNSIGNED_BYTE) == 3);
    assert(bytesPerPixel(GL_LUMINANCE_ALPHA, GL_UNSIGNED_BYTE) == 2);
    assert(bytesPerPixel(GL_RED, GL_UNSIGNED_BYTE) == 1);
    assert(bytesPerPixel(GL_LUMINANCE, GL_UNSIGNED_BYTE) == 1);
    assert(bytesPerPixel(GL_ALPHA, GL_UNSIGNED_BYTE) == 1);
    // Invalid pairs rejected.
    assert(bytesPerPixel(GL_RGB, GL_UNSIGNED_INT_8_8_8_8_REV) == 0);
    assert(bytesPerPixel(GL_RGBA, GL_FLOAT) == 0);
    assert(bytesPerPixel(GL_DEPTH_COMPONENT, GL_UNSIGNED_BYTE) == 0);
}

static void testBGRAIntRevAndOpaqueRGB() {
    // Minecraft's primary format: GL_BGRA + GL_UNSIGNED_INT_8_8_8_8_REV (ARGB in host int32).
    uint32_t src[2] = {0x80112233u, 0x00aabbccu}; // A=0x80 R=0x11 G=0x22 B=0x33; A=0x00 R=0xaa G=0xbb B=0xcc
    uint8_t dst[8]{};
    assert(convertToRGBA8(dst, reinterpret_cast<const uint8_t *>(src), 2, 1, Internal::RGBA,
                          GL_BGRA, GL_UNSIGNED_INT_8_8_8_8_REV, 0, 0, 0, 4, sizeof(src)));
    checkPixel(dst, 0, 0x11, 0x22, 0x33, 0x80);
    checkPixel(dst, 1, 0xaa, 0xbb, 0xcc, 0x00);

    // Same source uploaded into GL_RGB internal format must force alpha = 255.
    std::memset(dst, 0, sizeof(dst));
    assert(convertToRGBA8(dst, reinterpret_cast<const uint8_t *>(src), 2, 1, Internal::RGB,
                          GL_BGRA, GL_UNSIGNED_INT_8_8_8_8_REV, 0, 0, 0, 4, sizeof(src)));
    checkPixel(dst, 0, 0x11, 0x22, 0x33, 0xff);
    checkPixel(dst, 1, 0xaa, 0xbb, 0xcc, 0xff);

    // copyPixels32 fast path used by subImage.
    uint32_t out32[2]{};
    copyPixels32(out32, src, 2, GL_BGRA, false);
    checkPixel(reinterpret_cast<const uint8_t *>(out32), 0, 0x11, 0x22, 0x33, 0x80);
    checkPixel(reinterpret_cast<const uint8_t *>(out32), 1, 0xaa, 0xbb, 0xcc, 0x00);

    copyPixels32(out32, src, 2, GL_BGRA, true);
    checkPixel(reinterpret_cast<const uint8_t *>(out32), 0, 0x11, 0x22, 0x33, 0xff);
    checkPixel(reinterpret_cast<const uint8_t *>(out32), 1, 0xaa, 0xbb, 0xcc, 0xff);

    uint32_t rgbaSrc[2] = {0x40332211u, 0x00ccbbaau}; // LE bytes: 11 22 33 40, aa bb cc 00
    copyPixels32(out32, rgbaSrc, 2, GL_RGBA, true);
    checkPixel(reinterpret_cast<const uint8_t *>(out32), 0, 0x11, 0x22, 0x33, 0xff);
    checkPixel(reinterpret_cast<const uint8_t *>(out32), 1, 0xaa, 0xbb, 0xcc, 0xff);
}

static void testRGBAlignmentAndSingleChannel() {
    // 3x2 RGB8 with GL_UNPACK_ALIGNMENT=4 -> 9 bytes raw, padded to 12 bytes per row.
    uint8_t rgbPadded[24] = {
        1, 2, 3,   4, 5, 6,   7, 8, 9,   0xfe, 0xfe, 0xfe,
        10, 20, 30, 40, 50, 60, 70, 80, 90, 0xfe, 0xfe, 0xfe
    };
    uint8_t dst[24]{};
    // Short buffer (only 20 bytes instead of 21 needed) must fail cleanly.
    assert(!convertToRGBA8(dst, rgbPadded, 3, 2, Internal::RGB, GL_RGB, GL_UNSIGNED_BYTE, 0, 0, 0, 4, 20));
    // Exact minimum (12 + 9 = 21 bytes) succeeds!
    assert(convertToRGBA8(dst, rgbPadded, 3, 2, Internal::RGB, GL_RGB, GL_UNSIGNED_BYTE, 0, 0, 0, 4, 21));
    checkPixel(dst, 0, 1, 2, 3, 255);
    checkPixel(dst, 2, 7, 8, 9, 255);
    checkPixel(dst, 3, 10, 20, 30, 255);
    checkPixel(dst, 5, 70, 80, 90, 255);

    // GL_RED, GL_LUMINANCE, GL_ALPHA with alignment 4 on 2x2 (stride 4 bytes).
    uint8_t gray[8] = {10, 20, 0xff, 0xff, 30, 40, 0xff, 0xff};
    uint8_t out[16]{};
    assert(convertToRGBA8(out, gray, 2, 2, Internal::Red, GL_RED, GL_UNSIGNED_BYTE, 0, 0, 0, 4, 6));
    checkPixel(out, 0, 10, 0, 0, 255);
    checkPixel(out, 3, 40, 0, 0, 255);

    assert(convertToRGBA8(out, gray, 2, 2, Internal::Luminance, GL_LUMINANCE, GL_UNSIGNED_BYTE, 0, 0, 0, 4, 6));
    checkPixel(out, 0, 10, 10, 10, 255);
    checkPixel(out, 3, 40, 40, 40, 255);

    assert(convertToRGBA8(out, gray, 2, 2, Internal::Alpha, GL_ALPHA, GL_UNSIGNED_BYTE, 0, 0, 0, 4, 6));
    checkPixel(out, 0, 0, 0, 0, 10);
    checkPixel(out, 3, 0, 0, 0, 40);

    // GL_LUMINANCE_ALPHA
    uint8_t la[4] = {12, 34, 56, 78};
    assert(convertToRGBA8(out, la, 2, 1, Internal::LumAlpha, GL_LUMINANCE_ALPHA, GL_UNSIGNED_BYTE, 0, 0, 0, 1, 4));
    checkPixel(out, 0, 12, 12, 12, 34);
    checkPixel(out, 1, 56, 56, 56, 78);
}

static void testUnpackRowLengthAndSkips() {
    // 4x3 source RGBA grid, extract 2x2 subrect starting at (1, 1).
    std::vector<uint8_t> grid(4 * 3 * 4, 0);
    for (int y = 0; y < 3; ++y) {
        for (int x = 0; x < 4; ++x) {
            uint8_t *p = &grid[(y * 4 + x) * 4];
            p[0] = uint8_t(x * 10 + 1);
            p[1] = uint8_t(y * 10 + 2);
            p[2] = 99;
            p[3] = 200;
        }
    }
    uint8_t dst[16]{};
    assert(convertToRGBA8(dst, grid.data(), 2, 2, Internal::RGBA, GL_RGBA, GL_UNSIGNED_BYTE,
                          /*rowLength=*/4, /*skipRows=*/1, /*skipPixels=*/1, /*align=*/4, grid.size()));
    checkPixel(dst, 0, 11, 12, 99, 200); // (1, 1)
    checkPixel(dst, 1, 21, 12, 99, 200); // (2, 1)
    checkPixel(dst, 2, 11, 22, 99, 200); // (1, 2)
    checkPixel(dst, 3, 21, 22, 99, 200); // (2, 2)
}

int main() {
    testClassifyInternal();
    testBytesPerPixel();
    testBGRAIntRevAndOpaqueRGB();
    testRGBAlignmentAndSingleChannel();
    testUnpackRowLengthAndSkips();
    std::puts("PASS DirectTexInitTest");
    return 0;
}
