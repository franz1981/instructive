package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.function.ToLongFunction;

/**
 * Reports vectorised loops with more than {@code maximumEdgeShare} of their samples in their
 * pre- and post-loops ({@link PrePostLoops}).
 *
 * <p>C2 compiles a vectorised counted loop as a scalar pre-loop, the unrolled vector main
 * loop (inside its strip-mined outer loop, which polls for safepoints), and post-loops: on
 * JDK 21+ a vector drain loop, then a scalar loop for the last elements. They are laid out
 * apart, entered through guards on the trip count, so they're tied together through the
 * index they hand on: a pre-loop is an innermost loop (containing no other loop's header)
 * whose value the main loop takes, and a post-loop one that takes the main loop's, following
 * register dependencies through code outside innermost loops (the guards, and the outer
 * loop's instructions). A value handed out of a loop leaves round its back-edge, a carried
 * dependency, so a link counts those too, when the writer is in the other loop.
 *
 * <p>Each vector innermost loop, the hottest first, is a main loop with the loops linked to
 * it not already in another's group. A group needs {@code minimumGroupShare} of the method's
 * samples; it's reported when its pre- and post-loops hold more than {@code
 * maximumEdgeShare} of the group's. Without samples, every group with a pre- or post-loop
 * is reported.
 */
public final class PrePostLoopRule {

    /** The default share of the method's samples a main loop and its pre- and post-loops need. */
    public static final double DEFAULT_MINIMUM_GROUP_SHARE = 0.1;

    /** The default share of the group's samples its pre- and post-loops may hold unreported. */
    public static final double DEFAULT_MAXIMUM_EDGE_SHARE = 0.1;

    private final VectorisationModel vectors;
    private final double minimumGroupShare;
    private final double maximumEdgeShare;

    public PrePostLoopRule(VectorisationModel vectors) {
        this(vectors, DEFAULT_MINIMUM_GROUP_SHARE, DEFAULT_MAXIMUM_EDGE_SHARE);
    }

    public PrePostLoopRule(VectorisationModel vectors, double minimumGroupShare, double maximumEdgeShare) {
        this.vectors = vectors;
        this.minimumGroupShare = minimumGroupShare;
        this.maximumEdgeShare = maximumEdgeShare;
    }

    /** The vectorised loops of {@code instructions}, in address order, with costly pre- and post-loops. */
    public List<PrePostLoops> apply(List<Instruction> instructions, RegisterModel registers,
            ToLongFunction<Instruction> sampleCount) {
        return apply(MethodGraphs.of(instructions, registers), sampleCount);
    }

