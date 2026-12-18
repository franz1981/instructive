package instructive.analyse;

import instructive.analyse.VectorisationModel.Compute;
import instructive.analyse.VectorisationModel.LoadPair;
import instructive.analyse.VectorisationModel.Memory;
import instructive.analyse.VectorisationModel.Move;
import instructive.analyse.VectorisationModel.Operand;
import instructive.analyse.VectorisationModel.Operation;
import instructive.analyse.VectorisationModel.Register;
import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.ToLongFunction;

/**
 * Flags hot loops that C2 unrolled but whose reduction it left scalar: each iteration
 * combines several adjacent elements, each computed the same way, into one accumulator,
 * one instruction after another, where vector lanes (or several accumulators) could
 * combine them at once. {@link MissedVectorisationRule} finds unrolled copies from the
 * stores they end in; a reduction stores nothing, so this rule starts from the chain
 * instead.
 *
 * <p>For each value carried round an innermost loop ({@link DependencyGraph#recurrences()}),
 * the cycle it takes through one iteration must be made of instructions applying one
 * associative, commutative integer operation ({@link VectorisationModel#reduction}: add,
 * and, or, exclusive or, 32-bit multiply), at least {@value #MINIMUM_LANES} of them, with
 * nothing but register moves between them. Each combines the accumulator so far with one
 * other operand, an element: the expression it is computed by within the iteration is
 * built as {@link MissedVectorisationRule} builds a stored value's, down to loads, through
 * moves and spills to the stack. The elements are isomorphic lanes when:
 * <ul>
 *   <li>every element's expression has the same shape, immediates included, and loads at
 *       least one element;</li>
 *   <li>they load adjacent elements: sorted by their first load's displacement, each of
 *       their loads is the element after the same load of the lane before;</li>
 *   <li>they share no instructions with each other or with the chain, and none uses a
 *       value another computed, in this iteration or the one before;</li>
 *   <li>the chain's intermediate values are used only by the next step: a prefix sum, which
 *       stores each, is a scan, not a reduction.</li>
 * </ul>
 * Floating-point reductions aren't reported: reordering a sum's additions changes its
 * rounding, so C2 keeps them in order, and only the programmer can decide to reorder them.
 * Loops containing vector instructions, or with less than {@code minimumShare} of the
 * method's samples (without samples, every loop is considered), are left out. A loop that
 * wasn't unrolled has a chain of one, and is {@link NotUnrolledLoopRule}'s.
 *
 * <p>Findings come hottest first.
 */
public final class MissedReductionVectorisationRule {

    /** The default share of the method's samples a loop needs before it is reported. */
    public static final double DEFAULT_MINIMUM_SHARE = 0.1;

    /** The fewest elements a chain must combine per iteration: a loop unrolled at least twice. */
    public static final int MINIMUM_LANES = 2;

    private final VectorisationModel model;
    private final double minimumShare;

    public MissedReductionVectorisationRule(VectorisationModel model) {
        this(model, DEFAULT_MINIMUM_SHARE);
    }

    public MissedReductionVectorisationRule(VectorisationModel model, double minimumShare) {
        if (!(minimumShare >= 0 && minimumShare <= 1)) {
            throw new IllegalArgumentException("minimum share not in [0, 1]: " + minimumShare);
        }
        this.model = Objects.requireNonNull(model);
        this.minimumShare = minimumShare;
    }

    /** Every loop in {@code instructions} with a reduction that wasn't vectorised, ignoring samples. */
    public List<MissedReductionVectorisation> apply(List<Instruction> instructions, RegisterModel registers) {
        return apply(instructions, registers, instruction -> 0);
    }

    /**
     * The hot loops in {@code instructions}, which must be in address order, whose
     * reductions weren't vectorised: one finding for each chain.
     */
    public List<MissedReductionVectorisation> apply(
            List<Instruction> instructions, RegisterModel registers, ToLongFunction<Instruction> sampleCount) {
        return apply(MethodGraphs.of(instructions, registers), sampleCount);
    }

