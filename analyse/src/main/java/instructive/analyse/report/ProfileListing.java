package instructive.analyse.report;

import instructive.analyse.InstructionCosts;
import instructive.analyse.Microarchitecture;
import instructive.disassemble.Disassembler;
import instructive.disassemble.Instruction;
import instructive.recording.MethodRecord;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Prints a recorded method's instructions with the samples on each:
 *
 * <pre>
 *   offset   instruction                        lat  rtput    count       %
 *   +0x0d0   mov w14, w11                         1   0.25        5    2.84%
 *   ...
 *   +0x1e4   b.le 0x137ad5610 &lt;+0xd0&gt;            1   0.50       17    9.66%
 * </pre>
 *
 * <p>Offsets are from the method's first instruction, as rule findings give them; a
 * direct branch within the method is annotated with its target's offset. By default only
 * sampled instructions are listed, with {@code ...} where instructions are skipped;
 * a range of offsets, or the whole method, can be listed instead, every instruction
 * included. With costs, each instruction's latency and reciprocal throughput in cycles,
 * on the microarchitecture the recording was made on, are shown too (blank where the
 * model has none).
 *
 * @param disassembler decodes the method's code
 * @param from         the first offset to list, 0 for the start
 * @param to           the offset to stop listing at, exclusive; {@code Integer.MAX_VALUE}
 *                     for the end
 * @param everything   whether to list unsampled instructions too
 * @param bytes        whether to show each instruction's bytes
 * @param costs        the microarchitecture whose costs to show, or null for none
 */
