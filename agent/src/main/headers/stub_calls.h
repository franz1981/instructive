#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>

namespace instructive {

// What a return address on the way out of a StubRoutines stub returns into.
enum class Caller {
    // A compiled method's code: the call before it is the stub's caller.
    Compiled,
    // A StubRoutines blob: one stub called another; keep going.
    Stub,
    // The interpreter: the stub serves interpreted code, which isn't attributed.
    Interpreted,
    // Anything else: the JVM's own code, native code, or not a return address at all.
    Other,
};

// The return addresses a sample in a StubRoutines stub might return through, nearest
// first, given to `classify` until one is Compiled: `first` (the link register on
// AArch64, the word at the top of the stack on x86-64, which is where a stub that built no
// frame, or hasn't yet, returns to), then the return address of each frame record chained
// from the frame pointer `fp`, at most MAX_FRAMES. A frame record is the previous frame
// pointer and then the return address, which a stub that builds a frame saves on entry
// (AArch64 `stp x29, x30, [sp, #-16]!; mov x29, sp`, x86-64 `push rbp; mov rbp, rsp`), so
// a stub called by another stub (copy_byte_f by jint_disjoint_arraycopy) leads, through the
// outer stub's record, to the compiled call. Compiled code may hold anything in the frame
// pointer register, so a record is only read if it lies within STACK_WINDOW bytes above
// `sp` and the chain moves up the stack: stubs' frames are small, and the stack above the
// stack pointer is the thread's own, mapped, so nothing read can fault.
//
// Only stubs are walked through: the walk ends, with nothing found, at a return address
// into the interpreter, or at a frame record's return address into anything but a stub
// (the JVM's C++, native code), whose frames would otherwise lead on to whatever compiled
// code called them, a call that isn't the stub's (an interpreted method's frame record
// holds its own return address, into its compiled caller if it has one). `first` alone may
// be Other and passed over: on x86-64, in a stub past its prologue, the word at the top of
// the stack is data; but if it equals `fp`, the stub has pushed the frame pointer and not
// yet replaced it, and the word above is the return address, classified before `fp`'s
// record (which is the caller's). Returns the address found, or 0. Async-signal-safe.
constexpr int MAX_FRAMES = 3;
constexpr uintptr_t STACK_WINDOW = 1024;

// How far before its return address a call into a stub is counted: on AArch64 the call
// itself (bl or blr, 4 bytes); on x86-64 the call's last byte, since C2 calls stubs both
// directly (rel32, 5 bytes) and through a register (`mov r10, imm64; call r10`, 3), and
// the caller's code can't be read from the signal handler to tell which. The tools count
// a sample on any byte of an instruction as the instruction's.
#if defined(__aarch64__)
constexpr uintptr_t STUB_CALL_BACKOFF = 4;
#else
constexpr uintptr_t STUB_CALL_BACKOFF = 1;
#endif

template <typename Classify>
uintptr_t walk_stub_frames(uintptr_t first, uintptr_t sp, uintptr_t fp, Classify classify) {
    if (first != 0) {
        Caller caller = classify(first);
        if (caller == Caller::Compiled) {
            return first;
        }
        if (caller == Caller::Interpreted) {
            return 0;
        }
    }
    // Between a stub's push of the frame pointer and its move of the stack pointer into it
    // (x86-64 `push rbp; mov rbp, rsp`), the word at the stack pointer is the caller's frame
    // pointer, still in the register, and the return address is the word above it. The
    // register's record is the caller's own: an interpreted caller's leads to the compiled
    // code that called the interpreted method, which isn't the stub's caller.
    if ((sp & (sizeof(uintptr_t) - 1)) == 0 && sp != 0 && fp != 0) {
        const auto* top = reinterpret_cast<const uintptr_t*>(sp);
        if (top[0] == fp) {
            Caller caller = top[1] == 0 ? Caller::Other : classify(top[1]);
            if (caller == Caller::Compiled) {
                return top[1];
            }
            if (caller == Caller::Interpreted) {
                return 0;
            }
        }
    }
    for (int frame = 0; frame < MAX_FRAMES; ++frame) {
        if (fp < sp || fp > sp + STACK_WINDOW - 2 * sizeof(uintptr_t) || (fp & (sizeof(uintptr_t) - 1)) != 0) {
            return 0;
        }
        const auto* record = reinterpret_cast<const uintptr_t*>(fp);
        uintptr_t return_address = record[1];
        Caller caller = return_address == 0 ? Caller::Other : classify(return_address);
        if (caller == Caller::Compiled) {
            return return_address;
        }
        if (caller != Caller::Stub) {
            return 0;
        }
        uintptr_t next = record[0];
        if (next <= fp) {
            return 0;
        }
        fp = next;
    }
    return 0;
}

// Samples in StubRoutines linked to the compiled calls that reached them: a count for each
// (call, compile id, via, stub PC) seen, so each call site has its own distribution over
// the stubs' code. `via` is the call, in the stub the compiled call entered, that led on
// to the stub holding the PC (jint_disjoint_arraycopy's call of copy_byte_f), or 0: it
// tells apart samples in a stub that the outer stub calls from more than one place. A fixed-size open-addressing table, reserved up front and committed as it
// is touched, which the signal handler fills without locking.
//
// An entry is claimed by CASing its state from EMPTY to WRITING; its key is then written
// and the state set to READY, after which its count is incremented. A prober that finds an
// entry being written moves on, so two threads can each claim an entry for one key: whoever
// reads the table sums them. A key whose probe sequence (MAX_PROBES entries) is full of
// other keys isn't counted (dropped()).
class StubCalls {
public:
    // Entries; 2 MiB. A window rarely holds more than a few hundred.
    static constexpr size_t DEFAULT_CAPACITY = size_t{1} << 16;
    static constexpr int MAX_PROBES = 16;

