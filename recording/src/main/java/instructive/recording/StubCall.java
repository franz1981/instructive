package instructive.recording;

/**
 * Samples in a StubRoutines stub, linked to the compiled call that reached it: {@code count}
 * samples at {@code stubPc}, in a stub blob's code, taken while the stub was running for the
 * call instruction at {@code call} in the compilation {@code compileId} (whose method record
 * has the same samples there). {@code call} is in the call instruction: its first byte on
 * AArch64, its last on x86-64, where the agent can't tell how long the call is. A call site's entries give the distribution over the
 * stubs' code of its own calls, which may be in a stub the one it called calls in turn
 * ({@code jint_disjoint_arraycopy} calling {@code copy_byte_f}).
 */
public record StubCall(long call, int compileId, long stubPc, long count) implements Comparable<StubCall> {
    public StubCall {
        if (call < 0 || stubPc < 0 || count <= 0) {
            throw new IllegalArgumentException("a stub call needs addresses and samples: " + call + ", " + stubPc + ", "
                    + count);
        }
    }

    @Override
    public int compareTo(StubCall other) {
        int order = Long.compare(call, other.call);
        if (order == 0) {
            order = Integer.compare(compileId, other.compileId);
        }
        return order != 0 ? order : Long.compare(stubPc, other.stubPc);
    }
}
