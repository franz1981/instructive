package instructive.recording;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One sampling window, between two resets of the agent's counts: a CHUNK section.
 *
 * @param startNanos when the window started, in nanoseconds since the epoch
 * @param endNanos when it ended
 * @param compiled samples in JIT-compiled code
 * @param interpreted samples in the interpreter
 * @param stub samples in other code in the code cache, including StubRoutines samples
 *     whose compiled caller wasn't found
 * @param nativeCode samples outside the code cache
 * @param unknown samples that couldn't be classified
 * @param methods the methods sampled in the window, each at least once
 * @param stubCalls samples in StubRoutines linked to the compiled calls that reached them,
 *     sorted, each (call, compile id, stub PC, via) once: a stub blob's record holds exactly
 *     these samples
 * @param unlinkedStubSamples samples in StubRoutines whose compiled caller wasn't found,
 *     attributed to nothing but {@code stub}
 */
public record Window(
        long startNanos,
        long endNanos,
        long compiled,
        long interpreted,
        long stub,
        long nativeCode,
        long unknown,
        List<MethodRecord> methods,
        List<StubCall> stubCalls,
        long unlinkedStubSamples) {

    public Window {
        if (compiled < 0 || interpreted < 0 || stub < 0 || nativeCode < 0 || unknown < 0 || unlinkedStubSamples < 0) {
            throw new IllegalArgumentException("negative sample count");
        }
        methods = List.copyOf(methods);
        List<StubCall> sorted = new ArrayList<>(stubCalls);
        Collections.sort(sorted);
        for (int i = 1; i < sorted.size(); i++) {
            StubCall previous = sorted.get(i - 1);
            StubCall next = sorted.get(i);
            if (previous.call() == next.call() && previous.compileId() == next.compileId()
                    && previous.stubPc() == next.stubPc() && previous.via() == next.via()) {
                throw new IllegalArgumentException("a stub call twice: " + next);
            }
        }
        stubCalls = List.copyOf(sorted);
    }

    /** A window whose StubRoutines samples were all linked to their calls. */
    public Window(long startNanos, long endNanos, long compiled, long interpreted, long stub, long nativeCode,
            long unknown, List<MethodRecord> methods, List<StubCall> stubCalls) {
        this(startNanos, endNanos, compiled, interpreted, stub, nativeCode, unknown, methods, stubCalls, 0);
    }

    /** A window without stub calls, as one written before format 1.3 reads. */
    public Window(long startNanos, long endNanos, long compiled, long interpreted, long stub, long nativeCode,
            long unknown, List<MethodRecord> methods) {
        this(startNanos, endNanos, compiled, interpreted, stub, nativeCode, unknown, methods, List.of());
    }
}
