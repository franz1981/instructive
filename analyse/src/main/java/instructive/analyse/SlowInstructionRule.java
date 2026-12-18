package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.RegisterModel;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.ToLongFunction;

/**
 * Finds instructions that cost far more than the code around them, from the cost tables of
 * the microarchitecture the profile was taken on ({@link InstructionCosts}): integer and
 * floating-point division, square roots, x86's microcoded instructions and the like.
 *
 * <p>A compute instruction is slow when its throughput is low: its reciprocal throughput
 * is at least {@link #MINIMUM_RECIPROCAL_THROUGHPUT} cycles, because it isn't pipelined
 * (division, square root) or its micro-ops compete for one port (x86's {@code phaddd}), so
 * instructions of its kind can't overlap and the core's other units wait. Or when its latency is at least
 * {@link #MINIMUM_LATENCY} cycles and {@link #LATENCY_FACTOR} times the median of the
 * region it is in, so that it stands out among the instructions around it, and the latency
 * is exposed: outside loops, or on a loop's longest carried cycle. Elsewhere in a loop,
 * out-of-order execution overlaps iterations and hides it (C2's vectorised {@code pmulld},
 * 10 cycles on Skylake, costs a loop its throughput, not its latency). Loads, stores, atomics
 * and control flow aren't considered: their cost is the memory system's or the branch
 * predictor's, which other rules cover; a load x86 folds into an instruction doesn't count
 * towards its latency either.
 *
 * <p>Regions are hot innermost loops (at least {@code minimumRegionShare} of the method's
 * samples) and the code outside loops. A timer sample lands a few instructions after the
 * one that holds up retirement, and instructions that need a slow result wait for it, so
 * an instruction's samples are its own, those of the {@link #LANDING_INSTRUCTIONS} after it
 * in its block and those of the instructions using its result, directly or up to {@link
 * #DEPENDENT_STEPS} dependencies away (each counted once). A region is reported when its slow instructions have at least
 * {@code minimumSlowShare} of its samples; without samples, every region with a slow
 * instruction is.
 *
 * <p>Findings carry bounds on a loop's cycles per iteration: its longest loop-carried
 * cycle's latency (an instruction on it makes the loop latency-bound), its busiest
 * execution unit's cycles (a slow instruction of low throughput makes it throughput-bound
 * there) and its micro-ops over the dispatch width. The last two are summed along the path
 * an iteration takes ({@link #takenPath}): at each branch, the arm whose mean latency times
 * its samples plus one is highest, so an if/else or switch counts one arm, not all of them.
 */
public final class SlowInstructionRule {

    /** The least latency, in cycles, a slow instruction has. */
    public static final int MINIMUM_LATENCY = 5;

    /** How many times the region's median latency a slow instruction's latency is. */
    public static final int LATENCY_FACTOR = 3;

    /** The least reciprocal throughput, in cycles, of an instruction whose throughput is low. */
    public static final double MINIMUM_RECIPROCAL_THROUGHPUT = 2;

    /**
     * How many instructions after a slow one, in its block, its samples may land on. Measured
     * on an M2: a stalled {@code sdiv}'s samples land on the loads 3 instructions later, and
     * after a remainder at the end of a method on its safepoint poll, 4 later.
     */
    public static final int LANDING_INSTRUCTIONS = 4;

    /**
     * How many dependency steps from a slow instruction its samples may land on: instructions
     * waiting for its result, directly or through others. Measured on a Neoverse N2 (GitHub
     * Actions): in a chain of remainders, 82% of the samples land on the {@code add} before
     * each {@code sdiv}, which waits for the previous one through {@code msub}, {@code lsl}
     * and {@code sub}: 4 steps, and 5 instructions, after it.
     */
    public static final int DEPENDENT_STEPS = 4;

    /** The default share of the method's samples a loop needs. */
    public static final double DEFAULT_MINIMUM_REGION_SHARE = 0.1;

    /** The default share of a region's samples its slow instructions need. */
    public static final double DEFAULT_MINIMUM_SLOW_SHARE = 0.2;

    private final InstructionCosts costs;
    private final double minimumRegionShare;
    private final double minimumSlowShare;

    public SlowInstructionRule(InstructionCosts costs) {
        this(costs, DEFAULT_MINIMUM_REGION_SHARE, DEFAULT_MINIMUM_SLOW_SHARE);
    }

