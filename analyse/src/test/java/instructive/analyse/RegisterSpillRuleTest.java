package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.analyse.aarch64.Aarch64FrameModel;
import instructive.analyse.aarch64.Aarch64SpillModel;
import instructive.analyse.x86.X86FrameModel;
import instructive.analyse.x86.X86SpillModel;
import instructive.disassemble.Instruction;
import java.util.List;
import org.junit.jupiter.api.Test;

class RegisterSpillRuleTest {

    private static List<RegisterSpills> apply(Architecture architecture, String listing) {
        Listing method = architecture.load(listing);
        return rule(architecture).apply(method.code(), architecture.registers, method::count);
    }

    private static RegisterSpillRule rule(Architecture architecture) {
        return architecture == Architecture.X86 ? new RegisterSpillRule(new X86FrameModel(), new X86SpillModel())
                : new RegisterSpillRule(new Aarch64FrameModel(), new Aarch64SpillModel());
    }

    private static String offsets(List<Instruction> instructions) {
        return String.join(" ", instructions.stream()
                .map(i -> "+0x" + Long.toHexString(i.address() - Listing.BASE) + " " + i.mnemonic()).toList());
    }

    @Test
    void findsRegisterPressure() {
        // 36 long accumulators updated per element (M2, JDK 25): C2 keeps most of them in
        // stack slots, and most of the loop's samples (133 of 188) land on the reloads and
        // the instructions using them.
        // The accumulator in [sp, #0x188] is reloaded by an ldp and stored back by an str
        // each iteration: a store-to-load round trip on its carried cycle.
        List<RegisterSpills> found = apply(Architecture.AARCH64, "register-pressure.tsv");
        assertEquals(1, found.size(), found::toString);
        RegisterSpills spills = found.get(0);
        assertEquals(0x294, spills.loopHeader() - Listing.BASE);
        assertTrue(spills.registerPressure());
        assertFalse(spills.aroundCall());
        assertFalse(spills.callsInLoop());
        assertTrue(spills.stackSpills().size() >= 30, () -> offsets(spills.stackSpills()));
        assertTrue(spills.stackReloads().size() >= 30, () -> offsets(spills.stackReloads()));
        assertTrue(spills.vectorSpills().isEmpty());
        assertTrue(spills.spillSamples() >= 0.6 * spills.loopSamples(),
                () -> spills.spillSamples() + " of " + spills.loopSamples());
        assertTrue(offsets(spills.carried()).contains("+0x2b0 ldp"), () -> offsets(spills.carried()));
        assertTrue(offsets(spills.carried()).contains("+0x2d4 str"), () -> offsets(spills.carried()));
    }

    @Test
    void leavesOutACallsSavesAndRestores() {
        // sum += a[i] with an uninlined limit(a) in the condition, and a monomorphic call: the
        // stack traffic is the sum, index and array stored just before the call and loaded just
        // after it, the calling convention's, so nothing is reported.
        for (String listing : List.of("sum-with-call-in-condition.tsv", "monomorphic-call.tsv")) {
            List<RegisterSpills> found = apply(Architecture.AARCH64, listing);
            assertTrue(found.isEmpty(), () -> listing + ": " + found);
        }
        // A megamorphic call: the array, stored before the loop, is kept in [sp] across the call
        // and reloaded each iteration before it, a spill of a loop that calls; the stores before
        // the call and the loads after it aren't counted.
        Listing method = Architecture.AARCH64.load("megamorphic-call-jdk25.tsv");
        List<RegisterSpills> found = new RegisterSpillRule(new Aarch64FrameModel(), new Aarch64SpillModel(), 0, 0)
                .apply(method.code(), Architecture.AARCH64.registers, method::count);
        assertEquals(1, found.size(), found::toString);
        RegisterSpills spills = found.get(0);
        assertEquals("+0x68 ldr", offsets(spills.instructions()));
        assertTrue(spills.aroundCall());
        assertFalse(spills.registerPressure());
    }

