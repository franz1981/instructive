package instructive.analyse;

import instructive.analyse.VectorisationModel.Compute;
import instructive.analyse.VectorisationModel.Constant;
import instructive.analyse.VectorisationModel.Load;
import instructive.analyse.VectorisationModel.LoadPair;
import instructive.analyse.VectorisationModel.Memory;
import instructive.analyse.VectorisationModel.Move;
import instructive.analyse.VectorisationModel.Operand;
import instructive.analyse.VectorisationModel.Operation;
import instructive.analyse.VectorisationModel.Register;
import instructive.analyse.VectorisationModel.Reload;
import instructive.analyse.VectorisationModel.Spill;
import instructive.analyse.VectorisationModel.StackSlot;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;

/**
 * Builds the expression a value is computed by within one iteration of a loop, as text
 * that is the same for isomorphic copies: operations with vector equivalents, down to the
 * elements loaded (on x86, also memory operands folded into the operations), constants and
 * values defined outside the loop. Moves, and spills to the stack and the reloads of them,
 * are followed to the value they carry. Anything else (a value carried round the loop, a
 * value with more than one definition, an operation without a vector equivalent) makes
 * the expression {@link #failed}.
 *
 * <p>Used by {@link MissedVectorisationRule}, for the values stores store, and
 * {@link MissedReductionVectorisationRule}, for the elements a reduction combines. One
 * builder builds one expression: it accumulates the instructions it visits.
 */
final class ExpressionBuilder {
    private final VectorisationModel model;
    private final DependencyGraph graph;
    private final BitSet body;

    /** The instructions the expression is built from: operations, loads, moves, spills. */
    final BitSet nodes = new BitSet();
    /** The elements loaded, in the order they appear in the shape. */
    final List<Memory> loads = new ArrayList<>();
    /** The operations. */
    final BitSet operations = new BitSet();
    /** Whether the value reached something an expression can't contain. */
    boolean failed;

    ExpressionBuilder(VectorisationModel model, DependencyGraph graph, BitSet body) {
        this.model = model;
        this.graph = graph;
        this.body = body;
    }

    /** The shape of the value of {@code register} as instruction {@code user} reads it. */
    String shape(int user, String register) {
        int writer = writer(user, register);
        if (writer == -1) {
            return "invariant " + register;
        }
        Optional<Operation> described = writer < 0 ? Optional.empty() : model.describe(graph.instruction(writer));
        if (described.isEmpty()) {
            failed = true;
            return "?";
        }
        nodes.set(writer);
        Operation operation = described.get();
        if (operation instanceof Load load) {
            loads.add(load.from());
            return load.from().shape();
        }
        if (operation instanceof LoadPair pair) {
            Memory element = register.equals(pair.first()) ? pair.firstFrom() : pair.secondFrom();
            loads.add(element);
            return element.shape();
        }
        if (operation instanceof Move move) {
            return shape(writer, move.source());
        }
        if (operation instanceof Reload reload) {
            return spilled(writer, reload.from());
        }
        if (operation instanceof Compute compute) {
            return compute(writer, compute);
        }
        failed = true;
        return "?";
    }

    /** The shape of the value instruction {@code i} computes with {@code compute}. */
    String compute(int i, Compute compute) {
        operations.set(i);
        StringBuilder shape = new StringBuilder(compute.shape()).append(" (");
        for (int source = 0; source < compute.sources().size(); source++) {
            shape.append(source == 0 ? "" : ", ").append(shape(i, compute.sources().get(source)));
        }
        return shape.append(')').toString();
    }

    /** The shape of {@code operand} as instruction {@code user} reads it. */
    String shape(int user, Operand operand) {
        if (operand instanceof Register source) {
            return "(" + shape(user, source.name()) + ")";
        }
        if (operand instanceof Memory memory) {
            loads.add(memory);
            return memory.shape();
        }
        if (operand instanceof StackSlot slot) {
            return "(" + spilled(user, slot) + ")";
        }
        return ((Constant) operand).shape();
    }

    // The shape of the value `user` reloads from `slot`: the value spilled there earlier in
    // the iteration, by the one spill to it in the loop.
    private String spilled(int user, StackSlot slot) {
        int spill = -1;
        String register = null;
        for (int i = body.nextSetBit(0); i >= 0; i = body.nextSetBit(i + 1)) {
            Optional<Operation> operation = model.describe(graph.instruction(i));
            if (operation.isPresent() && operation.get() instanceof Spill stored && stored.to().equals(slot)) {
                if (spill >= 0) {
                    failed = true;
                    return "?";
                }
                spill = i;
                register = stored.register();
            }
        }
        // A reload before the spill, in the loop's address order, reads the previous
        // iteration's value: carried, not an expression of this iteration.
        if (spill < 0 || spill > user || spilling.get(spill)) {
            failed = true;
            return "?";
        }
        // A loop entered in its middle can spill, in address order, before the reload a value
        // computed from the reload: carried round, and followed for ever without this check.
        spilling.set(spill);
        nodes.set(spill);
        String shape = shape(spill, register);
        spilling.clear(spill);
        return shape;
    }

    // The spills whose values are being followed.
    private final BitSet spilling = new BitSet();

    /**
     * The one instruction in the loop that {@code register}'s value at {@code user} comes
     * from within the iteration; -1 if it comes from outside the loop, -2 if from more than
     * one instruction or from the previous iteration.
     */
    int writer(int user, String register) {
        int found = -1;
        for (int writer : graph.dependencies(user)) {
            if (body.get(writer) && graph.usage(writer).writes().contains(register)) {
                if (found != -1) {
                    return -2;
                }
                found = writer;
            }
        }
        for (int writer : graph.loopCarriedDependencies(user)) {
            if (body.get(writer) && graph.usage(writer).writes().contains(register)) {
                return -2;
            }
        }
        return found;
    }
}
