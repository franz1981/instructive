package instructive.analyse.x86;

import instructive.analyse.FrameModel;
import instructive.disassemble.Instruction;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** {@link FrameModel} for x86-64: HotSpot keeps the current thread in {@code r15}. */
public final class X86FrameModel implements FrameModel {
    @Override
    public String stackPointer() {
        return "rsp";
    }

    @Override
    public String threadRegister() {
        return "r15";
    }

    @Override
    public Set<String> callRegisters() {
        return Set.of("rdi", "rsi", "rdx", "rcx", "r8", "r9", "rax", "r10");
    }

    @Override
    public boolean isSafepointPoll(Instruction instruction) {
        return instruction.mnemonic().equals("test") && instruction.operands().matches("dword ptr \\[r\\w+\\], eax");
    }

    private static final Pattern SLOT = Pattern.compile(
            "\\b(byte|word|dword|qword|xmmword|ymmword|zmmword) ptr \\[rsp(?: ([+-]) (0x[0-9a-f]+))?\\]");

    @Override
    public Optional<StackSlot> stackSlot(Instruction instruction) {
        Matcher matcher = SLOT.matcher(instruction.operands());
        if (!matcher.find()) {
            return Optional.empty();
        }
        int length = switch (matcher.group(1)) {
            case "byte" -> 1;
            case "word" -> 2;
            case "dword" -> 4;
            case "qword" -> 8;
            case "xmmword" -> 16;
            case "ymmword" -> 32;
            default -> 64;
        };
        long offset = matcher.group(3) == null ? 0 : Long.decode(matcher.group(3));
        return Optional.of(new StackSlot(matcher.group(2) != null && matcher.group(2).equals("-") ? -offset : offset,
                length));
    }

    @Override
    public boolean loadsPollingWord(Instruction instruction) {
        return instruction.mnemonic().equals("mov") && instruction.operands().matches("r\\w+, qword ptr \\[r15 \\+ 0x[0-9a-f]+\\]");
    }
}
