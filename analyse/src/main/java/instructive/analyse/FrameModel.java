package instructive.analyse;

import instructive.analyse.aarch64.Aarch64FrameModel;
import instructive.analyse.x86.X86FrameModel;
import instructive.disassemble.Instruction;

import java.util.Locale;
import java.util.Optional;

/**
 * The instructions of one architecture that touch HotSpot's runtime structures rather than
 * the program's data, as {@link InstructionRoles} needs to know them: the stack pointer
 * that spill slots are addressed from, and the load or test that polls for a safepoint.
 * Registers are named canonically, as the architecture's
 * {@link instructive.disassemble.RegisterModel} names them.
 */
public interface FrameModel {
    /** The canonical name of the stack pointer: {@code sp}, {@code rsp}. */
    String stackPointer();

    /**
     * Whether {@code instruction} is a safepoint poll: a load from the thread's polling word
     * whose value is discarded ({@code ldr wzr, [x8]}), or a test against it
     * ({@code test dword ptr [r10], eax}).
     */
    boolean isSafepointPoll(Instruction instruction);

    /**
     * Whether {@code instruction} loads the address a safepoint poll reads, from the current
     * thread ({@code ldr x8, [x28, #0x30]}; {@code mov r10, qword ptr [r15 + 0x28]}).
     */
    boolean loadsPollingWord(Instruction instruction);

    /** The model for an {@code os.arch} value, if there is one. */
    static Optional<FrameModel> forArchitecture(String arch) {
        return switch (arch.toLowerCase(Locale.ROOT)) {
            case "aarch64", "arm64" -> Optional.of(new Aarch64FrameModel());
            case "amd64", "x86_64" -> Optional.of(new X86FrameModel());
            default -> Optional.empty();
        };
    }
}
