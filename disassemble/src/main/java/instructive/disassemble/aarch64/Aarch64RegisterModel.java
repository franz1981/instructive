package instructive.disassemble.aarch64;

import instructive.disassemble.Address;
import instructive.disassemble.Instruction;
import instructive.disassemble.MemoryAccess;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Register usage of instructions decoded by {@link Aarch64Disassembler}, worked out from
 * their mnemonic and operands.
 *
 * <p>Canonical names: {@code x0}-{@code x30} for general registers (whether written
 * {@code w} or {@code x}), {@code sp} for the stack pointer, {@code v0}-{@code v31}
 * for floating point, SIMD and SVE vector registers (whether written {@code b},
 * {@code h}, {@code s}, {@code d}, {@code q}, {@code v} or {@code z}, which overlap), and
 * {@code p0}-{@code p15} for SVE predicates (also written {@code pn}). The zero register
 * is left out.
 *
 * <p>Generally the first operand is written and the rest are read. The exceptions:
 * <ul>
 *   <li>compares, tests, conditional branches on a register, indirect branches, stores,
 *       prefetches and system register writes only read;</li>
 *   <li>loads write their destination(s) and read the address registers;</li>
 *   <li>pre- and post-indexed memory operands (by an immediate or a register) also write
 *       their base register;</li>
 *   <li>{@code movk}, {@code bfi} and {@code bfxil} read the destination too, since they
 *       only replace some of its bits, and so do the Advanced SIMD instructions that
 *       write one lane ({@code mov v0.s[1], w1}, {@code ld1 { v0.s }[1], [x0]}) or the
 *       high half ({@code xtn2}, {@code shrn2} and the other narrowing forms), or
 *       accumulate into the destination ({@code mla}, {@code fmla}, {@code bsl},
 *       {@code sdot}, {@code tbx}, {@code aese}, the SHA instructions...);</li>
 *   <li>atomics: {@code ldadd}/{@code swp} and friends read the operand register and write
 *       the loaded value, compare-and-swap reads both and writes back the comparison
 *       register, and store-exclusive writes its status register;</li>
 *   <li>{@code bl} and {@code blr} write the link register, {@code x30}, and {@code ret}
 *       reads it;</li>
 *   <li>SVE: merging predication ({@code p0/m}) keeps the destination's inactive elements,
 *       so it reads the destination; element and predicate counts ({@code incb},
 *       {@code sqdecw}, {@code incp}...) and {@code insr} read it too; {@code ptest} only
 *       reads; a store's governing predicate is read, not stored.</li>
 * </ul>
 * Condition flags are not modelled.
 *
 * <p>An instance reuses its regex {@link Matcher}s from call to call, so it must not be
 * used by more than one thread at a time.
 */
public final class Aarch64RegisterModel implements RegisterModel {

    private static final Set<String> READ_ONLY = Set.of(
            "cmp", "cmn", "tst", "ccmp", "ccmn", "fcmp", "fcmpe", "fccmp", "fccmpe", "cbz", "cbnz", "tbz", "tbnz", "br", "prfm",
            "prfum", "msr", "dc", "ic", "sys", "ptest");
    private static final Set<String> READ_MODIFY_WRITE = Set.of(
            "movk", "bfi", "bfxil",
            "mla", "mls", "fmla", "fmls", "bsl", "bit", "bif", "sli", "sri", "ssra", "usra", "srsra", "ursra",
            "saba", "uaba", "sabal", "sabal2", "uabal", "uabal2", "sadalp", "uadalp", "smlal", "smlal2", "smlsl",
            "smlsl2", "umlal", "umlal2", "umlsl", "umlsl2", "sqdmlal", "sqdmlal2", "sqdmlsl", "sqdmlsl2", "sqrdmlah",
            "sqrdmlsh", "suqadd", "usqadd", "sdot", "udot", "usdot", "sudot", "smmla", "ummla", "usmmla", "fmlal",
            "fmlal2", "fmlsl", "fmlsl2", "fcmla", "bfdot", "bfmmla", "bfmlalb", "bfmlalt", "tbx", "aese", "aesd",
            "sha1c", "sha1p", "sha1m", "sha1su0", "sha1su1", "sha256h", "sha256h2", "sha256su0", "sha256su1",
            "sha512h", "sha512h2", "sha512su0", "sha512su1", "insr");
    private static final Pattern ATOMIC_LOAD = Pattern.compile("ld(add|clr|eor|set|smax|smin|umax|umin)(a|l|al)?[bh]?");
    private static final Pattern ATOMIC_STORE = Pattern.compile("st(add|clr|eor|set|smax|smin|umax|umin)l?[bh]?");
    private static final Pattern SWAP = Pattern.compile("swp(a|l|al)?[bh]?");
    private static final Pattern COMPARE_AND_SWAP = Pattern.compile("cas(a|l|al)?[bh]?");
    private static final Pattern STORE_EXCLUSIVE = Pattern.compile("stl?xr[bh]?");
    // Narrowing into the high half of the destination, keeping the low half.
    private static final Pattern NARROW_HIGH = Pattern.compile(
            "(sq|uq)?xtn2|sqxtun2|r?(add|sub)hn2|(sq|uq)?r?shrn2|sqr?shrun2|b?fcvtx?n2");
    // SVE counts added to or subtracted from the destination.
    private static final Pattern COUNT_UPDATE = Pattern.compile("(sq|uq)?(inc|dec)[bhwdp]");
    private static final Set<String> LOAD_PAIRS = Set.of("ldp", "ldnp", "ldpsw");

