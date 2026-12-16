package instructive.analyse;

import java.util.List;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * {@link PrePostLoopRule} on recorded listings: a vectorised add on 15- and 1000-element arrays
 * (AArch64), and x86-64's add and daxpy. {@code sampled} uses the listing's samples; {@code
 * unsampled} has none, so every vectorised loop with a pre- or post-loop is reported.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class PrePostLoopBenchmark {
    @Param({
        "vector-pre-post-15.tsv",
        "vector-pre-post-1000.tsv",
        "x86/add.tsv",
        "x86/daxpy.tsv"
    })
    public String listing;

    private RecordedListing method;
    private PrePostLoopRule rule;

    @Setup
    public void setup() {
        method = RecordedListing.load(listing);
        rule = new PrePostLoopRule(method.architecture().vectorisation);
    }

    @Benchmark
    public List<PrePostLoops> sampled() {
        return rule.apply(method.code(), method.registers(), method::count);
    }

    @Benchmark
    public List<PrePostLoops> unsampled() {
        return rule.apply(method.code(), method.registers(), instruction -> 0);
    }
}
