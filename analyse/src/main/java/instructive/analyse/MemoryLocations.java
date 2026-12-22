package instructive.analyse;

import instructive.disassemble.Address;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.MemoryAccess;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The memory locations a method's loads and stores can be matched on, so a
 * value carried round a loop through memory can be followed like one carried in a register:
 * a field updated every iteration across a call, a counter in a spill slot, a histogram's
 * {@code hist[x]++}.
 *
 * <p>An access is matched on its address's <em>root</em>, a register its innermost loop
 * doesn't write (an object's or array's base, the stack pointer: a call writes the stack
 * pointer but leaves it as it was, so a register a call both reads and writes isn't counted
 * as written), and its displacement. The base register an access uses is followed back,
 * within its block, through address arithmetic ({@link RegisterModel#computedAddress}:
 * {@code add x13, x2, w0, sxtw #2}, {@code lea}, register copies) to the root; or through a
 * load of a pointer from a location no store in the loop writes (C2 keeps {@code this} in a
 * spill slot across a call, {@code ldr x11, [sp]}), whose root is then that location.
 * <ul>
 *   <li><b>Exact</b>: no index, or an index the loop doesn't write. Two accesses with the
 *       same root and overlapping bytes always meet: a load reads what the store before it
 *       wrote.</li>
 *   <li><b>Indexed</b>: an index loaded from memory in the iteration ({@code hist[data[i]]}),
 *       directly or through arithmetic. Two accesses with the same root, scale and
 *       overlapping displacements meet only when their indexes are equal, which depends on
 *       the data: with repeated keys every update reads the last one's store, with distinct
 *       keys none does.</li>
 * </ul>
 * An index the loop changes otherwise (an induction variable, {@code a[i]}) differs on every
 * iteration, so its accesses aren't matched at all.
 * Accesses are compared in 4-byte granules, so an access is a set of names, one per granule
 * it covers ({@link #loads}, {@link #stores}). Each name starts with {@code [}, so names never
 * collide with register names. Outside loops only fixed offsets from the stack pointer are
 * matched, so a spill and reload can be followed across a call. Accesses of unknown size
 * or address aren't matched. Different roots are taken as different memory: two registers
 * holding the same address in one loop aren't recognised.
 */
public final class MemoryLocations {
    private static final int GRANULE = 4;
    private static final int MAXIMUM_STEPS = 8;
    private static final String[] NONE = new String[0];
    // The index keys of an index the loop changes: loaded from memory (data), or otherwise.
    private static final String DATA = "?";
    private static final String VARIANT = "~";

    private final String[][] exactLoads;
    private final String[][] exactStores;
    private final String[][] indexedLoads;
    private final String[][] indexedStores;
    // Each name's address as an assembler would write it, of the first access with the name.
    private final Map<String, String> texts = new HashMap<>();
    private final Set<String> frame = new HashSet<>();
    // Each name's root register; none for a root that is a loaded pointer.
    private final Map<String, String> roots = new HashMap<>();
    private final boolean anyIndexed;
    private final BitSet changesFrame = new BitSet();

    private MemoryLocations(ControlFlowGraph controlFlow, RegisterModel registers) {
        List<Instruction> code = controlFlow.instructions();
        int size = code.size();
        exactLoads = new String[size][];
        exactStores = new String[size][];
        indexedLoads = new String[size][];
        indexedStores = new String[size][];
        RegisterUsage[] usage = new RegisterUsage[size];
        List<List<MemoryAccess>> accesses = new ArrayList<>(size);
        Optional<String> stackPointer = registers.stackPointer();
        for (int i = 0; i < size; i++) {
            Instruction instruction = code.get(i);
            usage[i] = registers.usage(instruction);
            accesses.add(registers.memoryAccesses(instruction));
            if (stackPointer.isEmpty()) {
                continue;
            }
            String sp = stackPointer.get();
            InstructionKind kind = instruction.kind();
            boolean call = kind == InstructionKind.CALL || kind == InstructionKind.INDIRECT_CALL;
            if (!call && usage[i].writes().contains(sp)) {
                changesFrame.set(i);
            } else if (!accesses.get(i).isEmpty()) {
                if (controlFlow.innermostLoop(controlFlow.blockOf(i)) < 0) {
                    matchSlots(i, accesses.get(i), sp);
                } else {
                    // A store in a loop has its own loop-local name. Don't let a
                    // spill before the loop reach a reload after it through that store.
                    for (MemoryAccess access : accesses.get(i)) {
                        if (access.stores() && sp.equals(access.address().base())) {
                            changesFrame.set(i);
                        }
                    }
                }
            }
        }
        boolean indexed = false;
        for (int loop = 0; loop < controlFlow.loops().size(); loop++) {
            Resolver resolver = new Resolver(controlFlow, registers, usage, accesses, loop, stackPointer);
            if (resolver.opaque) {
                continue;
            }
            for (int i : resolver.members) {
                if (accesses.get(i).isEmpty()) {
                    continue;
                }
                List<String> loads = new ArrayList<>();
                List<String> stores = new ArrayList<>();
                List<String> mayLoad = new ArrayList<>();
                List<String> mayStore = new ArrayList<>();
                for (MemoryAccess access : accesses.get(i)) {
                    Resolved resolved = resolver.resolve(i, access, true, 0);
                    if (resolved == null || VARIANT.equals(resolved.indexKey)) {
                        continue;
                    }
                    List<String> names = names(loop, resolved, access.size(), stackPointer.orElse(null));
                    boolean exact = resolved.index == null || resolver.invariant(resolved.index);
                    if (exact) {
                        if (access.loads()) {
                            loads.addAll(names);
                        }
                        if (access.stores()) {
                            stores.addAll(names);
                        }
                    } else {
                        indexed = true;
                        if (access.loads()) {
                            mayLoad.addAll(names);
                        }
                        if (access.stores()) {
                            mayStore.addAll(names);
                        }
                    }
                }
                exactLoads[i] = loads.toArray(NONE);
                exactStores[i] = stores.toArray(NONE);
                indexedLoads[i] = mayLoad.toArray(NONE);
                indexedStores[i] = mayStore.toArray(NONE);
            }
        }
        this.anyIndexed = indexed;
    }

    // A direct access to a fixed slot identifies it even outside a loop. Only
    // complete granules: adjacent bytes in one granule needn't overlap.
    private void matchSlots(int i, List<MemoryAccess> accesses, String sp) {
        for (MemoryAccess access : accesses) {
            Address address = access.address();
            if (!sp.equals(address.base())) {
                continue;
            }
            if (address.index() != null || access.size() == 0 || access.size() % GRANULE != 0
                    || address.displacement() < 0 || address.displacement() % GRANULE != 0) {
                if (access.stores()) {
                    changesFrame.set(i);
                }
                continue;
            }
            Resolved slot = new Resolved(sp, null, null, 1, address.displacement(), sp);
            List<String> names = names(-1, slot, access.size(), sp);
            if (access.loads()) {
                exactLoads[i] = append(exactLoads[i], names);
            }
            if (access.stores()) {
                exactStores[i] = append(exactStores[i], names);
            }
        }
    }

    private static String[] append(String[] previous, List<String> names) {
        return previous == null ? names.toArray(NONE) : select(previous, names.toArray(NONE));
    }

    // The slot names used outside loops are separate from the loop-local ones.
    static boolean outsideSlot(String name) {
        return name.startsWith("[F:");
    }

    // A call returns with the same stack pointer. An explicit stack adjustment
    // invalidates slot offsets, as does a store to an unknown part of the frame.
    boolean changesFrame(int index) {
        return changesFrame.get(index);
    }

    /** The locations of the accesses in {@code controlFlow}. */
    public static MemoryLocations of(ControlFlowGraph controlFlow, RegisterModel registers) {
        return new MemoryLocations(controlFlow, registers);
    }

    // One name per granule the access covers. An indexed name leaves the index out: any two
    // values of it may be equal.
    private List<String> names(int loop, Resolved resolved, int size, String stackPointer) {
        boolean slot = resolved.root.equals(stackPointer);
        String scope = loop < 0 ? "[F:" : "[L" + loop + ":";
        String prefix = scope + resolved.root + (resolved.index == null ? "" : "+" + resolved.scale + "*"
                + resolved.indexKey) + "@";
        List<String> names = new ArrayList<>();
        long first = Math.floorDiv(resolved.displacement, GRANULE);
        long last = Math.floorDiv(resolved.displacement + size - 1, GRANULE);
        String text = resolved.text(!DATA.equals(resolved.indexKey));
        for (long granule = first; granule <= last; granule++) {
            String name = prefix + granule;
            names.add(name);
            texts.putIfAbsent(name, text);
            if (resolved.root.equals(resolved.rootText)) {
                roots.putIfAbsent(name, resolved.root);
            }
            if (slot) {
                frame.add(name);
            }
        }
        return names;
    }

    /**
     * The locations instruction {@code index} loads from, as names: its exact ones, and with
     * {@code indexed} its indexed ones too.
     */
    public String[] loads(int index, boolean indexed) {
        return select(exactLoads[index], indexed ? indexedLoads[index] : null);
    }

    /** The locations instruction {@code index} stores to, as {@link #loads} names them. */
    public String[] stores(int index, boolean indexed) {
        return select(exactStores[index], indexed ? indexedStores[index] : null);
    }

    private static String[] select(String[] exact, String[] indexed) {
        if (exact == null) {
            return NONE;
        }
        if (indexed == null || indexed.length == 0) {
            return exact;
        }
        String[] both = new String[exact.length + indexed.length];
        System.arraycopy(exact, 0, both, 0, exact.length);
        System.arraycopy(indexed, 0, both, exact.length, indexed.length);
        return both;
    }

    /** Whether any access is indexed by a value its loop changes. */
    public boolean anyIndexed() {
        return anyIndexed;
    }

    /** Whether {@code name} is a location name ({@link #loads}), not a register's. */
    public static boolean isLocation(String name) {
        return name.startsWith("[");
    }

    /** Whether location {@code name} is indexed: its accesses meet only when their indexes do. */
    public static boolean isIndexed(String name) {
        return name.contains("*?");
    }

    /**
     * The address of location {@code name} as it reads, {@code [x2 + 4*? + 0x10]} for an
     * indexed one, {@code [[sp] + 0x10]} for one through a pointer loaded from a spill slot.
     */
    public String text(String name) {
        return texts.getOrDefault(name, name);
    }

    /** The register location {@code name} is addressed from, if it is a register's, not a loaded pointer's. */
    public Optional<String> root(String name) {
        return Optional.ofNullable(roots.get(name));
    }

    /** Whether location {@code name} is in the frame, addressed from the stack pointer: a spill slot. */
    public boolean isFrame(String name) {
        return frame.contains(name);
    }

    // An address followed back to its root. `indexKey` is the index if the loop doesn't write
    // it, DATA if it is loaded in the iteration, VARIANT if the loop changes it otherwise.
    private record Resolved(String root, String index, String indexKey, int scale, long displacement, String rootText) {
        String text(boolean exact) {
            StringBuilder text = new StringBuilder("[").append(rootText);
            if (index != null) {
                text.append(" + ").append(scale == 1 ? "" : scale + "*").append(exact ? index : DATA);
            }
            if (displacement != 0) {
                text.append(displacement < 0 ? " - " : " + ").append(String.format("0x%x", Math.abs(displacement)));
            }
            return text.append(']').toString();
        }
    }

    // Matches the accesses of one loop's own instructions (those whose innermost loop it is).
    private static final class Resolver {
        final ControlFlowGraph controlFlow;
        final RegisterModel registers;
        final RegisterUsage[] usage;
        final List<List<MemoryAccess>> accesses;
        final int loop;
        final Optional<String> stackPointer;
        final List<Integer> members = new ArrayList<>();
        final Set<String> written = new HashSet<>();
        boolean opaque;
        boolean calls;
        // Every store of the loop, exact names without following pointers; null for one whose
        // address can't be followed back.
        final List<String> storedRoots = new ArrayList<>();
        boolean unknownStores;

        Resolver(ControlFlowGraph controlFlow, RegisterModel registers, RegisterUsage[] usage,
                List<List<MemoryAccess>> accesses, int loop, Optional<String> stackPointer) {
            this.controlFlow = controlFlow;
            this.registers = registers;
            this.usage = usage;
            this.accesses = accesses;
            this.loop = loop;
            this.stackPointer = stackPointer;
            ControlFlowGraph.Loop body = controlFlow.loops().get(loop);
            for (int b = body.blocks().nextSetBit(0); b >= 0; b = body.blocks().nextSetBit(b + 1)) {
                ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(b);
                for (int i = block.start(); i < block.end(); i++) {
                    if (!usage[i].known()) {
                        opaque = true;
                    }
                    InstructionKind kind = controlFlow.instructions().get(i).kind();
                    boolean call = kind == InstructionKind.CALL || kind == InstructionKind.INDIRECT_CALL;
                    calls |= call;
                    for (String register : usage[i].writes()) {
                        // A call pushes and pops the return address: the stack pointer is as it was.
                        if (!(call && usage[i].reads().contains(register))) {
                            written.add(register);
                        }
                    }
                    if (controlFlow.innermostLoop(b) == loop) {
                        members.add(i);
                    }
                }
            }
            if (opaque) {
                return;
            }
            for (int b = body.blocks().nextSetBit(0); b >= 0; b = body.blocks().nextSetBit(b + 1)) {
                ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(b);
                for (int i = block.start(); i < block.end(); i++) {
                    for (MemoryAccess access : accesses.get(i)) {
                        if (!access.stores()) {
                            continue;
                        }
                        Resolved resolved = resolve(i, access, false, 0);
                        if (resolved == null || access.size() == 0) {
                            unknownStores = true;
                        } else if (resolved.index == null || invariant(resolved.index)) {
                            storedRoots.add(slot(resolved));
                        } else {
                            // An indexed store may write any element from its root.
                            storedRoots.add(resolved.root + "+*");
                        }
                    }
                }
            }
        }

        boolean invariant(String register) {
            return !written.contains(register);
        }

        private static String slot(Resolved resolved) {
            return resolved.root + (resolved.index == null ? "" : "+" + resolved.scale + "*" + resolved.index) + "@"
                    + resolved.displacement;
        }

        // The access's address followed back to its root; through loaded pointers if
        // `throughLoads`. Null if it can't be.
        Resolved resolve(int at, MemoryAccess access, boolean throughLoads, int depth) {
            Address address = access.address();
            if (address.base() == null || access.size() == 0) {
                return null;
            }
            String base = address.base();
            String index = address.index();
            int scale = address.scale();
            long displacement = address.displacement();
            int position = at;
            // Where the index is read: its value there is the one the address has.
            int indexPosition = at;
            for (int step = 0; step < MAXIMUM_STEPS; step++) {
                if (invariant(base)) {
                    return resolved(base, base, index, indexPosition, scale, displacement);
                }
                int writer = writerBefore(position, base);
                if (writer < 0) {
                    return null;
                }
                Instruction instruction = controlFlow.instructions().get(writer);
                Optional<Map.Entry<String, Address>> computed = registers.computedAddress(instruction);
                if (computed.isPresent() && computed.get().getKey().equals(base)) {
                    Address from = computed.get().getValue();
                    if (from.index() != null) {
                        if (index != null) {
                            return null;
                        }
                        index = from.index();
                        scale = from.scale();
                        indexPosition = writer;
                    }
                    base = from.base();
                    displacement += from.displacement();
                    position = writer;
                    continue;
                }
                if (!throughLoads || depth > 0 || usage[writer].writes().size() != 1) {
                    return null;
                }
                List<MemoryAccess> loaded = accesses.get(writer);
                if (loaded.size() != 1 || !loaded.get(0).loads() || loaded.get(0).stores() || loaded.get(0).size() != 8) {
                    return null;
                }
                // A pointer loaded from a location nothing in the loop writes holds the same
                // value every iteration.
                Resolved pointer = resolve(writer, loaded.get(0), false, depth + 1);
                if (pointer == null || (pointer.index != null && !invariant(pointer.index))
                        || !unwritten(pointer)) {
                    return null;
                }
                return resolved(slot(pointer), pointer.text(true), index, indexPosition, scale, displacement);
            }
            return null;
        }

        // Whether no store in the loop may write the pointer's slot. A frame slot can only be
        // written through the stack pointer; anything else by any store whose address isn't
        // known, or by a call.
        private boolean unwritten(Resolved pointer) {
            String slot = slot(pointer);
            boolean inFrame = pointer.root.equals(stackPointer.orElse(null)) && pointer.index == null;
            if (!inFrame && (unknownStores || calls)) {
                return false;
            }
            for (String stored : storedRoots) {
                if (stored.equals(slot) || stored.equals(pointer.root + "+*")) {
                    return false;
                }
            }
            return true;
        }

        private Resolved resolved(String root, String rootText, String index, int indexPosition, int scale,
                long displacement) {
            if (index == null) {
                return new Resolved(root, null, null, 1, displacement, rootText);
            }
            String key = invariant(index) ? index : loaded(indexPosition, index, 0) ? DATA : VARIANT;
            return new Resolved(root, index, key, scale, displacement, rootText);
        }

        // Whether `register`'s value at `position` comes from a load in the iteration, through
        // at most a few instructions computing from what they read.
        private boolean loaded(int position, String register, int depth) {
            int writer = writerBefore(position, register);
            if (writer < 0 || depth > 3) {
                return false;
            }
            for (MemoryAccess access : accesses.get(writer)) {
                if (access.loads()) {
                    return true;
                }
            }
            for (String read : usage[writer].reads()) {
                if (!invariant(read) && loaded(writer, read, depth + 1)) {
                    return true;
                }
            }
            return false;
        }

        // The instruction that last wrote `register` before `position`, in its block or, back
        // through blocks entered only from the one before them (a range check's branch
        // splits an element's address from its load), in theirs; -1 if there is none on
        // that way, or one whose registers aren't known comes first.
        private int writerBefore(int position, String register) {
            ControlFlowGraph.Loop body = controlFlow.loops().get(loop);
            int block = controlFlow.blockOf(position);
            int i = position - 1;
            for (int blocks = 0; blocks < MAXIMUM_STEPS; blocks++) {
                ControlFlowGraph.BasicBlock basicBlock = controlFlow.blocks().get(block);
                for (; i >= basicBlock.start(); i--) {
                    if (!usage[i].known()) {
                        return -1;
                    }
                    if (usage[i].writes().contains(register)) {
                        return i;
                    }
                }
                List<Integer> predecessors = basicBlock.predecessors();
                if (predecessors.size() != 1 || controlFlow.isRetreating(predecessors.get(0), block)
                        || !body.contains(predecessors.get(0))) {
                    return -1;
                }
                block = predecessors.get(0);
                i = controlFlow.blocks().get(block).end() - 1;
            }
            return -1;
        }
    }
}
