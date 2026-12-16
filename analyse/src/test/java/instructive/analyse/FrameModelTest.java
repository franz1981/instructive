package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.analyse.aarch64.Aarch64FrameModel;
import instructive.analyse.x86.X86FrameModel;
import instructive.disassemble.Instruction;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class FrameModelTest {

    private static Instruction at(Listing method, long offset) {
        return method.code().stream().filter(i -> i.address() - Listing.BASE == offset).findFirst().orElseThrow();
    }

    @Test
    void stackSlotsOnAarch64() {
        Listing method = Architecture.AARCH64.load("list-add.tsv");
        FrameModel frames = new Aarch64FrameModel();
        // ldp w13, w12, [sp, #0x10]: two words.
        assertEquals(Optional.of(new FrameModel.StackSlot(0x10, 8)), frames.stackSlot(at(method, 0x278)));
        // str w12, [sp, #0x14]
        assertEquals(Optional.of(new FrameModel.StackSlot(0x14, 4)), frames.stackSlot(at(method, 0x118)));
        // stp x1, x3, [sp, #-0x50]!: pre-indexed, at the new stack pointer.
        assertEquals(Optional.of(new FrameModel.StackSlot(-0x50, 16)), frames.stackSlot(at(method, 0x880)));
        // ldp x1, x3, [sp], #0x50: post-indexed, at the old one.
        assertEquals(Optional.of(new FrameModel.StackSlot(0, 16)), frames.stackSlot(at(method, 0x8b8)));
        // ldr x10, [x15]: not the stack.
        assertEquals(Optional.empty(), frames.stackSlot(at(method, 0x19c)));
    }

    @Test
    void stackSlotsOnX86() {
        Listing method = Architecture.X86.load("box-integers.tsv");
        FrameModel frames = new X86FrameModel();
        // mov qword ptr [rsp + 0x8], rcx
        assertEquals(Optional.of(new FrameModel.StackSlot(8, 8)), frames.stackSlot(at(method, 0x144)));
        // mov dword ptr [rsp + 0x18], ebx
        assertEquals(Optional.of(new FrameModel.StackSlot(0x18, 4)), frames.stackSlot(at(method, 0x136)));
        // mov r9, qword ptr [rsp]
        assertEquals(Optional.of(new FrameModel.StackSlot(0, 8)), frames.stackSlot(at(method, 0x164)));
    }

    @Test
    void slotsOverlapWhenTheyShareAByte() {
        FrameModel.StackSlot pair = new FrameModel.StackSlot(0x10, 8);
        assertTrue(pair.overlaps(new FrameModel.StackSlot(0x14, 4)));
        assertFalse(pair.overlaps(new FrameModel.StackSlot(0x18, 4)));
        assertFalse(pair.overlaps(new FrameModel.StackSlot(0xc, 4)));
    }
}
