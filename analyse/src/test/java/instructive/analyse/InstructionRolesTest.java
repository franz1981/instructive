package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;

import instructive.analyse.aarch64.Aarch64FrameModel;
import instructive.analyse.x86.X86FrameModel;

import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class InstructionRolesTest {
    private static Map<String, Integer> tags(Architecture architecture, String listing) {
        Listing method = architecture.load(listing);
        InstructionRoles roles = InstructionRoles.find(ControlFlowGraph.of(method.code()), architecture.registers,
                architecture.checks, architecture.induction, architecture.inlineCaches,
                architecture == Architecture.X86 ? new X86FrameModel() : new Aarch64FrameModel());
        Map<String, Integer> tags = new TreeMap<>();
        roles.all().values().forEach(role -> tags.merge(role.tag(), 1, Integer::sum));
        return tags;
    }

    @Test
    void rangeChecksALoopKept() {
        // c[i] = a[i] + b[i] with limit(a) in the condition: not a counted loop, so each array's
        // check stays in it; the call to limit makes C2 save the loop's values around it. C2
        // enters the AArch64 loop in its middle, so the b.lt closing it isn't the graph's back-edge.
        assertEquals(Map.of("loop back-edge", 1, "loop counter", 1, "loop test", 1, "range check", 6,
                "stack reload", 4, "stack spill", 4), tags(Architecture.AARCH64, "add-with-call-in-condition.tsv"));
        // On x86 also an infinite jmp to itself, which closes a loop of one instruction.
        assertEquals(Map.of("loop back-edge", 2, "loop counter", 1, "loop test", 1, "range check", 6,
                "stack reload", 6, "stack spill", 6), tags(Architecture.X86, "add-with-call-in-condition.tsv"));
    }

    @Test
    void inlineCacheOfAMegamorphicCall() {
        // The inline cache data is a 48-bit immediate: mov and two movk on AArch64, one movabs on x86.
        assertEquals(Map.of("inline cache", 3, "loop back-edge", 1, "loop counter", 1, "loop test", 1,
                "stack reload", 3, "stack spill", 1), tags(Architecture.AARCH64, "megamorphic-call-jdk25.tsv"));
        assertEquals(Map.of("inline cache", 1, "loop back-edge", 1, "loop counter", 1, "loop test", 1,
                "stack reload", 2, "stack spill", 1), tags(Architecture.X86, "megamorphic-call-jdk25.tsv"));
    }

    @Test
    void safepointPolls() {
        // The poll after the loop: ldr x11, [x28, #0x30] then ldr wzr, [x11]; on x86 mov r11, qword
        // ptr [r15 + 0x30] then test dword ptr [r11], eax.
        assertEquals(2, tags(Architecture.AARCH64, "sum.tsv").get("safepoint poll"));
        assertEquals(2, tags(Architecture.X86, "sum.tsv").get("safepoint poll"));
    }
}
