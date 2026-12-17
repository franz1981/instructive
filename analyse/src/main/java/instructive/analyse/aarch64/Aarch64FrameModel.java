package instructive.analyse.aarch64;

import instructive.analyse.FrameModel;
import instructive.disassemble.Instruction;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** {@link FrameModel} for AArch64: HotSpot keeps the current thread in {@code x28}. */
public final class Aarch64FrameModel implements FrameModel {
    @Override
    public String stackPointer() {
        return "sp";
    }

    @Override
    public String threadRegister() {
        return "x28";
    }

    @Override
    public Set<String> callRegisters() {
        return Set.of("x0", "x1", "x2", "x3", "x4", "x5", "x6", "x7", "x8", "x9");
    }

    @Override
    public boolean isSafepointPoll(Instruction instruction) {
        return instruction.mnemonic().equals("ldr") && instruction.operands().startsWith("wzr, [x");
    }

    // The registers before the brackets, then an immediate offset from sp; pre-indexed with
    // "!", post-indexed with ", #0x.." after the brackets (both at the old sp's offset or the
    // new one's, whichever the access uses).
    private static final Pattern SLOT = Pattern.compile("^([^\\[]*)\\[sp(?:, #(-?0x[0-9a-f]+))?\\]!?(?:, #-?0x[0-9a-f]+)?$");

    @Override
    public Optional<StackSlot> stackSlot(Instruction instruction) {
        Matcher matcher = SLOT.matcher(instruction.operands());
        if (!matcher.matches()) {
            return Optional.empty();
        }
        String[] registers = matcher.group(1).split(",");
        int count = 0;
        int width = 0;
        for (String register : registers) {
            String name = register.trim();
            if (name.isEmpty()) {
                continue;
            }
            count++;
            if (width == 0) {
                width = switch (name.charAt(0)) {
                    case 'b' -> 1;
                    case 'h' -> 2;
                    case 'w', 's' -> 4;
                    case 'x', 'd' -> 8;
                    case 'q' -> 16;
                    default -> 0;
                };
            }
        }
        String mnemonic = instruction.mnemonic();
        if (mnemonic.endsWith("b") && !mnemonic.startsWith("ldp") && !mnemonic.startsWith("stp")) {
            width = 1;
        } else if (mnemonic.endsWith("h")) {
            width = 2;
        } else if (mnemonic.equals("ldrsw") || mnemonic.equals("ldursw")) {
            width = 4;
        }
        if (width == 0 || count == 0) {
            return Optional.empty();
        }
        long offset = matcher.group(2) == null ? 0 : Long.decode(matcher.group(2));
        return Optional.of(new StackSlot(offset, width * count));
    }

    @Override
    public boolean loadsPollingWord(Instruction instruction) {
        return instruction.mnemonic().equals("ldr") && instruction.operands().matches("x\\d+, \\[x28, #0x[0-9a-f]+\\]");
    }
}
