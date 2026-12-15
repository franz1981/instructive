package instructive.recording;

/**
 * Samples in a StubRoutines stub, linked to the compiled call that reached it: {@code count}
 * samples at {@code stubPc}, in a stub blob's code, taken while the stub was running for the
 * call instruction at {@code call} in the compilation {@code compileId} (whose method record
 * has the same samples there). {@code call} is in the call instruction: its first byte on
 * AArch64, its last on x86-64, where the agent can't tell how long the call is. A call
 * site's entries give the distribution over the stubs' code of its own calls, which may be
 * in a stub the one it called calls in turn ({@code jint_disjoint_arraycopy} calling
 * {@code copy_byte_f}). {@code via} is then the call, in the stub the compiled call entered,
 * that led on towards {@code stubPc}, written like {@code call}, or 0 if none was seen (the
 * PC is in that stub, or the outer stub kept no frame): it tells apart samples in a stub the
 * outer stub calls from more than one place. A stale return address can make it a call that
 * doesn't lead to {@code stubPc}'s stub, which readers ignore.
 */
public record StubCall(long call, int compileId, long stubPc, long via, long count) implements Comparable<StubCall> {
    public StubCall {
        if (call < 0 || stubPc < 0 || via < 0 || count <= 0) {
            throw new IllegalArgumentException("a stub call needs addresses and samples: " + call + ", " + stubPc + ", "
                    + via + ", " + count);
        }
    }

    /** Samples reached through no call in an outer stub that the agent saw. */
    public StubCall(long call, int compileId, long stubPc, long count) {
        this(call, compileId, stubPc, 0, count);
    }

    @Override
    public int compareTo(StubCall other) {
        int order = Long.compare(call, other.call);
        if (order == 0) {
            order = Integer.compare(compileId, other.compileId);
        }
        if (order == 0) {
            order = Long.compare(stubPc, other.stubPc);
        }
        return order != 0 ? order : Long.compare(via, other.via);
    }
}
