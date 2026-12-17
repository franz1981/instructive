package instructive.analyse.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Disassembler;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.recording.Environment;
import instructive.recording.MethodRecord;
import instructive.recording.Recording;
import instructive.recording.RecordingWriter;
import instructive.recording.Stub;
import instructive.recording.StubCall;
import instructive.recording.Window;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The command-line analysis on recordings made of the rules' recorded listings: a linked
 * list's pointer chase, a megamorphic call and a string's unrolled sum, as three methods
 * sampled over two windows, on each architecture.
 */
class MainTest {
    private static final long BASE = 0x7000_0000L;
    private static final int CHASE_SCALE = 1000;

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "x86_64"})
    void ranksTheHottestMethodsAndReportsTheirFindings(String arch) throws IOException {
        Path file = record(arch);
        String output = run(0, "hotspots", file.toString());
        int chase = output.indexOf("#1 Chase.sum(Ljava/util/List;)I");
        int call = output.indexOf("#2 Shapes.sumAreas([LShape;)D");
        int string = output.indexOf("#3 StringSum.testString()I");
        assertTrue(chase >= 0 && call > chase && string > call, output);
        assertTrue(output.substring(chase, call).contains("PointerChasing: loop +0x"), output);
        assertTrue(output.substring(call, string).contains("MegamorphicCall: call +0x"), output);
        assertTrue(output.substring(string).contains("MissedReductionVectorisation: loop +0x"), output);
        assertTrue(output.contains("#4 NoCode.run()V"), output);
        assertTrue(output.contains("machine code not captured: no rules applied"), output);
        // Each triggered rule is explained once.
        assertTrue(output.substring(output.indexOf("Rules:\n")).contains("\n  PointerChasing: "), output);
        assertEquals(output.indexOf("  MegamorphicCall: a virtual"), output.lastIndexOf("  MegamorphicCall: a virtual"));
        // Both windows' samples of the chase, as one method.
        assertTrue(output.contains("2.0 s in 2 window(s)"), output);
        String chaseLine = output.substring(chase, output.indexOf('\n', output.indexOf('\n', chase) + 1));
        long expected = total(arch, "linked-list-sum.tsv");
        assertTrue(chaseLine.contains(": " + expected + " samples"), chaseLine + " expected " + expected);
    }

    // A call the agent saw entering a C2I adapter is reported, the latest window's when they
    // differ, as the agent keeps the last seen, and not as megamorphic though it's an
    // inline cache call; without code, it is still shown.
    @Test
    void reportsCodeMadeNotEntrant() throws IOException {
        // C1's Base64Rec.run (tier 3), replaced by C2: its entry nop is now b to a stub.
        Disassembler disassembler = Disassembler.forArchitecture("aarch64").orElseThrow();
        MethodRecord listed = method("aarch64", disassembler, "not-entrant-c1.tsv", "LBase64Rec;", "run", "([B[BJ)J",
                370, BASE, 1, index -> true);
        MethodRecord c1 = new MethodRecord(listed.code().length, BASE, listed.count(), 370, 0x80,
                listed.code().length, 3, "LBase64Rec;", "run", "([B[BJ)J", false, listed.pcOffsets(), listed.counts(),
                listed.code());
        Environment environment = new Environment(1_000_000_000L, "Linux", "6.1", "aarch64", "glibc 2.35", 8,
                "OpenJDK 64-Bit Server VM", "Vendor", "25+36", 25, "G1", 1L << 30, 2, List.of());
        Path file = directory.resolve("not-entrant.rec");
        RecordingWriter.write(new Recording(environment, List.of(new Window(1_000_000_000L, 2_000_000_000L,
                c1.count(), 0, 0, 0, 0, List.of(c1)))), file);
        String output = run(0, "hotspots", file.toString());
        assertTrue(output.contains("NotEntrant: tier 3 (C1, full profiling) code, compile id 370, made not entrant: "
                + "its entry at +0x0 is now b 0x"), output);
        assertTrue(output.contains(", a jump to a stub; C1 code is made not entrant when a higher tier's compilation replaces it. Shown as "
                + "compiled, before it was marked; its " + c1.count() + " samples were taken while it ran"), output);
        assertTrue(output.contains(Analysis.RULES.get("NotEntrant")), output);
        // Its chart starts at the patched entry and goes on into the body, the entry marked.
        Path chart = directory.resolve("not-entrant.html");
        String wrote = run(0, "gantt", file.toString(), "1", "--method", "-o", chart.toString());
        assertTrue(wrote.contains("the method from its entry"), wrote);
        String html = Files.readString(chart);
        assertTrue(html.contains("<span class=\"rule\">NotEntrant</span>"), html);
        assertTrue(html.contains(">not entrant<"), html);
        assertTrue(html.contains(">+0x3c<"), html);
    }

    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "x86_64"})
    void reportsRecurrencesThroughMemory(String arch) throws IOException {
        Disassembler disassembler = Disassembler.forArchitecture(arch).orElseThrow();
        MethodRecord histogram = method(arch, disassembler, "histogram-repeated.tsv", "LKernels;", "histogram",
                "([B[I)V", 1, BASE, 1, index -> true);
        MethodRecord field = method(arch, disassembler, "field-after-call.tsv", "LKernels;", "accumulate", "([I)V", 2,
                BASE + 0x20000, 1, index -> true);
        Environment environment = new Environment(1_000_000_000L, "Linux", "6.1", arch, "glibc 2.35", 8,
                "OpenJDK 64-Bit Server VM", "Vendor", "25+36", 25, "G1", 1L << 30, arch.equals("aarch64") ? 2 : 0,
                List.of());
        Path file = directory.resolve(arch + "-memory.rec");
        RecordingWriter.write(new Recording(environment, List.of(new Window(1_000_000_000L, 2_000_000_000L,
                histogram.count() + field.count(), 0, 0, 0, 0, List.of(histogram, field)))), file);
        String output = run(0, "hotspots", file.toString());
        boolean aarch64 = arch.equals("aarch64");
        // The histogram's recurrence holds if its indexes repeat; so does its lower IPC.
        assertTrue(output.contains("carried through memory at " + (aarch64 ? "[x2 + 4*? + 0x10]" : "[rdx + 4*? + 0x10]")
                + " when its indexes repeat"), output);
        assertTrue(output.contains("an update of the element the last one updated waits for its store to be forwarded"),
                output);
        assertTrue(output.contains("if its indexed updates repeat their indexes, each waiting for the last one's store"),
                output);
        // The field's always does.
        assertTrue(output.contains("carried through memory at " + (aarch64 ? "[[sp] + 0x10]" : "[[rsp] + 0x10]")
                + " ("), output);
        assertTrue(output.contains("each iteration loads what the last one stored"), output);
        assertTrue(output.contains(aarch64 ? "recurrence of 3 dependent instructions" : "recurrence of 1 instruction "),
                output);
    }

    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "x86_64"})
    void reportsCallsIntoTheInterpreter(String arch) throws IOException {
        Disassembler disassembler = Disassembler.forArchitecture(arch).orElseThrow();
        MethodRecord call = method(arch, disassembler, "megamorphic-call-jdk25.tsv", "LShapes;", "sumAreas",
                "([LShape;)D", 2, BASE, 1, index -> true);
        MethodRecord string = method(arch, disassembler, "string-latin1.tsv", "LStringSum;", "testString", "()I", 3,
                BASE + 0x20000, 1, index -> true);
        // The hottest call and some other instruction.
        List<Instruction> instructions = disassembler.decodeAll(call.code(), call.codeBegin());
        int hottest = -1;
        for (Instruction instruction : instructions) {
            int offset = (int) (instruction.address() - call.codeBegin());
            if ((instruction.kind() == InstructionKind.CALL || instruction.kind() == InstructionKind.INDIRECT_CALL) && (hottest < 0 || call.countAt(offset) > call.countAt(hottest))) {
                hottest = offset;
            }
        }
        assertTrue(hottest > 0 && call.countAt(hottest) > 0, "a sampled call");
        int shift = arch.equals("aarch64") ? 2 : 0;
        Environment environment = new Environment(1_000_000_000L, "Linux", "6.1", arch, "glibc 2.35", 8,
                "OpenJDK 64-Bit Server VM", "Vendor", "25+36", 25, "G1", 1L << 30, shift, List.of());
        MethodRecord noCode = new MethodRecord(64, BASE + 0x30000, 1, 4, 0x80, 64, 4, "LNoCode;", "run", "()V", false,
                new int[] {0x10}, new int[] {1}, null, 0x10);
        Window first = new Window(1_000_000_000L, 2_000_000_000L, call.count() + string.count() + 1, 0, 0, 0, 0,
                List.of(withInterpreterCall(call, 0), string, noCode));
        Window second = new Window(2_000_000_000L, 3_000_000_000L, call.count(), 0, 0, 0, 0,
                List.of(withInterpreterCall(call, hottest)));
        Path file = directory.resolve(arch + "-interpreter.rec");
        RecordingWriter.write(new Recording(environment, List.of(first, second)), file);

        String output = run(0, "hotspots", file.toString());
        assertTrue(output.contains(String.format("InterpretedCall: call +0x%x", hottest)), output);
        assertTrue(output.contains(String.format("goes into the interpreter: %d samples on the call",
                2 * call.countAt(hottest))), output);
        assertFalse(output.contains("MegamorphicCall"), output);
        assertEquals(1, output.split("InterpretedCall: call", -1).length - 1, "only the method with one: " + output);
        assertTrue(output.contains("calls into the interpreter at +0x10 (1 samples at the call)"), output);
        // The call is in the hot loop: no IPC is inferred for it, and why is said instead.
        int start = output.indexOf("Shapes.sumAreas");
        String sumAreas = output.substring(start, output.indexOf("\n#", start));
        assertTrue(sumAreas.contains(String.format("no inferred IPC: the call at +0x%x goes into the interpreter",
                hottest)), output);
        assertFalse(sumAreas.contains("inferred IPC 2") || sumAreas.contains("LowIpc"), output);
        Path chart = directory.resolve(arch + "-interpreter.html");
        String written = run(0, "gantt", file.toString(), "Shapes", "-o", chart.toString());
        assertTrue(written.contains("; no inferred IPC: the call at +0x"), written);
        String html = Files.readString(chart);
        assertTrue(html.contains("<p class=\"warning\">&#9888; No inferred IPC: the call at +0x"), html);
        assertFalse(html.contains("<b>inferred IPC"), html);
        // The call's row has a warning icon saying its cost isn't the call's, in its tooltip
        // too, and the legend explains it.
        assertEquals(1, html.split("<g class=\"interpreter-call\"><title>A call into the interpreter: its latency", -1)
                .length - 1, html);
        assertTrue(html.contains("\u26a0 A call into the interpreter: its latency and throughput are the call "
                + "instruction's"), html);
        assertTrue(html.contains("&#9888;</span> a call into the interpreter: its latency"), html);
        String profile = run(0, "profile", file.toString(), "Shapes");
        String callStart = String.format("  +0x%x ", hottest);
        String callLine = profile.lines().filter(line -> line.startsWith(callStart))
                .findFirst().orElseThrow();
        assertTrue(callLine.endsWith("  (!) interpreter call"), profile);
        assertTrue(profile.contains("\n  (!) A call into the interpreter: its latency and throughput are the call "
                + "instruction's, which model neither the C2I adapter"), profile);
        // Nothing marked elsewhere.
        assertFalse(run(0, "profile", file.toString(), "StringSum").contains("(!)"));
    }

    // A call into the interpreter outside the region keeps its IPC: here an uncommon trap's
    // call after the loop.
    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "x86_64"})
    void infersIpcWhenTheInterpreterCallIsOutsideTheRegion(String arch) {
        Disassembler disassembler = Disassembler.forArchitecture(arch).orElseThrow();
        MethodRecord method = method(arch, disassembler, "interpreted-call-jdk25.tsv", "LDemo;", "loop", "([I)J", 1,
                BASE, 1, index -> true);
        Analysis analysis = Analysis.forArchitecture(arch);
        assertTrue(analysis.analyse(method).ipc().isEmpty());
        assertTrue(analysis.analyse(method).ipcWithheld().orElseThrow().startsWith(String.format(
                "no inferred IPC: the call at +0x%x goes into the interpreter", method.interpreterCall())));
        List<Instruction> code = disassembler.decodeAll(method.code(), BASE);
        Instruction outside = code.stream().filter(instruction -> instruction.kind() == InstructionKind.CALL
                && instruction.address() - BASE > method.interpreterCall() + 0x20).findFirst().orElseThrow();
        Analysis.MethodAnalysis analysed = analysis.analyse(withInterpreterCall(method, (int) (outside.address() - BASE)));
        assertTrue(analysed.ipc().isPresent(), outside::toString);
        assertTrue(analysed.ipcWithheld().isEmpty());
    }

    private static MethodRecord withInterpreterCall(MethodRecord method, int offset) {
        return new MethodRecord(method.profileLength(), method.codeBegin(), method.count(), method.compileId(),
                method.headerOffset(), method.codeSize(), method.compLevel(), method.classSignature(),
                method.methodName(), method.methodSignature(), method.missingCounts(), method.pcOffsets(),
                method.counts(), method.code(), offset);
    }

    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "x86_64"})
    void showsOnlyAsManyMethodsAsAskedFor(String arch) throws IOException {
        String output = run(0, "hotspots", record(arch).toString(), "--top", "2");
        assertTrue(output.contains("Top 2 of 4 compiled methods"), output);
        assertTrue(output.contains("#2 ") && !output.contains("#3 "), output);
    }

    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "x86_64"})
    void listsAMethodsSampledInstructions(String arch) throws IOException {
        Path file = record(arch);
        String byRank = run(0, "profile", file.toString(), "1");
        assertTrue(byRank.startsWith("#1 Chase.sum(Ljava/util/List;)I\n  tier 4 (C2), compile id 1"), byRank);
        List<String> rows = byRank.lines().filter(line -> line.startsWith("  +0x")).toList();
        assertFalse(rows.isEmpty(), byRank);
        assertTrue(rows.stream().allMatch(line -> line.endsWith("%")), "only sampled instructions: " + byRank);

        String byName = run(0, "profile", file.toString(), "Chase.sum");
        assertEquals(byRank, byName);

        String everything = run(0, "profile", file.toString(), "1", "--all");
        assertTrue(everything.lines().filter(line -> line.startsWith("  +0x")).count() > rows.size(), everything);
        assertFalse(everything.contains("  ...\n"), "nothing skipped: " + everything);

        String range = run(0, "profile", file.toString(), "1", "--range", "0x10-0x20", "--bytes");
        List<String> ranged = range.lines().filter(line -> line.startsWith("  +0x")).toList();
        assertFalse(ranged.isEmpty(), range);
        assertTrue(range.contains("  bytes"), range);
        for (String line : ranged) {
            int offset = Integer.parseInt(line.trim().split(" ")[0].substring(3), 16);
            assertTrue(offset >= 0x10 && offset < 0x20, line);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "x86_64"})
    void drawsAGanttChartOfTheHottestLoop(String arch) throws IOException {
        Path file = record(arch);
        Path chart = directory.resolve(arch + ".html");
        String written = run(0, "gantt", file.toString(), "Chase.sum", "-o", chart.toString());
        assertTrue(written.contains("one iteration of the loop at +0x"), written);
        String html = Files.readString(chart);
        assertTrue(html.startsWith("<!DOCTYPE html>") && html.contains("<svg") && html.endsWith("</html>\n"), html);
        assertTrue(html.contains("Chase.sum(Ljava/util/List;)I"), html);
        // The pointer chase, shaded on its instructions and listed with what the rule means.
        assertTrue(html.contains("<div class=\"finding\" data-k=\"0\"><span class=\"swatch\" style=\"background:"
                + "#4e79a7\"></span><div><span class=\"rule\">PointerChasing</span> loop +0x"), html);
        assertTrue(html.contains("each iteration loads the address the next one loads from"), html);
        assertTrue(html.contains("<rect class=\"mark f0\" ") && html.contains("<rect class=\"band f0\" "), html);
        // The loop's back-edge, and a bar per instruction with its tooltip.
        assertTrue(html.contains("stroke-dasharray=\"2 2\" stroke-opacity=\"0.35\" marker-end=\"url(#dependency)\""), html);
        assertTrue(html.contains("<g class=\"bar\"><title>+0x"), html);

        String method = run(0, "gantt", file.toString(), "1", "--method");
        assertTrue(method.contains("the method from its entry"), method);
        assertTrue(run(1, "gantt", file.toString(), "1", "--loop", "0x3").contains("no loop starts at +0x3"));
        assertTrue(run(1, "gantt", file.toString(), "4").contains("wasn't captured"));
        assertTrue(run(2, "gantt", file.toString(), "1", "--loop", "0x3", "--method").contains("can't be combined"));
    }

    // The chase is 20 instructions per iteration, which the model completes every 8 cycles
    // (neoverse-n1: two dependent 4-cycle loads) or 10 (skylake), iterations overlapped: not
    // under 2 a cycle, and nor are the other methods, so LowIpc isn't reported. The same line
    // is in hotspots, profile and the Gantt chart.
    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "x86_64"})
    void infersEachMethodsIpcWithIterationsOverlapped(String arch) throws IOException {
        Path file = record(arch);
        String hotspots = run(0, "hotspots", file.toString());
        int chase = hotspots.indexOf("#1 Chase.sum");
        int call = hotspots.indexOf("#2 Shapes.sumAreas");
        String chaseSection = hotspots.substring(chase, call);
        String ipc = chaseSection.lines().filter(line -> line.startsWith("   inferred IPC ")).findFirst()
                .orElseThrow(() -> new AssertionError(hotspots)).trim();
        boolean aarch64 = arch.equals("aarch64");
        assertTrue(ipc.matches("inferred IPC " + (aarch64 ? "2\\.50: 20 instructions in 8" : "2\\.00: 20 instructions in 10")
                + " cycles per iteration of loop \\+0x[0-9a-f]+, iterations overlapped"), ipc);
        assertFalse(hotspots.contains("LowIpc"), hotspots);
        // Every method with code has one, none without.
        assertEquals(3, hotspots.lines().filter(line -> line.startsWith("   inferred IPC ")).count(), hotspots);

        String profile = run(0, "profile", file.toString(), "1");
        assertTrue(profile.lines().limit(4).anyMatch(line -> line.equals("  " + ipc)), profile);

        Path chart = directory.resolve(arch + "-ipc.html");
        String written = run(0, "gantt", file.toString(), "1", "-o", chart.toString());
        assertTrue(written.endsWith("; " + ipc + "\n"), written);
        String html = Files.readString(chart);
        assertTrue(html.contains("<b>" + ipc + "</b>, on LLVM's " + (aarch64 ? "neoverse-n1" : "skylake")
                + " scheduling model (" + (aarch64 ? "aarch64" : "x86_64") + ", dispatching "), html);
        // The recording names no CPU, so the costs are a default's: the page warns.
        assertTrue(html.contains("<p class=\"warning\">&#9888; These are the costs of "
                + (aarch64 ? "neoverse-n1, the default for aarch64 (assumed neoverse-n1: CPU not recorded)"
                        : "skylake, the default for x86_64 (assumed skylake: CPU not recorded)")), html);
        assertTrue(html.contains("<p class=\"model\">Model: instructions dispatch in order"), html);
    }

    @ParameterizedTest
    @ValueSource(strings = {"aarch64"})
    void reportsWhatItCantDo(String arch) throws IOException {
        Path file = record(arch);
        assertTrue(run(1, "profile", file.toString(), "NoSuchMethod").contains("no compiled method matches"));
        assertTrue(run(1, "profile", file.toString(), "9").contains("no method ranked 9"));
        assertTrue(run(2, "hotspots").contains("usage:"));
        assertTrue(run(0, "hotspots", "--help").contains("usage:"));
        assertTrue(run(0, "profile", file.toString(), "1", "-h").contains("usage:"));
        assertTrue(run(2, "hotspots", file.toString(), "--top", "0").contains("--top needs a positive number"));
        assertTrue(run(1, "hotspots", directory.resolve("missing.rec").toString()).startsWith("error: "));
        assertTrue(run(0, "profile", file.toString(), "4").contains("the machine code wasn't captured"));
    }

    // The costs are those of the CPU the recording names: an M2's divider, and Zen 3's
    // (the x86 listing ran under Rosetta, but its samples are on the square roots).
    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "x86_64"})
    void reportsSlowInstructionsOnTheRecordedCore(String arch) throws IOException {
        boolean aarch64 = arch.equals("aarch64");
        Disassembler disassembler = Disassembler.forArchitecture(arch).orElseThrow();
        MethodRecord method = aarch64
                ? method(arch, disassembler, "slow-divide.tsv", "LSlow;", "divide", "([I[I)J", 1, BASE, 1, index -> true)
                : method(arch, disassembler, "slow-sqrt-sum.tsv", "LSlow;", "sqrtSum", "([D)D", 1, BASE, 1, index -> true);
        Environment environment = new Environment(1_000_000_000L, "Linux", "6.1", arch, "glibc 2.35", 8,
                "OpenJDK 64-Bit Server VM", "Vendor", "25+36", 25, "G1", 1L << 30, aarch64 ? 2 : 0, List.of(),
                aarch64 ? "" : "x86 AuthenticAMD 25 1 1", aarch64 ? "Apple M2" : "AMD EPYC 7763 64-Core Processor");
        Path file = directory.resolve(arch + "-slow.rec");
        RecordingWriter.write(new Recording(environment, List.of(new Window(1_000_000_000L, 2_000_000_000L,
                method.count(), 0, 0, 0, 0, List.of(method)))), file);

        String hotspots = run(0, "hotspots", file.toString());
        String cpu = aarch64 ? "apple-m2" : "znver3";
        assertTrue(hotspots.contains("instruction costs: identified as " + cpu), hotspots);
        String finding = hotspots.lines().filter(line -> line.contains("SlowInstruction: loop +0x")).findFirst()
                .orElseThrow(() -> new AssertionError(hotspots));
        assertTrue(finding.contains(aarch64 ? "4 sdiv (latency 10, 1 per 10 cycles)" : "8 sqrtsd (latency 21"), finding);
        assertTrue(finding.contains("throughput-bound: " + (aarch64 ? "CyUnitIntDiv is busy 40 cycles per iteration, "
                + "40 of them for slow instructions" : "Zn3FP")), finding);
        assertTrue(hotspots.contains("  SlowInstruction: instructions costing far more"), hotspots);
        // The divider (or square root unit) bounds the loop: few instructions a cycle.
        String lowIpc = hotspots.lines().filter(line -> line.contains("LowIpc: loop +0x")).findFirst()
                .orElseThrow(() -> new AssertionError(hotspots));
        assertTrue(lowIpc.contains("iterations overlapped"), lowIpc);
        if (aarch64) {
            assertTrue(lowIpc.contains("(84 samples): inferred IPC 0.60: 24 instructions in 40 cycles per iteration, "
                    + "iterations overlapped"), lowIpc);
        }
        assertTrue(hotspots.contains("  LowIpc: the method's hot code"), hotspots);

        String profile = run(0, "profile", file.toString(), "1");
        assertTrue(profile.contains("lat, rtput: latency and reciprocal throughput in cycles on " + cpu), profile);

        // An identified core: its model named, no warning.
        Path chart = directory.resolve(arch + "-slow.html");
        run(0, "gantt", file.toString(), "1", "-o", chart.toString());
        String html = Files.readString(chart);
        assertTrue(html.contains(aarch64 ? "on LLVM's apple-m1 scheduling model, which it uses for apple-m2 (aarch64, "
                : "on LLVM's znver3 scheduling model (x86_64, "), html);
        assertTrue(html.contains("micro-ops a cycle): identified as " + cpu), html);
        assertFalse(html.contains("class=\"warning\">"), html);
        String row = profile.lines().filter(line -> line.contains(aarch64 ? "sdiv" : "sqrtsd")).findFirst()
                .orElseThrow(() -> new AssertionError(profile));
        assertTrue(row.contains(aarch64 ? "  10  10.00" : "  21   9.00"), row);
    }

    // SVE code doesn't encode its vector length: the chart takes the recording's
    // MaxVectorSize, else infers it from the code (C2 compiled this daxpy for 256 bits,
    // under qemu), else assumes 128 bits and warns.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "2|32|SVE vectors of 256 bits (4 64-bit elements high): MaxVectorSize=32 recorded.",
            "2|64|SVE vectors of 512 bits (8 64-bit elements high): MaxVectorSize=64 recorded; the offsets between "
                    + "unrolled SVE accesses suggest 256 bits.",
            "2||SVE vectors of 256 bits (4 64-bit elements high): inferred from the offsets between unrolled SVE "
                    + "accesses.",
            "|32|SVE vectors of 256 bits (4 64-bit elements high): inferred from the offsets between unrolled SVE "
                    + "accesses."})
    void chartsSveVectorsAtTheirLength(String useSve, String maxVectorSize, String expected) throws IOException {
        Disassembler disassembler = Disassembler.forArchitecture("aarch64").orElseThrow();
        MethodRecord method = method("aarch64", disassembler, "sve/daxpy-usesve2.tsv", "LRuleKernels;", "daxpy",
                "(D[D[D)V", 1, BASE, 1, index -> true);
        List<Environment.VmFlag> flags = new ArrayList<>();
        if (useSve != null) {
            flags.add(new Environment.VmFlag("UseSVE", useSve));
        }
        if (maxVectorSize != null) {
            flags.add(new Environment.VmFlag("MaxVectorSize", maxVectorSize));
        }
        Environment environment = new Environment(1_000_000_000L, "Linux", "6.1", "aarch64", "glibc 2.35", 8,
                "OpenJDK 64-Bit Server VM", "Vendor", "25+36", 25, "G1", 1L << 30, 2, flags);
        Path file = directory.resolve("sve-" + useSve + "-" + maxVectorSize + ".rec");
        RecordingWriter.write(new Recording(environment, List.of(new Window(1_000_000_000L, 2_000_000_000L,
                method.count(), 0, 0, 0, 0, List.of(method)))), file);
        Path chart = directory.resolve("sve-" + useSve + "-" + maxVectorSize + ".html");
        run(0, "gantt", file.toString(), "1", "-o", chart.toString());
        String html = Files.readString(chart);
        assertTrue(html.contains("<p class=\"model\">" + expected + "</p>"), html);
    }

    // With nothing to go on, 128 bits, with a warning.
    @Test
    void assumesSvesMinimumAndWarns() throws IOException {
        // One ld1w at [x12] per iteration with no step to scale: nothing to infer from.
        MethodRecord method = new MethodRecord(8, BASE, 1, 1, 0x80, 8, 4, "LK;", "k", "()V", false, new int[] {0},
                new int[] {1}, HexFormat.ofDelimiter(" ").parseHex("90 bd 40 a5 c0 03 5f d6"));
        Environment environment = new Environment(1_000_000_000L, "Linux", "6.1", "aarch64", "glibc 2.35", 8,
                "OpenJDK 64-Bit Server VM", "Vendor", "25+36", 25, "G1", 1L << 30, 2, List.of());
        Path file = directory.resolve("sve-unknown.rec");
        RecordingWriter.write(new Recording(environment, List.of(new Window(1_000_000_000L, 2_000_000_000L, 1, 0, 0,
                0, 0, List.of(method)))), file);
        Path chart = directory.resolve("sve-unknown.html");
        run(0, "gantt", file.toString(), "1", "-o", chart.toString());
        String html = Files.readString(chart);
        assertTrue(html.contains("<p class=\"warning\">&#9888; SVE vectors of 128 bits (2 64-bit elements high): "
                + "assumed: SVE's minimum"), html);
    }

    // The stubs a method calls are spliced into its chart: by default its hottest loop is
    // the one in copy_byte_f, which System.arraycopy reaches through
    // arrayof_jint_disjoint_arraycopy; asked for the method's loop, the stubs are in it.
    @Test
    void splicesStubsIntoTheGanttChart() throws IOException {
        Path file = arraycopyRecording();
        Path chart = directory.resolve("arraycopy.html");
        // By default the method's own hottest loop, which the call at +0xec into the stubs is
        // in: the stubs aren't the user's code, so a loop in them isn't chosen unless asked.
        String wrote = run(0, "gantt", file.toString(), "CopyRec.run", "-o", chart.toString());
        assertTrue(wrote.contains("one iteration of the loop at +0x120"), wrote);
        assertTrue(wrote.contains("with 6 StubRoutines stubs spliced in at their calls"), wrote);
        String html = Files.readString(chart);
        assertTrue(html.contains(">arrayof_jint_disjoint_arraycopy+0x0</text>"), html);
        assertTrue(html.contains(">copy_byte_f+0x40</text>"), html);
        assertTrue(html.contains("Spliced in from StubRoutines' copy_byte_f, called at +0xec then "
                + "arrayof_jint_disjoint_arraycopy+0xe0"), html);
        assertTrue(html.contains("a StubRoutines stub (intrinsic) spliced in at its call"), html);
        // Each stub's box is labelled with its name and the calls that reach it, outermost too.
        assertTrue(html.contains("<tspan font-weight=\"700\">copy_byte_f</tspan>: StubRoutines intrinsic called at +0xec "
                + "then arrayof_jint_disjoint_arraycopy+0xe0, 153 samples"), html);
        assertTrue(html.contains("<tspan font-weight=\"700\">arrayof_jint_disjoint_arraycopy</tspan>: StubRoutines intrinsic "
                + "called at +0xec, 153 samples"), html);
        // The bulk of the samples, at copy_byte_f+0x40, darkest.
        assertTrue(html.contains("text-anchor=\"end\">115</text>"), html);
        // Both boxes start at a charted call, so both collapse, and start collapsed: the
        // outer's summary bar on +0xec's row, with the stub's samples in the samples column;
        // the stubs' rows are inside it, copy_byte_f's inside both.
        assertEquals(2, html.split("<g class=\"splice\"", -1).length - 1, html);
        assertTrue(html.contains("data-box=\"0\" style=\"cursor:pointer\""), html);
        assertTrue(html.contains("data-box=\"1\" style=\"cursor:pointer\""), html);
        assertTrue(html.contains("<g class=\"bar\" data-collapsed=\"0\"><title>arrayof_jint_disjoint_arraycopy: "
                + "StubRoutines intrinsic called at +0xec, 153 samples, collapsed: "), html);
        assertTrue(html.contains("<text data-collapsed=\"0\""), html);
        assertTrue(html.contains("text-anchor=\"end\">153</text>"), html);
        assertTrue(html.contains("<g data-in=\"0 1\">"), html);
        assertTrue(html.contains("var svg = document.currentScript.parentNode, spans = [["), html);
        assertTrue(html.contains("data-intrinsics=\"expand\""), html);

        // A stub's loop by name: the copy with most samples, at +0xec's call.
        String named = run(0, "gantt", file.toString(), "CopyRec.run", "--loop", "copy_byte_f+0x20", "-o",
                chart.toString());
        assertTrue(named.contains("one iteration of the loop at copy_byte_f+0x20 (1 block), reached by the call at "
                + "+0xec then arrayof_jint_disjoint_arraycopy+0xe0, with 6 StubRoutines stubs spliced in at their calls, "
                + "11 rows"), named);
        // The region is in the stubs: their boxes have no charted call, so don't collapse.
        assertFalse(Files.readString(chart).contains("data-box="));

        String plain = run(0, "gantt", file.toString(), "CopyRec.run", "--no-splice", "-o", chart.toString());
        assertTrue(plain.contains("one iteration of the loop at +0x120 (5 blocks), 24 rows"), plain);
        assertFalse(Files.readString(chart).contains("copy_byte_f"));
    }

    // A recording of the fixture splice/arraycopy-m2.txt: the method, the two stubs' code
    // as stub blob records of their own, the stubs and the stub calls.
    private Path arraycopyRecording() throws IOException {
        long base = 0;
        byte[] code = null;
        List<int[]> samples = new ArrayList<>();
        List<MethodRecord> blobs = new ArrayList<>();
        List<Stub> stubs = new ArrayList<>();
        List<StubCall> calls = new ArrayList<>();
        try (InputStream in = MainTest.class.getResourceAsStream("/instructive/analyse/splice/arraycopy-m2.txt")) {
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                String[] f = line.split(" ");
                switch (f[0]) {
                    case "method" -> {
                        base = Long.parseLong(f[1], 16);
                        code = HexFormat.of().parseHex(f[2]);
                    }
                    case "samples" -> samples.add(new int[] {Integer.parseInt(f[1], 16), Integer.parseInt(f[2])});
                    case "stub" -> {
                        long address = Long.parseLong(f[2], 16);
                        byte[] bytes = HexFormat.of().parseHex(f[3]);
                        stubs.add(new Stub(address, bytes.length, f[1]));
                        blobs.add(new MethodRecord(bytes.length, address, 1, 2, 0, bytes.length, -1,
                                MethodRecord.STUB_CLASS, "finalstubs", "", false, new int[] {0}, new int[] {1}, bytes));
                    }
                    case "stubcall" -> calls.add(new StubCall(Long.parseLong(f[1], 16), 1932, Long.parseLong(f[2], 16),
                            f.length > 4 ? Long.parseLong(f[4], 16) : 0, Long.parseLong(f[3])));
                    default -> {
                    }
                }
            }
        }
        int total = samples.stream().mapToInt(sample -> sample[1]).sum();
        MethodRecord method = new MethodRecord(code.length, base, total, 1932, 0x80, code.length, 4, "LCopyRec;", "run",
                "([I[IJ)J", false, samples.stream().mapToInt(sample -> sample[0]).toArray(),
                samples.stream().mapToInt(sample -> sample[1]).toArray(), code);
        List<MethodRecord> methods = new ArrayList<>(blobs);
        methods.add(method);
        Environment environment = new Environment(1_000_000_000L, "Mac OS X", "15", "aarch64", "", 8,
                "OpenJDK 64-Bit Server VM", "Vendor", "25+36", 25, "G1", 1L << 30, 2, List.of());
        Path file = directory.resolve("arraycopy.rec");
        RecordingWriter.write(new Recording(environment, List.of(new Window(1_000_000_000L, 3_000_000_000L, total, 0, 0,
                0, 0, methods, calls)), stubs), file);
        return file;
    }

    // Runs the command, expecting `status`; returns what it printed.
    private static String run(int status, String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int actual = Main.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        String output = out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8);
        assertEquals(status, actual, output);
        return output;
    }

    // Two windows: the chase's samples split between them, the others in one each.
    private Path record(String arch) throws IOException {
        Disassembler disassembler = Disassembler.forArchitecture(arch).orElseThrow();
        // Scaled, which changes no share a rule looks at, to rank them in this order.
        MethodRecord chase = method(arch, disassembler, "linked-list-sum.tsv", "LChase;", "sum", "(Ljava/util/List;)I",
                1, BASE, CHASE_SCALE, index -> true);
        MethodRecord firstHalf = method(arch, disassembler, "linked-list-sum.tsv", "LChase;", "sum",
                "(Ljava/util/List;)I", 1, BASE, CHASE_SCALE, index -> index % 2 == 0);
        MethodRecord secondHalf = method(arch, disassembler, "linked-list-sum.tsv", "LChase;", "sum",
                "(Ljava/util/List;)I", 1, BASE, CHASE_SCALE, index -> index % 2 != 0);
        MethodRecord call = method(arch, disassembler, "megamorphic-call-jdk25.tsv", "LShapes;", "sumAreas",
                "([LShape;)D", 2, BASE + 0x10000, 100, index -> true);
        MethodRecord string = method(arch, disassembler, "string-latin1.tsv", "LStringSum;", "testString", "()I", 3,
                BASE + 0x20000, 1, index -> true);
        assertTrue(chase.count() > call.count() && call.count() > string.count(), "listings in the expected order");
        MethodRecord noCode = new MethodRecord(64, BASE + 0x30000, 1, 4, 0x80, 64, 4, "LNoCode;", "run", "()V", false,
                new int[] {0}, new int[] {1}, null);
        int shift = arch.equals("aarch64") ? 2 : 0;
        Environment environment = new Environment(1_000_000_000L, "Linux", "6.1", arch, "glibc 2.35", 8,
                "OpenJDK 64-Bit Server VM", "Vendor", "25+36", 25, "G1", 1L << 30, shift, List.of());
        long all = chase.count() + call.count() + string.count() + 1;
        Window first = new Window(1_000_000_000L, 2_000_000_000L, all, 0, 0, 0, 0,
                nonEmpty(List.of(firstHalf, call, string, noCode)));
        Window second = new Window(2_000_000_000L, 3_000_000_000L, secondHalf.count(), 0, 0, 0, 0,
                nonEmpty(List.of(secondHalf)));
        Path file = directory.resolve(arch + ".rec");
        RecordingWriter.write(new Recording(environment, List.of(first, second)), file);
        return file;
    }

    private static List<MethodRecord> nonEmpty(List<MethodRecord> methods) {
        return methods.stream().filter(method -> method != null).toList();
    }

    private static long total(String arch, String listing) {
        long total = 0;
        for (String[] row : rows(arch, listing)) {
            total += Long.parseLong(row[1]);
        }
        return total * CHASE_SCALE;
    }

    // A listing as a recorded method, its counts multiplied by `scale`, keeping only those
    // at instructions `keep` accepts (by index); null if that leaves none.
    static MethodRecord method(String arch, Disassembler disassembler, String listing, String type,
            String name, String signature, int compileId, long address, int scale, IntPredicate keep) {
        List<String[]> rows = rows(arch, listing);
        StringBuilder hex = new StringBuilder();
        for (String[] row : rows) {
            hex.append(row[0]).append(' ');
        }
        byte[] code = HexFormat.ofDelimiter(" ").parseHex(hex.toString().trim());
        List<Instruction> instructions = disassembler.decodeAll(code, address);
        assertEquals(rows.size(), instructions.size(), listing);
        List<int[]> counted = new ArrayList<>();
        long total = 0;
        for (int i = 0; i < rows.size(); i++) {
            int count = Integer.parseInt(rows.get(i)[1]) * scale;
            if (count > 0 && keep.test(i)) {
                counted.add(new int[] {(int) (instructions.get(i).address() - address), count});
                total += count;
            }
        }
        if (total == 0) {
            return null;
        }
        return new MethodRecord(code.length, address, total, compileId, 0x80, code.length, 4, type, name, signature,
                false, counted.stream().mapToInt(pair -> pair[0]).toArray(),
                counted.stream().mapToInt(pair -> pair[1]).toArray(), code, interpreterCall(arch, listing));
    }

    // The call a listing marks as going into the interpreter, in a "# interpreter call:
    // +0x60" comment, or -1.
    static int interpreterCall(String arch, String listing) {
        for (String line : lines(arch, listing)) {
            if (line.startsWith("# interpreter call: +0x")) {
                return Integer.parseInt(line.substring("# interpreter call: +0x".length()).trim(), 16);
            }
        }
        return -1;
    }

    static List<String[]> rows(String arch, String listing) {
        List<String[]> rows = new ArrayList<>();
        for (String line : lines(arch, listing)) {
            if (!line.isBlank() && !line.startsWith("#")) {
                rows.add(line.split("\t"));
            }
        }
        return rows;
    }

    private static List<String> lines(String arch, String listing) {
        String resource = "/instructive/analyse/" + (arch.equals("aarch64") ? "" : "x86/") + listing;
        try (InputStream in = MainTest.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalArgumentException("no resource " + resource);
            }
            return List.of(new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
