package instructive.disassemble;

/**
 * One memory operand of an instruction and what the instruction does with it.
 *
 * @param address the address accessed. Post-indexed addressing ({@code [x1], #0x8}) accesses
 *                the base before it is updated, so its displacement is 0.
 * @param size    the bytes accessed (a pair's both registers), or 0 if they can't be told
 *                from the instruction ({@code [x0, #1, mul vl]}, a structure of registers)
 * @param loads   whether the instruction reads the memory
 * @param stores  whether it writes the memory; both for a read-modify-write
 *                ({@code add dword ptr [rax], 1}, {@code ldadd})
 */
public record MemoryAccess(Address address, int size, boolean loads, boolean stores) {}
