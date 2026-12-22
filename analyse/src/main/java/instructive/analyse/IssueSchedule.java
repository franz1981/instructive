package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * When each instruction of a region (one iteration of a loop, or the method from its
 * entry) could start, in whole cycles, on a simple model of a core: what a Gantt chart of
 * the region draws.
 *
 * <p>Each basic block of the region reachable from its entry along forward edges is
 * scheduled once, in a topological order of those edges (retreating edges are back-edges,
 * drawn as arrows to the block they return to), depth first, so the blocks of a branch's
 * arm follow one another. A block starts from the schedule at the end of its hottest
 * predecessor: the one whose way in has most samples, first of equals. So where a branch's
 * arms join, the code after them is drawn once, timed as if the hottest arm had been
 * taken; it doesn't depend on the other arms' producers. Every forward edge between two
 * scheduled blocks is a {@link Link}. An arm whose own blocks (reachable from it but from no
 * sibling) have no samples while a sibling's have some is {@linkplain Arm#greyed()
 * greyed}, its blocks too: the samples say it wasn't taken. The code after a join isn't
 * greyed unless only greyed arms reach it.
 *
 * <p>Instructions dispatch in order, as many a cycle as the core's dispatch width has
 * micro-ops for, and each starts at its dispatch or later: once the registers it reads
 * are ready (its writer's bar has ended) and its kind's throughput allows
 * (instructions of one mnemonic and cost start {@code 1 / rtput} a cycle: three in a cycle at 0.33,
 * one every three cycles at 3, so unrolled copies of an instruction are staggered by its
 * reciprocal throughput). So no bar overlaps the bar of an instruction it reads a register
 * from; a result is ready when its bar ends, so a latency of 0 counts as 1. An instruction
 * that loads and also reads registers other than its address (x86 folds loads into
 * arithmetic: {@code vpmulld zmm0, zmm0, zmmword ptr [...]}) is split: its load, which waits
 * only for the address registers, then its operation, which starts once the load is done and
 * every register it reads is ready, with the rest of its latency. The load can run alongside
 * the producers of the other operands; the operation can't. Registers are renamed, as on any out-of-order core, so only
 * true dependencies wait, and the window is unbounded. A load waits for the last store to its
 * {@linkplain MemoryLocations location} on its way in (store forwarding: ready when the store's
 * bar ends), only for locations matched exactly, so the chart and {@link #inferredIpc()} assume
 * indexed accesses ({@code hist[x]++}) never meet; {@link InferredIpc.Path#repeatedCycles()}
 * is the other extreme. Other memory dependencies aren't modelled, and flags only for a
 * conditional branch, which waits for the instruction that set the
 * flags it tests ({@link BranchModel}). The loop control that closes an iteration (the back-edge's branch
 * and what only it uses: the compare, the induction variable's update) starts once the rest
 * of the iteration has finished, though a core runs it early, so each iteration's chart ends
 * with its branch.
 * Values carried round a loop are taken as ready when the iteration starts. Costs are
 * LLVM's ({@link InstructionCosts}); an instruction without one counts as 1 cycle.
 */
public final class IssueSchedule {
    /**
     * The most taken paths the inferred IPC is a range over: with more, it is the hottest
     * path's alone.
     */
    public static final int MAXIMUM_PATHS = 16;

    /** The most rows a schedule has, whatever the paths. */
    public static final int MAXIMUM_ROWS = 4000;

    private static final double EPSILON = 1e-6;

    /**
     * One instruction on one path.
     *
     * @param instruction the instruction's index in the method
     * @param block       its basic block
     * @param start       the cycle its operation starts in (after its load, if it is split)
     * @param latency     the instruction's latency in the model, load included; 1 if it
     *                    isn't costed
     * @param cycles      the bar's width: its latency, less a split load's, at least 1; its
     *                    result is ready when the bar ends
     * @param loadStart   the cycle a split instruction's load starts in, or -1 if it isn't
     *                    split
     * @param loadCycles  the split load's latency, 0 if it isn't split
     * @param lanes       the 64-bit elements its widest register holds: 1 for scalars, 2 for
     *                    128-bit vectors (xmm, {@code v.4s}), 4 for ymm, 8 for zmm; an SVE
     *                    vector's from the schedule's vector length
     * @param samples     the instruction's samples
     * @param cost        its cost, if the model has one
     * @param greyed      whether it is in an arm the samples say wasn't taken
     * @param exits       blocks outside the region it may branch to
     * @param previous    the row before it on the way in: within its block the row above, for
     *                    a block's first row its hottest predecessor's last; -1 for the first
     * @param dependencies the rows on its way in (through hottest predecessors) that wrote the registers it reads (for a split
     *                     instruction, its operation's) and, for a conditional branch on the
     *                     flags, the row that set them; each once, in no particular order;
     *                     values carried round the loop or from before the region have none
     * @param addressDependencies for a split instruction, the rows that wrote its load's
     *                     address registers; empty otherwise
     */
    public record Row(int instruction, int block, int start, int latency, int cycles, int loadStart, int loadCycles,
            int lanes, long samples, Optional<InstructionCosts.Cost> cost, boolean greyed, List<Integer> exits,
            int previous, List<Integer> dependencies, List<Integer> addressDependencies) {
        public Row {
            exits = List.copyOf(exits);
            dependencies = List.copyOf(dependencies);
            addressDependencies = List.copyOf(addressDependencies);
        }

        /** This row started {@code cycles} later, its load too. */
        Row shifted(int cycles) {
            return new Row(instruction, block, start + cycles, latency, this.cycles, loadStart < 0 ? -1 : loadStart + cycles,
                    loadCycles, lanes, samples, cost, greyed, exits, previous, dependencies, addressDependencies);
        }

        /** The cycle its result is ready in: its bar's end. */
        public int end() {
            return start + cycles;
        }
    }

    /**
     * A run of rows of one basic block on one path: outlined in the chart.
     *
     * @param firstRow the first row, inclusive
     * @param lastRow  the last row, inclusive
     */
    public record BlockSpan(int block, int firstRow, int lastRow) {}

    /**
     * One arm of a branch: its own blocks, reachable from its first block but from no
     * sibling's, which the rows {@code firstRow..lastRow} hold (with any blocks a
     * depth-first order puts between them).
     *
     * @param branch   the index of the branch instruction
     * @param target   the block the arm starts at
     * @param blocks   its own blocks that were scheduled
     * @param firstRow the first row of its blocks, inclusive
     * @param lastRow  the last row of its blocks, inclusive
     * @param samples  the samples on the arm's own instructions, not on code shared with its
     *                 siblings
     * @param greyed   whether it has none while a sibling has some, or is inside an arm
     *                 that is greyed
     * @param depth    how many arms contain it
     */
    public record Arm(int branch, int target, List<Integer> blocks, int firstRow, int lastRow, long samples,
            boolean greyed, int depth) {
        public Arm {
            blocks = List.copyOf(blocks);
        }
    }

    /**
     * Control flow from one scheduled block to another along a forward edge: drawn as a
     * bold arrow.
     *
     * @param fromRow the last row of the block it leaves
     * @param toRow   the first row of the block it enters
     */
    public record Link(int fromRow, int toRow) {}

    /**
     * A branch back to an earlier row of the same path: a loop's back-edge.
     *
     * @param fromRow the branch's row
     * @param toRow   the first row of the block it returns to
     */
    public record BackEdge(int fromRow, int toRow) {}

    private final ControlFlowGraph controlFlow;
    private final RegisterModel registers;
    private final BranchModel branches;
    private final InstructionCosts costs;
    private final long[] samples;
    private final BitSet region;
    private final int entry;
    private final int loop;
    private final List<Row> rows = new ArrayList<>();
    private final List<BlockSpan> spans = new ArrayList<>();
    private final List<Arm> arms = new ArrayList<>();
    private final List<BackEdge> backEdges = new ArrayList<>();
    private final List<Link> links = new ArrayList<>();
    private final Map<Integer, Integer> firstRows = new HashMap<>();
    private final Map<Integer, Integer> lastRows = new HashMap<>();
    private boolean[] greyedBlocks = new boolean[0];
    private final Optional<InstructionCosts.Cost>[] cost;
    // What scheduling needs of each instruction, decoded from its text on first use and
    // shared with the scratch schedules steadyCycles reschedules paths in, many times over.
    private final Decoded[] decoded;
    private final long[] paths;
    private final int sveVectorBytes;
    // The memory locations loads wait for stores to, and whether indexed ones are included.
    private final MemoryLocations memory;
    private final boolean indexed;
    private boolean truncated;

    @SuppressWarnings("unchecked")
    private IssueSchedule(ControlFlowGraph controlFlow, RegisterModel registers, BranchModel branches,
            InstructionCosts costs, long[] samples, BitSet region, int entry, int loop, int sveVectorBytes,
            MemoryLocations memory, boolean indexed) {
        this.controlFlow = controlFlow;
        this.memory = memory;
        this.indexed = indexed;
        this.sveVectorBytes = sveVectorBytes;
        this.loop = loop;
        this.registers = registers;
        this.branches = branches;
        this.costs = costs;
        this.samples = samples;
        this.region = region;
        this.entry = entry;
        List<Instruction> code = controlFlow.instructions();
        cost = new Optional[code.size()];
        for (int i = 0; i < code.size(); i++) {
            cost[i] = costs.of(code.get(i));
        }
        decoded = new Decoded[code.size()];
        paths = countPaths();
    }

    // A schedule of the same code to reschedule rows in, sharing what was computed per
    // instruction: costs, decoded operands and path counts.
    private IssueSchedule(IssueSchedule original, boolean indexed) {
        this.controlFlow = original.controlFlow;
        this.memory = original.memory;
        this.indexed = indexed;
        this.sveVectorBytes = original.sveVectorBytes;
        this.loop = original.loop;
        this.registers = original.registers;
        this.branches = original.branches;
        this.costs = original.costs;
        this.samples = original.samples;
        this.region = original.region;
        this.entry = original.entry;
        this.cost = original.cost;
        this.decoded = original.decoded;
        this.paths = original.paths;
    }

    /**
     * An instruction's registers as scheduling uses them: its usage; the load's inputs (its
     * address registers and any predicate or mask it reads), empty unless it may load; whether
     * it is split into a load and an operation; its lanes; its throughput kind.
     */
    private record Decoded(RegisterUsage usage, Set<String> loadInputs, boolean split, int lanes, String kind) {
    }

    private Decoded decoded(int index) {
        Decoded d = decoded[index];
        if (d == null) {
            Instruction instruction = controlFlow.instructions().get(index);
            Optional<InstructionCosts.Cost> c = cost[index];
            int latency = c.map(InstructionCosts.Cost::latency).orElse(1);
            double reciprocal = c.map(InstructionCosts.Cost::reciprocalThroughput).orElse(1.0);
            RegisterUsage usage = registers.usage(instruction);
            Set<String> loadInputs = Set.of();
            boolean split = false;
            if (usage.known() && c.map(InstructionCosts.Cost::mayLoad).orElse(false)) {
                // The load's inputs: its address registers and any predicate or mask (SVE's
                // p, AVX-512's k), which selects the lanes it loads. A predicated ld1d is one
                // load, not a load and an operation.
                Set<String> addresses = new LinkedHashSet<>(registers.addresses(instruction));
                if (!addresses.isEmpty()) {
                    usage.reads().stream().filter(IssueSchedule::isPredicate).forEach(addresses::add);
                }
                loadInputs = Collections.unmodifiableSet(addresses);
                split = latency > 1 && !addresses.isEmpty()
                        && usage.reads().stream().anyMatch(read -> !addresses.contains(read));
            }
            // Forms of one mnemonic can cost differently (add with a shift): a kind is both.
            d = new Decoded(usage, loadInputs, split, lanes(instruction, sveVectorBytes),
                    instruction.mnemonic() + "/" + reciprocal);
            decoded[index] = d;
        }
        return d;
    }

    /**
     * SVE's vector length when none is given, in bytes: its minimum, 128 bits, which is also
     * every Neoverse N2's and V2's.
     */
    public static final int DEFAULT_SVE_VECTOR_BYTES = 16;

    /** One iteration of loop {@code loop} (an index in {@link ControlFlowGraph#loops()}). */
    public static IssueSchedule ofLoop(ControlFlowGraph controlFlow, int loop, RegisterModel registers,
            BranchModel branches, InstructionCosts costs, long[] samples) {
        return ofLoop(controlFlow, loop, registers, branches, costs, samples, DEFAULT_SVE_VECTOR_BYTES);
    }

    /**
     * One iteration of loop {@code loop}, SVE vectors {@code sveVectorBytes} long (which the
     * code doesn't encode: see {@code SveVectorLength}).
     */
    public static IssueSchedule ofLoop(ControlFlowGraph controlFlow, int loop, RegisterModel registers,
            BranchModel branches, InstructionCosts costs, long[] samples, int sveVectorBytes) {
        ControlFlowGraph.Loop l = controlFlow.loops().get(loop);
        return build(controlFlow, registers, branches, costs, samples, l.blocks(), l.header(), loop, sveVectorBytes);
    }

    /** The method from its entry: loops are walked once, their back-edges drawn as arrows. */
    public static IssueSchedule ofMethod(ControlFlowGraph controlFlow, RegisterModel registers, BranchModel branches,
            InstructionCosts costs, long[] samples) {
        return ofMethod(controlFlow, registers, branches, costs, samples, DEFAULT_SVE_VECTOR_BYTES);
    }

    /** The method from its entry, SVE vectors {@code sveVectorBytes} long. */
    public static IssueSchedule ofMethod(ControlFlowGraph controlFlow, RegisterModel registers, BranchModel branches,
            InstructionCosts costs, long[] samples, int sveVectorBytes) {
        BitSet all = new BitSet();
        all.set(0, controlFlow.blocks().size());
        return build(controlFlow, registers, branches, costs, samples, all, controlFlow.entry(), -1, sveVectorBytes);
    }

    /**
     * What {@code gantt} draws by default: one iteration of the {@linkplain #hottestLoop
     * hottest innermost loop}, or the method from its entry if no loop has samples.
     */
    public static IssueSchedule ofHottestRegion(ControlFlowGraph controlFlow, RegisterModel registers,
            BranchModel branches, InstructionCosts costs, long[] samples) {
        return ofHottestRegion(controlFlow, registers, branches, costs, samples, DEFAULT_SVE_VECTOR_BYTES);
    }

    /** The hottest region, SVE vectors {@code sveVectorBytes} long. */
    public static IssueSchedule ofHottestRegion(ControlFlowGraph controlFlow, RegisterModel registers,
            BranchModel branches, InstructionCosts costs, long[] samples, int sveVectorBytes) {
        return ofHottestRegion(controlFlow, registers, branches, costs, samples, sveVectorBytes,
                MemoryLocations.of(controlFlow, registers));
    }

    /** The hottest region of graphs shared with the rules, SVE vectors 128 bits long. */
    public static IssueSchedule ofHottestRegion(MethodGraphs graphs, BranchModel branches, InstructionCosts costs,
            long[] samples) {
        return ofHottestRegion(graphs.controlFlow(), graphs.registers(), branches, costs, samples,
                DEFAULT_SVE_VECTOR_BYTES, graphs.memoryLocations());
    }

    private static IssueSchedule ofHottestRegion(ControlFlowGraph controlFlow, RegisterModel registers,
            BranchModel branches, InstructionCosts costs, long[] samples, int sveVectorBytes, MemoryLocations memory) {
        int loop = hottestLoop(controlFlow, samples);
        BitSet region;
        int entry;
        if (loop >= 0) {
            ControlFlowGraph.Loop l = controlFlow.loops().get(loop);
            region = l.blocks();
            entry = l.header();
        } else {
            region = new BitSet();
            region.set(0, controlFlow.blocks().size());
            entry = controlFlow.entry();
        }
        return build(controlFlow, registers, branches, costs, samples, region, entry, loop, sveVectorBytes, memory);
    }

    /**
     * The index of the innermost loop with most samples, or -1 if no loop has any.
     */
    public static int hottestLoop(ControlFlowGraph controlFlow, long[] samples) {
        int best = -1;
        long bestSamples = 0;
        for (int loop = 0; loop < controlFlow.loops().size(); loop++) {
            ControlFlowGraph.Loop l = controlFlow.loops().get(loop);
            boolean innermost = true;
            for (int b = l.blocks().nextSetBit(0); b >= 0 && innermost; b = l.blocks().nextSetBit(b + 1)) {
                innermost = controlFlow.innermostLoop(b) == loop || controlFlow.innermostLoop(b) < 0;
            }
            long total = 0;
            for (int b = l.blocks().nextSetBit(0); b >= 0; b = l.blocks().nextSetBit(b + 1)) {
                ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(b);
                for (int i = block.start(); i < block.end(); i++) {
                    total += samples[i];
                }
            }
            if (innermost && total > bestSamples) {
                best = loop;
                bestSamples = total;
            }
        }
        return best;
    }

    private static IssueSchedule build(ControlFlowGraph controlFlow, RegisterModel registers, BranchModel branches,
            InstructionCosts costs, long[] samples, BitSet region, int entry, int loop, int sveVectorBytes) {
        return build(controlFlow, registers, branches, costs, samples, region, entry, loop, sveVectorBytes,
                MemoryLocations.of(controlFlow, registers));
    }

    private static IssueSchedule build(ControlFlowGraph controlFlow, RegisterModel registers, BranchModel branches,
            InstructionCosts costs, long[] samples, BitSet region, int entry, int loop, int sveVectorBytes,
            MemoryLocations memory) {
        if (sveVectorBytes < 16 || sveVectorBytes > 256 || Integer.bitCount(sveVectorBytes) != 1) {
            throw new IllegalArgumentException("SVE vectors are 16 to 256 bytes, a power of two: " + sveVectorBytes);
        }
        IssueSchedule schedule = new IssueSchedule(controlFlow, registers, branches, costs, samples, region, entry,
                loop, sveVectorBytes, memory, false);
        if (!controlFlow.blocks().isEmpty()) {
            schedule.scheduleBlocks();
            for (BackEdge edge : schedule.backEdges) {
                schedule.closeIteration(edge);
            }
        }
        return schedule;
    }

    /**
     * Moves the loop control of the iteration a back-edge closes after the rest of it: the
     * branch, and the instructions of its block whose only uses in the iteration are the
     * branch's control (the compare, the induction variable's update), start once every other
     * instruction from the loop's first row has finished. Out of order they would run as soon
     * as they dispatch, but the branch is what ends the iteration.
     */
    private void closeIteration(BackEdge edge) {
        List<Integer> path = new ArrayList<>();
        for (int r = edge.fromRow(); r >= 0; r = rows.get(r).previous()) {
            path.add(0, r);
            if (r == edge.toRow()) {
                break;
            }
        }
        if (path.isEmpty() || path.get(0) != edge.toRow()) {
            return;
        }
        int latchBlock = rows.get(edge.fromRow()).block();
        Set<Integer> latch = new LinkedHashSet<>();
        for (int i = path.size() - 1; i >= 0 && rows.get(path.get(i)).block() == latchBlock; i--) {
            latch.add(path.get(i));
        }
        Set<Integer> control = new LinkedHashSet<>();
        control.add(edge.fromRow());
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int candidate : latch) {
                if (control.contains(candidate)) {
                    continue;
                }
                boolean used = false;
                boolean onlyByControl = true;
                for (int r : path) {
                    Row row = rows.get(r);
                    if (row.dependencies().contains(candidate) || row.addressDependencies().contains(candidate)) {
                        used = true;
                        onlyByControl &= control.contains(r);
                    }
                }
                if (used && onlyByControl) {
                    control.add(candidate);
                    changed = true;
                }
            }
        }
        int bodyEnd = 0;
        for (int r : path) {
            if (!control.contains(r)) {
                bodyEnd = Math.max(bodyEnd, rows.get(r).end());
            }
        }
        for (int r : path) {
            if (!control.contains(r)) {
                continue;
            }
            Row row = rows.get(r);
            int start = Math.max(row.start(), bodyEnd);
            for (int producer : row.dependencies()) {
                start = Math.max(start, rows.get(producer).end());
            }
            while (!throughputAllows(path, r, start)) {
                start++;
            }
            int shift = start - row.start();
            rows.set(r, row.shifted(shift));
        }
    }

    // Whether row r can start at `start` beside the other rows of its kind on the path.
    private boolean throughputAllows(List<Integer> path, int r, int start) {
        Row row = rows.get(r);
        double reciprocal = row.cost().map(InstructionCosts.Cost::reciprocalThroughput).orElse(1.0);
        String kind = controlFlow.instructions().get(row.instruction()).mnemonic() + "/" + reciprocal;
        double share = Math.min(1, reciprocal);
        int span = Math.max(1, (int) Math.ceil(reciprocal - EPSILON));
        Map<Integer, Double> used = new HashMap<>();
        for (int other : path) {
            Row o = rows.get(other);
            if (other != r && (controlFlow.instructions().get(o.instruction()).mnemonic() + "/"
                    + o.cost().map(InstructionCosts.Cost::reciprocalThroughput).orElse(1.0)).equals(kind)) {
                for (int c = o.start(); c < o.start() + span; c++) {
                    used.merge(c, share, Double::sum);
                }
            }
        }
        return fits(used, start, span, share);
    }

    // The scheduling state at the end of a block, copied by each block it leads to.
    private static final class State {
        final Map<String, Integer> ready = new HashMap<>();
        // The row on this path that last wrote each register, and the condition flags.
        final Map<String, Integer> writer = new HashMap<>();
        int flagWriter = -1;
        // Per kind of instruction, the share of each cycle its starts have used.
        final Map<String, Map<Integer, Double>> used = new HashMap<>();
        int lastRow = -1;
        int dispatchCycle;
        int dispatched;

        State copy() {
            State copy = new State();
            copy.ready.putAll(ready);
            copy.writer.putAll(writer);
            copy.flagWriter = flagWriter;
            used.forEach((kind, cycles) -> copy.used.put(kind, new HashMap<>(cycles)));
            copy.lastRow = lastRow;
            copy.dispatchCycle = dispatchCycle;
            copy.dispatched = dispatched;
            return copy;
        }
    }

    // The region's forward successors of a block, by index.
    private List<Integer> forwardSuccessors(int block) {
        List<Integer> next = new ArrayList<>();
        for (int successor : controlFlow.blocks().get(block).successors()) {
            if (region.get(successor) && !controlFlow.isRetreating(block, successor) && !next.contains(successor)) {
                next.add(successor);
            }
        }
        next.sort(Integer::compare);
        return next;
    }

    private long blockSamples(int block) {
        ControlFlowGraph.BasicBlock b = controlFlow.blocks().get(block);
        long total = 0;
        for (int i = b.start(); i < b.end(); i++) {
            total += samples[i];
        }
        return total;
    }

    // Schedules each block reachable from the entry once, in a depth-first topological order
    // of the forward edges, each from its hottest predecessor's state; then the arms and links.
    private void scheduleBlocks() {
        int count = controlFlow.blocks().size();
        BitSet reachable = forwardReach(entry);
        greyedBlocks = greyedBlocks(reachable);
        int[] waiting = new int[count];
        List<List<Integer>> predecessors = new ArrayList<>();
        for (int b = 0; b < count; b++) {
            predecessors.add(new ArrayList<>());
        }
        for (int b = reachable.nextSetBit(0); b >= 0; b = reachable.nextSetBit(b + 1)) {
            for (int successor : forwardSuccessors(b)) {
                waiting[successor]++;
                predecessors.get(successor).add(b);
            }
        }
        Map<Integer, State> ends = new HashMap<>();
        long[] heat = new long[count];
        ArrayDeque<Integer> ready = new ArrayDeque<>();
        ready.push(entry);
        int segment = 0;
        while (!ready.isEmpty()) {
            if (rows.size() >= MAXIMUM_ROWS) {
                truncated = true;
                break;
            }
            // Depth first, except that a spliced stub's copy is finished before going on
            // from its return, so each copy's rows are together (its other paths, such as
            // a deoptimisation that never returns, aren't left until after the caller).
            int block = ready.peek();
            if (segment > 0) {
                for (int candidate : ready) {
                    if (controlFlow.segment(candidate) == segment) {
                        block = candidate;
                        break;
                    }
                }
            }
            ready.removeFirstOccurrence(block);
            segment = controlFlow.segment(block);
            // The hottest way in: most samples, then not greyed, then the first.
            int from = -1;
            for (int predecessor : predecessors.get(block)) {
                if (from < 0 || heat[predecessor] > heat[from]
                        || heat[predecessor] == heat[from] && greyedBlocks[from] && !greyedBlocks[predecessor]) {
                    from = predecessor;
                }
            }
            State state = from < 0 ? new State() : ends.get(from).copy();
            heat[block] = (from < 0 ? 0 : heat[from]) + blockSamples(block);
            ControlFlowGraph.BasicBlock current = controlFlow.blocks().get(block);
            List<Integer> exits = new ArrayList<>();
            for (int successor : current.successors()) {
                if (!region.get(successor) && !exits.contains(successor)) {
                    exits.add(successor);
                }
            }
            int first = rows.size();
            for (int i = current.start(); i < current.end(); i++) {
                schedule(i, block, state, greyedBlocks[block], i == current.end() - 1 ? exits : List.of());
            }
            int last = rows.size() - 1;
            firstRows.put(block, first);
            lastRows.put(block, last);
            spans.add(new BlockSpan(block, first, last));
            for (int successor : current.successors()) {
                if (region.get(successor) && controlFlow.isRetreating(block, successor)
                        && firstRows.containsKey(successor)) {
                    backEdges.add(new BackEdge(last, firstRows.get(successor)));
                }
            }
            ends.put(block, state);
            List<Integer> next = forwardSuccessors(block);
            for (int s = next.size() - 1; s >= 0; s--) {
                if (--waiting[next.get(s)] == 0) {
                    ready.push(next.get(s));
                }
            }
        }
        for (int block : firstRows.keySet()) {
            for (int successor : forwardSuccessors(block)) {
                if (firstRows.containsKey(successor)) {
                    links.add(new Link(lastRows.get(block), firstRows.get(successor)));
                }
            }
        }
        links.sort(Comparator.comparingInt(Link::fromRow).thenComparingInt(Link::toRow));
        buildArms(reachable);
    }

    // Each arm's own blocks: reachable from it along forward edges, from no sibling.
    private List<BitSet> ownBlocks(List<Integer> next) {
        List<BitSet> reached = new ArrayList<>();
        for (int successor : next) {
            reached.add(forwardReach(successor));
        }
        List<BitSet> own = new ArrayList<>();
        for (int s = 0; s < next.size(); s++) {
            BitSet mine = (BitSet) reached.get(s).clone();
            for (int other = 0; other < next.size(); other++) {
                if (other != s) {
                    mine.andNot(reached.get(other));
                }
            }
            own.add(mine);
        }
        return own;
    }

    private long samplesOf(BitSet blocks) {
        long total = 0;
        for (int b = blocks.nextSetBit(0); b >= 0; b = blocks.nextSetBit(b + 1)) {
            total += blockSamples(b);
        }
        return total;
    }

    // The blocks of arms without samples whose siblings were taken: a sibling has samples
    // on its own blocks, or goes straight to where the arms join (no blocks of its own) and
    // the code from there has samples. That is how C2 lays out a rare path, such as the
    // nmethod entry barrier's call into StubRoutines' method_entry_barrier, which branches
    // back to the method's body: without the second case it was charted as if taken.
    private boolean[] greyedBlocks(BitSet reachable) {
        boolean[] greyed = new boolean[controlFlow.blocks().size()];
        for (int fork = reachable.nextSetBit(0); fork >= 0; fork = reachable.nextSetBit(fork + 1)) {
            List<Integer> next = forwardSuccessors(fork);
            if (next.size() < 2) {
                continue;
            }
            List<BitSet> own = ownBlocks(next);
            boolean[] taken = new boolean[next.size()];
            for (int s = 0; s < next.size(); s++) {
                taken[s] = own.get(s).isEmpty() ? samplesOf(forwardReach(next.get(s))) > 0 : samplesOf(own.get(s)) > 0;
            }
            for (int s = 0; s < next.size(); s++) {
                boolean siblingTaken = false;
                for (int other = 0; other < next.size(); other++) {
                    siblingTaken |= other != s && taken[other];
                }
                if (siblingTaken && !own.get(s).isEmpty() && samplesOf(own.get(s)) == 0) {
                    own.get(s).stream().forEach(b -> greyed[b] = true);
                }
            }
        }
        return greyed;
    }

    private void buildArms(BitSet reachable) {
        List<Arm> found = new ArrayList<>();
        for (int fork = reachable.nextSetBit(0); fork >= 0; fork = reachable.nextSetBit(fork + 1)) {
            List<Integer> next = forwardSuccessors(fork);
            if (next.size() < 2 || !firstRows.containsKey(fork)) {
                continue;
            }
            List<BitSet> own = ownBlocks(next);
            for (int s = 0; s < next.size(); s++) {
                List<Integer> blocks = new ArrayList<>();
                int firstRow = Integer.MAX_VALUE;
                int lastRow = -1;
                for (int b = own.get(s).nextSetBit(0); b >= 0; b = own.get(s).nextSetBit(b + 1)) {
                    if (firstRows.containsKey(b)) {
                        blocks.add(b);
                        firstRow = Math.min(firstRow, firstRows.get(b));
                        lastRow = Math.max(lastRow, lastRows.get(b));
                    }
                }
                if (blocks.isEmpty()) {
                    continue;
                }
                found.add(new Arm(controlFlow.blocks().get(fork).end() - 1, next.get(s), blocks, firstRow, lastRow,
                        samplesOf(own.get(s)), greyedBlocks[next.get(s)], 0));
            }
        }
        // Depth: the arms whose own blocks contain this arm's first block.
        List<BitSet> blocksOf = new ArrayList<>();
        for (Arm arm : found) {
            BitSet blocks = new BitSet();
            arm.blocks().forEach(blocks::set);
            blocksOf.add(blocks);
        }
        for (Arm arm : found) {
            int depth = 0;
            for (int o = 0; o < found.size(); o++) {
                if (found.get(o) != arm && blocksOf.get(o).get(arm.target())) {
                    depth++;
                }
            }
            arms.add(new Arm(arm.branch(), arm.target(), arm.blocks(), arm.firstRow(), arm.lastRow(), arm.samples(),
                    arm.greyed(), depth));
        }
        arms.sort(Comparator.comparingInt(Arm::depth).reversed().thenComparingInt(Arm::firstRow));
    }

    private void schedule(int index, int block, State state, boolean greyed, List<Integer> exits) {
        Instruction instruction = controlFlow.instructions().get(index);
        Optional<InstructionCosts.Cost> c = cost[index];
        int latency = c.map(InstructionCosts.Cost::latency).orElse(1);
        double reciprocal = c.map(InstructionCosts.Cost::reciprocalThroughput).orElse(1.0);
        int microOps = Math.max(1, c.map(InstructionCosts.Cost::microOps).orElse(1));
        Decoded decoded = decoded(index);
        RegisterUsage usage = decoded.usage();
        // Dispatch, in order, at most the dispatch width's micro-ops a cycle.
        int width = Math.max(1, costs.dispatchWidth());
        if (state.dispatched > 0 && state.dispatched + microOps > width) {
            state.dispatchCycle++;
            state.dispatched = 0;
        }
        state.dispatched += microOps;
        int start = state.dispatchCycle;
        int loadStart = -1;
        int loadCycles = 0;
        LinkedHashSet<Integer> dependencies = new LinkedHashSet<>();
        LinkedHashSet<Integer> addressDependencies = new LinkedHashSet<>();
        if (usage.known()) {
            Set<String> addresses = decoded.loadInputs();
            boolean split = decoded.split();
            // A load of a location stored earlier waits for the store: forwarded from it.
            String[] loaded = memory.loads(index, indexed);
            if (split) {
                // The load waits for its address; the operation for the load and the rest.
                loadStart = start;
                for (String read : addresses) {
                    loadStart = Math.max(loadStart, state.ready.getOrDefault(read, 0));
                }
                for (String location : loaded) {
                    loadStart = Math.max(loadStart, state.ready.getOrDefault(location, 0));
                    Integer writer = state.writer.get(location);
                    if (writer != null) {
                        addressDependencies.add(writer);
                    }
                }
                loadCycles = Math.min(costs.loadLatency(), latency - 1);
                start = loadStart + loadCycles;
            } else {
                for (String location : loaded) {
                    start = Math.max(start, state.ready.getOrDefault(location, 0));
                    Integer writer = state.writer.get(location);
                    if (writer != null) {
                        dependencies.add(writer);
                    }
                }
            }
            for (String read : usage.reads()) {
                start = Math.max(start, state.ready.getOrDefault(read, 0));
                Integer writer = state.writer.get(read);
                if (writer != null) {
                    (split && addresses.contains(read) ? addressDependencies : dependencies).add(writer);
                }
            }
        } else {
            for (int ready : state.ready.values()) {
                start = Math.max(start, ready);
            }
        }
        // A conditional branch on the flags waits for the instruction that set them.
        if (instruction.kind() == InstructionKind.CONDITIONAL_BRANCH && !branches.testsRegister(instruction)
                && state.flagWriter >= 0) {
            dependencies.add(state.flagWriter);
            start = Math.max(start, rows.get(state.flagWriter).end());
        }
        // Throughput: an instruction takes rtput of a cycle (at most 1 per cycle), for
        // ceil(rtput) cycles.
        // Forms of one mnemonic can cost differently (add with a shift): a kind is both.
        Map<Integer, Double> used = state.used.computeIfAbsent(decoded.kind(), kind -> new HashMap<>());
        double share = Math.min(1, reciprocal);
        int span = Math.max(1, (int) Math.ceil(reciprocal - EPSILON));
        while (!fits(used, start, span, share)) {
            start++;
        }
        for (int cycle = start; cycle < start + span; cycle++) {
            used.merge(cycle, share, Double::sum);
        }
        int cycles = Math.max(1, latency - loadCycles);
        for (String write : usage.writes()) {
            state.ready.put(write, start + cycles);
        }
        if (memory.changesFrame(index) || !usage.known()) {
            state.ready.keySet().removeIf(MemoryLocations::outsideSlot);
            state.writer.keySet().removeIf(MemoryLocations::outsideSlot);
        }
        String[] stored = memory.stores(index, indexed);
        for (String location : stored) {
            state.ready.put(location, start + cycles);
        }
        rows.add(new Row(index, block, start, latency, cycles, loadStart, loadCycles, decoded.lanes(),
                samples[index], c, greyed, exits, state.lastRow, List.copyOf(dependencies),
                List.copyOf(addressDependencies)));
        state.lastRow = rows.size() - 1;
        for (String write : usage.writes()) {
            state.writer.put(write, state.lastRow);
        }
        for (String location : stored) {
            state.writer.put(location, state.lastRow);
        }
        if (branches.setsFlags(instruction)) {
            state.flagWriter = state.lastRow;
        }
    }

    private static final Pattern PREDICATE = Pattern.compile("[pk]\\d+");

    private static boolean isPredicate(String register) {
        return PREDICATE.matcher(register).matches();
    }

    private static boolean fits(Map<Integer, Double> used, int start, int span, double share) {
        for (int c = start; c < start + span; c++) {
            if (used.getOrDefault(c, 0.0) + share > 1 + EPSILON) {
                return false;
            }
        }
        return true;
    }

    private static final Pattern AARCH64_FULL_VECTOR = Pattern.compile("\\bv\\d+\\.(16b|8h|4s|2d)\\b|\\bq\\d+\\b");
    private static final Pattern SVE = Pattern.compile("\\bz\\d+\\b|\\bz\\d+\\.[bhsdq]\\b");

    /**
     * The 64-bit elements an instruction's widest register holds, SVE vectors taken as 128
     * bits: see {@link #lanes(Instruction, int)}.
     */
    public static int lanes(Instruction instruction) {
        return lanes(instruction, DEFAULT_SVE_VECTOR_BYTES);
    }

    /**
     * The 64-bit elements an instruction's widest register holds: 8 for zmm, 4 for ymm, 2
     * for xmm and 128-bit AArch64 vectors, {@code sveVectorBytes / 8} for SVE's {@code z}
     * registers, 1 for everything scalar, including scalar SSE ({@code addsd xmm0, xmm1}).
     */
    public static int lanes(Instruction instruction, int sveVectorBytes) {
        String operands = instruction.operands().toLowerCase(Locale.ROOT);
        String mnemonic = instruction.mnemonic().toLowerCase(Locale.ROOT);
        if (operands.contains("zmm")) {
            return 8;
        }
        if (operands.contains("ymm")) {
            return 4;
        }
        if (operands.contains("xmm")) {
            boolean scalar = mnemonic.endsWith("ss") || mnemonic.endsWith("sd") || mnemonic.equals("movq")
                    || mnemonic.equals("movd") || mnemonic.equals("vmovq") || mnemonic.equals("vmovd")
                    || mnemonic.startsWith("cvtsi2") || mnemonic.startsWith("vcvtsi2")
                    || mnemonic.startsWith("cvtts") || mnemonic.startsWith("cvts");
            return scalar && !operands.contains("xmmword") ? 1 : 2;
        }
        if (SVE.matcher(operands).find()) {
            return sveVectorBytes / 8;
        }
        if (AARCH64_FULL_VECTOR.matcher(operands).find()) {
            return 2;
        }
        return 1;
    }

    // Paths from each block to the region's end, along forward edges, saturating.
    private long[] countPaths() {
        int[] order = controlFlow.reversePostorder();
        long[] count = new long[controlFlow.blocks().size()];
        for (int i = order.length - 1; i >= 0; i--) {
            int block = order[i];
            if (!region.get(block)) {
                continue;
            }
            long total = 0;
            for (int successor : controlFlow.blocks().get(block).successors()) {
                if (region.get(successor) && !controlFlow.isRetreating(block, successor)) {
                    total = saturatingAdd(total, count[successor]);
                }
            }
            count[block] = Math.max(1, total);
        }
        return count;
    }

    private static long saturatingAdd(long a, long b) {
        long sum = a + b;
        return sum < 0 ? Long.MAX_VALUE : sum;
    }

    private BitSet forwardReach(int from) {
        BitSet reached = new BitSet();
        ArrayDeque<Integer> work = new ArrayDeque<>();
        reached.set(from);
        work.push(from);
        while (!work.isEmpty()) {
            int block = work.pop();
            for (int successor : controlFlow.blocks().get(block).successors()) {
                if (region.get(successor) && !reached.get(successor) && !controlFlow.isRetreating(block, successor)) {
                    reached.set(successor);
                    work.push(successor);
                }
            }
        }
        return reached;
    }

    public ControlFlowGraph controlFlow() {
        return controlFlow;
    }

    /** The block the region starts at: the loop's header, or the method's entry. */
    public int entry() {
        return entry;
    }

    /** The loop the region is one iteration of (an index in {@link ControlFlowGraph#loops()}), or -1 for the method. */
    public int loop() {
        return loop;
    }

    /**
     * The width of the chart of these rows, in cycles: the latest cycle a bar ends in, at
     * least 1.
     */
    public static int width(List<Row> rows) {
        int cycles = 1;
        for (Row row : rows) {
            cycles = Math.max(cycles, row.end());
        }
        return cycles;
    }

    /**
     * The paths through the scheduled blocks, from the entry to a block with no scheduled
     * forward successor, each as its rows; at most {@code limit} of them.
     */
    public List<List<Integer>> pathRows(int limit) {
        List<List<Integer>> paths = new ArrayList<>();
        if (!firstRows.containsKey(entry)) {
            return paths;
        }
        enumerate(entry, new ArrayList<>(), block -> true, block -> scheduledSuccessors(block).isEmpty(), paths, limit);
        return paths;
    }

    private List<Integer> scheduledSuccessors(int block) {
        List<Integer> next = new ArrayList<>();
        for (int successor : forwardSuccessors(block)) {
            if (firstRows.containsKey(successor)) {
                next.add(successor);
            }
        }
        return next;
    }

    // Depth-first: every path from `block` through blocks `allowed` accepts to one `isEnd` accepts.
    private void enumerate(int block, List<Integer> blocks, java.util.function.IntPredicate allowed,
            java.util.function.IntPredicate isEnd, List<List<Integer>> paths, int limit) {
        if (paths.size() >= limit) {
            return;
        }
        blocks.add(block);
        if (isEnd.test(block)) {
            paths.add(rowsOf(blocks));
        } else {
            for (int successor : scheduledSuccessors(block)) {
                if (allowed.test(successor)) {
                    enumerate(successor, blocks, allowed, isEnd, paths, limit);
                }
            }
        }
        blocks.remove(blocks.size() - 1);
    }

    private List<Integer> rowsOf(List<Integer> blocks) {
        List<Integer> path = new ArrayList<>();
        for (int b : blocks) {
            for (int r = firstRows.get(b); r <= lastRows.get(b); r++) {
                path.add(r);
            }
        }
        return path;
    }

    // Whether a block ends an iteration: it branches back to the region's entry.
    private boolean isLatch(int block) {
        int last = lastRows.get(block);
        for (BackEdge edge : backEdges) {
            if (edge.fromRow() == last && edge.toRow() == firstRows.get(entry)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The instructions per cycle the schedule infers, for each path the samples say is taken:
     * a path's instructions over the cycles it takes in a steady state ({@link
     * #steadyCycles}), iterations overlapped and control flow latency hidden, unlike the
     * chart, which draws one iteration on its own. A path is a walk through the scheduled
     * blocks from the entry: blocks of {@linkplain Row#greyed() greyed} arms (no samples,
     * while a sibling has some) aren't taken. In a loop, a path ends at a block branching
     * back to the loop's first block, if any taken path does; else at a block with no
     * successor. With more than {@link #MAXIMUM_PATHS} taken paths, the range is the hottest
     * path's alone. Empty if there are no rows.
     */
    public Optional<InferredIpc> inferredIpc() {
        if (rows.isEmpty() || !firstRows.containsKey(entry)) {
            return Optional.empty();
        }
        java.util.function.IntPredicate taken = block -> !greyedBlocks[block];
        java.util.function.IntPredicate latch = this::isLatch;
        java.util.function.IntPredicate sink = block -> scheduledSuccessors(block).stream().noneMatch(taken::test);
        java.util.function.IntPredicate isEnd = loop >= 0 && count(taken, latch) > 0 ? latch : sink;
        long takenPaths = count(taken, isEnd);
        List<List<Integer>> paths = new ArrayList<>();
        if (takenPaths <= MAXIMUM_PATHS) {
            enumerate(entry, new ArrayList<>(), taken, isEnd, paths, MAXIMUM_PATHS);
        } else {
            paths.add(rowsOf(hottestPath(taken, isEnd)));
        }
        List<InferredIpc.Path> measured = new ArrayList<>();
        for (List<Integer> path : paths) {
            List<Row> pathRows = new ArrayList<>(path.size());
            long pathSamples = 0;
            for (int r : path) {
                pathRows.add(rows.get(r));
                pathSamples += rows.get(r).samples();
            }
            boolean iterates = iterates(path);
            int iterations = iterates ? Math.max(MINIMUM_ITERATIONS, Math.min(MAXIMUM_ITERATIONS,
                    SIMULATED_ROWS / path.size())) & ~1 : 1;
            double cycles = steadyCycles(path, iterations, false);
            // As if every indexed access met the last one of its location (hist[x]++ with
            // one key): only where the path has some.
            double repeated = indexedAccesses(path) ? Math.max(cycles, steadyCycles(path, iterations, true)) : cycles;
            measured.add(new InferredIpc.Path(path, cycles, width(pathRows), iterates, pathSamples, repeated));
        }
        long regionSamples = 0;
        for (int b : firstRows.keySet()) {
            regionSamples += blockSamples(b);
        }
        Instruction first = controlFlow.instructions().get(controlFlow.blocks().get(entry).start());
        return Optional.of(new InferredIpc(loop >= 0, first.address(), measured, takenPaths, paths(), regionSamples,
                Math.max(1, costs.dispatchWidth())));
    }

    // Whether a path's instructions access an indexed location: one whose accesses meet only
    // when their indexes do.
    private boolean indexedAccesses(List<Integer> path) {
        if (!memory.anyIndexed()) {
            return false;
        }
        for (int r : path) {
            int instruction = rows.get(r).instruction();
            if (memory.loads(instruction, true).length > memory.loads(instruction, false).length) {
                return true;
            }
        }
        return false;
    }

    // The paths from the entry through `allowed` blocks to an `isEnd` block, saturating;
    // blocks in the reverse of the order they were scheduled in, which is topological.
    private long count(java.util.function.IntPredicate allowed, java.util.function.IntPredicate isEnd) {
        Map<Integer, Long> counts = new HashMap<>();
        for (int i = spans.size() - 1; i >= 0; i--) {
            int block = spans.get(i).block();
            long total = 0;
            if (allowed.test(block)) {
                if (isEnd.test(block)) {
                    total = 1;
                } else {
                    for (int successor : scheduledSuccessors(block)) {
                        total = saturatingAdd(total, counts.getOrDefault(successor, 0L));
                    }
                }
            }
            counts.put(block, total);
        }
        return counts.getOrDefault(entry, 0L);
    }

    // The path through `allowed` blocks to an `isEnd` block with most samples.
    private List<Integer> hottestPath(java.util.function.IntPredicate allowed, java.util.function.IntPredicate isEnd) {
        Map<Integer, Long> best = new HashMap<>();
        Map<Integer, Integer> next = new HashMap<>();
        for (int i = spans.size() - 1; i >= 0; i--) {
            int block = spans.get(i).block();
            if (!allowed.test(block)) {
                continue;
            }
            if (isEnd.test(block)) {
                best.put(block, blockSamples(block));
                continue;
            }
            for (int successor : scheduledSuccessors(block)) {
                if (best.containsKey(successor)
                        && (!next.containsKey(block) || best.get(successor) > best.get(next.get(block)))) {
                    next.put(block, successor);
                }
            }
            if (next.containsKey(block)) {
                best.put(block, blockSamples(block) + best.get(next.get(block)));
            }
        }
        List<Integer> blocks = new ArrayList<>();
        for (Integer block = entry; block != null; block = next.get(block)) {
            blocks.add(block);
        }
        return blocks;
    }

    // Whether a path is one iteration of the region's loop: it ends with a back-edge to its start.
    private boolean iterates(List<Integer> path) {
        if (loop < 0) {
            return false;
        }
        int last = path.get(path.size() - 1);
        for (BackEdge edge : backEdges) {
            if (edge.fromRow() == last && edge.toRow() == path.get(0)) {
                return true;
            }
        }
        return false;
    }

    // Iterations simulated to measure a loop's steady state: as many as fit in
    // SIMULATED_ROWS rows, within these bounds.
    private static final int MINIMUM_ITERATIONS = 4;
    private static final int MAXIMUM_ITERATIONS = 32;
    private static final int SIMULATED_ROWS = 8192;

    /**
     * The cycles a path takes per pass when passes follow one another, as a loop's
     * iterations do: the path's instructions are scheduled {@code iterations} times in a row
     * by the chart's model (in-order dispatch at the core's width, each kind's throughput,
     * registers ready when their writer's bar ends), with the registers an iteration writes
     * read by the next, so iterations overlap as far as their dependencies, the dispatch
     * width and the units allow. Control flow latency is hidden: a branch holds nothing up
     * (no instruction waits for one, as if predicted correctly), and the loop control isn't
     * moved after the rest of the iteration as in the chart. The result is the rate at which
     * iterations complete (the latest bar end of each, never decreasing) over the second
     * half of them, past the start-up; with one iteration (a region that isn't a loop) it is
     * the cycle the pass's last bar ends in, at least 1.
     */
    private double steadyCycles(List<Integer> path, int iterations, boolean indexed) {
        IssueSchedule scratch = new IssueSchedule(this, indexed);
        State state = new State();
        int[] completed = new int[iterations];
        int completion = 1;
        for (int iteration = 0; iteration < iterations; iteration++) {
            for (int r : path) {
                Row row = rows.get(r);
                scratch.schedule(row.instruction(), row.block(), state, false, List.of());
                completion = Math.max(completion, scratch.rows.get(scratch.rows.size() - 1).end());
            }
            completed[iteration] = completion;
        }
        if (iterations == 1) {
            return completion;
        }
        int half = iterations / 2;
        double rate = (double) (completed[iterations - 1] - completed[half - 1]) / (iterations - half);
        // An iteration can't complete faster than its micro-ops dispatch (the measurement's
        // whole cycles can make the rate look a little faster).
        int microOps = 0;
        for (int r : path) {
            microOps += Math.max(1, rows.get(r).cost().map(InstructionCosts.Cost::microOps).orElse(1));
        }
        return Math.max(rate, (double) microOps / Math.max(1, costs.dispatchWidth()));
    }

    /** The region's blocks. */
    public BitSet region() {
        return (BitSet) region.clone();
    }

    /** The rows, one per instruction of each scheduled block, block by block. */
    public List<Row> rows() {
        return rows;
    }

    public List<BlockSpan> blockSpans() {
        return spans;
    }

    /** Every arm of every fork; arms within an arm come before it. */
    public List<Arm> arms() {
        return arms;
    }

    public List<BackEdge> backEdges() {
        return backEdges;
    }

    /** Control flow between scheduled blocks, along forward edges, by row. */
    public List<Link> links() {
        return links;
    }

    /** Whether the walk stopped at {@link #MAXIMUM_ROWS}. */
    public boolean truncated() {
        return truncated;
    }

    /** The costs the schedule was made with. */
    public InstructionCosts costs() {
        return costs;
    }

    /** The paths through the region, saturating at {@code Long.MAX_VALUE}. */
    public long paths() {
        return controlFlow.blocks().isEmpty() ? 0 : paths[entry];
    }
}
