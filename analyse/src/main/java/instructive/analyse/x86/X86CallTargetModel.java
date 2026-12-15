package instructive.analyse.x86;

import instructive.analyse.CallTargetModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import java.util.List;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link CallTargetModel} for x86-64, over {@link instructive.disassemble.x86.X86Disassembler}'s
 * text: a direct {@code call} says where it goes; {@code call r10} goes where the
 * instruction before it put in {@code r10}: {@code movabs r10, imm64}, {@code mov r10, imm}
 * or {@code lea r10, [rip + d]} (from the end of the {@code lea}).
 */
public final class X86CallTargetModel implements CallTargetModel {

    private static final Pattern REGISTER = Pattern.compile("r(?:[a-z]{2}|\\d+)");
    private static final Pattern IMMEDIATE = Pattern.compile("(r(?:[a-z]{2}|\\d+)), (0x[0-9a-f]+|\\d+)");
    private static final Pattern RIP = Pattern.compile("(r(?:[a-z]{2}|\\d+)), \\[rip(?: ([+-]) (0x[0-9a-f]+|\\d+))?\\]");

    @Override
    public OptionalLong target(List<Instruction> code, int start, int index) {
        Instruction call = code.get(index);
        if (call.kind() == InstructionKind.CALL) {
            return call.branchTarget();
        }
        if (call.kind() != InstructionKind.INDIRECT_CALL || !REGISTER.matcher(call.operands()).matches()) {
            return OptionalLong.empty();
        }
        String target = call.operands();
        for (int i = index - 1; i >= Math.max(start, index - SEARCH); i--) {
            Instruction instruction = code.get(i);
            if (instruction.kind().isControlFlow()) {
                break;
            }
            String operands = instruction.operands();
            if (instruction.mnemonic().equals("movabs") || instruction.mnemonic().equals("mov")) {
                Matcher m = IMMEDIATE.matcher(operands);
                if (m.matches() && m.group(1).equals(target)) {
                    return OptionalLong.of(parse(m.group(2)));
                }
            } else if (instruction.mnemonic().equals("lea")) {
                Matcher m = RIP.matcher(operands);
                if (m.matches() && m.group(1).equals(target)) {
                    long displacement = m.group(3) == null ? 0 : parse(m.group(3));
                    long next = instruction.address() + instruction.length();
                    return OptionalLong.of("-".equals(m.group(2)) ? next - displacement : next + displacement);
                }
            }
            // Anything else writing the register (a 64-bit name is enough: C2 loads call
            // addresses whole) means the address isn't a constant here.
            if (operands.startsWith(target + ",")) {
                return OptionalLong.empty();
            }
        }
        return OptionalLong.empty();
    }

    private static long parse(String text) {
        return text.startsWith("0x") ? Long.parseUnsignedLong(text.substring(2), 16) : Long.parseLong(text);
    }
}
