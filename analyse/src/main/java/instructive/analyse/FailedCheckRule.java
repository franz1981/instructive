package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.ToLongFunction;

/**
 * Flags explicit null and range checks that branch to a throw or an uncommon trap: signs
 * that the check has failed at that location, or that C2 couldn't eliminate it. See
 * {@link FailedCheck}.
 *
 * <p>A check is a conditional branch whose target is a failure path:
 * <ul>
 *   <li>a throw: code that pops the frame ({@code ldp x29, x30, ...}, {@code pop rbp})
 *       and jumps out of the method without returning. The check has failed here;</li>
 *   <li>for a range check in a loop, an uncommon trap with reason {@code range_check}:
 *       {@code mov w1, #request} ({@code mov esi, request}) with a negative request,
 *       then a call. The loop kept the
 *       check. Other reasons, such as the loop predicates that stand in for eliminated
 *       range checks, aren't checks that remain; null checks that trap are C2 speculating
 *       a reference is never null where the check can't be folded into a load, and a
 *       range check outside a loop is a single access.</li>
 * </ul>
 * It is a null check if it tests a register for zero ({@code cbz}/{@code cbnz},
 * {@code test}/{@code je}) that the guarded code uses as an address, directly or once
 * decoded; a range check if it is an unsigned branch after a compare, or a test for zero
 * of a length that a range check compares against. The {@link CheckModel} describes each
 * of these instructions. Branches inside failure paths, such as a GC barrier's, are ignored.
 * Checks sharing a throw are one bytecode's, so they are one finding; so are the range
 * checks of one loop trapping with the same request, one per unrolled copy.
 *
 * <p>Findings come hottest first.
 */
public final class FailedCheckRule {

    static final int REASON_RANGE_CHECK = 3;

    // How far a failure path is followed before giving up on it.
    private static final int FAILURE_PATH_LIMIT = 48;

    /** The failure path at an address: a throw, or a trap with its request. */
    private record FailurePath(FailedCheck.Failure failure, OptionalInt trapRequest, BitSet instructions) {}

    private final CheckModel model;

    public FailedCheckRule(CheckModel model) {
        this.model = model;
    }

    public List<FailedCheck> apply(List<Instruction> instructions, RegisterModel registers) {
        return apply(instructions, registers, instruction -> 0);
    }

    /** The explicit checks in {@code instructions}, which must be in address order. */
    public List<FailedCheck> apply(
            List<Instruction> instructions, RegisterModel registers, ToLongFunction<Instruction> sampleCount) {
        return apply(MethodGraphs.of(instructions, registers), sampleCount);
    }

    /** As {@link #apply(List, RegisterModel, ToLongFunction)}, on graphs shared with other rules. */
    public List<FailedCheck> apply(MethodGraphs graphs, ToLongFunction<Instruction> sampleCount) {
        List<Instruction> instructions = graphs.code();
        ControlFlowGraph controlFlow = graphs.controlFlow();
        DependencyGraph graph = graphs.dependencies();
        List<Instruction> code = controlFlow.instructions();
        Map<Long, Integer> indexOf = new HashMap<>();
        for (int i = 0; i < code.size(); i++) {
            indexOf.put(code.get(i).address(), i);
        }

        // Every branch to a failure path, and the instructions on those paths.
        Map<Integer, FailurePath> paths = new HashMap<>();
        BitSet onFailurePaths = new BitSet();
        List<Integer> branches = new ArrayList<>();
        for (int i = 0; i < code.size(); i++) {
            Instruction branch = code.get(i);
            if (branch.kind() != InstructionKind.CONDITIONAL_BRANCH || branch.branchTarget().isEmpty()) {
                continue;
            }
            Integer target = indexOf.get(branch.branchTarget().getAsLong());
            if (target == null || target <= i) {
                continue;
            }
            FailurePath path = paths.computeIfAbsent(target, t -> failurePath(code, indexOf, t));
            if (path != null) {
                branches.add(i);
                onFailurePaths.or(path.instructions());
            }
        }

        // Lengths compared by range checks, so that a test of one for zero is one too.
        BitSet rangeChecks = new BitSet();
        for (int i : branches) {
            if (!onFailurePaths.get(i) && model.unsignedCompare(code, i).isPresent()) {
                rangeChecks.set(i);
            }
        }

        Map<List<Object>, List<Integer>> groups = new LinkedHashMap<>();
        for (int i : branches) {
            if (onFailurePaths.get(i)) {
                continue;
            }
            int target = indexOf.get(code.get(i).branchTarget().getAsLong());
            FailurePath path = paths.get(target);
            FailedCheck.Kind kind;
            if (rangeChecks.get(i) || isLengthTest(code, graph, i, rangeChecks)) {
                kind = FailedCheck.Kind.RANGE_CHECK;
            } else if (isNullCheck(code, graph, i)) {
                kind = FailedCheck.Kind.NULL_CHECK;
            } else {
                continue;
            }
            List<Object> key = List.of(kind, target);
            if (path.failure() == FailedCheck.Failure.TRAP) {
                // Only range checks a loop kept: a null check that traps is C2 speculating
                // the reference is never null where it can't fold the check into a load,
                // and a range check outside a loop is one access, nothing to eliminate.
                int reason = (~path.trapRequest().getAsInt() >> 3) & 0x1f;
                int loop = controlFlow.innermostLoop(controlFlow.blockOf(i));
                if (kind != FailedCheck.Kind.RANGE_CHECK || reason != REASON_RANGE_CHECK || loop < 0) {
                    continue;
                }
                // Each unrolled copy traps through a stub of its own: one finding per loop.
                key = List.of(kind, path.trapRequest().getAsInt(), "loop", loop);
            }
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(i);
        }

        List<FailedCheck> findings = new ArrayList<>();
        for (Map.Entry<List<Object>, List<Integer>> group : groups.entrySet()) {
            FailedCheck.Kind kind = (FailedCheck.Kind) group.getKey().get(0);
            int target = indexOf.get(code.get(group.getValue().get(0)).branchTarget().getAsLong());
            FailurePath path = paths.get(target);
            BitSet hot = new BitSet();
            boolean inLoop = false;
            List<Instruction> checks = new ArrayList<>();
            for (int i : group.getValue()) {
                checks.add(code.get(i));
                int block = controlFlow.blockOf(i);
                int loop = controlFlow.innermostLoop(block);
                if (loop >= 0) {
                    inLoop = true;
                    hot.or(controlFlow.loops().get(loop).blocks());
                } else {
                    hot.set(block);
                }
            }
            long samples = 0;
            for (int block = hot.nextSetBit(0); block >= 0; block = hot.nextSetBit(block + 1)) {
                ControlFlowGraph.BasicBlock basicBlock = controlFlow.blocks().get(block);
                for (int i = basicBlock.start(); i < basicBlock.end(); i++) {
                    samples += sampleCount.applyAsLong(code.get(i));
                }
            }
            findings.add(new FailedCheck(kind, path.failure(), checks, code.get(target).address(), path.trapRequest(),
                    inLoop, samples));
        }
        findings.sort(Comparator.comparingLong(FailedCheck::samples).reversed()
                .thenComparingLong(finding -> finding.checks().get(0).address()));
        return findings;
    }

