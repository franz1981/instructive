package instructive.disassemble;

/**
 * An address formed from registers: {@code base + index * scale + displacement}, registers
 * by canonical name, as the architecture's {@link RegisterModel} names them.
 *
 * @param base         the base register, or null if there is none ({@code [8*r11 + 0xc]})
 *                     or it isn't one the model tracks (RIP-relative, a literal)
 * @param index        the index register, or null if there is none
 * @param scale        what the index is multiplied by, 1 if there is no index
 * @param displacement the constant added
 */
public record Address(String base, String index, int scale, long displacement) {
    /** {@code base + displacement}. */
    public static Address of(String base, long displacement) {
        return new Address(base, null, 1, displacement);
    }
}