    /** As {@link #apply(List, RegisterModel, ToLongFunction)}, on graphs shared with other rules. */
    public List<MissedReductionVectorisation> apply(MethodGraphs graphs, ToLongFunction<Instruction> sampleCount) {
        List<Instruction> instructions = graphs.code();
        ControlFlowGraph controlFlow = graphs.controlFlow();
        DependencyGraph graph = graphs.dependencies();
        List<Instruction> code = controlFlow.instructions();
        long sum = 0;
        for (Instruction instruction : code) {
            sum += sampleCount.applyAsLong(instruction);
        }
        long total = sum;
        // Each instruction's users within an iteration.
        List<List<Integer>> users = new ArrayList<>();
        for (int i = 0; i < code.size(); i++) {
            users.add(new ArrayList<>());
        }
        for (int i = 0; i < code.size(); i++) {
            for (int writer : graph.dependencies(i)) {
                users.get(writer).add(i);
            }
        }

        Map<Integer, Loop> loops = new HashMap<>();
        Set<List<Integer>> chains = new HashSet<>();
        List<MissedReductionVectorisation> findings = new ArrayList<>();
        for (DependencyGraph.Recurrence recurrence : graph.recurrences()) {
            Loop loop = loops.computeIfAbsent(recurrence.loop(),
                    index -> loop(controlFlow, index, sampleCount, total));
            if (!loop.candidate) {
                continue;
            }
            Chain chain = chain(graph, loop.body, users, recurrence.cycle());
            if (chain == null || !chains.add(chain.reductions)) {
                continue;
            }
            List<Element> lanes = lanes(graph, chain);
            if (lanes.isEmpty()) {
                continue;
            }
            List<List<Instruction>> elements = new ArrayList<>();
            for (Element element : lanes) {
                elements.add(element.nodes.stream().mapToObj(code::get).toList());
            }
            long header = code.get(controlFlow.blocks().get(controlFlow.loops().get(recurrence.loop()).header()).start())
                    .address();
            findings.add(new MissedReductionVectorisation(header,
                    loop.body.stream().mapToObj(code::get).toList(), loop.samples, chain.operation,
                    recurrence.register(), chain.reductions.stream().map(code::get).toList(), elements,
                    lanes.get(0).operations.stream().mapToObj(code::get).toList(),
                    lanes.get(0).loads.get(0).size()));
        }
        findings.sort(Comparator.comparingLong(MissedReductionVectorisation::samples).reversed()
                .thenComparingLong(MissedReductionVectorisation::header)
                .thenComparingLong(finding -> finding.reductions().get(0).address()));
        return findings;
    }

    /**
     * A loop's instructions and samples, and whether it could hold a missed reduction:
     * innermost, hot enough and not vectorised.
     */
    private record Loop(BitSet body, long samples, boolean candidate) {}

    private Loop loop(ControlFlowGraph controlFlow, int loop, ToLongFunction<Instruction> sampleCount, long total) {
        BitSet blocks = controlFlow.loops().get(loop).blocks();
        BitSet body = new BitSet();
        boolean innermost = true;
        for (int block = blocks.nextSetBit(0); block >= 0; block = blocks.nextSetBit(block + 1)) {
            innermost &= controlFlow.innermostLoop(block) == loop;
            ControlFlowGraph.BasicBlock basicBlock = controlFlow.blocks().get(block);
            body.set(basicBlock.start(), basicBlock.end());
        }
        long samples = 0;
        boolean vectorised = false;
        List<Instruction> code = controlFlow.instructions();
        for (int i = body.nextSetBit(0); i >= 0; i = body.nextSetBit(i + 1)) {
            samples += sampleCount.applyAsLong(code.get(i));
            vectorised |= model.isVector(code.get(i));
        }
        boolean hot = total == 0 || samples >= minimumShare * total;
        return new Loop(body, samples, innermost && hot && !vectorised);
    }

    /**
     * A recurrence's cycle as a reduction: the instructions applying the operation, in
     * the chain's order, and for each, the operand that isn't the accumulator.
     */
    private record Chain(String operation, BitSet body, BitSet cycle, List<Integer> reductions, List<Operand> elements) {}

