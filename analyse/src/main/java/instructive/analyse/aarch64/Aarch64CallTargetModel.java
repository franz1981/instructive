package instructive.analyse.aarch64;

import instructive.analyse.CallTargetModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import java.util.List;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link CallTargetModel} for AArch64, over {@link instructive.disassemble.aarch64.Aarch64Disassembler}'s
 * text: {@code bl} says where it goes; {@code blr xN} goes where the instructions before it
 * put in {@code xN}, built 16 bits at a time ({@code mov xN, #imm} then
 * {@code movk xN, #imm, lsl #s}) or as a page and an offset ({@code adrp xN, page} then
 * {@code add xN, xN, #imm}).
 */
public final class Aarch64CallTargetModel implements CallTargetModel {

    private static final Pattern REGISTER = Pattern.compile("x(\\d+)");
    private static final Pattern MOVE = Pattern.compile("x(\\d+), #(-?(?:0x[0-9a-f]+|\\d+))");
    private static final Pattern MOVK = Pattern.compile("x(\\d+), #(0x[0-9a-f]+|\\d+)(?:, lsl #(\\d+))?");
    private static final Pattern ADRP = Pattern.compile("x(\\d+), (0x[0-9a-f]+)");
    private static final Pattern ADD = Pattern.compile("x(\\d+), x(\\d+), #(0x[0-9a-f]+|\\d+)");

    @Override
    public OptionalLong target(List<Instruction> code, int start, int index) {
        Instruction call = code.get(index);
        if (call.kind() == InstructionKind.CALL) {
            return call.branchTarget();
        }
        if (call.kind() != InstructionKind.INDIRECT_CALL || !call.mnemonic().equals("blr")) {
            return OptionalLong.empty();
        }
        Matcher register = REGISTER.matcher(call.operands());
        if (!register.matches()) {
            return OptionalLong.empty();
        }
        String target = register.group(1);
        // Bits set by movk, applied over the base once it is found.
        long kept = 0;
        long keptMask = 0;
        long add = 0;
        for (int i = index - 1; i >= Math.max(start, index - SEARCH); i--) {
            Instruction instruction = code.get(i);
            if (instruction.kind().isControlFlow()) {
                break;
            }
            String operands = instruction.operands();
            switch (instruction.mnemonic()) {
                case "movk" -> {
                    Matcher m = MOVK.matcher(operands);
                    if (m.matches() && m.group(1).equals(target)) {
                        int shift = m.group(3) == null ? 0 : Integer.parseInt(m.group(3));
                        long mask = 0xFFFFL << shift;
                        if ((keptMask & mask) == 0) {
                            kept |= (parse(m.group(2)) << shift) & mask;
                            keptMask |= mask;
                        }
                        continue;
                    }
                }
                case "mov", "movz", "movn" -> {
                    Matcher m = MOVE.matcher(operands);
                    if (m.matches() && m.group(1).equals(target)) {
                        return OptionalLong.of(((parse(m.group(2)) & ~keptMask) | kept) + add);
                    }
                }
                case "add" -> {
                    Matcher m = ADD.matcher(operands);
                    if (m.matches() && m.group(1).equals(target) && m.group(2).equals(target) && keptMask == 0) {
                        add += parse(m.group(3));
                        continue;
                    }
                }
                case "adrp" -> {
                    Matcher m = ADRP.matcher(operands);
                    if (m.matches() && m.group(1).equals(target) && keptMask == 0) {
                        return OptionalLong.of(parse(m.group(2)) + add);
                    }
                }
                default -> {
                }
            }
            if (writes(operands, target)) {
                return OptionalLong.empty();
            }
        }
        return OptionalLong.empty();
    }

    // Whether an instruction's first operand, its destination for the instructions that
    // matter here, is x<register> or w<register>.
    private static boolean writes(String operands, String register) {
        return operands.startsWith("x" + register + ",") || operands.startsWith("w" + register + ",")
                || operands.equals("x" + register) || operands.equals("w" + register);
    }

    private static long parse(String text) {
        boolean negative = text.startsWith("-");
        String digits = negative ? text.substring(1) : text;
        long value = digits.startsWith("0x") ? Long.parseUnsignedLong(digits.substring(2), 16) : Long.parseLong(digits);
        return negative ? -value : value;
    }
}
