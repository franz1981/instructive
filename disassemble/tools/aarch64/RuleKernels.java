import instructive.agent.InstructionProfile;
import instructive.agent.Recorder;
import instructive.agent.Sampler;
import instructive.disassemble.Disassembler;
import instructive.disassemble.Instruction;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;

/**
 * The loops the vector-related analysis rules are tested on (NotUnrolledLoop,
 * MissedVectorisation, MissedReductionVectorisation, LongDependencyChain,
 * UnpredictableBranch), sampled under the agent, so the rules can be compared on code C2
 * compiled with and without SVE (-XX:UseSVE=0 on the same emulated CPU). Writes a
 * recording (for the analysis tool's hotspots command) and, for each kernel, an analyse
 * test listing (bytes, samples, offset and disassembly) to OUT/listings/NAME.tsv.
 *
 * <p>Usage: java --enable-native-access=ALL-UNNAMED -javaagent:agent.jar -cp agent.jar:disassemble.jar
 * -XX:CompileCommand=dontinline,RuleKernels::* RuleKernels.java OUT SECONDS
 */
public class RuleKernels {
    static final int N = 1 << 12;
    static volatile long sink;
    static int[] a = new int[N], b = new int[N], c = new int[N];
    static long[] la = new long[N], lb = new long[N], lc = new long[N];
    static double[] x = new double[N + 1], y = new double[N + 1];
    static byte[] bytes = new byte[N];
    static int[] random = new int[N];
    static String text;

    static void add(int[] a, int[] b, int[] c) {
        for (int i = 0; i < a.length; i++) c[i] = a[i] + b[i];
    }

    static int limit(int[] a) {
        return a.length;
    }

    static void addWithCallInCondition(int[] a, int[] b, int[] c) {
        for (int i = 0; i < limit(a); i++) c[i] = a[i] + b[i];
    }

    static int sumInt(int[] a) {
        int s = 0;
        for (int i = 0; i < a.length; i++) s += a[i];
        return s;
    }

    static long sumLong(long[] a) {
        long s = 0;
        for (int i = 0; i < a.length; i++) s += a[i];
        return s;
    }

    static double sumDouble(double[] a) {
        double s = 0;
        for (int i = 0; i < a.length; i++) s += a[i];
        return s;
    }

    static int maxInt(int[] a) {
        int m = Integer.MIN_VALUE;
        for (int i = 0; i < a.length; i++) m = Math.max(m, a[i]);
        return m;
    }

    static void daxpy(double a, double[] x, double[] y) {
        for (int i = 0; i < N; i++) y[i] += a * x[i];
    }

    static void daxpyWithOffsets(double a, double[] x, int xOff, double[] y, int yOff, int n) {
        for (int i = 0; i < n; i++) y[yOff + i] += a * x[xOff + i];
    }

    static void recurrence(double a, double[] x, double[] y) {
        for (int i = 1; i < N; i++) y[i] = a * y[i - 1] + x[i];
    }

    static void intersect(long[] a, long[] b, long[] c) {
        for (int i = 0; i < a.length; i++) c[i] = a[i] & b[i];
    }

    static int hash(int[] a) {
        int h = 1;
        for (int i = 0; i < a.length; i++) h = 31 * h + a[i];
        return h;
    }

    static int stringSum(String s) {
        int sum = 0;
        for (int i = 0, j = s.length(); i < j; ++i) sum += s.charAt(i);
        return sum;
    }

    static int byteSum(byte[] a) {
        int sum = 0;
        for (int i = 0; i < a.length; i++) sum += a[i];
        return sum;
    }

    static void select(int[] a, int[] b, int[] c) {
        for (int i = 0; i < a.length; i++) c[i] = a[i] > b[i] ? a[i] : b[i];
    }

    static long switchOverRandom(int[] keys) {
        long s = 0;
        for (int i = 0; i < keys.length; i++) {
            switch (keys[i] & 3) {
                case 0 -> s += keys[i];
                case 1 -> s ^= keys[i];
                case 2 -> s -= keys[i] >> 1;
                default -> s += 7;
            }
        }
        return s;
    }

    static void kernels() {
        add(a, b, c);
        addWithCallInCondition(a, b, c);
        sink += sumInt(a) + sumLong(la) + (long) sumDouble(x) + maxInt(a);
        daxpy(1.5, x, y);
        daxpyWithOffsets(1.5, x, 1, y, 0, N);
        recurrence(0.5, x, y);
        intersect(la, lb, lc);
        sink += hash(a) + stringSum(text) + byteSum(bytes) + switchOverRandom(random);
        select(a, b, c);
    }

    static final List<String> NAMES = List.of("add", "addWithCallInCondition", "sumInt", "sumLong", "sumDouble",
            "maxInt", "daxpy", "daxpyWithOffsets", "recurrence", "intersect", "hash", "stringSum", "byteSum",
            "select", "switchOverRandom");

    public static void main(String[] args) throws IOException {
        Random r = new Random(7);
        for (int i = 0; i < N; i++) {
            a[i] = r.nextInt(1000); b[i] = r.nextInt(1000); la[i] = r.nextLong(); lb[i] = r.nextLong();
            x[i] = r.nextDouble(); y[i] = r.nextDouble(); bytes[i] = (byte) r.nextInt(); random[i] = r.nextInt();
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < N; i++) sb.append((char) ('a' + r.nextInt(26)));
        text = sb.toString();
        Path out = Path.of(args[0]);
        Files.createDirectories(out.resolve("listings"));
        long seconds = Long.parseLong(args[1]);
        // Warm up and compile, then sample the second half only.
        long end = System.nanoTime() + seconds / 2 * 1_000_000_000L;
        while (System.nanoTime() < end) kernels();
        Sampler.start();
        Sampler.resetCounts();
        try (Recorder recorder = new Recorder(out.resolve("kernels.rec"))) {
            end = System.nanoTime() + (seconds - seconds / 2) * 1_000_000_000L;
            while (System.nanoTime() < end) kernels();
            recorder.capture();
            Sampler.forEachHottestMethod(200, profile -> {
                String name = profile.name();
                for (String kernel : NAMES) {
                    if (name.startsWith("RuleKernels." + kernel + "(") && profile.compLevel() == 4) {
                        write(out.resolve("listings").resolve(kernel + ".tsv"), profile, name);
                    }
                }
            });
        }
        Sampler.stop();
    }

    private static void write(Path file, InstructionProfile profile, String name) {
        byte[] code = profile.machineCode().orElse(null);
        if (code == null) {
            return;
        }
        String architecture = System.getProperty("os.arch");
        List<Instruction> instructions = Disassembler.forArchitecture(architecture).orElseThrow()
                .decodeAll(code, profile.address());
        StringBuilder listing = new StringBuilder();
        listing.append("# ").append(name).append('\n');
        listing.append("# C2 on JDK ").append(Runtime.version().feature()).append(", Linux ").append(architecture)
                .append(" under qemu-user, UseSVE=").append(System.getProperty("instructive.useSve", "?"))
                .append(". Columns: bytes, samples, offset and disassembly.\n");
        for (Instruction instruction : instructions) {
            int offset = (int) (instruction.address() - profile.address());
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < instruction.length(); i++) {
                hex.append(i == 0 ? "" : " ").append(String.format("%02x", code[offset + i]));
            }
            // count() is a char: append it as a number.
            listing.append(hex).append('\t').append((int) profile.count(offset)).append('\t')
                    .append(String.format("+0x%03x  %s %s", offset, instruction.mnemonic(), instruction.operands()).trim())
                    .append('\n');
        }
        try {
            Files.writeString(file, listing);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