    // What the mnemonic patterns say of a mnemonic, as bits: matched once per mnemonic.
    private static final int ATOMIC_LOAD_KIND = 1;
    private static final int ATOMIC_STORE_KIND = 1 << 1;
    private static final int SWAP_KIND = 1 << 2;
    private static final int COMPARE_AND_SWAP_KIND = 1 << 3;
    private static final int STORE_EXCLUSIVE_KIND = 1 << 4;
    private static final int NARROW_HIGH_KIND = 1 << 5;
    private static final int COUNT_UPDATE_KIND = 1 << 6;
    private final Map<String, Integer> kinds = new HashMap<>();

    // The last instruction's operands, split: usage and memoryAccesses are asked of the same
    // instruction one after the other.
    private Instruction splitInstruction;
    private List<String> splitOperands;

    private int kinds(String mnemonic) {
        return kinds.computeIfAbsent(mnemonic, m -> (ATOMIC_LOAD.matcher(m).matches() ? ATOMIC_LOAD_KIND : 0)
                | (ATOMIC_STORE.matcher(m).matches() ? ATOMIC_STORE_KIND : 0)
                | (SWAP.matcher(m).matches() ? SWAP_KIND : 0)
                | (COMPARE_AND_SWAP.matcher(m).matches() ? COMPARE_AND_SWAP_KIND : 0)
                | (STORE_EXCLUSIVE.matcher(m).matches() ? STORE_EXCLUSIVE_KIND : 0)
                | (NARROW_HIGH.matcher(m).matches() ? NARROW_HIGH_KIND : 0)
                | (COUNT_UPDATE.matcher(m).matches() ? COUNT_UPDATE_KIND : 0));
    }

    // The instruction's operands, split; callers only read the list.
    private List<String> operands(Instruction instruction) {
        if (instruction != splitInstruction) {
            splitOperands = split(instruction.operands());
            splitInstruction = instruction;
        }
        return splitOperands;
    }

