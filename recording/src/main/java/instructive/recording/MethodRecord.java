package instructive.recording;

import java.util.Arrays;
import java.util.Objects;

/**
 * A compiled method sampled in one window: its compilation, as the agent's
 * {@code CompiledMethod} record holds it, its name, its non-zero per-PC counters and,
 * where captured, its machine code.
 *
 * <p>The counters are parallel arrays: {@code counts[i]} samples were taken with the PC
 * at {@code codeBegin + pcOffsets[i]}. Offsets are in bytes, strictly ascending, and every
 * count is positive.
 *
 * @param profileLength bytes of code, from {@code codeBegin}, the counters cover
 * @param codeBegin the address of the method's first instruction
 * @param count samples anywhere in the method in this window; at least 1
 * @param compileId the JIT compilation id, -1 if unknown
 * @param headerOffset how far before {@code codeBegin} the nmethod starts
 * @param codeSize bytes of instructions and stubs, saturated at 65535
 * @param compLevel the tiered compilation level, -1 if unknown
 * @param classSignature the declaring class's signature, {@code Ljava/lang/String;}
 * @param methodName the method's name, {@code hashCode}
 * @param methodSignature the method's signature, {@code ()I}
 * @param missingCounts whether some samples aren't in the counters, because the agent's
 *     counter storage was full
 * @param pcOffsets the byte offsets from {@code codeBegin} of the sampled PCs
 * @param counts the samples at each of {@code pcOffsets}
 * @param code {@code codeSize} bytes of machine code from {@code codeBegin}, or null if
 *     it wasn't captured
 * @param interpreterCall the byte offset from {@code codeBegin} of a call that went into
 *     the interpreter (a sample was in the C2I adapter it entered) in this window, or -1
 *     if none was seen; the agent keeps one, the last seen
 */
public record MethodRecord(
        int profileLength,
        long codeBegin,
        long count,
        int compileId,
        int headerOffset,
        int codeSize,
        int compLevel,
        String classSignature,
        String methodName,
        String methodSignature,
        boolean missingCounts,
        int[] pcOffsets,
        int[] counts,
        byte[] code,
        int interpreterCall) {

    /** A record with no call into the interpreter seen, as recordings before 1.2 have. */
    public MethodRecord(int profileLength, long codeBegin, long count, int compileId, int headerOffset, int codeSize,
            int compLevel, String classSignature, String methodName, String methodSignature, boolean missingCounts,
            int[] pcOffsets, int[] counts, byte[] code) {
        this(profileLength, codeBegin, count, compileId, headerOffset, codeSize, compLevel, classSignature, methodName,
                methodSignature, missingCounts, pcOffsets, counts, code, -1);
    }

    public MethodRecord {
        Objects.requireNonNull(classSignature, "classSignature");
        Objects.requireNonNull(methodName, "methodName");
        Objects.requireNonNull(methodSignature, "methodSignature");
        Objects.requireNonNull(pcOffsets, "pcOffsets");
        Objects.requireNonNull(counts, "counts");
        if (pcOffsets.length != counts.length) {
            throw new IllegalArgumentException(pcOffsets.length + " offsets but " + counts.length + " counts");
        }
        if (profileLength < 0 || headerOffset < 0 || codeSize < 0) {
            throw new IllegalArgumentException("negative length in " + classSignature + methodName + methodSignature);
        }
        if (count < 1) {
            throw new IllegalArgumentException("only sampled methods are recorded: " + classSignature + methodName);
        }
        for (int i = 0; i < pcOffsets.length; i++) {
            if (pcOffsets[i] < 0 || (i > 0 && pcOffsets[i] <= pcOffsets[i - 1])) {
                throw new IllegalArgumentException("PC offsets must be ascending and non-negative: " + Arrays.toString(pcOffsets));
            }
            if (counts[i] <= 0) {
                throw new IllegalArgumentException("only non-zero counters are recorded, at offset " + pcOffsets[i]);
            }
        }
        if (code != null && code.length != codeSize) {
            throw new IllegalArgumentException(code.length + " bytes of code but code size " + codeSize);
        }
        if (interpreterCall < -1 || interpreterCall >= profileLength) {
            throw new IllegalArgumentException("interpreter call at " + interpreterCall + " outside the " + profileLength
                    + " bytes the counters cover");
        }
    }

    /** Whether a call into the interpreter was seen: {@link #interpreterCall()} isn't -1. */
    public boolean hasInterpreterCall() {
        return interpreterCall >= 0;
    }

    /** The samples at {@code pcOffset} bytes from {@link #codeBegin()}, 0 if none. */
    public int countAt(int pcOffset) {
        int i = Arrays.binarySearch(pcOffsets, pcOffset);
        return i < 0 ? 0 : counts[i];
    }

    /** The sum of the counters. */
    public long sampled() {
        long sum = 0;
        for (int count : counts) {
            sum += count;
        }
        return sum;
    }

    /** {@code package.Class.name(signature)}, as the agent formats names. */
    /** The class signature of a blob of StubRoutines stubs: see {@link #isStubBlob()}. */
    public static final String STUB_CLASS = "StubRoutines";

    /**
     * Whether this is a blob of HotSpot's StubRoutines (its intrinsics), or part of one,
     * rather than a compiled method: class signature {@value #STUB_CLASS}, which no JVM
     * class signature can be. Its compile id counts the stubs known in its code, so it
     * grows between windows, and {@link Recording#stubs()} names them.
     */
    public boolean isStubBlob() {
        return STUB_CLASS.equals(classSignature);
    }

    public String name() {
        String type = classSignature;
        if (type.length() >= 2 && type.startsWith("L") && type.endsWith(";")) {
            type = type.substring(1, type.length() - 1);
        }
        return type.replace('/', '.') + '.' + methodName + methodSignature;
    }

    // Arrays compare by content, so records read back equal the ones written.
    @Override
    public boolean equals(Object other) {
        return other instanceof MethodRecord that
                && profileLength == that.profileLength
                && codeBegin == that.codeBegin
                && count == that.count
                && compileId == that.compileId
                && headerOffset == that.headerOffset
                && codeSize == that.codeSize
                && compLevel == that.compLevel
                && missingCounts == that.missingCounts
                && interpreterCall == that.interpreterCall
                && classSignature.equals(that.classSignature)
                && methodName.equals(that.methodName)
                && methodSignature.equals(that.methodSignature)
                && Arrays.equals(pcOffsets, that.pcOffsets)
                && Arrays.equals(counts, that.counts)
                && Arrays.equals(code, that.code);
    }

    @Override
    public int hashCode() {
        return Objects.hash(codeBegin, compileId, count, methodName) * 31 + Arrays.hashCode(counts);
    }

    @Override
    public String toString() {
        return "MethodRecord[" + name() + " L" + compLevel + " #" + compileId + " @" + Long.toHexString(codeBegin)
                + " size=" + codeSize + " count=" + count + " pcs=" + pcOffsets.length
                + (code == null ? " no code" : "") + (missingCounts ? " missing counts" : "")
                + (interpreterCall >= 0 ? " interpreter call +0x" + Integer.toHexString(interpreterCall) : "") + "]";
    }
}