    public SlowInstructionRule(InstructionCosts costs, double minimumRegionShare, double minimumSlowShare) {
        if (!(minimumRegionShare >= 0 && minimumRegionShare <= 1) || !(minimumSlowShare >= 0 && minimumSlowShare <= 1)) {
            throw new IllegalArgumentException("shares not in [0, 1]: " + minimumRegionShare + ", " + minimumSlowShare);
        }
        this.costs = costs;
        this.minimumRegionShare = minimumRegionShare;
        this.minimumSlowShare = minimumSlowShare;
    }

    /** Every region with a slow instruction, ignoring samples. */
    public List<SlowInstructions> apply(List<Instruction> instructions, RegisterModel registers) {
        return apply(instructions, registers, instruction -> 0);
    }

    /** The regions whose slow instructions are hot, those with most samples on them first. */
    public List<SlowInstructions> apply(List<Instruction> instructions, RegisterModel registers,
            ToLongFunction<Instruction> sampleCount) {
        return apply(MethodGraphs.of(instructions, registers), sampleCount);
    }

    /** As {@link #apply(List, RegisterModel, ToLongFunction)}, on graphs shared with other rules. */
    public List<SlowInstructions> apply(MethodGraphs graphs, ToLongFunction<Instruction> sampleCount) {
        ControlFlowGraph controlFlow = graphs.controlFlow();
        DependencyGraph dependencies = graphs.dependencies();
        List<Instruction> code = controlFlow.instructions();
        long[] samples = new long[code.size()];
        long total = 0;
        for (int i = 0; i < code.size(); i++) {
            samples[i] = sampleCount.applyAsLong(code.get(i));
            total += samples[i];
        }
        Optional<InstructionCosts.Cost>[] cost = costs(code);
        // Users of each instruction's result within an iteration.
        List<List<Integer>> users = new ArrayList<>();
        for (int i = 0; i < code.size(); i++) {
            users.add(new ArrayList<>());
        }
        for (int i = 0; i < code.size(); i++) {
            for (int writer : dependencies.dependencies(i)) {
                users.get(writer).add(i);
            }
        }

        List<SlowInstructions> findings = new ArrayList<>();
        List<ControlFlowGraph.Loop> loops = controlFlow.loops();
        BitSet inLoops = new BitSet();
        for (int l = 0; l < loops.size(); l++) {
            BitSet region = instructionsOf(controlFlow, loops.get(l).blocks());
            inLoops.or(region);
            boolean innermost = true;
            for (int b = loops.get(l).blocks().nextSetBit(0); b >= 0; b = loops.get(l).blocks().nextSetBit(b + 1)) {
                if (controlFlow.innermostLoop(b) != l) {
                    innermost = false;
                    break;
                }
            }
            if (!innermost) {
                continue;
            }
            long regionSamples = sum(samples, region);
            if (total > 0 && regionSamples < minimumRegionShare * total) {
                continue;
            }
            long header = code.get(controlFlow.blocks().get(loops.get(l).header()).start()).address();
            analyse(controlFlow, cost, samples, users, dependencies, region, l, header, regionSamples, total)
                    .ifPresent(findings::add);
        }
        BitSet outside = new BitSet();
        outside.set(0, code.size());
        outside.andNot(inLoops);
        long outsideSamples = sum(samples, outside);
        if (total == 0 || outsideSamples >= minimumRegionShare * total) {
            analyse(controlFlow, cost, samples, users, dependencies, outside, -1, -1, outsideSamples, total)
                    .ifPresent(findings::add);
        }
        findings.sort(Comparator.comparingLong(SlowInstructions::slowSamples).reversed()
                .thenComparingLong(SlowInstructions::header));
        return findings;
    }

