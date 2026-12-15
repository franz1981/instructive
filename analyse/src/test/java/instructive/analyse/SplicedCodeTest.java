package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.analyse.aarch64.Aarch64CallTargetModel;
import instructive.analyse.x86.X86CallTargetModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.aarch64.Aarch64Disassembler;
import instructive.disassemble.x86.X86Disassembler;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

class SplicedCodeTest {

    /**
     * A recorded method and the stubs it calls (resource {@code splice/arraycopy-m2.txt}):
     * {@code System.arraycopy} of an {@code int[]} calls {@code arrayof_jint_disjoint_arraycopy},
     * which calls {@code copy_byte_f} for the bulk of the copy, where the samples are.
     */
    record Fixture(long base, List<Instruction> method, long[] samples, Map<Long, SplicedCode.StubCode> stubs,
            List<SplicedCode.StubSample> stubSamples) {

        static Fixture load(String resource) throws IOException {
            Aarch64Disassembler disassembler = new Aarch64Disassembler();
            long base = 0;
            List<Instruction> method = List.of();
            Map<Long, Long> byOffset = new HashMap<>();
            Map<Long, SplicedCode.StubCode> stubs = new HashMap<>();
            List<SplicedCode.StubSample> stubSamples = new ArrayList<>();
            try (InputStream in = SplicedCodeTest.class.getResourceAsStream(resource)) {
                for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                    String[] f = line.split(" ");
                    switch (f[0]) {
                        case "method" -> {
                            base = Long.parseLong(f[1], 16);
                            method = disassembler.decodeAll(HexFormat.of().parseHex(f[2]), base);
                        }
                        case "samples" -> byOffset.put(Long.parseLong(f[1], 16), Long.parseLong(f[2]));
                        case "stub" -> {
                            long address = Long.parseLong(f[2], 16);
                            byte[] code = HexFormat.of().parseHex(f[3]);
                            stubs.put(address, new SplicedCode.StubCode(f[1], address, code.length,
                                    disassembler.decodeAll(code, address)));
                        }
                        case "stubcall" -> stubSamples.add(new SplicedCode.StubSample(Long.parseLong(f[1], 16),
                                Long.parseLong(f[2], 16), f.length > 4 ? Long.parseLong(f[4], 16) : 0,
                                Long.parseLong(f[3])));
                        default -> {
                        }
                    }
                }
            }
            long[] samples = new long[method.size()];
            for (int i = 0; i < method.size(); i++) {
                samples[i] = byOffset.getOrDefault(method.get(i).address() - base, 0L);
            }
            return new Fixture(base, method, samples, stubs, stubSamples);
        }

        SplicedCode splice() {
            return SplicedCode.of(method, new Aarch64CallTargetModel(), address -> Optional.ofNullable(stubs.get(address)));
        }

