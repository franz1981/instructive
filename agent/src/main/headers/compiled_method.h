#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <jni.h>

#include "counter_arena.h"

namespace instructive {

// A compiled method as reported by JVMTI CompiledMethodLoad, or a blob of StubRoutines
// stubs (see below), stored in a block of the ProfileArena, which Java reads directly
// through a ByteBuffer. The layout is shared
// with instructive.agent.InstructionProfile and must match it exactly, hence the
// fixed-width fields and the static_asserts below. Native-only fields are part of the
// layout too, so Java knows to skip them.
//
//    0 u16 profile_length  the number of per-PC counters the method has (at most MAX_LENGTH)
//    2 u16 interpreter_call 1 + the counter index of a call this window whose sample was
//                          in a C2I adapter, i.e. a call into the interpreter; 0 if none
//    4 u32 generation      odd while the block is being (re)initialised
//    8 u64 code_begin      start of the instructions JVMTI reported
//   16 u64 count           samples anywhere in the mapped range
//   24 u64 method          jmethodID, matched against CompiledMethodUnload; null for a
//                          stub blob (native only)
//   32 i32 compile_id      -1 if unknown; for a stub blob, how many stubs are known in it
//   36 u32 header_offset   code_begin - range_begin: the mapped range starts this far
//                          before the instructions (the nmethod's header) and ends at
//                          code_begin + (profile_length << pc_shift) (native only)
//   40 u32 state           FREE, LIVE or RETIRED; a full word because it is CASed
//   44 u16 code_size       bytes of instructions, saturated at UINT16_MAX
//   46 i8  comp_level      -1 if unknown, and for a stub blob
//   47 u8  pc_shift        log2 of the bytes each counter covers (PC_SHIFT)
//   48 u32 class_code      the declaring class's JVMTI signature ("Ljava/lang/String;"),
//   52 u32 name_code       the method's name and
//   56 u32 signature_code  its signature ("(I)V"), each as a StringDictionary code, or
//                          StringDictionary::NO_CODE if JVMTI couldn't describe it. A
//                          stub blob's class is STUB_CLASS, its name the blob's (see
//                          below) and its signature empty
//   60 i32 counter_offset  where the per-PC counters are in the CounterArena:
//                          CounterArena::UNCLAIMED until the method's first sample,
//                          CounterArena::MISSING if they couldn't be claimed
//
// Every record is SIZE bytes. Names are held once each in the Sampler's dictionaries,
// and per-PC counters only exist for methods that have been sampled, in the
// CounterArena, so both are found from the record rather than held in it.
//
// The counters cover [code_begin, code_begin + (profile_length << PC_SHIFT)): the
// instructions and the stubs after them, with one counter per possible instruction
// start. On AArch64 every instruction is 4 bytes and 4-byte aligned, so a counter covers
// 4 bytes and the PC's offset is divided by 4; elsewhere (x86 instructions vary in
// length) a counter covers one byte. profile_length is at most 65535 and code_size is 16
// bits, so an nmethod is mapped and profiled for at most 65535 counters from code_begin
// (256 KiB of code on AArch64, 64 KiB elsewhere), and its code size saturates at 65535
// bytes; samples beyond the profile count as stubs. Counters saturate at MAX_PC_COUNT,
// about 11 minutes of samples at one PC at 10ms.
//
// Stub blobs. HotSpot's StubRoutines, the intrinsics it generates (array copies,
// Arrays.hashCode, String.indexOf...), are packed into a few code blobs, several to a
// code heap segment, so they can't have a record each in the CompiledMethodMap, whose
// slots hold one record. Instead each blob's code has records of its own, a "stub blob"
// (is_stub()), named after the blob ("StubRoutines (finalstubs)" is
// "StubRoutines.finalstubs"), and the Sampler keeps a table of the stubs in them. A blob
// with more than MAX_LENGTH bytes of code is split into several records, each after the
// first starting on a segment boundary, so no two share a slot. Stubs are added to a blob
// as HotSpot generates them, after the blob exists: compile_id counts those known in the
// record's range, so code copied before a stub was added can be told from code copied
// after. Blobs are never freed, so their records stay LIVE until the map is destroyed.
//
// state goes FREE -> LIVE when the method is inserted into the map, LIVE -> RETIRED
// when a thread takes responsibility for unlinking and freeing it (retire()), and back
// to FREE when the arena reclaims the block.
struct CompiledMethod {
    static constexpr uint32_t FREE = 0;
    static constexpr uint32_t LIVE = 1;
    static constexpr uint32_t RETIRED = 2;
    static constexpr uint16_t MAX_PC_COUNT = UINT16_MAX;
    static constexpr size_t MAX_LENGTH = UINT16_MAX;
    static constexpr size_t SIZE = 64;
    // The class signature of every stub: no JVMTI class signature looks like it, since
    // those are "L...;" or arrays.
    static constexpr char STUB_CLASS[] = "StubRoutines";
#if defined(__aarch64__)
    static constexpr int PC_SHIFT = 2;
#else
    static constexpr int PC_SHIFT = 0;
#endif