    private Optional<SlowInstructions> analyse(ControlFlowGraph controlFlow, Optional<InstructionCosts.Cost>[] cost,
            long[] samples, List<List<Integer>> users, DependencyGraph dependencies, BitSet region, int loop,
            long header, long regionSamples, long total) {
        List<Instruction> code = controlFlow.instructions();
        int[] latencies = region.stream().filter(i -> isCompute(code.get(i), cost[i]))
                .map(i -> computeLatency(code.get(i), cost[i].get())).sorted().toArray();
        if (latencies.length == 0) {
            return Optional.empty();
        }
        int median = latencies[latencies.length / 2];
        // The longest carried cycle, in cycles.
        int recurrenceLatency = 0;
        String recurrenceRegister = "";
        List<Integer> recurrence = List.of();
        if (loop >= 0) {
            for (DependencyGraph.Recurrence candidate : dependencies.recurrences()) {
                if (candidate.loop() != loop) {
                    continue;
                }
                int latency = 0;
                for (int i : candidate.cycle()) {
                    latency += cost[i].map(c -> code.get(i).kind() == InstructionKind.LOAD || !c.mayLoad()
                            ? c.latency() : computeLatency(code.get(i), c)).orElse(1);
                }
                if (latency > recurrenceLatency) {
                    recurrenceLatency = latency;
                    recurrenceRegister = candidate.register();
                    recurrence = candidate.cycle();
                }
            }
        }
        BitSet counted = new BitSet();
        List<SlowInstructions.Slow> slow = new ArrayList<>();
        for (int i = region.nextSetBit(0); i >= 0; i = region.nextSetBit(i + 1)) {
            Instruction instruction = code.get(i);
            if (!isCompute(instruction, cost[i])) {
                continue;
            }
            InstructionCosts.Cost c = cost[i].get();
            int latency = computeLatency(instruction, c);
            // In a loop, out-of-order execution overlaps iterations and hides the latency of
            // anything the next iteration doesn't wait for: only the carried cycle's counts.
            boolean exposed = loop < 0 || recurrence.contains(i);
            boolean highLatency = exposed && latency >= MINIMUM_LATENCY && latency >= LATENCY_FACTOR * median;
            if (!highLatency && c.reciprocalThroughput() < MINIMUM_RECIPROCAL_THROUGHPUT) {
                continue;
            }
            BitSet attributed = new BitSet();
            int blockEnd = controlFlow.blocks().get(controlFlow.blockOf(i)).end();
            attributed.set(i, Math.min(blockEnd, i + 1 + LANDING_INSTRUCTIONS));
            attributed.and(region);
            // Instructions waiting for the result, up to DEPENDENT_STEPS away, within the region.
            BitSet reached = new BitSet();
            reached.set(i);
            List<Integer> frontier = List.of(i);
            for (int step = 0; step < DEPENDENT_STEPS && !frontier.isEmpty(); step++) {
                List<Integer> next = new ArrayList<>();
                for (int producer : frontier) {
                    for (int user : users.get(producer)) {
                        if (region.get(user) && !reached.get(user)) {
                            reached.set(user);
                            next.add(user);
                        }
                    }
                }
                frontier = next;
            }
            attributed.or(reached);
            counted.or(attributed);
            slow.add(new SlowInstructions.Slow(instruction, c, latency, recurrence.contains(i), sum(samples, attributed)));
        }
        if (slow.isEmpty()) {
            return Optional.empty();
        }
        long slowSamples = sum(samples, counted);
        if (total > 0 && slowSamples < minimumSlowShare * regionSamples) {
            return Optional.empty();
        }
        slow.sort(Comparator.comparingLong(SlowInstructions.Slow::samples).reversed()
                .thenComparingLong(s -> s.instruction().address()));
        // Unit and dispatch bounds of one iteration, along the path it takes through the branches.
        BitSet path = takenPath(controlFlow, cost, samples, loop);
        path.and(region);
        Map<String, Double> units = new HashMap<>();
        int microOps = 0;
        for (int i = path.nextSetBit(0); i >= 0; i = path.nextSetBit(i + 1)) {
            if (cost[i].isPresent()) {
                microOps += cost[i].get().microOps();
                cost[i].get().pressure().forEach((unit, cycles) -> units.merge(unit, cycles, Double::sum));
            }
        }
        String busiestUnit = "";
        double busiestCycles = 0;
        for (Map.Entry<String, Double> unit : new TreeMap<>(units).entrySet()) {
            if (unit.getValue() > busiestCycles) {
                busiestUnit = unit.getKey();
                busiestCycles = unit.getValue();
            }
        }
        double dispatch = costs.dispatchWidth() == 0 ? 0 : (double) microOps / costs.dispatchWidth();
        return Optional.of(new SlowInstructions(header, regionSamples, slow, slowSamples, recurrenceLatency,
                recurrenceRegister, busiestCycles, busiestUnit, dispatch));
    }

