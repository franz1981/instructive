#pragma once

#include <cstddef>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

#include "compiled_method.h"

namespace instructive {

// A piece of a StubRoutines blob's code, [begin, end), that one record covers.
struct BlobPiece {
    uintptr_t begin;
    uintptr_t end;
};

// Splits a blob's code [begin, end) into pieces a record each can cover: at most
// CompiledMethod::MAX_LENGTH bytes (code_size is 16 bits), every piece after the first
// starting on a boundary of 1 << log2_granule (the code heap segment), so no two pieces
// share a slot of the CompiledMethodMap.
std::vector<BlobPiece> split_blob(uintptr_t begin, uintptr_t end, int log2_granule);

// What a stub blob's record is named after its blob: "finalstubs" for "StubRoutines
// (finalstubs)", "1" for JDK 17's "StubRoutines (1)"; any other name as it is.
std::string stub_blob_name(const char* blob_name);

// HotSpot's StubRoutines: the stubs reported so far, in the order they were, and the
// records of the blobs holding them (see CompiledMethod). Only grows: blobs and stubs are
// never freed. Not used by the signal handler, which finds a stub's samples through its
// blob's record in the CompiledMethodMap. Every method must be called with `mutex` held.
class StubTable {
public:
    struct Stub {
        uintptr_t begin;
        uint32_t length;
        // In the Sampler's method name dictionary.
        uint32_t name_code;
    };

    std::mutex mutex;

    // The records covering the blob at `blob` (its header's address), or null if it has
    // none yet.
    const std::vector<CompiledMethod*>* blob(uintptr_t blob) const;

    // Adds the blob at `blob`, whose code the LIVE records `pieces` cover.
    void add_blob(uintptr_t blob, std::vector<CompiledMethod*> pieces);

    // Adds a stub in the blob at `blob`, counting it in the compile_id of each of the
    // blob's records its code overlaps. Returns false, changing nothing, if a stub at
    // `stub.begin` is already known (GenerateEvents replaying one a live event reported)
    // or the blob isn't.
    bool add_stub(uintptr_t blob, const Stub& stub);

    size_t size() const { return stubs_.size(); }
    const Stub& operator[](size_t index) const { return stubs_[index]; }

private:
    struct Blob {
        uintptr_t blob;
        std::vector<CompiledMethod*> pieces;
    };

    std::vector<Blob> blobs_;
    std::vector<Stub> stubs_;
};

}  // namespace instructive
