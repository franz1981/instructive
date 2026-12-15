package instructive.analyse;

import instructive.analyse.aarch64.Aarch64CallTargetModel;
import instructive.analyse.x86.X86CallTargetModel;
import instructive.disassemble.Instruction;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Where one architecture's calls go, as {@link SplicedCode} needs to know to splice a
 * HotSpot stub in at its call. A direct call says so itself; C2 also calls the runtime and
 * its stubs through a register it has just loaded with the address: on x86-64
 * {@code movabs r10, imm64} (or {@code lea r10, [rip + d]}) then {@code call r10}, on
 * AArch64 {@code mov}/{@code movk} (or {@code adrp}/{@code add}) then {@code blr}.
 */
public interface CallTargetModel {

    /** How many instructions before a call through a register are searched for its address. */
    int SEARCH = 6;

    /**
     * Where the call at {@code code.get(index)} goes: a direct call's target, or for a call
     * through a register, the constant the instructions just before it put there (searching
     * at most {@link #SEARCH} back, never past {@code start} or another control-flow
     * instruction). Empty if it isn't a call or the address isn't a constant.
     */
    OptionalLong target(List<Instruction> code, int start, int index);

    /** The model for an {@code os.arch} value, if there is one. */
    static Optional<CallTargetModel> forArchitecture(String arch) {
        return switch (arch.toLowerCase(Locale.ROOT)) {
            case "aarch64", "arm64" -> Optional.of(new Aarch64CallTargetModel());
            case "amd64", "x86_64" -> Optional.of(new X86CallTargetModel());
            default -> Optional.empty();
        };
    }
}
