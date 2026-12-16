package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.ToLongFunction;

/**
 * What instructions of a method do for the JVM rather than for the program: the range and
 * null checks C2 kept, values a loop keeps on the stack (across a call, or for want of
 * registers), the control of a loop, safepoint polls and inline cache set-up. A role names
 * the reason an instruction is there, which its mnemonic alone doesn't tell a reader.
 *
 * <p>Roles come from the same models the rules use, so an instruction gets one only where a
 * model recognises it; most instructions, the program's own arithmetic, loads and stores,
 * have none.
 */
public final class InstructionRoles {
    /** A role: a short tag for display beside the instruction, and a sentence explaining it. */
    public record Role(String tag, String explanation) {}

    private final Map<Integer, Role> roles;

    private InstructionRoles(Map<Integer, Role> roles) {
        this.roles = roles;
    }

    /** The role of the instruction at {@code index} in the method's code, if it has one. */
    public Optional<Role> of(int index) {
        return Optional.ofNullable(roles.get(index));
    }

    /** Every role found, by instruction index. */
    public Map<Integer, Role> all() {
        return Collections.unmodifiableMap(roles);
    }

    /** Finds the roles of {@code controlFlow}'s instructions with an architecture's models. */
    public static InstructionRoles find(ControlFlowGraph controlFlow, RegisterModel registers, CheckModel checks,
            InductionModel induction, InlineCacheModel inlineCaches, FrameModel frames, SpillModel moves) {
        List<Instruction> code = controlFlow.instructions();
        Map<Integer, Role> roles = new TreeMap<>();
        // Lowest priority first: a later, more specific role replaces an earlier one.
        spills(controlFlow, registers, frames, moves, roles);
        loopControl(controlFlow, registers, induction, roles);
        checks(code, registers, checks, roles);
        for (int i = 0; i < code.size(); i++) {
            Instruction instruction = code.get(i);
            if (controlFlow.isPatchedEntry(i)) {
                roles.put(i, new Role("not entrant", "The method was made not entrant (replaced by another "
                        + "compilation, or deoptimised) after it was compiled: HotSpot wrote this jump over the nop at "
                        + "its entry, so calls still arriving go to a stub that sends them to the method's current "
                        + "code. The chart continues into the body as it was compiled."));
            } else if (frames.isSafepointPoll(instruction)) {
                roles.put(i, new Role("safepoint poll", "Safepoint poll: reads the thread's polling word, which "
                        + "the JVM arms when it needs every thread to stop (for GC, deoptimisation, a stack walk). "
                        + "Disarmed it costs one load; armed, the load faults and the thread parks."));
            } else if (frames.loadsPollingWord(instruction) && i + 1 < code.size()
                    && frames.isSafepointPoll(code.get(i + 1))) {
                roles.put(i, new Role("safepoint poll", "Loads the address of the thread's polling word, for the "
                        + "safepoint poll that follows."));
            } else if (inlineCaches.loadsInlineCache(instruction)) {
                roles.put(i, new Role("inline cache", "Sets up the inline cache data of the virtual or interface "
                        + "call that follows, which the call's target checks the receiver's class against. C2 makes "
                        + "such a call where it couldn't inline the target or bind the call to one."));
            }
        }
        return new InstructionRoles(roles);
    }

    // Range and null checks as FailedCheckRule finds them, with the compare that sets a
    // range check's flags.
    private static void checks(List<Instruction> code, RegisterModel registers, CheckModel model,
            Map<Integer, Role> roles) {
        ToLongFunction<Instruction> none = instruction -> 0;
        Map<Long, Integer> indexOf = indexOf(code);
        for (FailedCheck check : new FailedCheckRule(model).apply(code, registers, none)) {
            String outcome = check.failure() == FailedCheck.Failure.THROW
                    ? String.format(Locale.ROOT, "to +0x%x, which throws the exception directly: the check has "
                            + "failed before, so C2 compiled the throw in", check.failurePath() - code.get(0).address())
                    : String.format(Locale.ROOT, "to an uncommon trap at +0x%x, which deoptimises the method back to "
                            + "the interpreter to throw", check.failurePath() - code.get(0).address());
            for (Instruction branch : check.checks()) {
                int at = indexOf.get(branch.address());
                if (check.kind() == FailedCheck.Kind.RANGE_CHECK) {
                    roles.put(at, new Role("range check", "Array range check: branches " + outcome + " "
                            + "(ArrayIndexOutOfBoundsException) unless index < length, compared unsigned so that a "
                            + "negative index fails too. "
                            + (check.inLoop() ? "It is inside a loop: C2 couldn't prove the index in bounds for the "
                                    + "whole loop and hoist the check out of it, often because the index doesn't "
                                    + "advance by a constant each iteration." : "")));
                    model.unsignedCompare(code, at).ifPresent(compared -> roles.put(at - 1, new Role("range check",
                            "Compares the index with the array's length (" + String.join(", ", compared)
                                    + ") for the range check that follows.")));
                } else {
                    roles.put(at, new Role("null check", "Null check: branches " + outcome
                            + " (NullPointerException) if the reference is null. C2 usually checks for null "
                            + "implicitly, by letting the access fault; an explicit check like this one is kept "
                            + "where nulls have been seen."));
                }
            }
        }
    }

