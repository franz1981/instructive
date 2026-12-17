package instructive.agenttest;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import instructive.agent.InstructionProfile;
import instructive.agent.InstructionProfileFormatter;
import instructive.agent.Sampler;
import instructive.analyse.DependencyChain;
import instructive.analyse.LongDependencyChainRule;
import instructive.disassemble.Disassembler;
import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Values carried round a loop through memory: a field updated after a call C2 doesn't
 * inline, reloaded each iteration from where the last stored it, and a histogram, whose
 * updates wait for each other's stores when the keys repeat.
 */
class MemoryRecurrenceTest {
    private static final String ARCHITECTURE = System.getProperty("os.arch");
    private static final int N = 1 << 14;

    private long total;

    @BeforeAll
    static void onlyOnASupportedArchitecture() {
        assumeTrue(Disassembler.forArchitecture(ARCHITECTURE).isPresent()
                && RegisterModel.forArchitecture(ARCHITECTURE).isPresent(), "no model for " + ARCHITECTURE);
    }

    @AfterEach
    void stopSampler() {
        Sampler.stop();
    }

    static int weight(int x) {
        return x ^ (x >>> 3);
    }

    void accumulateAfterCall(int[] a) {
        for (int i = 0; i < a.length; i++) {
            int w = weight(a[i]);
            total += w;
        }
    }

    static void histogram(byte[] data, int[] hist) {
        for (int i = 0; i < data.length; i++) {
            hist[data[i] & 0xff]++;
        }
    }

    @Test
    void findsAFieldCarriedThroughMemory() {
        int[] a = new Random(7).ints(N).toArray();
        String method = "MemoryRecurrenceTest.accumulateAfterCall(";
        long sink = C2.warmUp(method, 200, () -> {
            accumulateAfterCall(a);
            return total;
        });
        sink += C2.sample(method, 50, () -> {
            accumulateAfterCall(a);
            return total;
        });
        InstructionProfile hottest = C2.hottest(method);
        assertNotNull(hottest, "no samples; sink " + sink);
        List<DependencyChain> chains = memoryChains(hottest);
        String report = describe(hottest, chains);
        // total, at this + its offset, wherever this is kept across the call. The loop it
        // runs round has the samples; its own instructions may have none: on Linux AArch64
        // JDK 17 (an M2's Docker VM) all 51 landed on the load after its store.
        assertTrue(chains.stream().anyMatch(chain -> !chain.carriedMemory().orElseThrow().indexed()
                && chain.spanSamples() * 10 >= hottest.sampled() * 9), report);
    }

    @Test
    void findsAHistogramCarriedThroughMemoryWhenItsKeysRepeat() {
        Random random = new Random(7);
        byte[] data = new byte[N];
        for (int i = 0; i < N; i++) {
            data[i] = (byte) (random.nextInt(8) == 0 ? random.nextInt(4) : 7);
        }
        int[] hist = new int[256];
        String method = "MemoryRecurrenceTest.histogram(";
        long sink = C2.warmUp(method, 200, () -> {
            histogram(data, hist);
            return hist[7];
        });
        sink += C2.sample(method, 50, () -> {
            histogram(data, hist);
            return hist[7];
        });
        InstructionProfile hottest = C2.hottest(method);
        assertNotNull(hottest, "no samples; sink " + sink);
        List<DependencyChain> chains = memoryChains(hottest);
        String report = describe(hottest, chains);
        assertFalse(chains.isEmpty(), report);
        DependencyChain chain = chains.get(0);
        assertTrue(chain.carriedMemory().orElseThrow().indexed(), report);
        assertTrue(chain.spanSamples() * 10 >= hottest.sampled() * 9, report);
    }

    private static List<DependencyChain> memoryChains(InstructionProfile profile) {
        List<Instruction> instructions = Disassembler.forArchitecture(ARCHITECTURE).orElseThrow()
                .decodeAll(profile.machineCode().orElseThrow(), profile.address());
        Set<String> thread = Set.of(ARCHITECTURE.equals("aarch64") ? "x28" : "r15");
        return new LongDependencyChainRule(thread).apply(instructions,
                        RegisterModel.forArchitecture(ARCHITECTURE).orElseThrow(),
                        instruction -> profile.count((int) (instruction.address() - profile.address())))
                .stream().filter(chain -> chain.carriedMemory().isPresent()).toList();
    }

    private static String describe(InstructionProfile profile, List<DependencyChain> chains) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            new InstructionProfileFormatter().allInstructions().format(profile, out);
        }
        return profile.name() + " L" + profile.compLevel() + ", " + profile.sampled() + " samples\n"
                + chains.stream().map(chain -> "  " + chain.carriedMemory().orElseThrow() + " " + chain.samples()
                        + " samples: " + chain.instructions().stream().map(Instruction::text)
                                .collect(Collectors.joining("; ")))
                        .collect(Collectors.joining("\n"))
                + "\n" + bytes.toString(StandardCharsets.UTF_8);
    }
}
