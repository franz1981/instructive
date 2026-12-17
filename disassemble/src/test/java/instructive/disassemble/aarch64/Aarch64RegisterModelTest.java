package instructive.disassemble.aarch64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Address;
import instructive.disassemble.Instruction;
import instructive.disassemble.MemoryAccess;
import instructive.disassemble.RegisterUsage;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class Aarch64RegisterModelTest {
    private static final Pattern CANONICAL = Pattern.compile("x([0-9]|[12][0-9]|30)|sp|v([0-9]|[12][0-9]|3[01])|p([0-9]|1[0-5])");

    private final Aarch64Disassembler disassembler = new Aarch64Disassembler();
    private final Aarch64RegisterModel registers = new Aarch64RegisterModel();

    @Test
    void dataProcessingWritesTheFirstOperand() {
        assertUsage(0x8b0e014a, "add x10, x10, x14", Set.of("x10", "x14"), Set.of("x10"));
        // w and x views are the same register.
        assertUsage(0x4b04016b, "sub w11, w11, w4", Set.of("x11", "x4"), Set.of("x11"));
        assertUsage(0x531b688b, "lsl w11, w4, #5", Set.of("x4"), Set.of("x11"));
        assertUsage(0x9b0e358d, "madd x13, x12, x14, x13", Set.of("x12", "x14", "x13"), Set.of("x13"));
        // The zero register carries no data.
        assertUsage(0x9a8203e2, "csel x2, xzr, x2, eq", Set.of("x2"), Set.of("x2"));
        assertUsage(0x910003fd, "mov x29, sp", Set.of("sp"), Set.of("x29"));
        assertUsage(0x1e600864, "fmul d4, d3, d0", Set.of("v3", "v0"), Set.of("v4"));
        assertUsage(0x9e660020, "fmov x0, d1", Set.of("v1"), Set.of("x0"));
        assertUsage(0x9a9f07e0, "cset x0, ne", Set.of(), Set.of("x0"));
    }

    @Test
    void partialWritesAlsoReadTheDestination() {
        assertUsage(0xf2a28c48, "movk x8, #0x1462, lsl #16", Set.of("x8"), Set.of("x8"));
        assertUsage(0xb3780c20, "bfi x0, x1, #8, #4", Set.of("x0", "x1"), Set.of("x0"));
    }

    @Test
    void instructionsStartingWithBAreNotAllBranches() {
        assertUsage(0x0a24006c, "bic w12, w3, w4", Set.of("x3", "x4"), Set.of("x12"));
        assertUsage(0x33031c20, "bfxil w0, w1, #3, #5", Set.of("x0", "x1"), Set.of("x0"));
        assertUsage(0x14000002, "b 0x8", Set.of(), Set.of());
    }

    @Test
    void comparesAndBranchesOnlyRead() {
        assertUsage(0x6b0a011f, "cmp w8, w10", Set.of("x8", "x10"), Set.of());
        assertUsage(0xf240041f, "tst x0, #0x3", Set.of("x0"), Set.of());
        assertUsage(0xb4000780, "cbz x0, 0xf0", Set.of("x0"), Set.of());
        assertUsage(0x36000088, "tbz w8, #0x0, 0x10", Set.of("x8"), Set.of());
        assertUsage(0x54000040, "b.eq 0x8", Set.of(), Set.of());
        assertUsage(0xd61f0100, "br x8", Set.of("x8"), Set.of());
    }

    @Test
    void callsUseTheLinkRegister() {
        assertUsage(0x94000002, "bl 0x8", Set.of(), Set.of("x30"));
        assertUsage(0xd63f0100, "blr x8", Set.of("x8"), Set.of("x30"));
        assertUsage(0xd65f03c0, "ret", Set.of("x30"), Set.of());
        assertUsage(0xd65f0020, "ret x1", Set.of("x1"), Set.of());
    }

    @Test
    void loadsWriteDestinationsAndReadAddresses() {
        assertUsage(0xb9400828, "ldr w8, [x1, #0x8]", Set.of("x1"), Set.of("x8"));
        assertUsage(0xf8627820, "ldr x0, [x1, x2, lsl #3]", Set.of("x1", "x2"), Set.of("x0"));
        assertUsage(0xa9410fe2, "ldp x2, x3, [sp, #0x10]", Set.of("sp"), Set.of("x2", "x3"));
        assertUsage(0x18000128, "ldr w8, 0x24", Set.of(), Set.of("x8"));
        // The safepoint poll loads into the zero register.
        assertUsage(0xb940017f, "ldr wzr, [x11]", Set.of("x11"), Set.of());
        assertUsage(0x3dc00820, "ldr q0, [x1, #0x20]", Set.of("x1"), Set.of("v0"));
    }

    @Test
    void storesOnlyReadUnlessTheyWriteBack() {
        assertUsage(0xf90007e2, "str x2, [sp, #0x8]", Set.of("x2", "sp"), Set.of());
        assertUsage(0xa9010fe2, "stp x2, x3, [sp, #0x10]", Set.of("x2", "x3", "sp"), Set.of());
        // Pre- and post-indexed addressing updates the base.
        assertUsage(0xa9bf7bfd, "stp x29, x30, [sp, #-0x10]!", Set.of("x29", "x30", "sp"), Set.of("sp"));
        assertUsage(0xa8c133e8, "ldp x8, x12, [sp], #0x10", Set.of("sp"), Set.of("x8", "x12", "sp"));
        assertUsage(0xf8408c20, "ldr x0, [x1, #0x8]!", Set.of("x1"), Set.of("x0", "x1"));
    }

    @Test
    void storesDistinguishTheirDataFromTheirAddress() {
        assertStored(0xb9002d6e, "str w14, [x11, #0x2c]", Set.of("x14"));
        assertStored(0xa9010fe2, "stp x2, x3, [sp, #0x10]", Set.of("x2", "x3"));
        assertStored(0xa9bf7bfd, "stp x29, x30, [sp, #-0x10]!", Set.of("x29", "x30"));
        assertStored(0x889ffd28, "stlr w8, [x9]", Set.of("x8"));
        assertStored(0xc8027c20, "stxr w2, x0, [x1]", Set.of("x0"));
        assertStored(0xb820005f, "stadd w0, [x2]", Set.of("x0"));
        assertStored(0x88e8fd4d, "casal w8, w13, [x10]", Set.of("x13"));
        assertStored(0xf8e08041, "swpal x0, x1, [x2]", Set.of("x0"));
        assertStored(0xf8408c20, "ldr x0, [x1, #0x8]!", Set.of());
        assertStored(0x0b0c01cc, "add w12, w14, w12", Set.of());
    }

    @Test
    void atomicsReadAndWriteTheRightOperands() {
        assertUsage(0x88e8fd4d, "casal w8, w13, [x10]", Set.of("x8", "x13", "x10"), Set.of("x8"));
        assertUsage(0xf8e00062, "ldaddal x0, x2, [x3]", Set.of("x0", "x3"), Set.of("x2"));
        assertUsage(0xf8e08041, "swpal x0, x1, [x2]", Set.of("x0", "x2"), Set.of("x1"));
        assertUsage(0xb820005f, "stadd w0, [x2]", Set.of("x0", "x2"), Set.of());
        assertUsage(0xc8027c20, "stxr w2, x0, [x1]", Set.of("x0", "x1"), Set.of("x2"));
        assertUsage(0xc85f7c20, "ldxr x0, [x1]", Set.of("x1"), Set.of("x0"));
        assertUsage(0x889ffd28, "stlr w8, [x9]", Set.of("x8", "x9"), Set.of());
    }

    @Test
    void advancedSimd() {
        assertUsage(0x4ea28420, "add v0.4s, v1.4s, v2.4s", Set.of("v1", "v2"), Set.of("v0"));
        assertUsage(0x0e0c3c20, "mov w0, v1.s[1]", Set.of("v1"), Set.of("x0"));
        assertUsage(0x4e826820, "trn2 v0.4s, v1.4s, v2.4s", Set.of("v1", "v2"), Set.of("v0"));
        assertUsage(0x1e610400, "fccmp d0, d1, #0x0, eq", Set.of("v0", "v1"), Set.of());
        // Accumulating, and writing one lane or the high half, keep the rest of the destination.
        assertUsage(0x4ea39441, "mla v1.4s, v2.4s, v3.4s", Set.of("v1", "v2", "v3"), Set.of("v1"));
        assertUsage(0x4e0c1c20, "mov v0.s[1], w1", Set.of("v0", "x1"), Set.of("v0"));
        assertUsage(0x4e612820, "xtn2 v0.8h, v1.4s", Set.of("v0", "v1"), Set.of("v0"));
        assertUsage(0x0d409020, "ld1 { v0.s }[1], [x1]", Set.of("v0", "x1"), Set.of("v0"));
        // Structures: every register of the list, and post-indexing by a register writes back.
        assertUsage(0x4cc2a820, "ld1 { v0.4s, v1.4s }, [x1], x2", Set.of("x1", "x2"), Set.of("v0", "v1", "x1"));
        assertUsage(0x4c9fafe2, "st1 { v2.2d, v3.2d }, [sp], #32", Set.of("v2", "v3", "sp"), Set.of("sp"));
        assertStored(0x4c007820, "st1 { v0.4s }, [x1]", Set.of("v0"));
    }

    @Test
    void sve() {
        // z overlaps v; predicates are registers of their own.
        assertUsage(0x04b10210, "add z16.s, z16.s, z17.s", Set.of("v16", "v17"), Set.of("v16"));
        assertUsage(0x25b31540, "whilelt p0.s, x10, x19", Set.of("x10", "x19"), Set.of("p0"));
        assertUsage(0x2550dc00, "ptest p7, p0.b", Set.of("p7", "p0"), Set.of());
        // Merging keeps the destination's inactive elements; zeroing doesn't.
        assertUsage(0x0416be10, "abs z16.b, p7/m, z16.b", Set.of("p7", "v16"), Set.of("v16"));
        assertUsage(0x04d35e51, "mla z17.d, p7/m, z18.d, z19.d", Set.of("p7", "v17", "v18", "v19"), Set.of("v17"));
        assertUsage(0x25035bf3, "mov p3.b, p6/m, p15.b", Set.of("p3", "p6", "p15"), Set.of("p3"));
        assertUsage(0x05100030, "mov z16.b, p0/z, #0x1", Set.of("p0"), Set.of("v16"));
        // Counts update the destination.
        assertUsage(0x0430e3e8, "incb x8", Set.of("x8"), Set.of("x8"));
        assertUsage(0x252c8800, "incp x0, p0.b", Set.of("x0", "p0"), Set.of("x0"));
        assertUsage(0xa541a150, "ld1w { z16.s }, p0/z, [x10, #0x1, mul vl]", Set.of("p0", "x10"), Set.of("v16"));
        assertUsage(0x858007e0, "ldr p0, [sp, #0x1, mul vl]", Set.of("sp"), Set.of("p0"));
        // The governing predicate is read, not stored.
        assertStored(0xe541fd70, "st1w { z16.s }, p7, [x11, #0x1, mul vl]", Set.of("v16"));
        assertStored(0xe58007e0, "str p0, [sp, #0x1, mul vl]", Set.of("p0"));
    }

    @Test
    void systemInstructions() {
        assertUsage(0xd53bd040, "mrs x0, TPIDR_EL0", Set.of(), Set.of("x0"));
        assertUsage(0xd51b4402, "msr FPCR, x2", Set.of("x2"), Set.of());
        assertUsage(0xd50b7420, "dc zva, x0", Set.of("x0"), Set.of());
        assertUsage(0xd503201f, "nop", Set.of(), Set.of());
        assertUsage(0xd5033bbf, "dmb ish", Set.of(), Set.of());
    }

    @Test
    void undecodedInstructionsAreUnknown() {
        // prfb #0xf, p5, [x26, z10.s, uxtw] (SVE)
        Instruction simd = disassembler.decode(0x842a174f, 0);
        RegisterUsage usage = registers.usage(simd);
        assertFalse(usage.known());
        assertEquals(RegisterUsage.UNKNOWN, usage);
    }

    @Test
    void namesEveryRegisterCanonicallyAcrossTheVectors() throws IOException {
        List<String> problems = new ArrayList<>();
        int checked = 0;
        for (String line : resource("llvm-vectors.tsv")) {
            String[] fields = line.split("\t");
            Instruction instruction =
                    disassembler.decode(Integer.parseUnsignedInt(fields[1], 16), Long.parseUnsignedLong(fields[0], 16));
            RegisterUsage usage;
            List<MemoryAccess> accesses;
            Optional<Map.Entry<String, Address>> computed;
            try {
                usage = registers.usage(instruction);
                accesses = registers.memoryAccesses(instruction);
                computed = registers.computedAddress(instruction);
            } catch (RuntimeException e) {
                problems.add(instruction.text() + ": " + e);
                continue;
            }
            checked++;
            // Addresses name registers as usage does.
            List<Address> addresses = new ArrayList<>(accesses.stream().map(MemoryAccess::address).toList());
            computed.ifPresent(entry -> addresses.add(entry.getValue()));
            for (Address address : addresses) {
                for (String register : java.util.Arrays.asList(address.base(), address.index())) {
                    if (register != null && !usage.reads().contains(register)) {
                        problems.add(instruction.text() + ": address register " + register);
                    }
                }
            }
            for (String register : union(usage.reads(), usage.writes())) {
                if (!CANONICAL.matcher(register).matches()) {
                    problems.add(instruction.text() + ": " + register);
                }
            }
        }
        assertTrue(checked > 5000);
        assertEquals(List.of(), problems.subList(0, Math.min(20, problems.size())), problems.size() + " problems");
    }

    @Test
    void memoryAccessesGiveTheirAddressSizeAndDirection() {
        assertAccess(0xb94011b1, "ldr w17, [x13, #0x10]", new MemoryAccess(Address.of("x13", 0x10), 4, true, false));
        assertAccess(0xb90011b0, "str w16, [x13, #0x10]", new MemoryAccess(Address.of("x13", 0x10), 4, false, true));
        assertAccess(0x39404180, "ldrb w0, [x12, #0x10]", new MemoryAccess(Address.of("x12", 0x10), 1, true, false));
        assertAccess(0x3dc005f0, "ldr q16, [x15, #0x10]", new MemoryAccess(Address.of("x15", 0x10), 16, true, false));
        // A pair is both registers' bytes; pre-indexed at the new address, post-indexed at the old.
        assertAccess(0xa9037bfd, "stp x29, x30, [sp, #0x30]", new MemoryAccess(Address.of("sp", 0x30), 16, false, true));
        assertAccess(0xa9bf7bfd, "stp x29, x30, [sp, #-0x10]!",
                new MemoryAccess(Address.of("sp", -0x10), 16, false, true));
        assertAccess(0xa8c42fea, "ldp x10, x11, [sp], #0x40", new MemoryAccess(Address.of("sp", 0), 16, true, false));
        // A register index, scaled by its shift.
        assertAccess(0x382d7a7f, "strb wzr, [x19, x13, lsl #0]",
                new MemoryAccess(new Address("x19", "x13", 1, 0), 1, false, true));
        // Atomics read and write memory.
        assertAccess(0xf8eb014a, "ldaddal x11, x10, [x10]", new MemoryAccess(Address.of("x10", 0), 8, true, true));
        assertAccess(0x88e8fd40, "casal w8, w0, [x10]", new MemoryAccess(Address.of("x10", 0), 4, true, true));
        // SVE's length isn't known.
        assertAccess(0xa540bdd0, "ld1w { z16.s }, p7/z, [x14]", new MemoryAccess(Address.of("x14", 0), 0, true, false));
        assertNoAccess(0xf9800151, "prfm pstl1strm, [x10]");
        assertNoAccess(0x8b0e014a, "add x10, x10, x14");
    }

    @Test
    void addressArithmeticGivesTheAddressComputed() {
        assertComputed(0x8b20c84d, "add x13, x2, w0, sxtw #2", "x13", new Address("x2", "x0", 4, 0));
        assertComputed(0x8b2ec14c, "add x12, x10, w14, sxtw", "x12", new Address("x10", "x14", 1, 0));
        assertComputed(0xaa1d03ec, "mov x12, x29", "x12", Address.of("x29", 0));
        assertComputed(0xd14053e9, "sub x9, sp, #0x14, lsl #12", "x9", Address.of("sp", -0x14000));
        // A 32-bit result isn't an address.
        assertEquals(Optional.empty(), registers.computedAddress(disassembler.decode(0x11000631, 0)));
        assertEquals(Optional.of("sp"), registers.stackPointer());
    }

    private void assertAccess(int word, String text, MemoryAccess access) {
        Instruction instruction = disassembler.decode(word, 0);
        assertEquals(text, instruction.text());
        assertEquals(List.of(access), registers.memoryAccesses(instruction), text);
    }

    private void assertNoAccess(int word, String text) {
        Instruction instruction = disassembler.decode(word, 0);
        assertEquals(text, instruction.text());
        assertEquals(List.of(), registers.memoryAccesses(instruction), text);
    }

    private void assertComputed(int word, String text, String destination, Address address) {
        Instruction instruction = disassembler.decode(word, 0);
        assertEquals(text, instruction.text());
        assertEquals(Optional.of(Map.entry(destination, address)), registers.computedAddress(instruction), text);
    }

    private void assertUsage(int word, String text, Set<String> reads, Set<String> writes) {
        Instruction instruction = disassembler.decode(word, 0);
        assertEquals(text, instruction.text());
        RegisterUsage usage = registers.usage(instruction);
        assertTrue(usage.known(), text);
        assertEquals(reads, usage.reads(), text + " reads");
        assertEquals(writes, usage.writes(), text + " writes");
    }

    private void assertStored(int word, String text, Set<String> stored) {
        Instruction instruction = disassembler.decode(word, 0);
        assertEquals(text, instruction.text());
        RegisterUsage usage = registers.usage(instruction);
        assertEquals(stored, usage.stored(), text + " stores");
        assertTrue(usage.reads().containsAll(stored), text);
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> union = new java.util.HashSet<>(a);
        union.addAll(b);
        return union;
    }

    private static List<String> resource(String name) throws IOException {
        try (var in = Objects.requireNonNull(Aarch64RegisterModelTest.class.getResourceAsStream(name), name);
                var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            return reader.lines().filter(line -> !line.isBlank()).toList();
        }
    }
}
