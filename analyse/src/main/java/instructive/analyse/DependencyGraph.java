package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Data dependencies between a method's instructions, following its control flow.
 *
 * <p>An instruction depends on every instruction whose write to a register it reads can
 * reach it along some path through the {@link ControlFlowGraph}: its reaching
 * definitions. Following dependencies back gives chains of instructions that must
 * complete one after another.
 *
 * <p>Dependencies come in two kinds. Reaching definitions are computed twice, once on
 * the whole graph and once without its retreating edges (loop back-edges). A write that
 * reaches an instruction only around a back-edge is <em>loop-carried</em>: the
 * instruction uses a value computed on a previous iteration. The rest are within one
 * pass through the code.
 *
 * <ul>
 *   <li><b>Straight-line chains</b> ({@link #chainLength(int)}) follow within-iteration
 *       dependencies between instructions in the same innermost loop (or both outside any
 *       loop), so a chain describes one iteration and doesn't run in from code before the
 *       loop or out into code after it.</li>
 *   <li><b>Recurrences</b> ({@link #recurrences()}) are cycles closed by a loop-carried
 *       dependency: the longest within-iteration path from the instruction using the
 *       carried value back to the instruction producing it, inside their loop. A
 *       recurrence's length is how many dependent instructions every iteration must run
 *       in sequence, however many iterations the loop is unrolled into.</li>
 * </ul>
 *
 * <p>An instruction whose register usage is unknown (one that couldn't be decoded) may
 * have written any register, so no definition reaches past it.
 *
 * <p>Built {@linkplain #of(ControlFlowGraph, RegisterModel, MemoryLocations, boolean) with
 * memory}, a store and a load of the same {@link MemoryLocations location} are a
 * dependency too: a value carried round a loop through memory (a field updated across a
 * call, a slot, {@code hist[x]++}) closes a recurrence like one carried in a register, with
 * store forwarding on its cycle. These dependencies are kept apart from register ones
 * ({@link #memoryDependencies} and {@link #loopCarriedMemoryDependencies}).
 * {@link #dependencies} and {@link #loopCarriedDependencies}
 * are registers' alone, while recurrences follow both. Straight-line chains also follow
 * a spilled register's value through its frame slot to its reload.
 */
public final class DependencyGraph {

    /**
     * A cycle of dependent instructions closed by a loop-carried dependency.
     *
     * @param loop     the index of the loop in {@link ControlFlowGraph#loops()}
     * @param register the register carrying the value from one iteration to the next
     * @param cycle    instruction indexes, from the one using the carried value to the one
     *                 producing it
     */
    public record Recurrence(int loop, String register, List<Integer> cycle, Carrier carrier) {
        public Recurrence {
            cycle = List.copyOf(cycle);
        }

        /** A recurrence carried in {@code register}. */
        public Recurrence(int loop, String register, List<Integer> cycle) {
            this(loop, register, cycle, Carrier.REGISTER);
        }

        public int length() {
            return cycle.size();
        }
    }

    /** What carries a recurrence's value from one iteration to the next. */
    public enum Carrier {
        /** A register, named by {@link Recurrence#register()}. */
        REGISTER,
        /**
         * Memory: a store, then a load of the same location on the next iteration, whose
         * address {@link Recurrence#register()} gives. Every iteration's load waits for the
         * last one's store.
         */
        MEMORY,
        /**
         * Memory at an address indexed by a value the loop changes ({@code hist[x]++}), or a
         * cycle through such accesses: a recurrence only when the indexes repeat.
         */
        INDEXED_MEMORY,
    }

    private record CarriedDependency(int writer, String register) {}

    private final ControlFlowGraph controlFlow;
    private final RegisterUsage[] usage;
    private final int[][] dependencies;
    // Each instruction's within-iteration memory writers, exact and indexed locations.
    private final int[][] memoryDependencies;
    private final int[][] indexedDependencies;
    private final MemoryLocations memory;
    // The within-iteration writers of the registers each instruction stores to memory.
    private final int[][] storedDependencies;
    private final List<List<CarriedDependency>> carried;
    // Each instruction's loop-carried writers, distinct and sorted.
    private final int[][] carriedWriters;
    // Instruction indexes in topological order for within-iteration dependencies:
    // blocks in reverse postorder, instructions in order within each.
    private final int[] order;
    private final int[] positionOf;
    private final int[] chainLength;
    private final int[] longest;
    private final boolean[] extended;
    private final List<Recurrence> recurrences;
    // users[i]: the instructions whose within-iteration dependencies include i, ascending;
    // built on first use.
    private volatile int[][] users;

    /**
     * Reaching definitions of the registers alone: the same in every graph of a method,
     * with memory or without, so solved once and shared ({@link MethodGraphs} keeps one).
     */
    static final class RegisterFlow {
        final ControlFlowGraph controlFlow;
        final RegisterUsage[] usage;
        // Each instruction's registers read, sorted, as the solution indexes them.
        final String[][] reads;
        final ReachingDefinitions definitions;

        RegisterFlow(ControlFlowGraph controlFlow, RegisterModel registers) {
            this.controlFlow = controlFlow;
            List<Instruction> instructions = controlFlow.instructions();
            int size = instructions.size();
            usage = new RegisterUsage[size];
            reads = new String[size][];
            String[][] writes = new String[size][];
            boolean[] known = new boolean[size];
            for (int i = 0; i < size; i++) {
                usage[i] = registers.usage(instructions.get(i));
                reads[i] = sortedDistinct(usage[i].reads(), NO_LOCATIONS);
                writes[i] = distinct(usage[i].writes(), NO_LOCATIONS);
                known[i] = usage[i].known();
            }
            definitions = new ReachingDefinitions(controlFlow, known, reads, writes);
        }
    }

    private DependencyGraph(ControlFlowGraph controlFlow, RegisterModel registers, MemoryLocations memory,
            boolean indexed) {
        this(controlFlow, new RegisterFlow(controlFlow, registers), memory, indexed);
    }

    private DependencyGraph(ControlFlowGraph controlFlow, RegisterFlow registerFlow, MemoryLocations memory,
            boolean indexed) {
        if (registerFlow.controlFlow != controlFlow) {
            throw new IllegalArgumentException("register flow of another control flow graph");
        }
        this.controlFlow = controlFlow;
        this.memory = memory;
        int size = controlFlow.instructions().size();
        RegisterUsage[] usage = registerFlow.usage;
        this.usage = usage;

        // Each instruction's reads, registers and with memory the locations loaded, sorted
        // together; each read's reaching writers come from the registers' solution or the
        // locations' (definitions of different names never interact).
        String[][] sortedReads = new String[size][];
        int[][][] forwardReaching = new int[size][][];
        int[][][] allReaching = new int[size][][];
        ReachingDefinitions locations = null;
        String[][] locationReads = null;
        if (memory != null) {
            locationReads = new String[size][];
            String[][] locationWrites = new String[size][];
            boolean[] known = new boolean[size];
            for (int i = 0; i < size; i++) {
                locationReads[i] = sortedDistinct(List.of(), memory.loads(i, indexed));
                locationWrites[i] = distinct(List.of(), memory.stores(i, indexed));
                known[i] = usage[i].known();
            }
            locations = new ReachingDefinitions(controlFlow, known, locationReads, locationWrites, memory);
        }
        for (int i = 0; i < size; i++) {
            String[] registerReads = registerFlow.reads[i];
            if (locations == null || locationReads[i].length == 0) {
                sortedReads[i] = registerReads;
                int[][] forwardHere = new int[registerReads.length][];
                int[][] allHere = new int[registerReads.length][];
                for (int r = 0; r < registerReads.length; r++) {
                    forwardHere[r] = registerFlow.definitions.forward(i, r);
                    allHere[r] = registerFlow.definitions.all(i, r);
                }
                forwardReaching[i] = forwardHere;
                allReaching[i] = allHere;
                continue;
            }
            // Both lists are sorted and distinct, and no location is a register: merge them.
            String[] here = locationReads[i];
            String[] merged = new String[registerReads.length + here.length];
            int[][] forwardHere = new int[merged.length][];
            int[][] allHere = new int[merged.length][];
            int a = 0;
            int b = 0;
            for (int r = 0; r < merged.length; r++) {
                if (b == here.length || a < registerReads.length && registerReads[a].compareTo(here[b]) < 0) {
                    merged[r] = registerReads[a];
                    forwardHere[r] = registerFlow.definitions.forward(i, a);
                    allHere[r] = registerFlow.definitions.all(i, a);
                    a++;
                } else {
                    merged[r] = here[b];
                    forwardHere[r] = locations.forward(i, b);
                    allHere[r] = locations.all(i, b);
                    b++;
                }
            }
            sortedReads[i] = merged;
            forwardReaching[i] = forwardHere;
            allReaching[i] = allHere;
        }
        this.dependencies = new int[size][];
        this.memoryDependencies = new int[size][];
        this.indexedDependencies = new int[size][];
        this.storedDependencies = new int[size][];
        this.carried = new ArrayList<>(size);
        // Reused for every instruction, cleared after each.
        BitSet forward = new BitSet();
        BitSet forwardMemory = new BitSet();
        BitSet forwardIndexed = new BitSet();
        BitSet stored = new BitSet();
        BitSet forwardForRegister = new BitSet();
        for (int i = 0; i < size; i++) {
            String[] reads = sortedReads[i];
            int[][] forwardHere = forwardReaching[i];
            for (int r = 0; r < reads.length; r++) {
                String read = reads[r];
                BitSet into = !MemoryLocations.isLocation(read) ? forward
                        : MemoryLocations.isIndexed(read) ? forwardIndexed : forwardMemory;
                for (int definition : forwardHere[r]) {
                    into.set(definition);
                }
            }
            dependencies[i] = toArray(forward);
            forwardMemory.or(forwardIndexed);
            memoryDependencies[i] = toArray(forwardMemory);
            indexedDependencies[i] = toArray(forwardIndexed);
            forward.clear();
            forwardMemory.clear();
            forwardIndexed.clear();
            Set<String> storedRegisters = usage[i].stored();
            for (int r = 0; r < reads.length; r++) {
                if (storedRegisters.contains(reads[r])) {
                    for (int definition : forwardHere[r]) {
                        stored.set(definition);
                    }
                }
            }
            storedDependencies[i] = toArray(stored);
            stored.clear();
            List<CarriedDependency> carriedHere = null;
            int[][] all = allReaching[i];
            for (int r = 0; r < reads.length; r++) {
                int[] forwardForRead = forwardHere[r];
                for (int definition : forwardForRead) {
                    forwardForRegister.set(definition);
                }
                for (int definition : all[r]) {
                    if (!forwardForRegister.get(definition)) {
                        if (carriedHere == null) {
                            carriedHere = new ArrayList<>();
                        }
                        carriedHere.add(new CarriedDependency(definition, reads[r]));
                    }
                }
                for (int definition : forwardForRead) {
                    forwardForRegister.clear(definition);
                }
            }
            carried.add(carriedHere == null ? List.of() : carriedHere);
        }
        this.carriedWriters = new int[size][];
        for (int i = 0; i < size; i++) {
            carriedWriters[i] = carriedWriters(carried.get(i), false);
        }

        this.order = new int[size];
        this.positionOf = new int[size];
        int position = 0;
        for (int block : controlFlow.reversePostorder()) {
            ControlFlowGraph.BasicBlock basicBlock = controlFlow.blocks().get(block);
            for (int i = basicBlock.start(); i < basicBlock.end(); i++) {
                order[position] = i;
                positionOf[i] = position++;
            }
        }

        this.chainLength = new int[size];
        this.longest = new int[size];
        for (int i : order) {
            int best = longestWriter(i, dependencies[i], -1);
            if (memoryDependencies[i].length != 0) {
                String[] reads = sortedReads[i];
                for (int r = 0; r < reads.length; r++) {
                    if (memory.isFrame(reads[r]) && !MemoryLocations.isIndexed(reads[r])) {
                        best = longestWriter(i, forwardReaching[i][r], best);
                    }
                }
            }
            chainLength[i] = best < 0 ? 1 : chainLength[best] + 1;
            longest[i] = best;
        }
        this.extended = new boolean[size];
        for (int predecessor : longest) {
            if (predecessor >= 0) {
                extended[predecessor] = true;
            }
        }
        this.recurrences = findRecurrences();
    }

    private int longestWriter(int i, int[] writers, int best) {
        int loop = controlFlow.innermostLoop(controlFlow.blockOf(i));
        for (int dependency : writers) {
            if (controlFlow.innermostLoop(controlFlow.blockOf(dependency)) != loop) {
                continue;
            }
            if (best < 0 || chainLength[dependency] > chainLength[best]
                    || (chainLength[dependency] == chainLength[best] && positionOf[dependency] > positionOf[best])) {
                best = dependency;
            }
        }
        return best;
    }

    private static final String[] NO_LOCATIONS = new String[0];
    private static final int[] NONE = new int[0];

    // The distinct strings of both, sorted.
    private static String[] sortedDistinct(Collection<String> registers, String[] locations) {
        String[] all = new String[registers.size() + locations.length];
        int n = 0;
        for (String register : registers) {
            all[n++] = register;
        }
        System.arraycopy(locations, 0, all, n, locations.length);
        Arrays.sort(all);
        int distinct = 0;
        for (int k = 0; k < all.length; k++) {
            if (distinct == 0 || !all[k].equals(all[distinct - 1])) {
                all[distinct++] = all[k];
            }
        }
        return distinct == all.length ? all : Arrays.copyOf(all, distinct);
    }

    // The distinct strings of both, in order of first appearance (a handful: a linear scan).
    private static String[] distinct(Collection<String> registers, String[] locations) {
        String[] all = new String[registers.size() + locations.length];
        int n = 0;
        for (String register : registers) {
            n = addIfAbsent(all, n, register);
        }
        for (String location : locations) {
            n = addIfAbsent(all, n, location);
        }
        return n == all.length ? all : Arrays.copyOf(all, n);
    }

    private static int addIfAbsent(String[] into, int n, String value) {
        for (int k = 0; k < n; k++) {
            if (into[k].equals(value)) {
                return n;
            }
        }
        into[n] = value;
        return n + 1;
    }

    // The set bits, ascending.
    private static int[] toArray(BitSet bits) {
        int count = bits.cardinality();
        if (count == 0) {
            return NONE;
        }
        int[] result = new int[count];
        int n = 0;
        for (int bit = bits.nextSetBit(0); bit >= 0; bit = bits.nextSetBit(bit + 1)) {
            result[n++] = bit;
        }
        return result;
    }

    // Carried writers of registers or memory locations, distinct and sorted.
    private static int[] carriedWriters(List<CarriedDependency> carried, boolean memory) {
        if (carried.isEmpty()) {
            return NONE;
        }
        int[] writers = new int[carried.size()];
        int n = 0;
        for (CarriedDependency dependency : carried) {
            if (MemoryLocations.isLocation(dependency.register()) == memory) {
                writers[n++] = dependency.writer();
            }
        }
        Arrays.sort(writers, 0, n);
        int distinct = 0;
        for (int k = 0; k < n; k++) {
            if (distinct == 0 || writers[k] != writers[distinct - 1]) {
                writers[distinct++] = writers[k];
            }
        }
        return distinct == 0 ? NONE : Arrays.copyOf(writers, distinct);
    }

    /** Builds the graph for {@code instructions}, which must be in address order. */
    public static DependencyGraph of(List<Instruction> instructions, RegisterModel registers) {
        return new DependencyGraph(ControlFlowGraph.of(instructions), registers, null, false);
    }

    /** Builds the graph for the instructions of {@code controlFlow}. */
    public static DependencyGraph of(ControlFlowGraph controlFlow, RegisterModel registers) {
        return new DependencyGraph(controlFlow, registers, null, false);
    }

    /**
     * Builds the graph for the instructions of {@code controlFlow} with dependencies through
     * {@code memory}'s exact locations and, if {@code indexed}, its indexed ones too: as if
     * every indexed access met the last one of its location, as it does when the indexes all
     * repeat.
     */
    public static DependencyGraph of(ControlFlowGraph controlFlow, RegisterModel registers, MemoryLocations memory,
            boolean indexed) {
        return new DependencyGraph(controlFlow, registers, memory, indexed);
    }

    /** As the other factories, reusing a method's register solution ({@code memory} may be null). */
    static DependencyGraph of(ControlFlowGraph controlFlow, RegisterFlow registers, MemoryLocations memory,
            boolean indexed) {
        return new DependencyGraph(controlFlow, registers, memory, indexed);
    }

    // The smallest loop containing blocks a and b (the first of equals), or -1, given each
    // block's loops smallest first.
    private int commonLoop(int[][] loopsOfBlock, int a, int b) {
        List<ControlFlowGraph.Loop> loops = controlFlow.loops();
        for (int loop : loopsOfBlock[a]) {
            if (loops.get(loop).contains(b)) {
                return loop;
            }
        }
        return -1;
    }

    // Each block's loops, smallest first, equals in loop order.
    private int[][] loopsOfBlocks() {
        List<ControlFlowGraph.Loop> loops = controlFlow.loops();
        int blocks = controlFlow.blocks().size();
        // Loops by size, equals in loop order, so each block's list comes out sorted: sorted
        // as size << 32 | loop, then unpacked.
        long[] keys = new long[loops.size()];
        for (int loop = 0; loop < keys.length; loop++) {
            keys[loop] = (long) loops.get(loop).size() << 32 | loop;
        }
        Arrays.sort(keys);
        int[] bySize = new int[keys.length];
        for (int i = 0; i < keys.length; i++) {
            bySize[i] = (int) keys[i];
        }
        int[] counts = new int[blocks];
        for (ControlFlowGraph.Loop loop : loops) {
            BitSet members = loop.blocks();
            for (int block = members.nextSetBit(0); block >= 0; block = members.nextSetBit(block + 1)) {
                counts[block]++;
            }
        }
        int[][] result = new int[blocks][];
        for (int block = 0; block < blocks; block++) {
            result[block] = counts[block] == 0 ? NONE : new int[counts[block]];
            counts[block] = 0;
        }
        for (int loop : bySize) {
            BitSet members = loops.get(loop).blocks();
            for (int block = members.nextSetBit(0); block >= 0; block = members.nextSetBit(block + 1)) {
                result[block][counts[block]++] = loop;
            }
        }
        return result;
    }

    private List<Recurrence> findRecurrences() {
        List<Recurrence> found = new ArrayList<>();
        int size = order.length;
        // Each loop's last instruction in reverse postorder: no path inside the loop goes past it.
        List<ControlFlowGraph.Loop> loops = controlFlow.loops();
        int[] lastPosition = new int[loops.size()];
        Arrays.fill(lastPosition, -1);
        for (int p = 0; p < size; p++) {
            int block = controlFlow.blockOf(order[p]);
            for (int loop = 0; loop < loops.size(); loop++) {
                if (loops.get(loop).contains(block)) {
                    lastPosition[loop] = p;
                }
            }
        }
        // Longest within-iteration path from a user, inside a loop. Reused between
        // dependencies: only the scanned range is reset, and a dependency with the same
        // user and loop as the last one reuses its distances.
        int[] distance = new int[size];
        int[] parent = new int[size];
        // Whether the longest path to an instruction takes an indexed memory dependency.
        boolean[] viaIndexed = new boolean[size];
        int scannedUser = -1;
        int scannedLoop = -1;
        // The last position scanned: no path to a writer goes past the writer's position, as
        // reverse postorder orders forward edges, so a scan stops at the user's furthest
        // writer in the loop.
        int scannedLimit = -1;
        int[][] loopsOfBlock = loopsOfBlocks();
        int[] loopOf = new int[0];
        for (int user = 0; user < size; user++) {
            List<CarriedDependency> fromUser = carried.get(user);
            if (fromUser.isEmpty()) {
                continue;
            }
            if (loopOf.length < fromUser.size()) {
                loopOf = new int[fromUser.size()];
            }
            for (int k = 0; k < fromUser.size(); k++) {
                loopOf[k] = commonLoop(loopsOfBlock, controlFlow.blockOf(user),
                        controlFlow.blockOf(fromUser.get(k).writer()));
            }
            for (int k = 0; k < fromUser.size(); k++) {
                CarriedDependency dependency = fromUser.get(k);
                int loop = loopOf[k];
                if (loop < 0) {
                    continue;
                }
                if (user != scannedUser || loop != scannedLoop) {
                    if (scannedUser >= 0) {
                        distance[scannedUser] = 0;
                        for (int p = positionOf[scannedUser] + 1; p <= scannedLimit; p++) {
                            distance[order[p]] = 0;
                        }
                    }
                    int limit = -1;
                    for (int j = 0; j < fromUser.size(); j++) {
                        if (loopOf[j] == loop) {
                            limit = Math.max(limit, positionOf[fromUser.get(j).writer()]);
                        }
                    }
                    limit = Math.min(limit, lastPosition[loop]);
                    scannedUser = user;
                    scannedLoop = loop;
                    scannedLimit = limit;
                    ControlFlowGraph.Loop body = loops.get(loop);
                    distance[user] = 1;
                    parent[user] = -1;
                    viaIndexed[user] = false;
                    for (int p = positionOf[user] + 1; p <= limit; p++) {
                        int i = order[p];
                        if (!body.contains(controlFlow.blockOf(i))) {
                            continue;
                        }
                        for (int previous : dependencies[i]) {
                            if (distance[previous] > 0 && distance[previous] + 1 > distance[i]) {
                                distance[i] = distance[previous] + 1;
                                parent[i] = previous;
                                viaIndexed[i] = viaIndexed[previous];
                            }
                        }
                        for (int previous : memoryDependencies[i]) {
                            if (distance[previous] > 0 && distance[previous] + 1 > distance[i]) {
                                distance[i] = distance[previous] + 1;
                                parent[i] = previous;
                                viaIndexed[i] = viaIndexed[previous]
                                        || Arrays.binarySearch(indexedDependencies[i], previous) >= 0;
                            }
                        }
                    }
                }
                if (distance[dependency.writer()] == 0) {
                    continue;
                }
                List<Integer> cycle = new ArrayList<>();
                for (int i = dependency.writer(); i >= 0; i = parent[i]) {
                    cycle.add(i);
                }
                Collections.reverse(cycle);
                String carrier = dependency.register();
                if (!MemoryLocations.isLocation(carrier)) {
                    // Carried in a register, whatever the path: one through indexed accesses
                    // isn't certain, but its carrier is the register.
                    found.add(new Recurrence(loop, carrier, cycle, Carrier.REGISTER));
                } else {
                    found.add(new Recurrence(loop, memory.text(carrier), cycle,
                            MemoryLocations.isIndexed(carrier) || viaIndexed[dependency.writer()]
                                    ? Carrier.INDEXED_MEMORY : Carrier.MEMORY));
                }
            }
        }
        return List.copyOf(found);
    }

    public ControlFlowGraph controlFlow() {
        return controlFlow;
    }

    public int size() {
        return order.length;
    }

    public Instruction instruction(int index) {
        return controlFlow.instructions().get(index);
    }

    /** The registers instruction {@code index} reads and writes, worked out once when the graph was built. */
    RegisterUsage usage(int index) {
        return usage[index];
    }

    /** The writers whose values reach instruction {@code index} within one pass through the code. */
    public int[] dependencies(int index) {
        return dependencies[index].clone();
    }

    /**
     * The instructions that depend on instruction {@code index} within one pass through the
     * code: the inverse of {@link #dependencies}, ascending. The array is shared: callers
     * must not change it.
     */
    int[] users(int index) {
        int[][] all = users;
        if (all == null) {
            int[] counts = new int[dependencies.length];
            for (int[] writers : dependencies) {
                for (int writer : writers) {
                    counts[writer]++;
                }
            }
            all = new int[dependencies.length][];
            for (int i = 0; i < all.length; i++) {
                all[i] = counts[i] == 0 ? NONE : new int[counts[i]];
                counts[i] = 0;
            }
            for (int user = 0; user < dependencies.length; user++) {
                for (int writer : dependencies[user]) {
                    all[writer][counts[writer]++] = user;
                }
            }
            users = all;
        }
        return all[index];
    }

    /**
     * The stores whose values instruction {@code index} loads within one pass through the
     * code: empty unless the graph was built with memory.
     */
    public int[] memoryDependencies(int index) {
        return memoryDependencies[index].clone();
    }

    /**
     * The register the location a memory recurrence is carried through is addressed from
     * ({@code sp} for a spill slot); empty for a register's recurrence, or a location
     * addressed from a loaded pointer.
     */
    public Optional<String> carrierRoot(Recurrence recurrence) {
        if (memory == null || recurrence.carrier() == Carrier.REGISTER) {
            return Optional.empty();
        }
        for (CarriedDependency dependency : carried.get(recurrence.cycle().get(0))) {
            if (dependency.writer() == recurrence.cycle().get(recurrence.length() - 1)
                    && MemoryLocations.isLocation(dependency.register())) {
                return memory.root(dependency.register());
            }
        }
        return Optional.empty();
    }

    /** The stores reaching this load only across a retreating edge, empty for a register-only graph. */
    public int[] loopCarriedMemoryDependencies(int index) {
        return carriedWriters(carried.get(index), true);
    }

    /** The writers whose values reach instruction {@code index} only from a previous loop iteration. */
    public int[] loopCarriedDependencies(int index) {
        return carriedWriters[index].clone();
    }

    /**
     * As {@link #dependencies}, without copying: the array is shared, and callers must not
     * change it.
     */
    int[] writersOf(int index) {
        return dependencies[index];
    }

    /**
     * As {@link #loopCarriedDependencies}, without copying: the array is shared, and callers
     * must not change it.
     */
    int[] carriedWritersOf(int index) {
        return carriedWriters[index];
    }

    /** The length, in instructions, of the longest straight-line chain ending at {@code index}. */
    public int chainLength(int index) {
        return chainLength[index];
    }

    /** Whether some later instruction's longest straight-line chain runs through {@code index}. */
    boolean isExtended(int index) {
        return extended[index];
    }

    /** The indexes on the longest straight-line chain ending at {@code index}, first to last. */
    public List<Integer> longestChainEndingAt(int index) {
        List<Integer> chain = new ArrayList<>(chainLength[index]);
        for (int i = index; i >= 0; i = longest[i]) {
            chain.add(i);
        }
        Collections.reverse(chain);
        return chain;
    }

    /** Every loop-carried cycle, one per loop-carried dependency that closes one. */
    public List<Recurrence> recurrences() {
        return recurrences;
    }

    /**
     * Everything instruction {@code index}'s result depends on within one iteration of
     * {@code loop}: starting from {@code index}, follow the writers of every register each
     * instruction reads, through loads and address arithmetic as well as the arithmetic,
     * without leaving the loop or following loop-carried dependencies. In address order,
     * {@code index} included.
     */
    public List<Integer> dependenciesWithin(int index, int loop) {
        ControlFlowGraph.Loop body = controlFlow.loops().get(loop);
        BitSet seen = new BitSet();
        ArrayDeque<Integer> work = new ArrayDeque<>();
        seen.set(index);
        work.push(index);
        while (!work.isEmpty()) {
            int next = work.pop();
            for (int[] writers : new int[][] {dependencies[next], memoryDependencies[next]}) {
                for (int writer : writers) {
                    if (!seen.get(writer) && body.contains(controlFlow.blockOf(writer))) {
                        seen.set(writer);
                        work.push(writer);
                    }
                }
            }
        }
        return seen.stream().boxed().toList();
    }

    /**
     * The stores in {@code loop} that write out a value produced by one of {@code chain}'s
     * instructions in the same iteration: those whose stored register, not just an
     * address register, was written by the chain. In address order.
     */
    public List<Integer> storesOf(Collection<Integer> chain, int loop) {
        ControlFlowGraph.Loop body = controlFlow.loops().get(loop);
        BitSet members = new BitSet();
        chain.forEach(members::set);
        List<Integer> stores = new ArrayList<>();
        for (int i = 0; i < size(); i++) {
            if (members.get(i) || !body.contains(controlFlow.blockOf(i))) {
                continue;
            }
            for (int writer : storedDependencies[i]) {
                if (members.get(writer)) {
                    stores.add(i);
                    break;
                }
            }
        }
        return stores;
    }
}