    // The cycle as a chain of one reduction, or null if it isn't one.
    private Chain chain(DependencyGraph graph, BitSet body, List<List<Integer>> users, List<Integer> cycle) {
        String operation = null;
        List<Integer> reductions = new ArrayList<>();
        List<Operand> elements = new ArrayList<>();
        BitSet nodes = new BitSet();
        for (int position = 0; position < cycle.size(); position++) {
            int node = cycle.get(position);
            nodes.set(node);
            Optional<Operation> described = model.describe(graph.instruction(node));
            if (described.isPresent() && described.get() instanceof Move) {
                continue;
            }
            Optional<String> reduction = model.reduction(graph.instruction(node));
            if (reduction.isEmpty() || described.isEmpty() || !(described.get() instanceof Compute compute)
                    || (operation != null && !operation.equals(reduction.get()))) {
                return null;
            }
            operation = reduction.get();
            // The accumulator is the source only the previous node of the cycle wrote: within
            // the iteration, or for the first, the last node, in the previous iteration. A
            // source another instruction may also have written (a reduction on one branch of
            // an if, so maybe skipped) isn't a step of an unconditional chain.
            int previous = cycle.get(position == 0 ? cycle.size() - 1 : position - 1);
            Operand element = null;
            int accumulators = 0;
            for (Operand source : compute.sources()) {
                if (source instanceof Register register && onlyWriter(graph, body, node, previous, register.name())) {
                    accumulators++;
                } else if (element == null) {
                    element = source;
                } else {
                    return null;
                }
            }
            if (accumulators != 1 || element == null) {
                return null;
            }
            reductions.add(node);
            elements.add(element);
        }
        if (reductions.size() < MINIMUM_LANES) {
            return null;
        }
        // A reduction's intermediate values feed only the next step; the last only the next
        // iteration. Anything else (a prefix sum's stores) makes it a scan.
        for (int position = 0; position < cycle.size(); position++) {
            int next = position + 1 < cycle.size() ? cycle.get(position + 1) : -1;
            for (int user : users.get(cycle.get(position))) {
                if (body.get(user) && user != next) {
                    return null;
                }
            }
        }
        return new Chain(operation, body, nodes, reductions, elements);
    }

    // Whether `previous` is the only instruction in the loop whose value of `register`
    // reaches `node`, from this iteration or the one before.
    private static boolean onlyWriter(DependencyGraph graph, BitSet body, int node, int previous, String register) {
        boolean found = false;
        for (int[] writers : new int[][] {graph.dependencies(node), graph.loopCarriedDependencies(node)}) {
            for (int writer : writers) {
                if (body.get(writer) && graph.usage(writer).writes().contains(register)) {
                    if (writer != previous) {
                        return false;
                    }
                    found = true;
                }
            }
        }
        return found;
    }

    /** One element a reduction combines: the expression computing it within the iteration. */
    private record Element(String shape, BitSet nodes, List<Memory> loads, BitSet operations) {}

    // The chain's elements as isomorphic lanes, in the order of the elements in memory;
    // empty if they aren't.
    private List<Element> lanes(DependencyGraph graph, Chain chain) {
        List<Element> lanes = new ArrayList<>();
        for (int k = 0; k < chain.reductions.size(); k++) {
            ExpressionBuilder builder = new ExpressionBuilder(model, graph, chain.body);
            String shape = builder.shape(chain.reductions.get(k), chain.elements.get(k));
            if (builder.failed || builder.loads.isEmpty()) {
                return List.of();
            }
            if (!lanes.isEmpty() && !lanes.get(0).shape.equals(shape)) {
                return List.of();
            }
            lanes.add(new Element(shape, builder.nodes, builder.loads, builder.operations));
        }
        lanes.sort(Comparator.comparingLong(element -> element.loads.get(0).displacement()));
        // Adjacent elements: each load steps by its element's size from the lane before.
        for (int k = 1; k < lanes.size(); k++) {
            for (int load = 0; load < lanes.get(k).loads.size(); load++) {
                Memory previous = lanes.get(k - 1).loads.get(load);
                Memory next = lanes.get(k).loads.get(load);
                if (next.size() != previous.size() || next.displacement() - previous.displacement() != next.size()) {
                    return List.of();
                }
            }
        }
        // Independent: no shared instructions, with each other or the chain, and none reads
        // a value another lane computed. A load pair is the exception: it loads two lanes'
        // elements, each independently of the other.
        Map<Integer, Element> owner = new HashMap<>();
        for (Element element : lanes) {
            BitSet nodes = element.nodes;
            for (int node = nodes.nextSetBit(0); node >= 0; node = nodes.nextSetBit(node + 1)) {
                if (chain.cycle.get(node)) {
                    return List.of();
                }
                if (model.describe(graph.instruction(node)).filter(LoadPair.class::isInstance).isPresent()) {
                    continue;
                }
                if (owner.put(node, element) != null) {
                    return List.of();
                }
            }
        }
        for (Element element : lanes) {
            BitSet nodes = element.nodes;
            for (int node = nodes.nextSetBit(0); node >= 0; node = nodes.nextSetBit(node + 1)) {
                for (int[] writers : new int[][] {graph.dependencies(node), graph.loopCarriedDependencies(node)}) {
                    for (int writer : writers) {
                        Element other = owner.get(writer);
                        if (other != null && other != element) {
                            return List.of();
                        }
                    }
                }
            }
        }
        return lanes;
    }
}
