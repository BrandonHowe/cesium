#include "packing.hpp"
#include <cassert>
#include <cstdio>
#include <memory>
#include <random>
#include <vector>

int main() {
    using terrain::Vocabulary;
    using terrain::terrainBudgetMiB;
    using terrain::terrainStorageBytes;
    assert(terrainBudgetMiB(0, 16) == 384);
    assert(terrainBudgetMiB(1ull << 30, 16) == 448);
    assert(terrainBudgetMiB(1ull << 30, 28) == 384);
    assert(terrainBudgetMiB(4ull << 30, 16) == 1792);
    assert(terrainBudgetMiB(4ull << 30, 28) == 1024);
    assert(terrainBudgetMiB(6ull << 30, 16) == 2048);
    assert(terrainBudgetMiB(6ull << 30, 28) == 1536);
    assert(terrainBudgetMiB(8ull << 30, 28) == 2048);
    assert(terrainBudgetMiB(24ull << 30, 28) == 2048);
    for (uint64_t mib = 1; mib <= 4096; ++mib) {
        uint64_t logical = mib << 20;
        for (uint32_t stride : {16u, 28u}) {
            uint64_t physical = terrainStorageBytes(logical, stride);
            assert(physical <= logical && physical % (4u * stride) == 0);
            assert(physical / (4u * stride) == logical / 112ull);
        }
    }
    std::mt19937 random(189);
    auto model = std::make_unique<Vocabulary>();
    std::vector<uint8_t> book(4 * Vocabulary::CAPACITY);
    std::vector<uint32_t> raw(65536 * 7);
    std::vector<uint16_t> codes(65536 * 8);
    for (size_t i = 0; i < raw.size(); ++i) {
        // High-entropy colors, noncanonical NaNs, both zeros, signed lights.
        uint32_t values[] = {0x80000000u, 0, 0xff800123u, 0x00000001u, 0x7fffffff, 0x80007fff, 0xfffe0000};
        raw[i] = i % 7 == 3 ? random() : random() % 2 ? random() % 4096 * 99991u : values[random() % 7];
    }
    assert(model->encode(reinterpret_cast<uint8_t *>(codes.data()),
            reinterpret_cast<const uint8_t *>(raw.data()), 65536, book.data()));
    for (size_t i = 0; i < 65536; ++i) {
        uint32_t decoded[7];
        for (int j = 0; j < 7; ++j) {
            if (j == 3) std::memcpy(decoded + 3, &codes[i * 8 + 4], 4);
            else {
                int k = j < 3 ? j : j == 6 ? 3 : j + 2;
                std::memcpy(decoded + j, &book[4 * codes[i * 8 + k]], 4);
            }
        }
        assert(!std::memcmp(decoded, &raw[i * 7], 28));
    }
    uint16_t index;
    for (uint32_t i = 0; model->count < Vocabulary::CAPACITY; ++i)
        assert(model->index(i, book.data(), index));
    auto before = book;
    assert(!model->index(0x9fffffff, book.data(), index));
    assert(model->index(0, book.data(), index));
    assert(book == before);
    model->clear();
    assert(model->index(0x9fffffff, book.data(), index) && index == 0);
    uint32_t entry;
    std::memcpy(&entry, book.data(), sizeof(entry));
    assert(entry == 0x9fffffff);
    assert(model->index(0, book.data(), index) && index == 1);
    assert(model->index(0x9fffffff, book.data(), index) && index == 0);
    assert(model->count == 2);
    std::puts("PASS 65536 lossless terrain vertices, dictionary overflow and reuse");
}
