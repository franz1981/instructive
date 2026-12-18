package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.function.ToLongFunction;

/**
 * Flags megamorphic calls: virtual or interface calls that dispatch through a vtable or
 * itable stub, where they cost a lookup in the receiver's class and an indirect jump
 * that is often mispredicted.
 *
 * <p>The compiler makes a virtual call it can't bind or inline through an inline cache:
 * it moves the cache's data into a register just before the call ({@code x9} on
 * AArch64, {@code rax} on x86-64, as the {@link InlineCacheModel} describes) and calls a
 * stub. Once the call site has seen too many receiver types, that is a dispatch stub. Calls with one or two receiver
 * types are inlined, or bound directly behind a class check, and have no such setup.
 *
 * <p>An inline cache call isn't megamorphic by itself: one the profile didn't see before
 * compiling goes straight to a single callee, which checks the receiver's class at its
 * entry. What tells them apart is where the samples land. The agent attributes samples
 * in dispatch stubs to the call instruction that reached them, while a call that reaches
 * its target directly hardly ever has samples of its own. So a call is reported when it
 * has at least {@code minimumShare} of the method's samples (without samples, every
 * inline cache call is). Findings come hottest first.
 */
public final class MegamorphicCallRule {

    /** The default share of the method's samples a call needs before it is reported. */
    public static final double DEFAULT_MINIMUM_SHARE = 0.1;

    private final InlineCacheModel model;
    private final double minimumShare;

    public MegamorphicCallRule(InlineCacheModel model) {
        this(model, DEFAULT_MINIMUM_SHARE);
    }

    public MegamorphicCallRule(InlineCacheModel model, double minimumShare) {
        if (!(minimumShare >= 0 && minimumShare <= 1)) {
            throw new IllegalArgumentException("minimum share not in [0, 1]: " + minimumShare);
        }
        this.model = model;
        this.minimumShare = minimumShare;
    }

    /** Every inline cache call in {@code instructions}, ignoring samples. */
    public List<MegamorphicCall> apply(List<Instruction> instructions) {
        return apply(instructions, instruction -> 0);
    }

    /** The megamorphic calls in {@code instructions}, which must be in address order. */
    public List<MegamorphicCall> apply(List<Instruction> instructions, ToLongFunction<Instruction> sampleCount) {
        return apply(MethodGraphs.of(instructions, null), sampleCount);
    }

    /** As {@link #apply(List, ToLongFunction)}, on graphs shared with other rules. */
    public List<MegamorphicCall> apply(MethodGraphs graphs, ToLongFunction<Instruction> sampleCount) {
        ControlFlowGraph controlFlow = graphs.controlFlow();
        List<Instruction> code = controlFlow.instructions();
        long total = 0;
        for (Instruction instruction : code) {
            total += sampleCount.applyAsLong(instruction);
        }
        List<MegamorphicCall> findings = new ArrayList<>();
        for (ControlFlowGraph.BasicBlock block : controlFlow.blocks()) {
            for (int i = block.start(); i < block.end(); i++) {
                Instruction call = code.get(i);
                if (call.kind() != InstructionKind.CALL) {
                    continue;
                }
                // The inline cache's data, loaded just before the call in its block.
                int first = i;
                while (first > block.start() && model.loadsInlineCache(code.get(first - 1))) {
                    first--;
                }
                if (first == i) {
                    continue;
                }
                long samples = sampleCount.applyAsLong(call);
                if (total > 0 && samples < minimumShare * total) {
                    continue;
                }
                int loop = controlFlow.innermostLoop(block.index());
                long loopHeader = -1;
                long loopSamples = total;
                if (loop >= 0) {
                    ControlFlowGraph.Loop innermost = controlFlow.loops().get(loop);
                    loopHeader = code.get(controlFlow.blocks().get(innermost.header()).start()).address();
                    loopSamples = 0;
                    BitSet blocks = innermost.blocks();
                    for (int b = blocks.nextSetBit(0); b >= 0; b = blocks.nextSetBit(b + 1)) {
                        ControlFlowGraph.BasicBlock inLoop = controlFlow.blocks().get(b);
                        for (int j = inLoop.start(); j < inLoop.end(); j++) {
                            loopSamples += sampleCount.applyAsLong(code.get(j));
                        }
                    }
                }
                findings.add(new MegamorphicCall(call, code.subList(first, i), loopHeader, samples, loopSamples));
            }
        }
        findings.sort(Comparator.comparingLong(MegamorphicCall::samples).reversed()
                .thenComparingLong(finding -> finding.call().address()));
        return findings;
    }
}
