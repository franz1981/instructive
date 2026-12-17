package instructive.agenttest;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import instructive.agent.InstructionProfile;
import instructive.agent.Sampler;
import java.util.function.LongSupplier;

/**
 * Waits for C2 to compile a method, so a test samples C2's code rather than C1's.
 *
 * <p>A fixed number of warm-up calls isn't enough on a slow machine: on a GitHub Actions
 * Intel macOS runner (JDK 25) C2's {@code NotUnrolledLoopTest.add} was only installed
 * during the second of sampling after 2000 calls, so the hottest copy was C1's tier 3 code,
 * already made not entrant, with no SIMD and a loop one element an iteration.
 */
final class C2 {
    /** The compilation level of C2's code. */
    static final int LEVEL = 4;

    private static final long TIMEOUT_NANOS = 60_000_000_000L;
    private static final int CALLS_BETWEEN_CHECKS = 50;
    private static final long MINIMUM_SAMPLING_NANOS = 1_000_000_000L;
    private static final long MAXIMUM_SAMPLING_NANOS = 20_000_000_000L;
    private static final long CHECK_INTERVAL_NANOS = 100_000_000L;

    private C2() {}

    /**
     * Calls {@code call} at least {@code minimumCalls} times, then until a method whose name
     * contains {@code method} has C2 code (fails after a minute).
     *
     * @return the sum of the calls' results, to be used so they aren't optimised away
     */
    static long warmUp(String method, int minimumCalls, LongSupplier call) {
        long sink = 0;
        for (int i = 0; i < minimumCalls; i++) {
            sink += call.getAsLong();
        }
        long deadline = System.nanoTime() + TIMEOUT_NANOS;
        while (!compiled(method)) {
            if (System.nanoTime() > deadline) {
                fail("C2 didn't compile " + method + " within a minute (" + sink + ")");
            }
            for (int i = 0; i < CALLS_BETWEEN_CHECKS; i++) {
                sink += call.getAsLong();
            }
        }
        return sink;
    }

    /**
     * Resets the counts and samples while calling {@code call}: for a second, then until the
     * C2 copy of a method whose name contains {@code method} has {@code minimumSamples}
     * samples, or for 20 seconds at most (a test then sees what it got).
     *
     * <p>A second isn't always enough: on a GitHub Actions macOS arm64 runner (JDK 25)
     * {@code MegamorphicCallTest.sumMixed} got 10 samples in a second, where an M2 gets
     * around a hundred, and a share of them was down to one sample either way.
     *
     * @return the sum of the calls' results, to be used so they aren't optimised away
     */
    static long sample(String method, long minimumSamples, LongSupplier call) {
        long sink = 0;
        Sampler.resetCounts();
        assertTrue(Sampler.start());
        try {
            long start = System.nanoTime();
            long nextCheck = start + MINIMUM_SAMPLING_NANOS;
            while (true) {
                sink += call.getAsLong();
                long now = System.nanoTime();
                if (now >= nextCheck) {
                    if (now - start >= MAXIMUM_SAMPLING_NANOS || samples(method) >= minimumSamples) {
                        return sink;
                    }
                    nextCheck = now + CHECK_INTERVAL_NANOS;
                }
            }
        } finally {
            Sampler.stop();
        }
    }

    /** The most samples any C2 copy of a method whose name contains {@code method} has. */
    static long samples(String method) {
        long[] most = new long[1];
        Sampler.forEachMethod(profile -> {
            if (profile.compLevel() == LEVEL && profile.name().contains(method)) {
                most[0] = Math.max(most[0], profile.sampled());
            }
        });
        return most[0];
    }

    /** Whether a method whose name contains {@code method} has live C2 code. */
    static boolean compiled(String method) {
        boolean[] found = new boolean[1];
        Sampler.forEachMethod(profile -> {
            if (!found[0] && profile.compLevel() == LEVEL && profile.name().contains(method)) {
                found[0] = true;
            }
        });
        return found[0];
    }

    /** A snapshot of the most sampled C2 copy of a method whose name contains {@code method}, or null. */
    static InstructionProfile hottest(String method) {
        InstructionProfile[] hottest = new InstructionProfile[1];
        Sampler.forEachHottestMethod(Integer.MAX_VALUE, profile -> {
            if (hottest[0] == null && profile.compLevel() == LEVEL && profile.name().contains(method)) {
                hottest[0] = profile.snapshot();
            }
        });
        return hottest[0];
    }
}
