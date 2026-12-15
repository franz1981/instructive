#include "stub_blobs.h"

#include <cstring>

namespace instructive {

std::vector<BlobPiece> split_blob(uintptr_t begin, uintptr_t end, int log2_granule) {
    std::vector<BlobPiece> pieces;
    uintptr_t granule = uintptr_t{1} << log2_granule;
    for (uintptr_t at = begin; at < end;) {
        uintptr_t piece_end = end;
        if (end - at > CompiledMethod::MAX_LENGTH) {
            // The last boundary a record starting at `at` can reach. Segments are far
            // smaller than a record's reach, so there always is one past `at`.
            piece_end = (at + CompiledMethod::MAX_LENGTH) & ~(granule - 1);
            if (piece_end <= at) {
                piece_end = at + CompiledMethod::MAX_LENGTH;
            }
        }
        pieces.push_back(BlobPiece{at, piece_end});
        at = piece_end;
    }
    return pieces;
}

std::string stub_blob_name(const char* blob_name) {
    static constexpr char PREFIX[] = "StubRoutines (";
    if (blob_name == nullptr) {
        return {};
    }
    size_t length = std::strlen(blob_name);
    size_t prefix = sizeof(PREFIX) - 1;
    if (length > prefix + 1 && std::strncmp(blob_name, PREFIX, prefix) == 0 && blob_name[length - 1] == ')') {
        return std::string(blob_name + prefix, length - prefix - 1);
    }
    return std::string(blob_name, length);
}

const std::vector<CompiledMethod*>* StubTable::blob(uintptr_t blob) const {
    for (const Blob& known : blobs_) {
        if (known.blob == blob) {
            return &known.pieces;
        }
    }
    return nullptr;
}

void StubTable::add_blob(uintptr_t blob, std::vector<CompiledMethod*> pieces) {
    blobs_.push_back(Blob{blob, std::move(pieces)});
}

bool StubTable::add_stub(uintptr_t blob, const Stub& stub) {
    const std::vector<CompiledMethod*>* pieces = this->blob(blob);
    if (pieces == nullptr) {
        return false;
    }
    for (const Stub& known : stubs_) {
        if (known.begin == stub.begin) {
            return false;
        }
    }
    stubs_.push_back(stub);
    uintptr_t stub_end = stub.begin + stub.length;
    for (CompiledMethod* piece : *pieces) {
        uintptr_t piece_end = piece->code_begin + piece->code_size;
        if (stub.begin < piece_end && piece->code_begin < stub_end) {
            piece->compile_id.fetch_add(1, std::memory_order_release);
        }
    }
    return true;
}

}  // namespace instructive