        int at(int offset) {
            for (int i = 0; i < method.size(); i++) {
                if (method.get(i).address() == base + offset) {
                    return i;
                }
            }
            throw new IllegalArgumentException("+0x" + Integer.toHexString(offset));
        }
    }

    @Test
    void splicesNestedStubsAtTheirCalls() throws IOException {
        Fixture fixture = Fixture.load("splice/arraycopy-m2.txt");
        SplicedCode spliced = fixture.splice();
        ControlFlowGraph controlFlow = spliced.controlFlow();
        // Three calls into arrayof_jint_disjoint_arraycopy, each with copy_byte_f below it.
        List<SplicedCode.Splice> splices = spliced.splices();
        assertEquals(6, splices.size(), splices::toString);
        assertEquals(3, splices.stream().filter(s -> s.parent() < 0).count());
        for (SplicedCode.Splice splice : splices) {
            assertEquals(splice.parent() < 0 ? "arrayof_jint_disjoint_arraycopy" : "copy_byte_f", splice.stub().name());
            assertEquals(splice.parent() < 0 ? 1 : 2, splice.depth());
        }
        assertEquals(fixture.method().size(), spliced.methodLength());
        // In address order, the copies after the method and apart from each other.
        for (int i = 1; i < spliced.instructions().size(); i++) {
            assertTrue(spliced.instructions().get(i).address() > spliced.instructions().get(i - 1).address());
        }

        // The call at +0xec starts a block of its own, which continues at its copy, whose
        // return continues after the call.
        int call = fixture.at(0xec);
        assertEquals(call, controlFlow.blocks().get(controlFlow.blockOf(call)).start());
        assertEquals(call + 1, controlFlow.blocks().get(controlFlow.blockOf(call)).end());
        SplicedCode.Splice outer = splices.stream().filter(s -> s.call() == call).findFirst().orElseThrow();
        assertTrue(spliced.within(outer.first(), splices.indexOf(outer)));
        assertTrue(!spliced.within(call, splices.indexOf(outer)));
        assertEquals(List.of(controlFlow.blockOf(outer.first())), controlFlow.blocks().get(controlFlow.blockOf(call)).successors());
        int ret = outer.end() - 1;
        assertEquals(InstructionKind.RETURN, spliced.instructions().get(ret).kind());
        assertEquals(List.of(controlFlow.blockOf(call + 1)), controlFlow.blocks().get(controlFlow.blockOf(ret)).successors());
        // The copy's branches stay in the copy.
        int branch = outer.first() + 4;
        assertEquals("b.hi", spliced.instructions().get(branch).mnemonic());
        assertEquals("arrayof_jint_disjoint_arraycopy+0xcc", spliced.location(
                spliced.indexOf(spliced.instructions().get(branch).branchTarget().getAsLong()), fixture.base()));
        // Its call into copy_byte_f continues at the nested copy, which returns into it.
        SplicedCode.Splice inner = splices.get(splices.indexOf(outer) + 3);
        assertEquals(splices.indexOf(outer), inner.parent());
        assertEquals("bl", spliced.instructions().get(inner.call()).mnemonic());
        assertEquals("arrayof_jint_disjoint_arraycopy+0xe0", spliced.location(inner.call(), fixture.base()));
        assertEquals(List.of(controlFlow.blockOf(inner.first())),
                controlFlow.blocks().get(controlFlow.blockOf(inner.call())).successors());
        assertEquals(List.of("+0xec", "arrayof_jint_disjoint_arraycopy+0xe0"),
                spliced.callPath(inner.first(), fixture.base()));
        assertEquals(0x112ebd920L, spliced.stubAddress(inner.first() + 8));

        // The samples move from the calls into the copies of copy_byte_f's loop.
        long[] samples = spliced.samples(fixture.samples(), fixture.stubSamples());
        assertEquals(0, samples[call]);
        assertEquals(0, samples[fixture.at(0x1b0)]);
        assertEquals(115, samples[inner.first() + 16]);
        assertEquals("copy_byte_f+0x40", spliced.location(inner.first() + 16, fixture.base()));
        long inCopies = 0;
        for (int i = spliced.methodLength(); i < samples.length; i++) {
            inCopies += samples[i];
        }
        assertEquals(157, inCopies);

        // Which is the hottest loop, and one iteration of it is what the chart shows.
        int hottest = IssueSchedule.hottestLoop(controlFlow, samples);
        int header = controlFlow.blocks().get(controlFlow.loops().get(hottest).header()).start();
        assertEquals("copy_byte_f+0x20", spliced.location(header, fixture.base()));
        assertEquals(List.of("+0xec", "arrayof_jint_disjoint_arraycopy+0xe0"), spliced.callPath(header, fixture.base()));
        IssueSchedule schedule = IssueSchedule.ofHottestRegion(controlFlow, Architecture.AARCH64.registers,
                Architecture.AARCH64.branches, InstructionCosts.forCpu("apple-m2").orElseThrow(), samples);
        assertEquals(11, schedule.rows().size());
        assertEquals(153, schedule.rows().stream().mapToLong(IssueSchedule.Row::samples).sum());

        // The method's own loop holds its calls' copies, and so the stub's loop.
        int methodLoop = -1;
        for (int l = 0; l < controlFlow.loops().size(); l++) {
            if (controlFlow.blocks().get(controlFlow.loops().get(l).header()).start() == fixture.at(0x120)) {
                methodLoop = l;
            }
        }
        assertTrue(methodLoop >= 0);
        assertTrue(controlFlow.loops().get(methodLoop).contains(controlFlow.blockOf(header)));
        // Which gantt charts by default: the stubs aren't the user's code.
        assertEquals(methodLoop, spliced.hottestMethodLoop(samples));

        // Charted, each copy's rows are together, after its call: a copy's paths that don't
        // return aren't left until after the caller's code.
        IssueSchedule method = IssueSchedule.ofMethod(controlFlow, Architecture.AARCH64.registers,
                Architecture.AARCH64.branches, InstructionCosts.forCpu("apple-m2").orElseThrow(), samples);
        // The nmethod entry barrier's slow path (its b.ne at +0x30 over the guard's compare)
        // branches back to the body, so its sibling edge goes straight to the join: the
        // body's samples show the branch wasn't taken, and the arm is greyed.
        IssueSchedule.Arm barrier = method.arms().stream().filter(arm -> arm.branch() == fixture.at(0x30))
                .findFirst().orElseThrow();
        assertEquals(0, barrier.samples());
        assertTrue(barrier.greyed());
        for (int s = 0; s < spliced.splices().size(); s++) {
            int first = -1;
            int last = -1;
            int count = 0;
            for (int r = 0; r < method.rows().size(); r++) {
                int index = method.rows().get(r).instruction();
                if (spliced.within(index, s)) {
                    first = first < 0 ? r : first;
                    last = r;
                    count++;
                }
            }
            if (count > 0) {
                assertEquals(last - first + 1, count, spliced.splices().get(s).stub().name());
                assertEquals(spliced.splices().get(s).call(), method.rows().get(first - 1).instruction());
            }
        }
    }

    @Test
    void leavesCallsItCantResolveAsCalls() throws IOException {
        Fixture fixture = Fixture.load("splice/arraycopy-m2.txt");
        SplicedCode spliced = SplicedCode.of(fixture.method(), new Aarch64CallTargetModel(), address -> Optional.empty());
        assertEquals(List.of(), spliced.splices());
        assertEquals(fixture.method(), spliced.instructions());
        ControlFlowGraph plain = ControlFlowGraph.of(fixture.method());
        assertEquals(plain.blocks(), spliced.controlFlow().blocks());
        assertEquals(fixture.samples()[fixture.at(0xec)],
                spliced.samples(fixture.samples(), fixture.stubSamples())[fixture.at(0xec)]);
    }

    // Synthetic code: a stub that calls itself is spliced MAX_DEPTH deep; two calls get
    // two copies; a branch out of a copy's stub doesn't reach into the method.
    @Test
    void boundsDepthAndKeepsCopiesApart() {
        List<Instruction> method = List.of(
                call(0x1000, 0x5000), call(0x1004, 0x5000), instruction(0x1008, "add", InstructionKind.ALU),
                instruction(0x100c, "ret", InstructionKind.RETURN));
        SplicedCode.StubCode stub = new SplicedCode.StubCode("recursive", 0x5000, 12, List.of(
                call(0x5000, 0x5000),
                new Instruction(0x5004, 4, "b.eq", "", InstructionKind.CONDITIONAL_BRANCH, OptionalLong.of(0x1008)),
                instruction(0x5008, "ret", InstructionKind.RETURN)));
        SplicedCode spliced = SplicedCode.of(method, new Aarch64CallTargetModel(),
                address -> address == 0x5000 ? Optional.of(stub) : Optional.empty());
        assertEquals(2 * SplicedCode.MAX_DEPTH, spliced.splices().size());
        assertEquals(SplicedCode.MAX_DEPTH, spliced.splices().stream().mapToInt(SplicedCode.Splice::depth).max().orElseThrow());
        assertEquals(0x1010, spliced.splices().get(0).base());
        assertEquals(0x1020, spliced.splices().get(1).base());
        ControlFlowGraph controlFlow = spliced.controlFlow();
        // The deepest copies' calls stay calls: they don't end their block.
        SplicedCode.Splice deepest = spliced.splices().get(spliced.splices().size() - 1);
        assertEquals(controlFlow.blockOf(deepest.first()), controlFlow.blockOf(deepest.first() + 1));
        // The b.eq to 0x1008, out of the stub, isn't an edge into the method.
        int branch = spliced.splices().get(0).first() + 1;
        assertEquals(List.of(controlFlow.blockOf(branch + 1)), controlFlow.blocks().get(controlFlow.blockOf(branch)).successors());
        // The first call's copy returns to the second call, the second's to the add.
        int firstReturn = spliced.splices().get(0).end() - 1;
        assertEquals(List.of(controlFlow.blockOf(1)), controlFlow.blocks().get(controlFlow.blockOf(firstReturn)).successors());
        int secondReturn = spliced.splices().get(1).end() - 1;
        assertEquals(List.of(controlFlow.blockOf(2)), controlFlow.blocks().get(controlFlow.blockOf(secondReturn)).successors());
        // A copy's last instruction never falls through into the next copy.
        assertTrue(controlFlow.blocks().get(controlFlow.blockOf(spliced.methodLength() - 1)).successors().isEmpty());
    }

    // Synthetic code: an outer stub calling one inner stub from two places has two copies
    // of it under one call of the method; a sample's via picks the copy, and without one,
    // or with one that leads elsewhere (a stale link register), the first copy gets it.
    @Test
    void placesSamplesInTheCopyTheirViaLeadsTo() {
        List<Instruction> method = List.of(call(0x1000, 0x5000), instruction(0x1004, "ret", InstructionKind.RETURN));
        SplicedCode.StubCode outer = new SplicedCode.StubCode("outer", 0x5000, 16, List.of(
                call(0x5000, 0x6000), instruction(0x5004, "add", InstructionKind.ALU), call(0x5008, 0x6000),
                instruction(0x500c, "ret", InstructionKind.RETURN)));
        SplicedCode.StubCode inner = new SplicedCode.StubCode("inner", 0x6000, 8, List.of(
                instruction(0x6000, "ldp", InstructionKind.LOAD), instruction(0x6004, "ret", InstructionKind.RETURN)));
        SplicedCode spliced = SplicedCode.of(method, new Aarch64CallTargetModel(),
                address -> address == 0x5000 ? Optional.of(outer) : address == 0x6000 ? Optional.of(inner) : Optional.empty());
        assertEquals(3, spliced.splices().size());
        int first = spliced.splices().get(1).first();
        int second = spliced.splices().get(2).first();
        assertEquals("inner+0x0", spliced.location(first, 0x1000));
        assertEquals("inner+0x0", spliced.location(second, 0x1000));
        assertEquals(List.of("+0x0", "outer+0x8"), spliced.callPath(second, 0x1000));
        long[] samples = spliced.samples(new long[] {20, 0}, List.of(
                new SplicedCode.StubSample(0x1000, 0x6000, 0x5008, 7),
                new SplicedCode.StubSample(0x1000, 0x6000, 0x5000, 3),
                new SplicedCode.StubSample(0x1000, 0x6000, 2),
                new SplicedCode.StubSample(0x1000, 0x6000, 0x5004, 1),
                new SplicedCode.StubSample(0x1000, 0x5004, 0x5000, 4)));
        assertEquals(7, samples[second], "through the second call");
        assertEquals(3 + 2 + 1, samples[first], "through the first call, no via, a via that isn't a call to it");
        assertEquals(4, samples[spliced.splices().get(0).first() + 1], "in the outer stub, its stale via ignored");
        assertEquals(20 - 17, samples[0]);
    }

    @Test
    void resolvesAarch64CallsThroughRegisters() {
        Aarch64CallTargetModel model = new Aarch64CallTargetModel();
        // From a recording: mov x8, #0x4180; movk x8, #0xa3a0, lsl #16; movk x8, #0xffff, lsl #32; blr x8
        List<Instruction> moves = Listing.decode("08 30 88 d2", "08 74 b4 f2", "e8 ff df f2", "00 01 3f d6");
        assertEquals(OptionalLong.of(0xffffa3a04180L), model.target(moves, 0, 3));
        // Not past the start given.
        assertEquals(OptionalLong.empty(), model.target(moves, 1, 3));
        // adrp x8, page; add x8, x8, #0x880; blr x8
        List<Instruction> page = Listing.decode("08 00 00 b0", "08 01 22 91", "00 01 3f d6");
        assertEquals(OptionalLong.of(0x2880), model.target(page, 0, 2));
        // bl: its target.
        List<Instruction> direct = Listing.decode("00 04 00 94");
        assertEquals(OptionalLong.of(Listing.BASE + 0x1000), model.target(direct, 0, 0));
        // x8 loaded from memory: not a constant.
        List<Instruction> loaded = Listing.decode("08 01 40 f9", "00 01 3f d6");
        assertEquals(OptionalLong.empty(), model.target(loaded, 0, 1));
    }

    @Test
    void resolvesX86CallsThroughRegisters() {
        X86CallTargetModel model = new X86CallTargetModel();
        X86Disassembler disassembler = new X86Disassembler();
        // From a recording: movabs r10, 0x7ffffe8ef390; call r10
        List<Instruction> movabs = Listing.decode(disassembler, "49 ba 90 f3 8e fe ff 7f 00 00", "41 ff d2");
        assertEquals(OptionalLong.of(0x7ffffe8ef390L), model.target(movabs, 0, 1));
        // lea r10, [rip + 0x10]; call r10
        List<Instruction> lea = Listing.decode(disassembler, "4c 8d 15 10 00 00 00", "41 ff d2");
        assertEquals(OptionalLong.of(Listing.BASE + 7 + 0x10), model.target(lea, 0, 1));
        // call rel32
        List<Instruction> direct = Listing.decode(disassembler, "e8 00 01 00 00");
        assertEquals(OptionalLong.of(Listing.BASE + 5 + 0x100), model.target(direct, 0, 0));
        // r10 overwritten after the movabs: mov r10, rax
        List<Instruction> overwritten = Listing.decode(disassembler, "49 ba 90 f3 8e fe ff 7f 00 00", "49 89 c2", "41 ff d2");
        assertEquals(OptionalLong.empty(), model.target(overwritten, 0, 2));
    }

    private static Instruction call(long address, long target) {
        return new Instruction(address, 4, "bl", "", InstructionKind.CALL, OptionalLong.of(target));
    }

    private static Instruction instruction(long address, String mnemonic, InstructionKind kind) {
        return new Instruction(address, 4, mnemonic, "", kind, OptionalLong.empty());
    }
}
