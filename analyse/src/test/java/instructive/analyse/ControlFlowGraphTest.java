package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Instruction;
import java.util.BitSet;
import java.util.List;
import org.junit.jupiter.api.Test;

class ControlFlowGraphTest {

    // An inner loop entered in its middle by a jmp, and at its top by a slow path (C2's
    // rotated loops, as in a UTF-8 encoding loop whose back-edges go to +0x480 and +0x465 and
    // which +0x456 jmp +0x499 and a slow path's +0x595 jmp +0x4d4 enter), in an outer loop:
    //
    //   +0x0   xor ecx, ecx
    //   +0x2   cmp ecx, edx      outer loop
    //   +0x4   jg +0x12
    //   +0x6   jmp +0xa          into the middle of the inner loop
    //   +0x8   inc eax           inner loop
    //   +0xa   add eax, esi
    //   +0xc   cmp eax, edi
    //   +0xe   jl +0x8
    //   +0x10  jmp +0x16
    //   +0x12  dec edx           slow path
    //   +0x14  jmp +0x8          into the top of the inner loop
    //   +0x16  inc ecx
    //   +0x18  cmp ecx, ebx
    //   +0x1a  jl +0x2
    //   +0x1c  ret
    //
    // Neither +0x8 nor +0xa dominates the other, so the inner loop isn't a natural loop, but
    // it is still a loop: the hottest one, which gantt charts.
    @Test
    void findsALoopEnteredAtMoreThanOneBlock() {
        List<Instruction> code = Listing.decode(Architecture.X86.disassembler, "31 c9", "39 d1", "7f 0c", "eb 02",
                "ff c0", "01 f0", "39 f8", "7c f8", "eb 04", "ff ca", "eb f2", "ff c1", "39 d9", "7c e6", "c3");
        ControlFlowGraph controlFlow = ControlFlowGraph.of(code);
        assertEquals(2, controlFlow.loops().size(), controlFlow.loops().toString());

        ControlFlowGraph.Loop outer = controlFlow.loops().get(loopAt(controlFlow, 0x2));
        assertTrue(outer.natural());
        assertEquals(blocks(controlFlow, 0x2, 0x6, 0x8, 0xa, 0x10, 0x12, 0x16), outer.blocks());

        int inner = loopAt(controlFlow, 0x8);
        ControlFlowGraph.Loop loop = controlFlow.loops().get(inner);
        assertFalse(loop.natural());
        assertEquals(blocks(controlFlow, 0x8, 0xa), loop.blocks());
        assertEquals(inner, controlFlow.innermostLoop(block(controlFlow, 0x8)));
        assertEquals(inner, controlFlow.innermostLoop(block(controlFlow, 0xa)));

        // With its samples, it is the hottest loop, and one iteration is its four instructions.
        long[] samples = new long[code.size()];
        for (int i = 4; i <= 7; i++) {
            samples[i] = 10;
        }
        assertEquals(inner, IssueSchedule.hottestLoop(controlFlow, samples));
        IssueSchedule schedule = IssueSchedule.ofLoop(controlFlow, inner, Architecture.X86.registers,
                Architecture.X86.branches, InstructionCosts.forCpu("znver4").orElseThrow(), samples);
        assertEquals(List.of(4, 5, 6, 7), schedule.rows().stream().map(IssueSchedule.Row::instruction).toList());
    }

    // The same with a call instead of the inc: calls are assumed to return, uncommon traps'
    // too, so a cycle entered at more than one block that calls may not be one, and isn't a
    // loop. Only the outer, natural, loop is.
    @Test
    void aCycleEnteredAtMoreThanOneBlockThatCallsIsNoLoop() {
        List<Instruction> code = Listing.decode(Architecture.X86.disassembler, "31 c9", "39 d1", "7f 0f", "eb 05",
                "e8 00 00 00 00", "01 f0", "39 f8", "7c f5", "eb 04", "ff ca", "eb ef", "ff c1", "39 d9", "7c e3", "c3");
        ControlFlowGraph controlFlow = ControlFlowGraph.of(code);
        assertEquals(1, controlFlow.loops().size(), controlFlow.loops().toString());
        ControlFlowGraph.Loop outer = controlFlow.loops().get(loopAt(controlFlow, 0x2));
        assertTrue(outer.natural());
        assertEquals(blocks(controlFlow, 0x2, 0x6, 0x8, 0xd, 0x13, 0x15, 0x19), outer.blocks());
    }

    // A Snappy decoder's fast loop (header +0x2b4) shares its header with the decoder's outer
    // loop, whose back-edge (+0x558) comes round through the general path's calls (arraycopy,
    // an uncommon trap), and is also entered at +0x2b8, so it isn't natural. The call-free
    // back-edges, the literal path's (+0x368) and the copy path's (+0x2b0, through +0x290),
    // are still a loop, which has nearly all the samples; before, the calls dropped it.
    @Test
    void keepsTheCallFreeCyclesOfAHeaderWhoseOtherCyclesCall() {
        Listing listing = Listing.load("snappy-decode-fixed-width.tsv");
        ControlFlowGraph controlFlow = ControlFlowGraph.of(listing.code());
        int index = loopAt(controlFlow, 0x2b4);
        ControlFlowGraph.Loop loop = controlFlow.loops().get(index);
        assertFalse(loop.natural());
        assertTrue(loop.contains(block(controlFlow, 0x368)), loop.toString());
        assertTrue(loop.contains(block(controlFlow, 0x290)), loop.toString());
        assertFalse(loop.contains(block(controlFlow, 0x558)), loop.toString());
        for (int b = loop.blocks().nextSetBit(0); b >= 0; b = loop.blocks().nextSetBit(b + 1)) {
            ControlFlowGraph.BasicBlock basicBlock = controlFlow.blocks().get(b);
            for (int i = basicBlock.start(); i < basicBlock.end(); i++) {
                assertFalse(controlFlow.instructions().get(i).kind().name().contains("CALL"), controlFlow.instructions().get(i).text());
            }
        }
        long[] samples = new long[listing.code().size()];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = listing.count(controlFlow.instructions().get(i));
        }
        assertEquals(index, IssueSchedule.hottestLoop(controlFlow, samples));
    }

    private static int block(ControlFlowGraph controlFlow, int offset) {
        for (int i = 0; i < controlFlow.instructions().size(); i++) {
            if (controlFlow.instructions().get(i).address() == Listing.BASE + offset) {
                return controlFlow.blockOf(i);
            }
        }
        throw new IllegalArgumentException("no instruction at +0x" + Integer.toHexString(offset));
    }

    private static BitSet blocks(ControlFlowGraph controlFlow, int... offsets) {
        BitSet blocks = new BitSet();
        for (int offset : offsets) {
            blocks.set(block(controlFlow, offset));
        }
        return blocks;
    }

    private static int loopAt(ControlFlowGraph controlFlow, int offset) {
        int header = block(controlFlow, offset);
        for (int loop = 0; loop < controlFlow.loops().size(); loop++) {
            if (controlFlow.loops().get(loop).header() == header) {
                return loop;
            }
        }
        throw new AssertionError("no loop at +0x" + Integer.toHexString(offset) + ": " + controlFlow.loops());
    }
}
