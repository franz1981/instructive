package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Instruction;
import java.util.List;
import java.util.function.ToLongFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PrePostLoopRuleTest {

    private static List<PrePostLoops> apply(Architecture architecture, String listing, double maximumEdgeShare) {
        Listing method = architecture.load(listing);
        return new PrePostLoopRule(architecture.vectorisation, PrePostLoopRule.DEFAULT_MINIMUM_GROUP_SHARE,
                maximumEdgeShare).apply(method.code(), architecture.registers, method::count);
    }

    // Without samples every vectorised loop with a pre- or post-loop is reported.
    private static List<PrePostLoops> unsampled(Architecture architecture, String listing) {
        Listing method = architecture.load(listing);
        return new PrePostLoopRule(architecture.vectorisation).apply(method.code(), architecture.registers, i -> 0);
    }

    private static String describe(PrePostLoops found) {
        StringBuilder text = new StringBuilder(String.format("main +0x%x %d;", found.mainHeader() - Listing.BASE,
                found.mainSamples()));
        found.preLoops().forEach(edge -> text.append(String.format(" pre +0x%x %d%s", edge.header() - Listing.BASE,
                edge.samples(), edge.vector() ? " vector" : "")));
        found.postLoops().forEach(edge -> text.append(String.format(" post +0x%x %d%s", edge.header() - Listing.BASE,
                edge.samples(), edge.vector() ? " vector" : "")));
        return text.toString();
    }

    @Test
    void findsShortTripCounts() {
        // c[i] = a[i] + b[i] on 15-element arrays (M2, JDK 25, 0.435 ns/element against 0.062 for
        // 1000): the vector main loop gets 28 of the 77 samples, its scalar pre-loop, vector drain
        // loop and scalar post-loop the rest.
        List<PrePostLoops> found = apply(Architecture.AARCH64, "vector-pre-post-15.tsv",
                PrePostLoopRule.DEFAULT_MAXIMUM_EDGE_SHARE);
        assertEquals(1, found.size(), found::toString);
        assertEquals("main +0xe4 28; pre +0x8c 12 post +0x168 19 vector post +0x19c 18", describe(found.get(0)));
        assertEquals(49, found.get(0).edgeSamples());
        assertEquals(77, found.get(0).totalSamples());
    }

    @Test
    void findsAPreLoopHoldingTheSamples() {
        // 67 elements: 35 of 138 samples in the pre-loop, 18 in the post-loops.
        List<PrePostLoops> found = apply(Architecture.AARCH64, "vector-pre-post-67.tsv",
                PrePostLoopRule.DEFAULT_MAXIMUM_EDGE_SHARE);
        assertEquals("main +0xe4 85; pre +0x8c 35 post +0x168 4 vector post +0x19c 14", describe(found.get(0)));
    }

    @Test
    void ignoresLongArrays() {
        // 1000 elements: the pre-loop's 8 of 173 samples (4.6%) aren't enough; with no threshold
        // (a negative share) the same loops are found.
        assertTrue(apply(Architecture.AARCH64, "vector-pre-post-1000.tsv",
                PrePostLoopRule.DEFAULT_MAXIMUM_EDGE_SHARE).isEmpty());
        List<PrePostLoops> found = apply(Architecture.AARCH64, "vector-pre-post-1000.tsv", -1);
        assertEquals("main +0xe4 164; pre +0x90 8 post +0x1c8 1 vector post +0x1fc 0", describe(found.get(0)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"add.tsv", "daxpy.tsv", "intersect.tsv", "copy-ints.tsv", "sve/add-usesve2.tsv",
            "sve/daxpy-usesve0.tsv", "slow-sqrt-sum-jdk17.tsv"})
    void linksEveryVectorisedLoopsPreAndPostLoops(String listing) {
        // Each recorded vectorised loop, without samples: one main loop, its scalar pre-loop
        // before it and its post-loops after it, all of the method's innermost loops.
        List<PrePostLoops> found = unsampled(Architecture.AARCH64, listing);
        assertEquals(1, found.size(), () -> found.stream().map(PrePostLoopRuleTest::describe).toList().toString());
        PrePostLoops group = found.get(0);
        assertEquals(1, group.preLoops().size(), () -> describe(group));
        assertFalse(group.postLoops().isEmpty(), () -> describe(group));
        assertTrue(group.preLoops().get(0).header() < group.mainHeader());
        assertFalse(group.preLoops().get(0).vector());
        group.postLoops().forEach(edge -> assertTrue(edge.header() > group.mainHeader()));
        // Their samples are few: nothing is reported at the default threshold.
        assertTrue(apply(Architecture.AARCH64, listing, PrePostLoopRule.DEFAULT_MAXIMUM_EDGE_SHARE).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"add.tsv", "daxpy.tsv", "intersect.tsv", "copy-ints.tsv", "slow-multiply-sum.tsv"})
    void linksOnX86(String listing) {
        List<PrePostLoops> found = unsampled(Architecture.X86, listing);
        assertEquals(1, found.size(), () -> found.stream().map(PrePostLoopRuleTest::describe).toList().toString());
        assertEquals(1, found.get(0).preLoops().size(), () -> describe(found.get(0)));
        assertFalse(found.get(0).postLoops().isEmpty(), () -> describe(found.get(0)));
        assertTrue(apply(Architecture.X86, listing, PrePostLoopRule.DEFAULT_MAXIMUM_EDGE_SHARE).isEmpty());
    }

    @Test
    void reportsX86WhenThePostLoopIsHot() {
        // x86 add.tsv (no short-array recording on x86), its scalar post-loop given 20 samples:
        // 20 of 106 is over 10%.
        Architecture x86 = Architecture.X86;
        Listing method = x86.load("add.tsv");
        PrePostLoops group = new PrePostLoopRule(x86.vectorisation).apply(method.code(), x86.registers, i -> 0).get(0);
        Instruction post = group.postLoops().get(group.postLoops().size() - 1).instructions().get(0);
        ToLongFunction<Instruction> samples = i -> method.count(i) + (i == post ? 20 : 0);
        List<PrePostLoops> found = new PrePostLoopRule(x86.vectorisation).apply(method.code(), x86.registers, samples);
        assertEquals(1, found.size());
        assertEquals(group.mainHeader(), found.get(0).mainHeader());
        assertTrue(found.get(0).edgeSamples() >= 20);
    }

    @Test
    void ignoresScalarCode() {
        for (String listing : List.of("hash-code.tsv", "linked-list-sum.tsv", "sum.tsv")) {
            assertTrue(unsampled(Architecture.AARCH64, listing).isEmpty(), listing);
            assertTrue(unsampled(Architecture.X86, listing).isEmpty(), "x86/" + listing);
        }
    }
}
