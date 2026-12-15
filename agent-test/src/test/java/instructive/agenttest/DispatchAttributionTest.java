package instructive.agenttest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import instructive.agent.CodeKind;
import instructive.agent.InstructionProfile;
import instructive.agent.InstructionProfileFormatter;
import instructive.agent.Recorder;
import instructive.agent.Sampler;
import instructive.disassemble.Disassembler;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.analyse.report.Analysis;
import instructive.recording.MethodRecord;
import instructive.recording.Recording;
import instructive.recording.RecordingReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Samples taken in a vtable or itable stub, the code HotSpot makes a call through when a
 * call site has seen too many receiver types to inline them, are attributed to the call
 * that reached the stub: the cost of the dispatch shows up at the call site in the
 * caller, not in a stub nobody can trace back to their code. So are samples in a C2I
 * adapter, which a compiled call goes through into the interpreter, and the call is
 * marked as one into the interpreter, so it can be told apart from a megamorphic one.
 */
class DispatchAttributionTest {

    interface Shape {
        long area(long x);
    }

    static final class Square implements Shape {
        public long area(long x) {
            return x * 3;
        }
    }

    static final class Circle implements Shape {
        public long area(long x) {
            return x ^ 0x5555;
        }
    }

    static final class Triangle implements Shape {
        public long area(long x) {
            return x + 17;
        }
    }

    static final class Hexagon implements Shape {
        public long area(long x) {
            return Long.rotateLeft(x, 5);
        }
    }

    @AfterEach
    void stopSampler() {
        Sampler.stop();
    }

    @Test
    void attributesDispatchToTheCallSite() {
        Disassembler disassembler = InstructionProfileFormatter.forArchitecture(System.getProperty("os.arch")).orElse(null);
        assumeTrue(disassembler != null, "no decoder for " + System.getProperty("os.arch"));
        // Four receiver types at random: too many to inline, so every call goes through
        // an itable stub.
        Shape[] kinds = {new Square(), new Circle(), new Triangle(), new Hexagon()};
        Shape[] shapes = new Shape[1 << 14];
        Random random = new Random(1);
        for (int i = 0; i < shapes.length; i++) {
            shapes[i] = kinds[random.nextInt(kinds.length)];
        }
        long sink = 0;
        for (int i = 0; i < 5000; i++) {
            sink += sumAreas(shapes); // compile it
        }
        Sampler.resetCounts();
        assertTrue(Sampler.start());
        try {
            long deadline = System.nanoTime() + 1_000_000_000L;
            while (System.nanoTime() < deadline) {
                sink += sumAreas(shapes);
            }
        } finally {
            Sampler.stop();
        }
        Map<CodeKind, Long> kindCounts = Sampler.kindCounts();
        InstructionProfile caller = hottest("DispatchAttributionTest.sumAreas(", sink);
        String report = describe(caller, kindCounts);

        // The call holds the stub's samples: a good share of the caller's, though not
        // always the most (with ~13 samples, 8 once landed on the reload after the call).
        byte[] code = caller.machineCode().orElseThrow();
        long atCall = 0;
        Instruction call = null;
        for (Instruction instruction : disassembler.decodeAll(code, caller.address())) {
            long count = caller.count((int) (instruction.address() - caller.address()));
            if (instruction.kind() == InstructionKind.CALL && count > atCall) {
                atCall = count;
                call = instruction;
            }
        }
        assertNotNull(call, report);
        assertTrue(atCall * 4 >= caller.sampled(), report);
        // Hardly anything is left counted as a stub.
        assertTrue(kindCounts.get(CodeKind.STUB) * 4 <= atCall, report);
        // Every receiver's method is compiled: nothing went into the interpreter.
        assertEquals(-1, caller.interpreterCall(), report);
    }