    @Test
    void findsSpillsIntoXmmRegisters() {
        // x86 slow-divide: idiv needs rax and rdx, so C2 parks values in xmm registers with
        // movd/movq, and keeps the sum in [rsp]: add eax, dword ptr [rsp] ... mov dword ptr
        // [rsp], r9d, a round trip through memory on the sum's carried cycle.
        List<RegisterSpills> found = apply(Architecture.X86, "slow-divide.tsv");
        assertEquals(1, found.size(), found::toString);
        RegisterSpills spills = found.get(0);
        assertTrue(spills.registerPressure());
        assertFalse(spills.callsInLoop());
        assertEquals("+0xd0 movd +0xd4 movq +0xde movd", offsets(spills.vectorSpills()));
        assertEquals(6, spills.vectorReloads().size(), () -> offsets(spills.vectorReloads()));
        assertEquals("+0x16f add +0x17b mov", offsets(spills.carried()));
    }

    @Test
    void findsACounterCarriedThroughAnXmmRegister() {
        // x86 String.charAt sum: the loop's index lives in xmm0 between iterations.
        List<RegisterSpills> found = apply(Architecture.X86, "string-latin1.tsv");
        assertEquals(1, found.size(), found::toString);
        assertEquals("+0xd3 movd +0x175 movd", offsets(found.get(0).carried()));
    }

    @Test
    void ignoresASpillLandingAfterALoad() {
        // x86 switch over sorted data: the array base is parked in xmm0, moved out after its
        // load. 29 of 99 samples land on that move, but they are the load's: a spill's own
        // samples aren't counted, and the cycle of copies changes no computation.
        assertTrue(apply(Architecture.X86, "switch-sorted.tsv").isEmpty());
    }

    @Test
    void ignoresMovesTheFloatingPointCodeUses() {
        // Synthetic loops (clang): a GPR moved to a floating point register and straight back
        // is a spill; one added to with addsd/fadd in between isn't. On x86 the reloaded rax
        // is then summed into (add rax, rcx), so the spill is on the sum's carried cycle; on
        // AArch64 the reloaded x1 is added into x3, and x1 itself carries nothing.
        List<Instruction> x86 = Listing.decode(Architecture.X86.disassembler,
                "66 48 0f 6e c0", "48 83 c1 01", "66 48 0f 7e c0", "48 01 c8", "48 39 d1", "7c ea", "c3",
                "66 48 0f 6e c0", "f2 0f 58 c1", "66 48 0f 7e c0", "48 83 c1 01", "48 39 d1", "7c e9", "c3");
        List<Instruction> aarch64 = Listing.decode(Architecture.AARCH64.disassembler,
                "20 00 67 9e", "42 04 00 91", "01 00 66 9e", "63 00 01 8b", "5f 00 04 eb", "6b ff ff 54",
                "c0 03 5f d6",
                "20 00 67 9e", "00 28 61 1e", "01 00 66 9e", "42 04 00 91", "5f 00 04 eb", "6b ff ff 54",
                "c0 03 5f d6");
        for (Architecture architecture : List.of(Architecture.X86, Architecture.AARCH64)) {
            List<Instruction> code = architecture == Architecture.X86 ? x86 : aarch64;
            List<RegisterSpills> found = rule(architecture).apply(code, architecture.registers, i -> 0);
            assertEquals(1, found.size(), () -> architecture.directory + found);
            RegisterSpills spills = found.get(0);
            assertEquals(0, spills.loopHeader() - Listing.BASE);
            assertEquals(1, spills.vectorSpills().size());
            assertEquals(1, spills.vectorReloads().size());
            assertTrue(spills.registerPressure());
            assertEquals(architecture == Architecture.X86 ? "+0x0 movq +0x9 movq" : "",
                    offsets(spills.carried()));
        }
    }

    @Test
    void reportsNothingWithoutSpills() {
        for (String listing : List.of("hash-code.tsv", "daxpy.tsv", "linked-list-sum.tsv")) {
            assertTrue(apply(Architecture.AARCH64, listing).isEmpty(), listing);
            assertTrue(apply(Architecture.X86, listing).isEmpty(), "x86/" + listing);
        }
    }
}
