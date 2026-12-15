// Tests for splitting StubRoutines blobs into records and the table of their stubs, built
// and run by the :agent:nativeTest task. Exits non-zero on failure.

#include "stub_blobs.h"

#include <cstdio>
#include <memory>

using instructive::BlobPiece;
using instructive::CompiledMethod;
using instructive::StubTable;

namespace {

int failures = 0;

#define CHECK(condition)                                                                    \
    do {                                                                                    \
        if (!(condition)) {                                                                 \
            std::fprintf(stderr, "%s:%d: CHECK failed: %s\n", __FILE__, __LINE__, #condition); \
            ++failures;                                                                     \
        }                                                                                   \
    } while (0)

constexpr int LOG2_GRANULE = 7;

void splits_large_blobs() {
    // Small enough for one record.
    auto one = instructive::split_blob(0x10040, 0x10040 + 0xff00, LOG2_GRANULE);
    CHECK(one.size() == 1 && one[0].begin == 0x10040 && one[0].end == 0x10040 + 0xff00);
    // JDK 25's final stubs, 105640 bytes, starting past the blob's header: two records, the
    // second on a 128-byte boundary, neither over 65535 bytes.
    uintptr_t begin = 0x114c618c0 + 0x40;
    uintptr_t end = begin + 105640;
    auto two = instructive::split_blob(begin, end, LOG2_GRANULE);
    CHECK(two.size() == 2);
    CHECK(two[0].begin == begin && two[0].end == two[1].begin && two[1].end == end);
    CHECK(two[1].begin % 128 == 0);
    for (const BlobPiece& piece : two) {
        CHECK(piece.end - piece.begin <= CompiledMethod::MAX_LENGTH);
    }
    // The first piece takes all it can: the next boundary would pass the limit.
    CHECK(two[1].begin + 128 - begin > CompiledMethod::MAX_LENGTH);
    // Exactly the limit, and an empty blob.
    CHECK(instructive::split_blob(0x20000, 0x20000 + CompiledMethod::MAX_LENGTH, LOG2_GRANULE).size() == 1);
    CHECK(instructive::split_blob(0x20000, 0x20000, LOG2_GRANULE).empty());
    // 1 MiB: 17 pieces, contiguous.
    auto many = instructive::split_blob(0x100000, 0x200000, LOG2_GRANULE);
    CHECK(many.size() == 17);
    for (size_t i = 1; i < many.size(); ++i) {
        CHECK(many[i].begin == many[i - 1].end && many[i].begin % 128 == 0);
    }
}

void names_blobs() {
    CHECK(instructive::stub_blob_name("StubRoutines (finalstubs)") == "finalstubs");
    CHECK(instructive::stub_blob_name("StubRoutines (1)") == "1");
    CHECK(instructive::stub_blob_name("StubRoutines (compiler stubs)") == "compiler stubs");
    CHECK(instructive::stub_blob_name("StubRoutines ()") == "StubRoutines ()");
    CHECK(instructive::stub_blob_name("StubRoutines") == "StubRoutines");
    CHECK(instructive::stub_blob_name(nullptr).empty());
}

std::unique_ptr<CompiledMethod> piece(uintptr_t begin, uintptr_t end) {
    std::unique_ptr<CompiledMethod> record(new CompiledMethod());
    record->code_begin = begin;
    record->code_size = static_cast<uint16_t>(end - begin);
    record->method = nullptr;
    record->compile_id.store(0);
    return record;
}

void counts_stubs_per_record() {
    StubTable table;
    std::lock_guard<std::mutex> guard(table.mutex);
    auto first = piece(0x1040, 0x1000 + 0x8000);
    auto second = piece(0x9000, 0xa000);
    CHECK(table.blob(0x1000) == nullptr);
    CHECK(!table.add_stub(0x1000, StubTable::Stub{0x1100, 0x40, 1}));
    table.add_blob(0x1000, {first.get(), second.get()});
    CHECK(table.blob(0x1000) != nullptr && table.blob(0x1000)->size() == 2);
    CHECK(table.add_stub(0x1000, StubTable::Stub{0x1100, 0x40, 1}));
    // Across the two records: counted in both.
    CHECK(table.add_stub(0x1000, StubTable::Stub{0x8f00, 0x200, 2}));
    CHECK(table.add_stub(0x1000, StubTable::Stub{0x9100, 0x40, 3}));
    // Replayed: ignored.
    CHECK(!table.add_stub(0x1000, StubTable::Stub{0x1100, 0x40, 1}));
    CHECK(table.size() == 3);
    CHECK(table[0].begin == 0x1100 && table[1].name_code == 2 && table[2].length == 0x40);
    CHECK(first->compile_id.load() == 2);
    CHECK(second->compile_id.load() == 2);
}

}  // namespace

int main() {
    splits_large_blobs();
    names_blobs();
    counts_stubs_per_record();
    if (failures != 0) {
        std::fprintf(stderr, "%d check(s) failed\n", failures);
        return 1;
    }
    std::puts("stub_blobs_test: all checks passed");
    return 0;
}
