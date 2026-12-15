package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.InstructionKind;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class InterpretedCallRuleTest {
    private static final long BASE = Listing.BASE;

    @ParameterizedTest
    @CsvSource({
        // listing, architecture, the call's stub (first and last offsets), the loop header (C2
        // rotates the loop and enters it after the back edge's target),
        // samples on the call and its stub, in the loop and the stub
        // M2: most samples after the stub's isb, on the mov of the Method*.
        "interpreted-call-jdk25.tsv, AARCH64, 0x120, 0x13c, 0x054, 109, 116",
        "interpreted-call-jdk17.tsv, AARCH64, 0x110, 0x12c, 0x054, 129, 133",
        // movabs rbx, Method*; jmp to the adapter.
        "interpreted-call-jdk25.tsv, X86, 0x0e8, 0x0f2, 0x04b, 37, 44",
    })
    void findsTheMarkedCallAndItsStub(String resource, Architecture architecture, int stubStart, int stubEnd,
            int loopHeader, long samples, long loopSamples) {
        // A compiled loop calling a method excluded from compilation: every call goes
        // through the call's stub and a C2I adapter into the interpreter.
        Listing method = architecture.load(resource);
        int call = interpreterCall((architecture == Architecture.X86 ? "x86/" : "") + resource);
        List<InterpretedCall> found = new InterpretedCallRule().apply(method.code(), BASE + call, method::count);
        assertEquals(1, found.size());
        InterpretedCall interpreted = found.get(0);
        assertEquals(method.at(call), interpreted.call());
        assertEquals(InstructionKind.CALL, interpreted.call().kind());
        assertEquals(BASE + stubStart, interpreted.stub().get(0).address());
        assertEquals(BASE + stubEnd, interpreted.stub().get(interpreted.stub().size() - 1).address());
        InstructionKind last = interpreted.stub().get(interpreted.stub().size() - 1).kind();
        assertTrue(last == InstructionKind.BRANCH || last == InstructionKind.INDIRECT_BRANCH, last::toString);
        assertEquals(BASE + loopHeader, interpreted.loopHeader());
        assertEquals(samples, interpreted.samples());
        assertEquals(loopSamples, interpreted.loopSamples());
        assertTrue(interpreted.share() > 0.8, () -> interpreted.share() + "");
    }

    @Test
    void findsNothingWithoutAMarkedCall() {
        Listing method = Listing.load("interpreted-call-jdk25.tsv");
        assertEquals(List.of(), new InterpretedCallRule().apply(method.code(), -1, method::count));
        // Not a call (the loop's compare), or not an instruction.
        assertEquals(List.of(), new InterpretedCallRule().apply(method.code(), BASE + 0x84, method::count));
        assertEquals(List.of(), new InterpretedCallRule().apply(method.code(), BASE + 0x62, method::count));
    }

    // A call into an adapter outside the method (an inline cache call, as a virtual call
    // whose one receiver's method is interpreted makes) has no stub of its own.
    @Test
    void aCallOutOfTheMethodHasNoStub() {
        Listing method = Listing.load("megamorphic-call-jdk25.tsv");
        List<InterpretedCall> found = new InterpretedCallRule().apply(method.code(), BASE + 0x84, method::count);
        assertEquals(1, found.size());
        assertEquals(List.of(), found.get(0).stub());
        assertEquals(15, found.get(0).samples());
        assertEquals(18, found.get(0).loopSamples());
    }

    private static int interpreterCall(String resource) {
        try (InputStream in = InterpretedCallRuleTest.class.getResourceAsStream("/instructive/analyse/" + resource)) {
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (line.startsWith("# interpreter call: +0x")) {
                    return Integer.parseInt(line.substring("# interpreter call: +0x".length()).trim(), 16);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        throw new IllegalArgumentException("no interpreter call in " + resource);
    }
}
