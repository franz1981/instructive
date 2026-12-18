package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.ToLongFunction;

/**
 * Flags hot loops that haven't been unrolled: ones that process a single element per
 * iteration, paying the loop's overhead (the counter, the compare and branch, often a
 * range check) once per element, and giving the CPU only one element's work to overlap
 * between branches. C2 unrolls counted loops, so a hot loop that isn't is usually one C2
 * couldn't treat as counted, for example because its condition calls a method that
 * isn't inlined.
 *
 * <p>For each innermost loop, finds its induction variables: recurrences made only of
 * adds and subtracts of constants and register moves, so the value changes by a fixed
 * step each iteration. Then works out what one step covers from how the variable is
 * used, as the {@link InductionModel} describes the uses:
 * <ul>
 *   <li>as a scaled or extended index ({@code add x10, x11, w13, sxtw #2},
 *       {@code [x1, x2, lsl #2]}, {@code [rsi + 4*rcx + 0x10]}), or scaled or extended by
 *       an instruction of its own ({@code sbfiz x10, x29, #2, #32},
 *       {@code movsxd r10, ecx}), it counts elements, so a step of one is one element;</li>
 *   <li>as a load or store's base register, it counts bytes, so a step of one
 *       element's size is one element: a load of a pair covers two.</li>
 * </ul>
 * A loop is reported if every induction variable classified this way covers one element
 * per iteration and the loop has at least {@code minimumShare} of the method's samples.
 * Without samples, every such loop is reported. The threshold also leaves out the scalar
 * pre- and post-loops C2 wraps around an unrolled loop, which step by one but run only a
 * few times. Loops whose induction variables aren't used either way aren't reported.
 *
 * <p>Findings come hottest first.
 */
public final class NotUnrolledLoopRule {

    /** The default share of the method's samples a loop needs before it is reported. */
    public static final double DEFAULT_MINIMUM_SHARE = 0.1;

    private final InductionModel model;
    private final double minimumShare;

    public NotUnrolledLoopRule(InductionModel model) {
        this(model, DEFAULT_MINIMUM_SHARE);
    }

    public NotUnrolledLoopRule(InductionModel model, double minimumShare) {
        if (!(minimumShare >= 0 && minimumShare <= 1)) {
            throw new IllegalArgumentException("minimum share not in [0, 1]: " + minimumShare);
        }
        this.model = model;
        this.minimumShare = minimumShare;
    }

    /** Every loop in {@code instructions} that isn't unrolled, ignoring samples. */
    public List<NotUnrolledLoop> apply(List<Instruction> instructions, RegisterModel registers) {
        return apply(instructions, registers, instruction -> 0);
    }

    /**
     * The hot loops in {@code instructions}, which must be in address order, that aren't
     * unrolled.
     */
    public List<NotUnrolledLoop> apply(
            List<Instruction> instructions, RegisterModel registers, ToLongFunction<Instruction> sampleCount) {
        return apply(MethodGraphs.of(instructions, registers), sampleCount);
    }

    /** As {@link #apply(List, RegisterModel, ToLongFunction)}, on graphs shared with other rules. */
    public List<NotUnrolledLoop> apply(MethodGraphs graphs, ToLongFunction<Instruction> sampleCount) {
        List<Instruction> instructions = graphs.code();
        ControlFlowGraph controlFlow = graphs.controlFlow();
        DependencyGraph graph = graphs.dependencies();
        List<Instruction> code = controlFlow.instructions();
        long total = 0;
        for (Instruction instruction : code) {
            total += sampleCount.applyAsLong(instruction);
        }

        List<NotUnrolledLoop> findings = new ArrayList<>();
        for (int loop = 0; loop < controlFlow.loops().size(); loop++) {
            BitSet blocks = controlFlow.loops().get(loop).blocks();
            List<Integer> body = new ArrayList<>();
            boolean innermost = true;
            for (int block = blocks.nextSetBit(0); block >= 0; block = blocks.nextSetBit(block + 1)) {
                innermost &= controlFlow.innermostLoop(block) == loop;
                ControlFlowGraph.BasicBlock basicBlock = controlFlow.blocks().get(block);
                for (int i = basicBlock.start(); i < basicBlock.end(); i++) {
                    body.add(i);
                }
            }
            if (!innermost) {
                continue;
            }
            body.sort(null);
            long samples = 0;
            for (int i : body) {
                samples += sampleCount.applyAsLong(code.get(i));
            }
            if (total > 0 && samples < minimumShare * total) {
                continue;
            }

            InductionVariable oneElement = null;
            boolean unrolled = false;
            for (InductionVariable variable : inductionVariables(graph, loop)) {
                long elements = elementsPerStep(graph, body, variable);
                if (elements > 1) {
                    unrolled = true;
                } else if (elements == 1 && oneElement == null) {
                    oneElement = variable;
                }
            }
            if (unrolled || oneElement == null) {
                continue;
            }
            List<Instruction> instructionsInLoop = new ArrayList<>();
            List<Instruction> calls = new ArrayList<>();
            for (int i : body) {
                Instruction instruction = code.get(i);
                instructionsInLoop.add(instruction);
                if (instruction.kind() == InstructionKind.CALL || instruction.kind() == InstructionKind.INDIRECT_CALL) {
                    calls.add(instruction);
                }
            }
            long header = code.get(controlFlow.blocks().get(controlFlow.loops().get(loop).header()).start()).address();
            findings.add(new NotUnrolledLoop(header, instructionsInLoop, samples, oneElement.register(),
                    oneElement.step(), oneElement.instructions(), oneElement.wide(), calls));
        }
        findings.sort(Comparator.comparingLong(NotUnrolledLoop::samples).reversed()
                .thenComparingLong(NotUnrolledLoop::header));
        return findings;
    }

