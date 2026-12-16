package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.RegisterModel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The instructions in a method that move values out of general purpose registers and back
 * because the register allocator had nowhere else to keep them: spills and reloads.
 *
 * <p>To the stack: inside a loop, a store to a slot addressed from the stack pointer is a
 * spill, and anything else reading one (a load, or on x86 an instruction with the load
 * folded in, {@code add eax, dword ptr [rsp + 0x8]}) a reload. C2's compiled code uses the
 * stack inside loops for nothing else. Outside loops such accesses are the prologue and
 * epilogue, and aren't counted.
 *
 * <p>To a floating point or vector register ({@link SpillModel}): a move from a general
 * purpose register into one is a spill when everything that reads the value there is a
 * move back to a general purpose register, so no floating point or vector operation ever
 * uses it; a move back is a reload when every value reaching it was put there by such a
 * spill. A value moved over to be computed with ({@code Double.longBitsToDouble}) or a
 * floating point result moved back ({@code doubleToRawLongBits}) is neither. These are
 * found throughout the method, in loops or not, since such a move means the same anywhere.
 */
public final class Spills {

    /** What a spilling instruction does. */
    public enum Kind {
        /** Stores a value to a stack slot. */
        STACK_SPILL,
        /** Reads a value back from a stack slot. */
        STACK_RELOAD,
        /** Moves a value from a general purpose register into a floating point or vector one. */
        VECTOR_SPILL,
        /** Moves a spilled value back into a general purpose register. */
        VECTOR_RELOAD;

        /** Whether this is a stack slot's. */
        public boolean stack() {
            return this == STACK_SPILL || this == STACK_RELOAD;
        }
    }

    private final Map<Integer, Kind> kinds;

    private Spills(Map<Integer, Kind> kinds) {
        this.kinds = kinds;
    }

    /** The spilling instruction at {@code index}, if it is one. */
    public Optional<Kind> of(int index) {
        return Optional.ofNullable(kinds.get(index));
    }

    /** Every spilling instruction, by index, ascending. */
    public Map<Integer, Kind> all() {
        return Collections.unmodifiableMap(kinds);
    }

    /** Finds the spills in {@code graph}'s method. */
    public static Spills find(DependencyGraph graph, RegisterModel registers, FrameModel frames, SpillModel moves) {
        ControlFlowGraph controlFlow = graph.controlFlow();
        List<Instruction> code = controlFlow.instructions();
        Map<Integer, Kind> kinds = new TreeMap<>();
        for (int i = 0; i < code.size(); i++) {
            Instruction instruction = code.get(i);
            if (controlFlow.innermostLoop(controlFlow.blockOf(i)) < 0
                    || !registers.addresses(instruction).contains(frames.stackPointer())) {
                continue;
            }
            int at = i;
            stackAccess(instruction, registers).ifPresent(kind -> kinds.put(at, kind));
        }
        // The readers of each instruction's result, from the dependency graph's writers.
        List<List<Integer>> readers = new ArrayList<>();
        for (int i = 0; i < code.size(); i++) {
            readers.add(new ArrayList<>());
        }
        for (int i = 0; i < code.size(); i++) {
            for (int writer : graph.dependencies(i)) {
                readers.get(writer).add(i);
            }
            for (int writer : graph.loopCarriedDependencies(i)) {
                readers.get(writer).add(i);
            }
        }
        for (int i = 0; i < code.size(); i++) {
            if (moves.transfer(code.get(i)).orElse(null) != SpillModel.Direction.TO_VECTOR) {
                continue;
            }
            List<Integer> uses = readers.get(i);
            if (!uses.isEmpty() && uses.stream()
                    .allMatch(use -> moves.transfer(code.get(use)).orElse(null) == SpillModel.Direction.FROM_VECTOR)) {
                kinds.put(i, Kind.VECTOR_SPILL);
            }
        }
        for (int i = 0; i < code.size(); i++) {
            if (moves.transfer(code.get(i)).orElse(null) != SpillModel.Direction.FROM_VECTOR) {
                continue;
            }
            List<Integer> writers = new ArrayList<>();
            for (int writer : graph.dependencies(i)) {
                writers.add(writer);
            }
            for (int writer : graph.loopCarriedDependencies(i)) {
                writers.add(writer);
            }
            if (!writers.isEmpty() && writers.stream().allMatch(writer -> kinds.get(writer) == Kind.VECTOR_SPILL)) {
                kinds.put(i, Kind.VECTOR_RELOAD);
            }
        }
        return new Spills(kinds);
    }

    // A store to a stack slot is a spill; anything else that reads memory from one a reload.
    private static Optional<Kind> stackAccess(Instruction instruction, RegisterModel registers) {
        InstructionKind kind = instruction.kind();
        if (kind == InstructionKind.STORE || !registers.usage(instruction).stored().isEmpty()) {
            return Optional.of(Kind.STACK_SPILL);
        }
        if (kind == InstructionKind.LOAD) {
            return Optional.of(Kind.STACK_RELOAD);
        }
        // x86 folds a reload into other instructions; lea computes an address without a load.
        boolean memory = instruction.operands().contains("ptr [") && !instruction.mnemonic().equals("lea")
                && !instruction.mnemonic().startsWith("prefetch");
        if (memory && kind != InstructionKind.ATOMIC && kind != InstructionKind.PREFETCH) {
            return Optional.of(Kind.STACK_RELOAD);
        }
        return Optional.empty();
    }
}
