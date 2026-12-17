package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The basic blocks of a method's instructions and the control flow between them, with
 * its loops.
 *
 * <p>A block starts at the first instruction, at every branch target inside the method
 * and after every branch. A conditional branch continues at its target and at the next
 * instruction; an unconditional branch only at its target. Returns, indirect branches and
 * traps ({@link InstructionKind#EXCEPTION}) end a path; a branch out of the method leaves
 * it. Calls return, so they don't end a block, and neither do words the disassembler
 * can't decode: in compiled code they are instructions it doesn't know (such as vector
 * extensions it doesn't classify), and data only ever follows a path's end.
 *
 * <p>Blocks are numbered in address order. {@link #reversePostorder()} orders them so
 * that, apart from loop back-edges, control only flows forward. Loops are the cycles closed
 * by those back-edges: each back-edge's cycle counts if it is natural (its header dominates
 * it) or makes no call, so cycles entered at more than one block (irreducible control flow,
 * as when C2 jumps into the middle of a loop that another path enters at its top) are loops
 * when they don't call.
 *
 * <p>Blocks the entry can't reach are roots of their own, in address order, since code is
 * entered from outside too: stubs, handlers, and an OSR compilation's body, whose code
 * starts with a trap ({@code brk #0}) because nothing enters there ({@link #entry()} is
 * the body's root). Dominance is within each root's tree, so loops are found in all of
 * them; edges from a later tree into an earlier one are ignored, which leaves the entry's
 * tree as if the others weren't there.
 */
public final class ControlFlowGraph {

    /**
     * A straight run of instructions [{@code start}, {@code end}).
     *
     * @param successors   blocks control can continue to, in no particular order
     * @param predecessors blocks control can come from
     */
    public record BasicBlock(int index, int start, int end, List<Integer> successors, List<Integer> predecessors) {
        public BasicBlock {
            successors = List.copyOf(successors);
            predecessors = List.copyOf(predecessors);
        }
    }

    /**
     * A loop: the blocks that reach back-edges to its header without passing through it,
     * among those the depth-first search from the root reached through the header.
     *
     * @param header  the block every iteration starts at: the target of the back-edges
     * @param blocks  the blocks in the loop, header included
     * @param natural whether the header dominates every block of the loop, so the loop is
     *                only entered at its header; otherwise it is also entered at other
     *                blocks, its cycles entered there make no call, and the header is where
     *                the depth-first search entered it
     */
    public record Loop(int header, BitSet blocks, boolean natural) {
        public Loop {
            blocks = (BitSet) blocks.clone();
        }

        @Override
        public BitSet blocks() {
            return (BitSet) blocks.clone();
        }

        public boolean contains(int block) {
            return blocks.get(block);
        }

        public int size() {
            return blocks.cardinality();
        }
    }

    private final List<Instruction> instructions;
    private final List<BasicBlock> blocks;
    private final int[] blockOf;
    private final int[] reversePostorder;
    private final int[] orderOf;
    private final int[] rootOf;
    private final int[] preorder;
    private final int[] postorder;
    private final int entry;
    private final List<Loop> loops;
    private final int[] innermostLoop;
    private final int[] segmentOfBlock;
    private final BitSet patchedEntries;
    private final int[] dominator;

    private ControlFlowGraph(List<Instruction> instructions, List<BasicBlock> blocks, int[] blockOf,
            int[] segmentOfBlock, BitSet patchedEntries) {
        this.instructions = instructions;
        this.patchedEntries = patchedEntries;
        this.blocks = blocks;
        this.blockOf = blockOf;
        this.segmentOfBlock = segmentOfBlock;
        this.rootOf = new int[blocks.size()];
        this.preorder = new int[blocks.size()];
        this.postorder = new int[blocks.size()];
        this.reversePostorder = computeReversePostorder(blocks, rootOf, preorder, postorder);
        this.orderOf = new int[blocks.size()];
        for (int i = 0; i < reversePostorder.length; i++) {
            orderOf[reversePostorder[i]] = i;
        }
        this.entry = findEntry();
        this.dominator = dominators();
        this.loops = findLoops();
        this.innermostLoop = new int[blocks.size()];
        Arrays.fill(innermostLoop, -1);
        for (int block = 0; block < blocks.size(); block++) {
            for (int loop = 0; loop < loops.size(); loop++) {
                if (loops.get(loop).contains(block)
                        && (innermostLoop[block] < 0 || loops.get(loop).size() < loops.get(innermostLoop[block]).size())) {
                    innermostLoop[block] = loop;
                }
            }
        }
    }

    /**
     * The segment a block is in: 0 for a method's own code, else the copy of a spliced
     * stub it is in ({@link SplicedCode}), numbered in splicing order from 1.
     */
    public int segment(int block) {
        return segmentOfBlock[block];
    }

    /**
     * Whether the instruction at {@code index} is a patched entry: a jump out of the method
     * that HotSpot wrote over the {@code nop} at its verified entry when it made the method
     * not entrant (replaced by another compilation, or deoptimised), so calls still arriving
     * go to a stub that sends them to the method's current code. The graph continues past
     * it into the body as the method was compiled, which nothing else reaches.
     */
    public boolean isPatchedEntry(int index) {
        return patchedEntries.get(index);
    }

    /**
     * Whether block {@code a} dominates block {@code b}: every path from {@code b}'s root to
     * it passes through {@code a}. A block dominates itself; blocks of different roots' trees
     * never dominate one another.
     */
    public boolean dominates(int a, int b) {
        return dominates(dominator, a, b);
    }

    /**
     * Whether block {@code block} runs on every iteration of {@code loop}: it dominates every
     * block of the loop that branches back to its header.
     */
    public boolean runsEveryIteration(int block, Loop loop) {
        boolean latch = false;
        for (int b = loop.blocks().nextSetBit(0); b >= 0; b = loop.blocks().nextSetBit(b + 1)) {
            if (blocks.get(b).successors().contains(loop.header())) {
                latch = true;
                if (!dominates(block, b)) {
                    return false;
                }
            }
        }
        return latch && loop.contains(block);
    }

    /** The control flow graph of {@code instructions}, which must be in address order. */
    public static ControlFlowGraph of(List<Instruction> instructions) {
        return of(instructions, new int[] {instructions.size()}, Map.of());
    }

    /**
     * The control flow graph of instructions in address order, made of {@code segments}
     * that are each code of their own (a method, then copies of the stubs it calls, as
     * {@link SplicedCode} lays them out): {@code segmentEnds} are their ends, ascending, the
     * last the instructions' size. Control never falls through from one segment into the
     * next, and a direct branch only reaches its own segment. {@code continuations} gives
     * instructions that continue at another instruction instead of the next or nowhere: a
     * call at the copy of its callee, the copy's returns after the call. Each ends its
     * block, and its continuation starts one; a call with a continuation also starts its
     * own block, so a spliced stub's block starts with the call that enters it.
     */
    static ControlFlowGraph of(List<Instruction> instructions, int[] segmentEnds, Map<Integer, Integer> continuations) {
        List<Instruction> code = List.copyOf(instructions);
        int size = code.size();
        Map<Long, Integer> indexOf = new HashMap<>();
        for (int i = 0; i < size; i++) {
            indexOf.put(code.get(i).address(), i);
        }
        // Where control goes from each instruction other than by falling through: a direct
        // branch's target in its own segment, and any continuation.
        int[] segmentEnd = new int[size];
        int[][] jumps = new int[size][];
        boolean[] targeted = new boolean[size];
        for (int i = 0, segment = 0; i < size; i++) {
            while (i >= segmentEnds[segment]) {
                segment++;
            }
            segmentEnd[i] = segmentEnds[segment];
            Instruction instruction = code.get(i);
            Integer target = branchTarget(instruction, indexOf);
            boolean inSegment = target != null && target >= (segment == 0 ? 0 : segmentEnds[segment - 1])
                    && target < segmentEnd[i];
            Integer continuation = continuations.get(i);
            jumps[i] = inSegment && continuation != null ? new int[] {target, continuation}
                    : inSegment ? new int[] {target}
                    : continuation != null ? new int[] {continuation}
                    : new int[0];
            for (int jump : jumps[i]) {
                targeted[jump] = true;
            }
        }
        // A method made not entrant has its verified entry's nop overwritten with a jump out
        // of the method, and nothing else reaches the body after it: an unconditional branch
        // out of the method's own code (not a stub's copy) at its first instruction or at a
        // branch target (the verified entry after an inline cache check), followed by an
        // instruction nothing reaches. It continues to the body.
        BitSet patchedEntries = new BitSet();
        for (int i = 0; i + 1 < segmentEnds[0]; i++) {
            Instruction instruction = code.get(i);
            if (instruction.kind() == InstructionKind.BRANCH && instruction.branchTarget().isPresent()
                    && jumps[i].length == 0 && (i == 0 || targeted[i]) && !targeted[i + 1]) {
                patchedEntries.set(i);
                jumps[i] = new int[] {i + 1};
            }
        }
        // Blocks start at the entry, at every jump's destination, at a call that continues
        // elsewhere (so a spliced stub's block starts with the call entering it), and after
        // every instruction that doesn't simply fall through.
        boolean[] fallsThrough = new boolean[size];
        boolean[] leader = new boolean[size];
        for (int i = 0; i < size; i++) {
            Instruction instruction = code.get(i);
            fallsThrough[i] = continuations.get(i) == null && fallsThrough(instruction) && i + 1 < segmentEnd[i];
            leader[i] |= i == 0 || (continuations.containsKey(i) && isCall(instruction));
            for (int jump : jumps[i]) {
                leader[jump] = true;
            }
            if (i + 1 < size && (endsBlock(instruction) || jumps[i].length > 0 || !fallsThrough[i])) {
                leader[i + 1] = true;
            }
        }
        int[] blockOf = new int[size];
        List<int[]> ranges = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            if (leader[i]) {
                ranges.add(new int[] {i, i});
            }
            blockOf[i] = ranges.size() - 1;
            ranges.get(ranges.size() - 1)[1] = i + 1;
        }
        List<List<Integer>> successors = new ArrayList<>();
        List<List<Integer>> predecessors = new ArrayList<>();
        for (int b = 0; b < ranges.size(); b++) {
            successors.add(new ArrayList<>());
            predecessors.add(new ArrayList<>());
        }
        for (int b = 0; b < ranges.size(); b++) {
            int last = ranges.get(b)[1] - 1;
            for (int jump : jumps[last]) {
                addEdge(successors, predecessors, b, blockOf[jump]);
            }
            if (fallsThrough[last]) {
                addEdge(successors, predecessors, b, blockOf[last + 1]);
            }
        }
        List<BasicBlock> blocks = new ArrayList<>();
        int[] segmentOfBlock = new int[ranges.size()];
        for (int b = 0, segment = 0; b < ranges.size(); b++) {
            blocks.add(new BasicBlock(b, ranges.get(b)[0], ranges.get(b)[1], successors.get(b), predecessors.get(b)));
            while (ranges.get(b)[0] >= segmentEnds[segment]) {
                segment++;
            }
            segmentOfBlock[b] = segment;
        }
        return new ControlFlowGraph(code, List.copyOf(blocks), blockOf, segmentOfBlock, patchedEntries);
    }

    private static void addEdge(List<List<Integer>> successors, List<List<Integer>> predecessors, int from, int to) {
        if (!successors.get(from).contains(to)) {
            successors.get(from).add(to);
            predecessors.get(to).add(from);
        }
    }

    // The index of a direct branch's target, if it is one of the instructions.
    private static Integer branchTarget(Instruction instruction, Map<Long, Integer> indexOf) {
        if (instruction.kind() != InstructionKind.BRANCH && instruction.kind() != InstructionKind.CONDITIONAL_BRANCH) {
            return null;
        }
        return instruction.branchTarget().isPresent() ? indexOf.get(instruction.branchTarget().getAsLong()) : null;
    }

    private static boolean isCall(Instruction instruction) {
        return instruction.kind() == InstructionKind.CALL || instruction.kind() == InstructionKind.INDIRECT_CALL;
    }

    private static boolean endsBlock(Instruction instruction) {
        return switch (instruction.kind()) {
            case BRANCH, CONDITIONAL_BRANCH, INDIRECT_BRANCH, RETURN, EXCEPTION -> true;
            default -> false;
        };
    }

    private static boolean fallsThrough(Instruction instruction) {
        return switch (instruction.kind()) {
            case BRANCH, INDIRECT_BRANCH, RETURN, EXCEPTION -> false;
            default -> true;
        };
    }

    // Depth-first from the entry; blocks it can't reach follow, as further roots. Fills in
    // each block's root, and its preorder and postorder numbers.
    private static int[] computeReversePostorder(List<BasicBlock> blocks, int[] rootOf, int[] preorder,
            int[] postorder) {
        int size = blocks.size();
        boolean[] visited = new boolean[size];
        List<Integer> finished = new ArrayList<>(size);
        int visits = 0;
        for (int root = 0; root < size; root++) {
            if (visited[root]) {
                continue;
            }
            Deque<int[]> stack = new ArrayDeque<>();
            stack.push(new int[] {root, 0});
            visited[root] = true;
            rootOf[root] = root;
            preorder[root] = visits++;
            while (!stack.isEmpty()) {
                int[] frame = stack.peek();
                List<Integer> successors = blocks.get(frame[0]).successors();
                if (frame[1] < successors.size()) {
                    int next = successors.get(frame[1]++);
                    if (!visited[next]) {
                        visited[next] = true;
                        rootOf[next] = rootOf[frame[0]];
                        preorder[next] = visits++;
                        stack.push(new int[] {next, 0});
                    }
                } else {
                    int block = stack.pop()[0];
                    postorder[block] = finished.size();
                    finished.add(block);
                }
            }
        }
        Collections.reverse(finished);
        return finished.stream().mapToInt(Integer::intValue).toArray();
    }

    // Block 0, unless it is a trap nothing reaches and that leads nowhere (an OSR
    // compilation's brk #0): then the next root in address order.
    private int findEntry() {
        if (blocks.isEmpty()) {
            return 0;
        }
        BasicBlock first = blocks.get(0);
        boolean deadTrap = first.predecessors().isEmpty() && first.successors().isEmpty()
                && instructions.subList(first.start(), first.end()).stream()
                        .allMatch(instruction -> instruction.kind() == InstructionKind.EXCEPTION);
        if (deadTrap) {
            for (int block = 1; block < blocks.size(); block++) {
                if (rootOf[block] == block) {
                    return block;
                }
            }
        }
        return 0;
    }

    // Dominators (Cooper, Harvey and Kennedy) within each root's tree: a root dominates
    // itself, and only predecessors in the block's own tree count.
    private int[] dominators() {
        int size = blocks.size();
        int[] dominator = new int[size];
        Arrays.fill(dominator, -1);
        for (int block = 0; block < size; block++) {
            if (rootOf[block] == block) {
                dominator[block] = block;
            }
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int block : reversePostorder) {
                if (rootOf[block] == block) {
                    continue;
                }
                int idom = -1;
                for (int predecessor : blocks.get(block).predecessors()) {
                    if (dominator[predecessor] >= 0 && rootOf[predecessor] == rootOf[block]) {
                        idom = idom < 0 ? predecessor : intersect(dominator, predecessor, idom);
                    }
                }
                if (idom >= 0 && dominator[block] != idom) {
                    dominator[block] = idom;
                    changed = true;
                }
            }
        }
        return dominator;
    }

    private int intersect(int[] dominator, int a, int b) {
        while (a != b) {
            while (orderOf[a] > orderOf[b]) {
                a = dominator[a];
            }
            while (orderOf[b] > orderOf[a]) {
                b = dominator[b];
            }
        }
        return a;
    }

    private boolean dominates(int[] dominator, int a, int b) {
        if (dominator[b] < 0) {
            return false;
        }
        for (int block = b; ; block = dominator[block]) {
            if (block == a) {
                return true;
            }
            if (dominator[block] == block) {
                return false;
            }
        }
    }

    // Whether block b contains a call.
    private boolean calls(int b) {
        BasicBlock block = blocks.get(b);
        for (int i = block.start(); i < block.end(); i++) {
            if (isCall(instructions.get(i))) {
                return true;
            }
        }
        return false;
    }

    // Whether the depth-first search reached block b through block a (or b is a).
    private boolean descends(int a, int b) {
        return preorder[a] <= preorder[b] && postorder[b] <= postorder[a];
    }

    // The loops of the back-edges (retreating edges: to a block the depth-first search
    // reached the source through), after Havlak. A back-edge's cycle is the header and every
    // block that reaches the edge's source without passing through the header, among the
    // blocks reached through the header (not, say, unreachable padding that falls into a loop
    // entered by a branch to its middle). A header's loop is the union of its cycles that are
    // natural (the header dominates them: only entered there) or make no call. Calls are
    // assumed to return, uncommon traps' too, so a cycle entered elsewhere as well (C2 jumps
    // into the middle of a loop that another path enters at its top) may not be one when it
    // calls: such cycles would nest in hot natural loops, which then aren't innermost
    // (list-add's hottest loop would be +0x90, not +0x350), and a Snappy decoder's fast loop
    // shares its header with an outer cycle through the general path's arraycopy call.
    private List<Loop> findLoops() {
        Map<Integer, BitSet> loopBlocks = new TreeMap<>();
        for (BasicBlock block : blocks) {
            for (int header : block.successors()) {
                if (!isRetreating(block.index(), header)) {
                    continue;
                }
                BitSet cycle = new BitSet();
                cycle.set(header);
                Deque<Integer> work = new ArrayDeque<>();
                if (!cycle.get(block.index())) {
                    cycle.set(block.index());
                    work.push(block.index());
                }
                while (!work.isEmpty()) {
                    for (int predecessor : blocks.get(work.pop()).predecessors()) {
                        if (!cycle.get(predecessor) && descends(header, predecessor)) {
                            cycle.set(predecessor);
                            work.push(predecessor);
                        }
                    }
                }
                if (dominatesAll(header, cycle) || cycle.stream().noneMatch(this::calls)) {
                    loopBlocks.computeIfAbsent(header, h -> new BitSet()).or(cycle);
                }
            }
        }
        List<Loop> loops = new ArrayList<>();
        loopBlocks.forEach((header, blocks) -> loops.add(new Loop(header, blocks, dominatesAll(header, blocks))));
        return List.copyOf(loops);
    }

    private boolean dominatesAll(int header, BitSet blocks) {
        return blocks.stream().allMatch(block -> dominates(dominator, header, block));
    }

    public List<Instruction> instructions() {
        return instructions;
    }

    public List<BasicBlock> blocks() {
        return blocks;
    }

    /** The block instruction {@code index} is in. */
    public int blockOf(int index) {
        return blockOf[index];
    }

    /**
     * The blocks in reverse postorder. Each root's tree is in reverse postorder, the trees
     * of later roots first, so the entry isn't first when the method has blocks it can't
     * reach (stubs, padding): use {@link #entry()} for that.
     */
    public int[] reversePostorder() {
        return reversePostorder.clone();
    }

    /**
     * The block the method is entered at: block 0, or for an OSR compilation, whose code
     * starts with a trap nothing reaches, the first block after it that is a root.
     */
    public int entry() {
        return entry;
    }

    /** The position of {@code block} in {@link #reversePostorder()}. */
    public int order(int block) {
        return orderOf[block];
    }

    /**
     * Whether the edge from {@code from} to {@code to} goes back in reverse postorder:
     * a loop back-edge, or in irreducible control flow another edge that closes a cycle.
     */
    public boolean isRetreating(int from, int to) {
        return orderOf[to] <= orderOf[from];
    }

    public List<Loop> loops() {
        return loops;
    }

    /** The index in {@link #loops()} of the innermost loop containing {@code block}, or -1. */
    public int innermostLoop(int block) {
        return innermostLoop[block];
    }
}