public record ProfileListing(Disassembler disassembler, int from, int to, boolean everything, boolean bytes,
        Microarchitecture costs) {

    public ProfileListing(Disassembler disassembler, int from, int to, boolean everything, boolean bytes) {
        this(disassembler, from, to, everything, bytes, null);
    }

    /** Lists only the sampled instructions of the whole method. */
    public static ProfileListing sampled(Disassembler disassembler) {
        return new ProfileListing(disassembler, 0, Integer.MAX_VALUE, false, false);
    }

    public void format(MethodRecord method, PrintStream out) {
        format(method, out, List.of());
    }

    /** Lists the method's instructions, with {@code notes} as lines of the header. */
    public void format(MethodRecord method, PrintStream out, List<String> notes) {
        out.println(method.name());
        out.printf(Locale.ROOT, "  %s, compile id %d, %d bytes at 0x%x, %d samples%s%n", tier(method.compLevel()),
                method.compileId(), method.codeSize(), method.codeBegin(), method.count(),
                method.missingCounts() ? " (some not attributed to instructions: the agent's counters were full)" : "");
        for (String note : notes) {
            out.println("  " + note);
        }
        if (method.code() == null) {
            out.println("  the machine code wasn't captured");
            return;
        }
        List<Row> rows = rows(method);
        if (rows.isEmpty()) {
            out.println(everything ? "  no instructions in that range" : "  no samples at any instruction in that range");
            return;
        }
        int bytesWidth = "bytes".length();
        int instructionWidth = "instruction".length();
        for (Row row : rows) {
            bytesWidth = Math.max(bytesWidth, row.bytes.length());
            instructionWidth = Math.max(instructionWidth, row.instruction.length());
        }
        if (costs != null) {
            out.printf(Locale.ROOT, "  lat, rtput: latency and reciprocal throughput in cycles on %s (%s)%n",
                    costs.costs().cpu(), costs.reason());
        }
        out.println();
        String bytesHeader = bytes ? String.format(Locale.ROOT, "  %-" + bytesWidth + "s", "bytes") : "";
        String costsHeader = costs == null ? "" : String.format(Locale.ROOT, "  %4s  %5s", "lat", "rtput");
        out.printf(Locale.ROOT, "  %-8s%s  %-" + instructionWidth + "s%s  %7s  %7s%n", "offset", bytesHeader,
                "instruction", costsHeader, "count", "%");
        int previousEnd = -1;
        boolean interpreterCall = false;
        for (Row row : rows) {
            if (previousEnd >= 0 && row.offset != previousEnd) {
                out.println("  ...");
            }
            previousEnd = row.offset + row.length;
            String count = row.count == 0 ? "" : Long.toString(row.count);
            String percent = row.count == 0 ? ""
                    : String.format(Locale.ROOT, "%6.2f%%", method.count() == 0 ? 0 : 100.0 * row.count / method.count());
            String bytesColumn = bytes ? String.format(Locale.ROOT, "  %-" + bytesWidth + "s", row.bytes) : "";
            String costsColumn = costs == null ? "" : row.cost == null ? String.format(Locale.ROOT, "  %4s  %5s", "", "")
                    : String.format(Locale.ROOT, "  %4d  %5.2f", row.cost.latency(), row.cost.reciprocalThroughput());
            String line = String.format(Locale.ROOT, "  %-8s%s  %-" + instructionWidth + "s%s  %7s  %7s",
                    "+0x" + Integer.toHexString(row.offset), bytesColumn, row.instruction, costsColumn, count, percent);
            if (method.hasInterpreterCall() && row.offset == method.interpreterCall()) {
                // Plain text: a terminal may not show a warning sign.
                line += "  (!) interpreter call";
                interpreterCall = true;
            }
            out.println(line.stripTrailing());
        }
        if (interpreterCall) {
            out.println();
            out.printf(Locale.ROOT, "  (!) %s.%n", capitalise(Analysis.INTERPRETER_CALL_COST));
        }
    }

    private static String capitalise(String text) {
        return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    private record Row(int offset, int length, String bytes, String instruction, InstructionCosts.Cost cost,
            long count) {}

    private List<Row> rows(MethodRecord method) {
        long base = method.codeBegin();
        byte[] code = method.code();
        List<Row> rows = new ArrayList<>();
        for (Instruction instruction : disassembler.decodeAll(code, base)) {
            int offset = (int) (instruction.address() - base);
            if (offset < from || offset >= to) {
                continue;
            }
            long count = samples(method, offset, instruction.length());
            if (everything || count > 0) {
                rows.add(new Row(offset, instruction.length(), hex(code, offset, instruction.length()),
                        text(instruction, method), costs == null ? null : costs.costs().of(instruction).orElse(null),
                        count));
            }
        }
        return rows;
    }

    // The instruction's text, with a direct branch within the method annotated with the
    // target's offset.
    private static String text(Instruction instruction, MethodRecord method) {
        String text = instruction.text();
        if (instruction.branchTarget().isPresent()) {
            long target = instruction.branchTarget().getAsLong() - method.codeBegin();
            if (target >= 0 && target < method.codeSize()) {
                text += " <+0x" + Long.toHexString(target) + ">";
            }
        }
        return text;
    }

    // Samples on any byte of the instruction: sampled PCs are instruction starts, but
    // counting every byte doesn't depend on that.
    private static long samples(MethodRecord method, int offset, int length) {
        long count = 0;
        for (int i = offset; i < offset + length; i++) {
            count += method.countAt(i);
        }
        return count;
    }

    private static String hex(byte[] code, int offset, int length) {
        StringBuilder hex = new StringBuilder(length * 3);
        for (int i = offset; i < Math.min(code.length, offset + length); i++) {
            if (i > offset) {
                hex.append(' ');
            }
            hex.append(Character.forDigit((code[i] >> 4) & 0xF, 16));
            hex.append(Character.forDigit(code[i] & 0xF, 16));
        }
        return hex.toString();
    }

    static String tier(int compLevel) {
        return switch (compLevel) {
            case 1 -> "tier 1 (C1)";
            case 2 -> "tier 2 (C1, limited profiling)";
            case 3 -> "tier 3 (C1, full profiling)";
            case 4 -> "tier 4 (C2)";
            default -> "tier unknown";
        };
    }
}
