package instructive.agenttest;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import instructive.agent.CodeKind;
import instructive.agent.InstructionProfile;
import instructive.agent.Recorder;
import instructive.agent.Sampler;
import instructive.analyse.ControlFlowGraph;
import instructive.analyse.IssueSchedule;
import instructive.analyse.SplicedCode;
import instructive.analyse.report.Analysis;
import instructive.analyse.report.Hotspots;
import instructive.disassemble.Instruction;
import instructive.recording.MethodRecord;
import instructive.recording.Recording;
import instructive.recording.RecordingReader;
import instructive.recording.Stub;
import instructive.recording.StubCall;
import instructive.recording.Window;
import java.io.IOException;
import java.nio.CharBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HotSpot's StubRoutines, the intrinsics it generates (here the array copy {@code
 * System.arraycopy} calls), are packed into a few code blobs. Each blob has profiles of its
 * own, counted per instruction, with its machine code, and {@link Sampler#stubs()} names
 * the stubs at their addresses. A sample in a stub is linked to the compiled call that
 * reached it ({@link Sampler#stubCalls()}) and counted at that call too; one whose call
 * isn't found is counted nowhere but {@link Sampler#unlinkedStubSamples()}, so a blob holds
 * only linked samples. A recording holds all of them.
 */
class StubRoutinesTest {

    @TempDir
    Path directory;

    @AfterEach
    void stop() {
        Sampler.stop();
    }

    @Test
    void listsStubs() {
        assumeTrue(Sampler.codeCacheAvailable(), "the code cache's layout is unavailable");
        List<Stub> stubs = Sampler.stubs();
        // Every JDK generates the array copies at startup.
        assertTrue(stubs.stream().anyMatch(stub -> stub.name().contains("arraycopy")), stubs::toString);
        Set<Long> addresses = new HashSet<>();
        for (int i = 0; i < stubs.size(); i++) {
            assertTrue(addresses.add(stubs.get(i).address()), "once each: " + stubs.get(i));
            assertFalse(stubs.get(i).name().startsWith("StubRoutines"), "not a blob: " + stubs.get(i));
            if (i > 0) {
                assertTrue(stubs.get(i - 1).address() < stubs.get(i).address(), "sorted");
            }
        }
        // Each stub is inside a blob's profile, whose compile id counts the stubs in it.
        List<InstructionProfile> blobs = blobs();
        Map<Long, Integer> stubsIn = new HashMap<>();
        for (Stub stub : stubs) {
            InstructionProfile blob = blobs.stream()
                    .filter(b -> stub.address() >= b.address() && stub.address() < b.address() + b.methodSize())
                    .findFirst().orElseThrow(() -> new AssertionError("no blob holds " + stub + " in " + blobs));
            assertTrue(blob.name().startsWith("StubRoutines."), blob::toString);
            assertEquals(-1, blob.compLevel(), blob::toString);
            stubsIn.merge(blob.address(), 1, Integer::sum);
        }
        for (InstructionProfile blob : blobs) {
            // A stub spanning two parts of a large blob counts in both.
            assertTrue(blob.compileId() >= stubsIn.getOrDefault(blob.address(), 0), blob::toString);
        }
    }

    @Test
    void profilesStubs() throws IOException {
        // Stubs are found through the code cache's layout (not on macOS JDKs before 25).
        assumeTrue(Sampler.codeCacheAvailable(), "the code cache's layout is unavailable");
        int[] source = new int[1 << 16];
        int[] target = new int[source.length];
        for (int i = 0; i < source.length; i++) {
            source[i] = i;
        }
        long sink = 0;
        for (int i = 0; i < 2000; i++) {
            sink += copy(source, target); // compile it
        }
        Path file = directory.resolve("stubs.rec");
        Sampler.resetCounts();
        Recorder recorder = new Recorder(file);
        assertTrue(Sampler.start());
        try {
            long deadline = System.nanoTime() + 1_000_000_000L;
            while (System.nanoTime() < deadline) {
                sink += copy(source, target);
            }
        } finally {
            Sampler.stop();
        }
        Map<CodeKind, Long> kinds = Sampler.kindCounts();
        List<StubCall> stubCalls = Sampler.stubCalls();
        List<InstructionProfile> sampled = new ArrayList<>();
        for (InstructionProfile blob : blobs()) {
            if (blob.total() > 0) {
                sampled.add(blob);
            }
        }
        long unlinked = Sampler.unlinkedStubSamples();
        String report = "kinds " + kinds + ", blobs " + sampled + ", stub calls " + stubCalls + ", unlinked " + unlinked
                + " (" + sink + ")";
        InstructionProfile hottest = sampled.stream().max((a, b) -> Long.compare(a.total(), b.total())).orElse(null);
        assertNotNull(hottest, report);
        // Nearly all the time is in copying, in a blob's code, all of it on instructions.
        assertTrue(hottest.total() * 2 >= kinds.values().stream().mapToLong(Long::longValue).sum(), report);
        assertEquals(hottest.total(), hottest.sampled(), report);

        // Linked to the compiled calls that reached the stubs, in copy() or in this method's
        // loop (compiled on stack replacement, with copy() inlined): every one of the blobs'
        // samples, which hold nothing else, each at a call that its caller's profile counts
        // them at too, and as compiled; few samples in stubs had no caller found.
        long blobSamples = sampled.stream().mapToLong(InstructionProfile::total).sum();
        Map<Long, Long> byCall = new HashMap<>();
        for (StubCall stubCall : stubCalls) {
            assertTrue(sampled.stream().anyMatch(blob -> stubCall.stubPc() >= blob.address()
                    && stubCall.stubPc() < blob.address() + blob.methodSize()), "in a blob: " + report);
            byCall.merge(stubCall.call(), stubCall.count(), Long::sum);
        }
        long linked = byCall.values().stream().mapToLong(Long::longValue).sum();
        assertEquals(blobSamples, linked, report);
        assertTrue(unlinked * 10 <= linked, report);
        long call = byCall.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey();
        int compileId = stubCalls.stream().filter(c -> c.call() == call).findFirst().orElseThrow().compileId();
        InstructionProfile caller = compiled(call, compileId);
        assertNotNull(caller, "no compiled method holds the call: " + report);
        assertTrue(caller.name().contains("StubRoutinesTest"), caller + ": " + report);
        assertTrue(caller.count((int) (call - caller.address())) >= byCall.get(call), caller + ": " + report);
        assertTrue(kinds.get(CodeKind.STUB) * 10 <= blobSamples, report);
        assertEquals(0, Sampler.droppedStubCalls(), report);

        // The stub with most samples is a copy: the int array copy (jint_disjoint_arraycopy,
        // arrayof_jint_disjoint_arraycopy...) or, on AArch64 JDK 25, the bulk copy it calls,
        // copy_byte_f.
        List<Stub> stubs = Sampler.stubs();
        Recording names = new Recording(Recorder.currentEnvironment(), List.of(), stubs);
        Map<String, Long> byStub = new HashMap<>();
        CharBuffer counts = hottest.counts();
        for (int i = 0; i < counts.limit(); i++) {
            long pc = hottest.address() + (long) i * hottest.bytesPerCount();
            if (counts.get(i) > 0) {
                String name = names.stubAt(pc).map(Stub::name).orElse("(between stubs)");
                byStub.merge(name, (long) counts.get(i), Long::sum);
            }
        }
        String hottestStub = byStub.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey();
        assertTrue(hottestStub.contains("copy"), report + ", by stub " + byStub);

        // A via is a call in a stub. Samples in the bulk copy came through the int copy's
        // call of it, nearly all of them with that via (a sample before the int copy's
        // frame is built or after it is gone has none).
        for (StubCall stubCall : stubCalls) {
            if (stubCall.via() != 0) {
                assertTrue(names.stubAt(stubCall.via()).isPresent(), "via outside the stubs: " + report);
            }
        }
        if (hottestStub.equals("copy_byte_f")) {
            long inBulk = 0;
            long through = 0;
            for (StubCall stubCall : stubCalls) {
                if (names.stubAt(stubCall.stubPc()).map(Stub::name).orElse("").equals("copy_byte_f")) {
                    inBulk += stubCall.count();
                    if (names.stubAt(stubCall.via()).map(Stub::name).orElse("").contains("jint")) {
                        through += stubCall.count();
                    }
                }
            }
            assertTrue(through * 10 >= inBulk * 9, through + " of " + inBulk + " through the int copy: " + report);
        }

        byte[] code = hottest.machineCode().orElseThrow(() -> new AssertionError("no code: " + report));
        assertEquals(hottest.methodSize(), code.length, report);

        // Recorded: the blob with its code, and the stubs.
        Window window = recorder.capture();
        recorder.close();
        Recording recording = RecordingReader.read(file);
        MethodRecord blob = recording.windows().get(0).methods().stream()
                .filter(m -> m.codeBegin() == hottest.address())
                .findFirst().orElseThrow(() -> new AssertionError("not recorded: " + window.methods()));
        assertEquals(hottest.name(), blob.name());
        assertEquals("StubRoutines", blob.classSignature());
        assertEquals("", blob.methodSignature());
        assertEquals(hottest.compileId(), blob.compileId());
        assertArrayEquals(code, blob.code());
        assertEquals(stubs, recording.stubs());
        assertEquals(window.stubCalls(), recording.windows().get(0).stubCalls());
        assertEquals(unlinked, recording.windows().get(0).unlinkedStubSamples(), report);
        // Intrinsics are hotspots only through their callers.
        assertTrue(Hotspots.of(recording).methods().stream().noneMatch(MethodRecord::isStubBlob), report);
        long recordedCall = call;
        assertTrue(window.stubCalls().stream().anyMatch(c -> c.call() == recordedCall), report);
        int hottestPc = blob.pcOffsets()[0];
        for (int i = 0; i < blob.pcOffsets().length; i++) {
            if (blob.counts()[i] > blob.countAt(hottestPc)) {
                hottestPc = blob.pcOffsets()[i];
            }
        }
        assertTrue(recording.stubAt(blob.codeBegin() + hottestPc).isPresent(), report);

        // Spliced into the caller from the recording, as gantt charts it: the stubs' copies
        // at the call hold its samples, and the hottest loop runs through them (the copy
        // loop in a stub, or on a CPU whose copy is loop-free, the caller's own loop).
        Hotspots hotspots = Hotspots.of(recording);
        MethodRecord callerRecord = hotspots.methods().stream()
                .filter(m -> !m.isStubBlob() && m.compileId() == compileId && recordedCall >= m.codeBegin()
                        && recordedCall < m.codeBegin() + m.codeSize())
                .findFirst().orElseThrow(() -> new AssertionError("caller not recorded: " + report));
        Analysis analysis = Analysis.of(recording.environment());
        List<Instruction> callerCode = analysis.disassembler().decodeAll(callerRecord.code(), callerRecord.codeBegin());
        SplicedCode spliced = analysis.splice(callerCode, hotspots);
        String splices = spliced.splices().stream()
                .map(s -> s.stub().name() + " at " + spliced.location(s.call(), callerRecord.codeBegin())).toList().toString();
        assertFalse(spliced.splices().isEmpty(), "nothing spliced: " + report);
        List<SplicedCode.StubSample> linkedSamples = hotspots.linkedStubSamples(callerRecord);
        long[] samples = spliced.samples(Analysis.samples(callerRecord, callerCode), linkedSamples);
        long linkedToCaller = linkedSamples.stream().mapToLong(SplicedCode.StubSample::count).sum();
        long inCopies = 0;
        for (int i = spliced.methodLength(); i < samples.length; i++) {
            inCopies += samples[i];
        }
        assertTrue(inCopies * 10 >= linkedToCaller * 9, inCopies + " of " + linkedToCaller + " in " + splices);
        ControlFlowGraph controlFlow = spliced.controlFlow();
        int loop = IssueSchedule.hottestLoop(controlFlow, samples);
        assertTrue(loop >= 0, "no loop: " + splices);
        boolean throughCopies = controlFlow.loops().get(loop).blocks().stream()
                .anyMatch(b -> spliced.spliceAt(controlFlow.blocks().get(b).start()).isPresent());
        assertTrue(throughCopies, "hottest loop not through a stub: " + splices);
    }

    /**
     * A stub called by the interpreter is not counted: the interpreter's {@code Math.sin}
     * entry calls the {@code dsin} stub, and the interpreted method's frame holds its own
     * return address, into the compiled loop that called it, which a walk past the
     * interpreter would take for the stub's caller (it did: 83 of 168 samples linked to the
     * loop's call of the interpreted method on macOS AArch64 JDK 25). Its samples count as
     * interpreted, in no stub call and no blob. Called from compiled code, the stub is.
     */
    @Test
    void ignoresStubsTheInterpreterCalls() {
        Recording names = new Recording(Recorder.currentEnvironment(), List.of(), Sampler.stubs());
        // dsin on JDK 25; JDK 17 names it after the libm code it comes from.
        Stub dsin = Sampler.stubs().stream().filter(stub -> stub.name().toLowerCase(Locale.ROOT).matches("(libm)?d?sin"))
                .findFirst().orElse(null);
        assumeTrue(dsin != null, () -> "no sine stub on this JVM: "
                + Sampler.stubs().stream().map(Stub::name).filter(name -> name.toLowerCase(Locale.ROOT).contains("sin")).toList());
        double sink = 0;
        for (int i = 0; i < 200; i++) {
            sink += interpretedSinesFromALoop(i) + compiledSines(i);
        }

        Map<CodeKind, Long> kinds = sample(() -> interpretedSinesFromALoop(1));
        List<StubCall> calls = Sampler.stubCalls();
        String report = "kinds " + kinds + ", stub calls " + calls + ", unlinked " + Sampler.unlinkedStubSamples();
        long inDsin = calls.stream().filter(c -> dsin.address() <= c.stubPc() && c.stubPc() < dsin.address() + dsin.length())
                .mapToLong(StubCall::count).sum();
        assertEquals(0, inDsin, "dsin linked to a compiled call though the interpreter called it: " + report);
        long[] inBlobs = {0};
        Sampler.forEachMethod(profile -> {
            if (profile.isStub()) {
                for (int i = 0; i < profile.counts().limit(); i++) {
                    long pc = profile.address() + (long) i * profile.bytesPerCount();
                    if (profile.counts().get(i) > 0 && names.stubAt(pc).filter(dsin::equals).isPresent()) {
                        inBlobs[0] += profile.counts().get(i);
                    }
                }
            }
        });
        assertEquals(0, inBlobs[0], report);
        long total = kinds.values().stream().mapToLong(Long::longValue).sum();
        assertTrue(kinds.get(CodeKind.INTERPRETED) * 2 >= total, report);
        Map<CodeKind, Long> interpretedKinds = kinds;

        kinds = sample(() -> compiledSines(1));
        calls = Sampler.stubCalls();
        String compiledReport = "kinds " + kinds + ", stub calls " + calls;
        long linked = calls.stream().filter(c -> dsin.address() <= c.stubPc() && c.stubPc() < dsin.address() + dsin.length())
                .mapToLong(StubCall::count).sum();
        assertTrue(linked * 2 >= kinds.values().stream().mapToLong(Long::longValue).sum(), compiledReport);
        System.out.println("dsin from the interpreter: " + interpretedKinds + "; from compiled code: " + kinds + ", "
                + linked + " linked (" + sink + ")");
    }

    private static Map<CodeKind, Long> sample(java.util.function.DoubleSupplier work) {
        double sink = 0;
        Sampler.resetCounts();
        Sampler.start();
        try {
            long end = System.nanoTime() + 1_500_000_000L;
            while (System.nanoTime() < end) {
                sink += work.getAsDouble();
            }
        } finally {
            Sampler.stop();
        }
        if (sink == 42) {
            System.out.println(sink);
        }
        return Sampler.kindCounts();
    }

    // Compiled: a loop calling interpretedSines, which stays interpreted (excluded from
    // compilation in the test JVM's arguments).
    private static double interpretedSinesFromALoop(double x) {
        double sum = 0;
        for (int i = 0; i < 20; i++) {
            sum += interpretedSines(x + i);
        }
        return sum;
    }

    private static double interpretedSines(double x) {
        double sum = 0;
        for (int i = 0; i < 1000; i++) {
            sum += Math.sin(x + i);
        }
        return sum;
    }

    private static double compiledSines(double x) {
        double sum = 0;
        for (int i = 0; i < 20000; i++) {
            sum += Math.sin(x + i);
        }
        return sum;
    }

    // The compiled method, not a stub blob, whose code holds `address`.
    private static InstructionProfile compiled(long address, int compileId) {
        InstructionProfile[] found = new InstructionProfile[1];
        Sampler.forEachMethod(profile -> {
            if (!profile.isStub() && profile.compileId() == compileId && address >= profile.address()
                    && address < profile.address() + profile.methodSize()) {
                found[0] = profile.snapshot();
            }
        });
        return found[0];
    }

    private static List<InstructionProfile> blobs() {
        List<InstructionProfile> blobs = new ArrayList<>();
        Sampler.forEachMethod(profile -> {
            if (profile.isStub()) {
                blobs.add(profile.snapshot());
            }
        });
        return blobs;
    }

    static long copy(int[] source, int[] target) {
        System.arraycopy(source, 0, target, 0, source.length);
        return target[target.length - 1];
    }
}
