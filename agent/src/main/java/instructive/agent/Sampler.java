package instructive.agent;

import instructive.recording.Stub;
import instructive.recording.StubCall;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Starts and stops the native sampler, loading the native library on first use. */
public final class Sampler {
    static {
        NativeLibraryLoader.load();
    }

    // The native storage holding every compiled method's record, read through
    // InstructionProfile flyweights; read-only and only accessed by absolute index, so
    // one view can be shared by all threads. Null if the storage couldn't be reserved.
    private static final ByteBuffer PROFILES = readOnly(profileBuffer0());

    // The native storage holding the per-PC counters of sampled methods, which records
    // point into; shared the same way. Null if it couldn't be reserved, in which case
    // profiles have no per-PC counts.
    private static final ByteBuffer COUNTERS = readOnly(counterBuffer0());

    private static ByteBuffer readOnly(ByteBuffer buffer) {
        return buffer == null ? null : buffer.asReadOnlyBuffer().order(ByteOrder.nativeOrder());
    }

    // Set once the native sampler has been destroyed; nothing may reach it after that.
    private static volatile boolean disposed;

    // The stubs read from the native table so far, in the order it holds them; the table
    // only grows, so only the stubs after these are asked for.
    private static final List<Stub> STUBS = new ArrayList<>();

    private Sampler() {}

    private static void checkNotDisposed() {
        if (disposed) {
            throw new IllegalStateException("the sampler has been disposed: the agent was detached");
        }
    }

    /**
     * Starts sampling; returns {@code false} if it was already running.
     *
     * @throws IllegalStateException if the CPU timer could not be started
     */
    public static boolean start() {
        checkNotDisposed();
        return start0();
    }

    /** Stops sampling; returns {@code false} if it was not running. */
    public static boolean stop() {
        checkNotDisposed();
        return stop0();
    }

    public static boolean isRunning() {
        checkNotDisposed();
        return isRunning0();
    }

    /** Number of CPU timer signals handled while sampling, across all start/stop cycles. */
    public static long cpuTicks() {
        return cpuTicks0();
    }

    /**
     * Whether the JVM's code cache layout could be read from VMStructs. If not, samples
     * outside tracked compiled methods are {@link CodeKind#UNKNOWN} and compiled methods
     * have no compile level or id.
     */
    public static boolean codeCacheAvailable() {
        return codeCacheAvailable0();
    }

    /** Whether compiled methods are being tracked through JVMTI compiled method events. */
    public static boolean methodTrackingAvailable() {
        return methodTracking0();
    }

    /**
     * The StubRoutines stubs, HotSpot's intrinsics (array copies, {@code Arrays.hashCode},
     * {@code String.indexOf}...), reported so far, sorted by address. Their samples are in
     * the profiles of the blobs holding them ({@link InstructionProfile#isStub()}): a
     * stub's samples are those at its addresses in the profile whose code contains it.
     * HotSpot generates most at startup and the rest (compiler stubs, on some JDKs) soon
     * after; it never frees them. Empty if the code cache's layout couldn't be read.
     */
    public static List<Stub> stubs() {
        checkNotDisposed();
        synchronized (STUBS) {
            long[] added = stubs0(STUBS.size());
            for (int i = 0; i + 2 < added.length; i += 3) {
                STUBS.add(new Stub(added[i], (int) added[i + 1], InstructionProfile.methodName((int) added[i + 2])));
            }
            List<Stub> sorted = new ArrayList<>(STUBS);
            sorted.sort(null);
            return List.copyOf(sorted);
        }
    }

