package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.RegisterModel;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
 * <p>Not every stack access in a loop is the register allocator's: some follow a calling
 * convention, and are told apart as call saves and restores. HotSpot's compiled code keeps no
 * values in registers across a call, so before one (a call the loop makes, a slow path's call
 * into the runtime, an uncommon trap) every live value is stored to the stack, and loaded
 * after it; and a call into the VM's own C++ code (a GC barrier's slow path) saves the
 * registers the C calling convention lets the callee overwrite, pushing them below the stack
 * pointer and popping them after. A store from which every path forward reaches a call before
 * a load of its slot (and one does), a load from which every path back reaches a call before
 * a store to its slot, and any access that moves the stack pointer (a pre- or post-indexed
 * {@code stp}/{@code ldp}, {@code [sp, #-0x50]!}) is one of these. Slots are compared by the
 * bytes they cover ({@link FrameModel#stackSlot}). Those of a slow path, whose next (for a
 * load, previous) control flow instruction is the call, in a block that doesn't run every
 * iteration, are told apart again: saved for a slow-path call.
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
        VECTOR_RELOAD,
        /**
         * Stores a value or register to the stack for a call, as the calling convention
         * requires: before a call in its block, or pushing below the stack pointer.
         */
        CALL_SAVE,
        /** Loads a value or register a call save stored, after the call. */
        CALL_RESTORE,
        /**
         * A call save on a slow path: its next control flow instruction is a call, in a block
         * that doesn't run every iteration of its loop (a runtime call, an uncommon trap, a GC
         * barrier's call into the VM).
         */
        SLOW_PATH_SAVE,
        /** A call restore whose previous control flow instruction is a slow path's call. */
        SLOW_PATH_RESTORE,
        /**
         * Loads a call save's value to pass to the call that follows: between it and the call
         * only stack accesses and instructions setting up the call's registers.
         */
        CALL_LOAD,
        /** A call load in a block that doesn't run every iteration. */
        SLOW_PATH_LOAD;

        /** Whether this is a stack slot's spill or reload, not a call's save or restore. */
        public boolean stack() {
            return this == STACK_SPILL || this == STACK_RELOAD;
        }

        /** Whether this is the register allocator's: a spill or reload, not a call's save or restore. */
        public boolean spill() {
            return this == STACK_SPILL || this == STACK_RELOAD || this == VECTOR_SPILL || this == VECTOR_RELOAD;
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
        // Every access to the stack in the method, loops or not: a slot stored before a loop
        // and reloaded in it is a spill all the same.
        Kind[] access = new Kind[code.size()];
        FrameModel.StackSlot[] slots = new FrameModel.StackSlot[code.size()];
        // Between a push (a store moving the stack pointer down, stp ..., [sp, #-0x50]!) and
        // its pop in the same block, offsets aren't the frame's slots, so those accesses aren't
        // matched with others.
        boolean pushed = false;
        for (int i = 0; i < code.size(); i++) {
            Instruction instruction = code.get(i);
            if (controlFlow.blocks().get(controlFlow.blockOf(i)).start() == i) {
                pushed = false;
            }
            if (!registers.addresses(instruction).contains(frames.stackPointer())) {
                continue;
            }
            access[i] = stackAccess(instruction, registers).orElse(null);
            boolean movesSp = registers.usage(instruction).writes().contains(frames.stackPointer());
            if (movesSp && access[i] == Kind.STACK_SPILL) {
                pushed = true;
            }
            if (!pushed) {
                slots[i] = frames.stackSlot(instruction).orElse(EVERY_SLOT);
            }
            if (movesSp && access[i] == Kind.STACK_RELOAD) {
                pushed = false;
            }
        }
        CallSequences calls = new CallSequences(controlFlow, registers, frames, access, slots);
        for (int i = 0; i < code.size(); i++) {
            if (access[i] == null || controlFlow.innermostLoop(controlFlow.blockOf(i)) < 0) {
                continue;
            }
            boolean push = registers.usage(code.get(i)).writes().contains(frames.stackPointer());
            boolean save = access[i] == Kind.STACK_SPILL;
            boolean slowPath = !controlFlow.runsEveryIteration(controlFlow.blockOf(i),
                    controlFlow.loops().get(controlFlow.innermostLoop(controlFlow.blockOf(i))));
            if (slowPath && slowPathCall(controlFlow, i, save)) {
                kinds.put(i, save ? Kind.SLOW_PATH_SAVE : Kind.SLOW_PATH_RESTORE);
            } else if (push) {
                kinds.put(i, save ? Kind.CALL_SAVE : Kind.CALL_RESTORE);
            } else if (save) {
                kinds.put(i, calls.storeForCall(i) ? Kind.CALL_SAVE : Kind.STACK_SPILL);
            } else if (!calls.reloadForCall(i)) {
                kinds.put(i, Kind.STACK_RELOAD);
            } else if (calls.beforeCall(i)) {
                kinds.put(i, slowPath ? Kind.SLOW_PATH_LOAD : Kind.CALL_LOAD);
            } else {
                kinds.put(i, Kind.CALL_RESTORE);
            }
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

    // Whether a store's next control flow instruction in its block (a load's previous one) is
    // a call.
    private static boolean slowPathCall(ControlFlowGraph controlFlow, int index, boolean save) {
        ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(controlFlow.blockOf(index));
        List<Instruction> code = controlFlow.instructions();
        for (int i = save ? index + 1 : index - 1; save ? i < block.end() : i >= block.start(); i += save ? 1 : -1) {
            switch (code.get(i).kind()) {
                case CALL, INDIRECT_CALL:
                    return true;
                case BRANCH, CONDITIONAL_BRANCH, INDIRECT_BRANCH, RETURN, EXCEPTION:
                    return false;
                default:
                    break;
            }
        }
        return false;
    }

    // An access whose offset can't be told: taken to touch every slot.
    private static final FrameModel.StackSlot EVERY_SLOT = new FrameModel.StackSlot(Long.MIN_VALUE / 2, Integer.MAX_VALUE);

    /*
     * Which stack accesses belong to a call's sequence rather than the register allocator. A
     * store does when every load of its slot reachable from it, before the slot is
     * overwritten, fetches a call's argument ({@link #beforeCall}), with at least one such
     * load or a call reached first: paths are followed forward from the store, retreating
     * edges too (a value saved at the end of an iteration may be read at the start of the
     * next), ending at a call, at an access to the slot, or at the code's end. A load does
     * when, walking back from it, every path reaches a call or a store of its slot that
     * belongs to a call's sequence. A load right after a call (after its post-call marker,
     * other reloads and computation) is reached from its store only through the call, so
     * needs no test of its own.
     */
    private static final class CallSequences {
        private final ControlFlowGraph controlFlow;
        private final List<Instruction> code;
        private final RegisterModel registers;
        private final Set<String> callRegisters;
        private final Kind[] access;
        private final FrameModel.StackSlot[] slots;
        private final Map<Integer, Boolean> stores = new HashMap<>();

        CallSequences(ControlFlowGraph controlFlow, RegisterModel registers, FrameModel frames, Kind[] access,
                FrameModel.StackSlot[] slots) {
            this.controlFlow = controlFlow;
            this.code = controlFlow.instructions();
            this.registers = registers;
            this.callRegisters = frames.callRegisters();
            this.access = access;
            this.slots = slots;
        }

        boolean storeForCall(int store) {
            Boolean known = stores.get(store);
            if (known == null) {
                known = walk(store, true);
                stores.put(store, known);
            }
            return known;
        }

        boolean reloadForCall(int reload) {
            return walk(reload, false);
        }

        // Whether a load fetches a call's argument: between it and a call in its block there are
        // only stack accesses (more reloads, values moved from slot to slot, as before an
        // uncommon trap) and instructions writing nothing but the registers calls take
        // (arguments, the inline cache, the call's target: add x0, x10, #0x10; mov w1, #-0x24).
        boolean beforeCall(int load) {
            ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(controlFlow.blockOf(load));
            for (int i = load + 1; i < block.end(); i++) {
                Instruction instruction = code.get(i);
                InstructionKind kind = instruction.kind();
                if (kind == InstructionKind.CALL || kind == InstructionKind.INDIRECT_CALL) {
                    return true;
                }
                if (controlFlow(kind)) {
                    return false;
                }
                if (access[i] != null) {
                    continue;
                }
                if (writesMemory(instruction) || !callRegisters.containsAll(registers.usage(instruction).writes())) {
                    return false;
                }
            }
            return false;
        }

        private boolean walk(int index, boolean forward) {
            List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
            FrameModel.StackSlot slot = slots[index] == null ? EVERY_SLOT : slots[index];
            boolean found = false;
            BitSet visited = new BitSet();
            ArrayDeque<Integer> work = new ArrayDeque<>();
            ControlFlowGraph.BasicBlock block = blocks.get(controlFlow.blockOf(index));
            int step = forward ? 1 : -1;
            int scan = index + step;
            while (true) {
                int to = forward ? block.end() : block.start() - 1;
                boolean ended = false;
                for (int i = scan; i != to; i += step) {
                    InstructionKind kind = code.get(i).kind();
                    if (kind == InstructionKind.CALL || kind == InstructionKind.INDIRECT_CALL) {
                        found = true;
                        ended = true;
                        break;
                    }
                    if (access[i] == null || slots[i] == null || !slots[i].overlaps(slot)) {
                        continue;
                    }
                    if (forward) {
                        // A load reads the value; a store overwrites it.
                        if (access[i] == Kind.STACK_RELOAD) {
                            if (!beforeCall(i)) {
                                return false;
                            }
                            found = true;
                        }
                        ended = true;
                        break;
                    }
                    // Back, a store wrote the value; loads tell nothing.
                    if (access[i] == Kind.STACK_SPILL) {
                        if (!storeForCall(i)) {
                            return false;
                        }
                        found = true;
                        ended = true;
                        break;
                    }
                }
                if (!ended) {
                    for (int next : forward ? block.successors() : block.predecessors()) {
                        if (!visited.get(next)) {
                            visited.set(next);
                            work.add(next);
                        }
                    }
                }
                if (work.isEmpty()) {
                    return found;
                }
                block = blocks.get(work.poll());
                scan = forward ? block.start() : block.end() - 1;
            }
        }

        private static boolean controlFlow(InstructionKind kind) {
            return switch (kind) {
                case BRANCH, CONDITIONAL_BRANCH, INDIRECT_BRANCH, RETURN, EXCEPTION -> true;
                default -> false;
            };
        }

        private boolean writesMemory(Instruction instruction) {
            InstructionKind kind = instruction.kind();
            return kind == InstructionKind.STORE || kind == InstructionKind.ATOMIC
                    || !registers.usage(instruction).stored().isEmpty();
        }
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
