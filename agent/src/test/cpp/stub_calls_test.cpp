// Tests for walking a stub's frames to its compiled caller and for the table of stub
// calls, built and run by the :agent:nativeTest task. Exits non-zero on failure.

#include "stub_calls.h"

#include <atomic>
#include <cstdio>
#include <map>
#include <thread>
#include <tuple>
#include <vector>

using instructive::StubCalls;
using instructive::walk_stub_frames;

namespace {

int failures = 0;

#define CHECK(condition)                                                                    \
    do {                                                                                    \
        if (!(condition)) {                                                                 \
            std::fprintf(stderr, "%s:%d: CHECK failed: %s\n", __FILE__, __LINE__, #condition); \
            ++failures;                                                                     \
        }                                                                                   \
    } while (0)

// "Compiled code" is [0x9000, 0xa000); the stubs are at 0x5000.
bool compiled(uintptr_t address) {
    return address >= 0x9000 && address < 0xa000;
}

void walks_to_the_compiled_caller() {
    alignas(16) uintptr_t stack[64] = {};
    uintptr_t sp = reinterpret_cast<uintptr_t>(&stack[0]);
    // A frameless stub, or one before its prologue: the first candidate is the caller.
    CHECK(walk_stub_frames(0x9044, sp, 0x1234, compiled) == 0x9044);
    // A stub with a frame: its record at stack[4] holds the caller's frame pointer (any
    // value, compiled code's) and the return address into compiled code.
    stack[4] = 0x77;
    stack[5] = 0x9048;
    uintptr_t fp = reinterpret_cast<uintptr_t>(&stack[4]);
    CHECK(walk_stub_frames(0x5040, sp, fp, compiled) == 0x9048);
    // A stub called by that one (copy_byte_f by jint_disjoint_arraycopy), with a frame of
    // its own at stack[0] returning into the outer stub.
    stack[0] = fp;
    stack[1] = 0x5050;
    CHECK(walk_stub_frames(0x5050, sp, reinterpret_cast<uintptr_t>(&stack[0]), compiled) == 0x9048);
    // The frame pointer register holding something else: below the stack pointer, too far
    // above it, misaligned or zero. Nothing is read, nothing found.
    CHECK(walk_stub_frames(0x5040, sp, sp - 64, compiled) == 0);
    CHECK(walk_stub_frames(0x5040, sp, sp + instructive::STACK_WINDOW, compiled) == 0);
    CHECK(walk_stub_frames(0x5040, sp, fp + 1, compiled) == 0);
    CHECK(walk_stub_frames(0, sp, 0, compiled) == 0);
    // A chain that doesn't move up the stack stops.
    stack[8] = reinterpret_cast<uintptr_t>(&stack[8]);
    stack[9] = 0x5000;
    CHECK(walk_stub_frames(0x5040, sp, reinterpret_cast<uintptr_t>(&stack[8]), compiled) == 0);
    // At most MAX_FRAMES records.
    for (int i = 0; i < 4; ++i) {
        stack[16 + 2 * i] = reinterpret_cast<uintptr_t>(&stack[18 + 2 * i]);
        stack[17 + 2 * i] = 0x5000;
    }
    // The fourth record's return address is beyond reach; the third's isn't.
    stack[23] = 0x9050;
    CHECK(walk_stub_frames(0x5040, sp, reinterpret_cast<uintptr_t>(&stack[16]), compiled) == 0);
    stack[21] = 0x9054;
    CHECK(walk_stub_frames(0x5040, sp, reinterpret_cast<uintptr_t>(&stack[16]), compiled) == 0x9054);
}

using Key = std::tuple<uintptr_t, int32_t, uintptr_t, uintptr_t>;

std::map<Key, uint64_t> counts(const StubCalls& calls) {
    std::map<Key, uint64_t> result;
    calls.for_each([&](uintptr_t call, int32_t compile_id, uintptr_t via, uintptr_t stub_pc, uint32_t count) {
        result[Key{call, compile_id, via, stub_pc}] += count;
    });
    return result;
}

void counts_calls() {
    StubCalls calls;
    CHECK(calls.available());
    CHECK(calls.record(0x9040, 7, 0, 0x5010));
    CHECK(calls.record(0x9040, 7, 0, 0x5010));
    CHECK(calls.record(0x9040, 7, 0, 0x5084));
    CHECK(calls.record(0x9040, 8, 0, 0x5010));
    auto seen = counts(calls);
    CHECK(seen.size() == 3);
    CHECK((seen[Key{0x9040, 7, 0, 0x5010}] == 2));
    CHECK((seen[Key{0x9040, 7, 0, 0x5084}] == 1));
    CHECK((seen[Key{0x9040, 8, 0, 0x5010}] == 1));
    // One PC reached through two calls in the outer stub, before and after it, is two keys;
    // a via too far from the PC to keep counts as none.
    CHECK(calls.record(0x9040, 7, 0x5000, 0x5084));
    CHECK(calls.record(0x9040, 7, 0x5000, 0x5084));
    CHECK(calls.record(0x9040, 7, 0x50a0, 0x5084));
    CHECK(calls.record(0x9040, 7, 0x5000 + (uintptr_t{1} << 32), 0x5084));
    seen = counts(calls);
    CHECK(seen.size() == 5);
    CHECK((seen[Key{0x9040, 7, 0x5000, 0x5084}] == 2));
    CHECK((seen[Key{0x9040, 7, 0x50a0, 0x5084}] == 1));
    CHECK((seen[Key{0x9040, 7, 0, 0x5084}] == 2));
    calls.clear();
    CHECK(counts(calls).empty());
    CHECK(calls.record(0x9040, 7, 0, 0x5010));
    CHECK((counts(calls)[Key{0x9040, 7, 0, 0x5010}] == 1));
}

void drops_when_full() {
    StubCalls calls(16);
    for (uintptr_t i = 0; i < 16; ++i) {
        CHECK(calls.record(0x9000 + i, 1, 0, 0x5000));
    }
    CHECK(!calls.record(0x9100, 1, 0, 0x5000));
    CHECK(calls.dropped() == 1);
    // Keys already in it still count.
    CHECK(calls.record(0x9003, 1, 0, 0x5000));
    calls.clear();
    CHECK(calls.dropped() == 0);
    CHECK(calls.record(0x9100, 1, 0, 0x5000));
}

void counts_concurrently() {
    StubCalls calls;
    constexpr int THREADS = 4;
    constexpr int SAMPLES = 20000;
    std::vector<std::thread> threads;
    for (int t = 0; t < THREADS; ++t) {
        threads.emplace_back([&calls] {
            for (int i = 0; i < SAMPLES; ++i) {
                calls.record(0x9000 + (i % 13) * 4, 1, 0, 0x5000 + (i % 7) * 4);
            }
        });
    }
    for (auto& thread : threads) {
        thread.join();
    }
    uint64_t total = 0;
    for (const auto& [key, count] : counts(calls)) {
        total += count;
    }
    CHECK(total == uint64_t{THREADS} * SAMPLES);
    CHECK(counts(calls).size() == 13 * 7);
    CHECK(calls.dropped() == 0);
}

}  // namespace

int main() {
    walks_to_the_compiled_caller();
    counts_calls();
    drops_when_full();
    counts_concurrently();
    if (failures != 0) {
        std::fprintf(stderr, "%d check(s) failed\n", failures);
        return 1;
    }
    std::puts("stub_calls_test: all checks passed");
    return 0;
}