    /**
     * Samples in StubRoutines this window, linked to the compiled calls that reached them,
     * sorted: for each call site, how many samples landed at each PC of the stubs' code
     * (found in a stub blob's profile, see {@link #stubs()}). The same samples are counted
     * at the call in the caller's profile, as {@link CodeKind#COMPILED}, and in the blob's
     * profile, which holds nothing else: a stub's samples are only ever seen with their
     * caller. A stub sample whose compiled call couldn't be found from the stack counts only
     * as {@link CodeKind#STUB} and in {@link #unlinkedStubSamples()}. Counts may still be
     * moving while sampling runs.
     */
    public static List<StubCall> stubCalls() {
        checkNotDisposed();
        long[] entries = stubCalls0();
        // The native table may count one key in two entries.
        Map<StubCallKey, Long> summed = new HashMap<>();
        for (int i = 0; i + 4 < entries.length; i += 5) {
            summed.merge(new StubCallKey(entries[i], (int) entries[i + 1], entries[i + 3], entries[i + 2]),
                    entries[i + 4], Long::sum);
        }
        List<StubCall> calls = new ArrayList<>(summed.size());
        summed.forEach((key, count) -> calls.add(new StubCall(key.call(), key.compileId(), key.stubPc(), key.via(), count)));
        calls.sort(null);
        return calls;
    }

    private record StubCallKey(long call, int compileId, long stubPc, long via) {}

    /**
     * Samples in StubRoutines this window whose compiled caller couldn't be found, so are
     * attributed to nothing (counted only as {@link CodeKind#STUB}): a stub that moved the
     * stack pointer without a frame record, or ran for code that isn't compiled.
     */
    public static long unlinkedStubSamples() {
        checkNotDisposed();
        return unlinkedStubSamples0();
    }

    /**
     * Samples in stubs this window that were linked to a call but couldn't be counted in
     * {@link #stubCalls()}, whose storage was full: they are still counted at the call.
     */
    public static long droppedStubCalls() {
        checkNotDisposed();
        return droppedStubCalls0();
    }

    /** Samples taken so far, by the kind of code they interrupted. */
    public static Map<CodeKind, Long> kindCounts() {
        checkNotDisposed();
        long[] counts = kindCounts0();
        Map<CodeKind, Long> result = new EnumMap<>(CodeKind.class);
        for (CodeKind kind : CodeKind.values()) {
            result.put(kind, counts[kind.ordinal()]);
        }
        return result;
    }

    /**
     * Calls {@code consumer} once for each currently loaded compiled method, with an
     * {@link InstructionProfile} describing it: its name, compilation, sample total and
     * per-instruction counts. Safe to call while sampling, and from several threads at
     * once.
     *
     * <p><b>Ownership.</b> The profile passed to the consumer is a flyweight over the
     * sampler's live native storage. It is reused for each method, so the consumer
     * owns it only for the duration of that {@code accept} call. The same goes for
     * anything that reads through it, such as the {@link InstructionProfile#counts()}
     * view. Neither may be used once {@code accept} returns. To keep a method's
     * profile, store {@link InstructionProfile#snapshot()}, an independent copy.
     *
     * <p>While the consumer runs, the profile reflects the sampler's ongoing updates:
     * counts can grow between reads. If the method is unloaded during the call, its
     * data stays readable until the space is reused for another method, which
     * {@code snapshot()} detects.
     *
     * <p>Does nothing if the sampler's native storage couldn't be reserved.
     */
    public static void forEachMethod(Consumer<? super InstructionProfile> consumer) {
        checkNotDisposed();
        if (PROFILES == null) {
            return;
        }
        InstructionProfile profile = new InstructionProfile();
        for (int position = 0, used = (int) profileBytesUsed0(); position < used; position += profile.blockLength()) {
            profile.wrap(PROFILES, COUNTERS, position);
            if (profile.isLiveAtWrap()) {
                consumer.accept(profile);
            }
        }
    }

