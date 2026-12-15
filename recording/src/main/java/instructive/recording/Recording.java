package instructive.recording;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Everything in a recording file: where it was made, each window's sampled methods, and
 * the JVM's StubRoutines, sorted by address. {@link RecordingWriter} writes one and
 * {@link RecordingReader} reads it back; the format is specified in
 * {@code recording/FORMAT.md}.
 */
public record Recording(Environment environment, List<Window> windows, List<Stub> stubs) {
    public Recording {
        Objects.requireNonNull(environment, "environment");
        windows = List.copyOf(windows);
        List<Stub> sorted = new ArrayList<>(stubs);
        Collections.sort(sorted);
        stubs = List.copyOf(sorted);
    }

    /** A recording without stubs, as one written before format 1.3 reads. */
    public Recording(Environment environment, List<Window> windows) {
        this(environment, windows, List.of());
    }

    /** The stub whose code contains {@code pc}, if any. */
    public Optional<Stub> stubAt(long pc) {
        int low = 0;
        int high = stubs.size();
        // The last stub starting at or before pc.
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (stubs.get(middle).address() <= pc) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low > 0 && stubs.get(low - 1).contains(pc) ? Optional.of(stubs.get(low - 1)) : Optional.empty();
    }
}
