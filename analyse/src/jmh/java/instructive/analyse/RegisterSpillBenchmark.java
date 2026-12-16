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
 * {@link RegisterSpillRule} on recorded listings: 36 accumulators spilled to the stack (AArch64),
 * values saved around a call, and x86-64 values parked in {@code xmm} registers.
 * {@code sampled} uses the listing's samples; {@code unsampled} has none, so every loop with a
 * spill is reported.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class RegisterSpillBenchmark {
    @Param({
        "register-pressure.tsv",
        "sum-with-call-in-condition.tsv",
        "x86/slow-divide.tsv",
        "x86/string-latin1.tsv"
    })
    public String listing;

    private RecordedListing method;
    private RegisterSpillRule rule;

    @Setup
    public void setup() {
        method = RecordedListing.load(listing);
        String arch = method.architecture() == RecordedListing.Architecture.X86 ? "amd64" : "aarch64";
        rule = new RegisterSpillRule(FrameModel.forArchitecture(arch).orElseThrow(),
                SpillModel.forArchitecture(arch).orElseThrow());
    }

    @Benchmark
    public List<RegisterSpills> sampled() {
        return rule.apply(method.code(), method.registers(), method::count);
    }

    @Benchmark
    public List<RegisterSpills> unsampled() {
        return rule.apply(method.code(), method.registers(), instruction -> 0);
    }
}