    // Each loop's back-edges, the compares they branch on and the induction variable's step.
    private static void loopControl(ControlFlowGraph controlFlow, RegisterModel registers, InductionModel induction,
            Map<Integer, Role> roles) {
        List<Instruction> code = controlFlow.instructions();
        Map<Long, Integer> indexOf = indexOf(code);
        for (ControlFlowGraph.Loop loop : controlFlow.loops()) {
            for (int b = loop.blocks().nextSetBit(0); b >= 0; b = loop.blocks().nextSetBit(b + 1)) {
                int last = controlFlow.blocks().get(b).end() - 1;
                Instruction branch = code.get(last);
                Integer target = branch.branchTarget().isPresent() ? indexOf.get(branch.branchTarget().getAsLong()) : null;
                // A branch back to an earlier instruction of the same loop. Where C2 enters a loop in
                // its middle, the graph's retreating edge can be a fall-through instead, so this is
                // the branch a reader sees close the loop, not the graph's back-edge.
                if (target == null || target > last || !loop.contains(controlFlow.blockOf(target))) {
                    continue;
                }
                String start = String.format(Locale.ROOT, "+0x%x", code.get(target).address() - code.get(0).address());
                roles.put(last, new Role("loop back-edge", "The loop's back-edge: jumps back to " + start + " for the "
                        + "next iteration, " + (branch.kind() == InstructionKind.CONDITIONAL_BRANCH
                                ? "while the loop condition holds; falling through leaves the loop."
                                : "unconditionally.")));
                if (branch.kind() != InstructionKind.CONDITIONAL_BRANCH || last == 0) {
                    continue;
                }
                RegisterUsage compare = registers.usage(code.get(last - 1));
                if (!compare.known() || !compare.writes().isEmpty() || compare.reads().isEmpty()) {
                    continue;
                }
                roles.put(last - 1, new Role("loop test", "The loop condition: compares the loop counter with its "
                        + "limit, for the back-edge that follows."));
                counterSteps(controlFlow, loop, registers, induction, compare, roles);
            }
        }
    }

    // The constant steps, inside the loop, of a register the loop's test reads.
    private static void counterSteps(ControlFlowGraph controlFlow, ControlFlowGraph.Loop loop, RegisterModel registers,
            InductionModel induction, RegisterUsage compare, Map<Integer, Role> roles) {
        List<Instruction> code = controlFlow.instructions();
        for (int b = loop.blocks().nextSetBit(0); b >= 0; b = loop.blocks().nextSetBit(b + 1)) {
            ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(b);
            for (int i = block.start(); i < block.end(); i++) {
                Optional<InductionModel.Step> step = induction.step(code.get(i));
                if (step.isEmpty() || Collections.disjoint(registers.usage(code.get(i)).writes(), compare.reads())) {
                    continue;
                }
                long amount = Math.abs(step.get().amount());
                roles.put(i, new Role("loop counter", String.format(Locale.ROOT, "Steps the loop counter by %d per "
                        + "iteration.%s", step.get().amount(), amount > 1 ? String.format(Locale.ROOT, " If the Java "
                        + "loop steps by 1, C2 unrolled it %d times: each iteration of this machine code does the work "
                        + "of %d iterations of the source loop.", amount, amount) : " C2 didn't unroll this loop.")));
            }
        }
    }