    /**
     * The instructions on the path one iteration of loop {@code loop} takes, from its header
     * to a back-edge or exit, or for {@code -1} the path from the method's entry. Where a
     * block branches, the path continues into the arm (the blocks reachable, without
     * retreating edges, from that successor but from no other) whose mean latency times its
     * samples plus one is highest: samples say which way execution went, but they land
     * imprecisely and may miss a short arm, so an arm without samples can still be taken when
     * it is the more expensive. An empty arm (the successor is where the others join) scores 0.
     */
    static BitSet takenPath(ControlFlowGraph controlFlow, Optional<InstructionCosts.Cost>[] cost, long[] samples,
            int loop) {
        List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
        BitSet allowed = new BitSet();
        int block;
        if (loop >= 0) {
            ControlFlowGraph.Loop l = controlFlow.loops().get(loop);
            allowed.or(l.blocks());
            block = l.header();
        } else {
            allowed.set(0, blocks.size());
            block = controlFlow.entry();
        }
        BitSet path = new BitSet();
        while (true) {
            ControlFlowGraph.BasicBlock current = blocks.get(block);
            path.set(current.start(), current.end());
            List<Integer> next = new ArrayList<>();
            for (int successor : current.successors()) {
                if (allowed.get(successor) && !controlFlow.isRetreating(block, successor) && !next.contains(successor)) {
                    next.add(successor);
                }
            }
            if (next.isEmpty()) {
                return path;
            }
            if (next.size() == 1) {
                block = next.get(0);
                continue;
            }
            List<BitSet> reached = new ArrayList<>();
            for (int successor : next) {
                reached.add(forwardReach(controlFlow, allowed, successor));
            }
            int chosen = next.get(0);
            double best = -1;
            for (int s = 0; s < next.size(); s++) {
                BitSet arm = (BitSet) reached.get(s).clone();
                for (int other = 0; other < next.size(); other++) {
                    if (other != s) {
                        arm.andNot(reached.get(other));
                    }
                }
                long latency = 0;
                long armSamples = 0;
                int instructions = 0;
                for (int b = arm.nextSetBit(0); b >= 0; b = arm.nextSetBit(b + 1)) {
                    for (int i = blocks.get(b).start(); i < blocks.get(b).end(); i++) {
                        latency += latency(cost[i]);
                        armSamples += samples[i];
                        instructions++;
                    }
                }
                double score = instructions == 0 ? 0 : (double) latency / instructions * (armSamples + 1);
                if (score > best) {
                    best = score;
                    chosen = next.get(s);
                }
            }
            block = chosen;
        }
    }

    // The blocks reachable from {@code from} within {@code allowed} without retreating edges.
    private static BitSet forwardReach(ControlFlowGraph controlFlow, BitSet allowed, int from) {
        BitSet reached = new BitSet();
        ArrayDeque<Integer> work = new ArrayDeque<>();
        reached.set(from);
        work.push(from);
        while (!work.isEmpty()) {
            int block = work.pop();
            for (int successor : controlFlow.blocks().get(block).successors()) {
                if (allowed.get(successor) && !reached.get(successor) && !controlFlow.isRetreating(block, successor)) {
                    reached.set(successor);
                    work.push(successor);
                }
            }
        }
        return reached;
    }

    // An instruction's latency, loads included; 1 when it isn't costed.
    private static int latency(Optional<InstructionCosts.Cost> cost) {
        return cost.map(InstructionCosts.Cost::latency).orElse(1);
    }

    // Arithmetic, floating point and SIMD: what the core computes, not memory or control.
    private static boolean isCompute(Instruction instruction, Optional<InstructionCosts.Cost> cost) {
        if (cost.isEmpty() || cost.get().mayStore()) {
            return false;
        }
        return switch (instruction.kind()) {
            case ALU, FLOATING_POINT, SIMD -> true;
            default -> false;
        };
    }

    private int computeLatency(Instruction instruction, InstructionCosts.Cost cost) {
        return cost.mayLoad() ? Math.max(1, cost.latency() - costs.loadLatency()) : cost.latency();
    }

    @SuppressWarnings("unchecked")
    private Optional<InstructionCosts.Cost>[] costs(List<Instruction> code) {
        Optional<InstructionCosts.Cost>[] cost = new Optional[code.size()];
        for (int i = 0; i < code.size(); i++) {
            cost[i] = costs.of(code.get(i));
        }
        return cost;
    }

    private static BitSet instructionsOf(ControlFlowGraph controlFlow, BitSet blocks) {
        BitSet instructions = new BitSet();
        for (int b = blocks.nextSetBit(0); b >= 0; b = blocks.nextSetBit(b + 1)) {
            ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(b);
            instructions.set(block.start(), block.end());
        }
        return instructions;
    }

    private static long sum(long[] samples, BitSet instructions) {
        return instructions.stream().mapToLong(i -> samples[i]).sum();
    }
}
