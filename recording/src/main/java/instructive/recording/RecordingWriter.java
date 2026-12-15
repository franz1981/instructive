package instructive.recording;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Writes a recording in the format specified in {@code recording/FORMAT.md}: the magic and
 * version, a HEADER, a DICTIONARY of every string the methods use, then one CHUNK per
 * window. Each method's machine code is written only in its first record that has it;
 * later records of the same compilation (compile id and address) leave it out, and
 * {@link RecordingReader} restores it.
 *
 * <p>An open writer ({@link #open}, {@link #create}) encodes each window straight into a
 * memory-mapped file as it is given, nothing staged on the heap: the file is remapped
 * larger when full, and each section's length, known only once its payload is written,
 * goes in 5 bytes reserved before it. Only the dictionary and the compilations whose code
 * has been written stay on the heap. The dictionary comes first in the file but grows with
 * every window, so the chunks are written from the start of the file, and {@link #close()}
 * encodes the header and dictionary after them to learn their length, moves the chunks up
 * by that much, encodes them again at the start, and truncates the file to its length.
 * Until then the file isn't a readable recording.
 */
public final class RecordingWriter implements Closeable {
    /** How much of the file is mapped at first; the mapping doubles when full. */
    static final int INITIAL_CAPACITY = 4 << 20;

    // The largest single mapping, and so the largest recording.
    private static final long MAX_CAPACITY = Integer.MAX_VALUE;

    // Chunks are moved this many bytes at a time when closing.
    private static final int MOVE_BLOCK = 64 << 10;

    private final Environment environment;
    private final FileChannel channel;
    private final Chunks chunks;
    private final Encoder encoder;
    private boolean closed;
    // Written with the header when closing.
    private List<Stub> stubs = List.of();

    private RecordingWriter(Environment environment, FileChannel channel, int capacity) throws IOException {
        this.environment = environment;
        this.channel = channel;
        this.chunks = new Chunks(environment.instructionSizeShift());
        this.encoder = new Encoder(channel.map(FileChannel.MapMode.READ_WRITE, 0, capacity), this::remap);
        // A trial run, overwritten by the chunks, so a header that can't be written (a
        // negative field, U+0000 in a string) is refused now, not when closing.
        try {
            chunks.prefix(environment, stubs, encoder);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } finally {
            encoder.position(0);
        }
    }

    /**
     * Sets the StubRoutines written when the recording is closed, replacing any set before.
     * The JVM only ever adds stubs, so the latest table holds every stub the windows' code
     * contains.
     *
     * @throws IllegalArgumentException if a name contains U+0000; the stubs set before stay
     */
    public synchronized void stubs(Collection<Stub> stubs) {
        List<Stub> sorted = new ArrayList<>(stubs);
        Collections.sort(sorted);
        for (Stub stub : sorted) {
            if (stub.name().indexOf('\0') >= 0) {
                throw new IllegalArgumentException("strings can't contain U+0000: " + stub.name().replace('\0', '?'));
            }
        }
        this.stubs = List.copyOf(sorted);
    }

    /**
     * Creates or replaces {@code file} and maps it, ready for windows. Close the writer to
     * finish the recording.
     */
    public static RecordingWriter open(Path file, Environment environment) throws IOException {
        return open(file, environment, INITIAL_CAPACITY, true);
    }

    /**
     * Creates {@code file}, which mustn't exist, and maps it, ready for windows. Close the
     * writer to finish the recording.
     *
     * @throws java.nio.file.FileAlreadyExistsException if {@code file} exists; it is left
     *     as it is
     */
    public static RecordingWriter create(Path file, Environment environment) throws IOException {
        return open(file, environment, INITIAL_CAPACITY, false);
    }

    static RecordingWriter open(Path file, Environment environment, int initialCapacity) throws IOException {
        return open(file, environment, initialCapacity, true);
    }

    private static RecordingWriter open(Path file, Environment environment, int initialCapacity, boolean replace)
            throws IOException {
        FileChannel channel = replace
                ? FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.READ, StandardOpenOption.WRITE)
                : FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
                        StandardOpenOption.WRITE);
        try {
            return new RecordingWriter(environment, channel, initialCapacity);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    // The encoder's growth: a mapping of the same file, at least `needed` bytes and
    // double the last. The encoder uses only the new one, so the old one is unmapped.
    private ByteBuffer remap(ByteBuffer current, long needed) throws IOException {
        if (needed > MAX_CAPACITY) {
            throw new IOException("the recording would pass " + MAX_CAPACITY + " bytes");
        }
        long capacity = Math.min(MAX_CAPACITY, Math.max(needed, 2L * current.capacity()));
        ByteBuffer bigger = channel.map(FileChannel.MapMode.READ_WRITE, 0, capacity);
        Unmapper.unmap(current);
        return bigger;
    }

    /**
     * Appends {@code window} as a chunk, encoded straight into the mapped file.
     *
     * @throws IllegalArgumentException if a counter offset isn't a multiple of the
     *     instruction size, or a string contains U+0000; nothing is written
     * @throws IOException if the file couldn't grow, or the recording would pass 2 GiB;
     *     nothing is written
     */
    public synchronized void write(Window window) throws IOException {
        if (closed) {
            throw new IOException("the recording is closed");
        }
        try {
            chunks.encode(window, encoder);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /**
     * Finishes the recording: writes the header and dictionary before the chunks and
     * truncates the file to its length. Does nothing if already closed.
     */
    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            int end = encoder.position();
            // Encoded after the chunks first, only to learn its length.
            chunks.prefix(environment, stubs, encoder);
            int length = encoder.position() - end;
            // Move the chunks up from the end, a block at a time, so nothing is overwritten
            // before it has been moved; the prefix encoded after them is overwritten.
            ByteBuffer mapped = encoder.buffer();
            byte[] block = new byte[Math.min(MOVE_BLOCK, Math.max(end, 1))];
            for (int to = end; to > 0; ) {
                int size = Math.min(block.length, to);
                int from = to - size;
                mapped.get(from, block, 0, size);
                mapped.put(from + length, block, 0, size);
                to = from;
            }
            encoder.position(0);
            chunks.prefix(environment, stubs, encoder);
            ((MappedByteBuffer) encoder.buffer()).force();
            // Nothing uses the mapping once closed.
            Unmapper.unmap(encoder.buffer());
            channel.truncate(end + length);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } finally {
            channel.close();
        }
    }

    /** Writes {@code recording} to {@code file}, replacing it, through a mapping. */
    public static void write(Recording recording, Path file) throws IOException {
        try (RecordingWriter writer = open(file, recording.environment())) {
            writer.stubs(recording.stubs());
            for (Window window : recording.windows()) {
                writer.write(window);
            }
        }
    }

    /**
     * Writes {@code recording} to {@code out}, which is left open. The same bytes as
     * {@link #write(Recording, Path)}, encoded on the heap.
     *
     * @throws IllegalArgumentException if a counter offset isn't a multiple of the
     *     instruction size, or a string contains U+0000
     */
    public static void write(Recording recording, OutputStream out) throws IOException {
        Chunks chunks = new Chunks(recording.environment().instructionSizeShift());
        Encoder body = Encoder.onHeap(1 << 16);
        Encoder prefix = Encoder.onHeap(1 << 12);
        try {
            for (Window window : recording.windows()) {
                chunks.encode(window, body);
            }
            chunks.prefix(recording.environment(), recording.stubs(), prefix);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        prefix.writeTo(out);
        body.writeTo(out);
        out.flush();
    }

    /**
     * Encodes chunks, assigning dictionary codes (dense from 0, in the order strings are
     * first met) and remembering which compilations' code has been written, then the
     * magic, version, header and dictionary that go before them.
     */
    private static final class Chunks {
        private final int shift;
        private final Map<String, Integer> codes = new HashMap<>();
        // The strings by code, so in code order.
        private final List<String> strings = new ArrayList<>();
        private final Set<CompilationKey> codeWritten = new HashSet<>();
        // What the window being encoded added, undone if it fails.
        private final List<CompilationKey> codeAdded = new ArrayList<>();
        private final CompilationKey probe = new CompilationKey(0, 0);

        Chunks(int shift) {
            this.shift = shift;
        }

        // Appends one CHUNK section. A window that fails to encode leaves no trace: the
        // position goes back to where it began, and its strings and code are forgotten.
        void encode(Window window, Encoder out) {
            int start = out.position();
            int stringsBefore = strings.size();
            codeAdded.clear();
            try {
                int lengthAt = out.beginSection(RecordingFormat.CHUNK);
                out.writeUnsigned(window.startNanos(), "window start");
                out.writeUnsigned(window.endNanos(), "window end");
                out.writeVarint(window.compiled());
                out.writeVarint(window.interpreted());
                out.writeVarint(window.stub());
                out.writeVarint(window.nativeCode());
                out.writeVarint(window.unknown());
                List<MethodRecord> methods = window.methods();
                out.writeVarint(methods.size());
                for (int i = 0; i < methods.size(); i++) {
                    writeMethod(methods.get(i), out);
                }
                writeStubCalls(window.stubCalls(), out);
                out.writeVarint(window.unlinkedStubSamples());
                out.endSection(lengthAt);
            } catch (RuntimeException e) {
                out.position(start);
                while (strings.size() > stringsBefore) {
                    codes.remove(strings.remove(strings.size() - 1));
                }
                for (int i = 0; i < codeAdded.size(); i++) {
                    codeWritten.remove(codeAdded.get(i));
                }
                throw e;
            }
        }

        void prefix(Environment environment, List<Stub> stubs, Encoder out) {
            out.writeBytes(RecordingFormat.MAGIC);
            out.writeVarint(RecordingFormat.MAJOR_VERSION);
            out.writeVarint(RecordingFormat.MINOR_VERSION);
            int header = out.beginSection(RecordingFormat.HEADER);
            writeHeader(environment, out);
            out.endSection(header);
            int dictionary = out.beginSection(RecordingFormat.DICTIONARY);
            out.writeVarint(strings.size());
            for (int i = 0; i < strings.size(); i++) {
                out.writeString(strings.get(i));
            }
            out.endSection(dictionary);
            if (!stubs.isEmpty()) {
                writeStubs(stubs, out);
            }
        }

        // Since 1.3: sorted by address, each as the distance from the previous one's.
        private static void writeStubs(List<Stub> stubs, Encoder out) {
            int section = out.beginSection(RecordingFormat.STUBS);
            out.writeVarint(stubs.size());
            long previous = 0;
            for (int i = 0; i < stubs.size(); i++) {
                Stub stub = stubs.get(i);
                out.writeVarint(stub.address() - previous);
                out.writeVarint(stub.length());
                out.writeString(stub.name());
                previous = stub.address();
            }
            out.endSection(section);
        }

        // Strings are written when closing, so they are checked here, while the window can
        // still be refused.
        private int code(String string) {
            Integer code = codes.get(string);
            if (code != null) {
                return code;
            }
            if (string.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("strings can't contain U+0000: " + string.replace('\0', '?'));
            }
            int next = strings.size();
            codes.put(string, next);
            strings.add(string);
            return next;
        }

        // Since 1.3, sorted: each call as the distance from the previous one's, and each
        // stub PC as the signed distance from the previous one's for the same call (the
        // first's from 0), then its via as the signed distance from the stub PC (0 for none).
        private static void writeStubCalls(List<StubCall> stubCalls, Encoder out) {
            out.writeVarint(stubCalls.size());
            long call = 0;
            long stubPc = 0;
            for (int i = 0; i < stubCalls.size(); i++) {
                StubCall stubCall = stubCalls.get(i);
                if (stubCall.call() != call) {
                    stubPc = 0;
                }
                out.writeVarint(stubCall.call() - call);
                out.writeZigzag(stubCall.compileId());
                out.writeZigzag(stubCall.stubPc() - stubPc);
                out.writeZigzag(stubCall.via() == 0 ? 0 : stubCall.via() - stubCall.stubPc());
                out.writeVarint(stubCall.count());
                call = stubCall.call();
                stubPc = stubCall.stubPc();
            }
        }

        private void writeMethod(MethodRecord method, Encoder out) {
            out.writeVarint(method.profileLength());
            out.writeVarint(method.codeBegin());
            out.writeVarint(method.count());
            out.writeZigzag(method.compileId());
            out.writeVarint(method.headerOffset());
            out.writeVarint(method.codeSize());
            out.writeZigzag(method.compLevel());
            out.writeVarint(code(method.classSignature()));
            out.writeVarint(code(method.methodName()));
            out.writeVarint(code(method.methodSignature()));

            boolean writeCode = false;
            if (method.code() != null) {
                // Looked up with a reused key, so a key is only allocated for new code.
                probe.codeBegin = method.codeBegin();
                probe.compileId = method.compileId();
                if (!codeWritten.contains(probe)) {
                    CompilationKey key = new CompilationKey(method.codeBegin(), method.compileId());
                    codeWritten.add(key);
                    codeAdded.add(key);
                    writeCode = true;
                }
            }
            int flags = (method.missingCounts() ? RecordingFormat.MISSING_COUNTS : 0)
                    | (writeCode ? RecordingFormat.CODE_FOLLOWS : 0);
            out.writeVarint(flags);

            int[] offsets = method.pcOffsets();
            int[] counts = method.counts();
            int misaligned = (1 << shift) - 1;
            out.writeVarint(offsets.length);
            int previous = 0;
            for (int i = 0; i < offsets.length; i++) {
                if ((offsets[i] & misaligned) != 0) {
                    throw new IllegalArgumentException("PC offset " + offsets[i] + " in " + method.name()
                            + " isn't a multiple of the instruction size, " + (1 << shift));
                }
                out.writeVarint((offsets[i] - previous) >>> shift);
                out.writeVarint(counts[i]);
                previous = offsets[i];
            }
            if (writeCode) {
                out.writeBytes(method.code());
            }
            // Since 1.2: 0 for none, else 1 + the call's offset in instructions.
            int call = method.interpreterCall();
            if (call >= 0 && (call & misaligned) != 0) {
                throw new IllegalArgumentException("interpreter call offset " + call + " in " + method.name()
                        + " isn't a multiple of the instruction size, " + (1 << shift));
            }
            out.writeVarint(call < 0 ? 0 : (call >>> shift) + 1);
        }
    }

    private static void writeHeader(Environment environment, Encoder out) {
        out.writeUnsigned(environment.createdNanos(), "created");
        out.writeString(environment.osName());
        out.writeString(environment.osVersion());
        out.writeString(environment.osArch());
        out.writeString(environment.libc());
        out.writeUnsigned(environment.cpuCount(), "cpu count");
        out.writeString(environment.vmName());
        out.writeString(environment.vmVendor());
        out.writeString(environment.vmVersion());
        out.writeUnsigned(environment.javaFeatureVersion(), "java feature version");
        out.writeString(environment.gc());
        out.writeUnsigned(environment.maxHeap(), "max heap");
        out.writeVarint(environment.instructionSizeShift());
        out.writeVarint(environment.flags().size());
        List<Environment.VmFlag> flags = environment.flags();
        for (int i = 0; i < flags.size(); i++) {
            out.writeString(flags.get(i).name());
            out.writeString(flags.get(i).value());
        }
        out.writeString(environment.cpu());
        out.writeString(environment.cpuName());
    }

    // A compilation: its code's address and compile id. Mutable only so a lookup can reuse
    // one; a key in a set is never changed.
    private static final class CompilationKey {
        long codeBegin;
        int compileId;

        CompilationKey(long codeBegin, int compileId) {
            this.codeBegin = codeBegin;
            this.compileId = compileId;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof CompilationKey that && codeBegin == that.codeBegin && compileId == that.compileId;
        }

        @Override
        public int hashCode() {
            return Long.hashCode(codeBegin) * 31 + compileId;
        }
    }
}
