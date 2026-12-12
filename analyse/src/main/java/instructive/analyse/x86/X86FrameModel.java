package instructive.analyse.x86;

import instructive.analyse.FrameModel;
import instructive.disassemble.Instruction;

/** {@link FrameModel} for x86-64: HotSpot keeps the current thread in {@code r15}. */
public final class X86FrameModel implements FrameModel {
    @Override
    public String stackPointer() {
        return "rsp";
    }

    @Override
    public boolean isSafepointPoll(Instruction instruction) {
        return instruction.mnemonic().equals("test") && instruction.operands().matches("dword ptr \\[r\\w+\\], eax");
    }

    @Override
    public boolean loadsPollingWord(Instruction instruction) {
        return instruction.mnemonic().equals("mov") && instruction.operands().matches("r\\w+, qword ptr \\[r15 \\+ 0x[0-9a-f]+\\]");
    }
}
