// Tests for walking a stub's frames to its compiled caller and for the table of stub
// calls, built and run by the :agent:nativeTest task. Exits non-zero on failure.

#include "stub_calls.h"

#include <atomic>
#include <cstdio>
#include <map>
#include <thread>
#include <tuple>
#include <vector>

using instructive::Caller;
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

// "Compiled code" is [0x9000, 0xa000), the stubs [0x5000, 0x6000), the interpreter
// [0x3000, 0x4000); anything else is other code, or data.
Caller compiled(uintptr_t address) {
    if (address >= 0x9000 && address < 0xa000) {
        return Caller::Compiled;
    }
    if (address >= 0x5000 && address < 0x6000) {
        return Caller::Stub;
    }
    if (address >= 0x3000 && address < 0x4000) {
        return Caller::Interpreted;
    }
    return Caller::Other;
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

void walks_only_through_stubs() {
    alignas(16) uintptr_t stack[64] = {};
    uintptr_t sp = reinterpret_cast<uintptr_t>(&stack[0]);
    // An interpreted method's frame record, holding its own return address into its
    // compiled caller.
    stack[4] = 0x77;
    stack[5] = 0x9048;
    uintptr_t interpreted_frame = reinterpret_cast<uintptr_t>(&stack[4]);
    // A frameless stub called by the interpreter: the link register is in the interpreter,
    // and the interpreted frame's record isn't followed to the compiled call.
    CHECK(walk_stub_frames(0x3040, sp, interpreted_frame, compiled) == 0);
    // A stub with a frame, called by the interpreter: its record returns there.
    stack[0] = interpreted_frame;
    stack[1] = 0x3040;
    CHECK(walk_stub_frames(0x5040, sp, reinterpret_cast<uintptr_t>(&stack[0]), compiled) == 0);
    // Called by the JVM's own code, which has frames: its record's return address is other
    // code, and the walk ends there rather than following its frames to compiled code.
    stack[1] = 0x1040;
    CHECK(walk_stub_frames(0x1040, sp, reinterpret_cast<uintptr_t>(&stack[0]), compiled) == 0);
    // The first candidate alone may be other code or data (x86-64's word at the top of the
    // stack in a stub with a frame): passed over, the stub's record leads to the caller.
    stack[1] = 0x9050;
    CHECK(walk_stub_frames(0x77, sp, reinterpret_cast<uintptr_t>(&stack[0]), compiled) == 0x9050);
}

void walks_a_stub_pushing_its_frame_pointer() {
    alignas(16) uintptr_t stack[64] = {};
    uintptr_t sp = reinterpret_cast<uintptr_t>(&stack[0]);
    // An interpreted method's frame record, holding its own return address into its
    // compiled caller; the frame pointer register still points at it.
    stack[4] = 0x77;
    stack[5] = 0x9048;
    uintptr_t interpreted_frame = reinterpret_cast<uintptr_t>(&stack[4]);
    // x86-64 dsin, called by the interpreter, between push rbp and mov rbp, rsp: the word at
    // the stack pointer is the pushed frame pointer (data, passed over), the return address
    // into the interpreter above it. Not linked to the compiled call in the interpreter's record.
    stack[0] = interpreted_frame;
    stack[1] = 0x3040;
    CHECK(walk_stub_frames(stack[0], sp, interpreted_frame, compiled) == 0);
    // Called from compiled code instead, the return address above the pushed frame pointer
    // (compiled code's, any value) is the caller.
    uintptr_t compiled_frame_pointer = reinterpret_cast<uintptr_t>(&stack[12]);
    stack[0] = compiled_frame_pointer;
    stack[1] = 0x9060;
    CHECK(walk_stub_frames(stack[0], sp, compiled_frame_pointer, compiled) == 0x9060);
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
    walks_only_through_stubs();
    walks_a_stub_pushing_its_frame_pointer();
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