    /** As {@link #apply(List, RegisterModel, ToLongFunction)}, on graphs shared with other rules. */
    public List<PrePostLoops> apply(MethodGraphs graphs, ToLongFunction<Instruction> sampleCount) {
        ControlFlowGraph controlFlow = graphs.controlFlow();
        List<Instruction> code = controlFlow.instructions();
        List<ControlFlowGraph.Loop> loops = controlFlow.loops();
        long total = 0;
        for (Instruction instruction : code) {
            total += sampleCount.applyAsLong(instruction);
        }
        // The innermost loops: their instructions, samples and whether they're vectorised.
        List<Integer> leaves = new ArrayList<>();
        List<BitSet> bodies = new ArrayList<>();
        BitSet inLeaves = new BitSet();
        for (int loop = 0; loop < loops.size(); loop++) {
            if (!innermost(loops, loop)) {
                continue;
            }
            BitSet body = new BitSet();
            BitSet blocks = loops.get(loop).blocks();
            for (int b = blocks.nextSetBit(0); b >= 0; b = blocks.nextSetBit(b + 1)) {
                body.set(controlFlow.blocks().get(b).start(), controlFlow.blocks().get(b).end());
            }
            leaves.add(loop);
            bodies.add(body);
            inLeaves.or(body);
        }
        int count = leaves.size();
        if (count < 2) {
            return List.of();
        }
        DependencyGraph graph = graphs.dependencies();
        long[] samples = new long[count];
        boolean[] vector = new boolean[count];
        for (int l = 0; l < count; l++) {
            BitSet body = bodies.get(l);
            for (int i = body.nextSetBit(0); i >= 0; i = body.nextSetBit(i + 1)) {
                samples[l] += sampleCount.applyAsLong(code.get(i));
                vector[l] |= vectors.isVector(code.get(i));
            }
        }
        List<Integer> mains = new ArrayList<>();
        for (int l = 0; l < count; l++) {
            if (vector[l]) {
                mains.add(l);
            }
        }
        mains.sort(Comparator.<Integer>comparingLong(l -> -samples[l]).thenComparingInt(l -> bodies.get(l).nextSetBit(0)));
        boolean[] grouped = new boolean[count];
        List<PrePostLoops> found = new ArrayList<>();
        for (int main : mains) {
            if (grouped[main]) {
                continue;
            }
            grouped[main] = true;
            List<PrePostLoops.Edge> pre = new ArrayList<>();
            List<PrePostLoops.Edge> post = new ArrayList<>();
            for (int l = 0; l < count; l++) {
                if (grouped[l]) {
                    continue;
                }
                boolean before = feeds(graph, bodies.get(main), bodies.get(l), inLeaves);
                boolean after = feeds(graph, bodies.get(l), bodies.get(main), inLeaves);
                if (!before && !after) {
                    continue;
                }
                grouped[l] = true;
                // Linked both ways (through an enclosing loop): by layout.
                boolean isPre = before && (!after || bodies.get(l).nextSetBit(0) < bodies.get(main).nextSetBit(0));
                PrePostLoops.Edge edge = new PrePostLoops.Edge(code.get(bodies.get(l).nextSetBit(0)).address(),
                        samples[l], vector[l], bodies.get(l).stream().mapToObj(code::get).toList());
                (isPre ? pre : post).add(edge);
            }
            if (pre.isEmpty() && post.isEmpty()) {
                continue;
            }
            PrePostLoops group = new PrePostLoops(
                    code.get(controlFlow.blocks().get(loops.get(leaves.get(main)).header()).start()).address(),
                    samples[main], pre, post);
            if (total == 0 || group.totalSamples() >= minimumGroupShare * total
                    && group.edgeSamples() > maximumEdgeShare * group.totalSamples()) {
                found.add(group);
            }
        }
        found.sort(Comparator.comparingLong(PrePostLoops::mainHeader));
        return found;
    }

    // Whether an instruction of "user" takes a value written in "writer": directly, carried out
    // of the writer round its back-edge, or through instructions outside innermost loops.
    private static boolean feeds(DependencyGraph graph, BitSet user, BitSet writer, BitSet inLeaves) {
        Deque<Integer> work = new ArrayDeque<>();
        BitSet seen = new BitSet();
        for (int i = user.nextSetBit(0); i >= 0; i = user.nextSetBit(i + 1)) {
            work.push(i);
        }
        while (!work.isEmpty()) {
            int i = work.pop();
            for (int dependency : graph.loopCarriedDependencies(i)) {
                if (writer.get(dependency)) {
                    return true;
                }
            }
            for (int dependency : graph.dependencies(i)) {
                if (writer.get(dependency)) {
                    return true;
                }
                if (!inLeaves.get(dependency) && !seen.get(dependency)) {
                    seen.set(dependency);
                    work.push(dependency);
                }
            }
        }
        return false;
    }

    // No other loop's header is inside it.
    private static boolean innermost(List<ControlFlowGraph.Loop> loops, int loop) {
        for (int other = 0; other < loops.size(); other++) {
            if (loops.get(other).header() != loops.get(loop).header()
                    && loops.get(loop).contains(loops.get(other).header())) {
                return false;
            }
        }
        return true;
    }
}