    /**
     * A value stepped by a constant each iteration.
     *
     * @param register     the register the stepped value is read from, by canonical name:
     *                     the one the cycle's last instruction writes
     * @param registers    every register holding it on the way round
     * @param cycle        the cycle's instruction indexes
     */
    private record InductionVariable(
            String register, Set<String> registers, List<Integer> cycle, long step, boolean wide,
            List<Instruction> instructions) {}

    // The loop's recurrences made only of adds or subtracts of constants and moves.
    private List<InductionVariable> inductionVariables(DependencyGraph graph, int loop) {
        List<InductionVariable> variables = new ArrayList<>();
        Set<BitSet> seen = new HashSet<>();
        for (DependencyGraph.Recurrence recurrence : graph.recurrences()) {
            if (recurrence.loop() != loop || !seen.add(Bits.of(recurrence.cycle()))) {
                continue;
            }
            long step = 0;
            boolean wide = false;
            boolean stepping = true;
            Set<String> held = new LinkedHashSet<>();
            List<Instruction> instructions = new ArrayList<>();
            for (int i : recurrence.cycle()) {
                Instruction instruction = graph.instruction(i);
                instructions.add(instruction);
                held.addAll(graph.usage(i).writes());
                Optional<InductionModel.Step> constant = model.step(instruction);
                if (constant.isPresent()) {
                    step += constant.get().amount();
                    wide |= constant.get().wide();
                } else if (!model.isMove(instruction)) {
                    stepping = false;
                    break;
                }
            }
            if (stepping && step != 0) {
                String register = graph.usage(recurrence.cycle().get(recurrence.cycle().size() - 1)).writes().iterator().next();
                variables.add(new InductionVariable(register, held, recurrence.cycle(), step, wide, instructions));
            }
        }
        return variables;
    }

    // How many elements one step of `variable` covers: the most implied by any use as an
    // index or a base register, or 0 if it has neither use.
    private long elementsPerStep(
            DependencyGraph graph, List<Integer> body, InductionVariable variable) {
        BitSet cycle = Bits.of(variable.cycle());
        long most = 0;
        for (int i : body) {
            if (cycle.get(i)) {
                continue;
            }
            Instruction instruction = graph.instruction(i);
            Set<String> fromVariable = readsFrom(graph, i, cycle, variable.registers());
            if (fromVariable.isEmpty()) {
                continue;
            }
            for (String index : model.indexes(instruction)) {
                if (fromVariable.contains(index)) {
                    most = Math.max(most, Math.abs(variable.step()));
                }
            }
            Optional<InductionModel.Access> access = model.access(instruction);
            if (access.isPresent() && fromVariable.contains(access.get().base())) {
                int size = access.get().elementSize();
                if (variable.step() % size == 0) {
                    most = Math.max(most, Math.abs(variable.step()) / size);
                }
            }
        }
        return most;
    }

    // The registers instruction `i` reads whose value comes from the cycle.
    private static Set<String> readsFrom(
            DependencyGraph graph, int i, BitSet cycle, Set<String> held) {
        Set<String> reads = new HashSet<>(graph.usage(i).reads());
        reads.retainAll(held);
        Set<String> fromCycle = new HashSet<>();
        for (int[] writers : new int[][] {graph.dependencies(i), graph.loopCarriedDependencies(i)}) {
            for (int writer : writers) {
                if (cycle.get(writer)) {
                    RegisterUsage usage = graph.usage(writer);
                    for (String register : reads) {
                        if (usage.writes().contains(register)) {
                            fromCycle.add(register);
                        }
                    }
                }
            }
        }
        return fromCycle;
    }
}
