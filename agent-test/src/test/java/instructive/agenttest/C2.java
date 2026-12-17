package instructive.agenttest;

import static org.junit.jupiter.api.Assertions.fail;

import instructive.agent.InstructionProfile;
import instructive.agent.Sampler;
import java.util.function.IntSupplier;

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

    private C2() {}

    /**
     * Calls {@code call} at least {@code minimumCalls} times, then until a method whose name
     * contains {@code method} has C2 code (fails after a minute).
     *
     * @return the sum of the calls' results, to be used so they aren't optimised away
     */
    static long warmUp(String method, int minimumCalls, IntSupplier call) {
        long sink = 0;
        for (int i = 0; i < minimumCalls; i++) {
            sink += call.getAsInt();
        }
        long deadline = System.nanoTime() + TIMEOUT_NANOS;
        while (!compiled(method)) {
            if (System.nanoTime() > deadline) {
                fail("C2 didn't compile " + method + " within a minute (" + sink + ")");
            }
            for (int i = 0; i < CALLS_BETWEEN_CHECKS; i++) {
                sink += call.getAsInt();
            }
        }
        return sink;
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
