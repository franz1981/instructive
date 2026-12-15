package instructive.analyse.report;

import instructive.recording.MethodRecord;
import instructive.analyse.SplicedCode;
import instructive.recording.Recording;
import instructive.recording.Stub;
import instructive.recording.StubCall;
import instructive.recording.Window;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * A recording's compiled methods, hottest first: each compilation's samples summed over
 * every window, as one {@link MethodRecord}, ranked by its total. A method compiled more
 * than once (at another tier, or again after deoptimising) has a record per compilation.
 *
 * <p>StubRoutines, the intrinsics, aren't hotspots of their own: their samples are counted
 * at the compiled calls that reached them ({@link #stubCalls}), and their code is only
 * shown spliced into their callers' ({@link #stubBytes}). Their blobs' records are kept
 * apart, in {@code stubBlobs}: a blob is one entry whatever its compile id, which counts
 * the stubs it holds and grows as HotSpot adds them, with the code and compile id of its
 * record that holds most.
 *
 * @param recording the recording
 * @param methods   the compilations, by descending samples; ties by name, then compile id
 * @param stubBlobs the StubRoutines blobs' records, for their code
 */
public record Hotspots(Recording recording, List<MethodRecord> methods, List<MethodRecord> stubBlobs) {
    public Hotspots {
        methods = List.copyOf(methods);
        stubBlobs = List.copyOf(stubBlobs);
    }

    public static Hotspots of(Recording recording) {
        Map<Compilation, List<MethodRecord>> byCompilation = new LinkedHashMap<>();
        for (Window window : recording.windows()) {
            for (MethodRecord method : window.methods()) {
                Compilation key = new Compilation(method.codeBegin(), method.isStubBlob() ? -1 : method.compileId(),
                        method.name());
                byCompilation.computeIfAbsent(key, unused -> new ArrayList<>()).add(method);
            }
        }
        List<MethodRecord> merged = new ArrayList<>(byCompilation.size());
        List<MethodRecord> blobs = new ArrayList<>();
        for (List<MethodRecord> records : byCompilation.values()) {
            MethodRecord method = merge(records);
            (method.isStubBlob() ? blobs : merged).add(method);
        }
        merged.sort(Comparator.comparingLong(MethodRecord::count).reversed()
                .thenComparing(MethodRecord::name)
                .thenComparingInt(MethodRecord::compileId));
        return new Hotspots(recording, merged, blobs);
    }

    /** The method ranked {@code rank}, counting from 1. */
    public MethodRecord rank(int rank) {
        if (rank < 1 || rank > methods.size()) {
            throw new IllegalArgumentException("no method ranked " + rank + ": the recording has " + methods.size());
        }
        return methods.get(rank - 1);
    }

    /** The rank of {@code method}, counting from 1. */
    public int rankOf(MethodRecord method) {
        return methods.indexOf(method) + 1;
    }

    /**
     * A call in a compiled method that reached StubRoutines, with the samples taken in them
     * on its behalf in every window (which the method's record also counts at the call),
     * by stub, most first.
     *
     * @param offset  the call's offset from the method's first instruction
     * @param samples the samples in stubs linked to the call
     * @param stubs   the samples by the stub they landed in, most first (ties by name);
     *                {@code (unnamed)} for any not in a known stub
     */
    public record StubCallSite(int offset, long samples, List<Map.Entry<String, Long>> stubs) {
        public StubCallSite {
            stubs = List.copyOf(stubs);
        }
    }

    /** The calls in {@code method} that reached StubRoutines, most samples first. */
    public List<StubCallSite> stubCalls(MethodRecord method) {
        Map<Long, Map<String, Long>> byCall = new TreeMap<>();
        long end = method.codeBegin() + method.codeSize();
        for (Window window : recording.windows()) {
            for (StubCall call : window.stubCalls()) {
                if (call.compileId() == method.compileId() && call.call() >= method.codeBegin() && call.call() < end) {
                    byCall.computeIfAbsent(call.call(), unused -> new HashMap<>())
                            .merge(stubName(call.stubPc()), call.count(), Long::sum);
                }
            }
        }
        List<StubCallSite> sites = new ArrayList<>(byCall.size());
        byCall.forEach((call, byStub) -> sites.add(new StubCallSite((int) (call - method.codeBegin()),
                byStub.values().stream().mapToLong(Long::longValue).sum(), sorted(byStub))));
        sites.sort(Comparator.comparingLong(StubCallSite::samples).reversed().thenComparingInt(StubCallSite::offset));
        return sites;
    }

    /**
     * The samples in stubs linked to calls in {@code method}, summed over the windows: for
     * {@link SplicedCode#samples}.
     */
    public List<SplicedCode.StubSample> linkedStubSamples(MethodRecord method) {
        Map<List<Long>, Long> summed = new TreeMap<>((a, b) -> {
            for (int i = 0; i < a.size(); i++) {
                int order = Long.compare(a.get(i), b.get(i));
                if (order != 0) {
                    return order;
                }
            }
            return 0;
        });
        long end = method.codeBegin() + method.codeSize();
        for (Window window : recording.windows()) {
            for (StubCall call : window.stubCalls()) {
                if (call.compileId() == method.compileId() && call.call() >= method.codeBegin() && call.call() < end) {
                    summed.merge(List.of(call.call(), call.stubPc(), call.via()), call.count(), Long::sum);
                }
            }
        }
        List<SplicedCode.StubSample> samples = new ArrayList<>(summed.size());
        summed.forEach((key, count) -> samples.add(new SplicedCode.StubSample(key.get(0), key.get(1), key.get(2), count)));
        return samples;
    }

    /**
     * The bytes of {@code stub}, from the code of the stub blobs' records, if they were
     * captured: a blob over 64 KiB is several records, and a stub may straddle two.
     */
    public Optional<byte[]> stubBytes(Stub stub) {
        byte[] bytes = new byte[stub.length()];
        int filled = 0;
        for (MethodRecord blob : stubBlobs) {
            if (blob.code() == null) {
                continue;
            }
            long from = Math.max(stub.address(), blob.codeBegin());
            long to = Math.min(stub.end(), blob.codeBegin() + blob.code().length);
            if (from < to) {
                System.arraycopy(blob.code(), (int) (from - blob.codeBegin()), bytes, (int) (from - stub.address()),
                        (int) (to - from));
                filled += (int) (to - from);
            }
        }
        return filled == stub.length() ? Optional.of(bytes) : Optional.empty();
    }

    /** The stub starting exactly at {@code address}, if the recording names one. */
    public Optional<Stub> stubStartingAt(long address) {
        return recording.stubAt(address).filter(stub -> stub.address() == address);
    }

    private String stubName(long pc) {
        return recording.stubAt(pc).map(Stub::name).orElse("(unnamed)");
    }

    private static List<Map.Entry<String, Long>> sorted(Map<String, Long> byStub) {
        List<Map.Entry<String, Long>> entries = new ArrayList<>(byStub.entrySet().size());
        byStub.forEach((name, count) -> entries.add(Map.entry(name, count)));
        entries.sort(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()));
        return entries;
    }

    /**
     * Samples in StubRoutines whose compiled caller the agent couldn't find, in every
     * window: attributed to nothing.
     */
    public long unlinkedStubSamples() {
        return recording.windows().stream().mapToLong(Window::unlinkedStubSamples).sum();
    }

    /** Samples of every kind in every window. */
    public long totalSamples() {
        long total = 0;
        for (Window window : recording.windows()) {
            total += window.compiled() + window.interpreted() + window.stub() + window.nativeCode() + window.unknown();
        }
        return total;
    }

    /** Samples in compiled code in every window. */
    public long compiledSamples() {
        return recording.windows().stream().mapToLong(Window::compiled).sum();
    }

    // One compilation's records, from different windows, as one.
    private static MethodRecord merge(List<MethodRecord> records) {
        if (records.size() == 1) {
            return records.get(0);
        }
        // A stub blob's code and stub count are those of the record that knew most stubs.
        MethodRecord first = records.get(0);
        if (first.isStubBlob()) {
            for (MethodRecord record : records) {
                if (record.compileId() > first.compileId() && record.code() != null) {
                    first = record;
                }
            }
        }
        TreeMap<Integer, Integer> counts = new TreeMap<>();
        long total = 0;
        int profileLength = 0;
        boolean missingCounts = false;
        byte[] code = first.code();
        // The latest window's, like the agent, which keeps the last seen.
        int interpreterCall = -1;
        for (MethodRecord record : records) {
            for (int i = 0; i < record.pcOffsets().length; i++) {
                counts.merge(record.pcOffsets()[i], record.counts()[i], Integer::sum);
            }
            total += record.count();
            profileLength = Math.max(profileLength, record.profileLength());
            missingCounts |= record.missingCounts();
            if (code == null) {
                code = record.code();
            }
            if (record.hasInterpreterCall()) {
                interpreterCall = record.interpreterCall();
            }
        }
        int[] offsets = new int[counts.size()];
        int[] values = new int[counts.size()];
        int i = 0;
        for (Map.Entry<Integer, Integer> entry : counts.entrySet()) {
            offsets[i] = entry.getKey();
            values[i++] = entry.getValue();
        }
        return new MethodRecord(profileLength, first.codeBegin(), total, first.compileId(), first.headerOffset(),
                first.codeSize(), first.compLevel(), first.classSignature(), first.methodName(),
                first.methodSignature(), missingCounts, offsets, values, code, interpreterCall);
    }

    private record Compilation(long codeBegin, int compileId, String name) {}
}
