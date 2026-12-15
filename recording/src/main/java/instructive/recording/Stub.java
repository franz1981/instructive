package instructive.recording;

import java.util.Objects;

/**
 * One of HotSpot's StubRoutines, an intrinsic it generates once and never frees (an array
 * copy, {@code Arrays.hashCode}, {@code String.indexOf}...): {@code length} bytes of code at
 * {@code address}, named as HotSpot names it ({@code jint_disjoint_arraycopy}). Stubs are
 * packed into a few code blobs, each recorded as a method whose code holds every stub in it,
 * so a stub's samples and code are found in the method record whose code covers its
 * address.
 */
public record Stub(long address, int length, String name) implements Comparable<Stub> {
    public Stub {
        if (address < 0) {
            throw new IllegalArgumentException("a stub's address must not be negative: " + address);
        }
        if (length <= 0) {
            throw new IllegalArgumentException("a stub's length must be positive: " + length);
        }
        Objects.requireNonNull(name, "name");
    }

    /** The address just past the stub's code. */
    public long end() {
        return address + length;
    }

    /** Whether {@code pc} is in the stub's code. */
    public boolean contains(long pc) {
        return pc >= address && pc < end();
    }

    @Override
    public int compareTo(Stub other) {
        int byAddress = Long.compare(address, other.address);
        return byAddress != 0 ? byAddress : Integer.compare(length, other.length);
    }
}
