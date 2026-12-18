package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.RegisterModel;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToLongFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reports hot innermost loops that spill ({@link RegisterSpills}): C2 ran out of registers for the
 * values the loop keeps (register pressure), or the loop calls out and values live across
 * the call are kept in stack slots. Spills and reloads are found by {@link Spills}: stack
 * slots, and floating point or vector registers used only to park general purpose values.
 * A call's saves and restores (the stores just before a call and loads just after it, and
 * pushes and pops of registers around a call into the VM) aren't counted: the calling
 * convention requires them, however many registers are free.
 *
 * <p>A hot innermost loop (containing no other loop; at least {@code minimumLoopShare} of the method's samples, or
 * any without samples) is reported when its reloads, with the instruction after each (a
 * reload stalls its consumer, where the sample lands), hold at least {@code
 * minimumSpillShare} of its samples (a spill's own samples aren't counted: a store or a move
 * out rarely stalls, and what lands on one is mostly the stall of the instruction before
 * it, as on x86 {@code switch-sorted}, whose spill after an array load has 29 of the loop's
 * 99 samples), or when one is on a cycle carried from iteration to
 * iteration, adding its latency to a computation every iteration waits for (a cycle of
 * nothing but copies, a value the loop never changes parked and fetched back, doesn't):
 * <ul>
 *   <li>a move out to a floating point register and back on a register recurrence
 *       ({@link DependencyGraph#recurrences()});
 *   <li>a stack slot reloaded and stored again each iteration with a value that depends on
 *       the reload, a store-to-load round trip the dependency graph, which doesn't model
 *       memory, can't see: the slot is the same text inside the brackets, with the stack
 *       pointer unchanged in the loop.
 * </ul>
 * Only spills that run on every iteration (their block dominates the loop's back-edges)
 * count as carried: a slow path's saves around a runtime call don't. Likewise the loop's
 * calls are those in blocks with samples or that run every iteration. Without samples every
 * loop with a spill is reported.
 */
public final class RegisterSpillRule {

    /** The default share of the method's samples a loop needs. */
    public static final double DEFAULT_MINIMUM_LOOP_SHARE = 0.1;

    /** The default share of a loop's samples its spills need. */
    public static final double DEFAULT_MINIMUM_SPILL_SHARE = 0.2;

    private static final Pattern SLOT = Pattern.compile("\\[[^\\]]*\\]");

    private final FrameModel frames;
    private final SpillModel moves;
    private final double minimumLoopShare;
    private final double minimumSpillShare;

    public RegisterSpillRule(FrameModel frames, SpillModel moves) {
        this(frames, moves, DEFAULT_MINIMUM_LOOP_SHARE, DEFAULT_MINIMUM_SPILL_SHARE);
    }

    public RegisterSpillRule(FrameModel frames, SpillModel moves, double minimumLoopShare, double minimumSpillShare) {
        this.frames = frames;
        this.moves = moves;
        this.minimumLoopShare = minimumLoopShare;
        this.minimumSpillShare = minimumSpillShare;
    }

    /** The spilling hot loops in {@code instructions}, which must be in address order. */
    public List<RegisterSpills> apply(List<Instruction> instructions, RegisterModel registers,
            ToLongFunction<Instruction> sampleCount) {
        return apply(MethodGraphs.of(instructions, registers), sampleCount);
    }

    /** As {@link #apply(List, RegisterModel, ToLongFunction)}, on graphs shared with other rules. */
    public List<RegisterSpills> apply(MethodGraphs graphs, ToLongFunction<Instruction> sampleCount) {
        RegisterModel registers = graphs.registers();
        ControlFlowGraph controlFlow = graphs.controlFlow();
        DependencyGraph graph = graphs.dependencies();
        Spills spills = Spills.find(graph, registers, frames, moves);
        List<Instruction> code = controlFlow.instructions();
        long[] samples = new long[code.size()];
        long total = 0;
        for (int i = 0; i < code.size(); i++) {
            samples[i] = sampleCount.applyAsLong(code.get(i));
            total += samples[i];
        }
        List<RegisterSpills> found = new ArrayList<>();
        List<ControlFlowGraph.Loop> loops = controlFlow.loops();
        for (int loop = 0; loop < loops.size(); loop++) {
            ControlFlowGraph.Loop body = loops.get(loop);
            if (!innermost(loops, loop)) {
                continue;
            }
            BitSet members = new BitSet();
            boolean calls = false;
            long loopSamples = 0;
            for (int b = body.blocks().nextSetBit(0); b >= 0; b = body.blocks().nextSetBit(b + 1)) {
                ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(b);
                long blockSamples = 0;
                boolean blockCalls = false;
                for (int i = block.start(); i < block.end(); i++) {
                    members.set(i);
                    blockSamples += samples[i];
                    InstructionKind kind = code.get(i).kind();
                    blockCalls |= kind == InstructionKind.CALL || kind == InstructionKind.INDIRECT_CALL;
                }
                loopSamples += blockSamples;
                // A call on a slow path the loop rarely takes (a runtime call, an inline cache
                // miss) doesn't make the loop's spills saves around a call.
                calls |= blockCalls && (blockSamples > 0 || total == 0 || controlFlow.runsEveryIteration(b, body));
            }
            // Spills of this loop's own, not an inner loop's, and not a call's saves and
            // restores, which the calling convention requires whatever the registers.
            List<Integer> own = new ArrayList<>();
            for (Map.Entry<Integer, Spills.Kind> spill : spills.all().entrySet()) {
                if (spill.getValue().spill() && members.get(spill.getKey())
                        && controlFlow.innermostLoop(controlFlow.blockOf(spill.getKey())) == loop) {
                    own.add(spill.getKey());
                }
            }
            if (own.isEmpty() || total > 0 && loopSamples < minimumLoopShare * total) {
                continue;
            }
            BitSet counted = new BitSet();
            for (int i : own) {
                Spills.Kind kind = spills.of(i).orElseThrow();
                if (kind != Spills.Kind.STACK_RELOAD && kind != Spills.Kind.VECTOR_RELOAD) {
                    continue;
                }
                counted.set(i);
                int next = i + 1;
                if (next < code.size() && members.get(next) && controlFlow.blockOf(next) == controlFlow.blockOf(i)) {
                    counted.set(next);
                }
            }
            long spillSamples = counted.stream().mapToLong(i -> samples[i]).sum();
            List<Integer> carried = carried(graph, spills, loop, own, members, code, registers).stream()
                    .filter(i -> controlFlow.runsEveryIteration(controlFlow.blockOf(i), body)).toList();
            if (total > 0 && spillSamples < minimumSpillShare * loopSamples && carried.isEmpty()) {
                continue;
            }
            List<Instruction> stackSpills = new ArrayList<>();
            List<Instruction> stackReloads = new ArrayList<>();
            List<Instruction> vectorSpills = new ArrayList<>();
            List<Instruction> vectorReloads = new ArrayList<>();
            for (int i : own) {
                switch (spills.of(i).orElseThrow()) {
                    case STACK_SPILL -> stackSpills.add(code.get(i));
                    case STACK_RELOAD -> stackReloads.add(code.get(i));
                    case VECTOR_SPILL -> vectorSpills.add(code.get(i));
                    case VECTOR_RELOAD -> vectorReloads.add(code.get(i));
                    case CALL_SAVE, CALL_RESTORE, SLOW_PATH_SAVE, SLOW_PATH_RESTORE, CALL_LOAD, SLOW_PATH_LOAD -> throw new IllegalStateException();
                }
            }
            found.add(new RegisterSpills(code.get(controlFlow.blocks().get(body.header()).start()).address(),
                    loopSamples, spillSamples, stackSpills, stackReloads, vectorSpills, vectorReloads,
                    carried.stream().map(code::get).toList(), calls));
        }
        found.sort((a, b) -> Long.compare(b.spillSamples(), a.spillSamples()));
        return found;
    }

    // The loop's spills on a carried cycle: in a register recurrence, or a stack slot's
    // reload and the store that writes back a value depending on it.
    private List<Integer> carried(DependencyGraph graph, Spills spills, int loop, List<Integer> own, BitSet members,
            List<Instruction> code, RegisterModel registers) {
        BitSet carried = new BitSet();
        for (DependencyGraph.Recurrence recurrence : graph.recurrences()) {
            // A cycle of nothing but copies parks a value the loop never changes: no
            // computation waits longer for it.
            if (recurrence.loop() != loop || recurrence.cycle().stream()
                    .allMatch(i -> spills.of(i).isPresent() || isCopy(code.get(i)))) {
                continue;
            }
            for (int i : recurrence.cycle()) {
                if (spills.of(i).filter(kind -> !kind.stack()).isPresent()) {
                    carried.set(i);
                }
            }
        }
        boolean stackPointerChanges = members.stream()
                .anyMatch(i -> registers.usage(code.get(i)).writes().contains(frames.stackPointer()));
        if (!stackPointerChanges) {
            // Each slot's reloads, then each store to a reloaded slot walked back once.
            Map<String, List<Integer>> reloads = new HashMap<>();
            for (int i : own) {
                if (spills.of(i).orElseThrow() == Spills.Kind.STACK_RELOAD) {
                    reloads.computeIfAbsent(slot(code.get(i)), slot -> new ArrayList<>()).add(i);
                }
            }
            for (int store : own) {
                List<Integer> slotReloads = spills.of(store).orElseThrow() == Spills.Kind.STACK_SPILL
                        ? reloads.get(slot(code.get(store))) : null;
                if (slotReloads == null) {
                    continue;
                }
                Set<Integer> within = new HashSet<>(graph.dependenciesWithin(store, loop));
                if (within.stream().noneMatch(i -> spills.of(i).isEmpty() && !isCopy(code.get(i)))) {
                    continue;
                }
                for (int reload : slotReloads) {
                    if (within.contains(reload)) {
                        carried.set(reload);
                        carried.set(store);
                    }
                }
            }
        }
        return carried.stream().boxed().toList();
    }

    // No other loop's header is in it: an outer loop's own spills (around an inner loop, in
    // C2's strip-mined outer loop) run once per many inner iterations.
    private static boolean innermost(List<ControlFlowGraph.Loop> loops, int loop) {
        for (int other = 0; other < loops.size(); other++) {
            if (loops.get(other).header() != loops.get(loop).header()
                    && loops.get(loop).contains(loops.get(other).header())) {
                return false;
            }
        }
        return true;
    }

    // A plain register copy, which computes nothing.
    private static boolean isCopy(Instruction instruction) {
        return switch (instruction.mnemonic()) {
            case "mov", "movq", "movd", "vmovq", "vmovd", "fmov", "movaps", "movapd", "vmovaps", "vmovapd" ->
                    !instruction.operands().contains("#") && !instruction.operands().contains("[");
            default -> false;
        };
    }

    private static String slot(Instruction instruction) {
        Matcher matcher = SLOT.matcher(instruction.operands());
        return matcher.find() ? matcher.group() : null;
    }
}