    // Loads and stores through the stack pointer inside a loop: a loop body has no frame to
    // set up, so these are a call's saves and restores, or values C2 keeps on the stack for
    // want of registers or because they live across a call.
    private static void spills(ControlFlowGraph controlFlow, RegisterModel registers, FrameModel frames,
            SpillModel moves, Map<Integer, Role> roles) {
        Spills spills = Spills.find(DependencyGraph.of(controlFlow, registers), registers, frames, moves);
        String pressure = "C2 ran out of general purpose registers to keep the value in one";
        for (Map.Entry<Integer, Spills.Kind> spill : spills.all().entrySet()) {
            int i = spill.getKey();
            int loop = controlFlow.innermostLoop(controlFlow.blockOf(i));
            String why = loop >= 0 && calls(controlFlow, controlFlow.loops().get(loop))
                    ? "The loop makes a call, and HotSpot's compiled code keeps no values in registers across a call, "
                            + "so C2 may keep a value live across it in a stack slot throughout the loop."
                    : loop >= 0 ? "The loop makes no call, so this is register pressure: " + pressure
                            + " for the whole loop." : "Register pressure: " + pressure + ".";
            Instruction instruction = controlFlow.instructions().get(i);
            boolean push = registers.usage(instruction).writes().contains(frames.stackPointer());
            roles.put(i, switch (spill.getValue()) {
                case SLOW_PATH_SAVE -> new Role("saved for a slow-path call", push
                        ? "Saves registers below the stack pointer for the call into the VM's own code that follows "
                                + "(a GC barrier's or a runtime stub's slow path): the C calling convention lets the "
                                + "callee overwrite them. Off the loop's usual path: its block doesn't run every "
                                + "iteration. The calling convention's work, not the register allocator's."
                        : "Saves a value to the stack for the slow path's call that follows (into the runtime, as "
                                + "when an allocation's fast path fails, or an uncommon trap): HotSpot's compiled code "
                                + "keeps no values in registers across a call. Off the loop's usual path: its block "
                                + "doesn't run every iteration. The calling convention's work, not register pressure.");
                case SLOW_PATH_RESTORE -> new Role("restored after a slow-path call", push
                        ? "Restores registers saved for the call into the VM's own code before it, moving the stack "
                                + "pointer back. Off the loop's usual path: its block doesn't run every iteration."
                        : "Loads a value saved to the stack for the slow path's call before it: HotSpot's compiled "
                                + "code keeps no values in registers across a call. Off the loop's usual path: its "
                                + "block doesn't run every iteration. The calling convention's work, not register "
                                + "pressure.");
                case CALL_LOAD -> new Role("loaded for a call", "Loads a value saved to the stack for a call, "
                        + "to pass to the call that follows (its argument, or a value moved to the slot the call "
                        + "expects): HotSpot's compiled code keeps no values in registers across a call. The calling "
                        + "convention's work, not register pressure.");
                case SLOW_PATH_LOAD -> new Role("loaded for a slow-path call", "Loads a value saved to the stack "
                        + "for a call, to pass to the slow path's call that follows (its argument, or a value moved "
                        + "to the slot the call expects). Off the loop's usual path: its block doesn't run every "
                        + "iteration. The calling convention's work, not register pressure.");
                case CALL_SAVE -> new Role("call save", push
                        ? "Saves registers below the stack pointer before a call into the VM's own code (a GC "
                                + "barrier's or a runtime stub's slow path): the C calling convention lets the callee "
                                + "overwrite them. The calling convention's work, not the register allocator's."
                        : "Saves a value to the stack for a call: every load of it comes after a call, or fetches it "
                                + "for the call that follows. HotSpot's compiled code keeps no "
                                + "values in registers across a call, so every value live across it (and, before an "
                                + "uncommon trap, every value the interpreter will need) is stored first. The calling "
                                + "convention's work, not register pressure.");
                case CALL_RESTORE -> new Role("call restore", push
                        ? "Restores registers saved before a call into the VM's own code, moving the stack pointer "
                                + "back. The calling convention's work, not the register allocator's."
                        : "Loads a value saved to the stack for a call, after the call: HotSpot's compiled code keeps "
                                + "no values in registers across a call. The calling convention's work, not register "
                                + "pressure.");
                case STACK_RELOAD -> new Role("stack reload", "Reloads a value from a stack slot. " + why
                        + " Each reload is a load on the loop's path.");
                case STACK_SPILL -> new Role("stack spill", "Saves a value to a stack slot. " + why);
                case VECTOR_SPILL -> new Role("register spill", "Moves a value from a general purpose register into "
                        + "a floating point register only to keep it there: no floating point instruction uses it "
                        + "before it is moved back. Register pressure: " + pressure + ", and a floating point "
                        + "register is a cheaper slot than the stack. The move costs a few cycles each way.");
                case VECTOR_RELOAD -> new Role("register spill", "Moves a spilled value back from the floating point "
                        + "register that kept it into a general purpose register, where it is used. Register "
                        + "pressure: " + pressure + ". The move costs a few cycles, on the path of whatever uses "
                        + "the value.");
            });
        }
    }

    // Whether any block of the loop calls out.
    private static boolean calls(ControlFlowGraph controlFlow, ControlFlowGraph.Loop loop) {
        for (int b = loop.blocks().nextSetBit(0); b >= 0; b = loop.blocks().nextSetBit(b + 1)) {
            ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(b);
            for (int i = block.start(); i < block.end(); i++) {
                InstructionKind kind = controlFlow.instructions().get(i).kind();
                if (kind == InstructionKind.CALL || kind == InstructionKind.INDIRECT_CALL) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Map<Long, Integer> indexOf(List<Instruction> code) {
        Map<Long, Integer> indexOf = new HashMap<>();
        for (int i = 0; i < code.size(); i++) {
            indexOf.put(code.get(i).address(), i);
        }
        return indexOf;
    }
}
