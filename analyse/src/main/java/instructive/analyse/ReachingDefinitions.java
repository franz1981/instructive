package instructive.analyse;

import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reaching definitions of a set of names, registers or memory locations, at every
 * instruction: for each name an instruction reads, the instructions whose writes of it reach
 * there, around the whole graph ({@link #all}) and without retreating edges
 * ({@link #forward}). Definitions of different names never interact, so registers and
 * memory locations can be solved apart and the results put together, and one register
 * solution serves every graph of a method.
 *
 * <p>Every (instruction, name written) pair is a definition. A name's definitions are
 * numbered contiguously, in instruction order: killing a name clears its range, and its
 * reaching writers are the set bits in that range, in ascending instruction order. An
 * instruction whose usage is unknown defines nothing and kills everything.
 */
final class ReachingDefinitions {

    private static final int[] NONE = new int[0];

    private final int[][][] all;
    private final int[][][] forward;

    /**
     * Solves for {@code reads[i]} at each instruction {@code i}, given what each writes
     * ({@code writes[i]}, distinct) and whether its usage is {@code known}.
     */
    ReachingDefinitions(ControlFlowGraph controlFlow, boolean[] known, String[][] reads, String[][] writes) {
        this(controlFlow, known, reads, writes, null);
    }

    ReachingDefinitions(ControlFlowGraph controlFlow, boolean[] known, String[][] reads, String[][] writes,
            MemoryLocations memory) {
        int size = reads.length;
        // Names, and how many definitions each has.
        Map<String, Integer> ids = new HashMap<>();
        int[] counts = new int[16];
        for (int i = 0; i < size; i++) {
            if (!known[i]) {
                continue;
            }
            for (String name : writes[i]) {
                Integer id = ids.get(name);
                if (id == null) {
                    id = ids.size();
                    ids.put(name, id);
                    if (id == counts.length) {
                        counts = java.util.Arrays.copyOf(counts, id * 2);
                    }
                }
                counts[id]++;
            }
        }
        int names = ids.size();
        int[] start = new int[names + 1];
        for (int n = 0; n < names; n++) {
            start[n + 1] = start[n] + counts[n];
        }
        int total = start[names];
        // Each definition's instruction; each instruction's written names and definitions.
        int[] instruction = new int[total];
        int[][] writtenIds = new int[size][];
        int[][] definitions = new int[size][];
        int[] next = java.util.Arrays.copyOf(start, names);
        for (int i = 0; i < size; i++) {
            if (!known[i] || writes[i].length == 0) {
                writtenIds[i] = NONE;
                definitions[i] = NONE;
                continue;
            }
            writtenIds[i] = new int[writes[i].length];
            definitions[i] = new int[writes[i].length];
            for (int k = 0; k < writes[i].length; k++) {
                int id = ids.get(writes[i][k]);
                int definition = next[id]++;
                instruction[definition] = i;
                writtenIds[i][k] = id;
                definitions[i][k] = definition;
            }
        }
        // Moving the stack pointer kills the frame's definitions but leaves, for
        // instance, a field stored before a call visible to a load after it.
        BitSet frame = new BitSet();
        if (memory != null) {
            ids.forEach((name, id) -> {
                if (MemoryLocations.outsideSlot(name)) {
                    frame.set(start[id], start[id + 1]);
                }
            });
        }
        // Each block's effect.
        List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
        BitSet[] blockGen = new BitSet[blocks.size()];
        BitSet[] blockKill = new BitSet[blocks.size()];
        for (ControlFlowGraph.BasicBlock block : blocks) {
            BitSet generated = new BitSet();
            BitSet killed = new BitSet();
            for (int i = block.start(); i < block.end(); i++) {
                if (!known[i]) {
                    generated.clear();
                    killed.set(0, total);
                    continue;
                }
                if (memory != null && memory.changesFrame(i)) {
                    generated.andNot(frame);
                    killed.or(frame);
                }
                for (int k = 0; k < writtenIds[i].length; k++) {
                    int id = writtenIds[i][k];
                    generated.clear(start[id], start[id + 1]);
                    generated.set(definitions[i][k]);
                    killed.set(start[id], start[id + 1]);
                }
            }
            blockGen[block.index()] = generated;
            blockKill[block.index()] = killed;
        }
        // Each read's name.
        int[][] readIds = new int[size][];
        for (int i = 0; i < size; i++) {
            readIds[i] = new int[reads[i].length];
            for (int r = 0; r < reads[i].length; r++) {
                Integer id = ids.get(reads[i][r]);
                readIds[i][r] = id == null ? -1 : id;
            }
        }
        all = solve(controlFlow, blockGen, blockKill, known, readIds, writtenIds, definitions, start, instruction,
                memory, frame, false);
        forward = solve(controlFlow, blockGen, blockKill, known, readIds, writtenIds, definitions, start, instruction,
                memory, frame, true);
    }

    /** The writers of read {@code r} of instruction {@code i} reaching it, ascending. */
    int[] all(int i, int r) {
        return all[i][r];
    }

    /** As {@link #all}, without retreating edges: within one pass through the code. */
    int[] forward(int i, int r) {
        return forward[i][r];
    }

    private static int[][][] solve(ControlFlowGraph controlFlow, BitSet[] blockGen, BitSet[] blockKill, boolean[] known,
            int[][] readIds, int[][] writtenIds, int[][] definitions, int[] start, int[] instruction,
            MemoryLocations memory, BitSet frame, boolean forwardOnly) {
        List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
        int count = blocks.size();
        BitSet[] in = new BitSet[count];
        BitSet[] out = new BitSet[count];
        for (int b = 0; b < count; b++) {
            in[b] = new BitSet();
            out[b] = new BitSet();
        }
        BitSet exit = new BitSet();
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int block : controlFlow.reversePostorder()) {
                BitSet entry = in[block];
                entry.clear();
                for (int predecessor : blocks.get(block).predecessors()) {
                    if (forwardOnly && controlFlow.isRetreating(predecessor, block)) {
                        continue;
                    }
                    entry.or(out[predecessor]);
                }
                exit.clear();
                exit.or(entry);
                exit.andNot(blockKill[block]);
                exit.or(blockGen[block]);
                if (!exit.equals(out[block])) {
                    BitSet previous = out[block];
                    out[block] = exit;
                    exit = previous;
                    changed = true;
                }
            }
        }
        int[][][] reaching = new int[readIds.length][][];
        BitSet state = new BitSet();
        int[] found = new int[16];
        for (ControlFlowGraph.BasicBlock block : blocks) {
            state.clear();
            state.or(in[block.index()]);
            for (int i = block.start(); i < block.end(); i++) {
                int[][] here = new int[readIds[i].length][];
                for (int r = 0; r < here.length; r++) {
                    int id = readIds[i][r];
                    if (id < 0) {
                        here[r] = NONE;
                        continue;
                    }
                    int n = 0;
                    for (int d = state.nextSetBit(start[id]); d >= 0 && d < start[id + 1]; d = state.nextSetBit(d + 1)) {
                        if (n == found.length) {
                            found = java.util.Arrays.copyOf(found, n * 2);
                        }
                        found[n++] = instruction[d];
                    }
                    here[r] = n == 0 ? NONE : java.util.Arrays.copyOf(found, n);
                }
                reaching[i] = here;
                if (!known[i]) {
                    state.clear();
                    continue;
                }
                if (memory != null && memory.changesFrame(i)) {
                    state.andNot(frame);
                }
                for (int k = 0; k < writtenIds[i].length; k++) {
                    int id = writtenIds[i][k];
                    state.clear(start[id], start[id + 1]);
                    state.set(definitions[i][k]);
                }
            }
        }
        return reaching;
    }
}
