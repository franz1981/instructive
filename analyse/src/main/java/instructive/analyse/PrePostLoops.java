package instructive.analyse;

import instructive.disassemble.Instruction;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * A vectorised loop with a large share of its samples in the loops C2 wraps around it: the
 * scalar pre-loop, which runs the first iterations before the vector main loop can start,
 * and the post-loops, which finish the elements left over (on JDK 21+ often a vector drain
 * loop, one vector an iteration, then a scalar loop). Where they hold much of the time, the
 * trip counts are short: the main loop runs few iterations per call, and the per-element
 * cost is several times a long array's.
 *
 * @param mainHeader  the address of the vector main loop's first instruction
 * @param mainSamples the samples in the main loop
 * @param preLoops    the loops whose result the main loop takes, run before it
 * @param postLoops   the loops that take the main loop's result, run after it
 */
public record PrePostLoops(long mainHeader, long mainSamples, List<Edge> preLoops, List<Edge> postLoops) {

    /**
     * A pre- or post-loop.
     *
     * @param header       the address of its first instruction
     * @param samples      the samples in it
     * @param vector       whether it has vector instructions (a drain loop)
     * @param instructions its instructions, in address order
     */
    public record Edge(long header, long samples, boolean vector, List<Instruction> instructions) {
        public Edge {
            instructions = List.copyOf(instructions);
        }
    }

    public PrePostLoops {
        preLoops = List.copyOf(preLoops);
        postLoops = List.copyOf(postLoops);
    }

    /** The samples in the pre- and post-loops. */
    public long edgeSamples() {
        return preLoops.stream().mapToLong(Edge::samples).sum() + postLoops.stream().mapToLong(Edge::samples).sum();
    }

    /** The samples in the main loop and its pre- and post-loops. */
    public long totalSamples() {
        return mainSamples + edgeSamples();
    }

    /** The pre- and post-loops' instructions, in address order. */
    public List<Instruction> instructions() {
        List<Instruction> all = new ArrayList<>();
        preLoops.forEach(edge -> all.addAll(edge.instructions()));
        postLoops.forEach(edge -> all.addAll(edge.instructions()));
        all.sort(Comparator.comparingLong(Instruction::address));
        return all;
    }
}