    static constexpr uint32_t EMPTY = 0;
    static constexpr uint32_t WRITING = 1;
    static constexpr uint32_t READY = 2;

    struct Entry {
        std::atomic<uint32_t> state;
        std::atomic<uint32_t> count;
        int32_t compile_id;
        // via - stub_pc, or 0 for none (or a via too far away to fit).
        int32_t via_delta;
        uint64_t call;
        uint64_t stub_pc;
    };

    explicit StubCalls(size_t capacity = DEFAULT_CAPACITY);
    ~StubCalls();

    StubCalls(const StubCalls&) = delete;
    StubCalls& operator=(const StubCalls&) = delete;

    bool available() const { return entries_ != nullptr; }

    // Counts a sample at `stub_pc` taken while the stub served the call at `call` in
    // compilation `compile_id`, reached through the outer stub's call at `via` (0 if none).
    // Returns false if it couldn't be. Async-signal-safe.
    bool record(uintptr_t call, int32_t compile_id, uintptr_t via, uintptr_t stub_pc);

    // Calls `consume(call, compile_id, via, stub_pc, count)` for each entry counted (a key
    // may come more than once; `via` 0 for none). Not async-signal-safe; counts may still
    // be moving.
    template <typename Consumer>
    void for_each(Consumer consume) const {
        for (size_t i = 0; i < capacity_; ++i) {
            const Entry& entry = entries_[i];
            if (entry.state.load(std::memory_order_acquire) != READY) {
                continue;
            }
            uint32_t count = entry.count.load(std::memory_order_relaxed);
            if (count != 0) {
                uintptr_t via = entry.via_delta == 0
                        ? 0
                        : static_cast<uintptr_t>(static_cast<int64_t>(entry.stub_pc) + entry.via_delta);
                consume(entry.call, entry.compile_id, via, entry.stub_pc, count);
            }
        }
    }

    // Samples that couldn't be counted since the last clear().
    uint64_t dropped() const { return dropped_.load(std::memory_order_relaxed); }

    // Empties the table. No record() may run concurrently: the Sampler suspends counting
    // and waits for signal handlers first, as for the CounterArena.
    void clear();

private:
    Entry* entries_ = nullptr;
    size_t capacity_ = 0;
    size_t reserved_ = 0;
    std::atomic<uint64_t> dropped_{0};
};

static_assert(sizeof(StubCalls::Entry) == 32, "entries are 32 bytes");

}  // namespace instructive
