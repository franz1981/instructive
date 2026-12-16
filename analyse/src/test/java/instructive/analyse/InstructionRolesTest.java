package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.analyse.aarch64.Aarch64FrameModel;
import instructive.analyse.aarch64.Aarch64SpillModel;
import instructive.analyse.x86.X86FrameModel;
import instructive.analyse.x86.X86SpillModel;

import instructive.disassemble.Instruction;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class InstructionRolesTest {
    private static Map<String, Integer> tags(Architecture architecture, String listing) {
        Listing method = architecture.load(listing);
        InstructionRoles roles = InstructionRoles.find(ControlFlowGraph.of(method.code()), architecture.registers,
                architecture.checks, architecture.induction, architecture.inlineCaches,
                architecture == Architecture.X86 ? new X86FrameModel() : new Aarch64FrameModel(),
                architecture == Architecture.X86 ? new X86SpillModel() : new Aarch64SpillModel());
        Map<String, Integer> tags = new TreeMap<>();
        roles.all().values().forEach(role -> tags.merge(role.tag(), 1, Integer::sum));
        return tags;
    }

    @Test
    void rangeChecksALoopKept() {
        // c[i] = a[i] + b[i] with limit(a) in the condition: not a counted loop, so each array's
        // check stays in it; the call to limit makes C2 save the loop's values around it (call saves
        // and restores, not spills: the calling convention's). C2
        // enters the AArch64 loop in its middle, so the b.lt closing it isn't the graph's back-edge.
        assertEquals(Map.of("loop back-edge", 1, "loop counter", 1, "loop test", 1, "range check", 6,
                "call restore", 4, "call save", 4), tags(Architecture.AARCH64, "add-with-call-in-condition.tsv"));
        // On x86 also an infinite jmp to itself, which closes a loop of one instruction.
        assertEquals(Map.of("loop back-edge", 2, "loop counter", 1, "loop test", 1, "range check", 6,
                "call restore", 6, "call save", 6), tags(Architecture.X86, "add-with-call-in-condition.tsv"));
    }

    @Test
    void inlineCacheOfAMegamorphicCall() {
        // The inline cache data is a 48-bit immediate: mov and two movk on AArch64, one movabs on x86.
        // The array is kept in [sp] across the call, reloaded each iteration: a stack reload; the
        // stores just before the call and loads just after it are its saves and restores.
        assertEquals(Map.of("inline cache", 3, "loop back-edge", 1, "loop counter", 1, "loop test", 1,
                "call restore", 2, "call save", 1, "stack reload", 1), tags(Architecture.AARCH64, "megamorphic-call-jdk25.tsv"));
        assertEquals(Map.of("inline cache", 1, "loop back-edge", 1, "loop counter", 1, "loop test", 1,
                "call restore", 1, "call save", 1, "stack reload", 1), tags(Architecture.X86, "megamorphic-call-jdk25.tsv"));
    }

    @Test
    void savesAroundCallsIntoTheVm() {
        // list-add's G1 barrier slow paths push the registers the C calling convention lets
        // the callee overwrite (stp x1, x3, [sp, #-0x50]!, then [sp, #0x10]..) before blr x8,
        // and pop them after (ldp ..., ldp x1, x3, [sp], #0x50); its allocation slow paths
        // store live values before calling the runtime and load them after. Each is on a slow
        // path (its block doesn't run every iteration) with the call as its next control flow
        // instruction, or for a load its previous one.
        Listing method = Architecture.AARCH64.load("list-add.tsv");
        InstructionRoles roles = InstructionRoles.find(ControlFlowGraph.of(method.code()),
                Architecture.AARCH64.registers, Architecture.AARCH64.checks, Architecture.AARCH64.induction,
                Architecture.AARCH64.inlineCaches, new Aarch64FrameModel(), new Aarch64SpillModel());
        Map<String, String> at = new TreeMap<>();
        roles.all().forEach((index, role) -> at.put(String.format("+0x%x", method.code().get(index).address()
                - Listing.BASE), role.tag()));
        for (String push : List.of("+0x880", "+0x884", "+0x890", "+0x8ec", "+0x94c", "+0x9bc")) {
            assertEquals("saved for a slow-path call", at.get(push), push);
        }
        for (String pop : List.of("+0x8a8", "+0x8b8", "+0x920", "+0x988", "+0x9f8")) {
            assertEquals("restored after a slow-path call", at.get(pop), pop);
        }
        assertEquals("saved for a slow-path call", at.get("+0x50c"));
        assertEquals("restored after a slow-path call", at.get("+0x54c"));
        assertTrue(roles.all().values().stream().filter(role -> role.tag().equals("saved for a slow-path call"))
                .anyMatch(role -> role.explanation().contains("C calling convention")));
        // The array growth stores the old array (str x19, [sp, #0x40]) before reusing x19 for the
        // new one; its only load is +0x214 ldr x10, [sp, #0x40], fetching the copy's source for
        // the arraycopy call after it (add x0, x10, #0x10; bl): a call sequence.
        assertEquals("call save", at.get("+0x184"));
        assertEquals("loaded for a slow-path call", at.get("+0x214"));
        // Its other values are also loaded after a path that copies inline, with no call: spills.
        assertEquals("stack spill", at.get("+0x118"));
        assertEquals("stack reload", at.get("+0x278"));
        // The pressure listing's loop makes no call: none of its stack accesses are a call's.
        InstructionRoles pressure = InstructionRoles.find(ControlFlowGraph.of(
                        Architecture.AARCH64.load("register-pressure.tsv").code()), Architecture.AARCH64.registers,
                Architecture.AARCH64.checks, Architecture.AARCH64.induction, Architecture.AARCH64.inlineCaches,
                new Aarch64FrameModel(), new Aarch64SpillModel());
        assertTrue(pressure.all().values().stream()
                .noneMatch(role -> role.tag().startsWith("call ") || role.tag().contains("slow-path")));
    }

    @Test
    void safepointPolls() {
        // The poll after the loop: ldr x11, [x28, #0x30] then ldr wzr, [x11]; on x86 mov r11, qword
        // ptr [r15 + 0x30] then test dword ptr [r11], eax.
        assertEquals(2, tags(Architecture.AARCH64, "sum.tsv").get("safepoint poll"));
        assertEquals(2, tags(Architecture.X86, "sum.tsv").get("safepoint poll"));
    }

    @Test
    void spillsIntoFloatingPointRegisters() {
        // x86 slow-divide parks values in xmm registers around idiv (which needs rax and rdx):
        // movd/movq out and back, with no floating point instruction using them in between.
        Listing method = Architecture.X86.load("slow-divide.tsv");
        InstructionRoles roles = InstructionRoles.find(ControlFlowGraph.of(method.code()), Architecture.X86.registers,
                Architecture.X86.checks, Architecture.X86.induction, Architecture.X86.inlineCaches,
                new X86FrameModel(), new X86SpillModel());
        List<String> spills = new ArrayList<>();
        roles.all().forEach((index, role) -> {
            if (role.tag().equals("register spill")) {
                Instruction instruction = method.code().get(index);
                spills.add(String.format("+0x%x %s", instruction.address() - Listing.BASE, instruction.mnemonic()));
            }
        });
        // Throughout the method: rsi is parked in xmm3 from the prologue (+0x1a) on.
        assertEquals("+0x1a movq, +0x58 movq, +0xa0 movq, +0xa5 movq, +0xd0 movd, +0xd4 movq, +0xde movd, "
                + "+0xe3 movq, +0xfb movq, +0x13e movd, +0x158 movd, +0x196 movq, +0x1b9 movd, +0x1bd movd, "
                + "+0x1d8 movq, +0x1e4 movq, +0x243 movq", String.join(", ", spills));
        // The pressure listing spills to the stack only, as register pressure: its loop makes no call.
        InstructionRoles pressure = InstructionRoles.find(ControlFlowGraph.of(
                        Architecture.AARCH64.load("register-pressure.tsv").code()), Architecture.AARCH64.registers,
                Architecture.AARCH64.checks, Architecture.AARCH64.induction, Architecture.AARCH64.inlineCaches,
                new Aarch64FrameModel(), new Aarch64SpillModel());
        assertTrue(pressure.all().values().stream().filter(role -> role.tag().equals("stack reload"))
                .allMatch(role -> role.explanation().contains("register pressure")));
        assertTrue(pressure.all().values().stream().noneMatch(role -> role.tag().equals("register spill")));
    }
}
