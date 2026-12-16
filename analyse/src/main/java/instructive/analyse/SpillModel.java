package instructive.analyse;

import instructive.analyse.aarch64.Aarch64SpillModel;
import instructive.analyse.x86.X86SpillModel;
import instructive.disassemble.Instruction;
import java.util.Optional;

/**
 * Plain moves between a general purpose register and a floating point or vector register,
 * which register allocators use as spill slots: C2 parks an integer or pointer in an
 * {@code xmm} register (x86-64, {@code movd}/{@code movq}) or a {@code d}/{@code s}
 * register (AArch64, {@code fmov}, or a lane move) when it runs out of general purpose
 * registers, and moves it back before it's used. Whether a move is a spill depends on what
 * happens to the value in between ({@link Spills}); this only says which way a move goes.
 */
public interface SpillModel {

    /** Which way a move between register files goes. */
    enum Direction {
        /** From a general purpose register into a floating point or vector register. */
        TO_VECTOR,
        /** From a floating point or vector register into a general purpose register. */
        FROM_VECTOR
    }

    /**
     * The direction of {@code instruction} if it is a plain move of a value between a general
     * purpose register and a floating point or vector register, with no memory operand.
     */
    Optional<Direction> transfer(Instruction instruction);

    /** The model for {@code os.arch}, if there is one. */
    static Optional<SpillModel> forArchitecture(String arch) {
        return switch (arch) {
            case "aarch64", "arm64" -> Optional.of(new Aarch64SpillModel());
            case "amd64", "x86_64" -> Optional.of(new X86SpillModel());
            default -> Optional.empty();
        };
    }
}
