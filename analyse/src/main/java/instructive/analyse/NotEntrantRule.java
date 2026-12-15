package instructive.analyse;

import instructive.disassemble.Instruction;
import java.util.ArrayList;
import java.util.List;

/**
 * Finds code made not entrant ({@link NotEntrant}): a patched verified entry, as
 * {@link ControlFlowGraph#isPatchedEntry} recognises one (an unconditional branch out of
 * the method at its first instruction or at a branch target, followed by code nothing
 * reaches). Architecture-neutral: it looks only at instruction kinds and branch targets.
 */
public final class NotEntrantRule {

    /** The patched entries of {@code code}, a method's instructions in address order. */
    public List<NotEntrant> apply(List<Instruction> code) {
        return apply(ControlFlowGraph.of(code));
    }

    /** The patched entries of {@code controlFlow}'s method. */
    public List<NotEntrant> apply(ControlFlowGraph controlFlow) {
        List<NotEntrant> found = new ArrayList<>();
        for (int i = 0; i < controlFlow.instructions().size(); i++) {
            if (controlFlow.isPatchedEntry(i)) {
                found.add(new NotEntrant(controlFlow.instructions().get(i)));
            }
        }
        return found;
    }
}
