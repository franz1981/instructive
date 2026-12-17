package instructive.disassemble;

import instructive.disassemble.aarch64.Aarch64RegisterModel;
import instructive.disassemble.x86.X86RegisterModel;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Which registers instructions of one architecture read and write. */
public interface RegisterModel {

    /** The registers {@code instruction} reads and writes; {@link RegisterUsage#UNKNOWN} if it wasn't decoded. */
    RegisterUsage usage(Instruction instruction);

    /**
     * The registers {@code instruction} reads to form memory addresses: those inside its
     * memory operands' brackets, by canonical name, as {@link #usage} names them. A load's
     * memory access waits only for these, not for the other registers it reads (the
     * register operand of an x86 {@code add eax, dword ptr [rbx]}).
     */
    default Set<String> addresses(Instruction instruction) {
        return Set.of();
    }

    /**
     * The memory {@code instruction} accesses through its operands, in operand order: loads,
     * stores and read-modify-writes, not a {@code lea}'s or a prefetch's address, and not
     * implicit accesses (a call's return address, {@code push}, string instructions). Empty if
     * it accesses none or wasn't decoded.
     */
    default List<MemoryAccess> memoryAccesses(Instruction instruction) {
        return List.of();
    }

    /**
     * The address {@code instruction} computes into its one destination register, if it is
     * address arithmetic the model knows: a register copy ({@code mov x1, x2}: {@code x2 + 0}),
     * an addition of a constant or a scaled register ({@code add x13, x2, w0, sxtw #2},
     * {@code lea r10, [rdx + 4*r9 + 0x10]}). 64-bit forms only: a 32-bit result isn't an address.
     *
     * @return the destination register and the address it receives
     */
    default Optional<Map.Entry<String, Address>> computedAddress(Instruction instruction) {
        return Optional.empty();
    }

    /** The canonical name of the stack pointer: {@code sp}, {@code rsp}; empty if the model has none. */
    default Optional<String> stackPointer() {
        return Optional.empty();
    }

    /** The register model for an {@code os.arch} value, if there is one. */
    static Optional<RegisterModel> forArchitecture(String arch) {
        return switch (arch.toLowerCase(Locale.ROOT)) {
            case "aarch64", "arm64" -> Optional.of(new Aarch64RegisterModel());
            case "amd64", "x86_64" -> Optional.of(new X86RegisterModel());
            default -> Optional.empty();
        };
    }
}
