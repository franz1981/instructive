package instructive.recording;

import java.nio.charset.StandardCharsets;

/** Constants of the recording format, specified in {@code recording/FORMAT.md}. */
public final class RecordingFormat {
    /** The 8 bytes every recording starts with. */
    static final byte[] MAGIC = "INSTRUCT".getBytes(StandardCharsets.US_ASCII);

    /** The major version written; readers reject any other. */
    public static final int MAJOR_VERSION = 1;

    /**
     * The minor version written; readers read this one and earlier. 1 added the CPU's
     * identification and name to the HEADER, 2 the call into the interpreter to the end
     * of each method record, 3 the STUBS section and stub calls at the end of each CHUNK.
     */
    public static final int MINOR_VERSION = 3;

    static final int HEADER = 0x01;
    static final int DICTIONARY = 0x02;
    static final int CHUNK = 0x03;
    static final int STUBS = 0x04;

    /** Method record flag: some samples aren't in the counters. */
    static final int MISSING_COUNTS = 1;

    /** Method record flag: {@code code_size} bytes of code follow the counters. */
    static final int CODE_FOLLOWS = 1 << 1;

    private RecordingFormat() {}
}
