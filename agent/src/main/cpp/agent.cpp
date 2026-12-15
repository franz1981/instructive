#include <jni.h>
#include <jvmti.h>
#include <algorithm>
#include <cerrno>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <new>
#include <string>
#include <vector>

#include "sampler.h"

#if defined(__GLIBC__)
#include <gnu/libc-version.h>
#endif
#if defined(__APPLE__)
#include <sys/sysctl.h>
#endif

// The library is loaded with System.load (via instructive.agent.NativeLibraryLoader),
// not as a JVMTI agent: Agent_OnLoad/Agent_OnAttach are deliberately not defined. The
// sampler exists for as long as the library is loaded; sampling is started and stopped
// explicitly from Java through instructive.agent.Sampler.

namespace {

instructive::Sampler* sampler = nullptr;

// The system property `name` as a positive number of bytes, or `fallback`.
size_t size_property(JavaVM* vm, const char* name, size_t fallback) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_8) != JNI_OK) {
        return fallback;
    }
    size_t result = fallback;
    jclass system = env->FindClass("java/lang/System");
    jmethodID get_property =
        system == nullptr ? nullptr : env->GetStaticMethodID(system, "getProperty", "(Ljava/lang/String;)Ljava/lang/String;");
    jstring key = get_property == nullptr ? nullptr : env->NewStringUTF(name);
    auto value = key == nullptr ? nullptr
                                : static_cast<jstring>(env->CallStaticObjectMethod(system, get_property, key));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else if (value != nullptr) {
        const char* text = env->GetStringUTFChars(value, nullptr);
        if (text != nullptr) {
            char* end = nullptr;
            unsigned long long parsed = std::strtoull(text, &end, 10);
            if (end != text && *end == '\0' && parsed > 0) {
                result = static_cast<size_t>(parsed);
            }
            env->ReleaseStringUTFChars(value, text);
        }
    }
    env->DeleteLocalRef(value);
    env->DeleteLocalRef(key);
    env->DeleteLocalRef(system);
    return result;
}

}  // namespace

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    jvmtiEnv* jvmti = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&jvmti), JVMTI_VERSION_1_2) != JNI_OK) {
        return JNI_ERR;
    }
    // Bytes reserved for per-PC counters, e.g. -Dinstructive.counterCapacity=67108864.
    size_t counter_capacity =
        size_property(vm, "instructive.counterCapacity", instructive::Sampler::DEFAULT_COUNTER_CAPACITY);
    sampler = new (std::nothrow) instructive::Sampler(vm, jvmti, counter_capacity);
    if (sampler == nullptr) {
        jvmti->DisposeEnvironment();
        return JNI_ERR;
    }
    return JNI_VERSION_1_8;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM* vm, void* reserved) {
    delete sampler;
    sampler = nullptr;
}

