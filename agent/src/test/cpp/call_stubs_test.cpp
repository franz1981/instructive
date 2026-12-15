// Tests for CallStubs, built and run by the :agent:nativeTest task. Exits non-zero on
// failure.

#include "call_stubs.h"

#include <atomic>
#include <cstdio>
#include <thread>
#include <vector>

using instructive::CallStubs;

namespace {

int failures = 0;

#define CHECK(condition)                                                                    \
    do {                                                                                    \
        if (!(condition)) {                                                                 \
            std::fprintf(stderr, "%s:%d: CHECK failed: %s\n", __FILE__, __LINE__, #condition); \
            ++failures;                                                                     \
        }                                                                                   \
    } while (0)

void recognises_stubs() {
    CHECK(CallStubs::kind_of("vtable stub") == CallStubs::DISPATCH);
    CHECK(CallStubs::kind_of("itable stub") == CallStubs::DISPATCH);
    // Live events name the signature's fingerprint, GenerateEvents' replay doesn't.
    CHECK(CallStubs::kind_of("I2C/C2I adapters") == CallStubs::ADAPTER);
    CHECK(CallStubs::kind_of("I2C/C2I adapters(0xaaaaaaaa)") == CallStubs::ADAPTER);
    CHECK(CallStubs::kind_of("I2C/C2I adapter") == CallStubs::NONE);
    CHECK(CallStubs::kind_of("call_stub") == CallStubs::NONE);
    CHECK(CallStubs::kind_of(nullptr) == CallStubs::NONE);
}

void finds_ranges() {
    CallStubs stubs;
    CHECK(stubs.find(0x1000) == CallStubs::NONE);
    // Out of order, as stubs are created: the table keeps them sorted.
    CallStubs::release(stubs.add(0x2000, 24, CallStubs::DISPATCH));
    CallStubs::release(stubs.add(0x1000, 160, CallStubs::ADAPTER));
    CallStubs::release(stubs.add(0x1100, 24, CallStubs::DISPATCH));
    CHECK(stubs.size() == 3);
    CHECK(stubs.find(0x1000) == CallStubs::ADAPTER);
    CHECK(stubs.find(0x109f) == CallStubs::ADAPTER);
    CHECK(stubs.find(0x10a0) == CallStubs::NONE);
    CHECK(stubs.find(0x0fff) == CallStubs::NONE);
    CHECK(stubs.find(0x1117) == CallStubs::DISPATCH);
    CHECK(stubs.find(0x1118) == CallStubs::NONE);
    CHECK(stubs.find(0x2000) == CallStubs::DISPATCH);
    CHECK(stubs.find(0x2018) == CallStubs::NONE);
    // The same stub again (GenerateEvents racing a live event): ignored.
    CHECK(stubs.add(0x1000, 160, CallStubs::ADAPTER) == nullptr);
    CHECK(stubs.size() == 3);
    CHECK(stubs.add(0x3000, 0, CallStubs::DISPATCH) == nullptr);
    CHECK(stubs.add(0x3000, 16, CallStubs::NONE) == nullptr);
}

// Readers search while a writer adds stubs: every stub added stays found, and nothing
// between stubs is. Replaced tables are kept until the end, as the Sampler keeps them
// until no signal handler can be reading them.
void searches_while_stubs_are_added() {
    CallStubs stubs;
    constexpr int STUBS = 2000;
    std::atomic<int> added{0};
    std::atomic<bool> done{false};
    std::atomic<long> wrong{0};
    std::vector<std::thread> readers;
    for (int t = 0; t < 4; ++t) {
        readers.emplace_back([&] {
            while (!done.load()) {
                int count = added.load();
                for (int i = 0; i < count; ++i) {
                    uintptr_t begin = 0x100000 + static_cast<uintptr_t>((i * 7919) % STUBS) * 0x100;
                    if (stubs.find(begin) == CallStubs::NONE || stubs.find(begin + 0x7f) == CallStubs::NONE ||
                        stubs.find(begin + 0x80) != CallStubs::NONE) {
                        wrong.fetch_add(1);
                    }
                }
            }
        });
    }
    std::vector<CallStubs::Ranges*> replaced;
    for (int i = 0; i < STUBS; ++i) {
        replaced.push_back(stubs.add(0x100000 + static_cast<uintptr_t>((i * 7919) % STUBS) * 0x100, 0x80,
                                     i % 2 == 0 ? CallStubs::DISPATCH : CallStubs::ADAPTER));
        added.store(i + 1);
    }
    done.store(true);
    for (std::thread& reader : readers) {
        reader.join();
    }
    for (CallStubs::Ranges* ranges : replaced) {
        CallStubs::release(ranges);
    }
    CHECK(wrong.load() == 0);
    CHECK(stubs.size() == STUBS);
}

}  // namespace

int main() {
    recognises_stubs();
    finds_ranges();
    searches_while_stubs_are_added();
    if (failures != 0) {
        std::fprintf(stderr, "%d checks failed\n", failures);
        return 1;
    }
    std::printf("call_stubs_test: all checks passed\n");
    return 0;
}
