package instructive.analyse.report;

import instructive.recording.MethodRecord;
import instructive.recording.Recording;
import instructive.recording.Window;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A recording's compiled methods, hottest first: each compilation's samples summed over
 * every window, as one {@link MethodRecord}, ranked by its total. A method compiled more
 * than once (at another tier, or again after deoptimising) has a record per compilation.
 *
 * @param recording the recording
 * @param methods   the compilations, by descending samples; ties by name, then compile id
 */
public record Hotspots(Recording recording, List<MethodRecord> methods) {
    public Hotspots {
        methods = List.copyOf(methods);
    }

    public static Hotspots of(Recording recording) {
        Map<Compilation, List<MethodRecord>> byCompilation = new LinkedHashMap<>();
        for (Window window : recording.windows()) {
            for (MethodRecord method : window.methods()) {
                Compilation key = new Compilation(method.codeBegin(), method.compileId(), method.name());
                byCompilation.computeIfAbsent(key, unused -> new ArrayList<>()).add(method);
            }
        }
        List<MethodRecord> merged = new ArrayList<>(byCompilation.size());
        for (List<MethodRecord> records : byCompilation.values()) {
            merged.add(merge(records));
        }
        merged.sort(Comparator.comparingLong(MethodRecord::count).reversed()
                .thenComparing(MethodRecord::name)
                .thenComparingInt(MethodRecord::compileId));
        return new Hotspots(recording, merged);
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
        MethodRecord first = records.get(0);
        if (records.size() == 1) {
            return first;
        }
        TreeMap<Integer, Integer> counts = new TreeMap<>();
        long total = 0;
        int profileLength = 0;
        boolean missingCounts = false;
        byte[] code = null;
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
