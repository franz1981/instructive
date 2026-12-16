package instructive.analyse.aarch64;

import instructive.analyse.SpillModel;
import instructive.disassemble.Instruction;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * {@link SpillModel} for AArch64: {@code fmov} between a {@code d}/{@code s}/{@code h}
 * register (or the upper half, {@code v.d[1]}) and an {@code x}/{@code w} register, and lane
 * moves ({@code mov v.d[0], x}, an {@code ins}; {@code mov x, v.d[0]}, a {@code umov}).
 */
public final class Aarch64SpillModel implements SpillModel {
    private static final Pattern GENERAL = Pattern.compile("[xw]([0-9]|[12][0-9]|30)");
    private static final Pattern VECTOR = Pattern.compile("[dsh][0-9]+|v[0-9]+\\.[bhsd]\\[[0-9]+\\]");

    @Override
    public Optional<Direction> transfer(Instruction instruction) {
        switch (instruction.mnemonic()) {
            case "fmov", "mov", "ins", "umov" -> {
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
