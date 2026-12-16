package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class IssueScheduleTest {

    private static IssueSchedule hottestLoop(Architecture architecture, String listing, String cpu) {
        Listing code = Listing.load(architecture.directory + listing, architecture.disassembler);
        ControlFlowGraph controlFlow = ControlFlowGraph.of(code.code());
        long[] samples = samples(code);
        int loop = IssueSchedule.hottestLoop(controlFlow, samples);
        assertTrue(loop >= 0, listing);
        return IssueSchedule.ofLoop(controlFlow, loop, architecture.registers, architecture.branches, InstructionCosts.forCpu(cpu).orElseThrow(),
                samples);
    }

    // An OSR compilation's code starts with brk #0, which nothing reaches: the method is
    // entered at the prologue after it, and drawn from there.
    @Test
    void entersAnOnStackReplacementAfterItsTrap() {
        Listing code = Listing.load("linked-list-sum-osr.tsv");
        ControlFlowGraph controlFlow = ControlFlowGraph.of(code.code());
        int entry = controlFlow.entry();
        assertEquals(Listing.BASE + 0x4, code.code().get(controlFlow.blocks().get(entry).start()).address());
        IssueSchedule schedule = IssueSchedule.ofMethod(controlFlow, Architecture.AARCH64.registers,
                Architecture.AARCH64.branches, InstructionCosts.forCpu("apple-m2").orElseThrow(), samples(code));
        assertEquals(entry, schedule.entry());
        assertEquals(entry, schedule.rows().get(0).block());
        assertTrue(schedule.rows().size() > 20, schedule.rows().toString());
        // Other methods are entered at their first instruction, whatever the stubs after them.
        for (String listing : List.of("linked-list-sum.tsv", "slow-remainders.tsv", "hash-code.tsv")) {
            assertEquals(0, ControlFlowGraph.of(Listing.load(listing).code()).entry(), listing);
        }
    }

    // A method made not entrant (C1's Base64Rec.run, replaced by C2) has the nop at its
    // verified entry overwritten with a branch to a stub; the body after it, which nothing
    // else reaches, is still the method as compiled, and is drawn from the branch on.
    @Test
    void continuesPastAPatchedEntry() {
        Listing code = Listing.load("not-entrant-c1.tsv");
        ControlFlowGraph controlFlow = ControlFlowGraph.of(code.code());
        assertTrue(controlFlow.isPatchedEntry(0));
        assertEquals(0, controlFlow.entry());
        assertEquals(List.of(1), controlFlow.blocks().get(0).successors());
        IssueSchedule schedule = IssueSchedule.ofMethod(controlFlow, Architecture.AARCH64.registers,
                Architecture.AARCH64.branches, InstructionCosts.forCpu("apple-m2").orElseThrow(), samples(code));
        assertTrue(schedule.rows().size() > 100, schedule.rows().toString());
        for (int i = 1; i < code.code().size(); i++) {
            assertFalse(controlFlow.isPatchedEntry(i), code.code().get(i).toString());
        }
        // A virtual method's verified entry comes after its inline cache check, as a branch
        // target: string-latin1's nop at +0x20, which the check's b.eq reaches, patched to a
        // branch out. The check's own branch out to the inline cache miss stub, at +0x1c, is
        // followed by the verified entry, which is reached, so it isn't patched.
        List<Instruction> latin1 = Listing.load("string-latin1.tsv").code();
        StringBuilder bytes = new StringBuilder();
        for (Instruction instruction : latin1) {
            int word = instruction.address() == Listing.BASE + 0x20 ? 0x14040000 : instruction.word();
            bytes.append(String.format("%02x %02x %02x %02x ", word & 0xff, word >>> 8 & 0xff, word >>> 16 & 0xff,
                    word >>> 24));
        }
        List<Instruction> patched = Listing.decode(bytes.toString().trim());
        ControlFlowGraph patchedFlow = ControlFlowGraph.of(patched);
        int entry = (int) ((Listing.BASE + 0x20 - patched.get(0).address()) / 4);
        assertTrue(patchedFlow.isPatchedEntry(entry));
        assertFalse(patchedFlow.isPatchedEntry(entry - 1));
        int verified = patchedFlow.blockOf(entry);
        assertEquals(List.of(patchedFlow.blockOf(entry + 1)), patchedFlow.blocks().get(verified).successors());
        assertEquals(ControlFlowGraph.of(latin1).loops().size(), patchedFlow.loops().size());
        // Unpatched methods have none.
        for (String listing : List.of("string-latin1.tsv", "slow-remainders.tsv", "linked-list-sum-osr.tsv")) {
            ControlFlowGraph unpatched = ControlFlowGraph.of(Listing.load(listing).code());
            for (int i = 0; i < unpatched.instructions().size(); i++) {
                assertFalse(unpatched.isPatchedEntry(i), listing + " " + unpatched.instructions().get(i));
            }
        }
    }

    private static long[] samples(Listing code) {
        long[] samples = new long[code.code().size()];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = code.count(code.code().get(i));
        }
        return samples;
    }

    // The rows of each way through the schedule as it was timed: from each row nothing
    // follows back through `previous` (the hottest predecessor at a join).
    static List<List<IssueSchedule.Row>> paths(IssueSchedule schedule) {
        List<IssueSchedule.Row> rows = schedule.rows();
        boolean[] hasNext = new boolean[rows.size()];
        for (IssueSchedule.Row row : rows) {
            if (row.previous() >= 0) {
                hasNext[row.previous()] = true;
            }
        }
        List<List<IssueSchedule.Row>> paths = new ArrayList<>();
        for (int leaf = 0; leaf < rows.size(); leaf++) {
            if (!hasNext[leaf]) {
                List<IssueSchedule.Row> path = new ArrayList<>();
                for (int row = leaf; row >= 0; row = rows.get(row).previous()) {
                    path.add(0, rows.get(row));
                }
                paths.add(path);
            }
        }
        return paths;
    }

    @ParameterizedTest
    @CsvSource({"AARCH64, daxpy-offsets.tsv, apple-m1", "X86, daxpy-offsets.tsv, skylake",
            "AARCH64, if-else-random.tsv, neoverse-n1", "X86, if-else-random.tsv, skylake",
            "AARCH64, sum.tsv, neoverse-n1", "AARCH64, slow-remainder-chain.tsv, apple-m1",
            "AARCH64, hash-code-tied.tsv, neoverse-n1", "X86, hash-code.tsv, skylake",
            "X86, slow-multiply-avx512.tsv, graniterapids"})
    void startsAfterOperandsAndWithinThroughput(Architecture architecture, String listing, String cpu) {
        IssueSchedule schedule = hottestLoop(architecture, listing, cpu);
        for (List<IssueSchedule.Row> path : paths(schedule)) {
            Map<String, Integer> ready = new HashMap<>();
            Map<String, List<Integer>> starts = new HashMap<>();
            Map<String, Double> reciprocals = new HashMap<>();
            for (IssueSchedule.Row row : path) {
                Instruction instruction = schedule.controlFlow().instructions().get(row.instruction());
                RegisterUsage usage = architecture.registers.usage(instruction);
                // No bar starts before a bar it reads a register from has ended; a split
                // load, before the bars of its address registers have.
                for (String read : usage.reads()) {
                    assertTrue(row.start() >= ready.getOrDefault(read, 0), instruction + " starts before " + read);
                }
                // Dependencies are earlier rows on this path whose bars end before it starts.
                for (int producer : row.dependencies()) {
                    assertTrue(path.contains(schedule.rows().get(producer)) && path.indexOf(schedule.rows().get(producer))
                            < path.indexOf(row), instruction + " depends on a row off its path");
                    assertTrue(schedule.rows().get(producer).end() <= row.start(), instruction + " overlaps " + producer);
                }
                for (int producer : row.addressDependencies()) {
                    assertTrue(schedule.rows().get(producer).end() <= row.loadStart(), instruction + " loads early");
                }
                if (row.loadStart() >= 0) {
                    for (String address : architecture.registers.addresses(instruction)) {
                        assertTrue(row.loadStart() >= ready.getOrDefault(address, 0), instruction + " loads before " + address);
                    }
                    assertTrue(row.start() >= row.loadStart() + row.loadCycles(), instruction + " operates before its load");
                }
                for (String write : usage.writes()) {
                    ready.put(write, row.end());
                }
                double reciprocal = row.cost().map(InstructionCosts.Cost::reciprocalThroughput).orElse(1.0);
                String kind = instruction.mnemonic() + "/" + reciprocal;
                starts.computeIfAbsent(kind, m -> new ArrayList<>()).add(row.start());
                reciprocals.put(kind, reciprocal);
                assertTrue(row.cycles() >= 1 && row.cycles() + row.loadCycles() >= row.latency());
            }
            starts.forEach((mnemonic, cycles) -> assertWithinThroughput(mnemonic, cycles, reciprocals.get(mnemonic)));
        }
    }

    // At most 1 / rtput starts of a kind in a cycle; at rtput 1 or more, rtput cycles apart.
    private static void assertWithinThroughput(String mnemonic, List<Integer> starts, double reciprocal) {
        List<Integer> sorted = starts.stream().sorted().toList();
        Map<Integer, Integer> perCycle = new HashMap<>();
        sorted.forEach(cycle -> perCycle.merge(cycle, 1, Integer::sum));
        perCycle.forEach((cycle, count) -> assertTrue(count <= Math.max(1, Math.round(1 / reciprocal)),
                count + " " + mnemonic + " in cycle " + cycle));
        if (reciprocal >= 1) {
            for (int i = 1; i < sorted.size(); i++) {
                assertTrue(sorted.get(i) - sorted.get(i - 1) >= Math.ceil(reciprocal - 1e-6),
                        mnemonic + " at " + sorted + ", rtput " + reciprocal);
            }
        }
    }

    @Test
    void staggersIndependentCopiesByReciprocalThroughput() {
        // sdiv x0, x3, x4, x5 from x1, x2, then add x6..x8 from x1, x2: no dependencies.
        List<Instruction> code = Listing.decode("20 0c c2 9a", "23 0c c2 9a", "24 0c c2 9a", "25 0c c2 9a",
                "26 00 02 8b", "27 00 02 8b", "28 00 02 8b", "c0 03 5f d6");
        InstructionCosts costs = InstructionCosts.forCpu("neoverse-n1").orElseThrow();
        IssueSchedule schedule = IssueSchedule.ofMethod(ControlFlowGraph.of(code), Architecture.AARCH64.registers, Architecture.AARCH64.branches,
                costs, new long[code.size()]);
        List<IssueSchedule.Row> rows = schedule.rows();
        double divide = costs.of(code.get(0)).orElseThrow().reciprocalThroughput();
        double add = costs.of(code.get(4)).orElseThrow().reciprocalThroughput();
        assertTrue(divide > 1 && add < 1, divide + " " + add);
        for (int i = 1; i < 4; i++) {
            assertEquals(rows.get(i - 1).start() + (int) Math.ceil(divide), rows.get(i).start(), rows.toString());
        }
        // The adds don't wait for the divides: they start as they dispatch, together as far
        // as their throughput allows.
        assertTrue(rows.get(4).start() <= 1, rows.toString());
        assertTrue(rows.get(6).start() - rows.get(4).start() <= 1, rows.toString());
    }

    // The README's chart: Arrays.hashCode on AArch64, unrolled 8x, as lsl, sub, add per
    // element. The loads run ahead; once the first element's load is in, the chain takes
    // 3 cycles an element on Neoverse N1's costs, as measured on an M2 (LLVM's Apple model
    // has register add and sub at 2 cycles).
    @Test
    void hashCodeIsAStaircaseOfThreeCyclesAnElement() {
        IssueSchedule schedule = hottestLoop(Architecture.AARCH64, "hash-code.tsv", "neoverse-n1");
        List<Instruction> code = schedule.controlFlow().instructions();
        List<IssueSchedule.Row> shifts = schedule.rows().stream()
                .filter(row -> code.get(row.instruction()).mnemonic().equals("lsl")).toList();
        assertEquals(8, shifts.size());
        for (int i = 2; i < shifts.size(); i++) {
            assertEquals(3, shifts.get(i).start() - shifts.get(i - 1).start(), shifts.toString());
        }
        IssueSchedule.Row carried = schedule.rows().stream()
                .filter(row -> code.get(row.instruction()).text().equals("add w4, w12, w11")).findFirst().orElseThrow();
        IssueSchedule.Row hottest = schedule.rows().stream().filter(row -> row.samples() == 59).findFirst().orElseThrow();
        assertTrue(hottest.end() < carried.start() - 8, "the load is ready long before the chain uses it");
        assertEquals(1, schedule.backEdges().size());
        // Each sub waits for its lsl, the row before it in the chain.
        for (int r = 0; r < schedule.rows().size(); r++) {
            IssueSchedule.Row row = schedule.rows().get(r);
            if (code.get(row.instruction()).mnemonic().equals("sub") && r > 2) {
                int shift = r;
                assertTrue(row.dependencies().stream().anyMatch(d -> d < shift
                        && code.get(schedule.rows().get(d).instruction()).mnemonic().equals("lsl")), row.toString());
            }
        }
    }

    // h = 31 * h + a[i], unrolled 8x: the recurrence is (on x86) mov, shl, sub and the add
    // with the element's load folded in. The loads depend only on the index, so they
    // overlap the chain, and each element adds 4 cycles (Skylake: 1 + 1 + 1 + the add's 1),
    // not the folded load's 6.
    @Test
    void foldedLoadsOverlapTheChainTheyFeed() {
        IssueSchedule schedule = hottestLoop(Architecture.X86, "hash-code.tsv", "skylake");
        List<IssueSchedule.Row> adds = schedule.rows().stream().filter(row -> {
            Instruction instruction = schedule.controlFlow().instructions().get(row.instruction());
            return instruction.mnemonic().equals("add") && instruction.operands().contains("ptr [");
        }).toList();
        assertEquals(8, adds.size(), schedule.rows().toString());
        for (int i = 1; i < adds.size(); i++) {
            assertEquals(4, adds.get(i).end() - adds.get(i - 1).end(), adds.toString());
        }
    }

    // vpmulld zmm0, zmm0, zmmword ptr [...] reads the zmm0 the vmovdqu32 before it loads:
    // its multiply starts when that load's bar ends; only its own load runs alongside.
    @Test
    void anOperationWaitsForTheLoadBeforeItButItsFoldedLoadDoesNot() {
        IssueSchedule schedule = hottestLoop(Architecture.X86, "slow-multiply-avx512.tsv", "graniterapids");
        List<Instruction> code = schedule.controlFlow().instructions();
        List<IssueSchedule.Row> rows = schedule.rows();
        int multiplies = 0;
        for (int r = 1; r < rows.size(); r++) {
            if (code.get(rows.get(r).instruction()).mnemonic().equals("vpmulld")) {
                IssueSchedule.Row load = rows.get(r - 1);
                IssueSchedule.Row multiply = rows.get(r);
                assertEquals("vmovdqu32", code.get(load.instruction()).mnemonic());
                assertTrue(multiply.start() >= load.end(), load + " " + multiply);
                assertTrue(multiply.loadStart() >= 0 && multiply.loadStart() < load.end(), multiply.toString());
                assertEquals(8, multiply.lanes());
                multiplies++;
            }
        }
        assertEquals(4, multiplies);
    }

    // The loop control (induction update, compare, back-edge branch) closes the iteration: it
    // starts after every other instruction has finished, though nothing else waits for it.
    @ParameterizedTest
    @CsvSource({"X86, slow-multiply-avx512.tsv, graniterapids, add edi, cmp edi, jl",
            "AARCH64, hash-code.tsv, neoverse-n1, 'add w2, w2, #0x8', 'cmp w2, w0', b.lt"})
    void loopControlComesAfterTheBody(Architecture architecture, String listing, String cpu, String update,
            String compare, String branch) {
        IssueSchedule schedule = hottestLoop(architecture, listing, cpu);
        List<Instruction> code = schedule.controlFlow().instructions();
        List<IssueSchedule.Row> control = schedule.rows().stream().filter(row -> {
            String text = code.get(row.instruction()).text();
            return text.startsWith(update) || text.startsWith(compare) || text.startsWith(branch + " ");
        }).toList();
        assertEquals(3, control.size(), control.toString());
        int bodyEnd = schedule.rows().stream().filter(row -> !control.contains(row))
                .mapToInt(IssueSchedule.Row::end).max().orElseThrow();
        for (IssueSchedule.Row row : control) {
            assertTrue(row.start() >= bodyEnd, row + " starts before the body ends at " + bodyEnd);
        }
        // The branch waits for the compare that set its flags.
        IssueSchedule.Row last = control.get(2);
        IssueSchedule.Row flags = control.get(1);
        assertTrue(last.dependencies().contains(schedule.rows().indexOf(flags)), last.toString());
        assertTrue(last.start() >= flags.end());
    }

    // Four-way if/else chain over random data: every arm is sampled, and each instruction of
    // the loop is drawn once, the code after the arms join too.
    @Test
    void drawsEachBlockOnceWithLinksBetweenThem() {
        IssueSchedule random = hottestLoop(Architecture.AARCH64, "if-else-random.tsv", "apple-m1");
        assertTrue(random.arms().size() >= 4, random.arms().toString());
        assertTrue(random.arms().stream().noneMatch(IssueSchedule.Arm::greyed), random.arms().toString());
        ControlFlowGraph controlFlow = random.controlFlow();
        ControlFlowGraph.Loop loop = controlFlow.loops().get(random.loop());
        int instructions = 0;
        for (int b = loop.blocks().nextSetBit(0); b >= 0; b = loop.blocks().nextSetBit(b + 1)) {
            instructions += controlFlow.blocks().get(b).end() - controlFlow.blocks().get(b).start();
        }
        assertEquals(instructions, random.rows().size());
        assertEquals(instructions, random.rows().stream().map(IssueSchedule.Row::instruction).distinct().count());
        assertEquals(loop.size(), random.blockSpans().size());
        // A link for every forward edge between the loop's blocks, from a block's last row to
        // the next's first, which comes later.
        Map<Integer, IssueSchedule.BlockSpan> spans = new HashMap<>();
        random.blockSpans().forEach(span -> spans.put(span.block(), span));
        int edges = 0;
        for (IssueSchedule.BlockSpan span : random.blockSpans()) {
            for (int successor : controlFlow.blocks().get(span.block()).successors()) {
                if (loop.contains(successor) && !controlFlow.isRetreating(span.block(), successor)) {
                    edges++;
                    assertTrue(random.links().contains(new IssueSchedule.Link(span.lastRow(),
                            spans.get(successor).firstRow())), span + " to " + successor);
                    assertTrue(spans.get(successor).firstRow() > span.lastRow());
                }
            }
        }
        assertEquals(edges, random.links().size());
        // One latch, one back-edge, to the loop's first row.
        assertEquals(1, random.backEdges().size());
        assertEquals(0, random.backEdges().get(0).toRow());
        assertTrue(random.paths() > 1);
    }

    // A join starts from its hottest predecessor: its first row follows that block's last.
    @Test
    void aJoinIsTimedFromItsHottestWayIn() {
        IssueSchedule random = hottestLoop(Architecture.AARCH64, "if-else-random.tsv", "apple-m1");
        ControlFlowGraph controlFlow = random.controlFlow();
        Map<Integer, IssueSchedule.BlockSpan> byFirstRow = new HashMap<>();
        random.blockSpans().forEach(span -> byFirstRow.put(span.firstRow(), span));
        int joins = 0;
        for (IssueSchedule.BlockSpan span : random.blockSpans()) {
            List<IssueSchedule.Link> in = random.links().stream().filter(link -> link.toRow() == span.firstRow()).toList();
            if (in.size() < 2) {
                continue;
            }
            joins++;
            int previous = random.rows().get(span.firstRow()).previous();
            assertTrue(in.stream().anyMatch(link -> link.fromRow() == previous), span.toString());
            long chosen = heat(random, previous);
            for (IssueSchedule.Link link : in) {
                assertTrue(heat(random, link.fromRow()) <= chosen, span + " from " + link);
            }
        }
        assertTrue(joins > 0);
    }

    // The samples on the way into a row through `previous`.
    private static long heat(IssueSchedule schedule, int row) {
        long total = 0;
        for (int r = row; r >= 0; r = schedule.rows().get(r).previous()) {
            total += schedule.rows().get(r).samples();
        }
        return total;
    }

    // Sorted data: arms without samples are greyed, their blocks alone. No sampled
    // instruction is grey, and the code after the arms join, drawn once, isn't.
    @ParameterizedTest
    @CsvSource({"AARCH64, if-else-sorted.tsv", "AARCH64, if-else-two-way.tsv", "X86, if-else-sorted.tsv",
            "AARCH64, switch-sorted.tsv", "AARCH64, g1-old-to-young.tsv"})
    void greysOnlyTheBlocksOfArmsNotTaken(Architecture architecture, String listing) {
        Listing code = Listing.load(architecture.directory + listing, architecture.disassembler);
        IssueSchedule schedule = IssueSchedule.ofHottestRegion(ControlFlowGraph.of(code.code()), architecture.registers,
                architecture.branches, InstructionCosts.forCpu(architecture == Architecture.X86 ? "skylake" : "apple-m1")
                        .orElseThrow(), samples(code));
        java.util.Set<Integer> greyedBlocks = new java.util.HashSet<>();
        for (IssueSchedule.Arm arm : schedule.arms()) {
            boolean siblingSampled = schedule.arms().stream()
                    .anyMatch(other -> other != arm && other.branch() == arm.branch() && other.samples() > 0);
            if (arm.greyed()) {
                greyedBlocks.addAll(arm.blocks());
            } else {
                assertTrue(arm.samples() > 0 || !siblingSampled
                        || schedule.arms().stream().anyMatch(outer -> outer.greyed() && outer.blocks().contains(arm.target())),
                        arm.toString());
            }
        }
        for (IssueSchedule.Row row : schedule.rows()) {
            assertEquals(greyedBlocks.contains(row.block()), row.greyed(), row.toString());
            if (row.samples() > 0) {
                assertFalse(row.greyed(), "a sampled row is grey: " + row);
            }
        }
    }

    // ld1d { z16.d }, p7/z, [x12] reads its predicate besides its address, but it is one
    // load, not a folded load and an operation: it waits for both and isn't split.
    @Test
    void aPredicatedLoadIsOneLoad() {
        IssueSchedule schedule = hottestLoop(Architecture.AARCH64, "sve/daxpy-usesve2.tsv", "neoverse-v2");
        List<IssueSchedule.Row> loads = schedule.rows().stream().filter(row -> schedule.controlFlow().instructions()
                .get(row.instruction()).mnemonic().equals("ld1d")).toList();
        assertFalse(loads.isEmpty());
        for (IssueSchedule.Row load : loads) {
            assertEquals(-1, load.loadStart(), load.toString());
            assertTrue(load.addressDependencies().isEmpty(), load.toString());
        }
    }

    @Test
    void heightIsTheElementsTheWidestRegisterHolds() {
        assertEquals(1, IssueSchedule.lanes(Listing.decode("00 04 00 8b").get(0))); // add x0, x0, x0
        assertEquals(2, IssueSchedule.lanes(Listing.decode("20 84 a2 4e").get(0))); // add v0.4s, v1.4s, v2.4s
        assertEquals(1, IssueSchedule.lanes(Listing.decode("20 28 62 1e").get(0))); // fadd d0, d1, d2
        assertEquals(1, IssueSchedule.lanes(Listing.decode(Architecture.X86.disassembler, "f2 0f 58 c1").get(0))); // addsd
        assertEquals(2, IssueSchedule.lanes(Listing.decode(Architecture.X86.disassembler, "66 0f fe c1").get(0))); // paddd xmm
        assertEquals(4, IssueSchedule.lanes(Listing.decode(Architecture.X86.disassembler, "c5 f5 fe c2").get(0))); // vpaddd ymm
        assertEquals(8, IssueSchedule.lanes(
                Listing.decode(Architecture.X86.disassembler, "62 f1 75 48 fe c2").get(0))); // vpaddd zmm
    }
}