    /**
     * Calls {@code consumer} for each of the {@code k} methods with the most samples,
     * hottest first, with an {@link InstructionProfile} describing it. Methods with no
     * samples are never included, so there may be fewer than {@code k} calls. Safe to
     * call while sampling.
     *
     * <p><b>Ownership</b> is as for {@link #forEachMethod}: the profile is a flyweight
     * over live native storage, reused for each method and owned by the consumer only
     * until {@code accept} returns. To keep a method's profile, store
     * {@link InstructionProfile#snapshot()}.
     *
     * <p>One pass over the sampler's storage keeps the best {@code k} so far in a
     * min-heap: O(n log k) for n methods, with nothing allocated per method and nothing
     * copied. While sampling, counts change during the pass, so methods are chosen and
     * ordered by the totals seen when each was visited, and {@link
     * InstructionProfile#total()} may have grown a little by the time the consumer reads
     * it. A chosen method that is unloaded and its storage reused before the consumer
     * would see it is skipped.
     *
     * @throws IllegalArgumentException if {@code k} is negative
     */
    public static void forEachHottestMethod(int k, Consumer<? super InstructionProfile> consumer) {
        checkNotDisposed();
        if (k < 0) {
            throw new IllegalArgumentException("k must not be negative: " + k);
        }
        if (k == 0 || PROFILES == null) {
            return;
        }
        TopK top = new TopK(k);
        InstructionProfile profile = new InstructionProfile();
        for (int position = 0, used = (int) profileBytesUsed0(); position < used; position += profile.blockLength()) {
            profile.wrap(PROFILES, COUNTERS, position);
            if (profile.isLiveAtWrap()) {
                long total = profile.total();
                if (total > 0) {
                    top.offer(total, position, profile.wrappedGeneration());
                }
            }
        }
        top.sortDescending();
        for (int i = 0; i < top.size(); i++) {
            profile.wrap(PROFILES, COUNTERS, top.position(i));
            // A different generation means the block now holds another method.
            if (profile.wrappedGeneration() == top.generation(i) && profile.isLiveAtWrap()) {
                consumer.accept(profile);
            }
        }
    }

    /**
     * Starts a new sampling window: zeroes all sample counts, per kind and per compiled
     * method, and releases the storage for per-instruction counts, which each method
     * claims again when it is next sampled. Per-instruction counts saturate at
     * {@link InstructionProfile#MAX_COUNT}, about 11 minutes of samples at a single PC,
     * so continuous profiling should reset well within that. Safe to call while
     * sampling: samples in compiled code taken while it runs are dropped, so a method's
     * total and its per-instruction counts always agree.
     */
    public static void resetCounts() {
        checkNotDisposed();
        resetCounts0();
    }

    /**
     * The C library the JVM runs on, where it can be asked: {@code glibc 2.35}, {@code musl},
     * or empty (macOS, and anything else).
     */
    static String libc() {
        return libc0();
    }

    private static native String libc0();

    /**
     * On macOS, the CPU's identification and model name, tab-separated (see
     * {@link CpuIdentity}); null elsewhere.
     */
    static String cpu() {
        return cpu0();
    }

    private static native String cpu0();

    private static native boolean start0();

    private static native boolean stop0();

    private static native boolean isRunning0();

    private static native long cpuTicks0();

    private static native boolean codeCacheAvailable0();

    private static native long[] kindCounts0();

    private static native long[] stubs0(int from);

    private static native long[] stubCalls0();

    private static native long droppedStubCalls0();

    private static native long unlinkedStubSamples0();

    private static native boolean methodTracking0();

    private static native ByteBuffer profileBuffer0();

    private static native ByteBuffer counterBuffer0();

    private static native long profileBytesUsed0();

    /**
     * Destroys the native sampler, as unloading the library would: sampling stops, the
     * {@code SIGPROF} handler that was there before is restored, the JVMTI environment
     * is disposed and the native storage the profiles are read from is unmapped. Only
     * for detaching the agent ({@link AgentControl}), once nothing in this class loader
     * uses the sampler or a profile any more: every method of this class throws
     * {@link IllegalStateException} afterwards, but a profile still held would read
     * unmapped memory. Does nothing the second time.
     */
    static synchronized void dispose() {
        if (!disposed) {
            disposed = true;
            dispose0();
        }
    }

    private static native void resetCounts0();

    private static native void dispose0();
}
