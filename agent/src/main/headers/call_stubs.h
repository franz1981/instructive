#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <mutex>

namespace instructive {

// The address ranges of HotSpot code that compiled code calls through on its way to a
// method, and that builds no frame of its own, so the caller's return address is still
// where the call left it:
//
// - DISPATCH: vtable and itable stubs, which make a virtual or interface call where the
//   call site has seen too many receiver types to inline it (megamorphic calls).
// - ADAPTER: I2C/C2I adapters, whose C2I half moves a compiled caller's arguments where
//   the interpreter expects them, when the callee has no compiled code. (The I2C half is
//   called from the interpreter, so its return address isn't in compiled code, and its
//   samples aren't attributed.)
//
// A sample in one of these is attributed to the call that reached it, so the cost shows
// up at the call site in the user's code rather than in the mechanism; the kind says what
// the call did.
//
// Stubs and adapters are reported by JVMTI DynamicCodeGenerated and never freed, so the
// table only grows. Several dispatch stubs share one code blob, so they can't go in the
// CompiledMethodMap, whose slots each hold one method. The ranges are a sorted array,
// binary searched by the signal handler without locking. add() publishes a new array
// atomically and returns the one it replaced, which the caller frees once no reader can
// still be using it.
class CallStubs {
public:
    enum Kind : uint8_t {
        NONE = 0,
        DISPATCH = 1,
        ADAPTER = 2,
    };

    struct Range {
        uintptr_t begin;
        uintptr_t end;
        Kind kind;
    };

    CallStubs() = default;
    ~CallStubs();

    CallStubs(const CallStubs&) = delete;
    CallStubs& operator=(const CallStubs&) = delete;

    // What a DynamicCodeGenerated event with this name reports: DISPATCH for "vtable
    // stub"/"itable stub", ADAPTER for "I2C/C2I adapters" (followed by the signature's
    // fingerprint in live events, bare in GenerateEvents' replay; the same on JDK 17, 21
    // and 25), NONE for anything else.
    static Kind kind_of(const char* name);

    // Adds [begin, begin + length) of `kind`, returning the array it replaced (to free
    // once no reader can be using it), or null. A range already present is ignored. Not
    // async-signal-safe.
    struct Ranges;
    Ranges* add(uintptr_t begin, size_t length, Kind kind);

    // The kind of stub `pc` is in, or NONE. Async-signal-safe; the caller must keep the
    // array it reads alive (in the Sampler, by holding the CompiledMethodMap's ReadGuard).
    Kind find(uintptr_t pc) const;

    size_t size() const;

    static void release(Ranges* ranges);

private:
    std::atomic<Ranges*> ranges_{nullptr};
    std::mutex lock_;
};

}  // namespace instructive
