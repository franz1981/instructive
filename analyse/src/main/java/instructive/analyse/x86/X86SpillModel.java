package instructive.analyse.x86;

import instructive.analyse.SpillModel;
import instructive.disassemble.Instruction;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * {@link SpillModel} for x86-64: {@code movd}/{@code movq} (and their VEX forms) between an
 * {@code xmm} register and a general purpose one, as C2 emits them to spill.
 */
public final class X86SpillModel implements SpillModel {
    private static final Pattern GENERAL = Pattern.compile("r[a-z0-9]+d?|e[a-z]{2}");
    private static final Pattern VECTOR = Pattern.compile("xmm[0-9]+");

    @Override
    public Optional<Direction> transfer(Instruction instruction) {
        switch (instruction.mnemonic()) {
            case "movd", "movq", "vmovd", "vmovq" -> {
            }
            default -> {
                return Optional.empty();
            }
        }
        String[] operands = instruction.operands().split(", ");
        if (operands.length != 2) {
            return Optional.empty();
        }
        if (VECTOR.matcher(operands[0]).matches() && GENERAL.matcher(operands[1]).matches()) {
            return Optional.of(Direction.TO_VECTOR);
        }
        if (GENERAL.matcher(operands[0]).matches() && VECTOR.matcher(operands[1]).matches()) {
            return Optional.of(Direction.FROM_VECTOR);
        }
        return Optional.empty();
    }
}
