package instructive.analyse;

import instructive.disassemble.InstructionKind;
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
 * {@link InterpretedCallRule} on recorded listings: a compiled loop calling an interpreted
 * method, at the call the agent marked, and a large method (AArch64) at its first call.
 * {@code sampled} uses the listing's samples; {@code unsampled} has none.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class InterpretedCallBenchmark {
    @Param({
        "interpreted-call-jdk25.tsv",
        "interpreted-call-jdk17.tsv",
        "list-add.tsv",
        "x86/interpreted-call-jdk25.tsv"
    })
    public String listing;

    private RecordedListing method;
    private InterpretedCallRule rule;
    private long call;

    @Setup
    public void setup() {
        method = RecordedListing.load(listing);
        rule = new InterpretedCallRule();
        // A listing without a marked call: its first call, so the rule has one to analyse.
        call = method.interpreterCall() >= 0 ? method.interpreterCall() : method.code().stream()
                .filter(instruction -> instruction.kind() == InstructionKind.CALL)
                .findFirst().orElseThrow().address();
    }

    @Benchmark
    public List<InterpretedCall> sampled() {
        return rule.apply(method.code(), call, method::count);
    }

    @Benchmark
    public List<InterpretedCall> unsampled() {
        return rule.apply(method.code(), call, instruction -> 0);
    }
}
