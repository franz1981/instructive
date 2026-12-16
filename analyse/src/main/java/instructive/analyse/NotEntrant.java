package instructive.analyse;

import instructive.disassemble.Instruction;

/**
 * Compiled code that was made not entrant after it was compiled: HotSpot overwrote the
 * {@code nop} at its verified entry with a branch to a stub, which sends calls still
 * arriving to the method's current code. C1 code (tiers 1-3) is made not entrant as a
 * matter of course when a higher tier's compilation replaces it; C2 code (tier 4) when it
 * is deoptimised, an assumption it was compiled under having failed (an uncommon trap
 * taken too often, a class loaded that breaks a class hierarchy assumption), or when it is
 * recompiled. The rest of the code is as compiled, before the marking, and its samples were
 * taken while it ran: before it was marked, or in calls and loops still running it.
 *
 * @param entry the branch written over the verified entry
 */
public record NotEntrant(Instruction entry) {}
