package instructive.analyse.aarch64;

import instructive.analyse.FrameModel;
import instructive.disassemble.Instruction;

/** {@link FrameModel} for AArch64: HotSpot keeps the current thread in {@code x28}. */
public final class Aarch64FrameModel implements FrameModel {
    @Override
    public String stackPointer() {
        return "sp";
    }

    @Override
    public boolean isSafepointPoll(Instruction instruction) {
        return instruction.mnemonic().equals("ldr") && instruction.operands().startsWith("wzr, [x");
    }

    @Override
    public boolean loadsPollingWord(Instruction instruction) {
        return instruction.mnemonic().equals("ldr") && instruction.operands().matches("x\\d+, \\[x28, #0x[0-9a-f]+\\]");
    }
}
