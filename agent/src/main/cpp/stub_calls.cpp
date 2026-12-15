#include "stub_calls.h"

#include <cstdint>
#include <sys/mman.h>
#include <unistd.h>

namespace instructive {

namespace {

int map_flags() {
    int flags = MAP_PRIVATE | MAP_ANONYMOUS;
#if defined(MAP_NORESERVE)
    flags |= MAP_NORESERVE;
#endif
    return flags;
}

uint64_t hash(uintptr_t call, int32_t compile_id, int32_t via_delta, uintptr_t stub_pc) {
    uint64_t h = static_cast<uint64_t>(call) * 0x9e3779b97f4a7c15ULL;
    h ^= static_cast<uint64_t>(static_cast<uint32_t>(via_delta)) * 0xff51afd7ed558ccdULL;
    h ^= static_cast<uint64_t>(stub_pc) * 0xc2b2ae3d27d4eb4fULL;
    h ^= static_cast<uint64_t>(static_cast<uint32_t>(compile_id)) * 0x165667b19e3779f9ULL;
    return h ^ (h >> 29);
}

}  // namespace

StubCalls::StubCalls(size_t capacity) {
    if (capacity == 0 || (capacity & (capacity - 1)) != 0) {
        return;
    }
    size_t page = static_cast<size_t>(sysconf(_SC_PAGESIZE));
    size_t reserved = (capacity * sizeof(Entry) + page - 1) / page * page;
    void* region = mmap(nullptr, reserved, PROT_READ | PROT_WRITE, map_flags(), -1, 0);
    if (region != MAP_FAILED) {
        entries_ = static_cast<Entry*>(region);
        capacity_ = capacity;
        reserved_ = reserved;
    }
}

StubCalls::~StubCalls() {
    if (entries_ != nullptr) {
        munmap(entries_, reserved_);
    }
}

bool StubCalls::record(uintptr_t call, int32_t compile_id, uintptr_t via, uintptr_t stub_pc) {
    if (entries_ == nullptr) {
        return false;
    }
    // Stubs lie within the code cache, so a via is nearly always within 2 GiB of the PC;
    // one that isn't is kept as none.
    int64_t delta = via == 0 ? 0 : static_cast<int64_t>(via - stub_pc);
    int32_t via_delta = delta >= INT32_MIN && delta <= INT32_MAX ? static_cast<int32_t>(delta) : 0;
    size_t mask = capacity_ - 1;
    size_t at = static_cast<size_t>(hash(call, compile_id, via_delta, stub_pc)) & mask;
    for (int probe = 0; probe < MAX_PROBES; ++probe, at = (at + 1) & mask) {
        Entry& entry = entries_[at];
        uint32_t state = entry.state.load(std::memory_order_acquire);
        if (state == EMPTY) {
            if (!entry.state.compare_exchange_strong(state, WRITING, std::memory_order_acq_rel)) {
                // Taken meanwhile: if it is READY, it may be this key.
                if (state != READY) {
                    continue;
                }
            } else {
                entry.call = call;
                entry.compile_id = compile_id;
                entry.via_delta = via_delta;
                entry.stub_pc = stub_pc;
                entry.state.store(READY, std::memory_order_release);
                entry.count.fetch_add(1, std::memory_order_relaxed);
                return true;
            }
        }
        if (state == READY && entry.call == call && entry.stub_pc == stub_pc && entry.compile_id == compile_id &&
            entry.via_delta == via_delta) {
            entry.count.fetch_add(1, std::memory_order_relaxed);
            return true;
        }
    }
    dropped_.fetch_add(1, std::memory_order_relaxed);
    return false;
}

void StubCalls::clear() {
    if (entries_ == nullptr) {
        return;
    }
    // A fresh mapping in place of the old reads as zeros (every entry EMPTY) and gives the
    // touched pages back.
    void* region = mmap(entries_, reserved_, PROT_READ | PROT_WRITE, map_flags() | MAP_FIXED, -1, 0);
    if (region == MAP_FAILED) {
        for (size_t i = 0; i < capacity_; ++i) {
            entries_[i].state.store(EMPTY, std::memory_order_relaxed);
            entries_[i].count.store(0, std::memory_order_relaxed);
        }
    }
    dropped_.store(0, std::memory_order_relaxed);
}

}  // namespace instructive