extern "C" {

JNIEXPORT jboolean JNICALL Java_instructive_agent_Sampler_start0(JNIEnv* env, jclass cls) {
    if (sampler->start()) {
        return JNI_TRUE;
    }
    if (!sampler->running()) {
        int error = errno;
        jclass exception = env->FindClass("java/lang/IllegalStateException");
        if (exception != nullptr) {
            env->ThrowNew(exception, std::strerror(error));
        }
    }
    return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_instructive_agent_Sampler_stop0(JNIEnv* env, jclass cls) {
    return sampler->stop() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL Java_instructive_agent_Sampler_cpuTicks0(JNIEnv* env, jclass cls) {
    return static_cast<jlong>(instructive::CpuTimer::ticks());
}

JNIEXPORT jboolean JNICALL Java_instructive_agent_Sampler_codeCacheAvailable0(JNIEnv* env, jclass cls) {
    return sampler->code_cache_available() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlongArray JNICALL Java_instructive_agent_Sampler_kindCounts0(JNIEnv* env, jclass cls) {
    jlong counts[instructive::CODE_KIND_COUNT];
    for (size_t i = 0; i < instructive::CODE_KIND_COUNT; ++i) {
        counts[i] = static_cast<jlong>(sampler->kind_count(static_cast<instructive::CodeKind>(i)));
    }
    jlongArray result = env->NewLongArray(instructive::CODE_KIND_COUNT);
    if (result != nullptr) {
        env->SetLongArrayRegion(result, 0, instructive::CODE_KIND_COUNT, counts);
    }
    return result;
}

JNIEXPORT jboolean JNICALL Java_instructive_agent_Sampler_methodTracking0(JNIEnv* env, jclass cls) {
    return sampler->method_tracking() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jobject JNICALL Java_instructive_agent_Sampler_profileBuffer0(JNIEnv* env, jclass cls) {
    const instructive::ProfileArena& arena = sampler->arena();
    if (!arena.available()) {
        return nullptr;
    }
    return env->NewDirectByteBuffer(arena.base(), static_cast<jlong>(arena.capacity()));
}

JNIEXPORT jobject JNICALL Java_instructive_agent_Sampler_counterBuffer0(JNIEnv* env, jclass cls) {
    const instructive::CounterArena& counters = sampler->counters();
    if (!counters.available()) {
        return nullptr;
    }
    return env->NewDirectByteBuffer(counters.base(), static_cast<jlong>(counters.capacity()));
}

JNIEXPORT jlong JNICALL Java_instructive_agent_Sampler_profileBytesUsed0(JNIEnv* env, jclass cls) {
    return static_cast<jlong>(sampler->arena().used());
}

// Copies the machine code of the nmethod whose code starts at `address`, for
// instructive.agent.InstructionProfile.machineCode(). Reading the code heap races with
// the JVM freeing and reusing code, so the nmethod found there must match the profile
// exactly: an nmethod with the same compile id, whose code starts at `address` and has
// `method_size` bytes (saturated as in the profile). The check is repeated after
// copying and the copy discarded if anything changed. Returns null when there is no
// match. A StubRoutines blob's code is copied from where its record says, if the record
// still counts `compile_id` stubs.
JNIEXPORT jbyteArray JNICALL Java_instructive_agent_InstructionProfile_machineCode0(JNIEnv* env, jclass cls,
                                                                                   jlong address, jint method_size,
                                                                                   jint compile_id) {
    const instructive::CodeCache& code_cache = sampler->code_cache();
    uintptr_t code_begin = static_cast<uintptr_t>(address);
    if (method_size > 0) {
        // A StubRoutines blob: never moved or freed, so its record says where its code is.
        // Its compile id counts the stubs known in it, so code copied for one count holds
        // at least those stubs.
        bool stub;
        {
            instructive::CompiledMethodMap::ReadGuard guard(sampler->compiled_methods());
            instructive::CompiledMethod* method = sampler->compiled_methods().lookup(code_begin);
            stub = method != nullptr && method->is_stub() && method->code_begin == code_begin &&
                   method->code_size == static_cast<uint32_t>(method_size) &&
                   method->compile_id.load(std::memory_order_acquire) == compile_id;
        }
        if (stub) {
            jbyteArray result = env->NewByteArray(method_size);
            if (result != nullptr) {
                env->SetByteArrayRegion(result, 0, method_size, reinterpret_cast<const jbyte*>(code_begin));
            }
            return result;
        }
    }
    auto locate = [&](uintptr_t* begin, uintptr_t* end) {
        instructive::CodeLocation location = code_cache.lookup(code_begin);
        if (location.kind != instructive::CodeKind::Compiled || location.compile_id != compile_id ||
            !code_cache.code_range(location.blob, begin, end)) {
            return false;
        }
        size_t size = std::min<size_t>(*end - *begin, instructive::CompiledMethod::MAX_LENGTH);
        return *begin == code_begin && size == static_cast<size_t>(method_size);
    };
    uintptr_t begin, end;
    if (method_size <= 0 || !locate(&begin, &end) || end - begin > INT32_MAX) {
        return nullptr;
    }
    std::vector<jbyte> code(end - begin);
    std::memcpy(code.data(), reinterpret_cast<const void*>(begin), code.size());
    uintptr_t begin_after, end_after;
    if (!locate(&begin_after, &end_after) || begin_after != begin || end_after != end) {
        return nullptr;
    }
    jbyteArray result = env->NewByteArray(static_cast<jsize>(code.size()));
    if (result != nullptr) {
        env->SetByteArrayRegion(result, 0, static_cast<jsize>(code.size()), code.data());
    }
    return result;
}

// The StubRoutines stubs reported since the first `from`, for
// instructive.agent.Sampler.stubs(): three longs each, its address, its length in bytes
// and the code of its name in the method name dictionary. Empty if there are none.
JNIEXPORT jlongArray JNICALL Java_instructive_agent_Sampler_stubs0(JNIEnv* env, jclass cls, jint from) {
    std::vector<jlong> stubs;
    {
        instructive::StubTable& table = sampler->stubs();
        std::lock_guard<std::mutex> guard(table.mutex);
        for (size_t i = from < 0 ? 0 : static_cast<size_t>(from); i < table.size(); ++i) {
            stubs.push_back(static_cast<jlong>(table[i].begin));
            stubs.push_back(static_cast<jlong>(table[i].length));
            stubs.push_back(static_cast<jlong>(table[i].name_code));
        }
    }
    jlongArray result = env->NewLongArray(static_cast<jsize>(stubs.size()));
    if (result != nullptr && !stubs.empty()) {
        env->SetLongArrayRegion(result, 0, static_cast<jsize>(stubs.size()), stubs.data());
    }
    return result;
}

// The samples in StubRoutines linked to their compiled calls this window, for
// instructive.agent.Sampler.stubCalls(): five longs each, the call's address, the caller's
// compile id, the outer stub's call it went through (0 for none), the stub PC and the
// count. A key may come more than once.
JNIEXPORT jlongArray JNICALL Java_instructive_agent_Sampler_stubCalls0(JNIEnv* env, jclass cls) {
    std::vector<jlong> calls;
    sampler->stub_calls().for_each([&calls](uintptr_t call, int32_t compile_id, uintptr_t via, uintptr_t stub_pc,
                                            uint32_t count) {
        calls.push_back(static_cast<jlong>(call));
        calls.push_back(static_cast<jlong>(compile_id));
        calls.push_back(static_cast<jlong>(via));
        calls.push_back(static_cast<jlong>(stub_pc));
        calls.push_back(static_cast<jlong>(count));
    });
    jlongArray result = env->NewLongArray(static_cast<jsize>(calls.size()));
    if (result != nullptr && !calls.empty()) {
        env->SetLongArrayRegion(result, 0, static_cast<jsize>(calls.size()), calls.data());
    }
    return result;
}

// Samples in StubRoutines this window whose compiled caller couldn't be found.
JNIEXPORT jlong JNICALL Java_instructive_agent_Sampler_unlinkedStubSamples0(JNIEnv* env, jclass cls) {
    return static_cast<jlong>(sampler->unlinked_stub_samples());
}

// Samples in stubs whose call couldn't be counted in the table this window (it was full).
JNIEXPORT jlong JNICALL Java_instructive_agent_Sampler_droppedStubCalls0(JNIEnv* env, jclass cls) {
    return static_cast<jlong>(sampler->stub_calls().dropped());
}

// The name of the method with these dictionary codes, for
// instructive.agent.InstructionProfile.name(): "package.Class.name(signature)", or empty
// if a code is unknown. The dictionaries hold JVMTI's modified UTF-8, which is what
// NewStringUTF takes.
JNIEXPORT jstring JNICALL Java_instructive_agent_InstructionProfile_name0(JNIEnv* env, jclass cls, jint class_code,
                                                                         jint name_code, jint signature_code) {
    std::string name = sampler->method_name(static_cast<uint32_t>(class_code), static_cast<uint32_t>(name_code),
                                            static_cast<uint32_t>(signature_code));
    return env->NewStringUTF(name.c_str());
}

// One dictionary's string, for instructive.agent.InstructionProfile's classSignature(),
// methodName() and methodSignature(): dictionary 0 holds class signatures, 1 method names
// and 2 method signatures. Null if the code is unknown. The dictionaries hold JVMTI's
// modified UTF-8, which is what NewStringUTF takes.
JNIEXPORT jstring JNICALL Java_instructive_agent_InstructionProfile_string0(JNIEnv* env, jclass cls, jint dictionary,
                                                                           jint code) {
    const instructive::StringDictionary* strings = dictionary == 0   ? &sampler->class_signatures()
                                                   : dictionary == 1 ? &sampler->method_names()
                                                   : dictionary == 2 ? &sampler->method_signatures()
                                                                     : nullptr;
    size_t length;
    const char* string = strings == nullptr ? nullptr : strings->lookup(static_cast<uint32_t>(code), &length);
    return string == nullptr ? nullptr : env->NewStringUTF(string);
}

// The C library and its version where it can be asked, for instructive.agent.Recorder:
// "glibc 2.35", "musl" (which has no version API) on other Linux, empty elsewhere.
JNIEXPORT jstring JNICALL Java_instructive_agent_Sampler_libc0(JNIEnv* env, jclass cls) {
#if defined(__GLIBC__)
    std::string libc = std::string("glibc ") + gnu_get_libc_version();
#elif defined(__linux__)
    std::string libc = "musl";
#else
    std::string libc;
#endif
    return env->NewStringUTF(libc.c_str());
}

#if defined(__APPLE__)
namespace {

std::string sysctl_string(const char* name) {
    char value[256];
    size_t length = sizeof(value);
    if (sysctlbyname(name, value, &length, nullptr, 0) != 0 || length == 0) {
        return "";
    }
    return std::string(value, strnlen(value, length));
}

#if defined(__x86_64__)
std::string sysctl_int(const char* name) {
    int value = 0;
    size_t length = sizeof(value);
    return sysctlbyname(name, &value, &length, nullptr, 0) == 0 ? std::to_string(value) : "?";
}
#endif

}  // namespace
#endif

// The CPU's identification and model name, tab-separated, as the recording's HEADER
// holds them (see recording/FORMAT.md), for instructive.agent.CpuIdentity on macOS:
// "translated" under Rosetta 2, "x86 <vendor> <family> <model> <stepping>" on Intel Macs,
// empty on Apple silicon, whose name ("Apple M2") identifies it. Null elsewhere: Linux
// has /proc/cpuinfo, which Java reads.
JNIEXPORT jstring JNICALL Java_instructive_agent_Sampler_cpu0(JNIEnv* env, jclass cls) {
#if defined(__APPLE__)
    std::string id;
    int translated = 0;
    size_t length = sizeof(translated);
    if (sysctlbyname("sysctl.proc_translated", &translated, &length, nullptr, 0) == 0 && translated) {
        id = "translated";
    } else {
#if defined(__x86_64__)
        id = "x86 " + sysctl_string("machdep.cpu.vendor") + " " + sysctl_int("machdep.cpu.family") + " " +
             sysctl_int("machdep.cpu.model") + " " + sysctl_int("machdep.cpu.stepping");
#endif
    }
    std::string result = id + "\t" + sysctl_string("machdep.cpu.brand_string");
    return env->NewStringUTF(result.c_str());
#else
    return nullptr;
#endif
}

JNIEXPORT void JNICALL Java_instructive_agent_Sampler_resetCounts0(JNIEnv* env, jclass cls) {
    sampler->reset_counts();
}

JNIEXPORT jboolean JNICALL Java_instructive_agent_Sampler_isRunning0(JNIEnv* env, jclass cls) {
    return sampler->running() ? JNI_TRUE : JNI_FALSE;
}

// Destroys the sampler now, as JNI_OnUnload would, for instructive.agent.Sampler.dispose():
// sampling stops, the SIGPROF handler before ours is restored, the JVMTI environment is
// disposed and the native storage unmapped, so the buffers Java holds over it must never
// be read again. The library stays loaded until its class loader is collected, and
// JNI_OnUnload then has nothing left to do. No other native method may be called after it.
JNIEXPORT void JNICALL Java_instructive_agent_Sampler_dispose0(JNIEnv* env, jclass cls) {
    delete sampler;
    sampler = nullptr;
}

}