    @Test
    void attributesInterpreterCallsToTheCallSite(@TempDir Path directory) throws IOException {
        Disassembler disassembler = InstructionProfileFormatter.forArchitecture(System.getProperty("os.arch")).orElse(null);
        assumeTrue(disassembler != null, "no decoder for " + System.getProperty("os.arch"));
        int[] values = new int[1 << 10];
        for (int i = 0; i < values.length; i++) {
            values[i] = i * 31;
        }
        long sink = 0;
        for (int i = 0; i < 2000; i++) {
            sink += callInterpreted(values); // compile it
        }
        Sampler.resetCounts();
        Path file = directory.resolve("interpreter-call.rec");
        Recorder recorder = new Recorder(file);
        assertTrue(Sampler.start());
        try {
            // Most of the time is in the interpreter, and only a sample in the C2I adapter marks
            // the call. On AArch64 the call's stub (an isb) and under emulation the adapter hold
            // a few percent of the samples, but on an x86-64 core the adapter is a few cheap
            // instructions: a CI runner on JDK 17 had none of 199 samples in 2 seconds. So
            // sample in rounds until the call is marked, for at most 30 seconds.
            long end = System.nanoTime() + 30_000_000_000L;
            do {
                long deadline = System.nanoTime() + 2_000_000_000L;
                while (System.nanoTime() < deadline) {
                    sink += callInterpreted(values);
                }
            } while (System.nanoTime() < end && interpreterCall("DispatchAttributionTest.callInterpreted(") < 0);
        } finally {
            Sampler.stop();
        }
        Map<CodeKind, Long> kindCounts = Sampler.kindCounts();
        InstructionProfile caller = hottest("DispatchAttributionTest.callInterpreted(", sink);
        String report = "interpreter call at " + caller.interpreterCall() + ", " + describe(caller, kindCounts);

        int offset = caller.interpreterCall();
        assertTrue(offset >= 0, report);
        Instruction call = disassembler.decode(caller.machineCode().orElseThrow(), offset, caller.address() + offset);
        assertEquals(InstructionKind.CALL, call.kind(), report);
        assertTrue(caller.count(offset) > 0, report);
        writeListing(caller, disassembler);

        // And it is recorded, and reported as a call into the interpreter, not a megamorphic one.
        recorder.capture();
        recorder.close();
        Recording recording = RecordingReader.read(file);
        MethodRecord recorded = recording.windows().get(0).methods().stream()
                .filter(method -> method.codeBegin() == caller.address() && method.compileId() == caller.compileId())
                .findFirst().orElseThrow();
        assertEquals(offset, recorded.interpreterCall(), recorded::toString);
        List<Analysis.Finding> findings = Analysis.of(recording.environment()).apply(recorded);
        String found = findings.stream().map(finding -> finding.rule() + ": " + finding.summary())
                .collect(Collectors.joining("\n", report + "\n", ""));
        assertTrue(findings.stream().anyMatch(finding -> finding.rule().equals("InterpretedCall")
                && finding.summary().startsWith(String.format(Locale.ROOT, "call +0x%x ", offset))), found);
        assertTrue(findings.stream().noneMatch(finding -> finding.rule().equals("MegamorphicCall")), found);
    }

    // With -Pinstructive.tsv, writes the caller as an analyse test listing, its interpreter
    // call in a comment.
    private static void writeListing(InstructionProfile profile, Disassembler disassembler) throws IOException {
        String directory = System.getProperty("instructive.tsv", "");
        if (directory.isEmpty()) {
            return;
        }
        byte[] bytes = profile.machineCode().orElseThrow();
        StringBuilder listing = new StringBuilder("# DispatchAttributionTest.callInterpreted: for (int value : values) "
                + "sum += interpreted(value), with interpreted excluded from compilation\n# C2 on JDK "
                + Runtime.version().feature() + ", " + System.getProperty("os.name") + " " + System.getProperty("os.arch")
                + ", two seconds of samples, C2I adapter samples attributed to the call. Columns: bytes, samples, "
                + "offset and disassembly.\n");
        listing.append(String.format(Locale.ROOT, "# interpreter call: +0x%x%n", profile.interpreterCall()));
        for (Instruction instruction : disassembler.decodeAll(bytes, profile.address())) {
            int offset = (int) (instruction.address() - profile.address());
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < instruction.length(); i++) {
                hex.append(i == 0 ? "" : " ").append(String.format("%02x", bytes[offset + i]));
            }
            long count = 0;
            for (int i = 0; i < instruction.length(); i++) {
                count += profile.count(offset + i);
            }
            listing.append(hex).append('\t').append(count).append('\t')
                    .append(String.format(Locale.ROOT, "+0x%03x  %s", offset, instruction.text())).append('\n');
        }
        Files.createDirectories(Path.of(directory));
        Files.writeString(Path.of(directory, "interpreted-call-jdk" + Runtime.version().feature() + ".tsv"), listing);
    }

    static long callInterpreted(int[] values) {
        long sum = 0;
        for (int value : values) {
            sum += interpreted(value);
        }
        return sum;
    }

    // Excluded from compilation, so it is always called through a C2I adapter.
    static int interpreted(int value) {
        return value + 1;
    }

    static long sumAreas(Shape[] shapes) {
        long sum = 0;
        for (int i = 0; i < shapes.length; i++) {
            sum += shapes[i].area(i);
        }
        return sum;
    }

    // The method's interpreter call, or -1 for none or no samples yet.
    private static int interpreterCall(String method) {
        int[] call = {-1};
        Sampler.forEachMethod(profile -> {
            if (profile.name().contains(method)) {
                call[0] = Math.max(call[0], profile.interpreterCall());
            }
        });
        return call[0];
    }

    private static InstructionProfile hottest(String method, long sink) {
        InstructionProfile[] hottest = new InstructionProfile[1];
        Sampler.forEachHottestMethod(Integer.MAX_VALUE, profile -> {
            if (hottest[0] == null && profile.name().contains(method)) {
                hottest[0] = profile.snapshot();
            }
        });
        assertNotNull(hottest[0], "no samples of " + method + " (" + sink + ")");
        return hottest[0];
    }

    private static String describe(InstructionProfile profile, Map<CodeKind, Long> kindCounts) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            new InstructionProfileFormatter().allInstructions().format(profile, out);
        }
        return "kinds " + kindCounts + "\n" + bytes.toString(StandardCharsets.UTF_8);
    }
}