    std::atomic<uint16_t> profile_length_;
    std::atomic<uint16_t> interpreter_call;
    std::atomic<uint32_t> generation;
    uint64_t code_begin;
    std::atomic<uint64_t> count;
    jmethodID method;
    // Atomic for stub blobs, whose count of stubs changes while Java may read it.
    std::atomic<int32_t> compile_id;
    uint32_t header_offset;
    std::atomic<uint32_t> state;
    uint16_t code_size;
    int8_t comp_level;
    uint8_t pc_shift;
    uint32_t class_code;
    uint32_t name_code;
    uint32_t signature_code;
    std::atomic<int32_t> counter_offset;

    // A blob of StubRoutines stubs rather than a compiled method.
    bool is_stub() const { return method == nullptr; }

    uint32_t profile_length() const { return profile_length_.load(std::memory_order_relaxed); }

    uint64_t code_end() const { return code_begin + code_size; }
    uint64_t range_begin() const { return code_begin - header_offset; }
    uint64_t range_end() const { return code_begin + (uint64_t{profile_length()} << PC_SHIFT); }

    // The number of counters needed to cover `bytes` of code from code_begin.
    static size_t counters_for(size_t bytes) {
        return (bytes + (size_t{1} << PC_SHIFT) - 1) >> PC_SHIFT;
    }

    // Takes responsibility for unlinking and freeing a LIVE method: exactly one caller
    // gets true.
    bool retire() {
        uint32_t expected = LIVE;
        return state.compare_exchange_strong(expected, RETIRED);
    }

    // Counts a sample at `pc`: in the total, and in the PC's counter, claiming the
    // method's counters from `counters` on its first sample. If they can't be claimed the
    // record is marked MISSING and only the total counts. Async-signal-safe.
    void record_sample(uintptr_t pc, CounterArena& counters) {
        count.fetch_add(1, std::memory_order_relaxed);
        uint64_t index = (pc - code_begin) >> PC_SHIFT;
        if (pc < code_begin || index >= profile_length()) {
            return;
        }
        int32_t offset = counters.counters(counter_offset, profile_length());
        if (offset < 0) {
            return;
        }
        std::atomic<uint16_t>& pc_count = counters.at(offset)[index];
        uint16_t current = pc_count.load(std::memory_order_relaxed);
        while (current != MAX_PC_COUNT &&
               !pc_count.compare_exchange_weak(current, static_cast<uint16_t>(current + 1), std::memory_order_relaxed)) {
        }
    }

    // Marks the call at `call` as one that entered the interpreter, through a C2I adapter.
    // A method holds one such call, the last seen; with several, removing it lets the next
    // show up. Async-signal-safe.
    void record_interpreter_call(uintptr_t call) {
        uint64_t index = (call - code_begin) >> PC_SHIFT;
        if (call >= code_begin && index < profile_length()) {
            interpreter_call.store(static_cast<uint16_t>(index + 1), std::memory_order_relaxed);
        }
    }
};

static_assert(sizeof(jmethodID) == 8, "the layout assumes 64-bit pointers");
static_assert(offsetof(CompiledMethod, profile_length_) == 0, "layout");
static_assert(offsetof(CompiledMethod, interpreter_call) == 2, "layout");
static_assert(offsetof(CompiledMethod, generation) == 4, "layout");
static_assert(offsetof(CompiledMethod, code_begin) == 8, "layout");
static_assert(offsetof(CompiledMethod, count) == 16, "layout");
static_assert(offsetof(CompiledMethod, method) == 24, "layout");
static_assert(offsetof(CompiledMethod, compile_id) == 32, "layout");
static_assert(offsetof(CompiledMethod, header_offset) == 36, "layout");
static_assert(offsetof(CompiledMethod, state) == 40, "layout");
static_assert(offsetof(CompiledMethod, code_size) == 44, "layout");
static_assert(offsetof(CompiledMethod, comp_level) == 46, "layout");
static_assert(offsetof(CompiledMethod, pc_shift) == 47, "layout");
static_assert(offsetof(CompiledMethod, class_code) == 48, "layout");
static_assert(offsetof(CompiledMethod, name_code) == 52, "layout");
static_assert(offsetof(CompiledMethod, signature_code) == 56, "layout");
static_assert(offsetof(CompiledMethod, counter_offset) == 60, "layout");
static_assert(sizeof(CompiledMethod) == CompiledMethod::SIZE, "record size");
static_assert(sizeof(std::atomic<uint16_t>) == 2 && sizeof(std::atomic<int32_t>) == 4 &&
                  sizeof(std::atomic<uint32_t>) == 4 && sizeof(std::atomic<uint64_t>) == 8,
              "atomics must have the size of the values Java reads");

}  // namespace instructive
