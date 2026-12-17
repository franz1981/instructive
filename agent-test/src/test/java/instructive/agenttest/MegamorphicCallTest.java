package instructive.agenttest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import instructive.agent.InstructionProfile;
import instructive.agent.InstructionProfileFormatter;
import instructive.agent.Sampler;
import instructive.analyse.InlineCacheModel;
import instructive.analyse.MegamorphicCall;
import instructive.analyse.MegamorphicCallRule;
import instructive.disassemble.Instruction;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import java.util.function.ToLongFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Finds the megamorphic call in a loop over four receiver types, whose dispatch stub's
 * samples the agent attributes to the call, and none in a loop over one.
 */
class MegamorphicCallTest {
    private static final String ARCHITECTURE = System.getProperty("os.arch");

    interface Shape {
        long area(long x);
    }

    static final class Square implements Shape {
        public long area(long x) {
            return x * 3;
        }
    }

    static final class Circle implements Shape {
        public long area(long x) {
            return x ^ 0x5555;
        }
    }

    static final class Triangle implements Shape {
        public long area(long x) {
            return x + 17;
        }
    }

    static final class Hexagon implements Shape {
        public long area(long x) {
            return Long.rotateLeft(x, 5);
        }
    }

    private static final int MINIMUM_SAMPLES = 50;

    @BeforeAll
    static void onlyOnASupportedArchitecture() {
        assumeTrue(InlineCacheModel.forArchitecture(ARCHITECTURE).isPresent(), "no model for " + ARCHITECTURE);
    }

    @AfterEach
    void stopSampler() {
        Sampler.stop();
    }

    @Test
    void findsTheCallOverFourReceiverTypes() {
        Shape[] kinds = {new Square(), new Circle(), new Triangle(), new Hexagon()};
        InstructionProfile profile = profile("sumMixed", kinds, MegamorphicCallTest::sumMixed);
        List<MegamorphicCall> calls = apply(profile);
        String report = describe(profile, calls);
        assertEquals(1, calls.size(), report);
        MegamorphicCall call = calls.get(0);
        assertTrue(call.inLoop(), report);
        // The dispatch is a good share of the loop's time: most of it on some runs, but
        // with ~13 samples a quarter has been seen (the rest on the reload after the call).
        assertTrue(call.samples() * 4 >= profile.sampled(), report);
    }

    @Test
    void leavesTheCallOverOneReceiverTypeAlone() {
        // Square.area is kept out of line (dontinline in the build): a class check, then
        // a direct call.
        InstructionProfile profile = profile("sumSquares", new Shape[] {new Square()}, MegamorphicCallTest::sumSquares);
        List<MegamorphicCall> calls = apply(profile);
        assertTrue(calls.isEmpty(), describe(profile, calls));
    }

    static long sumMixed(Shape[] shapes) {
        long sum = 0;
        for (int i = 0; i < shapes.length; i++) {
            sum += shapes[i].area(i);
        }
        return sum;
    }

    static long sumSquares(Shape[] shapes) {
        long sum = 0;
        for (int i = 0; i < shapes.length; i++) {
            sum += shapes[i].area(i);
        }
        return sum;
    }

    private static List<MegamorphicCall> apply(InstructionProfile profile) {
        List<Instruction> code = InstructionProfileFormatter.forArchitecture(ARCHITECTURE).orElseThrow()
                .decodeAll(profile.machineCode().orElseThrow(), profile.address());
        return new MegamorphicCallRule(InlineCacheModel.forArchitecture(ARCHITECTURE).orElseThrow()).apply(code,
                instruction -> profile.count((int) (instruction.address() - profile.address())));
    }

    // Profiles `sum` over 16,384 shapes drawn at random from `kinds` (for a second, longer
    // until C2's code has MINIMUM_SAMPLES), and returns the profile of C2's `name`. Each has its own method, so each
    // call site sees only its own receiver types.
    private static InstructionProfile profile(String name, Shape[] kinds, ToLongFunction<Shape[]> sum) {
        Shape[] shapes = new Shape[1 << 14];
        Random random = new Random(1);
        for (int i = 0; i < shapes.length; i++) {
            shapes[i] = kinds[random.nextInt(kinds.length)];
        }
        String method = "MegamorphicCallTest." + name + "(";
        long sink = C2.warmUp(method, 5000, () -> sum.applyAsLong(shapes));
        // Enough samples that the call's share isn't down to one sample either way.
        sink += C2.sample(method, MINIMUM_SAMPLES, () -> sum.applyAsLong(shapes));
        InstructionProfile hottest = C2.hottest(method);
        assertNotNull(hottest, "no samples of " + name + "'s C2 code (" + sink + ")");
        return hottest;
    }

    private static String describe(InstructionProfile profile, List<MegamorphicCall> calls) {
        StringBuilder report = new StringBuilder(profile.name() + " L" + profile.compLevel() + ", " + profile.sampled() + " samples\n");
        for (MegamorphicCall call : calls) {
            report.append(String.format("  %s at +0x%x: %d samples of %d in its loop%n", call.call().text(),
                    call.call().address() - profile.address(), call.samples(), call.loopSamples()));
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            new InstructionProfileFormatter().allInstructions().format(profile, out);
        }
        return report + bytes.toString(StandardCharsets.UTF_8);
    }
}
