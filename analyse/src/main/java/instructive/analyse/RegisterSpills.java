package instructive.analyse;

import instructive.disassemble.Instruction;
import java.util.List;

/**
 * A hot loop whose values don't fit in registers: spills and reloads ({@link Spills}) hold a
 * large share of its samples, or sit on the cycle each iteration waits for.
 *
 * @param loopHeader    the address of the loop's first instruction
 * @param loopSamples   the samples on the loop's instructions
 * @param spillSamples  the samples on its reloads and on the instruction after each (its
 *                      consumer waits for it), each counted once; not on spills, whose
 *                      samples are mostly the stall of the instruction before them
 * @param stackSpills   stores to stack slots
 * @param stackReloads  reads of stack slots, loads or (x86) instructions they're folded into
 * @param vectorSpills  moves from general purpose into floating point or vector registers
 *                      whose value no floating point or vector instruction uses
 * @param vectorReloads moves of such values back
 * @param carried       spills and reloads on a loop-carried cycle: moves out to a floating
 *                      point register and back on a register recurrence, or a stack slot
 *                      reloaded and stored again each iteration, a store-to-load round trip
 *                      the value makes every iteration
 * @param callsInLoop   whether the loop makes a call: HotSpot keeps no values in registers
 *                      across a call, so values live across one are saved to the stack
 */
public record RegisterSpills(long loopHeader, long loopSamples, long spillSamples, List<Instruction> stackSpills,
        List<Instruction> stackReloads, List<Instruction> vectorSpills, List<Instruction> vectorReloads,
        List<Instruction> carried, boolean callsInLoop) {

    public RegisterSpills {
        stackSpills = List.copyOf(stackSpills);
        stackReloads = List.copyOf(stackReloads);
        vectorSpills = List.copyOf(vectorSpills);
        vectorReloads = List.copyOf(vectorReloads);
        carried = List.copyOf(carried);
    }

    /** Stack slots saved around a call: the loop calls out and spills to the stack. */
    public boolean aroundCall() {
        return callsInLoop && !(stackSpills.isEmpty() && stackReloads.isEmpty());
    }

    /**
     * Register pressure: spills into floating point registers (never kept across a call), or
     * to the stack in a loop that makes no call.
     */
    public boolean registerPressure() {
        return !(vectorSpills.isEmpty() && vectorReloads.isEmpty())
                || !callsInLoop && !(stackSpills.isEmpty() && stackReloads.isEmpty());
    }

    /** Every spill and reload, in address order. */
    public List<Instruction> instructions() {
        return java.util.stream.Stream.of(stackSpills, stackReloads, vectorSpills, vectorReloads)
                .flatMap(List::stream).sorted(java.util.Comparator.comparingLong(Instruction::address)).toList();
    }
}
