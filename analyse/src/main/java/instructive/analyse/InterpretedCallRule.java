package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.function.ToLongFunction;

/**
 * Flags a call from compiled code into the interpreter, which the agent marks: the call
 * whose samples came from a C2I adapter (a recording's {@code interpreter_call}). A hot
 * compiled method calling an interpreted one pays for the adapter and its own stub on
 * every call, and the callee runs interpreted.
 *
 * <p>A marked call is told apart from a megamorphic one, whose dispatch samples the agent
 * also counts at the call: the mark only comes from an adapter. The rule needs nothing
 * architecture-specific: the call's stub, if it has one, is found from its direct target,
 * up to the first unconditional or indirect branch.
 */
public final class InterpretedCallRule {

    // A to-interpreter stub is a handful of instructions: AArch64 isb, 3 for the Method*,
    // 3 for the adapter's address, br; x86-64 movabs, jmp.
    private static final int MAXIMUM_STUB = 16;

    /**
     * The call at {@code callAddress} in {@code instructions} (in address order), if there
     * is a call there; nothing if {@code callAddress} is negative (no call was marked).
     */
    public List<InterpretedCall> apply(List<Instruction> instructions, long callAddress,
            ToLongFunction<Instruction> sampleCount) {
        if (callAddress < 0) {
            return List.of();
        }
        return apply(MethodGraphs.of(instructions, null), callAddress, sampleCount);
    }

    /** As {@link #apply(List, long, ToLongFunction)}, on graphs shared with other rules. */
    public List<InterpretedCall> apply(MethodGraphs graphs, long callAddress, ToLongFunction<Instruction> sampleCount) {
        if (callAddress < 0) {
            return List.of();
        }
        ControlFlowGraph controlFlow = graphs.controlFlow();
        List<Instruction> code = controlFlow.instructions();
        int at = indexOf(code, callAddress);
        if (at < 0) {
            return List.of();
        }
        Instruction call = code.get(at);
        if (call.kind() != InstructionKind.CALL && call.kind() != InstructionKind.INDIRECT_CALL) {
            return List.of();
        }
        List<Instruction> stub = stub(code, call);
        long stubSamples = 0;
        for (Instruction instruction : stub) {
            stubSamples += sampleCount.applyAsLong(instruction);
        }
        long samples = sampleCount.applyAsLong(call) + stubSamples;
        int loop = controlFlow.innermostLoop(controlFlow.blockOf(at));
        long loopHeader = -1;
        long loopSamples = 0;
        if (loop >= 0) {
            ControlFlowGraph.Loop innermost = controlFlow.loops().get(loop);
            loopHeader = code.get(controlFlow.blocks().get(innermost.header()).start()).address();
            BitSet blocks = innermost.blocks();
            for (int b = blocks.nextSetBit(0); b >= 0; b = blocks.nextSetBit(b + 1)) {
                ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(b);
                for (int j = block.start(); j < block.end(); j++) {
                    loopSamples += sampleCount.applyAsLong(code.get(j));
                }
            }
            loopSamples += stubSamples;
        } else {
            for (Instruction instruction : code) {
                loopSamples += sampleCount.applyAsLong(instruction);
            }
        }
        return List.of(new InterpretedCall(call, stub, loopHeader, samples, loopSamples));
    }

    // The call's own code in this method: from its direct target to the first branch that
    // leaves it, if the target is an instruction of the method after the call.
    private static List<Instruction> stub(List<Instruction> code, Instruction call) {
        if (call.branchTarget().isEmpty()) {
            return List.of();
        }
        long target = call.branchTarget().getAsLong();
        int start = indexOf(code, target);
        if (start < 0 || target <= call.address()) {
            return List.of();
        }
        List<Instruction> stub = new ArrayList<>();
        for (int i = start; i < code.size() && stub.size() < MAXIMUM_STUB; i++) {
            Instruction instruction = code.get(i);
            stub.add(instruction);
            if (instruction.kind() == InstructionKind.BRANCH || instruction.kind() == InstructionKind.INDIRECT_BRANCH) {
                return stub;
            }
        }
        // No way out: not a stub.
        return List.of();
    }

    private static int indexOf(List<Instruction> code, long address) {
        int low = 0;
        int high = code.size() - 1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            long at = code.get(middle).address();
            if (at < address) {
                low = middle + 1;
            } else if (at > address) {
                high = middle - 1;
            } else {
                return middle;
            }
        }
        return -1;
    }
}
