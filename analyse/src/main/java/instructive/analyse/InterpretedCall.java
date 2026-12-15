package instructive.analyse;

import instructive.disassemble.Instruction;
import java.util.List;

/**
 * A call from compiled code into the interpreter: its callee had no compiled code (not
 * compiled yet, deoptimised, excluded, or too big or otherwise not compilable), so every
 * call goes through a C2I adapter, which moves the arguments where the interpreter
 * expects them, and the callee runs interpreted, at a fraction of compiled speed.
 *
 * <p>The agent attributes samples taken in a C2I adapter to the call that reached it and
 * marks that call, which is how this call is known; the callee's own interpreted time is
 * outside this method. A static or statically bound call reaches the adapter through a
 * stub of its own in the method's stub section (load the {@code Method*}, jump to the
 * adapter; on AArch64 after an {@code isb}), which runs only for this call, so its
 * samples are the call's too: on an M2 most of them land there.
 *
 * @param call        the call instruction
 * @param stub        the instructions of the call's own stub in this method, from its target
 *                    to the branch leaving it, or empty if the call targets code outside the
 *                    method
 * @param loopHeader  the address of the first instruction of the innermost loop the call
 *                    is in, or -1 if it isn't in a loop
 * @param samples     the samples on the call and its stub
 * @param loopSamples the samples on the loop's instructions and the stub, or on the
 *                    method's if the call isn't in a loop
 */
public record InterpretedCall(Instruction call, List<Instruction> stub, long loopHeader, long samples,
        long loopSamples) {

    public InterpretedCall {
        stub = List.copyOf(stub);
    }

    /** Whether the call is in a loop. */
    public boolean inLoop() {
        return loopHeader >= 0;
    }

    /** {@link #samples()} as a share of {@link #loopSamples()}, or 0 without samples. */
    public double share() {
        return loopSamples == 0 ? 0 : (double) samples / loopSamples;
    }
}
