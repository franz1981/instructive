package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import java.util.List;
import java.util.Objects;

/**
 * A method's code and the graphs the rules analyse it with, built once and shared by every
 * rule: the control flow graph at once, the rest when first asked for. Building them was
 * most of each rule's cost, and every rule built its own.
 *
 * <p>The graphs are immutable, but this holder fills itself in lazily, and register models
 * reuse their matchers: one instance must not be used by more than one thread at a time.
 */
public final class MethodGraphs {

    private final RegisterModel registers;
    private final ControlFlowGraph controlFlow;
    private DependencyGraph.RegisterFlow registerFlow;
    private DependencyGraph dependencies;
    private MemoryLocations memory;
    private DependencyGraph exactMemoryDependencies;
    private DependencyGraph indexedMemoryDependencies;

    private MethodGraphs(ControlFlowGraph controlFlow, RegisterModel registers) {
        this.controlFlow = Objects.requireNonNull(controlFlow);
        // Remembered per instruction: the graphs and rules ask about the same instructions.
        this.registers = CachingRegisterModel.of(registers);
    }

    /**
     * The graphs of {@code code}, which must be in address order; {@code registers} may be
     * null for rules that only need control flow.
     */
    public static MethodGraphs of(List<Instruction> code, RegisterModel registers) {
        return new MethodGraphs(ControlFlowGraph.of(code), registers);
    }

    /** The graphs of {@code controlFlow}'s code. */
    public static MethodGraphs of(ControlFlowGraph controlFlow, RegisterModel registers) {
        return new MethodGraphs(controlFlow, registers);
    }

    /** The instructions, in address order. */
    public List<Instruction> code() {
        return controlFlow.instructions();
    }

    public RegisterModel registers() {
        return Objects.requireNonNull(registers, "these graphs were built without a register model");
    }

    public ControlFlowGraph controlFlow() {
        return controlFlow;
    }

    /** Dependencies through registers: {@link DependencyGraph#of(ControlFlowGraph, RegisterModel)}. */
    public DependencyGraph dependencies() {
        if (dependencies == null) {
            dependencies = DependencyGraph.of(controlFlow, registerFlow(), null, false);
        }
        return dependencies;
    }

    // The registers' reaching definitions, which every dependency graph of the method shares.
    private DependencyGraph.RegisterFlow registerFlow() {
        if (registerFlow == null) {
            registerFlow = new DependencyGraph.RegisterFlow(controlFlow, registers());
        }
        return registerFlow;
    }

    /** The memory locations each access names: {@link MemoryLocations#of(ControlFlowGraph, RegisterModel)}. */
    public MemoryLocations memoryLocations() {
        if (memory == null) {
            memory = MemoryLocations.of(controlFlow, registers());
        }
        return memory;
    }

    /**
     * Dependencies through registers and {@link #memoryLocations()}, indexed locations
     * matched or not: {@link DependencyGraph#of(ControlFlowGraph, RegisterModel, MemoryLocations, boolean)}.
     */
    public DependencyGraph memoryDependencies(boolean indexed) {
        if (indexed) {
            if (indexedMemoryDependencies == null) {
                indexedMemoryDependencies = DependencyGraph.of(controlFlow, registerFlow(), memoryLocations(), true);
            }
            return indexedMemoryDependencies;
        }
        if (exactMemoryDependencies == null) {
            exactMemoryDependencies = DependencyGraph.of(controlFlow, registerFlow(), memoryLocations(), false);
        }
        return exactMemoryDependencies;
    }
}