    @Override
    public RegisterUsage usage(Instruction instruction) {
        if (!instruction.isDecoded()) {
            return RegisterUsage.UNKNOWN;
        }
        String mnemonic = instruction.mnemonic();
        List<String> operands = operands(instruction);
        int kind = kinds(mnemonic);
        Set<String> reads = new LinkedHashSet<>();
        Set<String> writes = new LinkedHashSet<>();
        Set<String> stored = new LinkedHashSet<>();
        int memory = memoryOperand(operands);

        switch (mnemonic) {
            case "bl" -> writes.add("x30");
            case "blr" -> {
                registers(operands.get(0), reads);
                writes.add("x30");
            }
            case "ret" -> {
                if (operands.isEmpty()) {
                    reads.add("x30");
                } else {
                    registers(operands.get(0), reads);
                }
            }
            case "mrs" -> registers(operands.get(0), writes);
            default -> {
                if (READ_ONLY.contains(mnemonic)) {
                    operands.forEach(operand -> registers(operand, reads));
                } else if ((kind & ATOMIC_STORE_KIND) != 0) {
                    operands.forEach(operand -> registers(operand, reads));
                    registers(operands.get(0), stored);
                } else if ((kind & (ATOMIC_LOAD_KIND | SWAP_KIND)) != 0) {
                    registers(operands.get(0), reads);
                    registers(operands.get(2), reads);
                    registers(operands.get(1), writes);
                    registers(operands.get(0), stored);
                } else if ((kind & COMPARE_AND_SWAP_KIND) != 0) {
                    operands.forEach(operand -> registers(operand, reads));
                    registers(operands.get(0), writes);
                    // The new value; a pair (casp) stores the second pair.
                    for (int i = memory / 2; i < memory; i++) {
                        registers(operands.get(i), stored);
                    }
                } else if ((kind & STORE_EXCLUSIVE_KIND) != 0) {
                    registers(operands.get(0), writes);
                    for (int i = 1; i < operands.size(); i++) {
                        registers(operands.get(i), reads);
                        if (i < memory) {
                            registers(operands.get(i), stored);
                        }
                    }
                } else if (mnemonic.startsWith("ld")) {
                    int destinations = LOAD_PAIRS.contains(mnemonic) ? 2 : 1;
                    for (int i = 0; i < operands.size(); i++) {
                        registers(operands.get(i), i < destinations ? writes : reads);
                    }
                    if (lane(operands.get(0)) || merging(operands)) {
                        registers(operands.get(0), reads);
                    }
                } else if (mnemonic.startsWith("st")) {
                    operands.forEach(operand -> registers(operand, reads));
                    // The operands before the address are the data.
                    for (int i = 0; i < memory; i++) {
                        // Not an SVE store's governing predicate ("st1w { z0.s }, p0, [x0]").
                        if (i == 0 || !operands.get(i).startsWith("p")) {
                            registers(operands.get(i), stored);
                        }
                    }
                } else if (!mnemonic.equals("b") && !mnemonic.startsWith("b.") && !operands.isEmpty()) {
                    // b, b.cond, and anything without operands (hints, barriers) use none.
                    registers(operands.get(0), writes);
                    if (READ_MODIFY_WRITE.contains(mnemonic) || (kind & NARROW_HIGH_KIND) != 0
                            || lane(operands.get(0)) || (kind & COUNT_UPDATE_KIND) != 0 || merging(operands)) {
                        registers(operands.get(0), reads);
                    }
                    for (int i = 1; i < operands.size(); i++) {
                        registers(operands.get(i), reads);
                    }
                }
            }
        }
        if (memory >= 0 && writesBack(operands, memory)) {
            registers(baseRegister(operands.get(memory)), writes);
        }
        return new RegisterUsage(reads, writes, stored, true);
    }

    // Pre-indexed ([xn, #imm]!) or post-indexed ([xn], #imm or [xn], xm) addressing updates
    // the base: nothing else follows a memory operand.
    private static boolean writesBack(List<String> operands, int memory) {
        return operands.get(memory).endsWith("!") || memory + 1 < operands.size();
    }

    // SVE merging predication: inactive elements of the destination are kept.
    private static boolean merging(List<String> operands) {
        for (String operand : operands) {
            if (operand.endsWith("/m")) {
                return true;
            }
        }
        return false;
    }

    // A single lane of a vector register: "v0.s[1]", "{ v0.s, v1.s }[1]".
    private static boolean lane(String operand) {
        return operand.endsWith("]") && !operand.startsWith("[");
    }

    private static int memoryOperand(List<String> operands) {
        for (int i = 0; i < operands.size(); i++) {
            if (operands.get(i).startsWith("[")) {
                return i;
            }
        }
        return -1;
    }

    private static String baseRegister(String memory) {
        int end = memory.indexOf(',');
        return memory.substring(1, end >= 0 ? end : memory.indexOf(']'));
    }

