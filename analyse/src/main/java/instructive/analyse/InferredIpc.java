package instructive.analyse;

import java.util.List;

/**
 * The instructions per cycle an {@link IssueSchedule} infers for its region, as a range over
 * the paths the samples say are taken: each path's instructions over the cycles it takes
 * with a loop's iterations overlapped and control flow latency hidden (not the chart's
 * width, which is one iteration on its own, its loop control last). It comes from a simple
 * model of the core (in-order dispatch at LLVM's width, renamed registers, an unbounded
 * window, LLVM's latencies and throughputs, every load hitting the first-level cache), so it
 * is what the code allows, not what was measured; a low value says the instructions wait
 * for each other or for a busy unit, which the Gantt chart shows.
 *
 * @param inLoop        whether the region is one iteration of a loop, or else the method
 *                      from its entry
 * @param header        the address of the region's first instruction: the loop's header, or
 *                      the method's entry
 * @param taken         the paths taken: those through no greyed arm and, in a loop, round it
 *                      (if any is); with more than {@link IssueSchedule#MAXIMUM_PATHS}, the
 *                      hottest alone; never empty
 * @param takenPaths    how many paths are taken, saturating
 * @param paths         the paths through the region's blocks, saturating
 * @param samples       the samples on the region's instructions
 * @param dispatchWidth the micro-ops the model dispatches a cycle
 */
public record InferredIpc(boolean inLoop, long header, List<Path> taken, long takenPaths, long paths, long samples,
        int dispatchWidth) {
    public InferredIpc {
        taken = List.copyOf(taken);
        if (taken.isEmpty()) {
            throw new IllegalArgumentException("no path");
        }
    }

    /**
     * One path's inferred IPC.
     *
     * @param rows        the path's rows in {@link IssueSchedule#rows()}, each instruction once
     * @param cycles      the cycles per iteration in a steady state, iterations overlapped and
     *                    branches holding nothing up; for a path that isn't a loop's iteration,
     *                    the cycle its one pass's last bar ends in
     * @param chartCycles the width of the chart of the path: the cycle its last bar ends in
     * @param overlapped  whether the path is a loop's iteration, run back to back
     * @param samples     the samples on the path's instructions
     * @param repeatedCycles the cycles per iteration if every access indexed by a value
     *                    loaded in the iteration ({@code hist[x]++}) hits the element the
     *                    last one of its location did, waiting for its store, as when the
     *                    indexes all repeat; {@code cycles} for a path without such accesses,
     *                    whose cycles assume no two meet
     */
    public record Path(List<Integer> rows, double cycles, int chartCycles, boolean overlapped, long samples,
            double repeatedCycles) {
        public Path {
            rows = List.copyOf(rows);
        }

        /** A path whose accesses are all matched exactly: no indexes to repeat. */
        public Path(List<Integer> rows, double cycles, int chartCycles, boolean overlapped, long samples) {
            this(rows, cycles, chartCycles, overlapped, samples, cycles);
        }

        /** The IPC if every indexed access meets the last one of its location: {@link #repeatedCycles()}'s. */
        public double repeatedIpc() {
            return instructions() / repeatedCycles;
        }

        public int instructions() {
            return rows.size();
        }

        public double ipc() {
            return instructions() / cycles;
        }
    }

    /** The taken path with most samples (the first of equals). */
    public Path hottest() {
        Path hottest = taken.get(0);
        for (Path path : taken) {
            if (path.samples() > hottest.samples()) {
                hottest = path;
            }
        }
        return hottest;
    }

    /** The lowest IPC of the taken paths. */
    public double minimumIpc() {
        return taken.stream().mapToDouble(Path::ipc).min().orElseThrow();
    }

    /** The highest IPC of the taken paths: the most the region issues, whichever way it goes. */
    public double maximumIpc() {
        return taken.stream().mapToDouble(Path::ipc).max().orElseThrow();
    }

    /**
     * Whether some taken path is slower when its indexed accesses repeat their indexes: the
     * IPC then depends on the data, down to {@link #minimumRepeatedIpc()}.
     */
    public boolean dependsOnIndexes() {
        return taken.stream().anyMatch(path -> path.repeatedCycles() > path.cycles() + 1e-9);
    }

    /** The lowest IPC of the taken paths with every indexed access repeating its index. */
    public double minimumRepeatedIpc() {
        return taken.stream().mapToDouble(Path::repeatedIpc).min().orElseThrow();
    }

    /** The highest of those: the most the region issues when the indexes repeat. */
    public double maximumRepeatedIpc() {
        return taken.stream().mapToDouble(Path::repeatedIpc).max().orElseThrow();
    }

    /** Whether the region is one iteration of a loop, run back to back. */
    public boolean overlapped() {
        return taken.stream().allMatch(Path::overlapped);
    }
}