    // Follows the code from `start`, through unconditional branches within the method and
    // past conditional ones, until it returns, traps or leaves the method: a failure path
    // if it traps, or leaves after popping the frame.
    private FailurePath failurePath(List<Instruction> code, Map<Long, Integer> indexOf, int start) {
        BitSet visited = new BitSet();
        boolean teardown = false;
        int i = start;
        for (int steps = 0; steps < FAILURE_PATH_LIMIT && i < code.size() && !visited.get(i); steps++) {
            visited.set(i);
            Instruction instruction = code.get(i);
            OptionalInt request = model.trapRequest(instruction);
            if (request.isPresent()) {
                // The call follows, after any spills.
                for (int j = i + 1; j < Math.min(code.size(), i + 12); j++) {
                    InstructionKind kind = code.get(j).kind();
                    if (kind == InstructionKind.CALL) {
                        visited.set(i, j + 1);
                        return new FailurePath(FailedCheck.Failure.TRAP, request, visited);
                    }
                    if (kind.isControlFlow()) {
                        break;
                    }
                }
            }
            switch (instruction.kind()) {
                case RETURN, INDIRECT_BRANCH, EXCEPTION, UNKNOWN -> {
                    return null;
                }
                case BRANCH -> {
                    Integer target = instruction.branchTarget().isPresent()
                            ? indexOf.get(instruction.branchTarget().getAsLong()) : null;
                    if (target == null) {
                        return teardown ? new FailurePath(FailedCheck.Failure.THROW, OptionalInt.empty(), visited) : null;
                    }
                    i = target;
                    continue;
                }
                default -> teardown |= model.popsFrame(instruction);
            }
            i++;
        }
        return null;
    }

    // A test for zero of a length that a range check compares with: the array is empty.
    private boolean isLengthTest(List<Instruction> code, DependencyGraph graph, int branch, BitSet rangeChecks) {
        OptionalInt test = model.zeroTest(code, branch);
        if (test.isEmpty()) {
            return false;
        }
        BitSet writers = writersOf(graph, test.getAsInt(), tested(graph, test.getAsInt()));
        for (int check = rangeChecks.nextSetBit(0); check >= 0; check = rangeChecks.nextSetBit(check + 1)) {
            int compare = check - 1;
            for (String register : model.unsignedCompare(code, check).orElseThrow()) {
                if (writers.intersects(writersOf(graph, compare, register))) {
                    return true;
                }
            }
        }
        return false;
    }

    // A test for zero of a register the code it guards uses as an address, directly or
    // decoded.
    private boolean isNullCheck(List<Instruction> code, DependencyGraph graph, int branch) {
        OptionalInt test = model.zeroTest(code, branch);
        if (test.isEmpty()) {
            return false;
        }
        // The value the test reads, and what is decoded from it.
        Set<String> addresses = new HashSet<>(Set.of(tested(graph, test.getAsInt())));
        for (int i = branch + 1; i < code.size() && i <= branch + 16; i++) {
            Instruction instruction = code.get(i);
            if (model.dereferences(instruction).stream().anyMatch(addresses::contains)) {
                return true;
            }
            RegisterUsage usage = graph.usage(i);
            if (model.derivesAddress(instruction) && usage.reads().stream().anyMatch(addresses::contains)) {
                addresses.addAll(usage.writes());
            } else {
                addresses.removeAll(usage.writes());
            }
            if (instruction.kind().isControlFlow() && instruction.kind() != InstructionKind.CONDITIONAL_BRANCH) {
                break;
            }
        }
        return false;
    }

    private static String tested(DependencyGraph graph, int test) {
        return graph.usage(test).reads().iterator().next();
    }

    // The instructions writing `register` that reach instruction `i`.
    private static BitSet writersOf(DependencyGraph graph, int i, String register) {
        BitSet writers = new BitSet();
        for (int[] dependencies : new int[][] {graph.dependencies(i), graph.loopCarriedDependencies(i)}) {
            for (int writer : dependencies) {
                if (graph.usage(writer).writes().contains(register)) {
                    writers.set(writer);
                }
            }
        }
        return writers;
    }
}