    // Splits at commas outside brackets: "x0, [x1, #0x8]!" is two operands.
    static List<String> split(String operands) {
        List<String> result = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < operands.length(); i++) {
            char c = operands.charAt(i);
            if (c == '[' || c == '{') {
                depth++;
            } else if (c == ']' || c == '}') {
                depth--;
            } else if (c == ',' && depth == 0) {
                result.add(operands.substring(start, i).trim());
                start = i + 1;
            }
        }
        if (start < operands.length()) {
            result.add(operands.substring(start).trim());
        }
        return result;
    }

    @Override
    public Set<String> addresses(Instruction instruction) {
        Set<String> addresses = new LinkedHashSet<>();
        if (instruction.isDecoded()) {
            Matcher memory = MEMORY_OPERAND.matcher(instruction.operands());
            while (memory.find()) {
                registers(memory.group(1), addresses);
            }
        }
        return addresses;
    }

    private static final Pattern MEMORY_OPERAND = Pattern.compile("\\[([^\\]]*)\\]");

    private static final Set<String> PAIRS = Set.of("ldp", "ldnp", "ldpsw", "stp", "stnp", "ldxp", "ldaxp", "stxp",
            "stlxp", "casp", "caspa", "caspl", "caspal");
    // An index register's shift or extension: "lsl #3", "sxtw #2", "uxtw".
    private static final Pattern EXTEND = Pattern.compile("(?:lsl|[su]xt[wx]) #(\\d)|[su]xt[wx]");
    private static final Pattern IMMEDIATE = Pattern.compile("#(-?0x[0-9a-f]+|-?\\d+)");

    @Override
    public List<MemoryAccess> memoryAccesses(Instruction instruction) {
        if (!instruction.isDecoded()) {
            return List.of();
        }
        String mnemonic = instruction.mnemonic();
        List<String> operands = operands(instruction);
        int memory = memoryOperand(operands);
        if (memory < 0 || mnemonic.startsWith("prf")) {
            return List.of();
        }
        boolean loads;
        boolean stores;
        // The first register holding data, and how many do.
        int data = 0;
        int kind = kinds(mnemonic);
        if ((kind & (ATOMIC_STORE_KIND | ATOMIC_LOAD_KIND | SWAP_KIND | COMPARE_AND_SWAP_KIND)) != 0) {
            loads = true;
            stores = true;
        } else if ((kind & STORE_EXCLUSIVE_KIND) != 0 || mnemonic.startsWith("stlxp") || mnemonic.startsWith("stxp")) {
            loads = false;
            stores = true;
            data = 1;
        } else if (mnemonic.startsWith("ld")) {
            loads = true;
            stores = false;
        } else if (mnemonic.startsWith("st")) {
            loads = false;
            stores = true;
        } else {
            return List.of();
        }
        Address address = address(operands.get(memory), memory + 1 < operands.size());
        int size = address == null || data >= memory ? 0 : size(mnemonic, operands.get(data));
        if (PAIRS.contains(mnemonic)) {
            size *= 2;
        }
        if (address == null) {
            address = new Address(null, null, 1, 0);
            size = 0;
        }
        return List.of(new MemoryAccess(address, size, loads, stores));
    }

    // The address of a memory operand, "[x13, #0x10]"; a post-indexed one's ("[x1], #0x8")
    // is the base itself. Null for a vector-length multiple ("[x0, #1, mul vl]") or a vector
    // base or index (SVE gathers).
    private Address address(String operand, boolean postIndexed) {
        int close = operand.indexOf(']');
        String[] parts = splitAddress(operand.substring(1, close));
        String base = canonical(parts[0]);
        if (base == null || base.startsWith("v") || operand.contains("mul vl")) {
            return null;
        }
        if (parts.length == 1) {
            return Address.of(base, 0);
        }
        Matcher immediate = IMMEDIATE.matcher(parts[1]);
        if (immediate.matches()) {
            return Address.of(base, postIndexed ? 0 : Long.decode(immediate.group(1)));
        }
        String index = canonical(parts[1]);
        if (index == null || index.startsWith("v")) {
            return null;
        }
        int scale = 1;
        if (parts.length > 2) {
            Matcher extend = EXTEND.matcher(parts[2]);
            if (!extend.matches()) {
                return null;
            }
            scale = extend.group(1) == null ? 1 : 1 << Integer.parseInt(extend.group(1));
        }
        return new Address(base, index, scale, 0);
    }

    // An address's parts, split at ", " (what String.split(", ") gave, without a regex).
    private static String[] splitAddress(String inside) {
        List<String> parts = new ArrayList<>(3);
        int start = 0;
        for (int comma = inside.indexOf(", "); comma >= 0; comma = inside.indexOf(", ", start)) {
            parts.add(inside.substring(start, comma));
            start = comma + 2;
        }
        parts.add(inside.substring(start));
        // String.split drops trailing empty strings.
        int size = parts.size();
        while (size > 0 && parts.get(size - 1).isEmpty()) {
            size--;
        }
        return parts.subList(0, size).toArray(new String[0]);
    }

    // The bytes one register of a load or store moves: from the mnemonic's size suffix,
    // else the register's width. 0 for vectors and structures, whose length varies.
    private static int size(String mnemonic, String register) {
        if (register.isEmpty() || "{vzp".indexOf(register.charAt(0)) >= 0) {
            return 0;
        }
        if (mnemonic.endsWith("sw")) {
            return 4;
        }
        if (mnemonic.endsWith("b")) {
            return 1;
        }
        if (mnemonic.endsWith("h")) {
            return 2;
        }
        return switch (register.charAt(0)) {
            case 'b' -> 1;
            case 'h' -> 2;
            case 'w', 's' -> 4;
            case 'x', 'd' -> 8;
            case 'q' -> 16;
            default -> 0;
        };
    }

    @Override
    public Optional<Map.Entry<String, Address>> computedAddress(Instruction instruction) {
        if (!instruction.isDecoded()) {
            return Optional.empty();
        }
        String mnemonic = instruction.mnemonic();
        List<String> operands = operands(instruction);
        if (operands.size() < 2 || !isAddressRegister(operands.get(0)) || !isAddressRegister(operands.get(1))) {
            return Optional.empty();
        }
        String destination = canonical(operands.get(0));
        String base = canonical(operands.get(1));
        if (mnemonic.equals("mov") && operands.size() == 2) {
            return Optional.of(Map.entry(destination, Address.of(base, 0)));
        }
        if ((!mnemonic.equals("add") && !mnemonic.equals("sub")) || operands.size() < 3) {
            return Optional.empty();
        }
        Matcher immediate = IMMEDIATE.matcher(operands.get(2));
        if (immediate.matches()) {
            long value = Long.decode(immediate.group(1));
            if (operands.size() == 4) {
                if (!operands.get(3).equals("lsl #12")) {
                    return Optional.empty();
                }
                value <<= 12;
            }
            return Optional.of(Map.entry(destination, Address.of(base, mnemonic.equals("sub") ? -value : value)));
        }
        String index = canonical(operands.get(2));
        if (!mnemonic.equals("add") || index == null || index.startsWith("v") || index.startsWith("p")) {
            return Optional.empty();
        }
        int scale = 1;
        if (operands.size() == 4) {
            Matcher extend = EXTEND.matcher(operands.get(3));
            if (!extend.matches()) {
                return Optional.empty();
            }
            scale = extend.group(1) == null ? 1 : 1 << Integer.parseInt(extend.group(1));
        } else if (operands.get(2).startsWith("w")) {
            return Optional.empty();
        }
        return Optional.of(Map.entry(destination, new Address(base, index, scale, 0)));
    }

    // A 64-bit general register or the stack pointer: what an address is held in.
    private static boolean isAddressRegister(String operand) {
        int length = operand.length();
        return operand.equals("sp") || length >= 2 && length <= 3 && operand.charAt(0) == 'x'
                && isDigit(operand.charAt(1)) && (length == 2 || isDigit(operand.charAt(2)));
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    @Override
    public Optional<String> stackPointer() {
        return Optional.of("sp");
    }

    // The canonical name of one register as written, or null.
    private static String canonical(String operand) {
        String trimmed = operand.trim();
        return isWord(trimmed, 0, trimmed.length()) ? register(trimmed, 0, trimmed.length()) : null;
    }

    // Adds the canonical names of the registers in `operand` to `into`. A register is a
    // whole word (a maximal run of letters, digits and underscores), as REGISTER's \b
    // anchors had it: "x0", but not the "s" of "v0.4s" or anything in "0x10".
    private static void registers(String operand, Set<String> into) {
        int length = operand.length();
        int i = 0;
        while (i < length) {
            if (!isWordChar(operand.charAt(i))) {
                i++;
                continue;
            }
            int end = i + 1;
            while (end < length && isWordChar(operand.charAt(end))) {
                end++;
            }
            String name = register(operand, i, end);
            if (name != null) {
                into.add(name);
            }
            i = end;
        }
    }

    // Whether text[start, end) is one non-empty word.
    private static boolean isWord(String text, int start, int end) {
        if (start >= end) {
            return false;
        }
        for (int i = start; i < end; i++) {
            if (!isWordChar(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    // A word character, as regex's \b sees one.
    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    // The canonical name of the register the word text[start, end) names, or null if it
    // names none (or one there isn't, x31): [wx]N, [wx]zr (none), sp/wsp, [bhsdqvz]N (vN),
    // pN/pnN.
    private static String register(String text, int start, int end) {
        int length = end - start;
        char first = text.charAt(start);
        if (length == 2 && first == 's' && text.charAt(start + 1) == 'p'
                || length == 3 && first == 'w' && text.startsWith("sp", start + 1)) {
            return "sp";
        }
        int digits;
        String prefix;
        int limit;
        switch (first) {
            case 'w', 'x' -> {
                digits = start + 1;
                prefix = "x";
                limit = 30;
            }
            case 'b', 'h', 's', 'd', 'q', 'v', 'z' -> {
                digits = start + 1;
                prefix = "v";
                limit = 31;
            }
            case 'p' -> {
                digits = length > 1 && text.charAt(start + 1) == 'n' ? start + 2 : start + 1;
                prefix = "p";
                limit = 15;
            }
            default -> {
                return null;
            }
        }
        int count = end - digits;
        if (count < 1 || count > 2) {
            return null;
        }
        int number = 0;
        for (int i = digits; i < end; i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return null;
            }
            number = number * 10 + (c - '0');
        }
        return number <= limit ? prefix + number : null;
    }
}
